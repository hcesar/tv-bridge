package com.henrique.tvbridge;

import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A keyboard the accessibility tree does not show (Prime Video): a grid of labels read from
 * a screenshot, and the D-pad moves that type on it. Pure planning, no Android classes, so
 * it is tested on the JVM.
 *
 * Movement model: a move goes to the adjacent cell and only if that cell exists, so holes
 * and short rows block it. With wrapX / wrapY, a move off the edge of a row / column enters
 * from the other side of the same row / column (the nearest existing key from that side).
 * Nothing is guessed: a key the grid cannot reach is an error.
 */
final class BlindKeyboard {
    static final int MAX_ROWS = 12;
    static final int MAX_COLS = 24;
    static final int MAX_LABEL = 16;
    static final int MAX_TEXT = 200;

    static final String SPACE = "space";
    static final String DELETE = "delete";
    static final String CLEAR = "clear";
    static final String ENTER = "enter";

    /** The plan's actions: the four directions and "ok". */
    static final String UP = "up", DOWN = "down", LEFT = "left", RIGHT = "right", OK = "ok";

    /** Labels per row, lowercase; null is a hole. Rows may differ in length. */
    final String[][] rows;
    final int cursorRow;
    final int cursorCol;
    final boolean wrapX;
    final boolean wrapY;

    private BlindKeyboard(String[][] rows, int cursorRow, int cursorCol, boolean wrapX,
            boolean wrapY) {
        this.rows = rows;
        this.cursorRow = cursorRow;
        this.cursorCol = cursorCol;
        this.wrapX = wrapX;
        this.wrapY = wrapY;
    }

    /** Where the cursor is. */
    static final class Pos {
        final int row;
        final int col;

        Pos(int row, int col) {
            this.row = row;
            this.col = col;
        }
    }

    /** The moves to one key, and where the cursor ends (on that key). */
    static final class Path {
        final List<String> moves;
        final int row;
        final int col;

        Path(List<String> moves, int row, int col) {
            this.moves = moves;
            this.row = row;
            this.col = col;
        }
    }

    /** Everything to press for a text: directions and "ok", in order. */
    static final class Plan {
        final List<String> actions;
        /** The normalized text that will be typed (without clear / enter). */
        final String typed;
        final int characters;
        /** Direction presses only. */
        final int moves;
        final int row;
        final int col;

        Plan(List<String> actions, String typed, int characters, int moves, int row, int col) {
            this.actions = actions;
            this.typed = typed;
            this.characters = characters;
            this.moves = moves;
            this.row = row;
            this.col = col;
        }
    }

    /**
     * Canonical form of a key label: trimmed, lowercase, and the usual names of the four
     * special keys folded into space / delete / clear / enter. Empty or null is a hole.
     */
    static String labelOf(String raw) {
        if (raw == null) return null;
        String label = raw.trim().toLowerCase(Locale.ROOT);
        if (label.isEmpty()) return null;
        switch (label) {
            case "space": case "spacebar": case "espaço": case "espaco": case "␣":
                return SPACE;
            case "delete": case "backspace": case "del": case "apagar": case "⌫":
                return DELETE;
            case "clear": case "limpar":
                return CLEAR;
            case "enter": case "return": case "search": case "go": case "submit":
            case "buscar": case "pesquisar": case "⏎": case "↵":
                return ENTER;
            default:
                return label;
        }
    }

    /**
     * Validates and builds a grid. Labels go through {@link #labelOf}; null or blank cells are
     * holes; trailing holes of a row are dropped.
     *
     * @throws IllegalArgumentException with a message for the agent
     */
    static BlindKeyboard create(List<? extends List<String>> rawRows, int cursorRow,
            int cursorCol, boolean wrapX, boolean wrapY) {
        if (rawRows == null || rawRows.isEmpty()) {
            throw new IllegalArgumentException("rows must be a non-empty list of rows of labels");
        }
        if (rawRows.size() > MAX_ROWS) {
            throw new IllegalArgumentException("too many rows: " + rawRows.size()
                    + " (max " + MAX_ROWS + ")");
        }
        String[][] rows = new String[rawRows.size()][];
        int keys = 0;
        for (int r = 0; r < rows.length; r++) {
            List<String> raw = rawRows.get(r);
            if (raw == null) throw new IllegalArgumentException("row " + r + " must be a list");
            if (raw.size() > MAX_COLS) {
                throw new IllegalArgumentException("row " + r + " has " + raw.size()
                        + " columns (max " + MAX_COLS + ")");
            }
            int width = 0;
            String[] row = new String[raw.size()];
            for (int c = 0; c < row.length; c++) {
                String label = labelOf(raw.get(c));
                if (label != null && label.length() > MAX_LABEL) {
                    throw new IllegalArgumentException("label too long at row " + r + " col " + c
                            + " (max " + MAX_LABEL + " characters)");
                }
                row[c] = label;
                if (label != null) {
                    width = c + 1;
                    keys++;
                }
            }
            rows[r] = Arrays.copyOf(row, width);
        }
        if (keys == 0) throw new IllegalArgumentException("the grid has no keys");
        BlindKeyboard keyboard = new BlindKeyboard(rows, cursorRow, cursorCol, wrapX, wrapY);
        keyboard.checkPos(cursorRow, cursorCol, "cursor");
        return keyboard;
    }

    /** Same grid and wrap, another starting cursor (the caller's override). */
    BlindKeyboard withCursor(int row, int col) {
        BlindKeyboard copy = new BlindKeyboard(rows, row, col, wrapX, wrapY);
        copy.checkPos(row, col, "cursor");
        return copy;
    }

    private boolean has(int row, int col) {
        return row >= 0 && row < rows.length && col >= 0 && col < rows[row].length
                && rows[row][col] != null;
    }

    private void checkPos(int row, int col, String what) {
        if (!has(row, col)) {
            throw new IllegalArgumentException(what + " (row " + row + ", col " + col
                    + ") is not on a key of the grid");
        }
    }

    /** Where a move leads from a cell, or null when blocked. */
    Pos next(int row, int col, String dir) {
        return step(row, col, dir);
    }

    private Pos step(int row, int col, String dir) {
        int dr = dir.equals(UP) ? -1 : dir.equals(DOWN) ? 1 : 0;
        int dc = dir.equals(LEFT) ? -1 : dir.equals(RIGHT) ? 1 : 0;
        int nr = row + dr, nc = col + dc;
        if (dc != 0 && (nc < 0 || nc >= rows[row].length) && wrapX) {
            // Off the edge of the row: nearest key from the other side.
            int from = nc < 0 ? rows[row].length - 1 : 0;
            int inc = nc < 0 ? -1 : 1;
            for (int c = from; c >= 0 && c < rows[row].length; c += inc) {
                if (rows[row][c] != null) return c == col ? null : new Pos(row, c);
            }
            return null;
        }
        if (dr != 0 && (nr < 0 || nr >= rows.length) && wrapY) {
            int from = nr < 0 ? rows.length - 1 : 0;
            int inc = nr < 0 ? -1 : 1;
            for (int r = from; r >= 0 && r < rows.length; r += inc) {
                if (has(r, col)) return r == row ? null : new Pos(r, col);
            }
            return null;
        }
        return has(nr, nc) ? new Pos(nr, nc) : null;
    }

    private static final String[] DIRS = {UP, DOWN, LEFT, RIGHT};

    /** Shortest moves from a cell to the nearest key with the label; null when unreachable. */
    private Path search(String label, int fromRow, int fromCol) {
        int width = 0;
        for (String[] row : rows) width = Math.max(width, row.length);
        int[][] prev = new int[rows.length][width];
        String[][] how = new String[rows.length][width];
        boolean[][] seen = new boolean[rows.length][width];
        ArrayDeque<int[]> queue = new ArrayDeque<>();
        queue.add(new int[]{fromRow, fromCol});
        seen[fromRow][fromCol] = true;
        while (!queue.isEmpty()) {
            int[] at = queue.poll();
            if (label.equals(rows[at[0]][at[1]])) {
                List<String> moves = new ArrayList<>();
                int r = at[0], c = at[1];
                while (r != fromRow || c != fromCol) {
                    moves.add(0, how[r][c]);
                    int p = prev[r][c];
                    r = p / width;
                    c = p % width;
                }
                return new Path(moves, at[0], at[1]);
            }
            for (String dir : DIRS) {
                Pos next = step(at[0], at[1], dir);
                if (next == null || seen[next.row][next.col]) continue;
                seen[next.row][next.col] = true;
                prev[next.row][next.col] = at[0] * width + at[1];
                how[next.row][next.col] = dir;
                queue.add(new int[]{next.row, next.col});
            }
        }
        return null;
    }

    boolean hasLabel(String label) {
        for (String[] row : rows) {
            for (String cell : row) if (label.equals(cell)) return true;
        }
        return false;
    }

    /** Shortest path from the given cell to the nearest key with the label. */
    Path pathTo(String label, int fromRow, int fromCol) {
        String wanted = labelOf(label);
        if (wanted == null) throw new IllegalArgumentException("empty key label");
        checkPos(fromRow, fromCol, "start");
        if (!hasLabel(wanted)) {
            throw new IllegalArgumentException("the keyboard has no '" + wanted + "' key");
        }
        Path path = search(wanted, fromRow, fromCol);
        if (path == null) {
            throw new IllegalArgumentException("no path from (row " + fromRow + ", col " + fromCol
                    + ") to '" + wanted + "'");
        }
        return path;
    }

    /** Lowercase, accents removed, in the labels a grid uses: a space is "space". */
    static List<String> normalize(String text) {
        String folded = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "");
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < folded.length(); ) {
            int cp = folded.codePointAt(i);
            i += Character.charCount(cp);
            labels.add(cp == ' ' ? SPACE : new String(Character.toChars(cp)));
        }
        return labels;
    }

    /**
     * Plans a whole text from the grid's own cursor; see {@link #plan(String, boolean,
     * boolean, int, int)}.
     */
    Plan plan(String text, boolean clear, boolean submit) {
        return plan(text, clear, submit, cursorRow, cursorCol);
    }

    /**
     * Everything to press to type the text, from the given cell: optionally "clear" first
     * and "enter" last. Checks every key before planning a single move, so a missing key
     * means an error and no plan, never a partial one.
     */
    Plan plan(String text, boolean clear, boolean submit, int fromRow, int fromCol) {
        if (text == null) throw new IllegalArgumentException("text must be a string");
        checkPos(fromRow, fromCol, "start");
        List<String> labels = normalize(text);
        if (labels.size() > MAX_TEXT) {
            throw new IllegalArgumentException("text too long: " + labels.size()
                    + " characters (max " + MAX_TEXT + ")");
        }
        if (labels.isEmpty() && !clear && !submit) {
            throw new IllegalArgumentException("text is empty");
        }
        Set<String> missing = new LinkedHashSet<>();
        for (String label : labels) if (!hasLabel(label)) missing.add(label);
        if (!missing.isEmpty()) {
            StringBuilder list = new StringBuilder();
            for (String label : missing) {
                if (list.length() > 0) list.append(", ");
                list.append('\'').append(label).append('\'');
            }
            throw new IllegalArgumentException("the keyboard has no key for: " + list
                    + ". Nothing was typed");
        }
        if (clear && !hasLabel(CLEAR)) {
            throw new IllegalArgumentException("the keyboard has no 'clear' key. Nothing was typed");
        }
        if (submit && !hasLabel(ENTER)) {
            throw new IllegalArgumentException("the keyboard has no 'enter' key. Nothing was typed");
        }
        List<String> actions = new ArrayList<>();
        int[] at = {fromRow, fromCol};
        int moves = 0;
        List<String> sequence = new ArrayList<>();
        if (clear) sequence.add(CLEAR);
        sequence.addAll(labels);
        if (submit) sequence.add(ENTER);
        for (String label : sequence) {
            Path path = pathTo(label, at[0], at[1]);
            actions.addAll(path.moves);
            actions.add(OK);
            moves += path.moves.size();
            at[0] = path.row;
            at[1] = path.col;
        }
        StringBuilder typed = new StringBuilder();
        for (String label : labels) typed.append(label.equals(SPACE) ? " " : label);
        return new Plan(actions, typed.toString(), labels.size(), moves, at[0], at[1]);
    }
}
