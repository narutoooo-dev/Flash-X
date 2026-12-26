package org.telegram.ui.Components;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Flash X: Admin-published updates download inside the app (original
 * update sheet/bar UI), never through the browser. Downloads to the
 * app cache, reports progress, verifies the APK package matches this
 * app, then opens the Android install prompt (install-over keeps
 * session and data).
 */
public final class FlashUpdateDownload {

    public interface Callback {
        void onProgress(int percent);
        void onDone(File file);
        void onError(String message);
    }

    private static volatile boolean downloading;
    private static volatile boolean cancelled;
    private static volatile int progress;

    private FlashUpdateDownload() {}

    public static boolean isDownloading() {
        return downloading;
    }

    public static int getProgress() {
        return progress;
    }

    public static void cancel() {
        cancelled = true;
    }

    public static File downloadedFile(Context context) {
        File file = new File(new File(context.getCacheDir(), "updates"), "FlashX.apk");
        return file.exists() && file.length() > 0 ? file : null;
    }

    public static void start(Context context, String url, Callback callback) {
        if (downloading) {
            return;
        }
        downloading = true;
        cancelled = false;
        progress = 0;
        final Context appContext = context.getApplicationContext();
        new Thread(() -> {
            HttpURLConnection connection = null;
            try {
                File dir = new File(appContext.getCacheDir(), "updates");
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                File part = new File(dir, "FlashX.apk.part");
                File target = new File(dir, "FlashX.apk");
                connection = (HttpURLConnection) new URL(url).openConnection();
                connection.setInstanceFollowRedirects(true);
                connection.setConnectTimeout(30000);
                connection.setReadTimeout(60000);
                connection.connect();
                int code = connection.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IllegalStateException("HTTP " + code);
                }
                long total = connection.getContentLengthLong();
                long loaded = 0;
                int lastPercent = -1;
                try (InputStream in = connection.getInputStream();
                     FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (cancelled) {
                            part.delete();
                            downloading = false;
                            AndroidUtilities.runOnUIThread(() -> callback.onError("cancelled"));
                            return;
                        }
                        out.write(buffer, 0, read);
                        loaded += read;
                        if (total > 0) {
                            int percent = (int) Math.min(100, loaded * 100 / total);
                            progress = percent;
                            if (percent != lastPercent) {
                                lastPercent = percent;
                                final int p = percent;
                                AndroidUtilities.runOnUIThread(() -> callback.onProgress(p));
                            }
                        }
                    }
                }
                if (total > 0 && loaded != total) {
                    throw new IllegalStateException("incomplete download");
                }
                if (target.exists()) {
                    target.delete();
                }
                if (!part.renameTo(target)) {
                    throw new IllegalStateException("cannot save update");
                }
                PackageInfo info = appContext.getPackageManager()
                        .getPackageArchiveInfo(target.getAbsolutePath(), 0);
                if (info == null || !appContext.getPackageName().equals(info.packageName)) {
                    target.delete();
                    throw new IllegalStateException("package mismatch");
                }
                downloading = false;
                progress = 100;
                AndroidUtilities.runOnUIThread(() -> callback.onDone(target));
            } catch (Exception e) {
                FileLog.e(e);
                downloading = false;
                final String message = e.getMessage() == null ? "download failed" : e.getMessage();
                AndroidUtilities.runOnUIThread(() -> callback.onError(message));
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }, "flash-update-download").start();
    }

    public static void install(Activity activity, File file) {
        AndroidUtilities.openForView(file, "FlashX.apk",
                "application/vnd.android.package-archive", activity, null, false);
    }
}
