/*
 * Live Translator — AI summary of one saved session.
 * Made once with the Groq key, then kept on the phone. Copy, Share, or make it again.
 */

package nie.translator.rtranslator.live;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import java.io.File;

public class SummaryActivity extends AppCompatActivity {
    private SessionStore.Session session;
    private File summaryFile;
    private TextView body;
    private TextView status;
    private LinearLayout actions;
    private String summary = "";
    private volatile boolean working = false;
    private volatile boolean destroyed = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        String path = getIntent().getStringExtra("file");
        if (path == null || !new File(path).exists()) {
            finish();
            return;
        }
        session = SessionStore.read(new File(path));
        summaryFile = SessionStore.summaryFile(session.file);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setFitsSystemWindows(true);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setPadding(dp(20), dp(12), dp(20), dp(8));
        TextView back = Ui.text(this, "‹", 30, Ui.MUTED, false);
        back.setPadding(0, 0, dp(14), 0);
        back.setOnClickListener(v -> finish());
        titleRow.addView(back);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView kind = Ui.text(this, "AI SUMMARY", 12, Ui.GOLD, true);
        kind.setLetterSpacing(0.08f);
        titles.addView(kind);
        titles.addView(Ui.text(this, session.type + "  ·  " + session.subtitle(), 14, Ui.MUTED, false));
        titleRow.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(titleRow);

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(24));
        LinearLayout card = Ui.card(this);
        status = Ui.text(this, "", 15, Ui.MUTED, false);
        card.addView(status);
        body = Ui.text(this, "", 17, Ui.TEXT, false);
        body.setLineSpacing(0, 1.35f);
        body.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        body.setTextIsSelectable(true);
        card.addView(body);
        content.addView(card);
        TextView note = Ui.text(this, "Made by AI from the subtitles, which can contain mistakes. Check verses and hadith before you quote them.", 12, Ui.DIM, false);
        note.setPadding(dp(6), dp(12), dp(6), 0);
        content.addView(note);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(dp(16), dp(10), dp(16), dp(16));
        actions.setBackgroundColor(0xFF0E1628);
        actions.addView(Ui.button(this, "Make again", false, v -> make()), weight());
        actions.addView(space());
        actions.addView(Ui.button(this, "Share", false, v -> share()), weight());
        actions.addView(space());
        actions.addView(Ui.button(this, "Copy", true, v -> copy()), weight());
        root.addView(actions);
        setContentView(root);
        getWindow().setBackgroundDrawable(null);

        if (summaryFile.exists() && summaryFile.length() > 0) {
            show(SessionStore.readFile(summaryFile));
        } else {
            make();
        }
    }

    private void make() {
        if (working) return;
        String transcript = SessionStore.transcript(session);
        if (transcript.length() < 40) {
            showStatus("This session is too short to summarise.", Ui.WARN);
            return;
        }
        if (OnlineEngine.getKey(this).isEmpty()) {
            showStatus("Needs your Groq key: Setup › Online accuracy.", Ui.WARN);
            return;
        }
        if (!OnlineEngine.hasInternet(this)) {
            showStatus("No internet. The summary needs a connection.", Ui.WARN);
            return;
        }
        working = true;
        actions.setAlpha(0.4f);
        body.setText("");
        showStatus("Reading the session…", Ui.MUTED);
        final String language = SessionStore.hasArabic(transcript) ? "Arabic (Modern Standard Arabic)" : "the same language as the transcript";
        new Thread(() -> {
            String result = null;
            String error = null;
            try {
                result = OnlineEngine.summarize(getApplicationContext(), transcript, language,
                        m -> runOnUiThread(() -> { if (!destroyed && working) showStatus(m, Ui.MUTED); }));
                SessionStore.writeFile(summaryFile, result);
            } catch (Exception e) {
                error = e.getMessage();
            }
            final String r = result;
            final String err = error;
            runOnUiThread(() -> {
                working = false;
                if (destroyed) return;
                actions.setAlpha(1f);
                if (r != null) show(r);
                else showStatus("Couldn't make the summary (" + err + "). Try again in a minute.", Ui.RED);
            });
        }, "summary").start();
    }

    private void show(String text) {
        summary = text.trim();
        status.setVisibility(View.GONE);
        body.setText(format(summary));
        Ui.fontFor(body, summary, false);
    }

    private void showStatus(String s, int color) {
        status.setVisibility(View.VISIBLE);
        status.setText(s);
        status.setTextColor(color);
    }

    /** "## Heading" lines become gold headings; "•" bullets stay as they are. */
    private CharSequence format(String text) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        boolean first = true;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#")) {
                String h = line.replaceFirst("^#+\\s*", "");
                if (!first) sb.append("\n");
                int start = sb.length();
                sb.append(h).append("\n");
                sb.setSpan(new ForegroundColorSpan(Ui.GOLD), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new StyleSpan(Typeface.BOLD), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new RelativeSizeSpan(first ? 1.25f : 1.05f), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                if (line.startsWith("- ") || line.startsWith("* ")) line = "•  " + line.substring(2);
                sb.append(line.replace("**", "")).append("\n");
            }
            first = false;
        }
        return sb;
    }

    private void copy() {
        if (summary.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Summary", plain()));
        Toast.makeText(this, "Summary copied", Toast.LENGTH_SHORT).show();
    }

    private void share() {
        if (summary.isEmpty()) return;
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, plain());
        startActivity(Intent.createChooser(send, "Share summary"));
    }

    private String plain() {
        return summary.replaceAll("(?m)^#+\\s*", "").replace("**", "");
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
    }

    private View space() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(10), 1));
        return v;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        super.onDestroy();
    }
}
