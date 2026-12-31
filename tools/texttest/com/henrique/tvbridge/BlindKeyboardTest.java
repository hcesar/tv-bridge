package com.henrique.tvbridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Host tests for BlindKeyboard: shortest path, holes, wrap, special keys and planning. */
public class BlindKeyboardTest {
    private static int checks;

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    static List<List<String>> grid(String... rows) {
        List<List<String>> list = new ArrayList<>();
        for (String row : rows) {
            List<String> cells = new ArrayList<>();
            for (String cell : row.split(" ", -1)) cells.add(cell.equals("_") ? null : cell);
            list.add(cells);
        }
        return list;
    }

    /** An example QWERTY with the specials on the bottom row (not any real app's). */
    static BlindKeyboard qwerty(boolean wrapX, boolean wrapY) {
        return BlindKeyboard.create(grid(
                "q w e r t y u i o p",
                "a s d f g h j k l delete",
                "z x c v b n m clear _ _",
                "space space space enter"), 0, 0, wrapX, wrapY);
    }

    static void fails(Runnable action, String part, String what) {
        try {
            action.run();
        } catch (IllegalArgumentException e) {
            check(e.getMessage().contains(part), what + ": " + e.getMessage());
            return;
        }
        throw new AssertionError(what + ": no error");
    }

    static String join(List<String> list) {
        return String.join(",", list);
    }

    public static void main(String[] args) {
        BlindKeyboard k = qwerty(false, false);

        // Shortest path, and the end position.
        BlindKeyboard.Path p = k.pathTo("e", 0, 0);
        check(join(p.moves).equals("right,right") && p.row == 0 && p.col == 2, "path e");
        p = k.pathTo("z", 0, 0);
        check(p.moves.size() == 2 && p.row == 2 && p.col == 0, "path z");
        check(k.pathTo("q", 0, 0).moves.isEmpty(), "already there");
        p = k.pathTo("m", 0, 0);
        check(p.moves.size() == 8 && p.row == 2 && p.col == 6, "path m is Manhattan");

        // Holes block moves: the hole under 'delete' column 9 on row 2.
        p = k.pathTo("clear", 1, 9);
        check(p.moves.size() == 3 && p.row == 2 && p.col == 7, "around the hole");
        check(!join(k.pathTo("delete", 2, 7).moves).isEmpty(), "reaches delete past the hole");
        check(k.pathTo("delete", 2, 7).moves.size() == 3, "delete from clear");

        // Irregular rows: short row blocks down; unreachable key is an error.
        BlindKeyboard irregular = BlindKeyboard.create(grid("a b c", "d", "e f g h"), 0, 0,
                false, false);
        p = irregular.pathTo("g", 0, 0);
        check(p.moves.size() == 4 && p.row == 2 && p.col == 2, "irregular path");
        BlindKeyboard island = BlindKeyboard.create(grid("a _ b"), 0, 0, false, false);
        fails(() -> island.pathTo("b", 0, 0), "no path", "unreachable");
        fails(() -> k.pathTo("9", 0, 0), "no '9' key", "missing label");
        fails(() -> k.pathTo("a", 2, 9), "not on a key", "start on a hole");

        // Duplicate label: nearest occurrence.
        p = k.pathTo("space", 3, 2);
        check(p.moves.isEmpty() && p.col == 2, "duplicate nearest, here");
        p = k.pathTo("space", 2, 0);
        check(join(p.moves).equals("down") && p.row == 3 && p.col == 0, "duplicate nearest");
        p = k.pathTo("space", 1, 7);
        check(p.row == 3 && p.col == 2 && p.moves.size() == 7, "duplicate: " + join(p.moves));

        // Wrap on X: from the first column, left goes to the last key of the row.
        BlindKeyboard wx = qwerty(true, false);
        p = wx.pathTo("p", 0, 0);
        check(join(p.moves).equals("left"), "wrapX left");
        p = wx.pathTo("q", 0, 9);
        check(join(p.moves).equals("right"), "wrapX right");
        // Short row: right at the end of the row goes to its first key.
        BlindKeyboard shortRow = BlindKeyboard.create(grid("a b c d", "e f"), 0, 0, true, false);
        p = shortRow.pathTo("a", 0, 3);
        check(join(p.moves).equals("right"), "wrapX right");
        p = shortRow.pathTo("d", 0, 0);
        check(join(p.moves).equals("left"), "wrapX left");
        check(k.pathTo("p", 0, 0).moves.size() == 9, "no wrap by default");
        // Wrap on Y: up from the top row enters the bottom of the same column.
        BlindKeyboard wy = qwerty(false, true);
        p = wy.pathTo("space", 0, 1);
        check(join(p.moves).equals("up"), "wrapY up");
        // Column 8 has a hole on rows 2: wrap lands on the nearest existing key.
        p = wy.pathTo("o", 3, 3);
        check(p.row == 0 && p.col == 8, "wrapY target");
        p = wy.pathTo("l", 0, 8);
        check(join(p.moves).equals("up"), "wrapY up lands on the nearest key of the column");
        BlindKeyboard lone = BlindKeyboard.create(grid("a"), 0, 0, true, true);
        fails(() -> lone.pathTo("b", 0, 0), "no '", "single key wrap");
        check(lone.pathTo("a", 0, 0).moves.isEmpty(), "single key");

        // Special keys, case and accents.
        BlindKeyboard.Plan plan = k.plan("Ação", false, false, 0, 0);
        check(plan.typed.equals("acao") && plan.characters == 4, "accents and case: " + plan.typed);
        plan = k.plan("a b", false, false, 0, 0);
        check(plan.typed.equals("a b") && plan.characters == 3, "space typed as space");
        check(plan.actions.get(plan.actions.size() - 1).equals("ok"), "ends with ok");
        plan = k.plan("a", true, true, 0, 0);
        check(plan.typed.equals("a") && plan.characters == 1, "typed excludes clear and enter");
        long oks = plan.actions.stream().filter(a -> a.equals("ok")).count();
        check(oks == 3, "clear, a, enter");
        check(plan.row == 3 && plan.col == 3, "ends on enter");
        BlindKeyboard noEnter = BlindKeyboard.create(grid("a b"), 0, 0, false, false);
        fails(() -> noEnter.plan("a", false, true), "no 'enter' key", "missing enter");
        fails(() -> noEnter.plan("a", true, false), "no 'clear' key", "missing clear");
        plan = k.plan("", true, false, 0, 0);
        check(plan.characters == 0 && plan.actions.get(plan.actions.size() - 1).equals("ok"),
                "clear only");
        fails(() -> k.plan("", false, false), "empty", "empty text");
        check(BlindKeyboard.labelOf("Backspace").equals("delete")
                && BlindKeyboard.labelOf(" Espaço ").equals("space")
                && BlindKeyboard.labelOf("Search").equals("enter")
                && BlindKeyboard.labelOf("Limpar").equals("clear")
                && BlindKeyboard.labelOf("  ") == null && BlindKeyboard.labelOf("Q").equals("q"),
                "label aliases");

        // Missing keys: one error listing them all, no partial plan.
        BlindKeyboard small = BlindKeyboard.create(grid("a b c"), 0, 0, false, false);
        fails(() -> small.plan("abxyz!", false, false), "'x', 'y', 'z', '!'", "missing keys listed");
        fails(() -> small.plan("abxyz", false, false), "Nothing was typed", "nothing typed");
        fails(() -> small.plan("aaaa b", false, false), "'space'", "space missing");

        // Final cursor after a phrase.
        BlindKeyboard.Plan phrase = k.plan("todo mundo", false, false, 0, 0);
        check(phrase.typed.equals("todo mundo") && phrase.characters == 10, "phrase typed");
        check(phrase.row == 0 && phrase.col == 8 && phrase.actions.size() == phrase.moves + 10,
                "phrase final cursor " + phrase.row + "," + phrase.col);
        // Replaying the actions on the grid lands where the plan says.
        int row = 0, col = 0;
        for (String a : phrase.actions) {
            if (a.equals("up")) row--;
            else if (a.equals("down")) row++;
            else if (a.equals("left")) col--;
            else if (a.equals("right")) col++;
            check(k.pathTo(k.rows[row][col], row, col).moves.isEmpty(), "stays on keys");
        }
        check(row == phrase.row && col == phrase.col, "replay matches");
        // Same-key repeats cost no moves.
        plan = k.plan("oo", false, false, 0, 0);
        check(plan.moves == 8 && plan.actions.size() == 10, "double letter");
        // Start override.
        plan = k.plan("a", false, false, 1, 0);
        check(plan.moves == 0 && plan.actions.size() == 1, "from override");

        // Invalid cursor and grid.
        fails(() -> BlindKeyboard.create(grid("a b"), 0, 5, false, false), "cursor", "cursor col");
        fails(() -> BlindKeyboard.create(grid("a _ b"), 0, 1, false, false), "cursor", "cursor hole");
        fails(() -> BlindKeyboard.create(grid("a"), -1, 0, false, false), "cursor", "cursor neg");
        fails(() -> k.withCursor(9, 0), "cursor", "override");
        check(k.withCursor(1, 1).cursorCol == 1, "override ok");
        fails(() -> BlindKeyboard.create(grid("_ _"), 0, 0, false, false), "no keys", "no keys");
        fails(() -> BlindKeyboard.create(new ArrayList<>(), 0, 0, false, false), "rows", "empty");
        fails(() -> BlindKeyboard.create(null, 0, 0, false, false), "rows", "null");
        List<List<String>> tall = new ArrayList<>();
        for (int i = 0; i < 13; i++) tall.add(Arrays.asList("a"));
        fails(() -> BlindKeyboard.create(tall, 0, 0, false, false), "too many rows", "13 rows");
        List<String> wide = new ArrayList<>();
        for (int i = 0; i < 25; i++) wide.add("a");
        fails(() -> BlindKeyboard.create(Arrays.asList(wide), 0, 0, false, false), "columns", "25");
        fails(() -> BlindKeyboard.create(grid("abcdefghijklmnopq"), 0, 0, false, false),
                "label too long", "long label");
        List<String> padded = Arrays.asList("a", null, "", "  ");
        BlindKeyboard trimmed = BlindKeyboard.create(Arrays.asList(padded), 0, 0, false, false);
        check(trimmed.rows[0].length == 1, "trailing holes trimmed");
        List<String> longText = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 201; i++) sb.append('a');
        fails(() -> k.plan(sb.toString(), false, false), "too long", "text cap");

        System.out.println("BlindKeyboardTest: " + checks + " checks passed");
    }
}
