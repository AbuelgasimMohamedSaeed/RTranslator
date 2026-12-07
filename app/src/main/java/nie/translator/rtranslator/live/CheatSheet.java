/*
 * Live Translator — the cheat sheet.
 *
 * A folder of topic files (app/src/main/assets/cheatsheet/ on GitHub). Every line is
 *     words to listen for | the right translation
 * Every mode of the app uses every file: for each piece of speech, only the lines that match
 * what was said are given to the online translator.
 *
 * Fast: at load time every listen-word is put in an index (first word → lines), so finding
 * the matches for a sentence only looks at the words in that sentence, however big the sheet gets.
 *
 * Always up to date: when the app opens it downloads the latest files from GitHub, so new lines
 * work without a new version. Built-in copy is used offline. Words added on the phone
 * (Setup › Add a word) are kept in my_words.txt on the phone.
 */

package nie.translator.rtranslator.live;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class CheatSheet {
    private static final String TAG = "CheatSheet";
    private static final String ASSET_DIR = "cheatsheet/";
    private static final String REMOTE = "https://raw.githubusercontent.com/AbuelgasimMohamedSaeed/RTranslator/live-translator/app/src/main/assets/cheatsheet/";
    public static final String MY_WORDS = "my_words.txt";
    private static final int MAX_MATCHES = 30;   // keeps each request small and fast

    public static class Entry {
        final String topic;
        final String[] keys;            // normalized Latin/any-language phrases to listen for
        final HashSet<String> arabic;   // normalized Arabic words of the answer (to recognise the Arabic itself)
        final String line;              // the line as written in the file
        Entry(String topic, String[] keys, HashSet<String> arabic, String line) {
            this.topic = topic; this.keys = keys; this.arabic = arabic; this.line = line;
        }
    }

    private static CheatSheet instance;

    private final ArrayList<Entry> entries = new ArrayList<>();
    private final HashMap<String, ArrayList<Entry>> firstWordIndex = new HashMap<>();
    private final HashMap<String, ArrayList<Entry>> arabicIndex = new HashMap<>();
    private final LinkedHashMap<String, Integer> topics = new LinkedHashMap<>();
    private long updatedAt = 0;
    private boolean fromGithub = false;

    public static synchronized CheatSheet get(Context c) {
        if (instance == null) instance = load(c.getApplicationContext());
        return instance;
    }

    public static synchronized void reload(Context c) {
        instance = load(c.getApplicationContext());
    }

    // ------------------------------------------------------------------ loading

    private static File cacheDir(Context c) {
        File d = new File(c.getFilesDir(), "cheatsheet");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static CheatSheet load(Context c) {
        CheatSheet sheet = new CheatSheet();
        File cache = cacheDir(c);
        File cachedIndex = new File(cache, "index.txt");
        boolean useCache = cachedIndex.exists();
        sheet.fromGithub = useCache;
        sheet.updatedAt = useCache ? cachedIndex.lastModified() : 0;
        String index = useCache ? readFile(cachedIndex) : readAsset(c, ASSET_DIR + "index.txt");
        for (String name : fileNames(index)) {
            File cached = new File(cache, name);
            String text = useCache && cached.exists() ? readFile(cached) : readAsset(c, ASSET_DIR + name);
            sheet.addFile(name.replace(".txt", "").replace('_', ' '), text);
        }
        File mine = new File(c.getFilesDir(), MY_WORDS);
        if (mine.exists()) sheet.addFile("my words", readFile(mine));
        return sheet;
    }

    private static ArrayList<String> fileNames(String index) {
        ArrayList<String> names = new ArrayList<>();
        for (String l : index.split("\n")) {
            String t = l.trim();
            if (!t.isEmpty() && !t.startsWith("#") && t.endsWith(".txt") && !t.contains("/") && !t.contains("..")) names.add(t);
        }
        return names;
    }

    private void addFile(String topic, String text) {
        int count = 0;
        for (String l : text.split("\n")) {
            String line = l.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int bar = line.lastIndexOf('|');
            String answer = bar >= 0 ? line.substring(bar + 1).trim() : line;
            ArrayList<String> keys = new ArrayList<>();
            if (bar >= 0) {
                for (String part : line.substring(0, bar).split("[,|/]")) {
                    String k = normalizeLatin(part).trim();
                    if (k.length() >= 2) keys.add(k);
                }
            }
            HashSet<String> arabic = new HashSet<>();
            for (String w : normalizeArabic(answer).split(" ")) if (w.length() >= 3 && isArabic(w) && !ARABIC_COMMON.contains(w)) arabic.add(w);
            Entry e = new Entry(topic, keys.toArray(new String[0]), arabic, line);
            entries.add(e);
            for (String k : e.keys) {
                String first = k.contains(" ") ? k.substring(0, k.indexOf(' ')) : k;
                put(firstWordIndex, first, e);
            }
            for (String w : arabic) put(arabicIndex, w, e);
            count++;
        }
        topics.put(topic, count);
    }

    private static void put(HashMap<String, ArrayList<Entry>> map, String key, Entry e) {
        ArrayList<Entry> list = map.get(key);
        if (list == null) map.put(key, list = new ArrayList<>());
        if (!list.contains(e)) list.add(e);
    }

    // ------------------------------------------------------------------ matching

    /** The cheat-sheet lines that match this speech, best first (at most 30), one per line. */
    public String match(String speech) {
        if (speech == null || speech.isEmpty() || entries.isEmpty()) return "";
        final HashMap<Entry, Integer> score = new HashMap<>();
        String latin = " " + normalizeLatin(speech) + " ";
        for (String word : latin.trim().split(" ")) {
            ArrayList<Entry> candidates = firstWordIndex.get(word);
            if (candidates == null) continue;
            for (Entry e : candidates) {
                for (String k : e.keys) {
                    if (latin.contains(" " + k + " ")) {
                        Integer s = score.get(e);
                        score.put(e, (s == null ? 0 : s) + 2 + k.split(" ").length);
                    }
                }
            }
        }
        // Arabic heard: a line matches when at least 2 of its Arabic words were heard (or its only one)
        HashMap<Entry, Integer> arabicHits = new HashMap<>();
        HashSet<String> heard = new HashSet<>();
        for (String w : normalizeArabic(speech).split(" ")) if (w.length() >= 3 && isArabic(w) && !ARABIC_COMMON.contains(w)) heard.add(w);
        for (String w : heard) {
            ArrayList<Entry> candidates = arabicIndex.get(w);
            if (candidates == null) continue;
            for (Entry e : candidates) {
                Integer h = arabicHits.get(e);
                arabicHits.put(e, h == null ? 1 : h + 1);
            }
        }
        for (Map.Entry<Entry, Integer> m : arabicHits.entrySet()) {
            int hits = m.getValue();
            if (hits >= 2 || m.getKey().arabic.size() == 1) {
                Integer s = score.get(m.getKey());
                score.put(m.getKey(), (s == null ? 0 : s) + hits * 2);
            }
        }
        if (score.isEmpty()) return "";
        List<Entry> best = new ArrayList<>(score.keySet());
        Collections.sort(best, (a, b) -> score.get(b) - score.get(a));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < best.size() && i < MAX_MATCHES; i++) sb.append(best.get(i).line).append('\n');
        return sb.toString().trim();
    }

    // ------------------------------------------------------------------ updating from GitHub

    /** Downloads the latest cheat sheet from GitHub (background thread). Returns null if OK, or the reason. */
    public static String refresh(Context c) {
        try {
            String index = download(REMOTE + "index.txt");
            ArrayList<String> names = fileNames(index);
            if (names.isEmpty()) return "the list of topics is empty";
            HashMap<String, String> files = new HashMap<>();
            for (String name : names) files.put(name, download(REMOTE + name));
            File cache = cacheDir(c);
            for (Map.Entry<String, String> f : files.entrySet()) writeFile(new File(cache, f.getKey()), f.getValue());
            writeFile(new File(cache, "index.txt"), index);   // last: only a complete download is used
            reload(c);
            return null;
        } catch (Exception e) {
            Log.e(TAG, "refresh failed", e);
            return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
    }

    /** Adds a line to the phone's own list (Setup › Add a word). */
    public static void addMyWord(Context c, String heard, String translation) {
        File mine = new File(c.getFilesDir(), MY_WORDS);
        String line = heard.replace("|", "/").replace("\n", " ").trim() + " | " + translation.replace("\n", " ").trim() + "\n";
        try (FileOutputStream out = new FileOutputStream(mine, true)) {
            out.write(line.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.e(TAG, "could not save word", e);
        }
        reload(c);
    }

    // ------------------------------------------------------------------ info for the Setup screen

    public int size() { return entries.size(); }
    public Map<String, Integer> topics() { return topics; }
    public long updatedAt() { return updatedAt; }
    public boolean isFromGithub() { return fromGithub; }

    // ------------------------------------------------------------------ text helpers

    /** lower case, letters/digits/apostrophes only, single spaces. */
    static String normalizeLatin(String s) {
        return s.toLowerCase(Locale.ROOT)
                .replace('’', '\'').replace('‘', '\'')
                .replaceAll("[^\\p{L}\\p{N}'\\-]+", " ")
                .replaceAll("-", " ")
                .replaceAll(" +", " ")
                .trim();
    }

    /** Arabic without vowel marks, and with the letters that are often written differently made the same. */
    static String normalizeArabic(String s) {
        return s.replaceAll("[\\u060C\\u061B\\u061F\\u06D4\\u066A-\\u066D]", " ")   // Arabic comma, semicolon, question mark…
                .replaceAll("[\\u064B-\\u065F\\u0670\\u0640\\u06D6-\\u06ED]", "")
                .replaceAll("[إأآٱ]", "ا")
                .replace('ى', 'ي')
                .replace('ة', 'ه')
                .replaceAll("[^\\u0600-\\u06FF]+", " ")
                .replaceAll(" +", " ")
                .trim();
    }

    // very common Arabic words: not enough on their own to say a verse or phrase was heard
    private static final HashSet<String> ARABIC_COMMON = new HashSet<>(java.util.Arrays.asList(
            "الله", "الذين", "امنوا", "الا", "التي", "علي", "الي", "هذا", "ولا", "وما", "انه", "لكم", "منكم"));

    private static boolean isArabic(String w) {
        return !w.isEmpty() && w.charAt(0) >= 0x0600 && w.charAt(0) <= 0x06FF;
    }

    private static String download(String url) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url + "?t=" + System.currentTimeMillis() / 60000).openConnection();
        con.setConnectTimeout(8000);
        con.setReadTimeout(15000);
        con.setRequestProperty("User-Agent", "LiveTranslator-Android");
        int code = con.getResponseCode();
        if (code != 200) throw new Exception("GitHub answered " + code + " for " + url.substring(url.lastIndexOf('/') + 1));
        try (InputStream in = con.getInputStream()) {
            return readStream(in);
        }
    }

    private static String readAsset(Context c, String path) {
        try (InputStream in = c.getAssets().open(path)) {
            return readStream(in);
        } catch (Exception e) {
            return "";
        }
    }

    private static String readFile(File f) {
        try (InputStream in = new FileInputStream(f)) {
            return readStream(in);
        } catch (Exception e) {
            return "";
        }
    }

    private static String readStream(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        return out.toString("UTF-8");
    }

    private static void writeFile(File f, String text) throws java.io.IOException {
        try (FileOutputStream out = new FileOutputStream(f, false)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
