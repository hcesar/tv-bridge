package com.henrique.tvbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Pilotagem remota: a TV faz long-poll de saída para o relay
 * (Cloudflare Worker + Durable Object). A URL com QR é
 * https://tvbridge.gamecenter-hc.workers.dev/r/<roomId>#<token>
 * O relay guarda só o SHA-256 do token; comandos/resultados expiram.
 *
 * O loop vive numa thread do processo do app. Quem mantém o processo
 * vivo com o streaming em primeiro plano é o serviço de acessibilidade
 * vinculado; sem foreground service (limite documentado: se o sistema
 * matar o processo ou a acessibilidade for desligada, o poll para e
 * religa quando o app/serviço voltar).
 */
public final class RemotePilot {
    public static final String RELAY_BASE = "https://tvbridge.gamecenter-hc.workers.dev";
    private static final String PREFS = "remote_pilot";

    private static RemotePilot instance;

    private final Context context;
    private final SharedPreferences prefs;
    private Thread thread;
    private volatile boolean running;
    private volatile String status = "desligado";
    private volatile String lastCommand = "";
    private volatile long lastPollOk = 0;

    private RemotePilot(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        ensureCode();
    }

    public static synchronized RemotePilot get(Context context) {
        if (instance == null) instance = new RemotePilot(context);
        return instance;
    }

    // ---------- código (roomId + token) ----------

    private void ensureCode() {
        if (roomId().isEmpty() || token().isEmpty()) regenerateCode();
    }

    public String roomId() { return prefs.getString("roomId", ""); }
    private String token() { return prefs.getString("token", ""); }
    public boolean isEnabled() { return prefs.getBoolean("enabled", true); }
    public String status() { return status; }
    public String lastCommand() { return lastCommand; }
    public long lastPollOk() { return lastPollOk; }

    public String pilotUrl() {
        return RELAY_BASE + "/r/" + roomId() + "#" + token();
    }

    public String qrImageUrl() {
        try {
            return RELAY_BASE + "/qr?text=" + URLEncoder.encode(pilotUrl(), "UTF-8");
        } catch (Exception e) {
            return RELAY_BASE + "/qr";
        }
    }

    /** Gera roomId+token novos; o código anterior deixa de valer. */
    public synchronized void regenerateCode() {
        SecureRandom random = new SecureRandom();
        byte[] room = new byte[16];   // 128 bits
        byte[] tok = new byte[32];    // 256 bits
        random.nextBytes(room);
        random.nextBytes(tok);
        prefs.edit()
                .putString("roomId", b64url(room))
                .putString("token", b64url(tok))
                .putBoolean("registered", false)
                .apply();
        status = "código novo gerado";
        restart();
    }

    public void setEnabled(boolean enabled) {
        prefs.edit().putBoolean("enabled", enabled).apply();
        if (enabled) start(); else stop();
    }

    private static String b64url(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static String sha256Hex(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ---------- loop de polling ----------

    public synchronized void start() {
        if (!isEnabled()) { status = "desligado"; return; }
        if (thread != null && thread.isAlive()) return;
        running = true;
        thread = new Thread(this::loop, "tvbridge-pilot");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        status = "desligado";
        if (thread != null) thread.interrupt();
        thread = null;
    }

    private synchronized void restart() {
        stop();
        if (isEnabled()) start();
    }

    private void loop() {
        while (running && isEnabled()) {
            try {
                if (!prefs.getBoolean("registered", false)) register();
                status = "aguardando comandos";
                JSONObject resp = httpJson("GET", "/r/" + roomId() + "/poll?wait=25", null, 35000);
                lastPollOk = System.currentTimeMillis();
                JSONArray commands = resp.optJSONArray("commands");
                if (commands != null && commands.length() > 0) {
                    status = "executando " + commands.length() + " comando(s)";
                    JSONArray results = CommandExecutor.executeBatch(context, commands);
                    JSONObject body = new JSONObject();
                    body.put("results", results);
                    httpJson("POST", "/r/" + roomId() + "/result", body, 20000);
                    status = "aguardando comandos";
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (String.valueOf(e.getMessage()).contains("404"))
                    prefs.edit().putBoolean("registered", false).apply();
                status = "erro de rede: " + e.getMessage();
                sleepQuietly(3000);
            }
        }
    }

    private void register() throws Exception {
        JSONObject body = new JSONObject();
        body.put("tokenHash", sha256Hex(token()));
        httpJson("POST", "/r/" + roomId() + "/register", body, 20000);
        prefs.edit().putBoolean("registered", true).apply();
        status = "registrado no relay";
    }

    void noteCommand(String description) {
        lastCommand = description;
    }

    private JSONObject httpJson(String method, String path, JSONObject body, int readTimeoutMs)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(RELAY_BASE + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestProperty("Authorization", "Bearer " + token());
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
            }
        }
        if (code < 200 || code >= 300) {
            throw new Exception("relay HTTP " + code + ": " + sb);
        }
        return new JSONObject(sb.toString());
    }

    private void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
