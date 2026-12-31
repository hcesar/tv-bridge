package com.henrique.tvremote;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unblocks TV Bridge's accessibility from the phone, over the TV's network
 * debugging on the local network. Runs only the two fixed commands of
 * {@link AdbClient}; nothing goes through the relay.
 */
final class AdbFix {
    private static final String PREFS = "adb_fix";
    private static final String KEY_HOST = "host";
    private static final String KEY_PAIRED = "paired";
    private static final String KEY_CONNECTED_AT = "connectedAt";
    private static final String KEY_NAME = "tvremote@phone";

    private static final long FIRST_BACKOFF_MS = 60_000;
    private static final long MAX_BACKOFF_MS = 15 * 60_000;
    private static final long KEEPALIVE_MS = 12 * 60 * 60_000L;

    interface Listener {
        /** Called on a worker thread. */
        void onMessage(String text);
    }

    private interface Work {
        String run(AdbClient adb) throws IOException, GeneralSecurityException;
    }

    private final Context context;
    private final Listener listener;
    private final AtomicBoolean busy = new AtomicBoolean();
    private long nextAt;
    private long backoffMs = FIRST_BACKOFF_MS;

    AdbFix(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    String host() {
        return prefs().getString(KEY_HOST, "");
    }

    boolean isPaired() {
        return prefs().getBoolean(KEY_PAIRED, false);
    }

    void pair(String host) {
        if (!AdbClient.isLanAddress(host)) {
            listener.onMessage("Type the TV's local network address, like 192.168.1.20.");
            return;
        }
        listener.onMessage("Connecting to the TV…");
        start(host, "Pairing failed", adb -> {
            // A new address is not paired until this succeeds.
            prefs().edit().putString(KEY_HOST, host).putBoolean(KEY_PAIRED, false).apply();
            adb.pair(() -> listener.onMessage(
                    "On the TV: tick \"Always allow from this computer\", then Allow."));
            prefs().edit().putBoolean(KEY_PAIRED, true).apply();
            try {
                adb.allowRestrictedSettings();
            } catch (AdbClient.AdbException e) {
                return "Paired, but auto-fix failed: " + e.getMessage();
            }
            return "Paired. Both permissions granted. If accessibility stays off, follow the steps in TV Bridge.";
        });
    }

    void unblockNow() {
        listener.onMessage("Unblocking over ADB…");
        start(host(), "Unblock failed", adb -> {
            adb.allowRestrictedSettings();
            return "Both permissions granted. If accessibility stays off, open TV Bridge on the TV.";
        });
    }

    /** Automatic route, called while the TV reports accessibility off. */
    void unblockIfDue() {
        long now = System.currentTimeMillis();
        if (!isPaired() || busy.get() || now < nextAt) return;
        // Backs off even after success: TV Bridge needs a moment to come back, and if
        // it does not, repeating the commands every few seconds would not help.
        nextAt = now + backoffMs;
        backoffMs = Math.min(MAX_BACKOFF_MS, backoffMs * 2);
        unblockNow();
    }

    void accessibilityBack() {
        nextAt = 0;
        backoffMs = FIRST_BACKOFF_MS;
    }

    /** Keeps Android from expiring the accepted key (7 days unused). */
    void keepAlive() {
        if (!isPaired()
                || System.currentTimeMillis() - prefs().getLong(KEY_CONNECTED_AT, 0) < KEEPALIVE_MS) {
            return;
        }
        start(host(), null, adb -> {
            adb.check();
            return null;
        });
    }

    /** failure == null means a silent background job. */
    private void start(String host, String failure, Work work) {
        if (!busy.compareAndSet(false, true)) {
            if (failure != null) listener.onMessage("Still talking to the TV, try again shortly.");
            return;
        }
        new Thread(() -> {
            String message;
            try {
                AdbClient adb = new AdbClient(host, AdbClient.PORT, AdbClient.loadOrCreateKey(
                        new File(context.getFilesDir(), "adbkey")), KEY_NAME);
                message = work.run(adb);
                prefs().edit().putLong(KEY_CONNECTED_AT, System.currentTimeMillis()).apply();
            } catch (AdbClient.AdbException e) {
                if (e.reason == AdbClient.Reason.NOT_AUTHORIZED) {
                    prefs().edit().putBoolean(KEY_PAIRED, false).apply();
                }
                message = failure == null ? null : failure + ": " + e.getMessage();
            } catch (IOException | GeneralSecurityException e) {
                message = failure == null ? null : failure + ": connection error";
            } finally {
                busy.set(false);
            }
            if (message != null) listener.onMessage(message);
        }, "tvremote-adb").start();
    }
}
