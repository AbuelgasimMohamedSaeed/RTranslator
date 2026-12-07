/*
 * Live Translator — Quran and hadith reference (spelling check only).
 *
 * Holds the full Quran (Tanzil) and Sahih al-Bukhari, Sahih Muslim, Nawawi's 40 and the 40 Hadith Qudsi.
 * It never adds anything to what was said: it only finds a text that STRONGLY matches what was
 * actually heard (several words in a row, in order), so the translator can spell those same words correctly.
 *
 * How it stays fast and small: every text is cut into 3-word pieces ("shingles"), each piece is turned
 * into a number, and all numbers go in one sorted array. Looking up a sentence = a few binary searches.
 */

package nie.translator.rtranslator.live;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

public class ReferenceIndex {
    private static final String TAG = "ReferenceIndex";
    private static final String[][] SOURCES = {
            {"reference/quran.txt", "Quran"},
            {"reference/hadith_nawawi.txt", "Nawawi 40"},
            {"reference/hadith_qudsi.txt", "Hadith Qudsi"},
            {"reference/hadith_bukhari.txt", "Sahih al-Bukhari"},
            {"reference/hadith_muslim.txt", "Sahih Muslim"},
    };
    private static final int ENTRY_BITS = 22;                 // up to 4 million texts
    private static final long ENTRY_MASK = (1L << ENTRY_BITS) - 1;
    private static final int COMMON_LIMIT = 40;               // a 3-word piece found in more texts than this says nothing
    private static final int MIN_HITS = 3;                    // at least 3 pieces in a row ≈ 5 words in order
    private static final int MAX_RESULTS = 3;

    private static volatile ReferenceIndex instance;
    private static volatile boolean loading = false;

    private String[] labels;      // "Quran 3:102", "Sahih al-Bukhari 1"
    private String[] texts;       // the text as written
    private long[] index;         // sorted (shingleHash << ENTRY_BITS) | entry

    /** Starts loading in the background (takes a second or two); match() returns "" until ready. */
    public static void preload(final Context c) {
        if (instance != null || loading) return;
        loading = true;
        new Thread(() -> {
            long t = System.currentTimeMillis();
            try {
                ReferenceIndex r = new ReferenceIndex();
                r.load(c.getApplicationContext());
                instance = r;
                Log.i(TAG, "reference ready: " + r.texts.length + " texts, " + r.index.length + " pieces, "
                        + (System.currentTimeMillis() - t) + " ms");
            } catch (Throwable e) {
                Log.e(TAG, "could not load reference", e);
            } finally {
                loading = false;
            }
        }, "reference-index").start();
    }

    public static boolean ready() {
        return instance != null;
    }

    public static int size() {
        return instance == null ? 0 : instance.texts.length;
    }

    /**
     * Texts that strongly match this speech, as "label | the matching part", one per line, or "".
     * Only the part around the words that were heard is returned, never the whole text.
     */
    public static String match(String speech) {
        ReferenceIndex r = instance;
        return r == null ? "" : r.find(speech);
    }

    // ------------------------------------------------------------------ loading

    private void load(Context c) throws Exception {
        ArrayList<String> labelList = new ArrayList<>(16000);
        ArrayList<String> textList = new ArrayList<>(16000);
        for (String[] src : SOURCES) {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(c.getAssets().open(src[0]), StandardCharsets.UTF_8), 1 << 16)) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int bar = line.indexOf('|');
                    if (bar <= 0) continue;
                    labelList.add(src[1] + " " + line.substring(0, bar));
                    textList.add(line.substring(bar + 1));
                }
            }
        }
        labels = labelList.toArray(new String[0]);
        texts = textList.toArray(new String[0]);

        long[] buf = new long[1 << 20];
        int n = 0;
        for (int e = 0; e < texts.length; e++) {
            String[] w = words(texts[e]);
            HashSet<Long> seen = new HashSet<>();
            for (int i = 0; i + 2 < w.length; i++) {
                long h = shingle(w[i], w[i + 1], w[i + 2]);
                if (!seen.add(h)) continue;
                if (n == buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
                buf[n++] = (h << ENTRY_BITS) | e;
            }
        }
        index = Arrays.copyOf(buf, n);
        Arrays.sort(index);
    }

    // ------------------------------------------------------------------ matching

    private String find(String speech) {
        if (speech == null) return "";
        String[] w = words(speech);
        if (w.length < 4) return "";
        int pieces = w.length - 2;
        // which pieces are too common to mean anything (e.g. "قال رسول الله"): they neither count nor break a run
        boolean[] common = new boolean[pieces];
        HashMap<Integer, int[]> runs = new HashMap<>();   // entry -> {last piece hit, current run, best run, hits}
        for (int i = 0; i < pieces; i++) {
            long h = shingle(w[i], w[i + 1], w[i + 2]);
            int from = lowerBound(h << ENTRY_BITS);
            int to = lowerBound((h + 1) << ENTRY_BITS);
            if (to - from > COMMON_LIMIT) { common[i] = true; continue; }
            for (int k = from; k < to; k++) {
                int e = (int) (index[k] & ENTRY_MASK);
                int[] r = runs.get(e);
                if (r == null) { runs.put(e, new int[]{i, 1, 1, 1}); continue; }
                boolean continues = true;
                for (int g = r[0] + 1; g < i; g++) if (!common[g]) { continues = false; break; }
                r[1] = continues ? r[1] + 1 : 1;
                r[2] = Math.max(r[2], r[1]);
                r[3]++;
                r[0] = i;
            }
        }
        // strict: at least 3 pieces in a row ≈ 5 words heard in the same order as the text,
        // or a short text (like "الحمد لله رب العالمين") heard completely
        ArrayList<int[]> strong = new ArrayList<>();
        for (Map.Entry<Integer, int[]> m : runs.entrySet()) {
            int e = m.getKey();
            int[] r = m.getValue();
            int textPieces = Math.max(1, words(texts[e]).length - 2);
            boolean wholeShortText = textPieces < MIN_HITS && r[2] >= textPieces && textPieces >= 2;
            if (r[2] >= MIN_HITS || wholeShortText) strong.add(new int[]{e, r[2] * 100 + r[3]});
        }
        if (strong.isEmpty()) return "";
        strong.sort((a, b) -> b[1] - a[1]);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < strong.size() && i < MAX_RESULTS; i++) {
            int e = strong.get(i)[0];
            sb.append(labels[e]).append(" | ").append(window(texts[e], w)).append('\n');
        }
        return sb.toString().trim();
    }

    /** The part of the text around the heard words (a few words of margin), not the whole hadith or verse. */
    private static String window(String text, String[] heard) {
        String[] raw = text.split(" ");
        if (raw.length <= 40) return text;
        String[] norm = new String[raw.length];
        for (int i = 0; i < raw.length; i++) {
            String[] w = words(raw[i]);   // same cleaning as the index (vowel marks, "wa-", punctuation)
            norm[i] = w.length > 0 ? w[0] : "";
        }
        HashSet<String> heardSet = new HashSet<>(Arrays.asList(heard));
        int best = -1, bestScore = 0;
        for (int i = 0; i < raw.length; i++) {
            int score = 0;
            for (int j = i; j < raw.length && j < i + heard.length; j++) if (heardSet.contains(norm[j])) score++;
            if (score > bestScore) { bestScore = score; best = i; }
        }
        if (best < 0) return "";
        int from = Math.max(0, best - 4), to = Math.min(raw.length, best + heard.length + 4);
        StringBuilder sb = new StringBuilder(from > 0 ? "… " : "");
        for (int i = from; i < to; i++) sb.append(raw[i]).append(' ');
        if (to < raw.length) sb.append('…');
        return sb.toString().trim();
    }

    private int lowerBound(long key) {
        int lo = 0, hi = index.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (index[mid] < key) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** Arabic words only, without vowel marks and with common spelling variants made the same. */
    static String[] words(String s) {
        String n = CheatSheet.normalizeArabic(s);
        if (n.isEmpty()) return new String[0];
        ArrayList<String> out = new ArrayList<>();
        for (String w : n.split(" ")) {
            if (w.isEmpty()) continue;
            if (w.startsWith("و") && w.length() > 3) w = w.substring(1);   // "wa-" joined to the word: match with or without it
            out.add(w);
        }
        return out.toArray(new String[0]);
    }

    private static long shingle(String a, String b, String c) {
        long h = 1125899906842597L;
        String s = a + ' ' + b + ' ' + c;
        for (int i = 0; i < s.length(); i++) h = 31 * h + s.charAt(i);
        return (h >>> (ENTRY_BITS + 1)) & ((1L << (63 - ENTRY_BITS)) - 1);   // fits beside the entry number, stays positive
    }
}
