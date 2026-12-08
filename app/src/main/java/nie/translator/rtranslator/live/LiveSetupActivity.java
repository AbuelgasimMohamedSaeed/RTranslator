/*
 * Live Translator — simple setup screen.
 * Replaces the technical settings page for everyday use: shows in plain words which language packs
 * are ready, whether live translation is in fast mode, and one button for each fix.
 */

package nie.translator.rtranslator.live;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.content.ClipboardManager;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.util.ArrayList;
import java.util.LinkedHashSet;

import nie.translator.rtranslator.Global;
import nie.translator.rtranslator.settings.SettingsActivity;
import nie.translator.rtranslator.tools.CustomLocale;
import nie.translator.rtranslator.voice_translation.neural_networks.translation.Translator;

public class LiveSetupActivity extends AppCompatActivity {
    private static final int BG = Ui.BG, CARD = Ui.CARD, STROKE = Ui.STROKE;
    private static final int TEXT = Ui.TEXT, MUTED = Ui.MUTED, GOOD = Ui.GOOD, WARN = Ui.WARN;

    // the same session types and default languages as the Live screen (only the ones that translate need packs)
    private static final String[][] TYPES = {
            {"KHUTBAH", "ms,ar", "ar"},
            {"LECTURE", "ms,en", "ar"},
            {"FRIENDS", "en,ms", "ar"},
    };

    private Global global;
    private LinearLayout content;
    private boolean refreshing = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        global = (Global) getApplication();
        getWindow().setStatusBarColor(BG);
        ReferenceIndex.preload(getApplicationContext());
        getWindow().setNavigationBarColor(BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFitsSystemWindows(true);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(16), dp(20), dp(32));
        scroll.addView(content);
        setContentView(scroll);
        getWindow().setBackgroundDrawable(null);   // the screen paints its own background
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (global.getTranslator() == null) {
            finish();
            return;
        }
        // packs may have just been downloaded: let the translator pick them up, then redraw
        showLoading();
        refreshing = true;
        global.updateLanguagesAndResources(new Translator.GeneralListener() {
            @Override
            public void onSuccess() {
                runOnUiThread(() -> {
                    refreshing = false;
                    render();
                });
            }

            @Override
            public void onFailure(int[] reasons, long value) {
                runOnUiThread(() -> {
                    refreshing = false;
                    render();
                });
            }
        });
    }

    private void showLoading() {
        content.removeAllViews();
        addHeader();
        TextView t = text("Checking your languages…", 15, MUTED, false);
        t.setPadding(0, dp(24), 0, 0);
        content.addView(t);
    }

    private void addHeader() {
        TextView back = text("‹  Back", 16, MUTED, false);
        back.setPadding(0, dp(4), 0, dp(12));
        back.setOnClickListener(v -> finish());
        content.addView(back);
        content.addView(text("Setup", 30, TEXT, true));
        TextView sub = text("Everything Live Translator needs, in one place.", 15, MUTED, false);
        sub.setPadding(0, dp(4), 0, dp(8));
        content.addView(sub);
    }

    private void render() {
        content.removeAllViews();
        addHeader();

        // ---- 0. Online accuracy ----
        content.addView(onlineCard());

        // ---- Names and terms (Whisper spelling hints) ----
        content.addView(namesCard());

        // ---- Friday khutbah reminder ----
        content.addView(fridayCard());

        // ---- Cheat sheet ----
        content.addView(cheatSheetCard());

        // ---- 1. Language packs ----
        ArrayList<CustomLocale> ready = global.getLanguages(Global.RTranslatorMode.WALKIE_TALKIE_MODE, true);
        LinkedHashSet<String> needed = new LinkedHashSet<>();
        SharedPreferences p = getSharedPreferences("live_translator", MODE_PRIVATE);
        for (String[] type : TYPES) {
            for (String code : p.getString(type[0] + "_spoken", type[1]).split(",")) needed.add(code.trim());
            needed.add(p.getString(type[0] + "_target", type[2]).trim());
        }
        LinearLayout packs = card();
        packs.addView(title(OnlineEngine.isEnabled(this) ? "Offline language packs (backup)" : "Language packs"));
        boolean allReady = true;
        for (String code : needed) {
            if (code.isEmpty()) continue;
            CustomLocale l = CustomLocale.getInstance(code);
            boolean ok = CustomLocale.containsLanguage(ready, l);
            if (!ok) allReady = false;
            TextView row = text((ok ? "✓  " : "⬇  ") + l.getDisplayLanguage() + (ok ? "" : "  — needs download"), 16, ok ? TEXT : WARN, false);
            row.setPadding(0, dp(6), 0, dp(6));
            packs.addView(row);
        }
        packs.addView(note(allReady
                ? "All the languages your session types use are ready."
                : "Missing packs are translated slowly by the backup model, or not at all. Each pack is small (about 20–60 MB)."));
        packs.addView(button(allReady ? "Add more languages" : "Download language packs", !allReady, v -> {
            Intent i = new Intent(this, SettingsActivity.class);
            i.putExtra("startWithMozillaManager", true);
            startActivity(i);
        }));
        content.addView(packs);

        // ---- 2. Speed ----
        boolean fast = global.getTranslationMode() == Translator.MOZILLA || global.isUseMozillaForVoiceTranslation();
        LinearLayout speed = card();
        speed.addView(title("Live translation speed"));
        TextView state = text(fast ? "✓  Fast — the right setting for live subtitles" : "⚠  Slow — live uses the big model", 16, fast ? GOOD : WARN, false);
        state.setPadding(0, dp(6), 0, dp(6));
        speed.addView(state);
        speed.addView(note(fast
                ? "Live subtitles use the light Mozilla models, so they keep up with the speaker."
                : "To fix it: tap below, then either select Performance, or turn ON \"Performance Model for Voice Translation Modes\", then tap Apply."));
        if (!fast) {
            speed.addView(button("Fix speed", true, v -> {
                Intent i = new Intent(this, SettingsActivity.class);
                i.putExtra("startWithModelManager", true);
                startActivity(i);
            }));
        }
        content.addView(speed);

        // ---- Test ----
        LinearLayout test = card();
        test.addView(title("Test translation"));
        test.addView(note("Translates a Malay sentence into Arabic right now, so you know it works before the khutbah or lecture."));
        final TextView result = text("", 16, TEXT, false);
        result.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        result.setPadding(0, 0, 0, dp(12));
        test.addView(result);
        test.addView(button("Test Malay → Arabic", false, v -> runTest(result)));
        content.addView(test);

        // ---- Battery ----
        final android.content.SharedPreferences lp = getSharedPreferences("live_translator", MODE_PRIVATE);
        final boolean dim = lp.getBoolean("dimWhileListening", true);
        LinearLayout battery = card();
        battery.addView(title("Battery"));
        TextView dimState = text(dim ? "✓  Dim the screen while listening: on" : "○  Dim the screen while listening: off", 16, dim ? GOOD : MUTED, false);
        dimState.setPadding(0, dp(6), 0, dp(6));
        battery.addView(dimState);
        battery.addView(note("After 30 seconds without touching, the screen dims to save battery. Tap anywhere and it's bright again. "
                + "Online mode also uses less battery than offline, because the heavy work runs on Groq instead of your phone."));
        battery.addView(button(dim ? "Turn dimming off" : "Turn dimming on", false, v -> {
            lp.edit().putBoolean("dimWhileListening", !dim).apply();
            render();
        }));
        content.addView(battery);

        // ---- 3. Advanced ----
        LinearLayout adv = card();
        adv.addView(title("Advanced settings"));
        adv.addView(note("Translation models, speech engine and other technical options. You don't need these for normal use."));
        adv.addView(button("Open advanced settings", false, v -> startActivity(new Intent(this, SettingsActivity.class))));
        TextView classic = button("Classic modes (conversation, walkie-talkie)", false,
                v -> startActivity(new Intent(this, nie.translator.rtranslator.voice_translation.VoiceTranslationActivity.class)));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(10);
        adv.addView(classic, clp);
        content.addView(adv);
    }

    private LinearLayout onlineCard() {
        LinearLayout card = card();
        card.addView(title("Online accuracy"));
        final String saved = OnlineEngine.getKey(this);
        final boolean on = OnlineEngine.isEnabled(this);
        TextView state;
        if (saved.isEmpty()) {
            state = text("○  Off — paste your free Groq key to turn it on", 16, WARN, false);
        } else if (on) {
            state = text("✓  On — key saved (…" + saved.substring(Math.max(0, saved.length() - 4)) + ")", 16, GOOD, false);
        } else {
            state = text("○  Paused — key saved, online mode switched off", 16, MUTED, false);
        }
        state.setPadding(0, dp(6), 0, dp(6));
        card.addView(state);
        card.addView(note("With internet, speech goes to the large Whisper model and a large AI translator: it understands Malay, English and Arabic by itself and is far more accurate. "
                + "Without internet it falls back to the offline models. Uses about 2 MB of data per minute; the audio is sent to Groq."));

        final EditText input = new EditText(this);
        input.setHint("gsk_…  paste key here");
        input.setHintTextColor(0xFF5C6678);
        input.setTextColor(TEXT);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF0F141B);
        bg.setStroke(dp(1), 0xFF2A3444);
        bg.setCornerRadius(dp(12));
        input.setBackground(bg);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        input.setLayoutParams(lp);
        card.addView(input);

        final TextView result = text("", 15, MUTED, false);
        result.setPadding(0, 0, 0, dp(10));

        card.addView(spaced(button("Paste from clipboard", false, v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence clip = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                input.setText(clip == null ? "" : clip.toString().trim());
            }
        })));
        card.addView(spaced(button("Save and test", true, v -> {
            final String key = input.getText().toString().trim().isEmpty() ? saved : input.getText().toString().trim();
            if (key.isEmpty()) {
                result.setTextColor(WARN);
                result.setText("Paste the key first.");
                return;
            }
            result.setTextColor(MUTED);
            result.setText("Testing the key…");
            new Thread(() -> {
                final String error = OnlineEngine.testKey(key);
                runOnUiThread(() -> {
                    if (error == null) {
                        OnlineEngine.setKey(this, key);
                        OnlineEngine.setEnabled(this, true);
                        result.setTextColor(GOOD);
                        result.setText("✓ Key works. Online mode is on.");
                        main().postDelayed(this::render, 1200);
                    } else {
                        result.setTextColor(WARN);
                        result.setText("✗ " + error);
                    }
                });
            }).start();
        })));
        card.addView(result);
        if (!saved.isEmpty()) {
            card.addView(button(on ? "Switch online mode off" : "Switch online mode on", false, v -> {
                OnlineEngine.setEnabled(this, !on);
                render();
            }));
        }
        return card;
    }

    /** A quiet Friday reminder that opens the app in Khutbah mode, with a "Start listening" button. */
    private LinearLayout fridayCard() {
        LinearLayout card = card();
        card.addView(title("Friday reminder"));
        final boolean on = KhutbahReminder.isOn(this);
        card.addView(note(on
                ? "On: every Friday at " + KhutbahReminder.timeLabel(this) + ", a silent reminder. Tap it to open in Khutbah mode, or press Start listening."
                : "A silent reminder every Friday before the khutbah. Tap it and the app opens in Khutbah mode, ready to start."));
        card.addView(spaced(button(on ? "Turn off" : "Turn on", !on, v -> {
            if (!on && android.os.Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 801);
            }
            KhutbahReminder.set(getApplicationContext(), !on, KhutbahReminder.minutes(this));
            render();
        })));
        if (on) {
            card.addView(spaced(button("Change time (" + KhutbahReminder.timeLabel(this) + ")", false, v -> {
                int m = KhutbahReminder.minutes(this);
                new android.app.TimePickerDialog(this, (picker, h, min) -> {
                    KhutbahReminder.set(getApplicationContext(), true, h * 60 + min);
                    render();
                }, m / 60, m % 60, false).show();
            })));
        }
        return card;
    }

    /** Names and terms Whisper should spell correctly: lecturers, places, course words. Tap one to remove it. */
    private LinearLayout namesCard() {
        LinearLayout card = card();
        card.addView(title("Names and terms"));
        card.addView(note("Lecturer names, places and course words, written the right way. "
                + "The app gives them to the speech engine as a hint, so it catches them even in a strong accent. Tap one to remove it."));
        java.util.List<String> terms = Vocabulary.all(this);
        if (terms.isEmpty()) {
            TextView none = text("None yet. Example: Ustaz Azhar Idrus, Masjid Negara, usul fiqh", 14, MUTED, false);
            none.setPadding(0, 0, 0, dp(10));
            card.addView(none);
        } else {
            com.google.android.material.chip.ChipGroup group = new com.google.android.material.chip.ChipGroup(this);
            group.setChipSpacingHorizontal(dp(8));
            for (final String term : terms) {
                TextView chip = text(term + "  ×", 14, TEXT, false);
                chip.setBackground(Ui.rounded(this, 0xFF1A2540, 0xFF2A3656, 16));
                chip.setPadding(dp(12), dp(7), dp(12), dp(7));
                chip.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
                chip.setOnClickListener(v -> {
                    Vocabulary.remove(getApplicationContext(), term);
                    render();
                });
                group.addView(chip);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(12);
            card.addView(group, lp);
        }
        card.addView(spaced(button("Add names or terms", true, v -> {
            final EditText input = new EditText(this);
            input.setHint("Separate with commas");
            input.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
            LinearLayout box = new LinearLayout(this);
            box.setPadding(dp(22), dp(8), dp(22), 0);
            box.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            new androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Add names or terms")
                    .setMessage("Write them the way they should appear, e.g. Dr. Fauzi, Kuliyyah, maqasid shariah")
                    .setView(box)
                    .setPositiveButton("Save", (d, w) -> {
                        Vocabulary.add(getApplicationContext(), input.getText().toString());
                        render();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        })));
        return card;
    }

    private LinearLayout cheatSheetCard() {
        LinearLayout card = card();
        card.addView(title("Cheat sheet"));
        CheatSheet sheet = CheatSheet.get(this);
        StringBuilder topics = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> t : sheet.topics().entrySet()) {
            topics.append("•  ").append(capitalize(t.getKey())).append("  —  ").append(t.getValue()).append("\n");
        }
        TextView count = text("✓  " + sheet.size() + " lines in " + sheet.topics().size() + " topics", 16, GOOD, false);
        count.setPadding(0, dp(6), 0, dp(4));
        card.addView(count);
        TextView list = text(topics.toString().trim(), 14, TEXT, false);
        list.setLineSpacing(0, 1.3f);
        list.setPadding(0, dp(4), 0, dp(4));
        card.addView(list);
        String when = sheet.isFromGithub()
                ? "Latest from GitHub, " + new java.text.SimpleDateFormat("d MMM, h:mm a", java.util.Locale.US).format(new java.util.Date(sheet.updatedAt()))
                : "Built-in copy (opens the newest from GitHub when online)";
        card.addView(note(when + ".\nEvery mode uses it: for each sentence, only the lines that match what was said are sent to the translator."));
        TextView ref = text(ReferenceIndex.ready()
                ? "✓  Quran (all 6,236 verses) + Bukhari, Muslim, Nawawi 40, Hadith Qudsi — " + ReferenceIndex.size() + " texts"
                : "Quran and hadith: loading…", 14, ReferenceIndex.ready() ? GOOD : MUTED, false);
        ref.setPadding(0, 0, 0, dp(4));
        card.addView(ref);
        card.addView(note("Used only to check the spelling of Arabic that was actually said, when about 5 words in a row match. It never adds words."));

        final TextView status = text("", 15, MUTED, false);
        status.setPadding(0, 0, 0, dp(10));
        card.addView(spaced(button("Update now", false, v -> {
            status.setTextColor(MUTED);
            status.setText("Downloading the newest cheat sheet…");
            new Thread(() -> {
                final String error = CheatSheet.refresh(getApplicationContext());
                runOnUiThread(() -> {
                    if (error == null) render();
                    else { status.setTextColor(WARN); status.setText("✗ " + error); }
                });
            }).start();
        })));
        card.addView(spaced(button("Add a word", true, v -> showAddWord())));
        card.addView(status);
        return card;
    }

    private void showAddWord() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(8), dp(22), 0);
        final EditText heard = new EditText(this);
        heard.setHint("How it sounds (e.g. akidah, aqidah)");
        final EditText meaning = new EditText(this);
        meaning.setHint("Correct translation (e.g. العقيدة)");
        meaning.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        box.addView(heard);
        box.addView(meaning);
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Add a word")
                .setMessage("Saved on this phone and used in every mode. To add it for good, tell Claude and it goes into the cheat sheet on GitHub.")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    String h = heard.getText().toString().trim();
                    String m = meaning.getText().toString().trim();
                    if (h.isEmpty() || m.isEmpty()) return;
                    CheatSheet.addMyWord(getApplicationContext(), h, m);
                    render();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private android.os.Handler mainHandler;

    private android.os.Handler main() {
        if (mainHandler == null) mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        return mainHandler;
    }

    private View spaced(View v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        v.setLayoutParams(lp);
        return v;
    }

    private void runTest(TextView result) {
        if (OnlineEngine.usable(this)) {   // test the online translator
            result.setTextColor(MUTED);
            result.setText("Translating online “Selamat pagi, apa khabar semua?” …");
            final long start = System.currentTimeMillis();
            new Thread(() -> {
                try {
                    final String out = OnlineEngine.translate(this, "Selamat pagi, apa khabar semua?", "Malay", "Arabic", "", false, "", "");
                    runOnUiThread(() -> {
                        result.setTextColor(GOOD);
                        result.setText("✓  " + out + "\n(online, " + (System.currentTimeMillis() - start) + " ms)");
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        result.setTextColor(WARN);
                        result.setText("✗  Online failed: " + e.getMessage() + "\nSend me a screenshot of this.");
                    });
                }
            }).start();
            return;
        }
        CustomLocale ms = CustomLocale.getInstance("ms");
        CustomLocale ar = CustomLocale.getInstance("ar");
        ArrayList<CustomLocale> ready = global.getLanguages(Global.RTranslatorMode.WALKIE_TALKIE_MODE, true);
        CustomLocale msReady = null, arReady = null;
        for (CustomLocale l : ready) {
            if (l.equalsLanguage(ms)) msReady = l;
            if (l.equalsLanguage(ar)) arReady = l;
        }
        if (msReady == null || arReady == null) {
            result.setTextColor(WARN);
            result.setText("Can't test: " + (msReady == null ? "Malay " : "") + (arReady == null ? "Arabic " : "") + "pack not installed.");
            return;
        }
        result.setTextColor(MUTED);
        result.setText("Translating “Selamat pagi, apa khabar semua?” …");
        final long start = System.currentTimeMillis();
        global.getTranslator().translate("Selamat pagi, apa khabar semua?", msReady, arReady, 1, false, Global.RTranslatorMode.WALKIE_TALKIE_MODE, new Translator.TranslateListener() {
            @Override
            public void onTranslatedText(String textToTranslate, String translatedText, String[] synonyms, long resultID, boolean isFinal, ResultType resultType, CustomLocale inputLanguage, CustomLocale outputLanguage) {
                if (!isFinal) return;
                runOnUiThread(() -> {
                    result.setTextColor(GOOD);
                    result.setText("✓  " + translatedText + "\n(" + (System.currentTimeMillis() - start) + " ms)");
                });
            }

            @Override
            public void onFailure(int[] reasons, long value) {
                runOnUiThread(() -> {
                    result.setTextColor(WARN);
                    result.setText("✗  Failed: " + LiveActivity.errorNames(reasons) + "\nSend me a screenshot of this.");
                });
            }
        });
    }

    // ---- small UI helpers ----

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(16), dp(18), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setStroke(dp(1), STROKE);
        bg.setCornerRadius(dp(18));
        c.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(16);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView title(String s) {
        TextView t = text(s, 18, TEXT, true);
        t.setPadding(0, 0, 0, dp(6));
        return t;
    }

    private TextView note(String s) {
        TextView t = text(s, 14, MUTED, false);
        t.setLineSpacing(0, 1.2f);
        t.setPadding(0, dp(6), 0, dp(12));
        return t;
    }

    private TextView button(String s, boolean primary, View.OnClickListener click) {
        TextView b = text(s, 16, primary ? BG : TEXT, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = primary
                ? new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{Ui.GOLD, Ui.GOLD_DARK})
                : new GradientDrawable();
        if (!primary) {
            bg.setColor(0xFF1A212C);
            bg.setStroke(dp(1), 0xFF2A3444);
        }
        bg.setCornerRadius(dp(26));
        b.setBackground(bg);
        b.setOnClickListener(click);
        return b;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Ui.ui(this, bold));
        return t;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
