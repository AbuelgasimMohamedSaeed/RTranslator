/*
 * Live Translator — ask questions about one saved session ("What did he say about zakat?").
 * Answers come only from what was said, with the time it was said.
 */

package nie.translator.rtranslator.live;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import java.io.File;

public class AskActivity extends AppCompatActivity {
    private SessionStore.Session session;
    private String transcript = "";
    private String summary = "";
    private LinearLayout thread;
    private ScrollView scroll;
    private EditText input;
    private volatile boolean asking = false;
    private volatile boolean destroyed = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(0xFF0E1628);
        String path = getIntent().getStringExtra("file");
        if (path == null || !new File(path).exists()) {
            finish();
            return;
        }
        session = SessionStore.read(new File(path));
        transcript = SessionStore.timedTranscript(session);
        File sum = SessionStore.summaryFile(session.file);
        if (sum.exists()) summary = SessionStore.readFile(sum);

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
        TextView kind = Ui.text(this, "ASK THIS SESSION", 12, Ui.GOLD, true);
        kind.setLetterSpacing(0.08f);
        titles.addView(kind);
        titles.addView(Ui.text(this, session.type + "  ·  " + session.subtitle(), 14, Ui.MUTED, false));
        titleRow.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(titleRow);

        scroll = new ScrollView(this);
        thread = new LinearLayout(this);
        thread.setOrientation(LinearLayout.VERTICAL);
        thread.setPadding(dp(16), dp(4), dp(16), dp(16));
        TextView intro = Ui.text(this, "Ask anything about what was said. For example:\n"
                + "•  What did he say about zakat?\n•  ماذا قال عن الصبر؟\n•  Which verses were mentioned?\n\n"
                + "Answers use only this session, with the time it was said.", 15, Ui.MUTED, false);
        intro.setLineSpacing(0, 1.3f);
        intro.setPadding(dp(6), dp(6), dp(6), dp(10));
        thread.addView(intro);
        scroll.addView(thread);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(14), dp(10), dp(14), dp(14));
        bar.setBackgroundColor(0xFF0E1628);
        input = new EditText(this);
        input.setHint("Your question");
        input.setHintTextColor(Ui.DIM);
        input.setTextColor(Ui.TEXT);
        input.setTextSize(16);
        input.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        input.setBackground(Ui.rounded(this, 0xFF141E35, 0xFF2A3656, 22));
        input.setPadding(dp(16), dp(11), dp(16), dp(11));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setMaxLines(4);
        input.setOnEditorActionListener((v, id, e) -> {
            if (id == EditorInfo.IME_ACTION_SEND || (e != null && e.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                send();
                return true;
            }
            return false;
        });
        bar.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        View gap = new View(this);
        bar.addView(gap, new LinearLayout.LayoutParams(dp(10), 1));
        bar.addView(Ui.button(this, "Ask", true, v -> send()));
        root.addView(bar);
        setContentView(root);
        getWindow().setBackgroundDrawable(null);
    }

    private void send() {
        final String q = input.getText().toString().trim();
        if (q.isEmpty() || asking) return;
        if (transcript.length() < 40) {
            Toast.makeText(this, "This session is too short to ask about", Toast.LENGTH_LONG).show();
            return;
        }
        if (OnlineEngine.getKey(this).isEmpty()) {
            Toast.makeText(this, "Needs your Groq key: Setup › Online accuracy", Toast.LENGTH_LONG).show();
            return;
        }
        if (!OnlineEngine.hasInternet(this)) {
            Toast.makeText(this, "No internet. Asking needs a connection.", Toast.LENGTH_LONG).show();
            return;
        }
        asking = true;
        input.setText("");
        addBubble(q, true);
        final TextView answer = addBubble("Looking through the session…", false);
        answer.setTextColor(Ui.MUTED);
        new Thread(() -> {
            String result;
            boolean ok;
            try {
                result = OnlineEngine.ask(getApplicationContext(), transcript, summary, q,
                        m -> runOnUiThread(() -> { if (!destroyed) answer.setText(m); }));
                ok = true;
            } catch (Exception e) {
                result = "Couldn't answer (" + e.getMessage() + "). Try again in a minute.";
                ok = false;
            }
            final String r = result;
            final boolean good = ok;
            runOnUiThread(() -> {
                asking = false;
                if (destroyed) return;
                String clean = r.replace("**", "").replaceAll("(?m)^#+\\s*", "");
                answer.setText(clean);
                answer.setTextColor(good ? Ui.TEXT : Ui.RED);
                Ui.fontFor(answer, clean, false);
                if (good) answer.setOnLongClickListener(v -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Answer", clean));
                    Toast.makeText(this, "Answer copied", Toast.LENGTH_SHORT).show();
                    return true;
                });
                scrollDown();
            });
        }, "ask").start();
    }

    /** Question: small gold bubble on its own line. Answer: a card. */
    private TextView addBubble(String s, boolean question) {
        TextView t = Ui.text(this, s, question ? 15 : 16, question ? Ui.BG : Ui.TEXT, question);
        t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        t.setLineSpacing(0, 1.3f);
        t.setPadding(dp(14), dp(10), dp(14), dp(10));
        t.setBackground(question ? Ui.rounded(this, Ui.GOLD, 0, 16) : Ui.rounded(this, Ui.CARD, 0xFF22304F, 16));
        Ui.fontFor(t, s, question);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                question ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(question ? 14 : 8);
        lp.gravity = question ? Gravity.END : Gravity.START;
        thread.addView(t, lp);
        scrollDown();
        return t;
    }

    private void scrollDown() {
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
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
