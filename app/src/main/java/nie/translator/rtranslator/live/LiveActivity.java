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
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.view.WindowManager;
import android.widget.LinearLayout;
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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import nie.translator.rtranslator.tools.CustomLocale;
import nie.translator.rtranslator.tools.ErrorCodes;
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
    private static final int REQUEST_PHONE_SOUND = 702;
    private static final int REQUEST_NOTIFICATIONS = 703;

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
    // a line that is ONLY one of these is Whisper inventing an ending in a pause (it learned it from videos)
    private static final String[] JUNK_ALONE = {
            "thank you", "thanks", "thank you very much", "thank you so much", "thank you all", "thanks everyone",
            "bye", "bye bye", "byebye", "goodbye", "you",
            "شكرا", "شكرا لكم", "شكرا لك", "شكرا جزيلا", "شكرا جزيلا لكم", "مع السلامة",
            "terima kasih", "terima kasih banyak", "terima kasih semua", "sekian terima kasih"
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
    // Listen from: the microphone (people in the room) or the phone's own sound (videos, live streams)
    private boolean phoneSound = false;
    private boolean waitingForPhoneSound = false;
    private String lastShownLine = "";
    private SoundBars soundBars;   // moves with the sound being heard
    private String heardLanguage = "";
    private TextView heardText;   // the language of the last line heard, shown under the language button
    private final SpeakerGuess speakers = new SpeakerGuess();
    private int currentSpeaker = 0;
    private static final int[] SPEAKER_COLORS = {0xFFD4AF5F, 0xFF5BC0BE, 0xFFE08FA8, 0xFF9C8CF0};
    // Auto-stop: after this long with no speech heard, the session stops and is saved (all types)
    private static final long SILENCE_STOP_MILLIS = 15 * 60 * 1000L;
    private volatile long lastHeardAt = 0;
    // Listening time: 0 = auto (stops after 15 min of silence), -1 = until I stop, >0 = this many minutes
    private static final int LIMIT_AUTO = 0, LIMIT_UNTIL_STOP = -1;
    private long sessionEndsAt = 0;   // fixed time: when it stops by itself (0 = no fixed end)
    private final Runnable silenceCheck = new Runnable() {
        @Override
        public void run() {
            if (!listening || destroyed) return;
            long now = System.currentTimeMillis();
            int limit = listenLimit();
            if (limit > 0 && sessionEndsAt > 0 && now >= sessionEndsAt) {
                autoStopForTime(limit);   // the time you set is up (silence doesn't matter)
                return;
            }
            if (limit == LIMIT_AUTO && now - lastHeardAt >= SILENCE_STOP_MILLIS) {
                autoStopForSilence();
                return;
            }
            // check again in a minute, or right at the end time if that's sooner
            long next = 60 * 1000L;
            if (limit > 0 && sessionEndsAt > 0) next = Math.max(1000L, Math.min(next, sessionEndsAt - now));
            main.postDelayed(this, next);
        }
    };
    // Pieces of speech waiting for Whisper. We send them one at a time so they always come back in order.
    private static class Piece {
        final float[] audio;
        final long capturedAt;
        final ArrayList<CustomLocale> langs;
        volatile int speaker;   // Friends mode: who is speaking (by voice pitch), 0 = unknown
        Piece(float[] audio, long capturedAt, ArrayList<CustomLocale> langs) {
            this.audio = audio; this.capturedAt = capturedAt; this.langs = langs;
        }
    }
    private final ArrayDeque<Piece> waitingPieces = new ArrayDeque<>();
    private Piece pieceInWhisper = null;
    // Groq's per-minute limit: instead of dropping to offline, wait a few seconds and send the waiting pieces together
    private long speechPauseUntil = 0;
    private static int learnedSpeechLimit = 0;   // requests a minute Groq allowed before saying "too many" (0 = not hit yet)
    private static final int MAX_MERGED_SAMPLES = 16000 * 25;   // up to 25 s of speech in one request
    private final Runnable sendNextLater = this::sendNextPiece;
    private final ArrayDeque<Line> translationQueue = new ArrayDeque<>();
    private boolean translating = false;
    private final ArrayList<Line> lines = new ArrayList<>();
    private final StringBuilder originalText = new StringBuilder();
    private String lastOriginal = "";
    private File sessionFile;
    private AthanFixer athan = new AthanFixer();   // fixes the athan's fixed words (Whisper wrote "أشهد أن محمد ربنا")
    // Whisper keeps hearing the same language you didn't choose (e.g. a video in another language): after 2 in a row,
    // believe it instead of forcing your languages (forcing turned Swahili into fake English, and cost a 2nd request)
    private volatile String foreignHeard = "";
    private volatile int foreignStreak = 0;
    private String sessionHeader;   // written with the first line, so a session where nothing was said leaves no file
    private String stopNote = "";   // what happened to the session at the last stop (saved, too short, temporary)
    private static final int MIN_WORDS_TO_SAVE = 5;   // fewer words than this = a test or a stray noise, not worth a History card
    private boolean warnedMissingPack = false;
    private int sessionNumber = 0;
    private File pendingExport;   // session waiting for its last translations before the .txt is exported
    private float textSizeSp = 28f;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clock = new SimpleDateFormat("h:mm:ss a", Locale.US);

    // ---- views ----
    private TextView modeButton, languageButton, statusText, lagText, emptyHint, setupBanner, connText;
    private TextView startButton;
    private android.widget.ImageView menuButton, pauseButton, sessionsButton;
    private View connBox, statusRow, startHalo;
    private android.animation.AnimatorSet pulse;
    private Line lastAnimated;
    private TextView originalPreview, originalArrow, originalFull;
    private NestedScrollView originalScroll;
    private View statusDot, originalBar;
    private RecyclerView linesView;
    private LinesAdapter adapter;
    private UpdateChecker updater;
    // online mode: one worker for speech, one for translation, so results stay in order
    private final java.util.concurrent.ExecutorService speechWorker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService translateWorker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean skipOnlineOffer = false;
    private volatile boolean destroyed = false;

    /** Runs work in the background unless the screen is closing (avoids a crash on a stopped worker). */
    private boolean runInBackground(java.util.concurrent.ExecutorService worker, Runnable work) {
        if (destroyed || worker.isShutdown()) return false;
        try {
            worker.execute(work);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return false;
        }
    }

    private class Line {
        final String original;
        final CustomLocale language;
        final long capturedAt;
        final int session;
        String translation;   // null = still translating
        boolean done;
        boolean isMarker;
        boolean spellCheck;      // Arabic that matches the Quran/hadith: only its spelling is checked
        String reference = "";   // e.g. "Quran 3:102" when the spelling was checked against it
        boolean untranslated;   // skipped by catch-up: shows the original text
        boolean unclear;        // Whisper wasn't sure what was said: marked so it isn't trusted blindly
        int speaker;            // Friends mode: 1, 2, 3… (0 = not shown)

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
        getWindow().setBackgroundDrawable(null);   // the screen paints its own background
        global = (Global) getApplication();

        modeButton = findViewById(R.id.live_mode_button);
        languageButton = findViewById(R.id.live_language_button);
        menuButton = findViewById(R.id.live_menu_button);
        statusText = findViewById(R.id.live_status_text);
        soundBars = findViewById(R.id.live_sound_bars);
        heardText = findViewById(R.id.live_heard_language);
        lagText = findViewById(R.id.live_lag_text);
        statusDot = findViewById(R.id.live_status_dot);
        connBox = findViewById(R.id.live_conn);
        connText = findViewById(R.id.live_conn_text);
        statusRow = findViewById(R.id.live_status_row);
        startHalo = findViewById(R.id.live_start_halo);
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

        modeButton.setOnClickListener(v -> showTypeSheet());
        languageButton.setOnClickListener(v -> showLanguageSheet());
        connBox.setOnClickListener(v -> refreshConnection());
        menuButton.setOnClickListener(v -> showMainMenu());
        startButton.setOnClickListener(v -> {
            if (listening) stopListening(); else startListening();
        });
        pauseButton.setOnClickListener(v -> togglePause());
        sessionsButton.setOnClickListener(v -> startActivity(new Intent(this, HistoryActivity.class)));
        ReferenceIndex.preload(getApplicationContext());   // Quran and hadith, for the spelling check
        QuranSnap.preload(getApplicationContext());        // Quran, for verses Whisper heard badly
        originalBar.setOnClickListener(v -> toggleOriginal());
        // tap the status line to re-check the connection now (online/offline)
        statusText.setOnClickListener(v -> refreshConnection());
        lagText.setOnClickListener(v -> refreshConnection());

        // get the newest cheat sheet from GitHub in the background (the built-in copy works meanwhile)
        new Thread(() -> {
            CheatSheet.get(getApplicationContext());   // load now, off the main thread
            CheatSheet.refresh(getApplicationContext());
        }, "cheatsheet").start();

        LiveService.setListener(serviceListener);
        KhutbahReminder.schedule(getApplicationContext());   // keeps the Friday reminder set
        main.post(() -> handleLaunch(getIntent()));
        updater = new UpdateChecker(this);
        if (savedInstanceState == null) updater.check(false);   // quietly look for a new version on GitHub
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (updater != null) updater.onResume();
        if (modeButton != null) refreshTopBar();   // online mode may have been switched on in Setup
        if (connBox != null && !listening) quickConnectionState();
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
        // The background service keeps the subtitles going. Without it, Android would block the mic,
        // so then we pause instead of recording silence.
        if (listening && !paused && !isChangingConfigurations() && !LiveService.isRunning()) {
            togglePause();
            setStatus("Paused — the app was closed. Tap ▶ to continue", 0xFFE0A100);
        }
        if (soundBars != null) soundBars.stop();   // nothing to draw while hidden
        // outside the app while listening: the latest line floats over other apps (if turned on)
        if (listening && !isChangingConfigurations()) FloatingSubtitles.show(this, lastShownLine);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunch(intent);
    }

    /** Opened from the Friday reminder: switch to Khutbah mode, and start if "Start listening" was pressed. */
    private void handleLaunch(Intent intent) {
        if (intent == null || destroyed) return;
        String wanted = intent.getStringExtra(KhutbahReminder.EXTRA_PRESET);
        if (wanted == null) return;
        boolean autostart = intent.getBooleanExtra(KhutbahReminder.EXTRA_AUTOSTART, false);
        intent.removeExtra(KhutbahReminder.EXTRA_PRESET);   // only once, not again on rotate or return
        intent.removeExtra(KhutbahReminder.EXTRA_AUTOSTART);
        if (listening) return;   // already listening: leave it alone
        try {
            preset = Preset.valueOf(wanted);
        } catch (Exception e) {
            return;
        }
        prefs().edit().putString("preset", preset.name()).apply();
        loadLanguages();
        refreshTopBar();
        refreshSetupBanner();
        if (autostart) main.postDelayed(() -> { if (!listening && !destroyed) startListening(); }, 700);
    }

    @Override
    protected void onStart() {
        super.onStart();
        FloatingSubtitles.hide(this);   // the app itself shows the subtitles
        if (listening && !paused && soundBars != null) soundBars.start();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (listening) stopListening();
        FloatingSubtitles.hide(this);
        LiveService.setListener(null);
        LiveService.stop(this);
        Recorder.setPlaybackCapture(null);
        main.removeCallbacksAndMessages(null);   // nothing scheduled may run after the screen is gone
        speechWorker.shutdownNow();
        translateWorker.shutdownNow();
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

        boolean wantPhone = phoneSound && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        if (wantPhone && LiveService.projection() == null) {
            askForPhoneSound();   // comes back here once Android allows it
            return;
        }
        askForNotificationsOnce();
        if (!wantPhone) LiveService.start(this, false, 0, null, notificationTitle());

        // the recorder's source is fixed when it is made: make a new one if the source changed
        if (recorder != null && recorder.isCapturingPlayback() != wantPhone) {
            recorder.destroy();
            recorder = null;
        }
        if (recorder == null) {
            Recorder.setPlaybackCapture(wantPhone ? LiveService.projection() : null);
            recorder = new Recorder(global, false, voiceCallback, null, global.getVad());
            Recorder.setPlaybackCapture(null);
        }
        boolean phoneSoundWorks = wantPhone && recorder.isCapturingPlayback();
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
        main.removeCallbacks(sendNextLater);
        pieceInWhisper = null;
        translationQueue.clear();   // an old translation still running finishes on its own and is ignored
        sessionNumber++;
        athan = new AthanFixer();
        foreignHeard = "";
        foreignStreak = 0;
        lagText.setText("");
        createSessionFile();

        listening = true;
        paused = false;
        lastShownLine = "";
        FloatingSubtitles.newSession();
        if (lines.isEmpty()) speakers.reset();
        lastHeardAt = System.currentTimeMillis();
        int limit = listenLimit();
        sessionEndsAt = limit > 0 ? System.currentTimeMillis() + limit * 60_000L : 0;
        main.removeCallbacks(silenceCheck);
        main.postDelayed(silenceCheck, limit > 0 ? Math.min(60_000L, limit * 60_000L) : 60_000L);
        recorder.start();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);   // phone won't lock mid-lecture
        startButton.setText("Stop");
        startButton.setTextColor(Ui.TEXT);
        startButton.setBackgroundResource(R.drawable.live_stop_bg);
        pauseButton.setVisibility(View.VISIBLE);
        pauseButton.setImageResource(R.drawable.ic_lt_pause);
        startPulse(true);
        scheduleDim();
        emptyHint.setText(phoneSoundWorks
                ? "Listening to the phone's sound…\nPlay the video or live stream. You can switch to it: the subtitles keep going."
                : "Listening…\nThe first line appears a few seconds after the speaker starts.");
        emptyHint.setVisibility(View.VISIBLE);
        soundBars.setVisibility(View.VISIBLE);
        soundBars.start();
        if (wantPhone && !phoneSoundWorks) {
            setStatus("Phone sound didn't start — listening with the microphone", 0xFFE0A100);
        } else {
            setStatus(listeningLabel(), 0xFF2ECC71);
        }
    }

    /** The listening time you set is over: stop, save, tell quietly. */
    private void autoStopForTime(int minutes) {
        stopListening();
        String msg = "Stopped after the " + durationLabel(minutes) + " you set. " + stopNote;
        setStatus(msg, 0xFFE0A100);
        LiveService.notifyEnded(this, msg);
    }

    private int listenLimit() {
        return prefs().getInt("listenLimit", LIMIT_AUTO);
    }

    private static String durationLabel(int minutes) {
        if (minutes < 60) return minutes + " min";
        int h = minutes / 60, m = minutes % 60;
        return h + (h == 1 ? " hour" : " hours") + (m > 0 ? " " + m + " min" : "");
    }

    /** Short text for the menu and status: "Auto", "1 hour", "Until I stop". */
    private String limitLabel() {
        int limit = listenLimit();
        if (limit == LIMIT_UNTIL_STOP) return "Until I stop";
        if (limit > 0) return durationLabel(limit);
        return "Auto";
    }

    /**
     * Listening time. Auto: stops after 15 minutes of silence. A set time: keeps listening through
     * any silence and stops when the time is up (or when you press Stop). Until I stop: never stops by itself.
     */
    private void showListenTimeSheet() {
        LinearLayout[] box = new LinearLayout[1];
        final android.app.Dialog sheet = Ui.sheet(this, "Listening time", box);
        int current = listenLimit();
        box[0].addView(Ui.pressCard(this, R.drawable.ic_lt_mic, "Auto", "Stops by itself after 15 minutes of silence", current == LIMIT_AUTO, () -> {
            setListenLimit(LIMIT_AUTO);
            sheet.dismiss();
        }));
        int[] quick = {30, 60, 90, 120};
        for (int q : quick) {
            box[0].addView(gapView(8));
            box[0].addView(Ui.pressCard(this, R.drawable.ic_lt_history, durationLabel(q), "Keeps listening through silence, then stops and saves", current == q, () -> {
                setListenLimit(q);
                sheet.dismiss();
            }));
        }
        box[0].addView(gapView(8));
        boolean custom = current > 0 && current != 30 && current != 60 && current != 90 && current != 120;
        box[0].addView(Ui.pressCard(this, R.drawable.ic_lt_sliders, custom ? "Custom · " + durationLabel(current) : "Custom time",
                "Type the minutes yourself", custom, () -> {
                    sheet.dismiss();
                    askCustomMinutes();
                }));
        box[0].addView(gapView(8));
        box[0].addView(Ui.pressCard(this, R.drawable.ic_lt_pause, "Until I stop", "Never stops by itself. Remember to press Stop", current == LIMIT_UNTIL_STOP, () -> {
            setListenLimit(LIMIT_UNTIL_STOP);
            sheet.dismiss();
        }));
        sheet.show();
    }

    private void askCustomMinutes() {
        final EditText input = new EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setHint("Minutes, e.g. 45");
        int current = listenLimit();
        if (current > 0) input.setText(String.valueOf(current));
        LinearLayout holder = new LinearLayout(this);
        holder.setPadding(dp(22), dp(8), dp(22), 0);
        holder.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Listening time")
                .setMessage("How many minutes? (1 to 600)")
                .setView(holder)
                .setPositiveButton("Save", (d, w) -> {
                    int m;
                    try {
                        m = Integer.parseInt(input.getText().toString().trim());
                    } catch (Exception e) {
                        return;
                    }
                    setListenLimit(Math.max(1, Math.min(600, m)));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void setListenLimit(int limit) {
        prefs().edit().putInt("listenLimit", limit).apply();
        // already listening: the new time counts from now
        sessionEndsAt = limit > 0 && listening ? System.currentTimeMillis() + limit * 60_000L : 0;
        if (listening) {
            lastHeardAt = System.currentTimeMillis();
            main.removeCallbacks(silenceCheck);
            main.postDelayed(silenceCheck, limit > 0 ? Math.min(60_000L, limit * 60_000L) : 60_000L);
            if (!paused) setStatus(listeningLabel(), 0xFF2ECC71);
        }
        String msg = limit == LIMIT_AUTO ? "Auto: stops after 15 minutes of silence"
                : limit == LIMIT_UNTIL_STOP ? "Listens until you press Stop"
                : "Listens for " + durationLabel(limit) + (listening ? " from now" : "") + ", even through silence";
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private View gapView(int h) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(h)));
        return v;
    }

    /** 15 minutes with nothing heard: the talk is over (or Start was left on). Stop, save, tell quietly. */
    private void autoStopForSilence() {
        stopListening();
        String msg = "Stopped after 15 minutes of silence. " + stopNote;
        setStatus(msg, 0xFFE0A100);
        LiveService.notifyEnded(this, msg);
    }

    /** Opens Android's "allow this app to capture sound" window (needed for the phone's own sound). */
    private void askForPhoneSound() {
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (m == null) {
            Toast.makeText(this, "This phone can't share its sound", Toast.LENGTH_LONG).show();
            return;
        }
        Intent i;
        if (Build.VERSION.SDK_INT >= 34) {   // whole screen, so the sound of every app is included
            i = m.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay());
        } else {
            i = m.createScreenCaptureIntent();
        }
        try {
            startActivityForResult(i, REQUEST_PHONE_SOUND);
            Toast.makeText(this, "Only the sound is used. Nothing on the screen is recorded.", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "This phone can't share its sound", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PHONE_SOUND) return;
        if (resultCode == RESULT_OK && data != null) {
            waitingForPhoneSound = true;
            setStatus("Connecting to the phone's sound…", 0xFFE0A100);
            LiveService.start(this, true, resultCode, data, notificationTitle());
        } else {
            setStatus("Phone sound not allowed. Choose Microphone, or tap Start and allow it", 0xFFE0A100);
        }
    }

    private final LiveService.Listener serviceListener = new LiveService.Listener() {
        @Override
        public void onCaptureReady(MediaProjection projection) {
            if (destroyed || !waitingForPhoneSound) return;
            waitingForPhoneSound = false;
            if (projection == null) {
                LiveService.stop(LiveActivity.this);
                setStatus("This phone didn't share its sound. Try Microphone instead", 0xFFE0475B);
                return;
            }
            skipOnlineOffer = true;   // already answered before the permission window
            startListening();
        }

        @Override
        public void onStopRequested() {
            if (destroyed) return;
            if (listening) stopListening(); else LiveService.stop(LiveActivity.this);
        }
    };

    /** Android 13+: the background notification needs permission. Asked once; the app works without it. */
    private void askForNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        if (prefs().getBoolean("askedNotifications", false)) return;
        prefs().edit().putBoolean("askedNotifications", true).apply();
        ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
    }

    private String notificationTitle() {
        return preset.title + (phoneSound ? " · Phone sound" : "");
    }

    private void stopListening() {
        main.removeCallbacks(silenceCheck);
        heardLanguage = "";
        if (heardText != null) heardText.setVisibility(View.GONE);
        if (soundBars != null) {
            soundBars.stop();
            soundBars.setVisibility(View.GONE);
        }
        Recorder.clearSoundLevel();
        FloatingSubtitles.hide(this);
        listening = false;
        paused = false;
        waitingForPhoneSound = false;
        if (recorder != null) recorder.stop();
        if (recorder != null && recorder.isCapturingPlayback()) {   // its sound permission ends now
            recorder.destroy();
            recorder = null;
        }
        LiveService.stop(this);
        if (recognizer != null) {
            recognizer.stop();   // drop pieces not yet transcribed
            recognizer.removeCallback(singleListener);
            recognizer.removeMultiCallback(multiListener);
        }
        waitingPieces.clear();
        main.removeCallbacks(sendNextLater);
        pieceInWhisper = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        startButton.setText("Start");
        startButton.setTextColor(Ui.BG);
        startButton.setBackgroundResource(R.drawable.live_start_bg);
        pauseButton.setVisibility(View.INVISIBLE);
        startPulse(false);
        undim();
        if (lines.isEmpty()) {
            emptyHint.setText("Nothing was heard. Move the phone closer to the speaker and try again.");
            emptyHint.setVisibility(View.VISIBLE);
            discardSessionFile();
            stopNote = "Nothing was heard, so nothing was saved.";
            setStatus("Stopped", 0xFF5C6678);
        } else if (temporary()) {
            discardSessionFile();
            stopNote = "Temporary mode: nothing was saved.";
            setStatus("Temporary — not saved", 0xFF5C6678);
        } else if (spokenWords() < MIN_WORDS_TO_SAVE) {
            discardSessionFile();
            stopNote = "It was too short, so it wasn't saved.";
            setStatus("Too short to save — not added to History", 0xFF5C6678);
        } else if (translating || !translationQueue.isEmpty()) {
            stopNote = "The session is saved.";
            pendingExport = sessionFile;
            setStatus("Finishing the last lines…", 0xFFE0A100);
        } else {
            stopNote = "The session is saved.";
            exportFinished(sessionFile);
        }
    }

    /** Removes this session's file (if one was started) and stops late translations from writing a new one. */
    private void discardSessionFile() {
        if (sessionFile != null && sessionFile.exists()) sessionFile.delete();
        sessionFile = null;
        sessionHeader = null;
        pendingExport = null;
    }

    /** Words actually spoken in this session (stray noise often comes back as one word, like "Okay"). */
    private int spokenWords() {
        int n = 0;
        for (Line l : lines) {
            if (l.isMarker || l.original == null) continue;
            String t = l.original.trim();
            if (!t.isEmpty()) n += t.split("\\s+").length;
        }
        return n;
    }

    /** Temporary mode: subtitles show live, but nothing goes to History or Downloads. */
    private boolean temporary() {
        return prefs().getBoolean("temporary", false);
    }

    private void togglePause() {
        if (!listening || recorder == null) return;
        paused = !paused;
        if (paused) {
            recorder.stop();
            soundBars.stop();
            Recorder.clearSoundLevel();
            pauseButton.setImageResource(R.drawable.ic_lt_play);
            startPulse(false);
            undim();
            setStatus("Paused", 0xFFE0A100);
            LiveService.update(this, notificationTitle(), "Paused");
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            lastHeardAt = System.currentTimeMillis();
            recorder.start();
            soundBars.start();
            pauseButton.setImageResource(R.drawable.ic_lt_pause);
            startPulse(true);
            scheduleDim();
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
        public void onVoiceStart() {
            super.onVoiceStart();
            lastHeardAt = System.currentTimeMillis();
            main.post(() -> breatheOnce());
        }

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
                if (tooFarBehind()) skipAheadWhisper();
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
        if (OnlineEngine.usable(this)) {
            long wait = speechPauseUntil - System.currentTimeMillis();
            boolean atLimit = learnedSpeechLimit > 0 && OnlineEngine.speechRequestsLastMinute() >= learnedSpeechLimit;
            if (wait > 0 || atLimit) {
                main.removeCallbacks(sendNextLater);
                main.postDelayed(sendNextLater, wait > 0 ? Math.min(wait, 20_000) : 2_000);
                return;
            }
        }
        final Piece p = OnlineEngine.usable(this) ? mergeWaiting(waitingPieces.pollFirst()) : waitingPieces.pollFirst();
        pieceInWhisper = p;
        // Friends mode: guess the speaker from the voice pitch, off the main thread, before Whisper runs
        if (speakerLabelsOn() && !OnlineEngine.usable(this)) runInBackground(speechWorker, () -> p.speaker = speakers.assign(p.audio));
        // safety net: if Whisper never answers for this piece, don't let the whole session freeze
        main.removeCallbacks(whisperWatchdog);
        main.postDelayed(whisperWatchdog, 30000);
        if (OnlineEngine.usable(this)) {
            sendPieceOnline(p);
            return;
        }
        recognizeOffline(p);
    }

    /** Joins the pieces waiting behind this one into one request (not with speaker labels: voices would mix). */
    private Piece mergeWaiting(Piece p) {
        if (speakerLabelsOn() || waitingPieces.isEmpty()) return p;
        ArrayList<Piece> take = new ArrayList<>();
        int total = p.audio.length;
        while (!waitingPieces.isEmpty()) {
            Piece q = waitingPieces.peekFirst();
            if (!(q.langs == p.langs || q.langs.equals(p.langs)) || total + q.audio.length > MAX_MERGED_SAMPLES) break;
            take.add(waitingPieces.pollFirst());
            total += q.audio.length;
        }
        if (take.isEmpty()) return p;
        float[] all = new float[total];
        System.arraycopy(p.audio, 0, all, 0, p.audio.length);
        int at = p.audio.length;
        for (Piece q : take) {
            System.arraycopy(q.audio, 0, all, at, q.audio.length);
            at += q.audio.length;
        }
        return new Piece(all, p.capturedAt, p.langs);
    }

    private void recognizeOffline(Piece p) {
        if (p.langs.size() >= 2) {
            recognizer.recognize(p.audio, 1, p.langs.get(0).getCode(), p.langs.get(1).getCode());
        } else {
            recognizer.recognize(p.audio, 1, p.langs.get(0).getCode());
        }
    }

    /** Cheap check (no network request): key saved + phone has internet. Tapping the light does the full check. */
    private void quickConnectionState() {
        if (OnlineEngine.getKey(this).isEmpty()) {
            setConn(CONN_OFF, "Offline · tap");
        } else if (OnlineEngine.usable(this)) {
            setConn(CONN_ON, OnlineEngine.usingSpeechBackup() ? "Online · backup" : "Online");
        } else {
            setConn(CONN_OFF, OnlineEngine.isEnabled(this) ? "Offline · tap" : "Offline");
        }
    }

    /** Re-checks internet and the Groq key right now and shows Online or Offline. */
    private void refreshConnection() {
        if (OnlineEngine.getKey(this).isEmpty()) {
            setStatus("No Groq key yet — press Start to add it for high accuracy", Ui.MUTED);
            setConn(CONN_OFF, "Offline · tap");
            return;
        }
        if (!OnlineEngine.isEnabled(this)) {
            setStatus("Online mode is switched off in Setup", Ui.MUTED);
            setConn(CONN_OFF, "Offline");
            return;
        }
        setConn(CONN_CHECKING, "Connecting…");
        OnlineEngine.clearBackOff();
        final String key = OnlineEngine.getKey(this);
        new Thread(() -> {
            final boolean net = OnlineEngine.hasInternet(this);
            final String error = net ? OnlineEngine.testKey(key) : "no internet";
            main.post(() -> {
                if (error == null) {
                    setStatus(listening ? listeningLabel() : "Ready", Ui.GOOD);
                    quickConnectionState();
                } else {
                    setStatus("Offline — " + error + ". Using the models in the phone.", Ui.WARN);
                    setConn(CONN_OFF, "Offline · tap");
                }
                refreshTopBar();
            });
        }).start();
    }

    private static final int CONN_ON = 0, CONN_OFF = 1, CONN_CHECKING = 2;

    /** The small light at the top right: green Online, red Offline (tap to reconnect), amber while checking. */
    private void setConn(int state, String label) {
        int color = state == CONN_ON ? Ui.GOOD : state == CONN_CHECKING ? Ui.WARN : Ui.RED;
        int fill = state == CONN_ON ? 0xFF123326 : state == CONN_CHECKING ? 0xFF3A2E12 : 0xFF3A1A22;
        connText.setText(label);
        connText.setTextColor(color);
        connBox.setBackground(Ui.rounded(this, fill, 0, 14));
        if (statusDot.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) statusDot.getBackground().mutate()).setColor(color);
        }
    }

    /** Gentle gold pulse around the Stop button while listening. */
    private void startPulse(boolean on) {
        // battery: no endless animation; a faint still ring while listening, one soft breath when speech starts
        if (pulse != null) { pulse.cancel(); pulse = null; }
        startHalo.setScaleX(1f);
        startHalo.setScaleY(1f);
        startHalo.setAlpha(on ? 0.25f : 0f);
    }

    private void breatheOnce() {
        if (!listening || paused || pulse != null) return;
        android.animation.ObjectAnimator sx = android.animation.ObjectAnimator.ofFloat(startHalo, "scaleX", 1f, 1.3f, 1f);
        android.animation.ObjectAnimator sy = android.animation.ObjectAnimator.ofFloat(startHalo, "scaleY", 1f, 1.3f, 1f);
        android.animation.ObjectAnimator a = android.animation.ObjectAnimator.ofFloat(startHalo, "alpha", 0.25f, 0.55f, 0.25f);
        pulse = new android.animation.AnimatorSet();
        pulse.playTogether(sx, sy, a);
        pulse.setDuration(1200);
        pulse.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) { pulse = null; }
        });
        pulse.start();
    }

    // ---- battery: dim the screen while listening, any touch brings it back
    private static final long DIM_AFTER_MILLIS = 30000;
    private boolean dimmed = false;
    private final Runnable dimTask = () -> {
        if (!listening || paused || !prefs().getBoolean("dimWhileListening", true)) return;
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 0.12f;
        getWindow().setAttributes(lp);
        dimmed = true;
    };

    private void scheduleDim() {
        main.removeCallbacks(dimTask);
        if (listening && !paused) main.postDelayed(dimTask, DIM_AFTER_MILLIS);
    }

    private void undim() {
        main.removeCallbacks(dimTask);
        if (dimmed) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            getWindow().setAttributes(lp);
            dimmed = false;
        }
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (ev.getAction() == android.view.MotionEvent.ACTION_DOWN) {
            undim();
            scheduleDim();
        }
        return super.dispatchTouchEvent(ev);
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
        // "Any language" = let Whisper detect it; one fixed language = tell Whisper (more accurate)
        final String fixedLanguage = !anyLanguage() && expected.size() == 1 ? expected.get(0).getCode() : null;
        final java.util.ArrayList<String> expectedCodes = new java.util.ArrayList<>();
        if (!anyLanguage()) for (CustomLocale l : expected) expectedCodes.add(shortCode(l.getCode()));
        runInBackground(speechWorker, () -> {
            try {
                OnlineEngine.Transcript first = OnlineEngine.transcribe(this, p.audio, prompt, fixedLanguage);
                // Whisper guessed a language you didn't choose (common with dialects): correct it
                if (fixedLanguage == null && !expectedCodes.isEmpty() && !first.text.isEmpty()) {
                    String heard = shortCode(first.languageCode);
                    if (expectedCodes.contains(heard)) {
                        foreignStreak = 0;
                    } else {
                        foreignStreak = heard.equals(foreignHeard) ? foreignStreak + 1 : 1;
                        foreignHeard = heard;
                    }
                    if (!expectedCodes.contains(heard)) {
                        if (expectedCodes.contains("ms") && (heard.equals("id") || heard.equals("in") || heard.equals("jw") || heard.equals("su"))) {
                            // Indonesian/Javanese/Sundanese guess for Malay: same words, just relabel
                            first = new OnlineEngine.Transcript(first.text, "ms", first.unclear);
                        } else if ((foreignStreak >= 2 && !heard.isEmpty()) || OnlineEngine.speechRequestsLastMinute() >= 16) {
                            // really that language (or too close to Groq's 20-a-minute limit to listen twice): keep what Whisper heard
                        } else {
                            String retry = first.text.matches("(?s).*[\\u0600-\\u06FF].*") && expectedCodes.contains("ar") ? "ar" : expectedCodes.get(0);
                            if (retry.equals("ar") && expectedCodes.size() > 1 && !first.text.matches("(?s).*[\\u0600-\\u06FF].*")) retry = expectedCodes.get(1);
                            first = OnlineEngine.transcribe(this, p.audio, prompt, retry);   // listen again in the right language
                        }
                    }
                }
                final OnlineEngine.Transcript t = first;
                // speaker labels: one voice check per sentence part, so an interruption starts a new line
                final java.util.ArrayList<String> groupTexts = new java.util.ArrayList<>();
                final java.util.ArrayList<Integer> groupSpeakers = new java.util.ArrayList<>();
                if (speakerLabelsOn() && !t.text.isEmpty()) splitBySpeaker(t, p.audio, groupTexts, groupSpeakers);
                main.post(() -> {
                    if (destroyed || pieceInWhisper != p) return;   // timed out, session stopped or screen closed
                    long capturedAt = takePending();
                    if (t.text.isEmpty()) return;
                    // in near-silence Whisper sometimes repeats its hint text back: ignore that
                    if (t.text.length() > 12 && prompt.toLowerCase(Locale.ROOT).contains(t.text.toLowerCase(Locale.ROOT).replaceAll("[.,!?]+$", ""))) return;
                    CustomLocale lang = t.languageCode.isEmpty() ? (expected.isEmpty() ? null : expected.get(0)) : CustomLocale.getInstance(t.languageCode);
                    if (lang == null) return;
                    if (groupTexts.size() > 1) {
                        for (int g = 0; g < groupTexts.size(); g++) accept(groupTexts.get(g), lang, capturedAt, t.unclear, groupSpeakers.get(g));
                    } else {
                        accept(t.text, lang, capturedAt, t.unclear, groupSpeakers.isEmpty() ? currentSpeaker : groupSpeakers.get(0));
                    }
                });
            } catch (final Exception e) {
                main.post(() -> {
                    if (pieceInWhisper != p || !listening) return;
                    Log.e(TAG, "online speech failed: " + e.getMessage());
                    if (e instanceof OnlineEngine.OnlineException && ((OnlineEngine.OnlineException) e).httpCode == 429
                            && !((OnlineEngine.OnlineException) e).dailyLimit) {
                        // too many this minute: keep this piece, wait as long as Groq asks, then send it with what came meanwhile
                        int used = OnlineEngine.speechRequestsLastMinute();
                        learnedSpeechLimit = Math.max(2, used - 1);
                        long ra = ((OnlineEngine.OnlineException) e).retryAfterMs;
                        speechPauseUntil = System.currentTimeMillis() + Math.max(2_000, Math.min(20_000, ra > 0 ? ra : 4_000));
                        main.removeCallbacks(whisperWatchdog);
                        pieceInWhisper = null;
                        waitingPieces.addFirst(p);
                        setStatus("Groq is busy — catching up in a few seconds, nothing is lost", Ui.MUTED);
                        sendNextPiece();
                        return;
                    }
                    OnlineEngine.backOff(e);
                    if (speakerLabelsOn()) runInBackground(speechWorker, () -> p.speaker = speakers.assign(p.audio));
                    setStatus("Online failed (" + e.getMessage() + ") — using offline", 0xFFE0A100);
                    recognizeOffline(p);   // same piece, offline model
                });
            }
        });
    }

    /** Hints for Whisper: the kind of speech plus the last line, so names and terms stay consistent. */
    private String whisperPrompt() {
        // Whisper reads about 220 words of hint; the end matters most, so the last line goes last.
        StringBuilder sb = new StringBuilder();
        String terms = Vocabulary.forWhisper(this);   // your names and terms, spelled the right way
        if (!terms.isEmpty()) sb.append(terms).append(' ');
        if (preset == Preset.KHUTBAH) {
            sb.append(asset("cheatsheet/whisper_khutbah.txt")).append(' ');
        }
        if (sb.length() > 500) sb.setLength(500);
        if (!lastOriginal.isEmpty()) {
            String last = lastOriginal.length() > 200 ? lastOriginal.substring(lastOriginal.length() - 200) : lastOriginal;
            sb.append(last);
        }
        return sb.toString().trim();
    }

    /** Speaker labels: on by default for Friends, can be turned on for any type from the menu. */
    private boolean speakerLabelsOn() {
        return prefs().getBoolean(preset.name() + "_speakers", preset == Preset.FRIENDS);
    }

    /**
     * Groups Whisper's sentence parts by voice: parts in a row from the same voice become one line,
     * and a new voice starts a new line. Runs on the speech thread (a few milliseconds per part).
     */
    private void splitBySpeaker(OnlineEngine.Transcript t, float[] audio, java.util.List<String> texts, java.util.List<Integer> who) {
        if (t.partTexts.isEmpty()) {
            texts.add(t.text);
            who.add(speakers.assign(audio));
            return;
        }
        int prev = -1;
        for (int i = 0; i < t.partTexts.size(); i++) {
            float[] time = t.partTimes.get(i);
            int s = speakers.assign(audio, Math.round(time[0] * 16000), Math.round(time[1] * 16000));
            if (s == 0) s = prev > 0 ? prev : 0;   // too short to tell: same as before
            if (s == prev && !texts.isEmpty()) {
                texts.set(texts.size() - 1, texts.get(texts.size() - 1) + " " + t.partTexts.get(i));
            } else {
                texts.add(t.partTexts.get(i));
                who.add(s);
            }
            prev = s;
        }
    }

    /** The language being heard right now, under the Input/Output button: "Hearing: Malay". */
    private void showHeardLanguage(CustomLocale language) {
        String name = languageTag(language, false).replace("(", "").replace(")", "").trim();
        if (name.equals(heardLanguage)) return;
        heardLanguage = name;
        refreshTopBar();
    }

    /** "(Malay) " or "(الملايو) " — the language name in the same script as the subtitle. */
    private static String languageTag(CustomLocale language, boolean arabic) {
        if (language == null) return "";
        String code = shortCode(language.getCode());
        if (code.isEmpty()) return "";
        java.util.Locale l = java.util.Locale.forLanguageTag(code);
        String name = arabic ? l.getDisplayLanguage(new java.util.Locale("ar")) : l.getDisplayLanguage(java.util.Locale.ENGLISH);
        if (name == null || name.isEmpty() || name.equalsIgnoreCase(code)) return "";
        return "(" + name + ")  ";
    }

    private static String shortCode(String code) {
        if (code == null) return "";
        int dash = code.indexOf('-');
        if (dash < 0) dash = code.indexOf('_');
        return (dash > 0 ? code.substring(0, dash) : code).toLowerCase(Locale.ROOT);
    }

    /** Offline: more than 3 pieces waiting. Online: waiting pieces are sent together, so only past ~50 s of speech. */
    private boolean tooFarBehind() {
        if (!OnlineEngine.usable(this)) return waitingPieces.size() > MAX_WAITING_FOR_WHISPER;
        long samples = 0;
        for (Piece q : waitingPieces) samples += q.audio.length;
        return samples > 2L * MAX_MERGED_SAMPLES;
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
    private final Runnable whisperWatchdog = () -> {
        if (pieceInWhisper != null) {
            Log.e(TAG, "Whisper timed out on a piece, moving on");
            takePending();
        }
    };

    private long takePending() {
        main.removeCallbacks(whisperWatchdog);
        long t = pieceInWhisper != null ? pieceInWhisper.capturedAt : System.currentTimeMillis();
        currentSpeaker = pieceInWhisper != null ? pieceInWhisper.speaker : 0;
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
        accept(text, language, capturedAt, false);
    }

    private void accept(String text, CustomLocale language, long capturedAt, boolean unclear) {
        accept(text, language, capturedAt, unclear, currentSpeaker);
    }

    private void accept(String text, CustomLocale language, long capturedAt, boolean unclear, int speaker) {
        if (!listening || text == null) return;
        text = text.trim();
        if (isJunk(text)) return;
        if ("ar".equals(shortCode(language.getCode()))) {
            text = athan.fix(text, System.currentTimeMillis());
            if (text == null) return;   // a broken tail or a word invented in the muezzin's pause
        }
        boolean athanPhrase = athan.snapped && "ar".equals(shortCode(language.getCode()));
        boolean quranFixed = false;
        if (!athanPhrase && "ar".equals(shortCode(language.getCode()))) {
            String verse = QuranSnap.snap(text);   // recited Quran heard badly: show the verse's own words
            if (verse != null) { text = verse; quranFixed = true; }
        }
        if (!athanPhrase && text.equalsIgnoreCase(lastOriginal) && text.length() < 40) return;   // Whisper repeating itself
        lastOriginal = text;

        Line line = new Line(text, language, capturedAt);
        line.unclear = unclear;
        line.speaker = speakerLabelsOn() ? speaker : 0;
        showHeardLanguage(language);
        addOriginal(line);

        boolean sameAsOutput = !preset.translate || (target != null && language.equalsLanguage(target));
        if (sameAsOutput && !quranFixed && OnlineEngine.chatUsable(this) && !ReferenceIndex.match(text).isEmpty()) {
            line.spellCheck = true;   // Arabic recitation that strongly matches the Quran/hadith: fix spelling only
        }
        if (sameAsOutput && !line.spellCheck) {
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
        if (OnlineEngine.chatUsable(this)) {
            translateOnline(line);
            return;
        }
        translateOffline(line);
    }

    private void translateOnline(final Line line) {
        final String context = recentOriginals(line, 3);
        String sheet = CheatSheet.get(this).match(line.original + "\n" + context);   // every mode: only the matching lines
        String terms = Vocabulary.forWhisper(this);
        if (!terms.isEmpty()) sheet = (sheet.isEmpty() ? "" : sheet + "\n") + terms + " Keep these names as written.";
        final String glossary = sheet;
        final String references = ReferenceIndex.match(line.original);                          // Quran/hadith, strict match only
        if (!references.isEmpty()) line.reference = references.substring(0, Math.max(0, references.indexOf(" |")));
        if (line.spellCheck) {
            runInBackground(translateWorker, () -> {
                String fixed;
                try {
                    fixed = OnlineEngine.correctSpelling(this, line.original, references);
                } catch (Exception e) {
                    fixed = line.original;   // if the check fails, show exactly what was heard
                }
                final String out = fixed;
                main.post(() -> {
                    translating = false;
                    line.translation = out;
                    finishLine(line);
                    translateNext();
                });
            });
            return;
        }
        final String source = englishName(line.language);
        final String targetName = englishName(target);
        final boolean khutbah = preset == Preset.KHUTBAH;
        final String rules = languageRules(line.language);
        runInBackground(translateWorker, () -> {
            try {
                final String out = OnlineEngine.translate(this, line.original, source, targetName, context, khutbah, glossary, references, rules);
                main.post(() -> {
                    translating = false;
                    line.translation = out;
                    finishLine(line);
                    translateNext();
                });
            } catch (final Exception e) {
                main.post(() -> {
                    Log.e(TAG, "online translation failed: " + e.getMessage());
                    OnlineEngine.backOffChat(e);   // speech stays online
                    setStatus("Online translation failed (" + e.getMessage() + ") — using offline", 0xFFE0A100);
                    translateOffline(line);   // translating stays true until the offline result arrives
                });
            }
        });
    }

    /** Short grammar notes for the language being translated (assets/rules/): Malay, English and Arabic for now. */
    private String languageRules(CustomLocale language) {
        String code = language == null ? "" : shortCode(language.getCode());
        String file = code.equals("ms") ? "malay" : code.equals("en") ? "english" : code.equals("ar") ? "arabic" : "";
        return file.isEmpty() ? "" : asset("rules/" + file + ".txt");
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
        if (line.spellCheck) {   // offline there's no spelling check: show what was heard
            translating = false;
            line.translation = line.original;
            finishLine(line);
            translateNext();
            return;
        }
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
        if (listening && line.translation != null) {
            lastShownLine = line.translation;
            LiveService.update(this, notificationTitle(), line.translation);
            FloatingSubtitles.update(this, line.translation);
        }
        if (!listening && pendingExport != null && !translating && translationQueue.isEmpty()) {
            exportFinished(pendingExport);
        }
    }

    private void exportFinished(File file) {
        pendingExport = null;
        boolean exported = file != null && SessionStore.exportToDownloads(this, file);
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

    private static int presetIcon(Preset p) {
        switch (p) {
            case KHUTBAH: return R.drawable.ic_lt_mosque;
            case LECTURE: return R.drawable.ic_lt_book;
            case TRANSCRIPT: return R.drawable.ic_lt_doc;
            default: return R.drawable.ic_lt_chat;
        }
    }

    /** Tap the type name: the four session types slide up as cards. */
    private void showTypeSheet() {
        if (listening) {
            Toast.makeText(this, "Stop first to change the type", Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout[] box = new LinearLayout[1];
        final android.app.Dialog sheet = Ui.sheet(this, "Session type", box);
        for (final Preset p : Preset.values()) {
            Preset saved = preset;
            preset = p;
            loadLanguages();
            String langs = describeLanguages();
            preset = saved;
            box[0].addView(Ui.pressCard(this, presetIcon(p), p.title, langs, p == saved, () -> {
                preset = p;
                prefs().edit().putString("preset", preset.name()).apply();
                loadLanguages();
                refreshTopBar();
                refreshSetupBanner();
                sheet.dismiss();
            }));
        }
        loadLanguages();   // back to the current type's languages
        sheet.show();
    }

    private void showLanguageMenu() {
        showLanguageSheet();
    }

    private boolean anyLanguage() {
        return prefs().getBoolean(preset.name() + "_auto", true);
    }

    /** Tap the Input → Output chip: what to listen for, and what to show. Each type keeps its own. */
    private void showLanguageSheet() {
        if (listening) {
            Toast.makeText(this, "Stop first to change languages", Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout[] box = new LinearLayout[1];
        final android.app.Dialog sheet = Ui.sheet(this, "Languages", box);
        String input;
        String inputNote;
        if (anyLanguage() && OnlineEngine.isEnabled(this)) {
            input = "Any language";
            inputNote = "Detects Malay, English, Arabic… by itself. Offline: " + spokenNames();
        } else {
            input = spokenNames();
            inputNote = OnlineEngine.isEnabled(this) ? "Only these languages" : "Offline listens for up to 2 languages";
        }
        box[0].addView(Ui.pressCard(this, phoneSound ? R.drawable.ic_lt_phone : R.drawable.ic_lt_mic,
                "LISTEN FROM\n" + (phoneSound ? "Phone sound" : "Microphone"),
                phoneSound ? "Videos and live streams playing on this phone" : "People speaking in the room", false, () -> {
                    sheet.dismiss();
                    pickSource();
                }));
        View gap = new View(this);
        box[0].addView(gap, new LinearLayout.LayoutParams(1, dp(10)));
        box[0].addView(Ui.pressCard(this, R.drawable.ic_lt_mic, "LISTEN FOR (Input)\n" + input, inputNote, false, () -> {
            sheet.dismiss();
            pickInput();
        }));
        LinearLayout arrow = new LinearLayout(this);
        arrow.setGravity(android.view.Gravity.CENTER);
        LinearLayout circle = new LinearLayout(this);
        circle.setGravity(android.view.Gravity.CENTER);
        circle.setBackground(Ui.rounded(this, Ui.GOLD, 0, 16));
        circle.addView(Ui.icon(this, R.drawable.ic_lt_arrowdown, Ui.BG, 18));
        arrow.addView(circle, new LinearLayout.LayoutParams(dp(32), dp(32)));
        arrow.setPadding(0, dp(6), 0, 0);
        box[0].addView(arrow);
        if (preset.translate) {
            box[0].addView(Ui.pressCard(this, R.drawable.ic_lt_globe, "TRANSLATE INTO (Output)\n" + (target != null ? target.getDisplayLanguage() : "Choose"),
                    "Shown big on the screen", false, () -> {
                        sheet.dismiss();
                        pickTargetLanguage();
                    }));
        } else {
            box[0].addView(Ui.pressCard(this, R.drawable.ic_lt_doc, "OUTPUT\nSame as input", "Transcript only: nothing is translated", false, () -> {}));
        }
        TextView note = Ui.text(this, "Saved for " + preset.title + " only. Each type keeps its own.", 12, Ui.DIM, false);
        note.setGravity(android.view.Gravity.CENTER);
        note.setPadding(0, dp(14), 0, 0);
        box[0].addView(note);
        sheet.show();
    }

    /** Floating subtitles over other apps: needs Android's "Display over other apps" permission once. */
    private void toggleFloating() {
        boolean on = !(FloatingSubtitles.enabled(this) && FloatingSubtitles.allowed(this));
        FloatingSubtitles.setEnabled(this, on);
        if (on && !FloatingSubtitles.allowed(this)) {
            Toast.makeText(this, "Turn on “Display over other apps” for Live Translator, then come back", Toast.LENGTH_LONG).show();
            try {
                startActivity(FloatingSubtitles.permissionIntent(this));
            } catch (Exception e) {
                Toast.makeText(this, "Open Settings › Apps › Live Translator › Display over other apps", Toast.LENGTH_LONG).show();
            }
        } else {
            Toast.makeText(this, on ? "Floating subtitles on: leave the app while listening to see them" : "Floating subtitles off", Toast.LENGTH_LONG).show();
        }
    }

    /** Microphone or the phone's own sound. Saved for all types. */
    private void pickSource() {
        LinearLayout[] box = new LinearLayout[1];
        final android.app.Dialog sheet = Ui.sheet(this, "Listen from", box);
        box[0].addView(Ui.pressCard(this, R.drawable.ic_lt_mic, "Microphone", "Khutbah, lectures, friends: people in the room", !phoneSound, () -> {
            setSource(false);
            sheet.dismiss();
        }));
        View gap = new View(this);
        box[0].addView(gap, new LinearLayout.LayoutParams(1, dp(10)));
        boolean supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        box[0].addView(Ui.pressCard(this, R.drawable.ic_lt_phone, "Phone sound",
                supported ? "YouTube, live streams, recorded lectures playing on this phone" : "Needs Android 10 or newer", phoneSound, () -> {
                    if (!supported) {
                        Toast.makeText(this, "Phone sound needs Android 10 or newer", Toast.LENGTH_LONG).show();
                        return;
                    }
                    setSource(true);
                    sheet.dismiss();
                }));
        TextView note = Ui.text(this, "Phone sound: Android asks for permission each time you press Start. "
                + "Some apps (calls, Netflix) block their sound from being shared.", 12, Ui.DIM, false);
        note.setPadding(dp(4), dp(14), dp(4), 0);
        box[0].addView(note);
        sheet.show();
    }

    private void setSource(boolean phone) {
        phoneSound = phone;
        prefs().edit().putString("listenFrom", phone ? "phone" : "mic").apply();
        refreshTopBar();
    }

    private String spokenNames() {
        StringBuilder sb = new StringBuilder();
        for (CustomLocale l : expected) {
            if (sb.length() > 0) sb.append(" + ");
            sb.append(l.getDisplayLanguage());
        }
        return sb.length() == 0 ? "Choose" : sb.toString();
    }

    /** Input: "Any language", or 1–2 fixed languages. */
    private void pickInput() {
        final ArrayList<CustomLocale> all = sorted(Recognizer.getSupportedLanguages(this));
        final boolean[] auto = {anyLanguage()};
        final ArrayList<CustomLocale> picked = new ArrayList<>(expected);
        LinearLayout[] box = new LinearLayout[1];
        final android.app.Dialog sheet = Ui.sheet(this, "Listen for (Input)", box);
        final LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        final Runnable[] redraw = new Runnable[1];
        redraw[0] = () -> {
            list.removeAllViews();
            list.addView(Ui.pressCard(this, R.drawable.ic_lt_globe, "Any language", "Online: detects the language by itself", auto[0], () -> {
                auto[0] = true;
                redraw[0].run();
            }));
            TextView hint = Ui.text(this, "Or only these (up to 2, also used offline):", 13, Ui.MUTED, false);
            hint.setPadding(dp(4), dp(16), 0, dp(2));
            list.addView(hint);
            for (final CustomLocale l : favouritesFirst(all)) {
                final boolean on = CustomLocale.containsLanguage(picked, l);
                list.addView(languageRow(l.getDisplayLanguage(), on && !auto[0] || on && auto[0] && false, on, () -> {
                    if (on) {
                        if (picked.size() > 1) for (int i = 0; i < picked.size(); i++) if (picked.get(i).equalsLanguage(l)) { picked.remove(i); break; }
                    } else {
                        if (picked.size() >= 2) picked.remove(0);
                        picked.add(l);
                    }
                    auto[0] = false;
                    redraw[0].run();
                }));
            }
        };
        redraw[0].run();
        box[0].addView(list);
        TextView save = Ui.button(this, "Save", true, v -> {
            if (picked.isEmpty()) return;
            expected = picked;
            prefs().edit().putBoolean(preset.name() + "_auto", auto[0]).apply();
            saveLanguages();
            refreshTopBar();
            refreshSetupBanner();
            sheet.dismiss();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(16);
        box[0].addView(save, lp);
        sheet.show();
    }

    /** Malay, English, Arabic first, then the rest. */
    private ArrayList<CustomLocale> favouritesFirst(ArrayList<CustomLocale> all) {
        ArrayList<CustomLocale> out = new ArrayList<>();
        for (String code : new String[]{"ms", "en", "ar"}) {
            CustomLocale l = find(all, code);
            if (l != null) out.add(l);
        }
        for (CustomLocale l : all) if (!CustomLocale.containsLanguage(out, l)) out.add(l);
        return out;
    }

    private View languageRow(String name, boolean highlighted, boolean checked, Runnable onTap) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(6), dp(13), dp(6), dp(13));
        TextView t = Ui.text(this, name, 15, checked ? Ui.GOLD : Ui.TEXT, checked);
        row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (checked) row.addView(Ui.icon(this, R.drawable.ic_lt_check, Ui.GOLD, 20));
        row.setOnClickListener(v -> {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            onTap.run();
        });
        return row;
    }

    private void pickTargetLanguage() {
        final ArrayList<CustomLocale> online = sorted(Recognizer.getSupportedLanguages(this));
        final ArrayList<CustomLocale> all = OnlineEngine.isEnabled(this) ? online : sorted(global.getLanguages(Global.RTranslatorMode.WALKIE_TALKIE_MODE, true));
        LinearLayout[] box = new LinearLayout[1];
        final android.app.Dialog sheet = Ui.sheet(this, "Translate into (Output)", box);
        final android.widget.EditText search = new android.widget.EditText(this);
        search.setHint("Search languages");
        search.setHintTextColor(Ui.DIM);
        search.setTextColor(Ui.TEXT);
        search.setSingleLine(true);
        search.setBackground(Ui.rounded(this, Ui.CARD, Ui.STROKE, 14));
        search.setPadding(dp(14), dp(11), dp(14), dp(11));
        box[0].addView(search);
        final LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        box[0].addView(list);
        final Runnable[] fill = new Runnable[1];
        fill[0] = () -> {
            list.removeAllViews();
            String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            for (final CustomLocale l : favouritesFirst(all)) {
                if (!q.isEmpty() && !l.getDisplayLanguage().toLowerCase(Locale.ROOT).contains(q)) continue;
                boolean on = target != null && l.equalsLanguage(target);
                list.addView(languageRow(l.getDisplayLanguage(), on, on, () -> {
                    target = l;
                    saveLanguages();
                    refreshTopBar();
                    refreshSetupBanner();
                    sheet.dismiss();
                }));
            }
        };
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence a, int b, int c, int d) {}
            @Override public void onTextChanged(CharSequence a, int b, int c, int d) {}
            @Override public void afterTextChanged(android.text.Editable e) { fill[0].run(); }
        });
        fill[0].run();
        if (!OnlineEngine.isEnabled(this)) {
            TextView more = Ui.text(this, "Missing one? Offline needs its language pack: ⋮ › Setup", 12, Ui.DIM, false);
            more.setPadding(dp(4), dp(10), 0, 0);
            box[0].addView(more);
        }
        sheet.show();
    }

    private void showMainMenu() {
        int lines = CheatSheet.get(this).size();
        Ui.menu(menuButton,
                new Ui.MenuItem(R.drawable.ic_lt_history, "History", "All saved sessions", 0, () -> startActivity(new Intent(this, HistoryActivity.class))),
                new Ui.MenuItem(R.drawable.ic_lt_textsize, "Text size", null, 0, this::showTextSize),
                new Ui.MenuItem(R.drawable.ic_lt_globe, "Languages", describeLanguages(), 0, this::showLanguageSheet),
                new Ui.MenuItem(R.drawable.ic_lt_history, "Listening time", limitLabel()
                        + (listenLimit() == LIMIT_AUTO ? " · stops after 15 min of silence" : ""), 0, this::showListenTimeSheet),
                new Ui.MenuItem(R.drawable.ic_lt_chat, "Speaker labels", speakerLabelsOn() ? "On · ● 1, ● 2 for each voice" : "Off", 0, () -> {
                    boolean on = !speakerLabelsOn();
                    prefs().edit().putBoolean(preset.name() + "_speakers", on).apply();
                    Toast.makeText(this, on ? "Speaker labels on for " + preset.title : "Speaker labels off", Toast.LENGTH_SHORT).show();
                }),
                new Ui.MenuItem(R.drawable.ic_lt_hourglass, "Temporary mode", temporary() ? "On · shows live, nothing is saved" : "Off · sessions are saved to History", 0, () -> {
                    if (listening) { Toast.makeText(this, "Stop first to change this", Toast.LENGTH_SHORT).show(); return; }
                    boolean on = !temporary();
                    prefs().edit().putBoolean("temporary", on).apply();
                    Toast.makeText(this, on ? "Temporary mode on — nothing will be saved" : "Temporary mode off — sessions are saved again", Toast.LENGTH_SHORT).show();
                    setStatus("Ready", 0xFF5C6678);
                }),
                new Ui.MenuItem(R.drawable.ic_lt_layers, "Floating subtitles",
                        FloatingSubtitles.enabled(this) && FloatingSubtitles.allowed(this) ? "On · over other apps" : "Off", 0, this::toggleFloating),
                new Ui.MenuItem(phoneSound ? R.drawable.ic_lt_phone : R.drawable.ic_lt_mic, "Listen from", phoneSound ? "Phone sound" : "Microphone", 0, () -> {
                    if (listening) Toast.makeText(this, "Stop first to change this", Toast.LENGTH_SHORT).show(); else pickSource();
                }),
                new Ui.MenuItem(R.drawable.ic_lt_notebook, "Cheat sheet", lines + " lines · Quran and hadith check", 0, this::openSettings),
                new Ui.MenuItem(R.drawable.ic_lt_sliders, "Setup", "Online key, speed, packs", 0, this::openSettings),
                null,
                new Ui.MenuItem(R.drawable.ic_lt_refresh, "Check for updates", "Version " + nie.translator.rtranslator.BuildConfig.VERSION_NAME, 0, () -> { if (updater != null) updater.check(true); }));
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
        if (temporary()) {   // nothing is written at all
            sessionFile = null;
            sessionHeader = null;
            return;
        }
        String stamp = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date());
        sessionFile = new File(sessionsDir(), stamp + "_" + preset.name().toLowerCase(Locale.US) + ".txt");
        sessionHeader = "Live Translator — " + new SimpleDateFormat("EEE d MMM yyyy, h:mm a", Locale.US).format(new Date()) + "\n"
                + preset.title + ": " + describeLanguages() + "\n\n";
    }

    private void appendToSession(Line line) {
        StringBuilder sb = new StringBuilder();
        sb.append("[").append(clock.format(new Date(line.capturedAt))).append("] ");
        if (line.speaker > 0) sb.append("Speaker ").append(line.speaker).append(": ");
        if (preset.translate && line.translation != null && !line.translation.equals(line.original)) {
            sb.append(line.translation).append("\n    (").append(line.language.getCode()).append(") ").append(line.original);
        } else {
            sb.append(line.original);
        }
        if (line.reference != null && !line.reference.isEmpty()) sb.append("\n    [spelling checked: ").append(line.reference).append("]");
        sb.append("\n\n");
        writeToSession(sb.toString());
    }

    private void writeToSession(String text) {
        if (sessionFile == null) return;
        if (!sessionFile.exists() && sessionHeader != null) text = sessionHeader + text;   // first line: the file starts now
        try (FileOutputStream out = new FileOutputStream(sessionFile, true)) {   // append: nothing lost if the app crashes
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "could not save session", e);
        }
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
        phoneSound = "phone".equals(p.getString("listenFrom", "mic"));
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
        modeButton.setText(preset.title);
        languageButton.setText(describeLanguages());
        // under the button, while listening: what it's hearing right now, e.g. "● Hearing Malay"
        if (heardText != null) {
            boolean show = listening && !heardLanguage.isEmpty();
            heardText.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) heardText.setText("●  Hearing " + heardLanguage);
        }
        // a small phone mark on the language chip when listening to the phone's own sound
        android.graphics.drawable.Drawable mark = null;
        if (phoneSound) {
            mark = ContextCompat.getDrawable(this, R.drawable.ic_lt_phone);
            if (mark != null) mark.setBounds(0, 0, dp(15), dp(15));
        }
        languageButton.setCompoundDrawablesRelative(mark, null, null, null);
        languageButton.setCompoundDrawablePadding(dp(6));
        originalBar.setVisibility(preset.translate ? View.VISIBLE : View.GONE);
    }

    private String describeLanguages() {
        if (OnlineEngine.isEnabled(this) && anyLanguage()) {   // online Whisper detects any language by itself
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
        String where = phoneSound && recorder != null && recorder.isCapturingPlayback() ? " · Phone sound" : "";
        String until = "";
        int limit = listenLimit();
        if (limit > 0 && sessionEndsAt > 0) {
            until = " · until " + new java.text.SimpleDateFormat("h:mm a", Locale.US).format(new Date(sessionEndsAt));
        } else if (limit == LIMIT_UNTIL_STOP) {
            until = " · until you stop";
        }
        return (OnlineEngine.usable(this) ? "Listening · Online" : "Listening · Offline") + where + until;
    }

    private void setStatus(String text, int color) {
        if (connBox != null) quickConnectionState();   // the light always tells the truth (it said "Online" while offline)
        // routine states live in the light at the top; this line only shows when something needs attention
        boolean routine = text == null || text.isEmpty() || text.equals("Ready") || text.startsWith("Listening");
        if (routine && temporary()) {   // a quiet reminder, so a khutbah is never lost by surprise
            statusText.setText("⌛ Temporary mode · nothing is saved");
            statusText.setTextColor(Ui.MUTED);
            statusRow.setVisibility(View.VISIBLE);
        } else {
            statusText.setText(routine ? "" : text);
            statusText.setTextColor(color == 0xFF2ECC71 ? Ui.GOOD : color);
            statusRow.setVisibility(routine && lagText.getText().length() == 0 ? View.GONE : View.VISIBLE);
        }
        if (text != null && text.startsWith("Listening")) {
            boolean online = OnlineEngine.usable(this);
            setConn(online ? CONN_ON : CONN_OFF, online ? "Online" : "Offline");
        }
    }

    private boolean isJunk(String text) {
        if (text == null) return true;
        String t = text.trim();
        if (t.isEmpty() || t.equals(Recognizer.UNDEFINED_TEXT)) return true;
        if (t.length() >= 1 && (t.charAt(0) == '[' || t.charAt(0) == '(' || t.charAt(0) == '♪')) return true;   // [music], (applause)
        String lower = t.toLowerCase(Locale.ROOT);
        for (String j : JUNK) if (lower.contains(j)) return true;
        String bare = lower.replaceAll("[\\p{M}\\p{P}\\p{S}]", "").replaceAll("\\s+", " ").trim();
        for (String j : JUNK_ALONE) if (bare.equals(j)) return true;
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
            if (line.translation != null && !line.isMarker) {
                // before the line: who said it (Friends mode) and the language it was spoken in, e.g. (Malay)
                // after the line: a quiet note when the speech wasn't clear
                boolean arabic = SessionStore.hasArabic(shown);
                String tag = line.speaker > 0 ? "● " + line.speaker + "  " : "";
                String lang = "";   // the spoken language shows at the top (under Input/Output), not on every line
                String note = line.unclear ? (arabic ? "  · غير واضح" : "  · unclear") : "";
                android.text.SpannableString sp = new android.text.SpannableString(tag + lang + shown + note);
                if (!tag.isEmpty()) {
                    int color = SPEAKER_COLORS[(line.speaker - 1) % SPEAKER_COLORS.length];
                    sp.setSpan(new android.text.style.ForegroundColorSpan(color), 0, tag.length(), 0);
                    sp.setSpan(new android.text.style.RelativeSizeSpan(0.6f), 0, tag.length(), 0);
                }
                if (!lang.isEmpty()) {
                    int from = tag.length(), to = from + lang.length();
                    sp.setSpan(new android.text.style.ForegroundColorSpan(Ui.MUTED), from, to, 0);
                    sp.setSpan(new android.text.style.RelativeSizeSpan(0.55f), from, to, 0);
                }
                if (!note.isEmpty()) {
                    sp.setSpan(new android.text.style.RelativeSizeSpan(0.55f), sp.length() - note.length(), sp.length(), 0);
                    sp.setSpan(new android.text.style.ForegroundColorSpan(Ui.GOLD_DARK), sp.length() - note.length(), sp.length(), 0);
                }
                holder.text.setText(sp);
            } else {
                holder.text.setText(shown);
            }
            holder.text.setTextSize(TypedValue.COMPLEX_UNIT_SP, latest ? textSizeSp : textSizeSp * 0.8f);
            holder.text.setTextColor(latest ? (line.done ? Ui.TEXT : 0xFFE8D9A8) : (position == lines.size() - 2 ? 0xFF8A91A8 : 0xFF5E6680));
            Ui.fontFor(holder.text, shown, latest);
            holder.text.setAlpha(1f);
            holder.text.setTranslationY(0);
            if (line.isMarker) {
                holder.text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                holder.text.setTextColor(Ui.GOLD_DARK);
                holder.text.setTypeface(Ui.ui(LiveActivity.this, false), Typeface.ITALIC);
            } else if (line.untranslated) {
                holder.text.setTextColor(Ui.DIM);
            }
            // the newest line fades in softly, once
            if (latest && line.done && line != lastAnimated) {
                lastAnimated = line;
                holder.text.setAlpha(0f);
                holder.text.setTranslationY(dp(10));
                holder.text.animate().alpha(1f).translationY(0).setDuration(260).start();
            }
        }

        @Override
        public int getItemCount() {
            return lines.size();
        }
    }
}
