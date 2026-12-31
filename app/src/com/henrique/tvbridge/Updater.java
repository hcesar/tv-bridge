package com.henrique.tvbridge;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Verifica a última release no GitHub, baixa o APK para Downloads e abre o instalador. */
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
                    cb.onStatus("Update failed: " + reason(e)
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
        Saved apk = downloadToDownloads(activity.getContentResolver(), apkUrl,
                latest.replaceAll("[^0-9A-Za-z._-]", ""));
        // From here on the APK stays in Downloads, whatever happens to the installation.
        try {
            cb.onStatus((apk.renamed ? "The previous download could not be replaced. " : "")
                    + "Saved to " + apk.path + ". Opening the installer…");
            install(activity, installer, apk);
        } catch (Exception e) {
            cb.onStatus("Update failed: " + reason(e) + ". The APK is saved in " + apk.path
                    + ": open it with a file manager, or tap Check for updates to try again.");
        }
    }

    private static String reason(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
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

    /** A complete APK published in the shared Downloads folder. */
    private static final class Saved {
        final Uri uri;
        final long size;
        /** Shown to the user, e.g. "Downloads/tv-bridge-1.11.0.apk". */
        final String path;
        /** True when the wanted name was taken and another one was used. */
        final boolean renamed;

        Saved(Uri uri, long size, String name, boolean renamed) {
            this.uri = uri;
            this.size = size;
            this.path = "Downloads/" + name;
            this.renamed = renamed;
        }
    }

    /**
     * Downloads the APK to Downloads/tv-bridge-<version>.apk through MediaStore (no permission needed).
     * The entry stays pending while being written and is deleted if anything goes wrong.
     */
    private static Saved downloadToDownloads(ContentResolver resolver, String url, String version)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "TV-Bridge");
            conn.setRequestProperty("Accept-Encoding", "identity"); // keeps Content-Length meaningful
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("download returned HTTP " + code);
            long expected = conn.getContentLengthLong();

            String wanted = "tv-bridge-" + version + ".apk";
            String name = freeName(resolver, version);
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("could not create the file in Downloads");

            boolean complete = false;
            try {
                long total = 0;
                try (InputStream in = conn.getInputStream();
                     ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "w");
                     FileOutputStream out = new FileOutputStream(fd.getFileDescriptor())) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
                    out.getFD().sync();
                }
                if (total <= 0) throw new IOException("downloaded file is empty");
                if (expected > 0 && total != expected) {
                    throw new IOException("incomplete download (" + total + " of " + expected + " bytes)");
                }
                try (ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "r")) {
                    if (fd.getStatSize() != total) {
                        throw new IOException("the file in Downloads has the wrong size");
                    }
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                if (resolver.update(uri, done, null, null) != 1) {
                    throw new IOException("could not save the file in Downloads");
                }
                // MediaStore renames on its own if a file we cannot see already has this name.
                String actual = displayName(resolver, uri, name);
                Saved saved = new Saved(uri, total, actual, !actual.equals(wanted));
                complete = true;
                return saved;
            } finally {
                if (!complete) delete(resolver, uri);
            }
        } finally {
            conn.disconnect();
        }
    }

    /**
     * First of tv-bridge-<version>.apk, tv-bridge-<version>-2.apk, … that is free once our own
     * previous download with that name is deleted.
     */
    private static String freeName(ContentResolver resolver, String version) throws IOException {
        for (int i = 1; i <= 20; i++) {
            String name = "tv-bridge-" + version + (i == 1 ? "" : "-" + i) + ".apk";
            boolean free = true;
            for (Uri old : findInDownloads(resolver, name)) free &= delete(resolver, old);
            if (free) return name;
        }
        throw new IOException("could not replace the old APK files in Downloads");
    }

    /** Entries with this name in Downloads/ that are visible to us (without permission: our own). */
    private static List<Uri> findInDownloads(ContentResolver resolver, String name) {
        Bundle query = new Bundle();
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
                        + MediaStore.MediaColumns.RELATIVE_PATH + "=?");
        query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                new String[] { name, Environment.DIRECTORY_DOWNLOADS + "/" });
        // Also find what an interrupted attempt (app killed mid-download) left behind.
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        List<Uri> found = new ArrayList<>();
        try (Cursor c = resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[] { MediaStore.MediaColumns._ID }, query, null)) {
            while (c != null && c.moveToNext()) {
                found.add(ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)));
            }
        } catch (Exception e) {
            android.util.Log.w("Updater", "Downloads query failed: " + e);
        }
        return found;
    }

    private static boolean delete(ContentResolver resolver, Uri uri) {
        try {
            return resolver.delete(uri, null, null) > 0;
        } catch (Exception e) {
            android.util.Log.w("Updater", "delete failed: " + e);
            return false;
        }
    }

    private static String displayName(ContentResolver resolver, Uri uri, String fallback) {
        try (Cursor c = resolver.query(uri,
                new String[] { MediaStore.MediaColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Exception e) {
            android.util.Log.w("Updater", "name query failed: " + e);
        }
        return fallback;
    }

    private static void install(Activity activity, PackageInstaller installer, Saved apk) throws Exception {
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(activity.getPackageName());
        int sessionId = installer.createSession(params);
        boolean committed = false;
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            // Both streams must be closed before commit(), or Android throws "Files still open".
            try (InputStream in = activity.getContentResolver().openInputStream(apk.uri);
                 OutputStream out = session.openWrite("tv-bridge.apk", 0, apk.size)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
            }
            Intent intent = new Intent(activity, InstallReceiver.class)
                    .putExtra(InstallReceiver.EXTRA_APK_PATH, apk.path);
            android.app.PendingIntent pending = android.app.PendingIntent.getBroadcast(
                    activity, sessionId, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | android.app.PendingIntent.FLAG_MUTABLE);
            session.commit(pending.getIntentSender());
            committed = true;
            committedSession = sessionId;
            committedAt = System.currentTimeMillis();
        } finally {
            if (!committed) {
                try { installer.abandonSession(sessionId); } catch (Exception ignored) { }
            }
        }
    }
}
