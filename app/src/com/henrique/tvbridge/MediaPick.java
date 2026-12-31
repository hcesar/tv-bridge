package com.henrique.tvbridge;

import java.util.Arrays;
import java.util.List;

/** Which media session a command goes to. */
final class MediaPick {
    private MediaPick() {}

    /**
     * Index into the sessions, or -1. With wanted packages only those count. Without,
     * the foreground app's sessions come first, then any. Within either, a playing
     * session beats the others.
     */
    static int choose(List<String> packages, List<Boolean> playing, String[] wanted,
                      String foreground) {
        if (wanted != null) return best(packages, playing, Arrays.asList(wanted));
        int front = foreground == null ? -1
                : best(packages, playing, Arrays.asList(foreground));
        return front >= 0 ? front : best(packages, playing, packages);
    }

    private static int best(List<String> packages, List<Boolean> playing, List<String> allowed) {
        int first = -1;
        for (int i = 0; i < packages.size(); i++) {
            if (!allowed.contains(packages.get(i))) continue;
            if (playing.get(i)) return i;
            if (first < 0) first = i;
        }
        return first;
    }
}
