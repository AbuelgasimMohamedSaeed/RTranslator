/*
 * Live Translator — one saved session.
 * Translation big, original small under it. Tap lines to select them and copy just those.
 * Top: Copy all · Share · Save to Downloads · Delete.
 */

package nie.translator.rtranslator.live;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.util.ArrayList;
import java.util.TreeSet;

public class SessionActivity extends AppCompatActivity {
    private SessionStore.Session session;
    private final TreeSet<Integer> picked = new TreeSet<>();
    private LinearLayout copyBar;
    private TextView copyLabel;
    private RecyclerView.Adapter<?> adapter;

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

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setFitsSystemWindows(true);

        // header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(20), dp(12), dp(20), dp(4));
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.text(this, "‹", 30, Ui.MUTED, false);
        back.setPadding(0, 0, dp(14), 0);
        back.setOnClickListener(v -> finish());
        titleRow.addView(back);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView type = Ui.text(this, session.type.toUpperCase(java.util.Locale.ROOT), 12, Ui.GOLD, true);
        type.setLetterSpacing(0.08f);
        titles.addView(type);
        titles.addView(Ui.text(this, session.subtitle(), 15, Ui.MUTED, false));
        titleRow.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        final android.widget.ImageView dots = Ui.icon(this, nie.translator.rtranslator.R.drawable.ic_lt_dots, Ui.GOLD, 26);
        dots.setPadding(dp(2), dp(2), dp(2), dp(2));
        dots.setOnClickListener(v -> showMenu(dots));
        titleRow.addView(dots);
        header.addView(titleRow);

        TextView hint = Ui.text(this, "Tap lines to select them", 12, Ui.DIM, false);
        hint.setPadding(0, dp(2), 0, 0);
        header.addView(hint);
        root.addView(header);

        // lines
        RecyclerView list = new RecyclerView(this);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setClipToPadding(false);
        list.setPadding(dp(12), dp(4), dp(12), dp(24));
        adapter = new LinesAdapter();
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        // copy bar for picked lines
        copyBar = new LinearLayout(this);
        copyBar.setGravity(Gravity.CENTER_VERTICAL);
        copyBar.setPadding(dp(20), dp(12), dp(20), dp(16));
        copyBar.setBackgroundColor(0xFF0E1628);
        copyBar.setVisibility(View.GONE);
        TextView clear = Ui.text(this, "✕", 18, Ui.MUTED, false);
        clear.setPadding(0, 0, dp(14), 0);
        clear.setOnClickListener(v -> { picked.clear(); adapter.notifyDataSetChanged(); refreshCopyBar(); });
        copyBar.addView(clear);
        copyLabel = Ui.text(this, "", 15, Ui.TEXT, true);
        copyBar.addView(copyLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        copyBar.addView(Ui.button(this, "Copy", true, v -> copyPicked()));
        root.addView(copyBar);

        setContentView(root);
        getWindow().setBackgroundDrawable(null);   // the screen paints its own background
    }

    /** Three dots, top right: Copy, Share, Download, then Delete in red. */
    private void showMenu(View anchor) {
        final ArrayList<SessionStore.Session> one = new ArrayList<>();
        one.add(session);
        Ui.menu(anchor,
                new Ui.MenuItem(nie.translator.rtranslator.R.drawable.ic_lt_spark, "AI summary", "Main points, verses, what to do", 0, () ->
                        startActivity(new android.content.Intent(this, SummaryActivity.class).putExtra("file", session.file.getAbsolutePath()))),
                new Ui.MenuItem(nie.translator.rtranslator.R.drawable.ic_lt_chat, "Ask this session", "e.g. What did he say about zakat?", 0, () ->
                        startActivity(new android.content.Intent(this, AskActivity.class).putExtra("file", session.file.getAbsolutePath()))),
                new Ui.MenuItem(nie.translator.rtranslator.R.drawable.ic_lt_copy, "Copy", "The whole session", 0, () -> copy(session.text.trim(), "Copied")),
                new Ui.MenuItem(nie.translator.rtranslator.R.drawable.ic_lt_share, "Share", "As a .txt file", 0, () -> startActivity(SessionStore.shareIntent(this, one))),
                new Ui.MenuItem(nie.translator.rtranslator.R.drawable.ic_lt_download, "Download", "Text, PDF or subtitles (SRT)", 0, this::showDownload),
                null,
                new Ui.MenuItem(nie.translator.rtranslator.R.drawable.ic_lt_trash, "Delete", null, Ui.RED, this::confirmDelete));
    }

    /** Download as: Text, PDF (clean notes) or SRT (subtitles for a video). Saved in Downloads › LiveTranslator. */
    private void showDownload() {
        LinearLayout[] box = new LinearLayout[1];
        final android.app.Dialog sheet = Ui.sheet(this, "Download as", box);
        box[0].addView(Ui.pressCard(this, nie.translator.rtranslator.R.drawable.ic_lt_doc, "PDF", "Clean notes to read or print", false, () -> {
            sheet.dismiss();
            save("pdf");
        }));
        box[0].addView(gap());
        box[0].addView(Ui.pressCard(this, nie.translator.rtranslator.R.drawable.ic_lt_layers, "Subtitles (SRT)", "Put the translation on a video", false, () -> {
            sheet.dismiss();
            save("srt");
        }));
        box[0].addView(gap());
        box[0].addView(Ui.pressCard(this, nie.translator.rtranslator.R.drawable.ic_lt_download, "Text (.txt)", "Everything, with the original speech", false, () -> {
            sheet.dismiss();
            save("txt");
        }));
        sheet.show();
    }

    private View gap() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(10)));
        return v;
    }

    private void save(final String kind) {
        Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        final Context app = getApplicationContext();
        new Thread(() -> {
            boolean ok;
            try {
                String name = SessionExport.baseName(session);
                if (kind.equals("pdf")) {
                    ok = SessionExport.saveToDownloads(app, name + ".pdf", "application/pdf", SessionExport.pdf(this, session));
                } else if (kind.equals("srt")) {
                    ok = SessionExport.saveToDownloads(app, name + ".srt", "application/x-subrip", SessionExport.utf8(SessionExport.srt(session)));
                } else {
                    ok = SessionStore.exportToDownloads(app, session.file);
                }
            } catch (Exception e) {
                ok = false;
            }
            final boolean done = ok;
            runOnUiThread(() -> Toast.makeText(app, done ? "Saved in Downloads › LiveTranslator" : "Couldn't save", Toast.LENGTH_LONG).show());
        }, "export").start();
    }

    private void copyPicked() {
        StringBuilder sb = new StringBuilder();
        for (int i : picked) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(session.lines.get(i).copyText());
        }
        copy(sb.toString(), "Copied " + picked.size() + (picked.size() == 1 ? " line" : " lines"));
        picked.clear();
        adapter.notifyDataSetChanged();
        refreshCopyBar();
    }

    private void copy(String text, String message) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Live Translator", text));
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private void confirmDelete() {
        Ui.confirmDelete(this, "Delete this session?", session.type + " · " + session.subtitle() + ". This can't be undone.", () -> {
            session.file.delete();
            SessionStore.summaryFile(session.file).delete();
            finish();
        });
    }

    private void refreshCopyBar() {
        copyBar.setVisibility(picked.isEmpty() ? View.GONE : View.VISIBLE);
        copyLabel.setText(picked.size() + (picked.size() == 1 ? " line selected" : " lines selected"));
    }

    private int dp(int v) {
        return Ui.dp(this, v);
    }

    private class LinesAdapter extends RecyclerView.Adapter<LinesAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            final LinearLayout row;
            final TextView time, translation, original;
            Holder(LinearLayout row, TextView time, TextView translation, TextView original) {
                super(row);
                this.row = row; this.time = time; this.translation = translation; this.original = original;
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LinearLayout row = new LinearLayout(SessionActivity.this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(12), dp(12), dp(12), dp(12));
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(4);
            row.setLayoutParams(lp);
            TextView time = Ui.text(SessionActivity.this, "", 11, Ui.DIM, false);
            row.addView(time);
            TextView translation = Ui.text(SessionActivity.this, "", 20, Ui.TEXT, false);
            translation.setLineSpacing(0, 1.2f);
            translation.setPadding(0, dp(2), 0, 0);
            row.addView(translation);
            TextView original = Ui.text(SessionActivity.this, "", 14, Ui.MUTED, false);
            original.setPadding(0, dp(4), 0, 0);
            row.addView(original);
            return new Holder(row, time, translation, original);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            final SessionStore.Line l = session.lines.get(position);
            boolean isPicked = picked.contains(position);
            h.time.setText(l.time);
            h.translation.setText(l.translation);
            Ui.fontFor(h.translation, l.translation, false);
            boolean showOriginal = l.original != null && !l.original.isEmpty() && !l.original.equals(l.translation);
            h.original.setVisibility(showOriginal ? View.VISIBLE : View.GONE);
            h.original.setText(l.original);
            Ui.fontFor(h.original, l.original, false);
            h.row.setBackground(isPicked ? Ui.rounded(SessionActivity.this, Ui.CARD_SELECTED, Ui.GOLD, 14) : null);
            h.row.setOnClickListener(v -> {
                int p = h.getAdapterPosition();
                if (p < 0) return;
                if (!picked.remove(p)) picked.add(p);
                notifyItemChanged(p);
                refreshCopyBar();
            });
        }

        @Override
        public int getItemCount() {
            return session.lines.size();
        }
    }
}
