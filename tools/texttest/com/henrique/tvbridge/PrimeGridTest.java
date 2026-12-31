package com.henrique.tvbridge;

import java.util.List;

public class PrimeGridTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static PrimeGrid replay(String input, String start, String expected) {
        String[] rows = {"abcdef", "ghijkl", "mnopqr", "stuvwx", "yzáãçé", "123456", "7890 \b"};
        int index = String.join("", rows).indexOf(start);
        int r = index / 6, c = index % 6;
        PrimeGrid grid = new PrimeGrid(input, start);
        StringBuilder selected = new StringBuilder();
        for (String key : grid.keys) {
            switch (key) {
                case "up": r--; break;
                case "down": r++; break;
                case "left": c--; break;
                case "right": c++; break;
                case "ok": selected.append(rows[r].charAt(c)); break;
                default: throw new AssertionError(key);
            }
            check(r >= 0 && r < rows.length && c >= 0 && c < 6);
        }
        check(expected.contentEquals(selected));
        check(grid.row == r && grid.column == c);
        check(grid.finalKey().equals(String.valueOf(rows[r].charAt(c))));
        return grid;
    }

    public static void main(String[] args) {
        String query = "todo mundo odeia o chris";
        PrimeGrid grid = replay(query, "a", query);
        check(grid.keys.size() == 129 && grid.typed == query.length());
        check(replay("aa", "a", "aa").keys.equals(List.of("ok", "ok")));
        check(replay(" ", "a", " ").keys.size() == 11);
        check(replay("\b", " ", "\b").keys.equals(List.of("right", "ok")));
        check(replay("1234567890\b", "f", "1234567890\b").deletes == 1);
        grid = replay("ÁãÇéêÍõüa\u0301!?🎬", "a", "áãçéeiouá");
        check(grid.normalized.equals(List.of("Á→á", "Ç→ç", "ê→e", "Í→i", "õ→o", "ü→u")));
        check(grid.skipped.equals(List.of("!", "?", "🎬")));
        check(replay("!!", "z", "").keys.isEmpty());
        System.out.println("PrimeGrid tests passed");
    }
}
