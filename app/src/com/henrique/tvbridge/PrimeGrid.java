package com.henrique.tvbridge;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

/** Predicted Prime search focus. No wrap, OK leaves focus on the selected cell. */
final class PrimeGrid {
    private static final int WIDTH = 6;
    // Provisional: space and delete occupy the last two cells. Never target Clear.
    private static final String CELLS = "abcdef" + "ghijkl" + "mnopqr" + "stuvwx"
            + "yzáãçé" + "123456" + "7890 \b";

    final List<String> keys = new ArrayList<>();
    final List<String> normalized = new ArrayList<>();
    final List<String> skipped = new ArrayList<>();
    int row, column, typed, deletes;

    PrimeGrid(String text, String start) {
        if (text == null || text.isEmpty() || text.codePointCount(0, text.length()) > TextTyper.MAX_LENGTH)
            throw new IllegalArgumentException("type_prime_grid needs text (1–" + TextTyper.MAX_LENGTH + " characters)");
        int origin = CELLS.indexOf(start);
        if (start.length() != 1 || origin < 0)
            throw new IllegalArgumentException("start must be a single Prime grid key");
        row = origin / WIDTH;
        column = origin % WIDTH;

        String input = Normalizer.normalize(text, Normalizer.Form.NFC);
        for (int i = 0; i < input.length();) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            String original = new String(Character.toChars(cp));
            int lower = Character.toLowerCase(cp);
            int target = CELLS.indexOf(lower);
            if (target < 0) {
                String parts = Normalizer.normalize(original, Normalizer.Form.NFD);
                if (parts.matches("[a-zA-Z]\\p{M}+"))
                    target = CELLS.indexOf(Character.toLowerCase(parts.charAt(0)));
            }
            if (target < 0) {
                skipped.add(original);
                continue;
            }
            char used = CELLS.charAt(target);
            if (cp != used) normalized.add(original + "→" + used);
            int r = target / WIDTH, c = target % WIDTH;
            // Minimize horizontal travel on the uncertain bottom row.
            if (row > r) move("up", row - r);
            move(column < c ? "right" : "left", Math.abs(column - c));
            if (row < r) move("down", r - row);
            keys.add("ok");
            row = r;
            column = c;
            if (used == '\b') deletes++;
            else typed++;
        }
    }

    private void move(String direction, int count) {
        for (int i = 0; i < count; i++) keys.add(direction);
    }

    String finalKey() {
        return String.valueOf(CELLS.charAt(row * WIDTH + column));
    }
}
