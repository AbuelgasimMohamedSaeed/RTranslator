package nie.translator.rtranslator.live;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import nie.translator.rtranslator.R;

/**
 * Keeps live subtitles running when the app is in the background or the screen is off.
 * The listening itself stays in {@link LiveActivity}; this service only tells Android
 * "this app is working for the user" (so the mic, the network and the CPU stay available),
 * shows the latest line in the notification, and, for "Phone sound", owns the screen-sound
 * permission (MediaProjection), which Android only hands to a running foreground service.
 */
public class LiveService extends Service {
    private static final String TAG = "LiveService";
    private static final String CHANNEL = "live_subtitles";
    private static final int NOTIFICATION_ID = 4711;
    private static final String ACTION_START = "start";
    private static final String ACTION_STOP = "stop";
    private static final String EXTRA_PHONE_SOUND = "phone_sound";
    private static final String EXTRA_RESULT_CODE = "result_code";
    private static final String EXTRA_RESULT_DATA = "result_data";
    private static final String EXTRA_TITLE = "title";
    private static final long MAX_WAKE_MILLIS = 10 * 60 * 60 * 1000L;   // safety limit: 10 hours (covers the longest listening time)

    /** Talks back to the screen (always called on the main thread). */
    public interface Listener {
        /** Phone sound is ready to be captured (or failed: projection == null). */
        void onCaptureReady(@Nullable MediaProjection projection);
        /** The user pressed Stop in the notification, or Android ended the phone-sound capture. */
        void onStopRequested();
    }

    private static volatile Listener listener;
    private static volatile MediaProjection projection;
    private static volatile boolean running;

    private PowerManager.WakeLock wakeLock;
    private final Handler main = new Handler(Looper.getMainLooper());

    public static void setListener(@Nullable Listener l) {
        listener = l;
    }

    public static boolean isRunning() {
        return running;
    }

    @Nullable
    public static MediaProjection projection() {
        return projection;
    }

    /** Microphone: start right away. Phone sound: pass the permission result from the system dialog. */
    public static void start(Context c, boolean phoneSound, int resultCode, @Nullable Intent resultData, String title) {
        Intent i = new Intent(c, LiveService.class).setAction(ACTION_START)
                .putExtra(EXTRA_PHONE_SOUND, phoneSound)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_TITLE, title);
        if (resultData != null) i.putExtra(EXTRA_RESULT_DATA, resultData);
        try {
            ContextCompat.startForegroundService(c, i);
        } catch (Exception e) {   // Android refused: the screen keeps working, only background mode is lost
            Log.e(TAG, "could not start the background service", e);
            if (phoneSound) {
                Listener l = listener;
                if (l != null) l.onCaptureReady(null);
            }
        }
    }

    /** Puts the latest subtitle line in the notification (directly, no trip through the service). */
    public static void update(Context c, String title, String text) {
        if (!running) return;
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, build(c.getApplicationContext(), title, text));
        } catch (Exception e) {
            Log.w(TAG, "update skipped", e);   // never let a notification update break the subtitles
        }
    }

    private static final String CHANNEL_ENDED = "live_ended";
    private static final int ENDED_ID = 4712;

    /** A silent note (no sound, no vibration) that a session ended by itself. */
    public static void notifyEnded(Context c, String text) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (nm.getNotificationChannel(CHANNEL_ENDED) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ENDED, "Session ended", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Silent note when listening stops by itself");
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            Intent open = new Intent(c, HistoryActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(c, 3, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nm.notify(ENDED_ID, new NotificationCompat.Builder(c, CHANNEL_ENDED)
                    .setSmallIcon(R.drawable.ic_lt_notif)
                    .setColor(Ui.GOLD)
                    .setContentTitle("Live Translator stopped")
                    .setContentText(text)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .build());
        } catch (Exception e) {
            Log.w(TAG, "ended note skipped", e);
        }
    }

    public static void stop(Context c) {
        if (!running && projection == null) return;
        c.stopService(new Intent(c, LiveService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (action == null) {   // restarted by Android after a crash: there is nothing to continue
            stopSelf();
            return START_NOT_STICKY;
        }
        switch (action) {
            case ACTION_START:
                begin(intent);
                break;
            case ACTION_STOP:
                main.post(() -> {
                    Listener l = listener;
                    if (l != null) l.onStopRequested(); else stopSelf();
                });
                break;
        }
        return START_NOT_STICKY;
    }

    private void begin(Intent intent) {
        boolean phoneSound = intent.getBooleanExtra(EXTRA_PHONE_SOUND, false) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        Notification n = build(this, intent.getStringExtra(EXTRA_TITLE), phoneSound ? "Listening to the phone's sound" : "Listening");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                if (phoneSound) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                startForeground(NOTIFICATION_ID, n, type);
            } else if (phoneSound) {   // Android 10 has no microphone type yet
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (Exception e) {
            Log.e(TAG, "could not start in the foreground", e);
            if (phoneSound) deliverCapture(null);
            stopSelf();
            return;
        }
        running = true;
        holdWakeLock();

        if (phoneSound) {
            // Android only gives the phone-sound permission to an app that is already running in the foreground
            MediaProjection p = null;
            try {
                Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
                int code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
                MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                if (m != null && data != null) p = m.getMediaProjection(code, data);
            } catch (Exception e) {
                Log.e(TAG, "phone sound permission failed", e);
            }
            releaseProjection();
            if (p != null) {
                p.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {   // the user ended it from the status bar, or Android did
                        if (projection == null) return;
                        projection = null;
                        Listener l = listener;
                        if (l != null) l.onStopRequested();
                    }
                }, main);
            }
            projection = p;
            deliverCapture(p);
        }
    }

    private void deliverCapture(@Nullable MediaProjection p) {
        main.post(() -> {
            Listener l = listener;
            if (l != null) l.onCaptureReady(p);
        });
    }

    private static Notification build(Context c, @Nullable String title, @Nullable String text) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Live subtitles", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shows the latest line while the app listens in the background");
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        Intent open = new Intent(c, LiveActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        PendingIntent openPi = PendingIntent.getActivity(c, 1, open, piFlags);
        PendingIntent stopPi = PendingIntent.getService(c, 2, new Intent(c, LiveService.class).setAction(ACTION_STOP), piFlags);
        String body = text == null || text.isEmpty() ? "Listening" : text;
        return new NotificationCompat.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_lt_notif)
                .setColor(Ui.GOLD)
                .setContentTitle(title == null || title.isEmpty() ? "Live Translator" : title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(openPi)
                .addAction(0, "Stop", stopPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
    }

    /** Keeps the processor awake with the screen off, so the subtitles don't freeze. Released on Stop. */
    private void holdWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveTranslator:listening");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(MAX_WAKE_MILLIS);
    }

    private static void releaseProjection() {
        MediaProjection p = projection;
        projection = null;
        if (p != null) {
            try {
                p.stop();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        releaseProjection();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
