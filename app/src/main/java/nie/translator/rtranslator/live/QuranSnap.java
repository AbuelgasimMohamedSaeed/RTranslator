package nie.translator.rtranslator.live;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Recited Quran that Whisper heard badly ("لِيَعْبُطُوا اللَّهَ مُخْلِثِينَ", "وَذَلِكَ دِينُ الْكُرْبِينَ").
 * ReferenceIndex needs about 5 words in a row spelled exactly, so it misses these. This finds the verse even when
 * many words are misheard (each word is compared letter by letter), and then shows the verse's own words for the
 * part that was recited. Words said before or after the verse are kept exactly as heard.
 * Strict on purpose: at least 4 words must match, most of the line must match, and 2 must be exact.
 */
final class QuranSnap {
    private static final String TAG = "QuranSnap";
    private static final int COMMON = 400;          // a word in more verses than this doesn't help find the verse

    private static volatile QuranSnap instance;
    private static volatile boolean loading;

    private final ArrayList<String[]> verseShown = new ArrayList<>();   // words with tashkeel, as written
    private final ArrayList<String[]> verseNorm = new ArrayList<>();    // same words, normalized
    private final ArrayList<Integer> surah = new ArrayList<>();
    private final HashMap<String, ArrayList<Integer>> postings = new HashMap<>();

    static void preload(Context c) {
        if (instance != null || loading) return;
        loading = true;
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            try (InputStream in = app.getAssets().open("reference/quran.txt")) {
                instance = load(in);
            } catch (Throwable e) {
                Log.e(TAG, "could not load the Quran", e);
            } finally {
                loading = false;
            }
        }, "quran-snap").start();
    }

    static QuranSnap load(InputStream in) throws Exception {
        QuranSnap q = new QuranSnap();
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 16);
        String line;
        while ((line = r.readLine()) != null) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            int bar = line.indexOf('|'), colon = line.indexOf(':');
            if (bar <= 0 || colon <= 0 || colon > bar) continue;
            ArrayList<String> shown = new ArrayList<>(), norm = new ArrayList<>();
            for (String t : line.substring(bar + 1).split(" ")) {
                String n = norm(t);
                if (n.isEmpty()) continue;   // pause marks like ۚ
                shown.add(t);
                norm.add(n);
            }
            int id = q.verseShown.size();
            q.verseShown.add(shown.toArray(new String[0]));
            q.verseNorm.add(norm.toArray(new String[0]));
            q.surah.add(Integer.parseInt(line.substring(0, colon).trim()));
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (String n : norm) {
                String k = key(n);
                if (seen.add(k)) q.postings.computeIfAbsent(k, x -> new ArrayList<>()).add(id);
            }
        }
        return q;
    }

    /** The line with the recited verse corrected, or null when no verse matches strongly enough. */
    static String snap(String heard) {
        QuranSnap q = instance;
        return q == null ? null : q.find(heard);
    }

    String find(String heard) {
        // heard words, keeping the original spelling for words we leave alone
        ArrayList<String> hShown = new ArrayList<>(), hNorm = new ArrayList<>();
        for (String t : heard.trim().split("\\s+")) {
            String n = norm(t);
            if (n.isEmpty()) continue;
            hShown.add(t);
            hNorm.add(n);
        }
        int n = hNorm.size();
        if (n < 4) return null;

        // 1. candidate verses: share at least 2 exact (not common) words with what was heard
        HashMap<Integer, Integer> count = new HashMap<>();
        java.util.HashSet<Integer> rareHit = new java.util.HashSet<>();   // verses holding a rare heard word
        java.util.HashSet<String> used = new java.util.HashSet<>();
        for (String w : hNorm) {
            String k = key(w);
            if (!used.add(k)) continue;
            ArrayList<Integer> p = postings.get(k);
            if (p == null || p.size() > COMMON) continue;
            for (int v : p) {
                count.merge(v, 1, Integer::sum);
                if (p.size() <= 40) rareHit.add(v);
            }
        }
        ArrayList<int[]> cands = new ArrayList<>();
        for (java.util.Map.Entry<Integer, Integer> e : count.entrySet()) {
            if (e.getValue() >= 2 || rareHit.contains(e.getKey())) cands.add(new int[]{e.getKey(), e.getValue()});
        }
        if (cands.isEmpty()) return null;
        cands.sort((a, b) -> b[1] - a[1]);

        // 2. align the heard words with each candidate (the verse plus the next one, for lines that cross a verse end)
        Alignment best = null;
        for (int c = 0; c < cands.size() && c < 60; c++) {
            int v = cands.get(c)[0];
            ArrayList<String> vs = new ArrayList<>(), vn = new ArrayList<>();
            addVerse(v, vs, vn);
            if (v + 1 < verseNorm.size() && surah.get(v + 1).equals(surah.get(v))) addVerse(v + 1, vs, vn);
            Alignment a = align(hNorm, vn);
            a.verseShown = vs;
            if (best == null || a.score > best.score) best = a;
        }
        if (best == null) return null;

        // 3. strict enough?
        int heardInSpan = best.hEnd - best.hStart;
        int verseInSpan = best.vEnd - best.vStart;
        if (best.matched < 4 || best.exact < 2) return null;
        if (best.matched < 0.6 * heardInSpan || heardInSpan < 0.6 * n) return null;
        if (verseInSpan > heardInSpan + 3) return null;   // never fill in a long stretch that wasn't heard

        StringBuilder out = new StringBuilder();
        for (int i = 0; i < best.hStart; i++) out.append(hShown.get(i)).append(' ');
        for (int j = best.vStart; j < best.vEnd; j++) out.append(best.verseShown.get(j)).append(' ');
        for (int i = best.hEnd; i < n; i++) out.append(hShown.get(i)).append(' ');
        String result = out.toString().trim();
        return result.equals(heard.trim()) ? null : result;
    }

    private void addVerse(int v, ArrayList<String> shown, ArrayList<String> norm) {
        for (String s : verseShown.get(v)) shown.add(s);
        for (String s : verseNorm.get(v)) norm.add(s);
    }

    static final class Alignment {
        double score;
        int hStart, hEnd, vStart, vEnd, matched, exact;
        List<String> verseShown;
    }

    private static final double GAP = 0.8, MISMATCH = 0.5;

    /** Local alignment: the best-matching stretch of heard words against a stretch of the verse. */
    static Alignment align(List<String> h, List<String> v) {
        int n = h.size(), m = v.size();
        double[][] dp = new double[n + 1][m + 1];
        byte[][] from = new byte[n + 1][m + 1];   // 0 start, 1 diagonal, 2 skip heard, 3 skip verse
        double bestScore = 0;
        int bi = 0, bj = 0;
        for (int i = 1; i <= n; i++) {
            for (int j = 1; j <= m; j++) {
                double s = sim(h.get(i - 1), v.get(j - 1));
                // a misheard word still sounds like the right one; a different word entirely is not allowed
                double diag = s >= 0.6 ? dp[i - 1][j - 1] + 1 + s : s >= 0.4 ? dp[i - 1][j - 1] - MISMATCH : -1e9;
                double up = dp[i - 1][j] - GAP, left = dp[i][j - 1] - GAP;
                double best = 0;
                byte f = 0;
                if (diag > best) { best = diag; f = 1; }
                if (up > best) { best = up; f = 2; }
                if (left > best) { best = left; f = 3; }
                dp[i][j] = best;
                from[i][j] = f;
                if (best > bestScore) { bestScore = best; bi = i; bj = j; }
            }
        }
        Alignment a = new Alignment();
        a.score = bestScore;
        a.hEnd = bi;
        a.vEnd = bj;
        int i = bi, j = bj;
        while (i > 0 && j > 0 && from[i][j] != 0) {
            byte f = from[i][j];
            if (f == 1) {
                double s = sim(h.get(i - 1), v.get(j - 1));
                if (s >= 0.6) a.matched++;
                if (s == 1) a.exact++;
                i--; j--;
            } else if (f == 2) i--;
            else j--;
        }
        a.hStart = i;
        a.vStart = j;
        // a badly misheard LAST or FIRST word of the line ("دِينُ الْكُرْبِينَ" for "دِينُ الْقَيِّمَةِ"): local alignment
        // stops before it. Only when the verse is already certain (5+ words) and it's the line's very edge, take it too
        if (a.matched >= 5 && a.hEnd == n - 1 && a.vEnd < m && Math.abs(h.get(a.hEnd).length() - v.get(a.vEnd).length()) <= 3) { a.hEnd++; a.vEnd++; }
        if (a.matched >= 5 && a.hStart == 1 && a.vStart > 0 && Math.abs(h.get(0).length() - v.get(a.vStart - 1).length()) <= 3) { a.hStart--; a.vStart--; }
        return a;
    }

    static double sim(String a, String b) {
        double s = AthanFixer.similarity(a, b);
        if (s < 1 && a.length() > 3 && b.length() > 3 && a.charAt(0) == 'و' && b.charAt(0) != 'و') s = Math.max(s, AthanFixer.similarity(a.substring(1), b));
        if (s < 1 && a.length() > 3 && b.length() > 3 && b.charAt(0) == 'و' && a.charAt(0) != 'و') s = Math.max(s, AthanFixer.similarity(a, b.substring(1)));
        return s;
    }

    /** Lookup key: the word without a joined "wa-". */
    private static String key(String n) {
        return n.length() > 3 && n.charAt(0) == 'و' ? n.substring(1) : n;
    }

    /** Letters only, without tashkeel, with the letters Whisper mixes up made the same. */
    static String norm(String t) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= '\u064B' && c <= '\u065F' || c == '\u0670' || c == '\u0640') continue;
            if (c == 'أ' || c == 'إ' || c == 'آ' || c == 'ٱ') c = 'ا';
            else if (c == 'ة') c = 'ه';
            else if (c == 'ى') c = 'ي';
            else if (c == 'ؤ' || c == 'ئ') c = 'ء';
            if (Character.isLetter(c)) sb.append(c);
        }
        return sb.toString();
    }
}
