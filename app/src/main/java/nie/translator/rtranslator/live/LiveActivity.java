/*
 * Live Translator — live subtitles mode, built on top of RTranslator (Apache 2.0).
 *
 * How it works:
 *   1. Recorder listens nonstop and cuts speech into short pieces at pauses (Silero VAD).
 *   2. Each piece goes to Whisper (Recognizer), limited to the 1–2 "expected languages".
 *   3. The text is translated into the target language (Translator), one piece at a time.
 *   4. The translation appears as a new big line; the original goes to the small bottom bar.
 * The mic keeps listening while Whisper and the translator work, so nothing is lost.
 */

package nie.translator.rtranslator.live;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.widget.NestedScrollView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Locale;

import nie.translator.rtranslator.Global;
import nie.translator.rtranslator.LoadingActivity;
import nie.translator.rtranslator.R;
import nie.translator.rtranslator.settings.SettingsActivity;
import nie.translator.rtranslator.tools.CustomLocale;
import nie.translator.rtranslator.tools.ErrorCodes;
import nie.translator.rtranslator.voice_translation.VoiceTranslationActivity;
import nie.translator.rtranslator.voice_translation.neural_networks.NeuralNetworkApiResult;
import nie.translator.rtranslator.voice_translation.neural_networks.translation.Translator;
import nie.translator.rtranslator.voice_translation.neural_networks.voice.Recognizer;
import nie.translator.rtranslator.voice_translation.neural_networks.voice.RecognizerListener;
import nie.translator.rtranslator.voice_translation.neural_networks.voice.RecognizerMultiListener;
import nie.translator.rtranslator.voice_translation.neural_networks.voice.Recorder;

public class LiveActivity extends AppCompatActivity {
    private static final String TAG = "LiveTranslator";
    private static final String PREFS = "live_translator";
    private static final int REQUEST_MIC = 701;

    private static final int PRE_ROLL_MILLIS = 250;         // audio kept from just before speech starts
    // Catch-up: if this many pieces are waiting for Whisper, or this many for the translator,
    // the oldest ones are skipped so the subtitles jump back to what is being said now.
    private static final int MAX_WAITING_FOR_WHISPER = 3;
    private static final int MAX_WAITING_FOR_TRANSLATION = 3;

    private static final String[] JUNK = {   // things Whisper "hears" in silence or noise
            "terima kasih kerana menonton", "terima kasih telah menonton", "terima kasih kerana menonton",
            "thanks for watching", "thank you for watching", "please subscribe", "sila langgan",
            "subtitles by", "subtitle by", "amara.org", "اشتركوا في القناة", "ترجمة نانسي", "شكرا للمشاهدة"
    };

    /**
     * Types of session. Each one remembers its own languages.
     * Timings: maxPiece = never longer than this, softCut = after this, cut at the next breath,
     * pause = a pause this long closes the piece.
     */
    private enum Preset {
        KHUTBAH("Friday khutbah", "Malay with Arabic verses and du'a", "ms,ar", "ar", true, 10000, 6000, 800),
        LECTURE("Lecture", "Lecturer mixing languages", "ms,en", "ar", true, 9000, 5000, 650),
        TRANSCRIPT("Transcript only", "Lecture notes, no translation", "ms,en", "ar", false, 12000, 7000, 700),
        FRIENDS("Friends talking", "Fast, short sentences", "en,ms", "ar", true, 7000, 3500, 500);

        final String title, subtitle, defaultSpoken, defaultTarget;
        final boolean translate;
        final int maxPiece, softCut, pause;

        Preset(String title, String subtitle, String defaultSpoken, String defaultTarget, boolean translate, int maxPiece, int softCut, int pause) {
            this.title = title; this.subtitle = subtitle; this.defaultSpoken = defaultSpoken; this.defaultTarget = defaultTarget;
            this.translate = translate; this.maxPiece = maxPiece; this.softCut = softCut; this.pause = pause;
        }
    }

    // ---- models ----
    private Global global;
    private Recognizer recognizer;
    private Translator translator;
    private Recorder recorder;

    // ---- state ----
    private Preset preset = Preset.LECTURE;
    private ArrayList<CustomLocale> expected = new ArrayList<>();
    private CustomLocale target;
    private boolean listening = false;
    private boolean paused = false;
    // Pieces of speech waiting for Whisper. We send them one at a time so they always come back in order.
    private static class Piece {
        final float[] audio;
        final long capturedAt;
        final ArrayList<CustomLocale> langs;
        Piece(float[] audio, long capturedAt, ArrayList<CustomLocale> langs) {
            this.audio = audio; this.capturedAt = capturedAt; this.langs = langs;
        }
    }
    private final ArrayDeque<Piece> waitingPieces = new ArrayDeque<>();
    private Piece pieceInWhisper = null;
    private final ArrayDeque<Line> translationQueue = new ArrayDeque<>();
    private boolean translating = false;
    private final ArrayList<Line> lines = new ArrayList<>();
    private final StringBuilder originalText = new StringBuilder();
    private String lastOriginal = "";
    private File sessionFile;
    private boolean warnedMissingPack = false;
    private int sessionNumber = 0;
    private File pendingExport;   // session waiting for its last translations before the .txt is exported
    private float textSizeSp = 28f;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clock = new SimpleDateFormat("h:mm:ss a", Locale.US);

    // ---- views ----
    private TextView modeButton, languageButton, menuButton, statusText, lagText, emptyHint, setupBanner;
    private TextView startButton, pauseButton, sessionsButton;
    private TextView originalPreview, originalArrow, originalFull;
    private NestedScrollView originalScroll;
    private View statusDot, originalBar;
    private RecyclerView linesView;
    private LinesAdapter adapter;
    private UpdateChecker updater;
    // online mode: one worker for speech, one for translation, so results stay in order
    private final java.util.concurrent.ExecutorService speechWorker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService translateWorker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean lastPieceOnline = false;
    private boolean skipOnlineOffer = false;

    private class Line {
        final String original;
        final CustomLocale language;
        final long capturedAt;
        final int session;
        String translation;   // null = still translating
        boolean done;
        boolean isMarker;
        boolean untranslated;   // skipped by catch-up: shows the original text

        Line(String original, CustomLocale language, long capturedAt) {
            this.original = original;
            this.language = language;
            this.capturedAt = capturedAt;
            this.session = sessionNumber;
        }
    }

    // =====================================================================================
    // Lifecycle
    // =====================================================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_live);
        global = (Global) getApplication();

        modeButton = findViewById(R.id.live_mode_button);
        languageButton = findViewById(R.id.live_language_button);
        menuButton = findViewById(R.id.live_menu_button);
        statusText = findViewById(R.id.live_status_text);
        lagText = findViewById(R.id.live_lag_text);
        statusDot = findViewById(R.id.live_status_dot);
        emptyHint = findViewById(R.id.live_empty_hint);
        setupBanner = findViewById(R.id.live_setup_banner);
        setupBanner.setOnClickListener(v -> openSettings());
        startButton = findViewById(R.id.live_start_button);
        pauseButton = findViewById(R.id.live_pause_button);
        sessionsButton = findViewById(R.id.live_sessions_button);
        originalBar = findViewById(R.id.live_original_bar);
        originalPreview = findViewById(R.id.live_original_preview);
        originalArrow = findViewById(R.id.live_original_arrow);
        originalFull = findViewById(R.id.live_original_full);
        originalScroll = findViewById(R.id.live_original_scroll);
        linesView = findViewById(R.id.live_lines);

        adapter = new LinesAdapter();
        LinearLayoutManager layoutManager = new LinearLayoutManager(this);
        layoutManager.setStackFromEnd(true);
        linesView.setLayoutManager(layoutManager);
        linesView.setAdapter(adapter);

        loadSettings();
        refreshTopBar();
        setStatus("Ready", 0xFF5C6678);

        modeButton.setOnClickListener(v -> showModeMenu());
        languageButton.setOnClickListener(v -> showLanguageMenu());
        menuButton.setOnClickListener(v -> showMainMenu());
        startButton.setOnClickListener(v -> {
            if (listening) stopListening(); else startListening();
        });
        pauseButton.setOnClickListener(v -> togglePause());
        sessionsButton.setOnClickListener(v -> showSessions());
        originalBar.setOnClickListener(v -> toggleOriginal());
        // tap the status line to re-check the connection now (online/offline)
        statusText.setOnClickListener(v -> refreshConnection());
        lagText.setOnClickListener(v -> refreshConnection());

        updater = new UpdateChecker(this);
        if (savedInstanceState == null) updater.check(false);   // quietly look for a new version on GitHub
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (updater != null) updater.onResume();
        if (modeButton != null) refreshTopBar();   // online mode may have been switched on in Setup
        if (statusText != null && !listening) refreshConnection();
        recognizer = global.getSpeechRecognizer();
        translator = global.getTranslator();
        if (recognizer == null || translator == null) {
            // the app process was restarted: the models must be loaded again
            Intent intent = new Intent(this, LoadingActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(intent);
            finish();
            return;
        }
        refreshSetupBanner();
    }

    /** Warns (and links to the download page) when the translator can't handle the chosen languages yet. */
    private void refreshSetupBanner() {
        if (setupBanner == null || global == null) return;
        if (!preset.translate || target == null || OnlineEngine.isEnabled(this)) {   // online mode needs no packs
            setupBanner.setVisibility(View.GONE);
            return;
        }
        ArrayList<CustomLocale> ready = global.getLanguages(Global.RTranslatorMode.WALKIE_TALKIE_MODE, true);
        ArrayList<String> missing = new ArrayList<>();
        if (!CustomLocale.containsLanguage(ready, target)) missing.add(target.getDisplayLanguage());
        for (CustomLocale l : expected) {
            if (!l.equalsLanguage(target) && !CustomLocale.containsLanguage(ready, l)) missing.add(l.getDisplayLanguage());
        }
        if (missing.isEmpty()) {
            setupBanner.setVisibility(View.GONE);
        } else {
            setupBanner.setText("⚠  Translation pack missing: " + android.text.TextUtils.join(", ", missing)
                    + ".\nTap here to download it.");
            setupBanner.setVisibility(View.VISIBLE);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Android blocks the mic for apps in the background, so we pause instead of recording silence.
        if (listening && !paused && !isChangingConfigurations()) {
            togglePause();
            setStatus("Paused — the app was closed. Tap ▶ to continue", 0xFFE0A100);
        }
    }

    @Override
    protected void onDestroy() {
        speechWorker.shutdownNow();
        translateWorker.shutdownNow();
        if (listening) stopListening();
        if (recorder != null) {
            recorder.destroy();
            recorder = null;
        }
        super.onDestroy();
    }

    // =====================================================================================
    // Listening
    // =====================================================================================

    private void startListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_MIC);
            return;
        }
        if (expected.isEmpty() || (preset.translate && target == null)) {
            Toast.makeText(this, "Choose the languages first", Toast.LENGTH_SHORT).show();
            showLanguageMenu();
            return;
        }
        if (recognizer == null || translator == null) return;

        // internet but no key yet: offer high accuracy before starting (once per Start, until a key is saved)
        if (!skipOnlineOffer && OnlineEngine.getKey(this).isEmpty() && OnlineEngine.hasInternet(this)) {
            showOnlineOffer();
            return;
        }
        skipOnlineOffer = false;

        if (recorder == null) {
            recorder = new Recorder(global, false, voiceCallback, null, global.getVad());
        }
        recorder.setLiveOverrides(preset.maxPiece, preset.pause, PRE_ROLL_MILLIS);
        recorder.setSoftCut(preset.softCut);
        recognizer.addCallback(singleListener);
        recognizer.addMultiCallback(multiListener);

        if (pendingExport != null) exportFinished(pendingExport);

        // fresh session
        lines.clear();
        adapter.notifyDataSetChanged();
        originalText.setLength(0);
        originalFull.setText("");
        originalPreview.setText("");
        lastOriginal = "";
        waitingPieces.clear();
        pieceInWhisper = null;
        translationQueue.clear();   // an old translation still running finishes on its own and is ignored
        sessionNumber++;
        lagText.setText("");
        createSessionFile();

        listening = true;
        paused = false;
        recorder.start();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);   // phone won't lock mid-lecture
        startButton.setText("Stop");
        startButton.setBackgroundResource(R.drawable.live_stop_bg);
        pauseButton.setVisibility(View.VISIBLE);
        pauseButton.setText("❚❚");
        emptyHint.setText("Listening…\nThe first line appears a few seconds after the speaker starts.");
        emptyHint.setVisibility(View.VISIBLE);
        setStatus(listeningLabel(), 0xFF2ECC71);
    }

    private void stopListening() {
        listening = false;
        paused = false;
        if (recorder != null) recorder.stop();
        if (recognizer != null) {
            recognizer.stop();   // drop pieces not yet transcribed
            recognizer.removeCallback(singleListener);
            recognizer.removeMultiCallback(multiListener);
        }
        waitingPieces.clear();
        pieceInWhisper = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        startButton.setText("Start");
        startButton.setBackgroundResource(R.drawable.live_start_bg);
        pauseButton.setVisibility(View.INVISIBLE);
        if (lines.isEmpty()) {
            emptyHint.setText("Nothing was heard. Move the phone closer to the speaker and try again.");
            emptyHint.setVisibility(View.VISIBLE);
            if (sessionFile != null && sessionFile.exists()) sessionFile.delete();   // don't keep empty sessions
            setStatus("Stopped", 0xFF5C6678);
        } else if (translating || !translationQueue.isEmpty()) {
            pendingExport = sessionFile;
            setStatus("Finishing the last lines…", 0xFFE0A100);
        } else {
            exportFinished(sessionFile);
        }
        sessionFile = lines.isEmpty() ? null : sessionFile;
    }

    private void togglePause() {
        if (!listening || recorder == null) return;
        paused = !paused;
        if (paused) {
            recorder.stop();
            pauseButton.setText("▶");
            setStatus("Paused", 0xFFE0A100);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            recorder.start();
            pauseButton.setText("❚❚");
            setStatus(listeningLabel(), 0xFF2ECC71);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MIC) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startListening();
            } else {
                Toast.makeText(this, "The app needs the microphone to listen", Toast.LENGTH_LONG).show();
            }
        }
    }

    // Called on the recorder's thread every time a piece of speech is complete.
    private final Recorder.Callback voiceCallback = new Recorder.SimpleCallback() {
        @Override
        public void onVoice(@NonNull float[] data, int size) {
            super.onVoice(data, size);
            if (!listening || paused || recognizer == null) return;
            if (size < 16000 * 0.4) return;   // shorter than 0.4 s: a cough or a click
            final long capturedAt = System.currentTimeMillis();
            final ArrayList<CustomLocale> langs = new ArrayList<>(expected);
            main.post(() -> {
                if (!listening || paused) return;
                waitingPieces.addLast(new Piece(data, capturedAt, langs));
                if (waitingPieces.size() > MAX_WAITING_FOR_WHISPER) skipAheadWhisper();
                updateBacklog();
                sendNextPiece();
            });
        }
    };

    // =====================================================================================
    // Speech recognition results
    // =====================================================================================

    private final RecognizerListener singleListener = new RecognizerListener() {
        @Override
        public void onSpeechRecognizedResult(String text, String languageCode, double confidenceScore, boolean isFinal) {
            main.post(() -> {
                if (!listening || expected.isEmpty()) return;
                long capturedAt = takePending();
                accept(text, expected.get(0), capturedAt);
            });
        }

        @Override
        public void onError(int[] reasons, long value) {
            main.post(() -> {
                takePending();
                Log.e(TAG, "recognition error " + Arrays.toString(reasons));
            });
        }
    };

    private final RecognizerMultiListener multiListener = new RecognizerMultiListener() {
        @Override
        public void onSpeechRecognizedResult(String text1, String languageCode1, double confidenceScore1, String text2, String languageCode2, double confidenceScore2) {
            main.post(() -> {
                if (!listening || expected.size() < 2) return;
                long capturedAt = takePending();
                chooseBetween(text1, confidenceScore1, text2, confidenceScore2, capturedAt);
            });
        }

        @Override
        public void onError(int[] reasons, long value) {
            main.post(() -> {
                takePending();
                Log.e(TAG, "recognition error " + Arrays.toString(reasons));
            });
        }
    };

    private void sendNextPiece() {
        if (pieceInWhisper != null || waitingPieces.isEmpty() || recognizer == null) return;
        final Piece p = waitingPieces.pollFirst();
        pieceInWhisper = p;
        // safety net: if Whisper never answers for this piece, don't let the whole session freeze
        main.postDelayed(() -> {
            if (pieceInWhisper == p) {
                Log.e(TAG, "Whisper timed out on a piece, moving on");
                takePending();
            }
        }, 30000);
        if (OnlineEngine.usable(this)) {
            sendPieceOnline(p);
            return;
        }
        recognizeOffline(p);
    }

    private void recognizeOffline(Piece p) {
        lastPieceOnline = false;
        if (p.langs.size() >= 2) {
            recognizer.recognize(p.audio, 1, p.langs.get(0).getCode(), p.langs.get(1).getCode());
        } else {
            recognizer.recognize(p.audio, 1, p.langs.get(0).getCode());
        }
    }

    /** Re-checks internet and the Groq key right now and shows Online or Offline. */
    private void refreshConnection() {
        if (OnlineEngine.getKey(this).isEmpty()) {
            setStatus("Offline — no Groq key yet. Tap Start to add it", 0xFF5C6678);
            return;
        }
        if (!OnlineEngine.isEnabled(this)) {
            setStatus("Offline — online mode is switched off in Setup", 0xFF5C6678);
            return;
        }
        setStatus("Checking connection…", 0xFFE0A100);
        final String key = OnlineEngine.getKey(this);
        new Thread(() -> {
            final boolean net = OnlineEngine.hasInternet(this);
            final String error = net ? OnlineEngine.testKey(key) : "no internet";
            main.post(() -> {
                if (error == null) {
                    setStatus(listening ? listeningLabel() : "✓ Online — high accuracy ready", 0xFF2ECC71);
                } else {
                    setStatus("Offline — " + error + ". Using the models in the phone", 0xFFE0A100);
                }
                refreshTopBar();
            });
        }).start();
    }

    /** Asks for the Groq key in one step: paste, it tests, switches online on, and starts listening. */
    private void showOnlineOffer() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("gsk_…  paste your Groq key");
        input.setSingleLine(true);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final TextView status = new TextView(this);
        status.setPadding(0, dp(8), 0, 0);
        status.setTextColor(0xFF8A94A6);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(4), dp(22), 0);
        TextView info = new TextView(this);
        info.setText("You're connected to the internet. Online mode is much more accurate: it understands Malay, English and Arabic by itself and translates with a large AI.\n\nWhenever there's no internet, the app switches to offline by itself.");
        info.setLineSpacing(0, 1.2f);
        info.setPadding(0, 0, 0, dp(12));
        box.addView(info);
        box.addView(input);
        box.addView(status);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Turn on high accuracy?")
                .setView(box)
                .setPositiveButton("Turn on", null)
                .setNeutralButton("Paste", null)
                .setNegativeButton("Offline this time", (d, w) -> {
                    skipOnlineOffer = true;
                    startListening();
                })
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence clip = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                    input.setText(clip == null ? "" : clip.toString().trim());
                }
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                final String key = input.getText().toString().trim();
                if (key.isEmpty()) {
                    status.setText("Copy your key, then tap Paste.");
                    return;
                }
                status.setText("Checking the key…");
                new Thread(() -> {
                    final String error = OnlineEngine.testKey(key);
                    main.post(() -> {
                        if (error == null) {
                            OnlineEngine.setKey(this, key);
                            OnlineEngine.setEnabled(this, true);
                            dialog.dismiss();
                            refreshTopBar();
                            refreshSetupBanner();
                            Toast.makeText(this, "Online mode is on", Toast.LENGTH_SHORT).show();
                            startListening();
                        } else {
                            status.setText("✗ " + error);
                        }
                    });
                }).start();
            });
        });
        dialog.show();
    }

    /** Online mode: Whisper Large on Groq. Detects any language. Falls back to offline if it fails. */
    private void sendPieceOnline(final Piece p) {
        final String prompt = whisperPrompt();
        speechWorker.execute(() -> {
            try {
                final OnlineEngine.Transcript t = OnlineEngine.transcribe(this, p.audio, prompt);
                main.post(() -> {
                    if (pieceInWhisper != p) return;   // timed out or session stopped
                    lastPieceOnline = true;
                    long capturedAt = takePending();
                    if (t.text.isEmpty()) return;
                    // in near-silence Whisper sometimes repeats its hint text back: ignore that
                    if (t.text.length() > 12 && prompt.toLowerCase(Locale.ROOT).contains(t.text.toLowerCase(Locale.ROOT).replaceAll("[.,!?]+$", ""))) return;
                    CustomLocale lang = t.languageCode.isEmpty() ? (expected.isEmpty() ? null : expected.get(0)) : CustomLocale.getInstance(t.languageCode);
                    if (lang == null) return;
                    accept(t.text, lang, capturedAt);
                });
            } catch (final Exception e) {
                main.post(() -> {
                    if (pieceInWhisper != p || !listening) return;
                    Log.e(TAG, "online speech failed: " + e.getMessage());
                    setStatus("Online failed (" + e.getMessage() + ") — using offline", 0xFFE0A100);
                    recognizeOffline(p);   // same piece, offline model
                });
            }
        });
    }

    /** Hints for Whisper: the kind of speech plus the last line, so names and terms stay consistent. */
    private String whisperPrompt() {
        StringBuilder sb = new StringBuilder();
        if (preset == Preset.KHUTBAH) {
            sb.append(asset("islamic/whisper_hints.txt")).append(' ');
        }
        if (!lastOriginal.isEmpty()) {
            String last = lastOriginal.length() > 150 ? lastOriginal.substring(lastOriginal.length() - 150) : lastOriginal;
            sb.append(last);
        }
        return sb.toString().trim();
    }

    /** Too far behind: drop the older waiting pieces and keep only the newest, so we jump back to "now". */
    private void skipAheadWhisper() {
        Piece newest = waitingPieces.pollLast();
        waitingPieces.clear();
        if (newest != null) waitingPieces.addLast(newest);
        addSkipMarker();
    }

    private void addSkipMarker() {
        Line marker = new Line("", null, System.currentTimeMillis());
        marker.translation = "⋯ skipped ahead to keep up";
        marker.done = true;
        marker.isMarker = true;
        lines.add(marker);
        adapter.notifyItemInserted(lines.size() - 1);
        refreshAfterChange();
        writeToSession("[" + clock.format(new Date()) + "] ⋯ (skipped some speech to keep up)\n\n");
    }

    /** Whisper finished the current piece: returns when it was spoken, and sends the next one. */
    private long takePending() {
        long t = pieceInWhisper != null ? pieceInWhisper.capturedAt : System.currentTimeMillis();
        pieceInWhisper = null;
        updateBacklog();
        if (listening) sendNextPiece();
        return t;
    }

    /** Whisper read the piece as both expected languages; keep the one that really matches. */
    private void chooseBetween(String text1, double score1, String text2, double score2, long capturedAt) {
        final CustomLocale lang1 = expected.get(0);
        final CustomLocale lang2 = expected.get(1);
        boolean junk1 = isJunk(text1), junk2 = isJunk(text2);
        if (junk1 && junk2) return;
        if (junk1) { accept(text2, lang2, capturedAt); return; }
        if (junk2) { accept(text1, lang1, capturedAt); return; }

        final NeuralNetworkApiResult r1 = new NeuralNetworkApiResult(text1, score1, true);
        final NeuralNetworkApiResult r2 = new NeuralNetworkApiResult(text2, score2, true);
        translator.detectLanguage(r1, r2, false, new CustomLocale[]{lang1, lang2}, new Translator.DetectMultiLanguageListener() {
            @Override
            public void onDetectedText(NeuralNetworkApiResult first, NeuralNetworkApiResult second, int message) {
                boolean firstOk = first.getLanguage() != null && first.getLanguage().equalsLanguage(lang1);
                boolean secondOk = second.getLanguage() != null && second.getLanguage().equalsLanguage(lang2);
                final String text;
                final CustomLocale lang;
                if (message == ErrorCodes.BOTH_RESULTS_SUCCESS && firstOk != secondOk) {
                    text = firstOk ? r1.getText() : r2.getText();
                    lang = firstOk ? lang1 : lang2;
                } else if (message == ErrorCodes.SECOND_RESULT_FAIL) {
                    text = r1.getText(); lang = lang1;
                } else if (message == ErrorCodes.FIRST_RESULT_FAIL) {
                    text = r2.getText(); lang = lang2;
                } else {
                    boolean useFirst = r1.getConfidenceScore() >= r2.getConfidenceScore();
                    text = useFirst ? r1.getText() : r2.getText();
                    lang = useFirst ? lang1 : lang2;
                }
                main.post(() -> accept(text, lang, capturedAt));
            }

            @Override
            public void onFailure(int[] reasons, long value) {
                boolean useFirst = r1.getConfidenceScore() >= r2.getConfidenceScore();
                main.post(() -> accept(useFirst ? r1.getText() : r2.getText(), useFirst ? lang1 : lang2, capturedAt));
            }
        });
    }

    /** A clean piece of text in a known language: show it and send it to the translator. */
    private void accept(String text, CustomLocale language, long capturedAt) {
        if (!listening || text == null) return;
        text = text.trim();
        if (isJunk(text)) return;
        if (text.equalsIgnoreCase(lastOriginal) && text.length() < 40) return;   // Whisper repeating itself
        lastOriginal = text;

        Line line = new Line(text, language, capturedAt);
        addOriginal(line);

        if (!preset.translate || (target != null && language.equalsLanguage(target))) {
            line.translation = text;   // nothing to translate
            finishLine(line);
        } else {
            lines.add(line);
            adapter.notifyItemInserted(lines.size() - 1);
            refreshAfterChange();
            translationQueue.addLast(line);
            // too far behind: show the oldest waiting lines untranslated (original text) and move on
            while (translationQueue.size() > MAX_WAITING_FOR_TRANSLATION) {
                Line old = translationQueue.pollFirst();
                old.translation = old.original;
                old.untranslated = true;
                finishLine(old);
            }
            translateNext();
        }
    }

    // =====================================================================================
    // Translation (one at a time, in order)
    // =====================================================================================

    private void translateNext() {
        if (translating || translationQueue.isEmpty() || translator == null) return;
        final Line line = translationQueue.pollFirst();
        translating = true;
        if (OnlineEngine.usable(this)) {
            translateOnline(line);
            return;
        }
        translateOffline(line);
    }

    private void translateOnline(final Line line) {
        final String context = recentOriginals(line, 3);
        final String glossary = islamicGlossaryFor(line.original + "\n" + context);   // every session type, only the matching entries
        final String source = englishName(line.language);
        final String targetName = englishName(target);
        final boolean khutbah = preset == Preset.KHUTBAH;
        translateWorker.execute(() -> {
            try {
                final String out = OnlineEngine.translate(this, line.original, source, targetName, context, khutbah, glossary);
                main.post(() -> {
                    translating = false;
                    line.translation = out;
                    finishLine(line);
                    translateNext();
                });
            } catch (final Exception e) {
                main.post(() -> {
                    Log.e(TAG, "online translation failed: " + e.getMessage());
                    setStatus("Online translation failed (" + e.getMessage() + ") — using offline", 0xFFE0A100);
                    translateOffline(line);   // translating stays true until the offline result arrives
                });
            }
        });
    }

    private final java.util.HashMap<String, String> assetCache = new java.util.HashMap<>();

    /** Reads a text file shipped inside the app (assets), once. */
    private String asset(String path) {
        String cached = assetCache.get(path);
        if (cached != null) return cached;
        String text = "";
        try (java.io.InputStream in = getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            text = out.toString("UTF-8").trim();
        } catch (IOException e) {
            Log.e(TAG, "missing asset " + path);
        }
        assetCache.put(path, text);
        return text;
    }

    private ArrayList<String[]> glossaryEntries;   // {section, line}

    /**
     * Picks from the Islamic cheat sheet only what matches this speech, so each request stays small
     * (the free Groq plan limits how much text can be sent per minute).
     * Terms (sections 1–2) are sent when their Malay or English word is heard;
     * the standard Arabic phrases, verses and hadith (3–5) when Arabic is heard.
     */
    private String islamicGlossaryFor(String speech) {
        if (glossaryEntries == null) {
            glossaryEntries = new ArrayList<>();
            int section = 0;
            for (String l : asset("islamic/glossary.txt").split("\n")) {
                String t = l.trim();
                if (t.startsWith("## ")) {
                    try { section = Integer.parseInt(t.substring(3, 4)); } catch (Exception ignored) {}
                    continue;
                }
                if (t.isEmpty() || t.startsWith("#")) continue;
                glossaryEntries.add(new String[]{String.valueOf(section), t});
            }
        }
        String lower = " " + speech.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}' -]", " ") + " ";
        boolean arabicHeard = speech.matches("(?s).*[\\u0600-\\u06FF].*")
                || lower.matches("(?s).*\\b(allah|bismillah|alhamdulillah|subhanallah|inna|innallah|ya ayyuha|yaa ayyuha|taqwa|rasul|sallallahu|wa ?alaihi|astaghfirullah|ayat|surah|hadis|hadith|firman|sabda)\\b.*");
        StringBuilder sb = new StringBuilder();
        for (String[] e : glossaryEntries) {
            int section = Integer.parseInt(e[0]);
            if (section >= 3) {
                if (arabicHeard) sb.append(e[1]).append('\n');
                continue;
            }
            String[] cols = e[1].split("\\|");
            boolean match = false;
            for (int i = 0; i < cols.length - 1 && !match; i++) {   // Malay and English columns, not the Arabic one
                for (String term : cols[i].split("/")) {
                    String k = term.trim().toLowerCase(Locale.ROOT);
                    if (k.length() >= 3 && lower.contains(" " + k + " ") || (k.length() >= 5 && lower.contains(k))) {
                        match = true;
                        break;
                    }
                }
            }
            if (match) sb.append(e[1]).append('\n');
        }
        return sb.toString().trim();
    }

    /** "ar" -> "Arabic". (CustomLocale.getDisplayLanguage(Locale) has a bug and always returns the given locale's name.) */
    private static String englishName(CustomLocale l) {
        String name = Locale.forLanguageTag(l.getCode()).getDisplayLanguage(Locale.ENGLISH);
        return name == null || name.isEmpty() ? l.getCode() : name;
    }

    /** The originals said just before this line, as context for the translator. */
    private String recentOriginals(Line line, int count) {
        StringBuilder sb = new StringBuilder();
        int index = lines.indexOf(line);
        for (int i = Math.max(0, index - count); i >= 0 && i < index; i++) {
            Line l = lines.get(i);
            if (l.isMarker) continue;
            sb.append(l.original).append('\n');
        }
        return sb.toString().trim();
    }

    private void translateOffline(final Line line) {
        translating = true;
        translator.translate(line.original, line.language, target, 1, false, Global.RTranslatorMode.WALKIE_TALKIE_MODE, new Translator.TranslateListener() {
            @Override
            public void onTranslatedText(String textToTranslate, String translatedText, String[] synonyms, long resultID, boolean isFinal, ResultType resultType, CustomLocale inputLanguage, CustomLocale outputLanguage) {
                main.post(() -> {
                    line.translation = translatedText;
                    if (isFinal) {
                        translating = false;
                        finishLine(line);
                        translateNext();
                    } else {
                        notifyLineChanged(line);
                    }
                });
            }

            @Override
            public void onFailure(int[] reasons, long value) {
                main.post(() -> {
                    translating = false;
                    boolean missingPack = false;
                    for (int r : reasons) if (r == ErrorCodes.ERROR_LANGUAGE_NOT_SUPPORTED) missingPack = true;
                    if (missingPack && !warnedMissingPack) {
                        warnedMissingPack = true;
                        new AlertDialog.Builder(LiveActivity.this)
                                .setTitle("Language pack missing")
                                .setMessage("The translator for " + line.language.getDisplayLanguage() + " → " + target.getDisplayLanguage()
                                        + " isn't downloaded yet. I'll show the original text for now.\n\nDownload it in ⋮ › Setup.")
                                .setPositiveButton("OK", null)
                                .show();
                    }
                    line.translation = line.original;
                    line.untranslated = true;
                    if (!missingPack) {
                        String why = errorNames(reasons);
                        Log.e(TAG, "translation failed: " + why);
                        setStatus("Translation failed (" + why + ") — showing original", 0xFFE0475B);
                    }
                    finishLine(line);
                    translateNext();
                });
            }
        });
    }

    private void finishLine(Line line) {
        line.done = true;
        if (line.session != sessionNumber) return;   // from a session that was already closed
        int index = lines.indexOf(line);
        if (index < 0) {
            lines.add(line);
            adapter.notifyItemInserted(lines.size() - 1);
        } else {
            adapter.notifyItemChanged(index);
        }
        refreshAfterChange();
        long lag = System.currentTimeMillis() - line.capturedAt;
        lagText.setText(String.format(Locale.US, "~%.1fs after speech", lag / 1000f));
        appendToSession(line);
        if (!listening && pendingExport != null && !translating && translationQueue.isEmpty()) {
            exportFinished(pendingExport);
        }
    }

    private void exportFinished(File file) {
        pendingExport = null;
        boolean exported = file != null && exportToDownloads(file);
        setStatus(exported ? "Saved to Downloads › LiveTranslator" : "Saved — open ☰ to see it", 0xFF5C6678);
    }

    private void notifyLineChanged(Line line) {
        if (line.session != sessionNumber) return;
        int index = lines.indexOf(line);
        if (index >= 0) adapter.notifyItemChanged(index);
    }

    private void refreshAfterChange() {
        emptyHint.setVisibility(lines.isEmpty() ? View.VISIBLE : View.GONE);
        if (lines.size() > 1) adapter.notifyItemChanged(lines.size() - 2);   // previous line becomes dim
        linesView.scrollToPosition(Math.max(0, lines.size() - 1));
    }

    private void updateBacklog() {
        if (!listening || paused) return;
        int waiting = waitingPieces.size() + translationQueue.size();
        if (waiting >= 3) setStatus("Catching up (" + waiting + " pieces waiting)", 0xFFE0A100);
        else setStatus(listeningLabel(), 0xFF2ECC71);
    }

    // =====================================================================================
    // Original transcript bar
    // =====================================================================================

    private void addOriginal(Line line) {
        if (originalText.length() > 0) originalText.append("\n\n");
        originalText.append(line.original);
        originalFull.setText(originalText);
        originalPreview.setText(line.original);
        if (originalScroll.getVisibility() == View.VISIBLE) {
            originalScroll.post(() -> originalScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void toggleOriginal() {
        boolean open = originalScroll.getVisibility() != View.VISIBLE;
        originalScroll.setVisibility(open ? View.VISIBLE : View.GONE);
        originalPreview.setVisibility(open ? View.INVISIBLE : View.VISIBLE);
        originalArrow.setText(open ? "▾" : "▴");
        if (open) originalScroll.post(() -> originalScroll.fullScroll(View.FOCUS_DOWN));
    }

    // =====================================================================================
    // Menus
    // =====================================================================================

    private void showModeMenu() {
        if (listening) {
            Toast.makeText(this, "Stop first to change the type", Toast.LENGTH_SHORT).show();
            return;
        }
        final Preset[] all = Preset.values();
        String[] items = new String[all.length];
        int selected = 0;
        for (int i = 0; i < all.length; i++) {
            items[i] = all[i].title + "\n" + all[i].subtitle;
            if (all[i] == preset) selected = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("Session type")
                .setSingleChoiceItems(items, selected, (d, which) -> {
                    preset = all[which];
                    prefs().edit().putString("preset", preset.name()).apply();
                    loadLanguages();
                    refreshTopBar();
                    refreshSetupBanner();
                    d.dismiss();
                })
                .show();
    }

    private void showLanguageMenu() {
        if (listening) {
            Toast.makeText(this, "Stop first to change languages", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = preset.translate
                ? new String[]{"Languages being spoken (up to 2)", "Translate into", "Download more languages"}
                : new String[]{"Languages being spoken (up to 2)", "Download more languages"};
        new AlertDialog.Builder(this)
                .setTitle("Languages")
                .setItems(items, (d, which) -> {
                    String chosen = items[which];
                    if (chosen.startsWith("Languages being")) pickExpectedLanguages();
                    else if (chosen.startsWith("Translate into")) pickTargetLanguage();
                    else openSettings();
                })
                .show();
    }

    private void pickExpectedLanguages() {
        final ArrayList<CustomLocale> all = sorted(Recognizer.getSupportedLanguages(this));
        final String[] names = names(all);
        final boolean[] checked = new boolean[all.size()];
        for (int i = 0; i < all.size(); i++) checked[i] = CustomLocale.containsLanguage(expected, all.get(i));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Languages the speaker uses")
                .setMultiChoiceItems(names, checked, (d, which, isChecked) -> {
                    int count = 0;
                    for (boolean b : checked) if (b) count++;
                    if (isChecked && count > 2) {
                        checked[which] = false;
                        ((AlertDialog) d).getListView().setItemChecked(which, false);
                        Toast.makeText(this, "Pick at most 2 — accuracy drops with more", Toast.LENGTH_SHORT).show();
                    }
                })
                .setPositiveButton("Save", (d, w) -> {
                    ArrayList<CustomLocale> picked = new ArrayList<>();
                    for (int i = 0; i < all.size(); i++) if (checked[i]) picked.add(all.get(i));
                    if (picked.isEmpty()) {
                        Toast.makeText(this, "Pick at least one language", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    expected = picked;
                    saveLanguages();
                    refreshTopBar();
                    refreshSetupBanner();
                })
                .setNegativeButton("Cancel", null)
                .create();
        dialog.show();
    }

    private void pickTargetLanguage() {
        final ArrayList<CustomLocale> all = sorted(global.getLanguages(Global.RTranslatorMode.WALKIE_TALKIE_MODE, true));
        if (all.isEmpty()) {
            openSettings();
            return;
        }
        final String[] names = names(all);
        int selected = -1;
        for (int i = 0; i < all.size(); i++) if (target != null && all.get(i).equalsLanguage(target)) selected = i;
        new AlertDialog.Builder(this)
                .setTitle("Translate into")
                .setSingleChoiceItems(names, selected, (d, which) -> {
                    target = all.get(which);
                    saveLanguages();
                    refreshTopBar();
                    refreshSetupBanner();
                    d.dismiss();
                })
                .setNeutralButton("Not listed? Download", (d, w) -> openSettings())
                .show();
    }

    private void showMainMenu() {
        PopupMenu popup = new PopupMenu(this, menuButton);
        Menu menu = popup.getMenu();
        menu.add(0, 1, 0, "Text size");
        menu.add(0, 2, 1, "Saved sessions");
        menu.add(0, 3, 2, "Setup (languages & speed)");
        menu.add(0, 4, 3, "Classic modes (conversation, walkie-talkie)");
        menu.add(0, 5, 4, "Check for updates");
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: showTextSize(); break;
                case 2: showSessions(); break;
                case 3: openSettings(); break;
                case 5: if (updater != null) updater.check(true); break;
                case 4:
                    if (listening) stopListening();
                    startActivity(new Intent(this, VoiceTranslationActivity.class));
                    break;
            }
            return true;
        });
        popup.show();
    }

    private void openSettings() {
        if (listening) stopListening();
        startActivity(new Intent(this, LiveSetupActivity.class));
    }

    private void showTextSize() {
        final TextView preview = new TextView(this);
        preview.setText("Sample — مثال — Contoh");
        preview.setTextColor(0xFFFFFFFF);
        preview.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp);
        preview.setGravity(Gravity.CENTER);
        preview.setPadding(dp(16), dp(12), dp(16), dp(12));
        preview.setBackgroundColor(0xFF0B0E13);

        SeekBar bar = new SeekBar(this);
        bar.setMax(34);   // 18sp .. 52sp
        bar.setProgress((int) textSizeSp - 18);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                textSizeSp = 18 + p;
                preview.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        box.addView(preview);
        box.addView(bar);

        new AlertDialog.Builder(this)
                .setTitle("Text size")
                .setView(box)
                .setPositiveButton("Done", (d, w) -> {
                    prefs().edit().putFloat("textSize", textSizeSp).apply();
                    adapter.notifyDataSetChanged();
                })
                .show();
    }

    // =====================================================================================
    // Saved sessions
    // =====================================================================================

    private File sessionsDir() {
        File dir = new File(getFilesDir(), "live_sessions");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void createSessionFile() {
        String stamp = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date());
        sessionFile = new File(sessionsDir(), stamp + "_" + preset.name().toLowerCase(Locale.US) + ".txt");
        String header = "Live Translator — " + new SimpleDateFormat("EEE d MMM yyyy, h:mm a", Locale.US).format(new Date()) + "\n"
                + preset.title + ": " + describeLanguages() + "\n\n";
        writeToSession(header);
    }

    private void appendToSession(Line line) {
        StringBuilder sb = new StringBuilder();
        sb.append("[").append(clock.format(new Date(line.capturedAt))).append("] ");
        if (preset.translate && line.translation != null && !line.translation.equals(line.original)) {
            sb.append(line.translation).append("\n    (").append(line.language.getCode()).append(") ").append(line.original);
        } else {
            sb.append(line.original);
        }
        sb.append("\n\n");
        writeToSession(sb.toString());
    }

    private void writeToSession(String text) {
        if (sessionFile == null) return;
        try (FileOutputStream out = new FileOutputStream(sessionFile, true)) {   // append: nothing lost if the app crashes
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "could not save session", e);
        }
    }

    /** Copies a session .txt into the phone's Downloads/LiveTranslator folder, so it can be attached anywhere. */
    private boolean exportToDownloads(File file) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, "LiveTranslator_" + file.getName());
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LiveTranslator");
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return false;
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) return false;
                out.write(readFile(file).getBytes(StandardCharsets.UTF_8));
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "could not export session", e);
            return false;
        }
    }

    private static String readFile(File file) {
        try (FileInputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return "";
        }
    }

    private void showSessions() {
        File[] files = sessionsDir().listFiles();
        final ArrayList<File> list = new ArrayList<>();
        if (files != null) list.addAll(Arrays.asList(files));
        Collections.sort(list, (a, b) -> b.getName().compareTo(a.getName()));   // newest first
        if (list.isEmpty()) {
            new AlertDialog.Builder(this).setTitle("Saved sessions")
                    .setMessage("No sessions yet. Every session is saved automatically, and a .txt copy goes to Downloads › LiveTranslator when you tap Stop.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        String[] names = new String[list.size()];
        SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US);
        SimpleDateFormat outFmt = new SimpleDateFormat("EEE d MMM, h:mm a", Locale.US);
        for (int i = 0; i < list.size(); i++) {
            String name = list.get(i).getName();
            String label = name;
            try {
                Date date = in.parse(name.substring(0, 19));
                label = outFmt.format(date) + "  ·  " + presetTitleFromFileName(name);
            } catch (Exception ignored) {}
            names[i] = label;
        }
        new AlertDialog.Builder(this)
                .setTitle("Saved sessions")
                .setItems(names, (d, which) -> showSessionActions(list.get(which), names[which]))
                .setPositiveButton("Close", null)
                .show();
    }

    private static String presetTitleFromFileName(String name) {
        for (Preset p : Preset.values()) {
            if (name.contains("_" + p.name().toLowerCase(Locale.US) + ".")) return p.title;
        }
        return "Session";
    }

    private void showSessionActions(File file, String title) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(new String[]{"Read", "Share", "Copy all", "Save .txt to Downloads", "Delete"}, (d, which) -> {
                    String text = readFile(file);
                    switch (which) {
                        case 0: {
                            TextView view = new TextView(this);
                            view.setText(text);
                            view.setTextIsSelectable(true);
                            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                            view.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
                            view.setPadding(dp(20), dp(12), dp(20), dp(12));
                            ScrollView scroll = new ScrollView(this);
                            scroll.addView(view);
                            new AlertDialog.Builder(this).setTitle(title).setView(scroll)
                                    .setPositiveButton("Close", null).show();
                            break;
                        }
                        case 1: {
                            Intent share = new Intent(Intent.ACTION_SEND);
                            share.setType("text/plain");
                            share.putExtra(Intent.EXTRA_SUBJECT, "Live Translator — " + title);
                            share.putExtra(Intent.EXTRA_TEXT, text);
                            startActivity(Intent.createChooser(share, "Share session"));
                            break;
                        }
                        case 2: {
                            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Live Translator", text));
                            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
                            break;
                        }
                        case 3: {
                            boolean ok = exportToDownloads(file);
                            Toast.makeText(this, ok ? "Saved in Downloads › LiveTranslator" : "Couldn't save to Downloads", Toast.LENGTH_LONG).show();
                            break;
                        }
                        case 4: {
                            new AlertDialog.Builder(this).setTitle("Delete this session?")
                                    .setMessage(title + "\n\nThis can't be undone.")
                                    .setPositiveButton("Delete", (d2, w2) -> {
                                        file.delete();
                                        Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show();
                                    })
                                    .setNegativeButton("Cancel", null).show();
                            break;
                        }
                    }
                })
                .show();
    }

    // =====================================================================================
    // Settings & helpers
    // =====================================================================================

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void loadSettings() {
        SharedPreferences p = prefs();
        try {
            preset = Preset.valueOf(p.getString("preset", Preset.LECTURE.name()));
        } catch (IllegalArgumentException e) {
            preset = Preset.LECTURE;
        }
        textSizeSp = p.getFloat("textSize", 28f);
        loadLanguages();
    }

    /** Each session type keeps its own languages (e.g. khutbah: Malay → Arabic). */
    private void loadLanguages() {
        SharedPreferences p = prefs();
        // one-time upgrade: the khutbah type used to listen for Malay only; now Malay + Arabic
        if (!p.getBoolean("khutbahUpgraded", false)) {
            if ("ms".equals(p.getString("KHUTBAH_spoken", "ms"))) p.edit().putString("KHUTBAH_spoken", "ms,ar").apply();
            p.edit().putBoolean("khutbahUpgraded", true).apply();
        }
        ArrayList<CustomLocale> spoken = Recognizer.getSupportedLanguages(this);
        expected = new ArrayList<>();
        for (String code : p.getString(preset.name() + "_spoken", preset.defaultSpoken).split(",")) {
            CustomLocale l = find(spoken, code);
            if (l != null && expected.size() < 2) expected.add(l);
        }
        String targetCode = p.getString(preset.name() + "_target", preset.defaultTarget);
        ArrayList<CustomLocale> targets = global.getLanguages(Global.RTranslatorMode.WALKIE_TALKIE_MODE, true);
        target = find(targets, targetCode);
        if (target == null) target = find(spoken, targetCode);
    }

    private void saveLanguages() {
        StringBuilder codes = new StringBuilder();
        for (CustomLocale l : expected) {
            if (codes.length() > 0) codes.append(",");
            codes.append(l.getCode());
        }
        SharedPreferences.Editor e = prefs().edit().putString(preset.name() + "_spoken", codes.toString());
        if (target != null) e.putString(preset.name() + "_target", target.getCode());
        e.apply();
    }

    private void refreshTopBar() {
        modeButton.setText(preset.title + "  ▾");
        languageButton.setText(describeLanguages());
        originalBar.setVisibility(preset.translate ? View.VISIBLE : View.GONE);
    }

    private String describeLanguages() {
        if (OnlineEngine.isEnabled(this)) {   // online Whisper detects any language by itself
            return preset.translate ? "Any language  →  " + (target != null ? target.getDisplayLanguage() : "?") : "Any language";
        }
        StringBuilder sb = new StringBuilder();
        for (CustomLocale l : expected) {
            if (sb.length() > 0) sb.append(" + ");
            sb.append(l.getDisplayLanguage());
        }
        if (sb.length() == 0) sb.append("Choose languages");
        if (preset.translate) sb.append("  →  ").append(target != null ? target.getDisplayLanguage() : "?");
        return sb.toString();
    }

    private String listeningLabel() {
        if (OnlineEngine.usable(this)) return "Listening  ·  Online, high accuracy";
        if (OnlineEngine.isEnabled(this)) return "Listening  ·  Offline (no internet)";
        return "Listening  ·  Offline";
    }

    private void setStatus(String text, int color) {
        statusText.setText(text);
        if (statusDot.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) statusDot.getBackground().mutate()).setColor(color);
        }
    }

    private boolean isJunk(String text) {
        if (text == null) return true;
        String t = text.trim();
        if (t.isEmpty() || t.equals(Recognizer.UNDEFINED_TEXT)) return true;
        if (t.length() >= 1 && (t.charAt(0) == '[' || t.charAt(0) == '(' || t.charAt(0) == '♪')) return true;   // [music], (applause)
        String lower = t.toLowerCase(Locale.ROOT);
        for (String j : JUNK) if (lower.contains(j)) return true;
        return false;
    }

    /** Turns error numbers into their names (e.g. ERROR_LANGUAGE_NOT_SUPPORTED) so a problem can be reported. */
    static String errorNames(int[] reasons) {
        StringBuilder sb = new StringBuilder();
        for (int r : reasons) {
            String name = String.valueOf(r);
            for (java.lang.reflect.Field f : ErrorCodes.class.getFields()) {
                try {
                    if (f.getType() == int.class && f.getInt(null) == r) { name = f.getName(); break; }
                } catch (Exception ignored) {}
            }
            if (sb.length() > 0) sb.append(", ");
            sb.append(name);
        }
        return sb.toString();
    }

    private static CustomLocale find(ArrayList<CustomLocale> list, String code) {
        if (list == null || code == null) return null;
        CustomLocale wanted = CustomLocale.getInstance(code);
        for (CustomLocale l : list) if (l.equalsLanguage(wanted)) return l;
        return null;
    }

    private static ArrayList<CustomLocale> sorted(ArrayList<CustomLocale> list) {
        ArrayList<CustomLocale> copy = new ArrayList<>(list);
        Collections.sort(copy, (a, b) -> a.getDisplayLanguage().compareToIgnoreCase(b.getDisplayLanguage()));
        return copy;
    }

    private static String[] names(ArrayList<CustomLocale> list) {
        String[] out = new String[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i).getDisplayLanguage();
        return out;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    // =====================================================================================
    // List of big translated lines
    // =====================================================================================

    private class LinesAdapter extends RecyclerView.Adapter<LinesAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            final TextView text;
            Holder(TextView v) {
                super(v);
                text = v;
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            TextView v = new TextView(parent.getContext());
            v.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            v.setPadding(0, dp(10), 0, dp(10));
            v.setLineSpacing(0, 1.2f);
            v.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);   // Arabic lines go right-to-left by themselves
            v.setTextAlignment(View.TEXT_ALIGNMENT_GRAVITY);
            v.setGravity(Gravity.START);
            return new Holder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            Line line = lines.get(position);
            boolean latest = position == lines.size() - 1;
            String shown = line.translation != null ? line.translation : "…";
            holder.text.setText(shown);
            holder.text.setTextSize(TypedValue.COMPLEX_UNIT_SP, latest ? textSizeSp : textSizeSp * 0.82f);
            holder.text.setTextColor(latest ? (line.done ? 0xFFFFFFFF : 0xFFBFD0FF) : 0xFF7F8BA0);
            holder.text.setTypeface(null, latest ? Typeface.BOLD : Typeface.NORMAL);
            if (line.isMarker) {
                holder.text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                holder.text.setTextColor(0xFF8A7440);
                holder.text.setTypeface(null, Typeface.ITALIC);
            } else if (line.untranslated) {
                holder.text.setTextColor(0xFF6F7B90);
                holder.text.setTypeface(null, Typeface.ITALIC);
            }
        }

        @Override
        public int getItemCount() {
            return lines.size();
        }
    }
}
