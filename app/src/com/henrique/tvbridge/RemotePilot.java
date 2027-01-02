package com.henrique.tvbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.os.SystemClock;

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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Controle remoto: a TV faz consultas curtas de saída para o relay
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
    private volatile Thread thread;
    private final ExecutorService actions = Executors.newSingleThreadExecutor();
    private final ExecutorService captures = Executors.newSingleThreadExecutor();
    private volatile boolean running;
    private volatile String status = "off";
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
        status = "new code generated";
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
        if (!isEnabled()) { status = "off"; return; }
        if (thread != null && thread.isAlive()) return;
        running = true;
        thread = new Thread(this::loop, "tvbridge-pilot");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        status = "off";
        if (thread != null) thread.interrupt();
        thread = null;
    }

    private synchronized void restart() {
        stop();
        if (isEnabled()) start();
    }

    private void loop() {
        while (running && thread == Thread.currentThread() && isEnabled()) {
            try {
                if (!prefs.getBoolean("registered", false)) register();
                status = "waiting for commands";
                // Picks up an unblock done from outside (TV Remote or a computer).
                AdbFix.kick(context);
                JSONObject resp = httpJson("GET", "/r/" + roomId() + "/poll?wait=0", null, 35000);
                lastPollOk = System.currentTimeMillis();
                JSONArray commands = resp.optJSONArray("commands");
                if (commands == null || commands.length() == 0) {
                    long delay = resp.optLong("retryAfterMs", 3000);
                    sleepQuietly(delay > 0 ? Math.min(delay, 30000) : 3000);
                } else {
                    dispatch(commands, Thread.currentThread());
                }
            } catch (Exception e) {
                if (String.valueOf(e.getMessage()).contains("404"))
                    prefs.edit().putBoolean("registered", false).apply();
                status = "network error: " + e.getMessage();
                sleepQuietly(3000);
            }
        }
    }

    private void dispatch(JSONArray commands, Thread owner) throws Exception {
        long received = SystemClock.elapsedRealtime();
        // A key the person presses from now on also stops the batches still queued.
        long abortGeneration = Abort.generation();
        String resultPath = "/r/" + roomId() + "/result";
        for (int i = 0; i < commands.length() && thread == owner; ) {
            JSONObject first = commands.getJSONObject(i);
            String id = first.optString("batch");
            JSONArray batch = new JSONArray();
            // A legacy poll has no batch boundaries. Preserve its original order.
            do {
                batch.put(commands.get(i++));
            } while (i < commands.length() && id.equals(commands.getJSONObject(i).optString("batch")));
            JSONObject cmd = first.optJSONObject("cmd");
            boolean shot = batch.length() == 1 && cmd != null && "screenshot".equals(cmd.optString("cmd"));
            (shot ? captures : actions).execute(() -> {
                if (thread != owner) return;
                try {
                    long queued = SystemClock.elapsedRealtime() - received;
                    long relayMs = first.optLong("relayQueueMs", 0);
                    JSONArray results;
                    if (first.has("ttl") && queued + relayMs >= first.getLong("ttl")) {
                        results = new JSONArray().put(new JSONObject().put("id", first.getString("id"))
                                .put("cmd", cmd.getString("cmd")).put("ok", false)
                                .put("error", "Command expired in queue"));
                        for (int n = 1; n < batch.length(); n++) {
                            results.put(CommandExecutor.notRun(
                                    CommandExecutor.unwrap(batch.getJSONObject(n)), "skipped",
                                    "skipped: the batch expired in queue"));
                        }
                    } else {
                        results = CommandExecutor.executeBatch(context, batch, abortGeneration);
                    }
                    JSONObject head = results.getJSONObject(0);
                    head.put("tvQueueMs", queued);
                    if (first.has("relayQueueMs")) head.put("relayQueueMs", relayMs);
                    if (thread != owner) return;
                    httpJson("POST", resultPath,
                            new JSONObject().put("results", results), 20000);
                } catch (Exception e) {
                    if (thread == owner) status = "result upload failed";
                }
            });
        }
    }

    private void register() throws Exception {
        JSONObject body = new JSONObject();
        body.put("tokenHash", sha256Hex(token()));
        httpJson("POST", "/r/" + roomId() + "/register", body, 20000);
        prefs.edit().putBoolean("registered", true).apply();
        status = "registered with relay";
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
