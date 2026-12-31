package com.henrique.tvbridge;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * Command ids already started, so that a repeated one is not executed again.
 * Entries expire after TTL_MS and the oldest go first beyond MAX_ENTRIES.
 * The caller persists serialize() and synchronizes access.
 */
final class IdLedger {
    /**
     * Twice the relay's 5 minute command expiry, leaving room for a command delivered
     * at the last moment and a slow batch; same as the relay's result retention.
     */
    static final long TTL_MS = 10 * 60 * 1000;
    /** TV Remote makes about 360 ids in 10 minutes (screenshots and state). */
    static final int MAX_ENTRIES = 1000;

    private final LinkedHashMap<String, Long> entries = new LinkedHashMap<>();

    IdLedger(String stored) {
        for (String line : stored.split("\n")) {
            int space = line.indexOf(' ');
            if (space < 0) continue;
            try {
                entries.put(URLDecoder.decode(line.substring(space + 1), "UTF-8"),
                        Long.parseLong(line.substring(0, space)));
            } catch (IllegalArgumentException | UnsupportedEncodingException ignored) {
                // A damaged line only loses that id.
            }
        }
    }

    /** Records the id; false when it is already there and has not expired. */
    boolean claim(String id, long now) {
        // abs: a clock set far back must not keep entries forever.
        for (Iterator<Long> it = entries.values().iterator(); it.hasNext();) {
            if (Math.abs(now - it.next()) >= TTL_MS) it.remove();
        }
        if (entries.containsKey(id)) return false;
        entries.put(id, now);
        Iterator<String> oldest = entries.keySet().iterator();
        while (entries.size() > MAX_ENTRIES) {
            oldest.next();
            oldest.remove();
        }
        return true;
    }

    String serialize() {
        StringBuilder out = new StringBuilder();
        try {
            for (java.util.Map.Entry<String, Long> e : entries.entrySet()) {
                out.append(e.getValue()).append(' ')
                        .append(URLEncoder.encode(e.getKey(), "UTF-8")).append('\n');
            }
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
        return out.toString();
    }
}
