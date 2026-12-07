/*
 * Live Translator — one place for the look: colours, fonts and small building blocks,
 * so every screen (Live, History, Setup) looks the same.
 */

package nie.translator.rtranslator.live;

import android.app.Dialog;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.drawable.ColorDrawable;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.res.ResourcesCompat;

import nie.translator.rtranslator.R;

public final class Ui {
    private Ui() {}

    // deep navy + soft gold
    public static final int BG = 0xFF0A1020;
    public static final int CARD = 0xFF111A2E;
    public static final int CARD_SELECTED = 0xFF1C2440;
    public static final int STROKE = 0xFF1E2A45;
    public static final int GOLD = 0xFFD4AF5F;
    public static final int GOLD_DARK = 0xFFA8873E;
    public static final int TEXT = 0xFFF4EFE3;
    public static final int MUTED = 0xFF8C93A8;
    public static final int DIM = 0xFF6E7690;
    public static final int GOOD = 0xFF3DDC97;
    public static final int WARN = 0xFFF2B544;
    public static final int RED = 0xFFE5566B;

    private static Typeface naskh, ui, uiBold;

    /** Arabic text font (Noto Naskh Arabic). */
    public static Typeface arabic(Context c) {
        if (naskh == null) naskh = ResourcesCompat.getFont(c, R.font.naskh);
        return naskh;
    }

    /** Interface font (Nunito). */
    public static Typeface ui(Context c, boolean bold) {
        if (ui == null) {
            ui = ResourcesCompat.getFont(c, R.font.nunito);
            uiBold = ResourcesCompat.getFont(c, R.font.nunito_semibold);
        }
        return bold ? uiBold : ui;
    }

    /** Picks the right font for a piece of text (Arabic or not). */
    public static void fontFor(TextView t, String text, boolean bold) {
        Context c = t.getContext();
        if (SessionStore.hasArabic(text)) {
            Typeface f = arabic(c);
            t.setTypeface(f, bold ? Typeface.BOLD : Typeface.NORMAL);
        } else {
            t.setTypeface(ui(c, bold));
        }
    }

    public static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density);
    }

    public static TextView text(Context c, String s, int sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(ui(c, bold));
        t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        return t;
    }

    public static GradientDrawable rounded(Context c, int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        if (stroke != 0) g.setStroke(dp(c, 1), stroke);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    public static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(c, 18), dp(c, 16), dp(c, 18), dp(c, 16));
        l.setBackground(rounded(c, CARD, STROKE, 20));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 12);
        l.setLayoutParams(lp);
        return l;
    }

    /** primary = gold filled; otherwise a quiet outlined button. */
    public static TextView button(Context c, String s, boolean primary, View.OnClickListener click) {
        TextView b = text(c, s, 15, primary ? BG : TEXT, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(c, 16), dp(c, 13), dp(c, 16), dp(c, 13));
        if (primary) {
            GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{GOLD, GOLD_DARK});
            g.setCornerRadius(dp(c, 26));
            b.setBackground(g);
        } else {
            b.setBackground(rounded(c, 0xFF151F36, STROKE, 26));
        }
        b.setOnClickListener(click);
        return b;
    }

    /** A small round icon-like button with a symbol. */
    public static TextView chip(Context c, String s, View.OnClickListener click) {
        TextView b = text(c, s, 14, TEXT, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(c, 14), dp(c, 9), dp(c, 14), dp(c, 9));
        b.setBackground(rounded(c, 0xFF151F36, STROKE, 20));
        b.setOnClickListener(click);
        return b;
    }

    // ------------------------------------------------------------------ icons, menus, sheets, dialogs

    public static ImageView icon(Context c, int res, int color, int sizeDp) {
        ImageView v = new ImageView(c);
        v.setImageResource(res);
        if (color != 0) v.setColorFilter(color, PorterDuff.Mode.SRC_IN);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        return v;
    }

    /** One line of a menu: icon, name, optional small text under it. color 0 = normal. */
    public static class MenuItem {
        final int icon; final String title, subtitle; final int color; final Runnable action;
        public MenuItem(int icon, String title, String subtitle, int color, Runnable action) {
            this.icon = icon; this.title = title; this.subtitle = subtitle; this.color = color; this.action = action;
        }
    }

    /** A floating menu under the anchor: items from top to bottom, icon on the left. A null item = divider. */
    public static void menu(View anchor, MenuItem... items) {
        Context c = anchor.getContext();
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(c, 6), 0, dp(c, 6));
        box.setBackground(rounded(c, 0xFF16203A, 0xFF2A3756, 18));
        final PopupWindow popup = new PopupWindow(box, dp(c, 248), ViewGroup.LayoutParams.WRAP_CONTENT, true);
        for (final MenuItem it : items) {
            if (it == null) {
                View line = new View(c);
                line.setBackgroundColor(0xFF2A3756);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1));
                lp.setMargins(dp(c, 16), dp(c, 4), dp(c, 16), dp(c, 4));
                box.addView(line, lp);
                continue;
            }
            LinearLayout row = new LinearLayout(c);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(c, 16), dp(c, 11), dp(c, 16), dp(c, 11));
            row.setBackgroundResource(android.R.drawable.list_selector_background);
            int color = it.color != 0 ? it.color : GOLD;
            row.addView(icon(c, it.icon, color, 20));
            LinearLayout texts = new LinearLayout(c);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(dp(c, 14), 0, 0, 0);
            texts.addView(text(c, it.title, 15, it.color != 0 ? it.color : TEXT, false));
            if (it.subtitle != null && !it.subtitle.isEmpty()) texts.addView(text(c, it.subtitle, 12, MUTED, false));
            row.addView(texts);
            row.setOnClickListener(v -> {
                popup.dismiss();
                v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                if (it.action != null) it.action.run();
            });
            box.addView(row);
        }
        popup.setElevation(dp(c, 12));
        popup.setBackgroundDrawable(new ColorDrawable(0));
        popup.setOutsideTouchable(true);
        popup.showAsDropDown(anchor, -dp(c, 200), dp(c, 2));
    }

    /** A sheet that slides up from the bottom with rounded top corners; returns the dialog and its content box. */
    public static Dialog sheet(Context c, String title, LinearLayout[] contentOut) {
        Dialog d = new Dialog(c);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(c, 18), dp(c, 10), dp(c, 18), dp(c, 26));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF0E1628);
        float r = dp(c, 26);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        bg.setStroke(dp(c, 1), 0xFF2A3756);
        box.setBackground(bg);
        View handle = new View(c);
        handle.setBackground(rounded(c, 0xFF2A3756, 0, 2));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(c, 40), dp(c, 4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(c, 14);
        box.addView(handle, hlp);
        TextView t = text(c, title, 18, TEXT, true);
        t.setPadding(dp(c, 2), 0, 0, dp(c, 6));
        box.addView(t);
        ScrollView scroll = new ScrollView(c);
        scroll.addView(box);
        d.setContentView(scroll);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.setDimAmount(0.65f);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setWindowAnimations(android.R.style.Animation_InputMethod);
        }
        contentOut[0] = box;
        return d;
    }

    /** A card in a sheet that feels like a real button: depth at the bottom, presses in, small vibration. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")   // the touch listener only animates; the click is handled by setOnClickListener
    public static LinearLayout pressCard(Context c, int iconRes, String title, String subtitle, boolean selected, Runnable action) {
        LinearLayout card = new LinearLayout(c);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(c, 14), dp(c, 13), dp(c, 14), dp(c, 13));
        GradientDrawable face = rounded(c, selected ? CARD_SELECTED : 0xFF151F36, selected ? GOLD : STROKE, 18);
        GradientDrawable depth = rounded(c, selected ? 0xFF8C6F2E : 0xFF070C17, 0, 18);
        android.graphics.drawable.LayerDrawable layers = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{depth, face});
        layers.setLayerInset(1, 0, 0, 0, dp(c, 4));
        card.setBackground(layers);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 10);
        card.setLayoutParams(lp);
        LinearLayout iconBox = new LinearLayout(c);
        iconBox.setGravity(Gravity.CENTER);
        iconBox.setBackground(rounded(c, 0xFF1C2846, 0, 12));
        iconBox.addView(icon(c, iconRes, GOLD, 22));
        card.addView(iconBox, new LinearLayout.LayoutParams(dp(c, 42), dp(c, 42)));
        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(c, 14), 0, dp(c, 8), dp(c, 4));
        texts.addView(text(c, title, 15, TEXT, true));
        if (subtitle != null) texts.addView(text(c, subtitle, 12, MUTED, false));
        card.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (selected) card.addView(icon(c, R.drawable.ic_lt_checkcircle, GOLD, 22));
        card.setOnTouchListener((v, e) -> {
            if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) v.animate().scaleX(0.97f).scaleY(0.97f).translationY(dp(c, 2)).setDuration(80).start();
            else if (e.getAction() == android.view.MotionEvent.ACTION_UP || e.getAction() == android.view.MotionEvent.ACTION_CANCEL)
                v.animate().scaleX(1f).scaleY(1f).translationY(0).setDuration(120).start();
            return false;
        });
        card.setOnClickListener(v -> {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
            action.run();
        });
        return card;
    }

    /** "Delete …?" confirmation with a red trash icon, Cancel and Delete. */
    public static void confirmDelete(Context c, String title, String message, Runnable onDelete) {
        final Dialog d = new Dialog(c);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(c, 22), dp(c, 22), dp(c, 22), dp(c, 20));
        box.setBackground(rounded(c, 0xFF16203A, 0xFF2A3756, 22));
        LinearLayout circle = new LinearLayout(c);
        circle.setGravity(Gravity.CENTER);
        circle.setBackground(rounded(c, 0xFF3A1A22, 0, 22));
        circle.addView(icon(c, R.drawable.ic_lt_trash, RED, 22));
        box.addView(circle, new LinearLayout.LayoutParams(dp(c, 44), dp(c, 44)));
        TextView t = text(c, title, 17, TEXT, true);
        t.setPadding(0, dp(c, 14), 0, dp(c, 4));
        box.addView(t);
        box.addView(text(c, message, 13, MUTED, false));
        LinearLayout buttons = new LinearLayout(c);
        buttons.setPadding(0, dp(c, 18), 0, 0);
        TextView cancel = button(c, "Cancel", false, v -> d.dismiss());
        TextView delete = text(c, "Delete", 15, TEXT, true);
        delete.setGravity(Gravity.CENTER);
        delete.setPadding(dp(c, 16), dp(c, 13), dp(c, 16), dp(c, 13));
        delete.setBackground(rounded(c, RED, 0, 26));
        delete.setOnClickListener(v -> { d.dismiss(); onDelete.run(); });
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        half.rightMargin = dp(c, 10);
        buttons.addView(cancel, half);
        buttons.addView(delete, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        box.addView(buttons);
        d.setContentView(box);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0));
            w.setLayout(c.getResources().getDisplayMetrics().widthPixels - dp(c, 56), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }
}
