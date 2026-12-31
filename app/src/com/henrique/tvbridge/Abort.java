package com.henrique.tvbridge;

/**
 * "The person touched the remote": stops the automation that is running.
 *
 * A generation counter instead of a flag: every batch remembers the generation it was
 * received in, so batches already queued when the person pressed a key are stopped too,
 * and later ones start clean.
 *
 * No Android classes here, so it is tested on the JVM.
 */
final class Abort {
    static final String MESSAGE = "aborted_by_user: the person pressed a key on the TV remote."
            + " The automation stopped; the current action may have partly happened."
            + " Do not resume without asking them.";

    /** Unchecked, so it crosses every layer between a wait and the command result. */
    static final class Aborted extends RuntimeException {
        Aborted() {
            super(MESSAGE);
        }
    }

    /** InputDevice.SOURCE_HDMI: the TV's own remote arriving over HDMI-CEC. */
    private static final int SOURCE_HDMI = 0x02000001;
    /** A key we injected may be delivered a little after the call returns. */
    private static final long OWN_KEY_GRACE_MS = 500;

    private static final Object LOCK = new Object();
    private static volatile long generation;
    private static int running;
    private static final ThreadLocal<Long> SINCE = new ThreadLocal<>();
    /** Key codes TV Bridge is injecting right now, with their expiry. */
    private static final java.util.Map<Integer, Long> OWN = new java.util.HashMap<>();

    private Abort() {}

    static long generation() {
        return generation;
    }

    /** Marks this thread as running an automation received in the given generation. */
    static void begin(long received) {
        synchronized (LOCK) {
            SINCE.set(received);
            running++;
        }
    }

    static void end() {
        synchronized (LOCK) {
            SINCE.remove();
            running--;
        }
    }

    /** Whether the automation on this thread was stopped by the person. */
    static boolean aborted() {
        Long since = SINCE.get();
        return since != null && since != generation;
    }

    static void check() {
        if (aborted()) throw new Aborted();
    }

    /** Thread.sleep that the person's key press interrupts. */
    static void sleep(long ms) throws InterruptedException {
        Long since = SINCE.get();
        if (since == null) {
            Thread.sleep(ms);
            return;
        }
        long end = System.nanoTime() + ms * 1_000_000L;
        synchronized (LOCK) {
            while (since == generation) {
                long left = (end - System.nanoTime()) / 1_000_000L;
                if (left <= 0) break;
                LOCK.wait(left);
            }
        }
        check();
    }

    /** A key press by the person. True when an automation was running and is now stopped. */
    static boolean userKey() {
        synchronized (LOCK) {
            if (running == 0) return false;
            generation++;
            LOCK.notifyAll();
            return true;
        }
    }

    /** Call around TV Bridge's own key injection; close when the call returns. */
    static AutoCloseableKey ownKeys(int... codes) {
        synchronized (LOCK) {
            for (int code : codes) OWN.put(code, Long.MAX_VALUE);
        }
        return () -> {
            synchronized (LOCK) {
                long expiry = System.currentTimeMillis() + OWN_KEY_GRACE_MS;
                for (int code : codes) OWN.put(code, expiry);
            }
        };
    }

    interface AutoCloseableKey extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Whether a key event comes from the person. Injected keys (the D-pad global
     * actions, {@code input} over ADB) have no hardware scan code and either no real
     * device or a code we are injecting at that moment. Anything else counts as the
     * person: stopping by mistake is safer than ignoring them.
     */
    static boolean fromPerson(int keyCode, int scanCode, int deviceId, int source) {
        if ((source & SOURCE_HDMI) == SOURCE_HDMI) return true;
        if (scanCode != 0) return true;
        if (deviceId <= 0) return false;
        synchronized (LOCK) {
            Long expiry = OWN.get(keyCode);
            return expiry == null || System.currentTimeMillis() > expiry;
        }
    }
}
