package com.henrique.tvbridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Host tests for type_text: route order, fallbacks and key mapping (tools/test_text.sh). */
public class TextTyperTest {
    private static int checks;

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    /** A TV: at most one text field, maybe a keyboard, maybe working key events. */
    static final class Tv implements TextTyper.Screen {
        FakeField field;
        boolean focused;
        boolean keyboard;
        boolean adb = true;
        boolean fieldIgnoresKeys;
        boolean noShift;
        /** The press call (1 is the probe) that fails, and whether it surely did nothing. */
        int failAt;
        boolean failNotRun;
        String leaveAppAfter;

        final List<String> calls = new ArrayList<>();
        /** What a screen that cannot be read received as keys. */
        final StringBuilder blind = new StringBuilder();
        final StringBuilder clicked = new StringBuilder();
        int presses;
        int deletes;
        int moves;
        boolean entered;
        boolean closed;
        private String app = "prime";

        @Override
        public TextTyper.Keys keys() throws TextTyper.KeyFailure {
            calls.add("keys");
            if (!adb) throw new TextTyper.KeyFailure("ADB is not paired", true);
            return new TextTyper.Keys() {
                @Override
                public void press(boolean shift, int... codes) throws TextTyper.KeyFailure {
                    if (++presses == failAt || (shift && noShift)) {
                        throw new TextTyper.KeyFailure("refused", failNotRun || (shift && noShift));
                    }
                    for (int code : codes) key(code, shift);
                    if (leaveAppAfter != null && blind.length() > 0) app = leaveAppAfter;
                }

                @Override
                public void close() {
                    closed = true;
                }
            };
        }

        private void key(int code, boolean shift) {
            if (code == KeyMap.MOVE_END) moves++;
            if (code == KeyMap.UNKNOWN || code == KeyMap.MOVE_END) return;
            if (code == KeyMap.ENTER) {
                entered = true;
                return;
            }
            String typed = null;
            for (int cp = 32; cp < 127; cp++) {
                KeyMap.Stroke s = KeyMap.of(cp);
                if (s != null && s.code == code && s.shift == shift) typed = "" + (char) cp;
            }
            StringBuilder into = field != null && !fieldIgnoresKeys
                    ? new StringBuilder(field.value) : blind;
            if (code == KeyMap.DEL) {
                deletes++;
                if (into.length() > 0) into.setLength(into.length() - 1);
            } else {
                into.append(typed);
            }
            if (into != blind) field.value = into.toString();
        }

        @Override
        public String foregroundPackage() {
            return app;
        }

        @Override
        public TextTyper.Field focusedField() {
            return focused ? field : null;
        }

        @Override
        public TextTyper.Field onlyField() {
            return field;
        }

        @Override
        public TextTyper.Keyboard keyboard() {
            if (!keyboard) return null;
            Set<String> labels = new LinkedHashSet<>();
            for (char c = 'a'; c <= 'z'; c++) labels.add("" + c);
            labels.add("space");
            labels.add("backspace");
            return new TextTyper.Keyboard() {
                @Override
                public Set<String> labels() {
                    return labels;
                }

                @Override
                public boolean press(String label) {
                    if (label.equals("backspace")) {
                        key(KeyMap.DEL, false);
                        return true;
                    }
                    String c = label.equals("space") ? " " : label;
                    clicked.append(c);
                    if (field != null) field.value += c;
                    return true;
                }
            };
        }

        @Override
        public void sleep(long ms) {}

        @Override
        public long now() {
            return 0;
        }
    }

    static final class FakeField implements TextTyper.Field {
        String value;
        boolean password;
        int sets;

        FakeField(String value) {
            this.value = value;
        }

        @Override
        public boolean password() {
            return password;
        }

        @Override
        public String text() {
            return password ? value.replaceAll(".", "•") : value;
        }

        @Override
        public boolean set(String v) {
            sets++;
            value = v;
            return true;
        }

        @Override
        public boolean refresh() {
            return true;
        }

        @Override
        public boolean submit() {
            return true;
        }

        @Override
        public void activate() {}
    }

    private static final String PHRASE = "todo mundo odeia o chris";

    private static Map<String, Object> type(Tv tv, String text) throws Exception {
        return TextTyper.type(tv, text, false, false, true, null);
    }

    private static String error(Tv tv, String text) {
        try {
            type(tv, text);
        } catch (Exception e) {
            return e.getMessage();
        }
        throw new AssertionError("no error");
    }

    private static Tv focused(String value) {
        Tv tv = new Tv();
        tv.field = new FakeField(value);
        tv.focused = true;
        return tv;
    }

    public static void main(String[] args) throws Exception {
        mapping();
        emptyTree();
        fields();
        keyboardClearing();
        fallbacks();
        midway();
        System.out.println("TextTyperTest: " + checks + " checks passed");
    }

    private static void mapping() {
        check(KeyMap.of('a').code == 29 && KeyMap.of('z').code == 54 && !KeyMap.of('z').shift, "a-z");
        check(KeyMap.of('A').code == 29 && KeyMap.of('A').shift, "shift");
        check(KeyMap.of('0').code == 7 && KeyMap.of('9').code == 16, "digits");
        check(KeyMap.of(' ').code == 62, "space");
        check(KeyMap.of('ç') == null && KeyMap.of('€') == null && KeyMap.of('$') == null, "no key");
    }

    private static void emptyTree() throws Exception {
        Tv tv = new Tv(); // Prime Video: nothing readable.
        Map<String, Object> data = type(tv, PHRASE);
        check(data.get("via").equals("keyEvents") && data.get("typed").equals(PHRASE), "typed");
        check(data.get("chars").equals(24) && data.get("verified").equals(false), "unverified");
        check(data.get("cleared").equals("skippedUnreadable") && tv.deletes == 0
                && tv.moves == 0, "no blind clear");
        check(tv.blind.toString().equals(PHRASE) && tv.closed, "keys arrived");
        check(tv.presses == 3, "probe and two grouped calls, got " + tv.presses);

        tv = new Tv();
        data = TextTyper.type(tv, "chris", false, false, true, true);
        check(data.get("cleared").equals("blindBackspace") && tv.deletes == 40
                && tv.moves == 0 && data.get("verified").equals(false), "forced blind clear");

        tv = new Tv();
        data = TextTyper.type(tv, "chris", true, true, true, true);
        check(tv.deletes == 0 && !data.containsKey("cleared"), "append does not clear");
        check(tv.entered && data.get("submitted").equals(true), "enter");

        tv = new Tv();
        data = type(tv, "Coração € 2!");
        check(tv.blind.toString().equals("Coracao  2!"), "accents and shift: " + tv.blind);
        check(data.get("normalized").equals(Arrays.asList("ç→c", "ã→a")), "normalized");
        check(data.get("skipped").equals(Arrays.asList("€"))
                && data.get("skippedCount").equals(1), "skipped");
        check(!data.containsKey("caseNotPreserved"), "case kept");

        tv = new Tv();
        tv.noShift = true; // Android 11.
        data = type(tv, "Chris É!");
        check(tv.blind.toString().equals("chris e"), "no shift: " + tv.blind);
        check(data.get("caseNotPreserved").equals(true)
                && data.get("skipped").equals(Arrays.asList("!")), "reported");

        tv = new Tv(); // Text never reaches a command as anything but key codes.
        type(tv, "a; $(reboot) `x` \"q\" | && > <");
        check(!tv.blind.toString().contains("$") && !tv.blind.toString().contains("`"), "no keys");
    }

    private static void fields() throws Exception {
        Tv tv = focused("old");
        Map<String, Object> data = type(tv, PHRASE);
        check(data.get("via").equals("keyEvents") && data.get("verified").equals(true), "verified");
        check(data.get("cleared").equals("backspace") && tv.deletes == 3 && tv.moves == 1, "exact clear");
        check(tv.field.value.equals(PHRASE) && tv.field.sets == 0, "keys before setText");

        tv = focused("abc");
        data = TextTyper.type(tv, "def", false, true, true, null);
        check(tv.field.value.equals("abcdef") && data.get("verified").equals(true), "append");

        tv = focused("");
        data = type(tv, "abc");
        check(tv.deletes == 0 && data.get("cleared").equals("alreadyEmpty"), "empty");

        tv = focused("x".repeat(210));
        type(tv, "abc");
        check(tv.deletes == TextTyper.MAX_LENGTH, "bounded clear");

        for (boolean keys : new boolean[]{true, false}) {
            tv = focused("abc");
            data = TextTyper.type(tv, "def", false, false, keys, false);
            check(tv.deletes == 0 && tv.field.value.equals("abcdef")
                    && data.get("verified").equals(true), "clear false");
        }

        tv = focused("");
        tv.fieldIgnoresKeys = true;
        data = type(tv, PHRASE);
        check(data.get("via").equals("setText") && tv.field.value.equals(PHRASE), "deaf field");

        tv = focused("");
        tv.field.password = true;
        data = type(tv, "Segredo!1");
        check(data.get("via").equals("setText") && !tv.calls.contains("keys"), "exact password");

        tv = focused("");
        tv.field.password = true;
        data = type(tv, "segredo1");
        check(data.get("via").equals("keyEvents") && data.get("verified").equals(true)
                && !data.containsKey("typed"), "plain password is only counted");
    }

    private static void keyboardClearing() throws Exception {
        Tv tv = new Tv();
        tv.keyboard = true;
        tv.adb = false;
        Map<String, Object> data = type(tv, "abc");
        check(tv.deletes == 0 && data.get("cleared").equals("skippedUnreadable")
                && data.get("verified").equals(false), "keyboard skips unreadable");
        data = TextTyper.type(tv, "abc", false, false, false, true);
        check(tv.deletes == 40 && data.get("cleared").equals("blindBackspace"), "keyboard forced");

        tv = new Tv();
        tv.keyboard = true;
        tv.field = new FakeField("old");
        data = TextTyper.type(tv, "abc", false, false, false, null);
        check(tv.deletes == 3 && data.get("verified").equals(true), "keyboard exact");
        data = TextTyper.type(tv, "def", false, false, false, false);
        check(tv.deletes == 3 && tv.field.value.equals("abcdef")
                && data.get("verified").equals(true), "keyboard preserves text");
    }

    private static void fallbacks() throws Exception {
        Tv tv = focused("");
        tv.adb = false;
        Map<String, Object> data = type(tv, "Coração");
        check(data.get("via").equals("setText") && tv.field.value.equals("Coração"), "setText");
        check(data.get("keyEventsUnavailable").equals("ADB is not paired"), "why");

        tv = new Tv();
        tv.adb = false;
        tv.keyboard = true;
        data = type(tv, "chris");
        check(data.get("via").equals("keyboard") && tv.clicked.toString().equals("chris"), "kbd");

        tv = new Tv();
        tv.adb = false;
        String message = error(tv, "segredo");
        check(message.contains("nothing was typed") && message.contains("ADB is not paired")
                && !message.contains("segredo"), "nothing works");

        // The probe, the clearing and the first characters, when surely not run.
        for (int call = 1; call <= 3; call++) {
            tv = focused("");
            tv.field.value = "x";
            tv.failAt = call;
            tv.failNotRun = true;
            data = type(tv, "chris");
            check(data.get("via").equals("setText") && tv.field.value.equals("chris"),
                    "fallback from call " + call);
        }

        tv = focused("");
        data = TextTyper.type(tv, "chris", false, false, false, null);
        check(data.get("via").equals("setText") && !tv.calls.contains("keys"), "keyEvents:false");
    }

    private static void midway() {
        Tv tv = focused("");
        tv.failAt = 3; // Probe, first 16 characters, then the failure.
        tv.failNotRun = true;
        String message = error(tv, PHRASE);
        check(message.contains("after 16 of 24") && !message.contains("todo"), message);
        check(tv.field.sets == 0 && tv.clicked.length() == 0 && tv.closed, "not typed twice");

        tv = new Tv();
        tv.failAt = 2; // Probe, then the first group, which may have run.
        message = error(tv, PHRASE);
        check(message.contains("at least 0 of 24") && !message.contains("todo"), message);

        tv = new Tv();
        tv.leaveAppAfter = "launcher";
        message = error(tv, PHRASE);
        check(message.contains("after 16 of 24") && message.contains("another app"), message);
    }
}
