package com.henrique.tvbridge;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.text.format.DateFormat;

import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.GeneralSecurityException;
import java.util.Collections;
import java.util.concurrent.Semaphore;

/**
 * Turns accessibility back on by itself: first by rewriting the setting, and if
 * Android still blocks it, by running the two fixed commands through this
 * TV's own network debugging (ADB over 127.0.0.1). Only after a pairing that the
 * person started from the app, so no dialog ever appears on its own.
 */
final class AdbFix {
    private static final String PREFS = "adb_fix";
    private static final String KEY_PAIRED = "paired";
    private static final String KEY_RESULT = "result";
    private static final String KEY_NAME = "tvbridge@tv";
    private static final String HOST = "127.0.0.1";

    static final int RETRY_JOB = 1;
    static final int KEEPALIVE_JOB = 2;

    private static final long FIRST_BACKOFF_MS = 60_000;
    private static final long MAX_BACKOFF_MS = 30 * 60_000;
    /** How long the service gets to bind before we conclude it is blocked. */
    private static final long BIND_WAIT_MS = 5000;

    /** One ADB conversation at a time. */
    private static final Semaphore busy = new Semaphore(1);
    private static volatile long nextAdbAt;
    private static volatile long backoffMs = FIRST_BACKOFF_MS;

    private AdbFix() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isPaired(Context c) {
        return prefs(c).getBoolean(KEY_PAIRED, false);
    }

    /** Last thing that happened, for the main screen. Empty before the first one. */
    static String lastResult(Context c) {
        return prefs(c).getString(KEY_RESULT, "");
    }

    private static void note(Context c, String text) {
        String when = DateFormat.format("MMM d HH:mm", System.currentTimeMillis()).toString();
        prefs(c).edit().putString(KEY_RESULT, text + " (" + when + ")").apply();
    }

    private static AdbClient client(Context c) throws IOException, GeneralSecurityException {
        return new AdbClient(HOST, AdbClient.PORT,
                AdbClient.loadOrCreateKey(new File(c.getFilesDir(), "adbkey")), KEY_NAME);
    }

    /** A connection for key events. Only after pairing, so no dialog can appear. */
    static AdbClient.Keys openKeys(Context c) throws TextTyper.KeyFailure {
        if (!isPaired(c)) {
            throw new TextTyper.KeyFailure("ADB is not paired (TV Bridge > Set up ADB auto-fix)",
                    true);
        }
        try {
            AdbClient adb = client(c);
            adb.connectTimeoutMs = 1500;
            return adb.openKeys();
        } catch (AdbClient.AdbException e) {
            throw new TextTyper.KeyFailure(e.getMessage(), true);
        } catch (IOException | GeneralSecurityException e) {
            throw new TextTyper.KeyFailure("ADB connection error", true);
        }
    }

    /** Non-blocking; safe to call often. Does nothing while accessibility is on. */
    static void kick(Context context) {
        kick(context, () -> { });
    }

    /** As {@link #kick(Context)}; {@code done} runs when the attempt is over. */
    static void kick(Context context, Runnable done) {
        if (TvAccessibilityService.instance != null) {
            done.run();
            return;
        }
        Context c = context.getApplicationContext();
        // Scheduled before trying: the safety net must exist even if Android kills
        // the process midway. Cancelled when the service connects.
        if (isPaired(c)) scheduleRetry(c);
        new Thread(() -> {
            try {
                attempt(c);
            } finally {
                done.run();
            }
        }, "tvbridge-adbfix").start();
    }

    /**
     * Blocking. True when there is nothing left to retry: accessibility is on, or
     * only the person can do the next step.
     */
    static boolean attempt(Context c) {
        if (!busy.tryAcquire()) return false;
        try {
            if (TvAccessibilityService.instance != null) return true;
            SelfEnable.tryEnable(c);
            if (waitForService()) return success(c, "Accessibility turned back on");
            if (!isPaired(c)) return true;
            if (SystemClock.elapsedRealtime() < nextAdbAt) return false;
            nextAdbAt = SystemClock.elapsedRealtime() + backoffMs;
            backoffMs = Math.min(MAX_BACKOFF_MS, backoffMs * 2);

            client(c).allowRestrictedSettings();
            if (!SelfEnable.canWriteSecure(c)) {
                note(c, "ADB grant missing. Check the fallback steps below.");
                return false;
            }
            SelfEnable.rebind(c);
            if (waitForService()) return success(c, "Unblocked over ADB");
            note(c, "ADB commands ran, but accessibility is still off."
                    + " Turn it on under Accessibility");
            return false;
        } catch (AdbClient.AdbException e) {
            if (e.reason == AdbClient.Reason.NOT_AUTHORIZED) {
                prefs(c).edit().putBoolean(KEY_PAIRED, false).apply();
                note(c, "ADB failed: " + e.getMessage());
                return true;
            }
            note(c, "ADB failed: " + e.getMessage());
            return false;
        } catch (IOException | GeneralSecurityException e) {
            note(c, "ADB failed: connection error");
            return false;
        } finally {
            busy.release();
        }
    }

    private static boolean success(Context c, String text) {
        backoffMs = FIRST_BACKOFF_MS;
        nextAdbAt = 0;
        note(c, text);
        return true;
    }

    private static boolean waitForService() {
        long end = SystemClock.elapsedRealtime() + BIND_WAIT_MS;
        while (TvAccessibilityService.instance == null) {
            if (SystemClock.elapsedRealtime() >= end) return false;
            SystemClock.sleep(200);
        }
        return true;
    }

    interface Progress {
        void onMessage(String message);
    }

    /** Started by the person: shows the TV's debugging dialog, then applies the unblock. */
    static void pair(Context context, Progress progress) {
        Context c = context.getApplicationContext();
        new Thread(() -> {
            // The automatic attempts hold this for a few seconds at a time.
            busy.acquireUninterruptibly();
            String message;
            boolean paired = false;
            try {
                AdbClient adb = client(c);
                adb.pair(() -> progress.onMessage(
                        "Tick \"Always allow from this computer\", then press Allow."));
                prefs(c).edit().putBoolean(KEY_PAIRED, true).apply();
                paired = true;
                scheduleKeepAlive(c);
                adb.allowRestrictedSettings();
                backoffMs = FIRST_BACKOFF_MS;
                nextAdbAt = 0;
                note(c, "Paired");
                message = "Paired. TV Bridge can now unblock itself.";
            } catch (AdbClient.AdbException e) {
                message = (paired ? "Paired, but auto-fix failed: " : "Pairing failed: ")
                        + e.getMessage();
                note(c, message);
            } catch (IOException | GeneralSecurityException e) {
                note(c, "Pairing failed: connection error");
                message = "Pairing failed: connection error";
            } finally {
                busy.release();
            }
            progress.onMessage(message);
            kick(c);
        }, "tvbridge-adbpair").start();
    }

    /**
     * Android forgets an accepted key after 7 days without a connection, so
     * connect once a day. Runs no command.
     */
    static void keepAlive(Context c) {
        if (!isPaired(c) || !busy.tryAcquire()) return;
        try {
            client(c).check();
        } catch (AdbClient.AdbException e) {
            if (e.reason == AdbClient.Reason.NOT_AUTHORIZED) {
                prefs(c).edit().putBoolean(KEY_PAIRED, false).apply();
                note(c, "ADB failed: " + e.getMessage());
            }
        } catch (IOException | GeneralSecurityException ignored) {
            // Network debugging is off right now; the next fix attempt reports it.
        } finally {
            busy.release();
        }
    }

    private static void scheduleRetry(Context c) {
        JobScheduler jobs = c.getSystemService(JobScheduler.class);
        // Replacing a pending job would reset its backoff.
        if (jobs.getPendingJob(RETRY_JOB) != null) return;
        jobs.schedule(new JobInfo.Builder(RETRY_JOB, new ComponentName(c, FixJob.class))
                .setMinimumLatency(FIRST_BACKOFF_MS)
                .setBackoffCriteria(FIRST_BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build());
    }

    static void scheduleKeepAlive(Context c) {
        if (!isPaired(c)) return;
        JobScheduler jobs = c.getSystemService(JobScheduler.class);
        if (jobs.getPendingJob(KEEPALIVE_JOB) != null) return;
        jobs.schedule(new JobInfo.Builder(KEEPALIVE_JOB, new ComponentName(c, FixJob.class))
                .setPeriodic(24 * 60 * 60_000L)
                .setPersisted(true)
                .build());
    }

    /** This TV's address on the local network, to type into TV Remote. */
    static String localAddress() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
            // Shown as unknown.
        }
        return "";
    }
}
