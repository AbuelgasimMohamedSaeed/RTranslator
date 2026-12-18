/*
 * Live Translator — online mode.
 * Sends each piece of speech to Whisper Large v3 on Groq (detects any language by itself),
 * and translates with a large language model on Groq. Used only when the user saved a Groq key
 * and the phone is online; otherwise the app falls back to the offline models in the phone.
 * The key is stored only on the phone (never in the app's code).
 */

package nie.translator.rtranslator.live;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;

public class OnlineEngine {
    private static final String PREFS = "live_translator";
    private static final String BASE = "https://api.groq.com/openai/v1/";
    public static final String SPEECH_MODEL = "whisper-large-v3";
    public static final String TRANSLATE_MODEL = "openai/gpt-oss-120b";

    public static class Transcript {
        public final String text;
        public final String languageCode;   // e.g. "ms", "ar", "en"
        public final boolean unclear;        // Whisper wasn't sure (mumbled, far, noisy, heavy dialect)
        // each kept sentence part with its time in the audio (seconds), for telling speakers apart
        public final java.util.List<String> partTexts = new java.util.ArrayList<>();
        public final java.util.List<float[]> partTimes = new java.util.ArrayList<>();
        Transcript(String text, String languageCode, boolean unclear) {
            this.text = text;
            this.languageCode = languageCode;
            this.unclear = unclear;
        }
    }

    public static class OnlineException extends Exception {
        public final int httpCode;
        long retryAfterMs = 0;    // 429: how long Groq asked us to wait
        boolean dailyLimit;       // 429: the free limit for the whole day is used up (not just this minute)
        OnlineException(String message, int httpCode) {
            super(message);
            this.httpCode = httpCode;
        }
    }

    // Groq's free plan takes 20 speech requests a minute. Count them, so we never waste one on a re-listen near the limit.
    private static final java.util.ArrayDeque<Long> speechRequests = new java.util.ArrayDeque<>();

    private static synchronized void countSpeechRequest() {
        speechRequests.addLast(System.currentTimeMillis());
    }

    /** Speech requests sent in the last minute. */
    public static synchronized int speechRequestsLastMinute() {
        long cutoff = System.currentTimeMillis() - 60_000;
        while (!speechRequests.isEmpty() && speechRequests.peekFirst() < cutoff) speechRequests.removeFirst();
        return speechRequests.size();
    }

    // ---------------------------------------------------------------- settings

    public static String getKey(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("groqKey", "").trim();
    }

    public static void setKey(Context c, String key) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("groqKey", cleanKey(key)).apply();
    }

    /** Keeps only the characters a key can contain (pasting often adds spaces, line breaks or invisible characters). */
    public static String cleanKey(String key) {
        if (key == null) return "";
        // the copied text may hold more than the key (a whole message, spaces, line breaks): pick out the key itself
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("gsk_[A-Za-z0-9]{20,}").matcher(key);
        if (m.find()) return m.group();
        return key.replaceAll("[^A-Za-z0-9_\\-]", "");
    }

    public static boolean isEnabled(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return p.getBoolean("onlineEnabled", true) && !getKey(c).isEmpty();
    }

    public static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("onlineEnabled", on).apply();
    }

    public static boolean hasInternet(Context c) {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network n = cm.getActiveNetwork();
        if (n == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(n);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    // After an online failure, stay offline for a short while instead of making every piece wait
    // for a slow or failing connection (that wait is what makes subtitles lag on bad Wi-Fi).
    private static volatile long offlineUntil = 0;

    /** Call when an online request failed. 429 (free limit) and 401 (bad key) wait longer. */
    public static void backOff(Exception e) {
        offlineUntil = System.currentTimeMillis() + backOffMillis(e);
    }

    // Translation has its own limits on Groq (a different model), so its failures must not switch speech offline.
    private static volatile long chatOfflineUntil = 0;

    /** Call when an online translation failed. Only a key problem also stops online speech. */
    public static void backOffChat(Exception e) {
        long ms = backOffMillis(e);
        chatOfflineUntil = System.currentTimeMillis() + ms;
        if (e instanceof OnlineException && (((OnlineException) e).httpCode == 401 || ((OnlineException) e).httpCode == 403)) {
            offlineUntil = chatOfflineUntil;
        }
    }

    /** True when the next translation should go online. */
    public static boolean chatUsable(Context c) {
        return isEnabled(c) && System.currentTimeMillis() >= chatOfflineUntil && hasInternet(c);
    }

    private static long backOffMillis(Exception e) {
        long ms = 45_000;
        if (e instanceof OnlineException) {
            OnlineException oe = (OnlineException) e;
            int code = oe.httpCode;
            if (code == 429 && oe.dailyLimit) ms = 30 * 60_000;   // nothing to gain by asking again soon
            else if (code == 429) ms = Math.max(5_000, Math.min(60_000, oe.retryAfterMs > 0 ? oe.retryAfterMs : 20_000));   // only as long as Groq asks
            else if (code == 401 || code == 403) ms = 10 * 60_000;
        }
        return ms;
    }

    /** Tapping the status light tries online again right away. */
    public static void clearBackOff() {
        offlineUntil = 0;
        chatOfflineUntil = 0;
    }

    /** True when the next piece should go online. */
    public static boolean usable(Context c) {
        return isEnabled(c) && System.currentTimeMillis() >= offlineUntil && hasInternet(c);
    }

    // ---------------------------------------------------------------- key test

    /** Checks the key. Call from a background thread. Returns null if OK, or a short reason. */
    public static String testKey(String key) {
        key = cleanKey(key);
        if (!key.startsWith("gsk_")) return "That doesn't look like a Groq key (it should start with gsk_)";
        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpURLConnection con = open("models", key);
                con.setRequestMethod("GET");
                int code = con.getResponseCode();
                if (code == 200) return null;
                if (code == 401) return "The key is wrong or was deleted";
                if (code == 403) return "Groq refused the connection (403) — your network or region may be blocked";
                return "Groq answered with error " + code;
            } catch (Exception e) {
                last = e;
            }
        }
        return "Couldn't reach Groq: " + last.getClass().getSimpleName() + (last.getMessage() != null ? " — " + last.getMessage() : "");
    }

    // ---------------------------------------------------------------- speech → text

    /** Transcribes 16 kHz mono audio. Language is detected automatically. Call from a background thread. */
    // Each Groq model has its own daily limit. When the best one is used up for the day, switch to the next best
    // (still far better than the offline model on the phone) for 12 hours instead of going offline.
    public static final String SPEECH_BACKUP = "whisper-large-v3-turbo";
    public static final String CHAT_BACKUP = "openai/gpt-oss-20b";
    private static volatile long speechBackupUntil = 0, chatBackupUntil = 0;

    static String speechModel() {
        return System.currentTimeMillis() < speechBackupUntil ? SPEECH_BACKUP : SPEECH_MODEL;
    }

    static String chatModel() {
        return System.currentTimeMillis() < chatBackupUntil ? CHAT_BACKUP : TRANSLATE_MODEL;
    }

    /** True while the backup speech model is in use (shown on screen so you know why it's less exact). */
    public static boolean usingSpeechBackup() {
        return System.currentTimeMillis() < speechBackupUntil;
    }

    /** Sends a chat request; if the main model's daily limit is used up, sends it again with the backup model. */
    private static JSONObject postChat(Context c, JSONObject req, int readTimeout) throws Exception {
        try {
            return new JSONObject(postChatOnce(c, req, readTimeout));
        } catch (OnlineException e) {
            if (!e.dailyLimit || !TRANSLATE_MODEL.equals(req.optString("model"))) throw e;
            chatBackupUntil = System.currentTimeMillis() + 12 * 3600_000L;
            req.put("model", CHAT_BACKUP);
            return new JSONObject(postChatOnce(c, req, readTimeout));
        }
    }

    private static String postChatOnce(Context c, JSONObject req, int readTimeout) throws Exception {
        HttpURLConnection con = open("chat/completions", getKey(c));
        if (readTimeout > 0) con.setReadTimeout(readTimeout);
        con.setRequestMethod("POST");
        con.setDoOutput(true);
        con.setRequestProperty("Content-Type", "application/json");
        try (OutputStream out = con.getOutputStream()) {
            out.write(req.toString().getBytes(StandardCharsets.UTF_8));
        }
        return read(con);
    }

    public static Transcript transcribe(Context c, float[] audio, String prompt, String language) throws Exception {
        String model = speechModel();
        try {
            return transcribe(c, audio, prompt, language, model);
        } catch (OnlineException e) {
            if (!e.dailyLimit || !SPEECH_MODEL.equals(model)) throw e;
            speechBackupUntil = System.currentTimeMillis() + 12 * 3600_000L;
            return transcribe(c, audio, prompt, language, SPEECH_BACKUP);
        }
    }

    private static Transcript transcribe(Context c, float[] audio, String prompt, String language, String model) throws Exception {
        byte[] wav = toWav(boostQuiet(audio), 16000);
        String boundary = "----LiveTranslator" + System.nanoTime();
        HttpURLConnection con = open("audio/transcriptions", getKey(c));
        con.setRequestMethod("POST");
        con.setDoOutput(true);
        con.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, boundary, "model", model);
        field(body, boundary, "response_format", "verbose_json");
        field(body, boundary, "temperature", "0");
        if (prompt != null && !prompt.isEmpty()) field(body, boundary, "prompt", prompt);
        if (language != null && language.length() >= 2) field(body, boundary, "language", language.substring(0, 2));
        body.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(wav);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        countSpeechRequest();
        try (OutputStream out = con.getOutputStream()) {
            body.writeTo(out);
        }
        JSONObject json = new JSONObject(read(con));

        // keep only the parts Whisper is confident are real speech (drops "Terima kasih" in silence etc.)
        StringBuilder text = new StringBuilder();
        java.util.ArrayList<String> partTexts = new java.util.ArrayList<>();
        java.util.ArrayList<float[]> partTimes = new java.util.ArrayList<>();
        double logprobSum = 0;
        int logprobCount = 0;
        JSONArray segments = json.optJSONArray("segments");
        if (segments != null) {
            for (int i = 0; i < segments.length(); i++) {
                JSONObject s = segments.getJSONObject(i);
                // Whisper's own rule: drop only when it's both probably silence AND low confidence
                // (dropping on either one alone was losing real sentences)
                if (s.optDouble("no_speech_prob", 0) > 0.6 && s.optDouble("avg_logprob", 0) < -1.0) continue;
                // a stuck loop ("and and and and…") compresses far too well: it isn't real speech
                if (s.optDouble("compression_ratio", 0) > 2.6) continue;
                String t = cleanHallucination(s.optString("text", "").trim());
                if (t.isEmpty()) continue;
                if (text.length() > 0) text.append(' ');
                text.append(t);
                logprobSum += s.optDouble("avg_logprob", 0);
                logprobCount++;
                partTexts.add(t);
                partTimes.add(new float[]{(float) s.optDouble("start", 0), (float) s.optDouble("end", 0)});
            }
        } else {
            text.append(json.optString("text", "").trim());
        }
        // average confidence below about 47% per word: mark the line so the reader doesn't trust it blindly
        boolean unclear = logprobCount > 0 && logprobSum / logprobCount < -0.75;
        Transcript result = new Transcript(text.toString().trim(), languageCode(json.optString("language", "")), unclear);
        result.partTexts.addAll(partTexts);
        result.partTimes.addAll(partTimes);
        return result;
    }

    // Lines Whisper is known to invent from silence or music (learned from its YouTube training data)
    private static final String[] INVENTED = {
            "thanks for watching", "thank you for watching", "please subscribe", "subscribe to",
            "subtitles by", "amara.org", "transcribed by", "like and subscribe",
            "اشتركوا في القناة", "اشترك في القناة", "ترجمة نانسي قنقر", "شكرا للمشاهدة", "شكراً للمشاهدة",
            "سبحان الله وبحمده سبحان الله العظيم سبحان الله وبحمده",
            "terima kasih kerana menonton", "jangan lupa subscribe", "sila langgan"
    };

    /** Removes lines Whisper invents and collapses a word stuck on repeat. Returns "" if nothing real is left. */
    static String cleanHallucination(String t) {
        if (t == null) return "";
        String low = t.toLowerCase(java.util.Locale.ROOT);
        for (String bad : INVENTED) {
            if (low.contains(bad) && t.length() < bad.length() + 40) return "";
        }
        // "word word word word word" -> keep at most 3 in a row
        String[] w = t.split("\\s+");
        StringBuilder out = new StringBuilder();
        int run = 0;
        String prev = null;
        for (String x : w) {
            run = x.equalsIgnoreCase(prev) ? run + 1 : 1;
            prev = x;
            if (run > 3) continue;
            if (out.length() > 0) out.append(' ');
            out.append(x);
        }
        return out.toString().trim();
    }

    /**
     * Raises quiet speech (a speaker far from the phone, a soft phone speaker) so Whisper hears it clearly.
     * Near-silence is left alone: boosting room noise makes Whisper invent words.
     */
    static float[] boostQuiet(float[] audio) {
        float peak = 0;
        for (float f : audio) {
            float a = Math.abs(f);
            if (a > peak) peak = a;
        }
        if (peak < 0.02f || peak >= 0.5f) return audio;
        float gain = Math.min(8f, 0.7f / peak);
        float[] out = new float[audio.length];
        for (int i = 0; i < audio.length; i++) out[i] = audio[i] * gain;
        return out;
    }

    // ---------------------------------------------------------------- translation

    /**
     * Translates one piece of live speech into the target language, using the previous lines as context.
     * Call from a background thread.
     */
    public static String translate(Context c, String text, String sourceLanguage, String targetLanguage,
                                   String context, boolean khutbah, String glossary, String references) throws Exception {
        return translate(c, text, sourceLanguage, targetLanguage, context, khutbah, glossary, references, "");
    }

    /** rules: short grammar notes for the source language (assets/rules/), so the translation reads naturally. */
    public static String translate(Context c, String text, String sourceLanguage, String targetLanguage,
                                   String context, boolean khutbah, String glossary, String references, String rules) throws Exception {
        String system = "You translate live speech into " + targetLanguage + ", one short piece at a time, for subtitles. "
                + "Output ONLY the " + targetLanguage + " translation of the new piece: no notes, no quotes, no explanations. "
                + "The piece may be cut in the middle of a sentence; translate what is there naturally. "
                + "The speech-recognition text may contain small mistakes; translate the most likely intended meaning. "
                + "Keep names and numbers. If the piece already is in " + targetLanguage + ", return it unchanged. "
                + "Always answer in " + targetLanguage + (targetLanguage.equalsIgnoreCase("Arabic") ? " (Modern Standard Arabic, Arabic script)" : "") + ", never in the source language" + (targetLanguage.equalsIgnoreCase("English") ? "" : " or English") + ".";
        // Islamic content can come up in any session (khutbah, lectures, talks)
        system += " Use the correct Islamic terms in " + targetLanguage + "."
                + " Translate ONLY what was actually said: never add words, never complete a verse, hadith or du'a that was only partly said.";
        if (khutbah) {
            system += " This is an Islamic Friday sermon (khutbah).";
        }
        if (rules != null && !rules.isEmpty()) {
            system += "\n\n" + rules;
        }
        if (glossary != null && !glossary.isEmpty()) {
            system += "\n\nCheat sheet — lines that match this speech (format: words heard | correct translation). Use these exact terms and wordings when they fit; the translation side is Arabic, so for other target languages use it as the meaning:\n" + glossary;
        }
        if (references != null && !references.isEmpty()) {
            system += "\n\nQuran/hadith text that strongly matches what was said. Use it ONLY to spell correctly the Arabic words that were "
                    + "actually said; do not add any word from it that was not said, and do not replace what was said with it:\n" + references;
        }
        String user = (context == null || context.isEmpty() ? "" : "Previous lines (for context only, do not translate):\n" + context + "\n\n")
                + "New piece (" + sourceLanguage + "):\n" + text;

        JSONObject req = new JSONObject();
        req.put("model", chatModel());
        req.put("temperature", 0.2);
        req.put("max_completion_tokens", 600);
        req.put("reasoning_effort", "low");
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "system").put("content", system));
        messages.put(new JSONObject().put("role", "user").put("content", user));
        req.put("messages", messages);

        JSONObject json = postChat(c, req, 0);
        String out = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "").trim();
        if (out.isEmpty()) throw new OnlineException("empty translation", 200);
        return out;
    }

    // ---------------------------------------------------------------- summary

    public interface Progress {
        void update(String message);
    }

    /** One chat request. Waits and retries when the free per-minute limit is hit. Background thread only. */
    static String chat(Context c, String system, String user, int maxTokens, Progress progress) throws Exception {
        JSONObject req = new JSONObject();
        req.put("model", chatModel());
        req.put("temperature", 0.2);
        req.put("max_completion_tokens", maxTokens);
        req.put("reasoning_effort", "medium");
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "system").put("content", system));
        messages.put(new JSONObject().put("role", "user").put("content", user));
        req.put("messages", messages);
        for (int attempt = 0; ; attempt++) {
            try {
                JSONObject json = postChat(c, req, 90000);
                String out = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "").trim();
                if (out.isEmpty()) throw new OnlineException("empty answer", 200);
                return out;
            } catch (OnlineException e) {
                if (e.httpCode != 429 || attempt >= 4) throw e;
                if (progress != null) progress.update("Free limit for this minute reached. Waiting a moment…");
                Thread.sleep(25_000L);
            }
        }
    }

    /**
     * Summarises a whole session in the language of its subtitles. Long sessions are done in parts
     * (the free plan only takes a limited amount of text per minute), then joined. Background thread only.
     */
    public static String summarize(Context c, String transcript, String language, Progress progress) throws Exception {
        final int part = 9000;   // characters per part: stays under the free per-minute limit
        java.util.ArrayList<String> parts = new java.util.ArrayList<>();
        int i = 0;
        while (i < transcript.length()) {
            int end = Math.min(transcript.length(), i + part);
            if (end < transcript.length()) {
                int nl = transcript.lastIndexOf('\n', end);
                if (nl > i + part / 2) end = nl;
            }
            parts.add(transcript.substring(i, end));
            i = end;
        }
        String rules = "Write in " + language + ". Use ONLY what is in the transcript: never add verses, hadith, names, numbers or facts that were not said. "
                + "The transcript comes from live speech recognition and may contain mistakes; where something is unclear, say so briefly instead of guessing.";
        String notes;
        if (parts.size() == 1) {
            notes = parts.get(0);
        } else {
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < parts.size(); k++) {
                if (progress != null) progress.update("Reading part " + (k + 1) + " of " + parts.size() + "…");
                sb.append(chat(c, "You take careful notes on part of a talk. " + rules
                                + " Output short bullet notes: every main point, every Quran verse or hadith that was actually quoted (with its reference only if it was said), and any advice or instruction.",
                        parts.get(k), 900, progress)).append("\n\n");
            }
            notes = sb.toString();
        }
        if (progress != null) progress.update("Writing the summary…");
        String system = "You summarise a talk (a Friday khutbah, a lecture or a conversation) for someone who wants to remember it. " + rules
                + " Format exactly like this, in " + language + ":\n"
                + "## <a short title for the talk>\n"
                + "<two or three sentences: what the talk was about>\n"
                + "## <heading meaning 'Main points'>\n• point\n• point\n"
                + "## <heading meaning 'Quran and hadith mentioned'>\n• only those actually quoted; leave this section out if none\n"
                + "## <heading meaning 'What to do'>\n• practical advice or reminders given; leave out if none\n"
                + "No other formatting, no bold, no tables.";
        return chat(c, system, notes, 1500, progress);
    }

    /**
     * Answers a question about a saved session, using only what was said in it (with times).
     * Long sessions: only the parts that share the most words with the question are sent. Background thread only.
     */
    public static String ask(Context c, String transcript, String summary, String question, Progress progress) throws Exception {
        String material = transcript;
        if (material.length() > 12000) material = relevantParts(transcript, question, 12000);
        String system = "You answer questions about a talk (khutbah, lecture or conversation) from its live transcript. "
                + "Answer in the same language as the question. Use ONLY the transcript (and the summary, if given). "
                + "Quote the time in [brackets] where the point was said, when it is there. "
                + "If the transcript doesn't contain the answer, say clearly that it wasn't mentioned. Never answer from general knowledge, "
                + "and never add verses or hadith that weren't said. The transcript comes from speech recognition and may contain mistakes. Keep it short and clear.";
        String user = (summary == null || summary.isEmpty() ? "" : "SUMMARY:\n" + summary + "\n\n")
                + "TRANSCRIPT" + (material.length() < transcript.length() ? " (the most relevant parts)" : "") + ":\n" + material
                + "\n\nQUESTION: " + question;
        return chat(c, system, user, 900, progress);
    }

    /** Splits the transcript into blocks and keeps the ones sharing the most words with the question, in time order. */
    static String relevantParts(String transcript, String question, int limit) {
        String[] lines = transcript.split("\n");
        java.util.ArrayList<String> blocks = new java.util.ArrayList<>();
        StringBuilder b = new StringBuilder();
        for (String l : lines) {
            if (b.length() + l.length() > 1200 && b.length() > 0) {
                blocks.add(b.toString());
                b.setLength(0);
            }
            b.append(l).append('\n');
        }
        if (b.length() > 0) blocks.add(b.toString());
        java.util.HashSet<String> words = new java.util.HashSet<>();
        for (String w : CheatSheet.normalizeArabic(question.toLowerCase(java.util.Locale.ROOT)).split("[^\\p{L}\\p{N}]+")) {
            if (w.length() >= 3) words.add(w);
        }
        final double[] score = new double[blocks.size()];
        for (int i = 0; i < blocks.size(); i++) {
            String norm = CheatSheet.normalizeArabic(blocks.get(i).toLowerCase(java.util.Locale.ROOT));
            for (String w : words) if (norm.contains(w)) score[i] += 1;
        }
        Integer[] order = new Integer[blocks.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        java.util.Arrays.sort(order, (x, y) -> Double.compare(score[y], score[x]));
        java.util.TreeSet<Integer> keep = new java.util.TreeSet<>();
        int total = 0;
        for (int i : order) {
            if (total + blocks.get(i).length() > limit) continue;
            keep.add(i);
            total += blocks.get(i).length();
        }
        StringBuilder out = new StringBuilder();
        int prev = -2;
        for (int i : keep) {
            if (prev >= 0 && i != prev + 1) out.append("…\n");
            out.append(blocks.get(i));
            prev = i;
        }
        return out.toString().trim();
    }

    /**
     * Arabic that was heard and strongly matches the Quran or a hadith: fix ONLY the spelling of the words that were said.
     * Never adds, removes or reorders words; when unsure it returns the text unchanged. Call from a background thread.
     */
    public static String correctSpelling(Context c, String heard, String references) throws Exception {
        String system = "You correct the spelling of Arabic speech-recognition text. A reference text (Quran or hadith) that strongly matches is given. "
                + "Rules: keep exactly the same words in the same order as the heard text; only fix the spelling of a word when it is clearly "
                + "the same word as in the reference (for example اتبقوا → اتقوا). Never add a word that is not in the heard text, never remove "
                + "or reorder words, never complete the verse or hadith. If unsure, return the heard text unchanged. Output only the corrected text.\n\n"
                + "Reference:\n" + references;
        JSONObject req = new JSONObject();
        req.put("model", chatModel());
        req.put("temperature", 0);
        req.put("max_completion_tokens", 400);
        req.put("reasoning_effort", "low");
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "system").put("content", system));
        messages.put(new JSONObject().put("role", "user").put("content", heard));
        req.put("messages", messages);
        JSONObject json = postChat(c, req, 0);
        String out = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "").trim();
        // safety net: if the answer has noticeably more words than what was heard, something was added — keep what was heard
        int heardWords = heard.trim().split("\\s+").length;
        int outWords = out.isEmpty() ? 0 : out.split("\\s+").length;
        if (out.isEmpty() || outWords > heardWords + 1) return heard;
        return out;
    }

    // ---------------------------------------------------------------- helpers

    private static HttpURLConnection open(String path, String key) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(BASE + path).openConnection();
        con.setConnectTimeout(6000);    // a bad connection fails fast; the offline model takes over
        con.setReadTimeout(15000);
        con.setRequestProperty("Authorization", "Bearer " + cleanKey(key));
        con.setRequestProperty("User-Agent", "LiveTranslator-Android");
        con.setRequestProperty("Accept", "application/json");
        return con;
    }

    private static String read(HttpURLConnection con) throws Exception {
        int code = con.getResponseCode();
        InputStream in = code >= 400 ? con.getErrorStream() : con.getInputStream();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        if (in != null) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            in.close();
        }
        String body = buf.toString("UTF-8");
        if (code >= 400) {
            String lower = body.toLowerCase(java.util.Locale.ROOT);
            boolean daily = code == 429 && (lower.contains("per day") || lower.contains("(rpd)") || lower.contains("(asd)"));
            String reason = code == 401 ? "key rejected — paste your Groq key again in Setup"
                    : daily ? "Groq's free limit for today is used up"
                    : code == 429 ? "too many requests this minute, back in a few seconds"
                    : "error " + code;
            OnlineException e = new OnlineException(reason, code);
            e.dailyLimit = daily;
            try {
                String ra = con.getHeaderField("retry-after");
                if (ra != null) e.retryAfterMs = (long) (Double.parseDouble(ra.trim()) * 1000);
            } catch (Exception ignored) {}
            throw e;
        }
        return body;
    }

    private static void field(ByteArrayOutputStream body, String boundary, String name, String value) throws Exception {
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    /** float samples (-1..1) → 16-bit PCM WAV file in memory. */
    static byte[] toWav(float[] samples, int sampleRate) {
        int dataLen = samples.length * 2;
        byte[] out = new byte[44 + dataLen];
        writeString(out, 0, "RIFF");
        writeInt(out, 4, 36 + dataLen);
        writeString(out, 8, "WAVE");
        writeString(out, 12, "fmt ");
        writeInt(out, 16, 16);
        writeShort(out, 20, (short) 1);      // PCM
        writeShort(out, 22, (short) 1);      // mono
        writeInt(out, 24, sampleRate);
        writeInt(out, 28, sampleRate * 2);   // byte rate
        writeShort(out, 32, (short) 2);      // block align
        writeShort(out, 34, (short) 16);     // bits
        writeString(out, 36, "data");
        writeInt(out, 40, dataLen);
        int o = 44;
        for (float f : samples) {
            float v = Math.max(-1f, Math.min(1f, f));
            short s = (short) (v * 32767);
            out[o++] = (byte) (s & 0xff);
            out[o++] = (byte) ((s >> 8) & 0xff);
        }
        return out;
    }

    private static void writeString(byte[] b, int at, String s) {
        for (int i = 0; i < s.length(); i++) b[at + i] = (byte) s.charAt(i);
    }

    private static void writeInt(byte[] b, int at, int v) {
        b[at] = (byte) v; b[at + 1] = (byte) (v >> 8); b[at + 2] = (byte) (v >> 16); b[at + 3] = (byte) (v >> 24);
    }

    private static void writeShort(byte[] b, int at, short v) {
        b[at] = (byte) v; b[at + 1] = (byte) (v >> 8);
    }

    private static HashMap<String, String> namesToCodes;

    /** Whisper says "malay", "arabic", "english"… → "ms", "ar", "en". */
    static synchronized String languageCode(String name) {
        if (name == null) return "";
        String n = name.trim().toLowerCase(Locale.ROOT);
        if (n.length() == 2) return n;
        if (namesToCodes == null) {
            namesToCodes = new HashMap<>();
            for (Locale l : Locale.getAvailableLocales()) {
                String display = l.getDisplayLanguage(Locale.ENGLISH).toLowerCase(Locale.ROOT);
                if (!display.isEmpty() && !namesToCodes.containsKey(display)) namesToCodes.put(display, l.getLanguage());
            }
        }
        String code = namesToCodes.get(n);
        return code != null ? code : "";
    }
}
