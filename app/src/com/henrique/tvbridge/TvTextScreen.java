package com.henrique.tvbridge;

import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The accessibility tree as {@link TextTyper} sees it. */
final class TvTextScreen implements TextTyper.Screen {
    /** Fewer distinct letters than this is not a keyboard (badges, a PIN pad, A-Z filters). */
    private static final int MIN_LETTERS = 20;

    private final TvAccessibilityService svc;

    TvTextScreen(TvAccessibilityService svc) {
        this.svc = svc;
    }

    /** Key events through this TV's own network debugging, if the person paired it. */
    @Override
    public TextTyper.Keys keys() throws TextTyper.KeyFailure {
        AdbClient.Keys adb = AdbFix.openKeys(svc);
        return new TextTyper.Keys() {
            @Override
            public void press(boolean shift, int... codes) throws TextTyper.KeyFailure {
                Abort.check();
                int[] own = java.util.Arrays.copyOf(codes, codes.length + (shift ? 1 : 0));
                if (shift) own[codes.length] = 59; // SHIFT_LEFT
                try (Abort.AutoCloseableKey injecting = Abort.ownKeys(own)) {
                    adb.press(shift, codes);
                } catch (AdbClient.AdbException e) {
                    throw new TextTyper.KeyFailure(e.getMessage(), e.notRun);
                }
            }

            @Override
            public void close() {
                adb.close();
            }
        };
    }

    @Override
    public TextTyper.Editor editor() throws Exception {
        // ImeEditor uses Android 13 classes: it must not be touched below that.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            throw new Exception("needs Android 13 or newer");
        }
        return ImeEditor.open(svc);
    }

    @Override
    public String foregroundPackage() {
        return svc.foregroundPackage();
    }

    @Override
    public void sleep(long ms) throws InterruptedException {
        Abort.sleep(ms);
    }

    @Override
    public long now() {
        return SystemClock.uptimeMillis();
    }

    @Override
    public TextTyper.Field focusedField() {
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        AccessibilityNodeInfo field = root == null ? null : svc.focusedEditable(root);
        return field == null ? null : new NodeField(field);
    }

    @Override
    public TextTyper.Field onlyField() {
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return null;
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        svc.collectPublic(root, all);
        AccessibilityNodeInfo field = null;
        for (AccessibilityNodeInfo node : all) {
            if (!node.isEditable() || !node.isVisibleToUser()) continue;
            if (field != null) return null;
            field = node;
        }
        return field == null ? null : new NodeField(field);
    }

    private final class NodeField implements TextTyper.Field {
        private final AccessibilityNodeInfo node;

        NodeField(AccessibilityNodeInfo node) {
            this.node = node;
        }

        @Override
        public boolean password() {
            return node.isPassword();
        }

        @Override
        public String text() {
            CharSequence text = node.getText();
            return text == null || node.isShowingHintText() ? "" : text.toString();
        }

        @Override
        public boolean set(String value) {
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        }

        @Override
        public boolean refresh() {
            return node.refresh();
        }

        @Override
        public boolean submit() {
            return node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        }

        @Override
        public void activate() {
            svc.clickNodePublic(node);
        }
    }

    // ---------- keyboard ----------

    /** A node that may be a key, with the place of the thing that would be clicked. */
    private static final class Candidate {
        final AccessibilityNodeInfo node;
        final Rect bounds;

        Candidate(AccessibilityNodeInfo node, Rect bounds) {
            this.node = node;
            this.bounds = bounds;
        }
    }

    private static String label(CharSequence raw) {
        if (raw == null) return "";
        String label = Normalizer.normalize(raw, Normalizer.Form.NFC).trim();
        return label.length() > 24 ? "" : label;
    }

    /** Looks in every window: a system keyboard is not part of the app's window. */
    @Override
    public TextTyper.Keyboard keyboard() {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        AccessibilityNodeInfo active = svc.getRootInActiveWindow();
        if (active != null) roots.add(active);
        for (AccessibilityWindowInfo w : svc.windowsPublic()) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root != null && !root.equals(active)) roots.add(root);
        }
        for (AccessibilityNodeInfo root : roots) {
            TextTyper.Keyboard keyboard = keyboardIn(root);
            if (keyboard != null) return keyboard;
        }
        return null;
    }

    private TextTyper.Keyboard keyboardIn(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        svc.collectPublic(root, all);
        Map<String, List<Candidate>> found = new LinkedHashMap<>();
        List<Candidate> letters = new ArrayList<>();
        java.util.Set<Character> distinct = new java.util.HashSet<>();
        for (AccessibilityNodeInfo node : all) {
            if (node.isEditable() || !node.isVisibleToUser()) continue;
            // What would be clicked: the node or a close ancestor; else the node (tapped).
            AccessibilityNodeInfo target = node;
            for (int level = 0; target != null && level < 3
                    && !target.isClickable() && !target.isFocusable(); level++) {
                target = target.getParent();
            }
            boolean actionable = target != null && (target.isClickable() || target.isFocusable());
            Rect bounds = new Rect();
            (actionable ? target : node).getBoundsInScreen(bounds);
            Candidate candidate = new Candidate(node, bounds);
            String text = label(node.getText());
            String desc = label(node.getContentDescription());
            // "a" described as "A" is one key, not a lowercase and a capital one.
            if (desc.equalsIgnoreCase(text)) desc = "";
            for (String label : new String[]{text, desc}) {
                if (label.isEmpty()) continue;
                found.computeIfAbsent(label, k -> new ArrayList<>()).add(candidate);
                if (label.matches("[A-Za-z]")) {
                    distinct.add(Character.toLowerCase(label.charAt(0)));
                    letters.add(candidate);
                }
            }
        }
        if (distinct.size() < MIN_LETTERS) return null;

        // Where the keyboard is: the median letter. Same-labelled nodes elsewhere lose.
        List<Integer> xs = new ArrayList<>();
        List<Integer> ys = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        for (Candidate c : letters) {
            xs.add(c.bounds.centerX());
            ys.add(c.bounds.centerY());
            heights.add(c.bounds.height());
        }
        Collections.sort(xs);
        Collections.sort(ys);
        Collections.sort(heights);
        final int x = xs.get(xs.size() / 2);
        final int y = ys.get(ys.size() / 2);
        int height = heights.get(heights.size() / 2);
        // How far keys may be: most letters, plus a few rows for space, delete and enter.
        Collections.sort(xs, (a, b) -> Integer.compare(Math.abs(a - x), Math.abs(b - x)));
        Collections.sort(ys, (a, b) -> Integer.compare(Math.abs(a - y), Math.abs(b - y)));
        int reachX = Math.abs(xs.get(xs.size() * 9 / 10) - x) + height * 4;
        int reachY = Math.abs(ys.get(ys.size() * 9 / 10) - y) + height * 4;

        Map<String, AccessibilityNodeInfo> keys = new LinkedHashMap<>();
        for (Map.Entry<String, List<Candidate>> entry : found.entrySet()) {
            long best = Long.MAX_VALUE;
            for (Candidate c : entry.getValue()) {
                // A key is not much taller than a letter key (a poster or a card is).
                if (c.bounds.height() > height * 5 / 2) continue;
                long dx = c.bounds.centerX() - x;
                long dy = c.bounds.centerY() - y;
                if (Math.abs(dx) > reachX || Math.abs(dy) > reachY) continue;
                if (dx * dx + dy * dy < best) {
                    best = dx * dx + dy * dy;
                    keys.put(entry.getKey(), c.node);
                }
            }
        }
        return new TextTyper.Keyboard() {
            @Override
            public Set<String> labels() {
                return keys.keySet();
            }

            @Override
            public boolean press(String label) {
                AccessibilityNodeInfo node = keys.get(label);
                return node != null && svc.clickNodePublic(node);
            }
        };
    }
}
