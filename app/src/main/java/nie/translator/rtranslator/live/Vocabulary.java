package nie.translator.rtranslator.live;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * Your own names and terms (lecturers, places, course words, Arabic terms) spelled the way they
 * should be written. They are given to Whisper as a hint, so it hears "Ustaz Azhar" instead of
 * "use dad as hard". Kept on the phone only.
 */
public final class Vocabulary {
    private static final String KEY = "vocabulary";
    private static final int MAX_TERMS = 60;

    private Vocabulary() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("live_translator", Context.MODE_PRIVATE);
    }

    public static List<String> all(Context c) {
        List<String> out = new ArrayList<>();
        for (String s : prefs(c).getString(KEY, "").split("\n")) {
            if (!s.trim().isEmpty()) out.add(s.trim());
        }
        return out;
    }

    /** Adds one or more terms (separated by commas or new lines). Returns how many were new. */
    public static int add(Context c, String input) {
        List<String> list = all(c);
        int added = 0;
        for (String s : input.split("[,،\n]")) {
            String t = s.trim().replaceAll("\\s+", " ");
            if (t.isEmpty() || t.length() > 60) continue;
            boolean exists = false;
            for (String x : list) if (x.equalsIgnoreCase(t)) exists = true;
            if (!exists && list.size() < MAX_TERMS) {
                list.add(t);
                added++;
            }
        }
        save(c, list);
        return added;
    }

    public static void remove(Context c, String term) {
        List<String> list = all(c);
        list.remove(term);
        save(c, list);
    }

    private static void save(Context c, List<String> list) {
        prefs(c).edit().putString(KEY, android.text.TextUtils.join("\n", list)).apply();
    }

    /** "Names and terms: A, B, C." or "" — short enough to leave room for the last sentence. */
    public static String forWhisper(Context c) {
        List<String> list = all(c);
        if (list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("Names and terms: ");
        for (int i = 0; i < list.size(); i++) {
            String next = (i > 0 ? ", " : "") + list.get(i);
            if (sb.length() + next.length() > 300) break;
            sb.append(next);
        }
        return sb.append('.').toString();
    }
}
