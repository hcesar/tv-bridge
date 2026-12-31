package com.henrique.tvbridge;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;

/** Verifica a última release no GitHub, baixa o APK e abre o instalador. */
public class Updater {
    public interface Callback { void onStatus(String message); }

    private static final String LATEST =
            "https://api.github.com/repos/hcesar/tv-bridge/releases/latest";

    /** Guard: only one update attempt at a time (each click used to start a new thread on the same file). */
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    /**
     * Session we committed and that may still await the user's confirmation. Abandoning it would cancel
     * the install, so cleanup skips it (for PENDING_MS); after that it is treated as stale.
     */
    private static final long PENDING_MS = 10 * 60 * 1000L;
    private static volatile int committedSession = -1;
    private static volatile long committedAt = 0;

    public static void checkAndInstall(Activity activity, Callback cb) {
        if (!RUNNING.compareAndSet(false, true)) {
            cb.onStatus("An update check is already in progress.");
            return;
        }
        try {
            new Thread(() -> {
                try {
                    run(activity, cb);
                } catch (Exception e) {
                    String m = e.getMessage();
                    cb.onStatus("Update failed: " + (m == null || m.isEmpty() ? e.getClass().getSimpleName() : m)
                            + ". Tap Check for updates to try again.");
                } finally {
                    RUNNING.set(false);
                }
            }, "tvbridge-updater").start();
        } catch (RuntimeException e) {
            RUNNING.set(false);
            throw e;
        }
    }

    private static void run(Activity activity, Callback cb) throws Exception {
        cb.onStatus("Checking for updates…");
        JSONObject release = new JSONObject(httpGet(LATEST));
        String tag = release.optString("tag_name", "");
        String latest = tag.replaceFirst("^v", "");
        String current = CommandExecutor.VERSION;
        if (compareVersions(latest, current) <= 0) {
            cb.onStatus("You are already on the latest version (" + current + ").");
            return;
        }
        String apkUrl = null;
        JSONArray assets = release.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                if (isBridgeApk(a.optString("name", ""))) {
                    apkUrl = a.optString("browser_download_url", null);
                    break;
                }
            }
        }
        if (apkUrl == null) {
            cb.onStatus("Release " + tag + " has no TV Bridge APK (tv-bridge-<version>.apk) attached.");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            cb.onStatus("Allow installing apps via TV Bridge and try again.");
            activity.runOnUiThread(() -> activity.startActivity(new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()))));
            return;
        }
        PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
        if (installAwaitingUser(installer)) {
            cb.onStatus("An installation is already waiting for your confirmation. "
                    + "Confirm or cancel it, then tap Check for updates again.");
            return;
        }
        cleanupOld(activity.getCacheDir(), installer);
        cb.onStatus("Downloading TV Bridge " + latest + "…");
        File apk = File.createTempFile("tv-bridge-update-", ".apk", activity.getCacheDir());
        try {
            download(apkUrl, apk);
            cb.onStatus("Downloaded. Opening the installer…");
            install(activity, installer, apk);
        } finally {
            // Content was copied into the session (or the attempt failed): the temp file is no longer needed.
            apk.delete();
        }
    }

    private static boolean installAwaitingUser(PackageInstaller installer) {
        int id = committedSession;
        if (id < 0 || System.currentTimeMillis() - committedAt > PENDING_MS) return false;
        try {
            return installer.getSessionInfo(id) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** Best effort: remove old downloaded APKs and abandon our stale sessions (never an install awaiting the user). */
    private static void cleanupOld(File cacheDir, PackageInstaller installer) {
        try {
            File[] old = cacheDir.listFiles((d, n) -> n.startsWith("tv-bridge-update") && n.endsWith(".apk"));
            if (old != null) for (File f : old) f.delete();
        } catch (Exception e) {
            android.util.Log.w("Updater", "cache cleanup failed: " + e);
        }
        try {
            for (PackageInstaller.SessionInfo si : installer.getMySessions()) {
                if (si.getSessionId() == committedSession && installAwaitingUser(installer)) continue;
                try { installer.abandonSession(si.getSessionId()); }
                catch (Exception e) { android.util.Log.w("Updater", "abandon failed: " + e); }
            }
        } catch (Exception e) {
            android.util.Log.w("Updater", "session cleanup failed: " + e);
        }
    }

    /** Accepts the legacy "tv-bridge.apk" or "tv-bridge-<version>.apk"; never tv-remote*. */
    private static boolean isBridgeApk(String name) {
        return name.equals("tv-bridge.apk")
                || (name.startsWith("tv-bridge-") && name.endsWith(".apk"));
    }

    private static int compareVersions(String a, String b) {
        String[] pa = a.split("\\."), pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int na = i < pa.length ? parseInt(pa[i]) : 0;
            int nb = i < pb.length ? parseInt(pb[i]) : 0;
            if (na != nb) return Integer.compare(na, nb);
        }
        return 0;
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); }
        catch (Exception e) { return 0; }
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "TV-Bridge");
        try (InputStream in = conn.getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    private static void download(String url, File dest) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "TV-Bridge");
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code != 200) throw new java.io.IOException("download returned HTTP " + code);
            long total = 0;
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
            }
            if (total <= 0) throw new java.io.IOException("downloaded file is empty");
        } catch (Exception e) {
            dest.delete();
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    private static void install(Activity activity, PackageInstaller installer, File apk) throws Exception {
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(activity.getPackageName());
        int sessionId = installer.createSession(params);
        boolean committed = false;
        try {
            try (PackageInstaller.Session session = installer.openSession(sessionId);
                 OutputStream out = session.openWrite("tv-bridge.apk", 0, apk.length());
                 InputStream in = new java.io.FileInputStream(apk)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
                Intent intent = new Intent(activity, InstallReceiver.class);
                android.app.PendingIntent pending = android.app.PendingIntent.getBroadcast(
                        activity, sessionId, intent,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT
                                | android.app.PendingIntent.FLAG_MUTABLE);
                session.commit(pending.getIntentSender());
                committed = true;
                committedSession = sessionId;
                committedAt = System.currentTimeMillis();
            }
        } finally {
            if (!committed) {
                try { installer.abandonSession(sessionId); } catch (Exception ignored) { }
            }
        }
    }
}
