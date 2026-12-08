package nie.translator.rtranslator.live;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.text.TextPaint;

import androidx.core.content.res.ResourcesCompat;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Locale;

import nie.translator.rtranslator.R;

/** A saved session as a clean PDF (notes) or an SRT file (subtitles for a video). */
public final class SessionExport {
    private SessionExport() {
    }

    // ------------------------------------------------------------------ SRT

    /** SRT subtitles: times count from the first line, each line shows until the next one (2 to 7 seconds). */
    public static String srt(SessionStore.Session s) {
        SimpleDateFormat f = new SimpleDateFormat("h:mm:ss a", Locale.US);
        long start = -1;
        java.util.ArrayList<long[]> times = new java.util.ArrayList<>();
        java.util.ArrayList<String> texts = new java.util.ArrayList<>();
        for (SessionStore.Line l : s.lines) {
            if (l.time.isEmpty() || l.translation.startsWith("⋯")) continue;
            long t;
            try {
                t = f.parse(l.time).getTime();
            } catch (Exception e) {
                continue;
            }
            if (start < 0) start = t;
            long rel = t - start;
            if (rel < 0) rel += 24L * 3600 * 1000;   // went past midnight
            times.add(new long[]{rel, 0});
            texts.add(l.translation);
        }
        for (int i = 0; i < times.size(); i++) {
            long from = times.get(i)[0];
            long next = i + 1 < times.size() ? times.get(i + 1)[0] : from + 5000;
            times.get(i)[1] = Math.max(from + 2000, Math.min(next, from + 7000));
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < times.size(); i++) {
            sb.append(i + 1).append('\n')
                    .append(stamp(times.get(i)[0])).append(" --> ").append(stamp(times.get(i)[1])).append('\n')
                    .append(texts.get(i)).append("\n\n");
        }
        return sb.toString();
    }

    private static String stamp(long ms) {
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60, ms % 1000);
    }

    // ------------------------------------------------------------------ PDF

    /** A4 pages: title, date, then each subtitle with the original speech under it in grey. */
    public static byte[] pdf(Context c, SessionStore.Session s) throws Exception {
        final int pageW = 595, pageH = 842, margin = 48, width = pageW - 2 * margin;
        Typeface naskh = null;
        try {
            naskh = ResourcesCompat.getFont(c, R.font.naskh);
        } catch (Exception ignored) {
        }
        TextPaint title = paint(22, 0xFF0A1020, Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        TextPaint meta = paint(11, 0xFF7A7F8C, Typeface.DEFAULT);
        TextPaint time = paint(9, 0xFFA8873E, Typeface.DEFAULT);
        TextPaint main = paint(13, 0xFF111111, Typeface.DEFAULT);
        TextPaint mainAr = paint(15, 0xFF111111, naskh != null ? naskh : Typeface.DEFAULT);
        TextPaint orig = paint(10, 0xFF6B7080, Typeface.DEFAULT);
        TextPaint origAr = paint(12, 0xFF6B7080, naskh != null ? naskh : Typeface.DEFAULT);

        PdfDocument doc = new PdfDocument();
        int pageNo = 1;
        PdfDocument.Page page = doc.startPage(new PdfDocument.PageInfo.Builder(pageW, pageH, pageNo).create());
        Canvas canvas = page.getCanvas();
        float y = margin;
        y = draw(canvas, layout(s.type, title, width), margin, y) + 4;
        y = draw(canvas, layout(s.subtitle() + (s.languages.isEmpty() ? "" : "  ·  " + s.languages), meta, width), margin, y) + 6;
        canvas.drawRect(margin, y, margin + 40, y + 2, gold());
        y += 18;

        for (SessionStore.Line l : s.lines) {
            boolean ar = SessionStore.hasArabic(l.translation);
            StaticLayout t = layout(l.time, time, width);
            StaticLayout m = layout(l.translation, ar ? mainAr : main, width);
            StaticLayout o = null;
            if (!l.original.isEmpty() && !l.original.equals(l.translation)) {
                o = layout(l.original, SessionStore.hasArabic(l.original) ? origAr : orig, width);
            }
            float need = t.getHeight() + m.getHeight() + (o != null ? o.getHeight() + 2 : 0) + 14;
            if (y + need > pageH - margin) {   // next page
                footer(canvas, pageNo, pageW, pageH, meta);
                doc.finishPage(page);
                pageNo++;
                page = doc.startPage(new PdfDocument.PageInfo.Builder(pageW, pageH, pageNo).create());
                canvas = page.getCanvas();
                y = margin;
            }
            if (!l.time.isEmpty()) y = draw(canvas, t, margin, y) + 1;
            y = draw(canvas, m, margin, y) + 2;
            if (o != null) y = draw(canvas, o, margin, y);
            y += 12;
        }
        footer(canvas, pageNo, pageW, pageH, meta);
        doc.finishPage(page);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        doc.writeTo(out);
        doc.close();
        return out.toByteArray();
    }

    private static TextPaint paint(float size, int color, Typeface tf) {
        TextPaint p = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);
        p.setTextSize(size);
        p.setColor(color);
        p.setTypeface(tf);
        return p;
    }

    private static TextPaint gold() {
        TextPaint p = new TextPaint();
        p.setColor(0xFFD4AF5F);
        return p;
    }

    /** Arabic lines run right-to-left by themselves (first strong character decides). */
    private static StaticLayout layout(String text, TextPaint p, int width) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), p, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .setLineSpacing(0, 1.15f)
                .build();
    }

    private static float draw(Canvas c, StaticLayout l, float x, float y) {
        c.save();
        c.translate(x, y);
        l.draw(c);
        c.restore();
        return y + l.getHeight();
    }

    private static void footer(Canvas c, int page, int w, int h, TextPaint p) {
        String s = "Live Translator  ·  " + page;
        c.drawText(s, w - 48 - p.measureText(s), h - 24, p);
    }

    // ------------------------------------------------------------------ saving

    /** Saves into Downloads › LiveTranslator. Android 10+. */
    public static boolean saveToDownloads(Context c, String name, String mime, byte[] data) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LiveTranslator");
            Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return false;
            try (OutputStream out = c.getContentResolver().openOutputStream(uri)) {
                if (out == null) return false;
                out.write(data);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** "LiveTranslator_2026-12-08_20-30-00" from the session file name. */
    public static String baseName(SessionStore.Session s) {
        String n = s.file.getName();
        int dot = n.lastIndexOf('.');
        return "LiveTranslator_" + (dot > 0 ? n.substring(0, dot) : n);
    }
}
