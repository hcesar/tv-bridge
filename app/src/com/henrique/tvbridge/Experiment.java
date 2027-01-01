package com.henrique.tvbridge;

import android.accessibilityservice.AccessibilityService.GestureResultCallback;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.GestureDescription.StrokeDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static android.accessibilityservice.AccessibilityService.*;
import static android.view.accessibility.AccessibilityNodeInfo.*;

/** One diagnostic operation, without navigation fallbacks or retries. */
final class Experiment {
    private Experiment() {}

    static void run(TvAccessibilityService svc, JSONObject cmd, JSONObject data) throws Exception {
        boolean capture = flag(cmd, "screenshot");
        switch (cmd.optString("op")) {
            case "global_action" -> global(svc, cmd, data);
            case "perform_action" -> perform(svc, cmd, data);
            case "gesture" -> gesture(svc, cmd, data);
            default -> throw new IllegalArgumentException("op must be gesture, perform_action or global_action");
        }
        Abort.check();
        if (capture) data.put("screenshot", svc.screenshotJpeg(cmd));
    }

    private static boolean flag(JSONObject cmd, String key) {
        if (!cmd.has(key)) return false;
        if (cmd.opt(key) instanceof Boolean value) return value;
        throw new IllegalArgumentException(key + " must be a boolean");
    }

    static int integer(Object value, String name, int min, int max) {
        if (value instanceof Number n && n.doubleValue() == n.intValue()
                && n.intValue() >= min && n.intValue() <= max) return n.intValue();
        throw new IllegalArgumentException(name + " must be an integer from " + min + " to " + max);
    }

    static int globalCode(String name) {
        return switch (name) {
            case "BACK" -> GLOBAL_ACTION_BACK;
            case "HOME" -> GLOBAL_ACTION_HOME;
            case "RECENTS" -> GLOBAL_ACTION_RECENTS;
            case "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS;
            case "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS;
            case "POWER_DIALOG" -> GLOBAL_ACTION_POWER_DIALOG;
            case "TOGGLE_SPLIT_SCREEN" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN;
            case "LOCK_SCREEN" -> GLOBAL_ACTION_LOCK_SCREEN;
            case "TAKE_SCREENSHOT" -> GLOBAL_ACTION_TAKE_SCREENSHOT;
            case "DPAD_UP" -> GLOBAL_ACTION_DPAD_UP;
            case "DPAD_DOWN" -> GLOBAL_ACTION_DPAD_DOWN;
            case "DPAD_LEFT" -> GLOBAL_ACTION_DPAD_LEFT;
            case "DPAD_RIGHT" -> GLOBAL_ACTION_DPAD_RIGHT;
            case "DPAD_CENTER" -> GLOBAL_ACTION_DPAD_CENTER;
            case "DISMISS_NOTIFICATION_SHADE" -> GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE;
            default -> throw new IllegalArgumentException("Unsupported global action name");
        };
    }

    private static void global(TvAccessibilityService svc, JSONObject cmd, JSONObject data) throws Exception {
        String name = cmd.optString("action");
        int code = globalCode(name);
        data.put("action", name).put("code", code);
        if (code == GLOBAL_ACTION_DPAD_CENTER) CommandExecutor.refusePurchase(svc, svc.focusedNode());
        int[] keys = switch (code) {
            case GLOBAL_ACTION_BACK -> new int[]{KeyEvent.KEYCODE_BACK};
            case GLOBAL_ACTION_HOME -> new int[]{KeyEvent.KEYCODE_HOME};
            case GLOBAL_ACTION_RECENTS -> new int[]{KeyEvent.KEYCODE_APP_SWITCH};
            case GLOBAL_ACTION_DPAD_UP, GLOBAL_ACTION_DPAD_DOWN, GLOBAL_ACTION_DPAD_LEFT,
                    GLOBAL_ACTION_DPAD_RIGHT, GLOBAL_ACTION_DPAD_CENTER -> new int[]{code + 3};
            default -> new int[0];
        };
        Abort.check();
        try (Abort.AutoCloseableKey own = Abort.ownKeys(keys)) {
            data.put("performed", svc.performGlobalAction(code));
        }
    }

    static int nodeCode(String name) {
        return switch (name) {
            case "CLICK" -> ACTION_CLICK;
            case "LONG_CLICK" -> ACTION_LONG_CLICK;
            case "FOCUS" -> ACTION_FOCUS;
            case "ACCESSIBILITY_FOCUS" -> ACTION_ACCESSIBILITY_FOCUS;
            case "CLEAR_ACCESSIBILITY_FOCUS" -> ACTION_CLEAR_ACCESSIBILITY_FOCUS;
            case "SCROLL_FORWARD" -> ACTION_SCROLL_FORWARD;
            case "SCROLL_BACKWARD" -> ACTION_SCROLL_BACKWARD;
            case "NEXT_AT_MOVEMENT_GRANULARITY" -> ACTION_NEXT_AT_MOVEMENT_GRANULARITY;
            case "PREVIOUS_AT_MOVEMENT_GRANULARITY" -> ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY;
            case "SET_SELECTION" -> ACTION_SET_SELECTION;
            case "EXPAND" -> ACTION_EXPAND;
            case "COLLAPSE" -> ACTION_COLLAPSE;
            case "DISMISS" -> ACTION_DISMISS;
            case "SELECT" -> ACTION_SELECT;
            case "CLEAR_SELECTION" -> ACTION_CLEAR_SELECTION;
            case "CLEAR_FOCUS" -> ACTION_CLEAR_FOCUS;
            case "NEXT_HTML_ELEMENT" -> ACTION_NEXT_HTML_ELEMENT;
            case "PREVIOUS_HTML_ELEMENT" -> ACTION_PREVIOUS_HTML_ELEMENT;
            default -> throw new IllegalArgumentException("Unsupported node action name");
        };
    }

    private static Bundle arguments(JSONObject cmd, int action, AccessibilityNodeInfo node) {
        Bundle args = new Bundle();
        switch (action) {
            case ACTION_SET_SELECTION -> {
                CharSequence text = node.getText();
                int length = text == null ? 0 : text.length();
                int start = integer(cmd.opt("selectionStart"), "selectionStart", 0, length);
                int end = integer(cmd.opt("selectionEnd"), "selectionEnd", start, length);
                args.putInt(ACTION_ARGUMENT_SELECTION_START_INT, start);
                args.putInt(ACTION_ARGUMENT_SELECTION_END_INT, end);
            }
            case ACTION_NEXT_AT_MOVEMENT_GRANULARITY, ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY -> {
                int unit = switch (cmd.optString("movementGranularity")) {
                    case "CHARACTER" -> MOVEMENT_GRANULARITY_CHARACTER;
                    case "WORD" -> MOVEMENT_GRANULARITY_WORD;
                    case "LINE" -> MOVEMENT_GRANULARITY_LINE;
                    case "PARAGRAPH" -> MOVEMENT_GRANULARITY_PARAGRAPH;
                    case "PAGE" -> MOVEMENT_GRANULARITY_PAGE;
                    default -> throw new IllegalArgumentException(
                            "movementGranularity must be CHARACTER, WORD, LINE, PARAGRAPH or PAGE");
                };
                args.putInt(ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT, unit);
            }
            case ACTION_NEXT_HTML_ELEMENT, ACTION_PREVIOUS_HTML_ELEMENT -> {
                String element = cmd.optString("htmlElement");
                if (!(cmd.opt("htmlElement") instanceof String) || !element.matches("[A-Za-z][A-Za-z0-9_]{0,31}"))
                    throw new IllegalArgumentException("htmlElement must be a short element name such as H1");
                args.putString(ACTION_ARGUMENT_HTML_ELEMENT_STRING, element);
            }
            default -> { return null; }
        }
        return args;
    }

    private static Rect rect(AccessibilityNodeInfo node) {
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        return b;
    }

    static JSONArray bounds(AccessibilityNodeInfo node) {
        Rect b = rect(node);
        return new JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom);
    }

    private static Rect requestedBounds(JSONArray array) throws Exception {
        if (array == null || array.length() != 4)
            throw new IllegalArgumentException("bounds must be [left, top, right, bottom]");
        int[] b = new int[4];
        for (int i = 0; i < 4; i++)
            b[i] = integer(array.get(i), "bounds", Integer.MIN_VALUE, Integer.MAX_VALUE);
        if (b[2] < b[0] || b[3] < b[1]) throw new IllegalArgumentException("Inverted bounds");
        return new Rect(b[0], b[1], b[2], b[3]);
    }

    private static void perform(TvAccessibilityService svc, JSONObject cmd, JSONObject data) throws Exception {
        String name = cmd.optString("action");
        int action = nodeCode(name);
        if ((cmd.has("index") ? 1 : 0) + (cmd.has("text") ? 1 : 0) + (cmd.has("bounds") ? 1 : 0) != 1)
            throw new IllegalArgumentException("Specify exactly one of index, text or bounds");
        int index = cmd.has("index") ? integer(cmd.opt("index"), "index", 0, 899) : -1;
        Rect box = cmd.has("bounds") ? requestedBounds(cmd.optJSONArray("bounds")) : null;
        String needle = cmd.opt("text") instanceof String s ? svc.normalizePublic(s.trim()) : "";
        if (cmd.has("text") && needle.isEmpty()) throw new IllegalArgumentException("text must be a nonblank string");

        JSONArray matches = new JSONArray();
        AccessibilityNodeInfo[] found = new AccessibilityNodeInfo[1];
        CommandExecutor.walk(svc.getRootInActiveWindow(), -1, 0, 900, 0, (node, i, parent, depth) -> {
            if (index >= 0 && index != i || box != null && !box.equals(rect(node))) return;
            if (!needle.isEmpty()) {
                String label = svc.nodeLabelNormPublic(node);
                if (node.isEditable() || !label.contains(needle)
                        || label.startsWith("menu for") || label.startsWith("menu de")) return;
            }
            matches.put(i);
            found[0] = node;
        });
        if (matches.length() == 0) throw new IllegalArgumentException("No matching read_screen node");
        if (matches.length() > 1) {
            data.put("candidates", matches);
            throw new IllegalArgumentException("Multiple matching nodes. Choose a read_screen index");
        }
        AccessibilityNodeInfo target = found[0];
        CommandExecutor.refusePurchase(svc, target);
        Bundle args = arguments(cmd, action, target);
        data.put("action", name).put("target", new JSONObject().put("i", matches.get(0))
                .put("label", CommandExecutor.labelWithoutFieldText(target)).put("bounds", bounds(target)));
        Abort.check();
        data.put("performed", target.performAction(action, args));
    }

    static float coordinate(Object value, int size, boolean normalized) {
        if (value instanceof Number n) {
            double v = n.doubleValue();
            if (size > 0 && v >= 0 && v <= (normalized ? 1 : size - 1))
                return (float) (normalized ? v * (size - 1) : v);
        }
        throw new IllegalArgumentException(normalized ? "Normalized coordinates must be numbers in 0..1"
                : "Pixel coordinates must be numbers inside the screen");
    }

    private static void gesture(TvAccessibilityService svc, JSONObject cmd, JSONObject data) throws Exception {
        boolean normalized = flag(cmd, "normalized");
        boolean chain = flag(cmd, "continueStroke");
        int duration = cmd.has("durationMs")
                ? integer(cmd.opt("durationMs"), "durationMs", 1, 10000) : 350;
        if (chain && duration < 2) throw new IllegalArgumentException("continueStroke requires at least 2 ms");
        JSONArray points = cmd.optJSONArray("points");
        if (points == null || points.length() < 1 || points.length() > 32)
            throw new IllegalArgumentException("points must contain 1 to 32 [x,y] pairs");
        DisplayMetrics dm = svc.getResources().getDisplayMetrics();
        Path path = new Path();
        float x = 0, y = 0;
        for (int i = 0; i < points.length(); i++) {
            if (!(points.get(i) instanceof JSONArray pair) || pair.length() != 2)
                throw new IllegalArgumentException("Each point must be an [x,y] pair");
            x = coordinate(pair.get(0), dm.widthPixels, normalized);
            y = coordinate(pair.get(1), dm.heightPixels, normalized);
            if (i == 0) {
                CommandExecutor.refusePurchase(svc, CommandExecutor.nodeAt(svc, Math.round(x), Math.round(y)));
                path.moveTo(x, y);
            } else path.lineTo(x, y);
        }
        // Build both parts before touching the screen. Only a stationary release
        // can follow the first stroke, even if the worker stops waiting.
        StrokeDescription first = new StrokeDescription(path, 0, chain ? duration - 1 : duration, chain);
        GestureDescription release = null;
        if (chain) {
            Path end = new Path();
            end.moveTo(x, y);
            release = new GestureDescription.Builder().addStroke(first.continueStroke(end, 0, 1, false)).build();
        }
        GestureDescription gesture = new GestureDescription.Builder().addStroke(first).build();
        Callback callback = new Callback(svc, release);
        Abort.check();
        boolean sent = svc.dispatchGesture(gesture, callback, null);
        data.put("dispatched", sent).put("completed", false).put("cancelled", false);
        if (!sent) return;
        long deadline = android.os.SystemClock.uptimeMillis() + duration + 2500;
        while (!callback.done.await(50, TimeUnit.MILLISECONDS)) {
            Abort.check();
            if (android.os.SystemClock.uptimeMillis() >= deadline) {
                data.put("timedOut", true);
                throw new Exception("Gesture callback timed out. Check the screen before retrying");
            }
        }
        data.put("cancelled", callback.cancelled).put("completed", callback.completed);
        if (chain) data.put("continuationDispatched", callback.continued);
        if (callback.failed) throw new Exception("Gesture continuation refused or unsupported by this device");
    }

    private static final class Callback extends GestureResultCallback {
        final CountDownLatch done = new CountDownLatch(1);
        final TvAccessibilityService svc;
        GestureDescription release;
        boolean cancelled, completed, continued, failed;

        Callback(TvAccessibilityService svc, GestureDescription release) {
            this.svc = svc;
            this.release = release;
        }

        @Override public void onCompleted(GestureDescription gesture) {
            if (release != null) {
                GestureDescription end = release;
                release = null;
                try {
                    continued = svc.dispatchGesture(end, this, null);
                    if (continued) return;
                } catch (RuntimeException ignored) {
                    // Report the refusal on the command thread, never retry a touch.
                }
                failed = true;
            } else completed = true;
            done.countDown();
        }

        @Override public void onCancelled(GestureDescription gesture) {
            cancelled = true;
            done.countDown();
        }
    }
}
