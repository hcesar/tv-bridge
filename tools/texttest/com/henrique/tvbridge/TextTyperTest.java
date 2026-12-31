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
        /** Null: no editor (or Android below 13). */
        FakeEditor editor;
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
        public TextTyper.Editor editor() throws Exception {
            calls.add("editor");
            if (editor == null) throw new Exception("no focused text editor");
            editor.tv = this;
            return editor;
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

    /** An editor writing into the field when there is one, else into its own text. */
    static final class FakeEditor implements TextTyper.Editor {
        Tv tv;
        String own = "";
        boolean readable = true;
        /** commit() does nothing. */
        boolean deaf;
        /** Keeps at most this many characters. */
        int limit = 1000;
        int commits;
        int deleted;
        int actions;

        String value() {
            return tv.field != null ? tv.field.value : own;
        }

        private void value(String v) {
            if (tv.field != null) tv.field.value = v;
            else own = v;
        }

        @Override
        public boolean password() {
            return false;
        }

        @Override
        public TextTyper.Surrounding read() {
            String v = value();
            return readable ? new TextTyper.Surrounding(v, v.length(), v.length(), 0) : null;
        }

        @Override
        public void commit(String text) {
            commits++;
            if (deaf) return;
            String v = value() + text;
            value(v.substring(0, Math.min(limit, v.length())));
        }

        @Override
        public void delete(int before, int after) {
            deleted += before;
            String v = value();
            value(v.substring(0, Math.max(0, v.length() - before)));
        }

        @Override
        public void select(int start, int end) {}

        @Override
        public boolean action() {
            actions++;
            return true;
        }

        @Override
        public void enter() {}
    }

    private static final String PHRASE = "todo mundo odeia o chris";

    private static Map<String, Object> type(Tv tv, String text) throws Exception {
        return TextTyper.type(tv, text, false, false, true, true, null);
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
        inputMethod();
        ensure();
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
        data = TextTyper.type(tv, "chris", false, false, true, true, true);
        check(data.get("cleared").equals("blindBackspace") && tv.deletes == 40
                && tv.moves == 0 && data.get("verified").equals(false), "forced blind clear");

        tv = new Tv();
        data = TextTyper.type(tv, "chris", true, true, true, true, true);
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
        data = TextTyper.type(tv, "def", false, true, true, true, null);
        check(tv.field.value.equals("abcdef") && data.get("verified").equals(true), "append");

        tv = focused("");
        data = type(tv, "abc");
        check(tv.deletes == 0 && data.get("cleared").equals("alreadyEmpty"), "empty");

        tv = focused("x".repeat(210));
        type(tv, "abc");
        check(tv.deletes == TextTyper.MAX_LENGTH, "bounded clear");

        for (boolean keys : new boolean[]{true, false}) {
            tv = focused("abc");
            data = TextTyper.type(tv, "def", false, false, keys, true, false);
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
        data = TextTyper.type(tv, "abc", false, false, false, true, true);
        check(tv.deletes == 40 && data.get("cleared").equals("blindBackspace"), "keyboard forced");

        tv = new Tv();
        tv.keyboard = true;
        tv.field = new FakeField("old");
        data = TextTyper.type(tv, "abc", false, false, false, true, null);
        check(tv.deletes == 3 && data.get("verified").equals(true), "keyboard exact");
        data = TextTyper.type(tv, "def", false, false, false, true, false);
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
        data = TextTyper.type(tv, "chris", false, false, false, true, null);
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

    private static Tv editing(String value) {
        Tv tv = focused(value);
        tv.editor = new FakeEditor();
        return tv;
    }

    /** An editor, but nothing readable in the tree. */
    private static Tv blindEditor() {
        Tv tv = new Tv();
        tv.editor = new FakeEditor();
        return tv;
    }

    private static void inputMethod() throws Exception {
        Tv tv = editing("old");
        Map<String, Object> data = TextTyper.type(tv, "Coração €", true, false, true, true, null);
        check(data.get("via").equals("inputMethod") && data.get("verified").equals(true)
                && tv.field.value.equals("Coração €"), "whole text");
        check(data.get("cleared").equals("deleteSurroundingText") && tv.editor.deleted == 3, "cleared");
        check(!tv.calls.contains("keys") && tv.field.sets == 0, "before key events");
        check(tv.editor.actions == 1 && data.get("submitted").equals(true), "editor action");

        tv = editing("abc");
        data = TextTyper.type(tv, "def", false, true, true, true, null);
        check(tv.field.value.equals("abcdef") && tv.editor.deleted == 0
                && data.get("verified").equals(true) && !data.containsKey("cleared"), "append");

        tv = editing("abc");
        data = TextTyper.type(tv, "def", false, false, true, true, false);
        check(tv.field.value.equals("abcdef") && tv.editor.deleted == 0, "clear false");

        tv = editing("");
        tv.editor.deaf = true;
        data = type(tv, "chris");
        check(data.get("via").equals("keyEvents") && tv.field.value.equals("chris")
                && data.containsKey("inputMethodUnavailable"), "deaf editor falls back once");

        tv = editing("");
        tv.editor.limit = 3;
        data = type(tv, "chris");
        check(data.get("via").equals("inputMethod") && data.get("mismatch").equals(true)
                && data.get("fieldText").equals("chr") && !tv.calls.contains("keys")
                && tv.field.sets == 0, "partial commit never falls back");

        tv = blindEditor(); // Prime-like with ADB: as before.
        data = type(tv, "chris");
        check(data.get("via").equals("keyEvents") && tv.editor.commits == 0, "keys first when blind");

        tv = blindEditor();
        tv.adb = false;
        data = type(tv, "Coração");
        check(data.get("via").equals("inputMethod") && data.get("verified").equals(true)
                && data.containsKey("keyEventsUnavailable"), "no ADB, editor readback");

        tv = blindEditor();
        tv.adb = false;
        tv.keyboard = true;
        tv.editor.readable = false;
        data = type(tv, "chris");
        check(data.get("via").equals("inputMethod") && data.get("verified").equals(false)
                && data.get("cleared").equals("skippedUnreadable") && tv.editor.deleted == 0
                && tv.clicked.length() == 0, "unreadable: no blind delete, no second route");

        tv = blindEditor();
        tv.adb = false;
        tv.keyboard = true;
        tv.editor.deaf = true; // Empty before and after: no proof either way.
        data = type(tv, "chris");
        check(data.get("verified").equals(false) && tv.clicked.length() == 0, "no proof, no retype");

        tv = blindEditor();
        tv.adb = false;
        tv.keyboard = true;
        tv.editor.deaf = true;
        tv.editor.own = "old"; // Seen to hold content, then to delete it.
        data = type(tv, "chris");
        check(data.get("via").equals("keyboard") && tv.clicked.toString().equals("chris"),
                "proven deaf editor");

        tv = editing("");
        data = TextTyper.type(tv, "chris", false, false, true, false, null);
        check(data.get("via").equals("keyEvents") && !tv.calls.contains("editor"), "inputMethod:false");

        tv = focused("");
        tv.adb = false;
        data = type(tv, "chris");
        check(data.get("via").equals("setText")
                && data.get("inputMethodUnavailable").equals("no focused text editor"), "no editor");
    }

    private static Map<String, Object> ensure(Tv tv, String text) throws Exception {
        return TextTyper.ensure(tv, text, false, true);
    }

    private static String ensureError(Tv tv, String text) {
        try {
            ensure(tv, text);
        } catch (Exception e) {
            return e.getMessage();
        }
        throw new AssertionError("no error");
    }

    private static void ensure() throws Exception {
        Tv ime = editing("old");
        Map<String, Object> first = TextTyper.ensure(ime, "Coração", true, true);
        check(first.get("via").equals("inputMethod") && ime.field.value.equals("Coração")
                && ime.editor.actions == 1 && first.get("submitted").equals(true),
                "ensure by input method, editor action");
        ensure(ime, "Coração");
        check(ime.editor.commits == 1, "repeat commits nothing");

        Tv tv = focused("old search");
        Map<String, Object> data = ensure(tv, "chris");
        check(tv.field.value.equals("chris") && data.get("verified").equals(true)
                && data.get("alreadyPresent").equals(false), "replaced");
        int presses = tv.presses;
        data = ensure(tv, "chris");
        check(data.get("alreadyPresent").equals(true) && tv.presses == presses
                && tv.field.sets == 0 && tv.field.value.equals("chris"), "repeat types nothing");
        check(!data.containsKey("typed"), "text not echoed");

        tv = focused("");
        data = ensure(tv, "Coração");
        check(data.get("via").equals("setText") && tv.field.value.equals("Coração"), "accents");

        tv = new Tv(); // Unreadable: never type blind.
        String message = ensureError(tv, "segredo");
        check(message.contains("nothing was typed") && !message.contains("segredo")
                && tv.blind.length() == 0 && !tv.calls.contains("keys"), "unreadable");

        tv = focused("");
        tv.field.password = true;
        check(ensureError(tv, "1234").contains("password") && tv.field.value.isEmpty(), "password");

        tv = new Tv();
        tv.adb = false;
        tv.keyboard = true;
        tv.field = new FakeField("old");
        data = ensure(tv, "abc");
        check(tv.field.value.equals("abc") && data.get("via").equals("keyboard"), "keyboard");
        ensure(tv, "abc");
        check(tv.field.value.equals("abc"), "keyboard not duplicated");

        tv = new Tv(); // The keyboard cannot produce the accent: not exact, so an error.
        tv.adb = false;
        tv.keyboard = true;
        tv.field = new FakeField("");
        check(ensureError(tv, "ação").contains("does not hold exactly"), "inexact");

        tv = focused("chris");
        data = TextTyper.ensure(tv, "chris", true, true);
        check(data.get("submitted").equals(true) && tv.field.value.equals("chris"), "submit");
    }
}
