package com.henrique.tvremote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Controller side of the relay protocol (see relay/src/worker.js).
 * Nothing here logs, and exception messages never carry the URL or token.
 */
final class RelayClient {
    static final class HttpError extends IOException {
        final int code;

        HttpError(int code) {
            super("relay HTTP " + code);
            this.code = code;
        }
    }

    private final Pairing pairing;

    RelayClient(Pairing pairing) {
        this.pairing = pairing;
    }

    /** POST /commands. The answer has deviceOnline. */
    JSONObject send(JSONArray commands) throws IOException, JSONException {
        return send(commands, null);
    }

    JSONObject send(JSONArray commands, String discard) throws IOException, JSONException {
        return request("POST", "/commands", new JSONObject().put("commands", commands)
                .put("onlineOnly", true).put("discardResult", discard), 10);
    }

    /** GET /results, long-polling up to waitSeconds. */
    JSONObject results(String id, int waitSeconds) throws IOException, JSONException {
        return request("GET", "/results?ids=" + id + "&wait=" + waitSeconds, null, waitSeconds + 10);
    }

    JSONObject status() throws IOException, JSONException {
        return request("GET", "/status", null, 10);
    }

    private JSONObject request(String method, String path, JSONObject body, int readSeconds)
            throws IOException, JSONException {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(pairing.origin + "/r/" + pairing.roomId + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(readSeconds * 1000);
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setRequestProperty("Authorization", "Bearer " + pairing.token);
        conn.setRequestProperty("User-Agent", "TVRemote/1.0");
        if (body != null) {
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            // Streaming mode also stops the platform from silently re-sending a POST.
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
        }
        int code = conn.getResponseCode();
        if (code != 200) {
            conn.disconnect();
            throw new HttpError(code);
        }
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[16 * 1024];
            for (int n; (n = in.read(chunk)) > 0; ) buffer.write(chunk, 0, n);
            return new JSONObject(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
        }
    }
}
