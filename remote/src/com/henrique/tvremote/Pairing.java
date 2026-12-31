package com.henrique.tvremote;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A parsed pairing URL: https://&lt;relay&gt;/r/&lt;roomId&gt;#&lt;token&gt;. The token is a password. */
final class Pairing {
    private static final Pattern URL = Pattern.compile(
            "https://([A-Za-z0-9.-]+(?::\\d{1,5})?)/r/([A-Za-z0-9_-]{16,64})#([A-Za-z0-9_-]{16,256})");

    final String origin;
    final String roomId;
    final String token;

    Pairing(String origin, String roomId, String token) {
        this.origin = origin;
        this.roomId = roomId;
        this.token = token;
    }

    /** Returns null unless the whole text is a pairing URL. */
    static Pairing parse(String text) {
        if (text == null) return null;
        Matcher m = URL.matcher(text.trim());
        return m.matches() ? new Pairing("https://" + m.group(1), m.group(2), m.group(3)) : null;
    }

    /** Finds a pairing URL inside shared text. */
    static String find(String text) {
        if (text == null) return null;
        Matcher m = URL.matcher(text);
        return m.find() ? m.group() : null;
    }

    String host() {
        return origin.substring("https://".length());
    }

    String url() {
        return origin + "/r/" + roomId + "#" + token;
    }
}
