package com.henrique.tvbridge;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The type_text command: puts a whole text on the TV by whatever the screen offers,
 * in this order: focused text field, on-screen keyboard, the only (unfocused) text field.
 *
 * No Android classes here: CommandExecutor adapts the accessibility tree to {@link Screen}.
 * Error messages never carry the text (it may be a password).
 */
final class TextTyper {
    static final int MAX_LENGTH = 200;
    private static final long KEYBOARD_BUDGET_MS = 120000;
    private static final long KEY_DELAY_MS = 250;
    private static final long SETTLE_MS = 600;
    /** Backspaces pressed when the old search text cannot be read. */
    private static final int BLIND_BACKSPACES = 40;

    interface Field {
        boolean password();
        /** Current content; "" while only the hint shows. Masked for passwords. */
        String text();
        boolean set(String value);
        /** False when the field is gone. */
        boolean refresh();
        /** IME enter. */
        boolean submit();
        /** Click, for a field that does not have focus yet. */
        void activate();
    }

    interface Keyboard {
        /** Raw labels of the visible keys, case and accents preserved. */
        Set<String> labels();
        boolean press(String label);
    }

    interface Screen {
        String foregroundPackage();
        Field focusedField();
        /** The single visible text field, focused or not; null if none or several. */
        Field onlyField();
        /** Null when no on-screen letter keyboard is visible. */
        Keyboard keyboard();
        void sleep(long ms) throws InterruptedException;
        long now();
    }

    private static final String[] SPACE = {"space", "espaco", "space bar", "spacebar", "barra de espaco"};
    private static final String[] DELETE = {"delete", "backspace", "apagar", "excluir",
            "delete character", "apagar caractere", "⌫"};
    private static final String[] CLEAR = {"clear", "limpar", "clear all", "clear search",
            "limpar busca", "limpar tudo", "apagar tudo"};
    private static final String[] SHIFT = {"shift", "caps", "caps lock", "maiusculas", "maiuscula", "⇧"};
    private static final String[] ENTER = {"enter", "done", "go", "submit", "concluir", "ir", "↵"};

    private static final Map<Integer, String[]> NAMED_KEYS = new LinkedHashMap<>();
    static {
        NAMED_KEYS.put((int) ' ', SPACE);
        NAMED_KEYS.put((int) '.', new String[]{"period", "dot", "ponto"});
        NAMED_KEYS.put((int) ',', new String[]{"comma", "virgula"});
        NAMED_KEYS.put((int) '-', new String[]{"hyphen", "dash", "hifen", "traco"});
        NAMED_KEYS.put((int) '_', new String[]{"underscore", "sublinhado"});
        NAMED_KEYS.put((int) '@', new String[]{"at sign", "arroba"});
        NAMED_KEYS.put((int) '\'', new String[]{"apostrophe", "apostrofo"});
        NAMED_KEYS.put((int) '&', new String[]{"ampersand", "e comercial"});
        NAMED_KEYS.put((int) ':', new String[]{"colon", "dois pontos"});
    }

    private final Screen screen;

    private TextTyper(Screen screen) {
        this.screen = screen;
    }

    /**
     * Validates and unifies the text: line breaks and tabs become one space, phone
     * keyboard typography (curly quotes, long dashes, ellipsis) becomes ASCII.
     */
    static String clean(String raw) throws Exception {
        if (raw == null) throw new Exception("type_text needs {text}");
        String text = Normalizer.normalize(raw, Normalizer.Form.NFC)
                .replaceAll("^[\\r\\n\\t]+|[\\r\\n\\t]+$", "")
                .replaceAll("[\\r\\n\\t]+", " ")
                .replace(' ', ' ')
                .replace('‘', '\'').replace('’', '\'')
                .replace('“', '"').replace('”', '"')
                .replace('–', '-').replace('—', '-')
                .replace("…", "...")
                .replaceAll("\\p{Cc}", "");
        if (text.trim().isEmpty()) throw new Exception("type_text: the text is empty or only spaces");
        if (text.codePointCount(0, text.length()) > MAX_LENGTH) {
            throw new Exception("type_text: text too long (max " + MAX_LENGTH + " characters)");
        }
        return text;
    }

    static Map<String, Object> type(Screen screen, String raw, boolean submit, boolean append)
            throws Exception {
        String text = clean(raw);
        return new TextTyper(screen).run(text, submit, append);
    }

    private Map<String, Object> run(String text, boolean submit, boolean append) throws Exception {
        Field focused = screen.focusedField();
        if (focused != null) {
            Map<String, Object> done = intoField(focused, text, submit, append);
            if (done != null) return done;
        }
        Keyboard keyboard = screen.keyboard();
        if (keyboard != null) return onKeyboard(keyboard, text, submit, append);
        boolean refused = focused != null;
        if (focused == null) {
            Field only = screen.onlyField();
            if (only != null) {
                only.activate();
                Map<String, Object> done = intoField(only, text, submit, append);
                if (done != null) return done;
                refused = true;
            }
        }
        throw new Exception("type_text: nothing was typed: "
                + (refused ? "the text field did not accept the text and there is"
                : "there is no text field and")
                + " no on-screen keyboard. Open the app's search or select the field first.");
    }

    // ---------- text field ----------

    /** Null when the field did not take the text at all, so another route may be tried. */
    private Map<String, Object> intoField(Field field, String text, boolean submit, boolean append)
            throws Exception {
        boolean password = field.password();
        String before = field.text();
        if (append && password && !before.isEmpty()) {
            throw new Exception("type_text: cannot append to a password field that already has text");
        }
        String value = append ? before + text : text;
        if (!field.set(value)) return null;
        screen.sleep(SETTLE_MS);
        boolean present = field.refresh();
        boolean verified = present && matches(field, value);
        boolean retried = false;
        if (present && !verified) {
            if (field.text().equals(before)) return null;
            retried = true;
            field.set(value);
            screen.sleep(SETTLE_MS);
            present = field.refresh();
            verified = present && matches(field, value);
        }
        Map<String, Object> data = result("setText", text, password);
        data.put("verified", verified);
        if (retried) data.put("retried", true);
        boolean mismatch = present && !verified;
        if (mismatch) {
            data.put("mismatch", true);
            if (!password) data.put("fieldText", field.text());
        }
        if (submit) {
            boolean submitted = !mismatch && field.submit();
            data.put("submitted", submitted);
            if (submitted) screen.sleep(SETTLE_MS);
        }
        return data;
    }

    /** Apps may change the case; a masked field can only be checked by length. */
    private static boolean matches(Field field, String value) {
        String actual = field.text();
        return field.password() ? actual.length() == value.length() : actual.equalsIgnoreCase(value);
    }

    // ---------- on-screen keyboard ----------

    /** What happened to each character in one typing pass. */
    private static final class Pass {
        final StringBuilder typed = new StringBuilder();
        final Set<String> normalized = new LinkedHashSet<>();
        final List<String> skipped = new ArrayList<>();
        boolean caseLost;
        boolean shiftUseless;
    }

    private Map<String, Object> onKeyboard(Keyboard keyboard, String text, boolean submit,
                                           boolean append) throws Exception {
        // Refuse before touching the old content if no character has a key.
        boolean any = false;
        for (int cp : text.codePoints().toArray()) {
            if (cp != ' ' && (findKey(keyboard.labels(), cp) != null
                    || findKey(keyboard.labels(), unaccented(cp)) != null)) {
                any = true;
                break;
            }
        }
        if (!any) {
            throw new Exception("type_text: nothing was typed: the on-screen keyboard has no key"
                    + " for any of these characters");
        }

        String app = screen.foregroundPackage();
        long deadline = screen.now() + KEYBOARD_BUDGET_MS;
        Field echo = screen.onlyField();
        boolean password = echo != null && echo.password();
        String cleared = append ? null : clear(echo);
        String base = echo != null && echo.refresh() ? echo.text() : null;

        Pass pass = typeAll(text, app, deadline);
        screen.sleep(SETTLE_MS);
        boolean verified = false;
        boolean mismatch = false;
        boolean retried = false;
        String actual = null;
        if (base != null && echo.refresh()) {
            actual = echo.text();
            String expected = (append ? base : "") + pass.typed;
            verified = sameText(password, actual, expected);
            // A field that did not move at all is not where the keyboard writes.
            if (!verified && !actual.equals(base)) {
                if (!append) {
                    retried = true;
                    clear(echo);
                    pass = typeAll(text, app, deadline);
                    screen.sleep(SETTLE_MS);
                    actual = echo.refresh() ? echo.text() : null;
                    verified = actual != null && sameText(password, actual, pass.typed.toString());
                }
                mismatch = !verified && actual != null;
            }
        }

        Map<String, Object> data = result("keyboard", pass.typed.toString(), password);
        data.put("verified", verified);
        if (cleared != null) data.put("cleared", cleared);
        if (retried) data.put("retried", true);
        if (mismatch) {
            data.put("mismatch", true);
            if (!password) data.put("fieldText", actual);
        }
        if (!pass.normalized.isEmpty()) {
            if (password) data.put("normalizedCount", pass.normalized.size());
            else data.put("normalized", new ArrayList<>(pass.normalized));
        }
        if (!pass.skipped.isEmpty()) {
            data.put("skippedCount", pass.skipped.size());
            if (!password) data.put("skipped", new ArrayList<>(new LinkedHashSet<>(pass.skipped)));
        }
        if (pass.caseLost) data.put("caseNotPreserved", true);
        if (submit) data.put("submitted", !mismatch && submitKeyboard(echo));
        return data;
    }

    private static boolean sameText(boolean password, String actual, String expected) {
        return password ? actual.length() == expected.length() : actual.equalsIgnoreCase(expected);
    }

    private boolean submitKeyboard(Field echo) throws Exception {
        Keyboard keyboard = screen.keyboard();
        String enter = keyboard == null ? null : namedKey(keyboard.labels(), ENTER);
        boolean submitted = enter != null ? keyboard.press(enter) : echo != null && echo.submit();
        if (submitted) screen.sleep(SETTLE_MS);
        return submitted;
    }

    /** Removes the old search text; returns how. */
    private String clear(Field echo) throws Exception {
        Keyboard keyboard = screen.keyboard();
        if (keyboard == null) return "none";
        boolean readable = echo != null && echo.refresh();
        if (readable && echo.text().isEmpty()) return "alreadyEmpty";
        String clearKey = namedKey(keyboard.labels(), CLEAR);
        if (clearKey != null && keyboard.press(clearKey)) {
            screen.sleep(SETTLE_MS);
            return "clearKey";
        }
        int presses = readable ? Math.min(MAX_LENGTH, echo.text().length()) : BLIND_BACKSPACES;
        for (int i = 0; i < presses; i++) {
            keyboard = screen.keyboard();
            String delete = keyboard == null ? null : namedKey(keyboard.labels(), DELETE);
            if (delete == null || !keyboard.press(delete)) return i == 0 ? "none" : "partial";
            screen.sleep(100);
        }
        screen.sleep(SETTLE_MS);
        return readable ? "backspace" : "blindBackspace";
    }

    private Pass typeAll(String text, String app, long deadline) throws Exception {
        Pass pass = new Pass();
        int[] chars = text.codePoints().toArray();
        for (int i = 0; i < chars.length; i++) {
            if (screen.now() > deadline) throw stopped(i, chars.length, "took too long");
            if (!screen.foregroundPackage().equals(app)) {
                throw stopped(i, chars.length, "another app came to the front");
            }
            Keyboard keyboard = screen.keyboard();
            if (keyboard == null) throw stopped(i, chars.length, "the keyboard disappeared");
            int cp = chars[i];
            int used = cp;
            String key = findKey(keyboard.labels(), cp);
            if (key == null && unaccented(cp) != cp) {
                used = unaccented(cp);
                key = findKey(keyboard.labels(), used);
                if (key != null) pass.normalized.add(string(cp) + "→" + string(used));
            }
            if (key == null) {
                pass.skipped.add(string(cp));
                continue;
            }
            boolean upper = Character.isUpperCase(used);
            boolean ok;
            if (upper && !key.equals(string(used)) && key.equals(string(Character.toLowerCase(used)))) {
                ok = pressUpper(keyboard, pass, used, key, i, chars.length);
            } else {
                ok = keyboard.press(key);
            }
            if (!ok) throw stopped(i, chars.length, "a key did not accept the click");
            // The keys may all be capitals; then the app decides the case.
            pass.typed.appendCodePoint(used);
            screen.sleep(KEY_DELAY_MS);
        }
        return pass;
    }

    /** Shift is only trusted when the key labels visibly turn into capitals. */
    private boolean pressUpper(Keyboard keyboard, Pass pass, int cp, String lowerKey,
                               int done, int total) throws Exception {
        String shift = pass.shiftUseless ? null : namedKey(keyboard.labels(), SHIFT);
        if (shift != null && keyboard.press(shift)) {
            screen.sleep(KEY_DELAY_MS);
            Keyboard shifted = screen.keyboard();
            if (shifted == null) throw stopped(done, total, "the keyboard disappeared");
            if (shifted.labels().contains(string(cp))) {
                boolean ok = shifted.press(string(cp));
                screen.sleep(KEY_DELAY_MS);
                releaseShift(shift, lowerKey);
                return ok;
            }
            // Nothing visibly changed: undo, and do not try again.
            shifted.press(shift);
            screen.sleep(KEY_DELAY_MS);
            pass.shiftUseless = true;
        }
        pass.caseLost = true;
        Keyboard current = screen.keyboard();
        return current != null && current.press(lowerKey);
    }

    /** Caps lock stays on after a letter; one-shot shift does not. */
    private void releaseShift(String shift, String lowerKey) throws Exception {
        Keyboard keyboard = screen.keyboard();
        if (keyboard != null && !keyboard.labels().contains(lowerKey)
                && keyboard.labels().contains(shift)) {
            keyboard.press(shift);
            screen.sleep(KEY_DELAY_MS);
        }
    }

    private static Exception stopped(int done, int total, String reason) {
        return new Exception("type_text stopped after " + done + " of " + total + " characters: "
                + reason + ". Check the screen before retrying.");
    }

    // ---------- keys ----------

    /** The label of the key that types this character (either case), or null. */
    static String findKey(Set<String> labels, int cp) {
        String exact = string(cp);
        if (labels.contains(exact)) return exact;
        String lower = string(Character.toLowerCase(cp));
        if (labels.contains(lower)) return lower;
        String upper = string(Character.toUpperCase(cp));
        if (labels.contains(upper)) return upper;
        String[] names = NAMED_KEYS.get(cp);
        return names == null ? null : namedKey(labels, names);
    }

    private static String namedKey(Set<String> labels, String[] names) {
        for (String name : names) {
            for (String label : labels) {
                if (fold(label).equals(name)) return label;
            }
        }
        return null;
    }

    private static String fold(String label) {
        return Normalizer.normalize(label, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).trim();
    }

    /** The character without its accent (ç to c, ã to a); itself when it has none. */
    static int unaccented(int cp) {
        String base = Normalizer.normalize(string(cp), Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return base.isEmpty() ? cp : base.codePointAt(0);
    }

    private static String string(int cp) {
        return new String(Character.toChars(cp));
    }

    private static Map<String, Object> result(String via, String typed, boolean password) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("via", via);
        if (!password) data.put("typed", typed);
        data.put("chars", typed.codePointCount(0, typed.length()));
        return data;
    }
}
