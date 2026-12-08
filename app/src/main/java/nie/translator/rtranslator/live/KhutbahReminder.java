package nie.translator.rtranslator.live;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import java.util.Calendar;

import nie.translator.rtranslator.R;

/**
 * Friday reminder before the khutbah. Tap it: the app opens in Khutbah mode. "Start listening": it opens and starts.
 * Silent (no sound, no vibration) — you may already be in the mosque.
 */
public class KhutbahReminder extends BroadcastReceiver {
    private static final String TAG = "KhutbahReminder";
    private static final String CHANNEL = "khutbah_reminder";
    private static final int NOTIFICATION_ID = 4713;
    public static final String EXTRA_PRESET = "open_preset";
    public static final String EXTRA_AUTOSTART = "autostart";
    private static final int DEFAULT_MINUTES = 12 * 60 + 45;   // 12:45 PM

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("live_translator", Context.MODE_PRIVATE);
    }

    public static boolean isOn(Context c) {
        return prefs(c).getBoolean("fridayReminder", false);
    }

    /** Minutes after midnight, e.g. 765 = 12:45 PM. */
    public static int minutes(Context c) {
        return prefs(c).getInt("fridayReminderAt", DEFAULT_MINUTES);
    }

    public static String timeLabel(Context c) {
        int m = minutes(c);
        int h = m / 60, min = m % 60;
        return String.format(java.util.Locale.US, "%d:%02d %s", h % 12 == 0 ? 12 : h % 12, min, h < 12 ? "AM" : "PM");
    }

    public static void set(Context c, boolean on, int minutes) {
        prefs(c).edit().putBoolean("fridayReminder", on).putInt("fridayReminderAt", minutes).apply();
        schedule(c);
    }

    /** Next Friday at the chosen time (today if it's Friday and the time hasn't passed). Cancels when off. */
    public static void schedule(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = PendingIntent.getBroadcast(c, 10, new Intent(c, KhutbahReminder.class).setAction("remind"),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.cancel(pi);
        if (!isOn(c)) return;
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextFriday(System.currentTimeMillis(), minutes(c)), pi);
    }

    static long nextFriday(long now, int minutes) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        cal.set(Calendar.HOUR_OF_DAY, minutes / 60);
        cal.set(Calendar.MINUTE, minutes % 60);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        int days = (Calendar.FRIDAY - cal.get(Calendar.DAY_OF_WEEK) + 7) % 7;
        cal.add(Calendar.DAY_OF_MONTH, days);
        if (cal.getTimeInMillis() <= now) cal.add(Calendar.DAY_OF_MONTH, 7);
        return cal.getTimeInMillis();
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            schedule(c);   // alarms are cleared by a restart or an update
            return;
        }
        if (!"remind".equals(action) || !isOn(c)) return;
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                if (nm.getNotificationChannel(CHANNEL) == null) {
                    NotificationChannel ch = new NotificationChannel(CHANNEL, "Friday khutbah reminder", NotificationManager.IMPORTANCE_DEFAULT);
                    ch.setDescription("A quiet reminder before the Friday khutbah");
                    ch.setSound(null, null);
                    ch.enableVibration(false);
                    nm.createNotificationChannel(ch);
                }
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
                Intent open = new Intent(c, LiveActivity.class).putExtra(EXTRA_PRESET, "KHUTBAH")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                Intent start = new Intent(c, LiveActivity.class).putExtra(EXTRA_PRESET, "KHUTBAH").putExtra(EXTRA_AUTOSTART, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                nm.notify(NOTIFICATION_ID, new NotificationCompat.Builder(c, CHANNEL)
                        .setSmallIcon(R.drawable.ic_lt_notif)
                        .setColor(Ui.GOLD)
                        .setContentTitle("Jumu'ah today")
                        .setContentText("Live subtitles for the khutbah are ready. Tap to open.")
                        .setContentIntent(PendingIntent.getActivity(c, 11, open, flags))
                        .addAction(0, "Start listening", PendingIntent.getActivity(c, 12, start, flags))
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(true)
                        .build());
            }
        } catch (Exception e) {
            Log.w(TAG, "reminder not shown", e);
        }
        schedule(c);   // next Friday
    }
}
