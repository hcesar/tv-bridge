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

/** Verifica a última release no GitHub, baixa o APK e abre o instalador. */
public class Updater {
    public interface Callback { void onStatus(String message); }

    private static final String LATEST =
            "https://api.github.com/repos/hcesar/tv-bridge/releases/latest";

    public static void checkAndInstall(Activity activity, Callback cb) {
        new Thread(() -> {
            try {
                cb.onStatus("Verificando atualização…");
                JSONObject release = new JSONObject(httpGet(LATEST));
                String tag = release.optString("tag_name", "");
                String latest = tag.replaceFirst("^v", "");
                String current = CommandExecutor.VERSION;
                if (compareVersions(latest, current) <= 0) {
                    cb.onStatus("Você já está na versão mais recente (" + current + ").");
                    return;
                }
                String apkUrl = null;
                JSONArray assets = release.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        if (a.optString("name", "").endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url", null);
                            break;
                        }
                    }
                }
                if (apkUrl == null) {
                    cb.onStatus("Release " + tag + " sem APK anexado.");
                    return;
                }
                if (Build.VERSION.SDK_INT >= 26
                        && !activity.getPackageManager().canRequestPackageInstalls()) {
                    cb.onStatus("Permita instalar apps pelo TV Bridge e tente de novo.");
                    activity.runOnUiThread(() -> activity.startActivity(new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.getPackageName()))));
                    return;
                }
                cb.onStatus("Baixando TV Bridge " + latest + "…");
                File apk = new File(activity.getCacheDir(), "tv-bridge-update.apk");
                download(apkUrl, apk);
                cb.onStatus("Baixado. Abrindo o instalador…");
                install(activity, apk);
            } catch (Exception e) {
                cb.onStatus("Não consegui atualizar: " + e.getMessage());
            }
        }, "tvbridge-updater").start();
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
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("User-Agent", "TV-Bridge");
        conn.setInstanceFollowRedirects(true);
        try (InputStream in = conn.getInputStream();
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void install(Activity activity, File apk) throws Exception {
        PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(activity.getPackageName());
        int sessionId = installer.createSession(params);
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
        }
    }
}
