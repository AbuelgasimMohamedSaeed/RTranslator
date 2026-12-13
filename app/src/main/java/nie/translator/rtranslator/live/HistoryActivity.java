/*
 * Live Translator — History.
 * Every saved session as a card. Tap to open. Press and hold to select several,
 * then copy, share (as .txt files) or delete. Search finds a word in all sessions.
 */

package nie.translator.rtranslator.live;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;

public class HistoryActivity extends AppCompatActivity {
    private final ArrayList<SessionStore.Session> all = new ArrayList<>();
    private final ArrayList<SessionStore.Session> shown = new ArrayList<>();
    private final HashSet<SessionStore.Session> selected = new HashSet<>();
    private String query = "";

    private TextView titleView, emptyView;
    private LinearLayout selectionBar;
    private TextView selectionCount;
    private EditText search;
    private Adapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setPadding(dp(16), dp(8), dp(16), 0);   // side margins (kept: the frame below takes the system-bar insets)

        // header: back · title
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.text(this, "‹", 30, Ui.MUTED, false);
        back.setPadding(0, 0, dp(14), 0);
        back.setOnClickListener(v -> onBackPressed());
        header.addView(back);
        titleView = Ui.text(this, "History", 26, Ui.TEXT, true);
        header.addView(titleView);
        root.addView(header);

        // search
        search = new EditText(this);
        search.setHint("Search all sessions");
        search.setHintTextColor(Ui.DIM);
        search.setTextColor(Ui.TEXT);
        search.setTypeface(Ui.ui(this, false));
        search.setSingleLine(true);
        search.setBackground(Ui.rounded(this, Ui.CARD, Ui.STROKE, 14));
        search.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
        search.setPadding(dp(14), dp(9), dp(14), dp(9));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(10);
        search.setLayoutParams(slp);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                query = s.toString().trim().toLowerCase(Locale.ROOT);
                filter();
            }
        });
        root.addView(search);

        // selection bar (only while selecting)
        selectionBar = new LinearLayout(this);
        selectionBar.setGravity(Gravity.CENTER_VERTICAL);
        selectionBar.setPadding(0, dp(12), 0, 0);
        selectionBar.setVisibility(View.GONE);
        TextView close = Ui.text(this, "✕", 18, Ui.MUTED, false);
        close.setPadding(0, 0, dp(12), 0);
        close.setOnClickListener(v -> clearSelection());
        selectionBar.addView(close);
        selectionCount = Ui.text(this, "", 16, Ui.TEXT, true);
        selectionBar.addView(selectionCount, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        selectionBar.addView(spaced(Ui.chip(this, "Copy", v -> copySelected())));
        selectionBar.addView(spaced(Ui.chip(this, "Share", v -> shareSelected())));
        TextView del = Ui.chip(this, "Delete", v -> deleteSelected());
        del.setTextColor(Ui.RED);
        selectionBar.addView(del);
        root.addView(selectionBar);

        // list
        FrameLayout listBox = new FrameLayout(this);
        RecyclerView list = new RecyclerView(this);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setClipToPadding(false);
        list.setPadding(0, dp(2), 0, dp(24));
        adapter = new Adapter();
        list.setAdapter(adapter);
        listBox.addView(list);
        emptyView = Ui.text(this, "", 15, Ui.DIM, false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(dp(24), dp(48), dp(24), 0);
        listBox.addView(emptyView);
        root.addView(listBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        FrameLayout frame = new FrameLayout(this);   // takes the status/nav bar space, so root keeps its own margins
        frame.setBackgroundColor(Ui.BG);
        frame.setFitsSystemWindows(true);
        frame.addView(root);
        setContentView(frame);
        getWindow().setBackgroundDrawable(null);   // the screen paints its own background
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    private void reload() {
        // reading many long sessions can take a moment: do it in the background so the screen never freezes
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            final ArrayList<SessionStore.Session> loaded = SessionStore.all(app);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                // keep the selection for sessions that still exist (matched by file)
                HashSet<String> keep = new HashSet<>();
                for (SessionStore.Session s : selected) keep.add(s.file.getAbsolutePath());
                all.clear();
                all.addAll(loaded);
                selected.clear();
                for (SessionStore.Session s : all) if (keep.contains(s.file.getAbsolutePath())) selected.add(s);
                filter();
            });
        }).start();
    }

    @Override
    public void onBackPressed() {
        if (!selected.isEmpty()) clearSelection();
        else super.onBackPressed();
    }

    private void filter() {
        shown.clear();
        for (SessionStore.Session s : all) {
            if (query.isEmpty() || s.text.toLowerCase(Locale.ROOT).contains(query)) shown.add(s);
        }
        adapter.notifyDataSetChanged();
        if (all.isEmpty()) emptyView.setText("No sessions yet.\nEvery time you press Start, the session is saved here.");
        else if (shown.isEmpty()) emptyView.setText("Nothing found for “" + query + "”");
        emptyView.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        refreshSelection();
    }

    private void toggle(SessionStore.Session s) {
        if (!selected.remove(s)) selected.add(s);
        adapter.notifyDataSetChanged();
        refreshSelection();
    }

    private void clearSelection() {
        selected.clear();
        adapter.notifyDataSetChanged();
        refreshSelection();
    }

    private void refreshSelection() {
        boolean selecting = !selected.isEmpty();
        selectionBar.setVisibility(selecting ? View.VISIBLE : View.GONE);
        selectionCount.setText(selected.size() + " selected");
        titleView.setText(selecting ? "Select" : "History");
    }

    private ArrayList<SessionStore.Session> selectedInOrder() {
        ArrayList<SessionStore.Session> out = new ArrayList<>();
        for (SessionStore.Session s : all) if (selected.contains(s)) out.add(s);
        return out;
    }

    private void copySelected() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Live Translator", SessionStore.plainText(selectedInOrder())));
        Toast.makeText(this, "Copied " + selected.size() + (selected.size() == 1 ? " session" : " sessions"), Toast.LENGTH_SHORT).show();
        clearSelection();
    }

    private void shareSelected() {
        startActivity(SessionStore.shareIntent(this, selectedInOrder()));
    }

    private void deleteSelected() {
        final ArrayList<SessionStore.Session> list = selectedInOrder();
        Ui.confirmDelete(this, "Delete " + list.size() + (list.size() == 1 ? " session?" : " sessions?"), "This can't be undone.", () -> {
            int n = SessionStore.delete(list);
            Toast.makeText(this, "Deleted " + n, Toast.LENGTH_SHORT).show();
            selected.clear();
            reload();
        });
    }

    private View spaced(View v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        v.setLayoutParams(lp);
        return v;
    }

    private int dp(int v) {
        return Ui.dp(this, v);
    }

    // ------------------------------------------------------------------ cards

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            final LinearLayout card;
            final TextView type, subtitle, preview, check;
            Holder(LinearLayout card, TextView type, TextView subtitle, TextView preview, TextView check) {
                super(card);
                this.card = card; this.type = type; this.subtitle = subtitle; this.preview = preview; this.check = check;
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LinearLayout card = Ui.card(HistoryActivity.this);
            card.setPadding(dp(14), dp(10), dp(14), dp(11));
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            card.setLayoutParams(lp);
            // one line: LECTURE  ·  Thu 10 Dec · 6:19 PM · 1 min   ✓
            LinearLayout top = new LinearLayout(HistoryActivity.this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
            TextView type = Ui.text(HistoryActivity.this, "", 11, Ui.GOLD, true);
            type.setLetterSpacing(0.08f);
            type.setSingleLine(true);
            top.addView(type);
            TextView subtitle = Ui.text(HistoryActivity.this, "", 12, Ui.MUTED, false);
            subtitle.setSingleLine(true);
            subtitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
            subtitle.setPadding(dp(8), 0, 0, 0);
            top.addView(subtitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView check = Ui.text(HistoryActivity.this, "", 15, Ui.GOLD, true);
            top.addView(check);
            card.addView(top);
            TextView preview = Ui.text(HistoryActivity.this, "", 16, Ui.TEXT, false);
            preview.setMaxLines(2);
            preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
            preview.setLineSpacing(0, 1.1f);
            preview.setPadding(0, dp(4), 0, 0);
            card.addView(preview);
            return new Holder(card, type, subtitle, preview, check);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            final SessionStore.Session s = shown.get(position);
            boolean isSelected = selected.contains(s);
            h.type.setText(s.type.toUpperCase(Locale.ROOT));
            h.subtitle.setText("·  " + s.subtitle().replace("  ·  ", " · "));
            String p = s.preview();
            h.preview.setText(p);
            Ui.fontFor(h.preview, p, false);
            h.check.setText(isSelected ? "✓" : "");
            h.card.setBackground(Ui.rounded(HistoryActivity.this, isSelected ? Ui.CARD_SELECTED : Ui.CARD, isSelected ? Ui.GOLD : Ui.STROKE, 16));
            h.card.setOnClickListener(v -> {
                if (!selected.isEmpty()) toggle(s);
                else {
                    Intent i = new Intent(HistoryActivity.this, SessionActivity.class);
                    i.putExtra("file", s.file.getAbsolutePath());
                    startActivity(i);
                }
            });
            h.card.setOnLongClickListener(v -> {
                toggle(s);
                return true;
            });
        }

        @Override
        public int getItemCount() {
            return shown.size();
        }
    }
}
