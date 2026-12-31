package com.henrique.tvbridge;

/**
 * Which key types a character, on the US layout of Android's virtual keyboard.
 * The codes are android.view.KeyEvent's; no Android classes, so it is tested on the JVM.
 */
final class KeyMap {
    static final int UNKNOWN = 0;
    static final int SPACE = 62;
    static final int ENTER = 66;
    static final int DEL = 67;
    static final int MOVE_END = 123;
    static final int DPAD_CENTER = 23;

    static final class Stroke {
        final int code;
        final boolean shift;

        Stroke(int code, boolean shift) {
            this.code = code;
            this.shift = shift;
        }
    }

    private static final String PLAIN = " *#,.-=;'/@+";
    private static final int[] PLAIN_CODES = {SPACE, 17, 18, 55, 56, 69, 70, 74, 75, 76, 77, 81};
    private static final String SHIFTED = "!&()?:\"_";
    private static final int[] SHIFTED_CODES = {8, 14, 16, 7, 76, 74, 75, 69};

    private KeyMap() {}

    /** Null when no key types this character (accented letters included). */
    static Stroke of(int cp) {
        if (cp >= 'a' && cp <= 'z') return new Stroke(29 + cp - 'a', false);
        if (cp >= 'A' && cp <= 'Z') return new Stroke(29 + cp - 'A', true);
        if (cp >= '0' && cp <= '9') return new Stroke(7 + cp - '0', false);
        int at = PLAIN.indexOf(cp);
        if (at >= 0) return new Stroke(PLAIN_CODES[at], false);
        at = SHIFTED.indexOf(cp);
        return at >= 0 ? new Stroke(SHIFTED_CODES[at], true) : null;
    }
}
