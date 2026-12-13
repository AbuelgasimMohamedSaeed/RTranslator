/*
 * Live Translator — saved sessions (History).
 * Each session is a .txt file in the app's files/live_sessions folder, written line by line while listening:
 *
 *   Live Translator — Mon 7 Dec 2026, 11:20 AM
 *   Friday khutbah: Malay + Arabic → Arabic
 *
 *   [11:20:05 AM] translation
 *       (ms) original
 *
 *   [11:20:11 AM] original (when nothing was translated)
 */

package nie.translator.rtranslator.live;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import androidx.core.content.FileProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

public class SessionStore {
    public static final String AUTHORITY = "com.gasim.livetranslator.provider";

    public static class Line {
        public final String time, translation, original, language;
        Line(String time, String translation, String original, String language) {
            this.time = time; this.translation = translation; this.original = original; this.language = language;
        }
        public String copyText() {
            if (original == null || original.isEmpty() || original.equals(translation)) return translation;
            return translation + "\n(" + original + ")";
        }
    }

    public static class Session {
        public final File file;
        public String type = "Session";
        public String languages = "";
        public Date date;
        public int minutes = 0;
        public final ArrayList<Line> lines = new ArrayList<>();
        public String text = "";
        Session(File file) { this.file = file; }

        public String preview() {
            for (Line l : lines) if (!l.translation.startsWith("⋯")) return withoutSpeaker(l.translation);
            return "(empty)";
        }

        public String subtitle() {
            String d = date != null ? new SimpleDateFormat("EEE d MMM  ·  h:mm a", Locale.US).format(date) : file.getName();
            return d + (minutes > 0 ? "  ·  " + minutes + " min" : "");
        }
    }

    public static File dir(Context c) {
        File d = new File(c.getFilesDir(), "live_sessions");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** All sessions, newest first. */
    public static ArrayList<Session> all(Context c) {
        ArrayList<Session> list = new ArrayList<>();
        File[] files = dir(c).listFiles();
        if (files == null) return list;
        Arrays.sort(files, (a, b) -> b.getName().compareTo(a.getName()));
        for (File f : files) {
            if (!f.getName().endsWith(".txt")) continue;
            Session s = read(f);
            if (!s.lines.isEmpty()) list.add(s);   // a session with nothing in it isn't shown
        }
        return list;
    }

    /** "● 2  Hello" → "Hello" (for the one-line preview on a History card). */
    static String withoutSpeaker(String t) {
        return t.replaceFirst("^● \\d+\\s+", "");
    }

    public static Session read(File f) {
        Session s = new Session(f);
        s.text = readFile(f);
        try {
            s.date = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).parse(f.getName().substring(0, 19));
        } catch (Exception ignored) {}
        String[] blocks = s.text.replace("\r", "").split("\n\n");
        for (int i = 0; i < blocks.length; i++) {
            String b = blocks[i].trim();
            if (b.isEmpty()) continue;
            if (i == 0 && b.startsWith("Live Translator")) {
                String[] head = b.split("\n");
                if (head.length > 1) {
                    int colon = head[1].indexOf(':');
                    s.type = colon > 0 ? head[1].substring(0, colon).trim() : head[1].trim();
                    s.languages = colon > 0 ? head[1].substring(colon + 1).trim() : "";
                }
                continue;
            }
            String[] rows = b.split("\n");
            String first = rows[0];
            String time = "";
            if (first.startsWith("[") && first.indexOf(']') > 0) {
                time = first.substring(1, first.indexOf(']'));
                first = first.substring(first.indexOf(']') + 1).trim();
            }
            String original = "", lang = "";
            if (rows.length > 1 && !rows[1].trim().startsWith("[spelling")) {
                String r = rows[1].trim();
                if (r.startsWith("(") && r.indexOf(')') > 0) {
                    lang = r.substring(1, r.indexOf(')'));
                    original = r.substring(r.indexOf(')') + 1).trim();
                } else {
                    original = r;
                }
            }
            if (first.startsWith("⋯")) first = "⋯ skipped some speech to keep up";
            first = first.replaceFirst("^Speaker (\\d+): ", "● $1  ");   // same label as on the live screen
            s.lines.add(new Line(time, first, original, lang));
        }
        // length = first to last timestamp
        try {
            SimpleDateFormat t = new SimpleDateFormat("h:mm:ss a", Locale.US);
            String a = null, z = null;
            for (Line l : s.lines) if (!l.time.isEmpty()) { if (a == null) a = l.time; z = l.time; }
            if (a != null) {
                long diff = t.parse(z).getTime() - t.parse(a).getTime();
                if (diff < 0) diff += 24L * 3600 * 1000;
                s.minutes = (int) Math.max(1, Math.round(diff / 60000.0));
            }
        } catch (Exception ignored) {}
        return s;
    }

    /** Text for copying several sessions. */
    public static String plainText(ArrayList<Session> sessions) {
        StringBuilder sb = new StringBuilder();
        for (Session s : sessions) {
            if (sb.length() > 0) sb.append("\n\n────────\n\n");
            sb.append(s.text.trim());
        }
        return sb.toString();
    }

    /** Share as real .txt files (WhatsApp, Telegram, email, Drive…). */
    public static Intent shareIntent(Context c, ArrayList<Session> sessions) {
        ArrayList<Uri> uris = new ArrayList<>();
        for (Session s : sessions) uris.add(FileProvider.getUriForFile(c, AUTHORITY, s.file));
        Intent i;
        if (uris.size() == 1) {
            i = new Intent(Intent.ACTION_SEND);
            i.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        } else {
            i = new Intent(Intent.ACTION_SEND_MULTIPLE);
            i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_SUBJECT, "Live Translator");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return Intent.createChooser(i, "Share");
    }

    public static int delete(ArrayList<Session> sessions) {
        int n = 0;
        for (Session s : sessions) {
            if (s.file.delete()) n++;
            summaryFile(s.file).delete();   // its AI summary goes too
        }
        return n;
    }

    /** Where a session's AI summary is kept (next to the sessions, in its own folder). */
    public static File summaryFile(File session) {
        File dir = new File(session.getParentFile().getParentFile(), "live_summaries");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, session.getName());
    }

    /** The session as plain text for the summary: one subtitle per line. */
    public static String transcript(Session s) {
        StringBuilder sb = new StringBuilder();
        for (Line l : s.lines) {
            if (l.translation == null || l.translation.startsWith("⋯")) continue;
            sb.append(l.translation).append('\n');
        }
        return sb.toString().trim();
    }

    /** Like transcript(), but with the time of each line, so answers can point to when something was said. */
    public static String timedTranscript(Session s) {
        StringBuilder sb = new StringBuilder();
        for (Line l : s.lines) {
            if (l.translation == null || l.translation.startsWith("⋯")) continue;
            if (!l.time.isEmpty()) sb.append('[').append(l.time).append("] ");
            sb.append(l.translation).append('\n');
        }
        return sb.toString().trim();
    }

    static void writeFile(File f, String text) {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** Copies a session into Downloads/LiveTranslator. */
    public static boolean exportToDownloads(Context c, File file) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, "LiveTranslator_" + file.getName());
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LiveTranslator");
            Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return false;
            try (OutputStream out = c.getContentResolver().openOutputStream(uri)) {
                if (out == null) return false;
                out.write(readFile(file).getBytes(StandardCharsets.UTF_8));
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static String readFile(File file) {
        try (InputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    static boolean hasArabic(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= 0x0600 && ch <= 0x06FF) return true;
        }
        return false;
    }
}
