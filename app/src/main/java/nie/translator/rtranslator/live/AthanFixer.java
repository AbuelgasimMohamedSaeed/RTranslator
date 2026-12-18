package nie.translator.rtranslator.live;

import java.util.ArrayList;
import java.util.List;

/**
 * The athan and iqamah are fixed words, but Whisper gets them wrong when the muezzin stretches the voice
 * ("أشهد أن محمد ربنا", "هيا على الصلاة", a "شكرا" invented in the pauses).
 * When we're clearly hearing an athan, each line is snapped to the exact phrase it's closest to.
 * Outside an athan nothing is touched, so khutbah sentences like "وأشهد أن محمداً عبده ورسوله" stay as said.
 */
final class AthanFixer {

    static final String TAKBIR_2 = "الله أكبر، الله أكبر";
    static final String TAKBIR = "الله أكبر";
    static final String SHAHADA_1 = "أشهد أن لا إله إلا الله";
    static final String SHAHADA_2 = "أشهد أنّ محمداً رسول الله";
    static final String HAYYA_SALAH = "حيّ على الصلاة";
    static final String HAYYA_FALAH = "حيّ على الفلاح";
    static final String FAJR = "الصلاة خير من النوم";
    static final String IQAMAH = "قد قامت الصلاة";
    static final String TAHLIL = "لا إله إلا الله";

    private static final String[] PHRASES = {TAKBIR_2, TAKBIR, SHAHADA_1, SHAHADA_2, HAYYA_SALAH, HAYYA_FALAH, FAJR, IQAMAH, TAHLIL};
    // phrases only an athan/iqamah has: hearing one of these starts "athan mode"
    private static final String[] ATHAN_ONLY = {TAKBIR_2, HAYYA_SALAH, HAYYA_FALAH, FAJR, IQAMAH};

    private static final long ATHAN_WINDOW_MS = 90_000;   // an athan line every few seconds; 90 s of nothing = it's over
    private long athanUntil = 0;
    private String lastPhrase = "";
    boolean snapped;   // the last fix() returned an athan phrase (its repeats are real, not Whisper stuttering)

    /** Result: the corrected text, or null to drop the line (a broken tail or an invented word). */
    String fix(String text, long now) {
        snapped = false;
        List<String> words = words(text);
        if (words.isEmpty()) return text;

        String best = null;
        double bestScore = 0;
        for (String p : PHRASES) {
            double s = score(words, words(p));
            if (s > bestScore) { bestScore = s; best = p; }
        }
        boolean inAthan = now < athanUntil;

        // an athan-only phrase heard clearly: the athan has started
        if (!inAthan && best != null && bestScore >= 0.8 && isAthanOnly(best)) {
            inAthan = true;
        }
        if (!inAthan) return text;

        if (best != null && bestScore >= 0.55) {
            athanUntil = now + ATHAN_WINDOW_MS;
            lastPhrase = best;
            snapped = true;
            return best;
        }
        // the rest of a phrase that was cut in two ("رسول الله" after "أشهد أن محمد…"): already shown
        if (words.size() <= 3 && !lastPhrase.isEmpty() && isTail(words, words(lastPhrase))) return null;
        // a word or two that isn't in the athan ("شكرا", "Terima kasih") is Whisper inventing in a pause
        if (words.size() <= 2) return null;
        // a real sentence: the athan is over
        athanUntil = 0;
        lastPhrase = "";
        return text;
    }

    private static boolean isAthanOnly(String p) {
        for (String a : ATHAN_ONLY) if (a.equals(p)) return true;
        return false;
    }

    /** How well the heard words match a phrase (0..1): words matched in order, judged from both sides. */
    static double score(List<String> heard, List<String> phrase) {
        int n = heard.size(), m = phrase.size();
        double[][] dp = new double[n + 1][m + 1];
        for (int i = 1; i <= n; i++) {
            for (int j = 1; j <= m; j++) {
                double sim = similarity(heard.get(i - 1), phrase.get(j - 1));
                double take = sim >= 0.6 ? dp[i - 1][j - 1] + sim : 0;
                dp[i][j] = Math.max(take, Math.max(dp[i - 1][j], dp[i][j - 1]));
            }
        }
        double matched = dp[n][m];
        return Math.min(matched / n, matched / m) * 0.5 + (matched / Math.max(n, m)) * 0.5;
    }

    /** True if the heard words are the last words of the phrase. */
    static boolean isTail(List<String> heard, List<String> phrase) {
        if (heard.size() >= phrase.size()) return false;
        int off = phrase.size() - heard.size();
        for (int i = 0; i < heard.size(); i++) {
            if (similarity(heard.get(i), phrase.get(off + i)) < 0.75) return false;
        }
        return true;
    }

    static double similarity(String a, String b) {
        if (a.equals(b)) return 1;
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int c = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + c);
            }
            int[] t = prev; prev = cur; cur = t;
        }
        return 1.0 - (double) prev[b.length()] / Math.max(a.length(), b.length());
    }

    /** Arabic words without marks and with the letters Whisper mixes up made the same. */
    static List<String> words(String t) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= '\u064B' && c <= '\u065F' || c == '\u0670' || c == '\u0640') continue;   // tashkeel, tatweel
            if (c == 'أ' || c == 'إ' || c == 'آ' || c == 'ٱ') c = 'ا';
            else if (c == 'ة') c = 'ه';
            else if (c == 'ى') c = 'ي';
            sb.append(Character.isLetter(c) ? c : ' ');
        }
        List<String> out = new ArrayList<>();
        for (String w : sb.toString().trim().split("\\s+")) {
            if (w.isEmpty()) continue;
            if (w.equals("هيا")) w = "حي";   // "hayya" is often written هيا
            if (w.length() > 3 && w.endsWith("ا") && w.startsWith("محمد")) w = "محمد";   // محمدا = محمد
            out.add(w);
        }
        return out;
    }
}
