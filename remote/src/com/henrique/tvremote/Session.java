package com.henrique.tvremote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Separate screenshot and FIFO input workers. Each waits for its own results.
 *
 * Single use: start() once, stop() once. No Android classes here.
 */
final class Session implements Runnable {
    enum State { CONNECTING, ONLINE, OFFLINE, NOT_RESPONDING, ERROR }

    /** Called on a worker thread. */
    interface Listener {
        void onState(State state, String detail);

        void onScreenshot(String jpegBase64);

        void onGraph(GraphText graph, String json, String error);

        void onMessage(String message);

        /** The end of a sendText(); clear is true when the typed box may be emptied. */
        void onTextDone(boolean clear, String message);

        /** The TV's accessibility state, each time it is learned. */
        void onAccessibility(boolean off);
    }

    /** Shown when the TV reports accessibility=false (Android 13/14 resets the allow after an update). */
    static final String ACCESSIBILITY_OFF_HELP = "Accessibility is off on the TV. After an update Android"
            + " blocks it. Tap \"TV setup\" to unblock it from this phone (same Wi-Fi), or if pairing fails, run over"
            + " ADB:\nappops set com.henrique.tvbridge ACCESS_RESTRICTED_SETTINGS allow"
            + "\npm grant com.henrique.tvbridge android.permission.WRITE_SECURE_SETTINGS";

    private static final long STATE_PERIOD_MS = 10000;
    private static final long SHOT_PERIOD_MS = 2000;
    private static final int RESULT_TIMEOUT_S = 10;
    private static final long ABANDON_SHOT_MS = 30000;
    private static final long STALE_INPUT_MS = 5000;
    /** Typing key by key is slow; TV Bridge gives up after two minutes. */
    private static final int TEXT_TIMEOUT_S = 150;

    private static final class Input {
        final String label;
        final JSONObject command;
        final long at = System.currentTimeMillis();

        Input(String label, JSONObject command) {
            this.label = label;
            this.command = command;
        }

        boolean isText() {
            return "type_text".equals(command.optString("cmd"));
        }
    }

    private final RelayClient relay;
    private final Listener listener;
    private final LinkedBlockingQueue<Input> inputs = new LinkedBlockingQueue<>(8);
    /** Screenshot ids whose (large) stored result still has to be overwritten. */
    private final List<String> spent = new ArrayList<>();
    private final String idPrefix = "rc-" + Long.toString(System.currentTimeMillis(), 36)
            + "-" + Integer.toString(new SecureRandom().nextInt(1 << 30), 36) + "-";
    private final Thread thread = new Thread(this, "tvremote-session");
    private final Thread controls = new Thread(this::controlLoop, "tvremote-input");
    private final AtomicInteger counter = new AtomicInteger();
    private String previousHash;
    private boolean canDiscard;
    private String pendingShot;
    private long pendingSince;
    private String pendingState;
    private long lastStateAt;
    /** Last "accessibility" value reported by the TV's state command. */
    private volatile boolean accessibilityOff;
    private volatile State state = State.CONNECTING;
    private volatile boolean stopped;

    Session(Pairing pairing, Listener listener) {
        this.relay = new RelayClient(pairing);
        this.listener = listener;
    }

    void start() {
        thread.start();
        controls.start();
    }

    void stop() {
        stopped = true;
        // Wakes an idle worker; a request already in flight just finishes.
        thread.interrupt();
        controls.interrupt();
    }

    private boolean readingGraph;

    /** A reopened dialog can join an in-flight read without queueing another. */
    synchronized void requestGraph() {
        if (readingGraph || stopped) return;
        readingGraph = true;
        new Thread(this::readGraph, "tvremote-graph").start();
    }

    private void readGraph() {
        String id = nextId();
        JSONObject result = null;
        GraphText graph = null;
        String json = null;
        String error = null;
        try {
            if (stopped) return;
            JSONObject command = new JSONObject().put("id", id).put("cmd", "read_screen")
                    .put("maxNodes", 900);
            if (state != State.ONLINE || !relay.send(new JSONArray().put(command)).optBoolean("deviceOnline")) {
                error = "TV offline. Wake it and tap Refresh.";
            } else {
                result = await(id, 15);
                if (result == null) {
                    error = "Graph request timed out. Tap Refresh to retry.";
                } else if (!result.optBoolean("ok")) {
                    error = "Cannot read the active window. Check accessibility on the TV.";
                } else {
                    JSONObject data = result.getJSONObject("data");
                    String time = java.text.DateFormat.getTimeInstance().format(new java.util.Date());
                    json = data.toString(2);
                    graph = new GraphText(data, time);
                }
            }
        } catch (java.net.SocketTimeoutException e) {
            error = "Graph request timed out. Tap Refresh to retry.";
        } catch (IOException e) {
            error = "Cannot reach the relay. Check your connection and tap Refresh.";
        } catch (JSONException | IllegalArgumentException e) {
            error = "Invalid graph returned by the TV.";
        }
        synchronized (this) {
            readingGraph = false;
            if (!stopped) listener.onGraph(graph, json, error);
        }
        // Replace only this completed result, without touching the screenshot worker's list.
        if (result != null) {
            try {
                relay.send(new JSONArray().put(new JSONObject().put("id", id).put("cmd", "wait").put("ms", 0)), id);
            } catch (IOException | JSONException ignored) {
                // Best effort. Remaining results expire on the relay.
            }
        }
    }

    /** Queues a user command. Ignored while the TV is not online, so nothing runs late. */
    void send(String label, JSONObject command) {
        if (state == State.ONLINE && !stopped && !inputs.offer(new Input(label, command))) {
            listener.onMessage(label + ": not sent, the TV is still busy");
        }
    }

    /** Queues a whole text. When true, onTextDone follows (unless the session is stopped). */
    boolean sendText(String text) {
        if (state != State.ONLINE || stopped) return false;
        try {
            return inputs.offer(new Input("Text",
                    new JSONObject().put("cmd", "type_text").put("text", text)));
        } catch (JSONException e) {
            return false;
        }
    }

    /** Empties the queue, telling the UI about texts that will never be sent. */
    private void dropInputs() {
        List<Input> dropped = new ArrayList<>();
        inputs.drainTo(dropped);
        for (Input input : dropped) {
            if (input.isText() && !stopped) listener.onTextDone(false, "Text not sent");
        }
    }

    private void controlLoop() {
        while (!stopped) {
            Input input = null;
            try {
                input = inputs.take();
                if (stopped) return;
                if (state != State.ONLINE || System.currentTimeMillis() - input.at >= STALE_INPUT_MS) {
                    if (input.isText()) listener.onTextDone(false, "Text not sent");
                    dropInputs();
                    continue;
                }
                execute(input);
            } catch (InterruptedException e) {
                return;
            } catch (IOException | JSONException e) {
                set(State.ERROR, "Command not confirmed. Check your connection.");
                if (input != null && input.isText() && !stopped) {
                    listener.onTextDone(false, "Text not confirmed. Check the TV before resending.");
                }
            }
        }
    }

    @Override
    public void run() {
        set(State.CONNECTING, "");
        long nextShot = System.currentTimeMillis();
        while (!stopped) {
            long pause = 0;
            try {
                Thread.sleep(Math.max(0, nextShot - System.currentTimeMillis()));
                if (stopped) break;
                screenshotCycle();
            } catch (InterruptedException e) {
                break;
            } catch (RelayClient.HttpError e) {
                pause = 3000;
                if (e.code == 401) set(State.ERROR, "Pairing code rejected. Pair again.");
                else if (e.code == 404) set(State.ERROR, "Pairing not found. Open TV Bridge on the TV or pair again.");
                else set(State.ERROR, "Relay error (HTTP " + e.code + ")");
            } catch (IOException e) {
                set(State.ERROR, "Network error. Check your connection.");
            } catch (JSONException e) {
                set(State.ERROR, "Unexpected answer from the relay");
            }
            // Keep the 2 s grid; cycles that were missed are skipped, not replayed.
            long now = System.currentTimeMillis();
            while (nextShot <= now) nextShot += SHOT_PERIOD_MS;
            nextShot += pause;
        }
        cleanUp();
    }

    private void screenshotCycle() throws IOException, JSONException {
        if (pendingShot == null) {
            // Never queue commands for a sleeping TV: ask first.
            if (state != State.ONLINE && !relay.status().optBoolean("deviceOnline")) {
                set(State.OFFLINE, "");
                return;
            }
            String id = nextId();
            // Keep the screenshot a standalone batch so TV Bridge can run it concurrently.
            JSONArray housekeeping = canDiscard ? new JSONArray() : tombstones();
            if (System.currentTimeMillis() - lastStateAt >= STATE_PERIOD_MS) {
                lastStateAt = System.currentTimeMillis();
                pendingState = nextId();
                housekeeping.put(new JSONObject().put("id", pendingState).put("cmd", "state"));
            }
            if (housekeeping.length() > 0) {
                if (!relay.send(housekeeping).optBoolean("deviceOnline")) {
                    set(State.OFFLINE, "");
                    return;
                }
                if (!canDiscard) spent.clear();
            }
            if (stopped) return;
            JSONObject shot = new JSONObject().put("id", id).put("cmd", "screenshot")
                    .put("maxWidth", 640).put("quality", 55).put("maxBytes", 96 * 1024)
                    .put("skipUnchanged", true).put("previousHash", previousHash);
            JSONObject answer = relay.send(new JSONArray().put(shot),
                    spent.isEmpty() ? null : spent.get(0));
            canDiscard = answer.optBoolean("canDiscard");
            spent.clear();
            if (!answer.optBoolean("deviceOnline")) {
                set(State.OFFLINE, "");
                return;
            }
            pendingShot = id;
            pendingSince = System.currentTimeMillis();
        }
        JSONObject result = await(pendingShot,
                state == State.OFFLINE || state == State.NOT_RESPONDING ? 0 : RESULT_TIMEOUT_S);
        if (result == null) {
            if (stopped) return;
            if (state != State.OFFLINE) {
                set(relay.status().optBoolean("deviceOnline") ? State.NOT_RESPONDING : State.OFFLINE, "");
            }
            if (System.currentTimeMillis() - pendingSince > ABANDON_SHOT_MS) {
                spent.add(pendingShot);
                pendingShot = null;
            }
            return;
        }
        spent.add(pendingShot);
        pendingShot = null;
        if (stopped) return;
        readState();
        if (result.optBoolean("ok")) {
            set(State.ONLINE, "");
            JSONObject data = result.optJSONObject("data");
            String jpeg = data == null ? "" : data.optString("base64");
            if (!jpeg.isEmpty()) {
                listener.onScreenshot(jpeg);
                previousHash = data.optString("frameHash", "");
            }
        } else {
            // The TV answered, so it is online; some screens refuse capture.
            if (accessibilityOff || result.optString("error").contains("accessibility is off")) {
                set(State.ONLINE, ACCESSIBILITY_OFF_HELP);
                listener.onAccessibility(true);
            } else {
                set(State.ONLINE, "Screenshot unavailable (protected video)");
            }
        }
    }

    /** Reads the state result queued with the screenshot, if any (no waiting). */
    private void readState() throws IOException, JSONException {
        if (pendingState == null) return;
        String id = pendingState;
        JSONObject result = await(id, 0);
        if (result == null) return;
        pendingState = null;
        if (!canDiscard) spent.add(id);
        JSONObject data = result.optJSONObject("data");
        if (data != null && data.has("accessibility")) {
            accessibilityOff = !data.optBoolean("accessibility");
            listener.onAccessibility(accessibilityOff);
        }
    }

    private void execute(Input input) throws IOException, JSONException {
        String id = nextId();
        JSONObject command = new JSONObject(input.command.toString()).put("id", id);
        if ("click_xy".equals(command.optString("cmd"))) command.put("quickTap", true);
        if (!relay.send(new JSONArray().put(command)).optBoolean("deviceOnline")) {
            set(State.OFFLINE, "");
            dropInputs();
            if (input.isText()) listener.onTextDone(false, "Text not sent: the TV is offline");
            return;
        }
        JSONObject result = await(id, input.isText() ? TEXT_TIMEOUT_S : RESULT_TIMEOUT_S);
        if (stopped) return;
        if (input.isText()) {
            textDone(result);
        } else if (result == null) {
            set(State.NOT_RESPONDING, "");
            dropInputs();
            listener.onMessage(input.label + ": not confirmed by the TV");
        } else if (!result.optBoolean("ok")) {
            // The rest of a number would be wrong without this digit.
            if (input.command.optString("key").matches("[0-9]")) dropInputs();
            listener.onMessage(input.label + " failed on the TV");
        } else {
            JSONObject data = result.optJSONObject("data");
            boolean volume = data != null && data.has("level") && data.has("max");
            listener.onMessage(volume
                    ? "Volume " + data.optInt("level") + " / " + data.optInt("max")
                    : input.label);
        }
    }

    private void textDone(JSONObject result) {
        if (result == null) {
            listener.onTextDone(false, "Text not confirmed by the TV. Check it before resending.");
            return;
        }
        if (!result.optBoolean("ok")) {
            String error = result.optString("error");
            listener.onTextDone(false, error.contains("comando desconhecido")
                    ? "Update TV Bridge on the TV to 1.8 or newer to send text"
                    : "Failed: " + error);
            return;
        }
        JSONObject data = result.optJSONObject("data");
        if (data == null) data = new JSONObject();
        boolean mismatch = data.optBoolean("mismatch");
        StringBuilder message = new StringBuilder(mismatch ? "TV shows a different text" : "Text sent");
        message.append("keyboard".equals(data.optString("via"))
                ? " (on-screen keyboard, " : " (text field, ");
        message.append(data.optBoolean("verified") ? "verified)" : "not verified, check the TV)");
        JSONArray normalized = data.optJSONArray("normalized");
        if (normalized != null) message.append(". Changed: ").append(join(normalized));
        if (data.optInt("skippedCount") > 0) {
            JSONArray skipped = data.optJSONArray("skipped");
            message.append(". No key for: ").append(skipped == null
                    ? data.optInt("skippedCount") + " characters" : join(skipped));
        }
        if (data.optBoolean("caseNotPreserved")) message.append(". Capitals typed as lowercase");
        listener.onTextDone(!mismatch, message.toString());
    }

    private static String join(JSONArray items) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            if (i > 0) out.append(' ');
            out.append(items.optString(i));
        }
        return out.toString();
    }

    /** Waits for one result; null on timeout. */
    private JSONObject await(String id, int seconds) throws IOException, JSONException {
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        do {
            int wait = (int) Math.max(0, (deadline - System.currentTimeMillis() + 999) / 1000);
            JSONObject results = relay.results(id, wait).optJSONObject("results");
            JSONObject result = results == null ? null : results.optJSONObject(id);
            if (result != null) return result;
        } while (!stopped && System.currentTimeMillis() < deadline);
        return null;
    }

    /**
     * The legacy relay keeps every result for 10 minutes inside one size-limited
     * storage value, so a screenshot every 2 s would overflow it. Running a
     * no-op under an already-read screenshot id replaces the image with a few
     * bytes.
     */
    private JSONArray tombstones() throws JSONException {
        JSONArray batch = new JSONArray();
        for (String id : spent) {
            batch.put(new JSONObject().put("id", id).put("cmd", "wait").put("ms", 0));
        }
        return batch;
    }

    private void cleanUp() {
        if (canDiscard) return;
        if (pendingShot != null) spent.add(pendingShot);
        if (spent.isEmpty() || state != State.ONLINE) return;
        Thread.interrupted();
        try {
            relay.send(tombstones());
        } catch (IOException | JSONException ignored) {
            // Best effort: the relay expires the result anyway.
        }
    }

    private String nextId() {
        return idPrefix + counter.incrementAndGet();
    }

    private synchronized void set(State next, String detail) {
        state = next;
        if (next != State.ONLINE) dropInputs();
        if (!stopped) listener.onState(next, detail);
    }
}
