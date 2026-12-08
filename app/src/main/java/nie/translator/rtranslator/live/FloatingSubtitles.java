package nie.translator.rtranslator.live;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The latest subtitle in a small floating bar over other apps (YouTube, a live stream…), shown only
 * while you are outside Live Translator and it is listening. Drag it up or down; tap it to open the app;
 * × hides it for this session.
 */
@SuppressLint("StaticFieldLeak")   // views use the application context, removed on hide()
public final class FloatingSubtitles {
    private static LinearLayout bar;
    private static TextView text;
    private static WindowManager.LayoutParams params;
    private static boolean closedThisSession = false;

    private FloatingSubtitles() {
    }

    public static boolean allowed(Context c) {
        return Settings.canDrawOverlays(c);
    }

    public static boolean enabled(Context c) {
        return c.getSharedPreferences("live_translator", Context.MODE_PRIVATE).getBoolean("floating", false);
    }

    public static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences("live_translator", Context.MODE_PRIVATE).edit().putBoolean("floating", on).apply();
        if (!on) hide(c);
    }

    /** Android's "Display over other apps" page for this app. */
    public static Intent permissionIntent(Context c) {
        return new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + c.getPackageName()));
    }

    /** A new session: the bar may show again even if × was pressed last time. */
    public static void newSession() {
        closedThisSession = false;
    }

    @SuppressLint("ClickableViewAccessibility")   // the touch listener drags; tap is handled as a click
    public static void show(Context ctx, String latest) {
        Context c = ctx.getApplicationContext();
        if (bar != null || closedThisSession || !enabled(c) || !allowed(c)) return;
        WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;

        bar = new LinearLayout(c);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(c, 14);
        bar.setPadding(pad, dp(c, 10), dp(c, 6), dp(c, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE60A1020);
        bg.setCornerRadius(dp(c, 18));
        bg.setStroke(dp(c, 1), 0x66D4AF5F);
        bar.setBackground(bg);
        bar.setElevation(dp(c, 8));

        text = new TextView(c);
        text.setTextColor(Ui.TEXT);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        text.setMaxLines(3);
        text.setEllipsize(android.text.TextUtils.TruncateAt.START);   // keep the newest words visible
        text.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        text.setLineSpacing(0, 1.15f);
        setText(c, latest);
        bar.addView(text, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        TextView close = new TextView(c);
        close.setText("×");
        close.setTextColor(Ui.MUTED);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        close.setPadding(dp(c, 12), 0, dp(c, 8), 0);
        close.setOnClickListener(v -> {
            closedThisSession = true;
            hide(c);
        });
        bar.addView(close);

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        int margin = dp(c, 12);
        params.x = 0;
        params.y = c.getSharedPreferences("live_translator", Context.MODE_PRIVATE)
                .getInt("floatingY", c.getResources().getDisplayMetrics().heightPixels * 2 / 3);
        params.horizontalMargin = 0;
        bar.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // drag up and down; a short tap opens the app
        final float[] down = new float[2];
        final boolean[] moved = new boolean[1];
        bar.setOnTouchListener((v, e) -> {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = e.getRawY();
                    down[1] = params.y;
                    moved[0] = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dy = e.getRawY() - down[0];
                    if (Math.abs(dy) > dp(c, 6)) moved[0] = true;
                    params.y = Math.max(0, (int) (down[1] + dy));
                    try {
                        wm.updateViewLayout(bar, params);
                    } catch (Exception ignored) {
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (moved[0]) {
                        c.getSharedPreferences("live_translator", Context.MODE_PRIVATE).edit().putInt("floatingY", params.y).apply();
                    } else {
                        Intent open = new Intent(c, LiveActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                        try {
                            c.startActivity(open);
                        } catch (Exception ignored) {
                        }
                    }
                    return true;
            }
            return false;
        });

        LinearLayout holder = new LinearLayout(c);   // side margins around the bar
        holder.setPadding(margin, 0, margin, 0);
        holder.addView(bar);
        try {
            wm.addView(holder, params);
            bar.setTag(holder);
        } catch (Exception e) {
            bar = null;
            text = null;
        }
    }

    public static void update(Context c, String latest) {
        if (text != null) setText(c, latest);
    }

    private static void setText(Context c, String s) {
        String shown = s == null || s.isEmpty() ? "Listening…" : s;
        text.setText(shown);
        Ui.fontFor(text, shown, false);
    }

    public static void hide(Context ctx) {
        if (bar == null) return;
        WindowManager wm = (WindowManager) ctx.getApplicationContext().getSystemService(Context.WINDOW_SERVICE);
        Object holder = bar.getTag();
        try {
            if (wm != null && holder instanceof View) wm.removeView((View) holder);
        } catch (Exception ignored) {
        }
        bar = null;
        text = null;
    }

    private static int dp(Context c, int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }
}
