/*
 * Live Translator — checks GitHub Releases for a newer version, downloads it with a progress
 * bar and opens Android's installer. Android always asks the user to tap "Install" — no app can skip that.
 */

package nie.translator.rtranslator.live;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

import nie.translator.rtranslator.BuildConfig;

public class UpdateChecker {
    private static final String LATEST_RELEASE = "https://api.github.com/repos/AbuelgasimMohamedSaeed/RTranslator/releases/latest";
    private static final String APK_FILE = "LiveTranslator-update.apk";

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private long downloadId = -1;
    private boolean waitingForInstallPermission = false;

    public UpdateChecker(Activity activity) {
        this.activity = activity;
    }

    /** @param userAsked true when started from the menu: then also say "you're up to date" or show errors. */
    public void check(final boolean userAsked) {
        // quiet checks at most every 3 hours: saves data and battery when the app is opened often
        android.content.SharedPreferences prefs = activity.getSharedPreferences("live_translator", android.content.Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (!userAsked && now - prefs.getLong("lastUpdateCheck", 0) < 3 * 60 * 60 * 1000L) return;
        prefs.edit().putLong("lastUpdateCheck", now).apply();
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(LATEST_RELEASE).openConnection();
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject release = new JSONObject(sb.toString());
                final int latest = buildNumber(release.optString("tag_name", ""));
                final int current = buildNumber(BuildConfig.VERSION_NAME);
                String apkUrl = null;
                long apkSize = 0;
                JSONArray assets = release.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        // only ever install files from this app's own GitHub releases
                        if (a.optString("name").endsWith(".apk")
                                && a.optString("browser_download_url").startsWith("https://github.com/AbuelgasimMohamedSaeed/RTranslator/releases/download/")) {
                            apkUrl = a.optString("browser_download_url");
                            apkSize = a.optLong("size");
                        }
                    }
                }
                final String url = apkUrl;
                final long size = apkSize;
                final String notes = release.optString("body", "");
                main.post(() -> {
                    if (activity.isFinishing()) return;
                    if (url != null && latest > current) {
                        offer(latest, current, url, size, notes);
                    } else if (userAsked) {
                        Toast.makeText(activity, "You have the latest version (1.0." + current + ")", Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                if (userAsked) main.post(() -> Toast.makeText(activity, "Couldn't check for updates — are you online?", Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    /** Call from the activity's onResume: continues the install after the user allowed "install unknown apps". */
    public void onResume() {
        if (waitingForInstallPermission && canInstall()) {
            waitingForInstallPermission = false;
            install();
        }
    }

    private static int buildNumber(String version) {
        // "v1.0.12" or "1.0.12" -> 12
        try {
            String v = version.trim();
            return Integer.parseInt(v.substring(v.lastIndexOf('.') + 1));
        } catch (Exception e) {
            return 0;
        }
    }

    private void offer(int latest, int current, String url, long size, String notes) {
        String sizeText = String.format(Locale.US, "%.0f MB", size / 1048576.0);
        StringBuilder msg = new StringBuilder();
        msg.append("Version 1.0.").append(latest).append(" is ready (you have 1.0.").append(current).append(").\n\n");
        String whatsNew = extractWhatsNew(notes);
        if (!whatsNew.isEmpty()) msg.append(whatsNew).append("\n\n");
        msg.append("Download size: ").append(sizeText);
        if (isOnMobileData()) msg.append(" — you're on mobile data, Wi-Fi is better.");
        new AlertDialog.Builder(activity)
                .setTitle("Update available")
                .setMessage(msg.toString())
                .setPositiveButton("Update now", (d, w) -> download(url, latest))
                .setNegativeButton("Later", null)
                .show();
    }

    private static String extractWhatsNew(String notes) {
        int i = notes.indexOf("What's new:");
        if (i < 0) return "";
        String text = notes.substring(i);
        int end = text.indexOf("Co-Authored-By");   // hide the technical lines at the end of the commit message
        if (end > 0) text = text.substring(0, end);
        return text.trim();
    }

    private boolean isOnMobileData() {
        ConnectivityManager cm = (ConnectivityManager) activity.getSystemService(Context.CONNECTIVITY_SERVICE);
        return cm != null && cm.isActiveNetworkMetered();
    }

    private File apkFile() {
        return new File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_FILE);
    }

    private void download(String url, int latest) {
        File old = apkFile();
        if (old.exists()) old.delete();   // the previous update file, already installed

        DownloadManager dm = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url))
                .setTitle("Live Translator 1.0." + latest)
                .setDescription("Downloading update")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, APK_FILE);
        downloadId = dm.enqueue(request);

        // progress dialog
        final ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        final TextView label = new TextView(activity);
        label.setText("Starting…");
        label.setPadding(0, 16, 0, 0);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(bar);
        box.addView(label);
        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("Downloading update")
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("Cancel", (d, w) -> {
                    dm.remove(downloadId);
                    downloadId = -1;
                })
                .show();

        main.post(new Runnable() {
            @Override
            public void run() {
                if (downloadId < 0 || activity.isFinishing()) return;
                DownloadManager.Query q = new DownloadManager.Query().setFilterById(downloadId);
                try (Cursor cursor = dm.query(q)) {
                    if (cursor == null || !cursor.moveToFirst()) {
                        dialog.dismiss();
                        return;
                    }
                    int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                    long done = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                    long total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                    if (status == DownloadManager.STATUS_SUCCESSFUL) {
                        dialog.dismiss();
                        install();
                        return;
                    }
                    if (status == DownloadManager.STATUS_FAILED) {
                        dialog.dismiss();
                        Toast.makeText(activity, "Download failed — try again later", Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (total > 0) {
                        bar.setProgress((int) (done * 100 / total));
                        label.setText(String.format(Locale.US, "%.0f / %.0f MB", done / 1048576.0, total / 1048576.0));
                    }
                }
                main.postDelayed(this, 500);
            }
        });
    }

    private boolean canInstall() {
        return activity.getPackageManager().canRequestPackageInstalls();
    }

    private void install() {
        if (!canInstall()) {
            waitingForInstallPermission = true;
            new AlertDialog.Builder(activity)
                    .setTitle("One-time permission")
                    .setMessage("To install updates, Android needs you to allow Live Translator to install apps. Turn it on, then come back.")
                    .setPositiveButton("Open settings", (d, w) -> {
                        Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(i);
                    })
                    .setNegativeButton("Cancel", (d, w) -> waitingForInstallPermission = false)
                    .show();
            return;
        }
        DownloadManager dm = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
        Uri uri = downloadId >= 0 ? dm.getUriForDownloadedFile(downloadId) : null;
        if (uri == null) {
            Toast.makeText(activity, "Update file not found — try again", Toast.LENGTH_LONG).show();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        activity.startActivity(intent);
    }
}
