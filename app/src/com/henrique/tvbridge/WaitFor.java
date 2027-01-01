package com.henrique.tvbridge;

import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** One command. All groups share the same observations on each poll. */
final class WaitFor {
    private final TvAccessibilityService svc;
    private final Group required;
    private final List<Group> alternatives = new ArrayList<>();
    private final long timeout, interval;
    private boolean needsMedia;
    private JSONArray sessions;
    private boolean needsFrame, needsTree, needsLabels;
    private byte[] initial, previous;
    private boolean changed, stable;
    private String failure, pkg, focus, normalizedFocus;
    private int count, polls;
    private final List<String> labels = new ArrayList<>();

    // Strip the internal flags added by the step runner before WaitFor parses a step.
    static JSONObject conditions(JSONObject step) throws Exception {
        JSONObject out = new JSONObject();
        for (Iterator<String> it = step.keys(); it.hasNext();) {
            String key = it.next();
            if (!Arrays.asList("expect", "retry", "onFail", "_inShortcut", "_hideFocusedLabel").contains(key))
                out.put(key, step.get(key));
        }
        return out;
    }

    static boolean isPlaying(JSONArray sessions, String[] wanted) {
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.optJSONObject(i);
            if ("playing".equals(session.optString("state"))
                    && Arrays.asList(wanted).contains(session.optString("package"))) return true;
        }
        return false;
    }

    WaitFor(TvAccessibilityService svc, JSONObject cmd) throws Exception {
        this.svc = svc;
        timeout = duration(cmd, "timeoutMs", 15000, 1000, 120000);
        required = new Group(cmd, true);
        if (cmd.has("any")) {
            JSONArray any = cmd.optJSONArray("any");
            if (any == null || any.length() == 0)
                throw invalid("any must be a non-empty array of condition groups");
            for (int i = 0; i < any.length(); i++) {
                JSONObject item = any.optJSONObject(i);
                if (item == null) throw invalid("any[" + i + "] must be an object");
                alternatives.add(new Group(item, false));
            }
        }
        if (required.description.isEmpty() && alternatives.isEmpty())
            throw invalid("at least one condition is required");
        interval = duration(cmd, "pollMs", 400, needsFrame ? 800 : 100, 5000);
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException("wait_for: " + message);
    }

    private static long integer(Object value, String key) {
        if (!(value instanceof Number) || ((Number) value).doubleValue() % 1 != 0)
            throw invalid(key + " must be an integer");
        return ((Number) value).longValue();
    }

    private static long duration(JSONObject cmd, String key, long fallback, long min, long max) {
        long value = cmd.has(key) ? integer(cmd.opt(key), key) : fallback;
        return Math.min(max, Math.max(min, value));
    }

    private final class Group {
        String text, absent, focused;
        String[] packages, playing;
        long minimum;
        boolean change, stability;
        final String description;
        final List<String> names = new ArrayList<>();

        Group(JSONObject obj, boolean top) throws Exception {
            List<String> parts = new ArrayList<>();
            for (Iterator<String> keys = obj.keys(); keys.hasNext();) {
                String key = keys.next();
                Object value = obj.get(key);
                switch (key) {
                    case "cmd": case "id": case "timeoutMs": case "pollMs": case "any":
                        if (top) continue;
                        throw invalid(key + " is only allowed at the top level");
                    case "text": case "textAbsent": case "focused": case "package": case "mediaPlaying":
                        if (!(value instanceof String) || Gate.normalize((String) value).isEmpty())
                            throw invalid(key + " must be a non-empty string");
                        String raw = ((String) value).trim();
                        String needle = TvAccessibilityService.normalizeText(raw);
                        if (key.equals("mediaPlaying")) {
                            needsMedia = true;
                            playing = CommandExecutor.APPS.get(raw.toLowerCase(Locale.ROOT));
                            if (playing == null) playing = new String[]{raw};
                        } else if (key.equals("package")) {
                            packages = CommandExecutor.APPS.get(raw.toLowerCase(Locale.ROOT));
                            if (packages == null) packages = new String[]{raw};
                        } else if (key.equals("focused")) focused = needle;
                        else if (key.equals("text")) text = needle;
                        else absent = needle;
                        break;
                    case "minNodes":
                        minimum = integer(value, key);
                        if (minimum < 1) throw invalid("minNodes must be positive");
                        break;
                    case "screenChanged": case "screenStable":
                        if (!Boolean.TRUE.equals(value)) throw invalid(key + " must be true");
                        if (key.equals("screenChanged")) change = true;
                        else stability = true;
                        break;
                    default: throw invalid("unknown condition " + key);
                }
                names.add(key);
                parts.add(key + " " + (value instanceof String ? JSONObject.quote((String) value) : value));
            }
            if (!top && parts.isEmpty()) throw invalid("empty condition group in any");
            description = String.join(" AND ", parts);
            needsFrame |= change || stability;
            needsLabels |= text != null || absent != null;
            needsTree |= needsLabels || minimum > 0 || focused != null;
        }

        boolean matches() {
            if (change && !changed || stability && !stable || count < minimum) return false;
            if (packages != null && !Arrays.asList(packages).contains(pkg)) return false;
            if (playing != null && !isPlaying(sessions, playing)) return false;
            if (focused != null && !normalizedFocus.contains(focused)) return false;
            boolean found = text == null;
            for (String label : labels) {
                if (absent != null && label.contains(absent)) return false;
                if (!found && label.contains(text)) found = true;
            }
            return found;
        }

        @Override public String toString() { return description; }
    }

    private void sampleFrame(long remaining) throws InterruptedException {
        changed = stable = false;
        try {
            byte[] frame = svc.frameHash(remaining);
            if (initial == null) initial = frame;
            changed = !Arrays.equals(initial, frame);
            stable = Arrays.equals(previous, frame);
            previous = frame;
            failure = null;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            previous = null;
            failure = e.toString();
        }
    }

    private void observe() {
        if (needsMedia) sessions = CommandExecutor.mediaSessionsJson(svc);
        if (!needsTree) {
            pkg = svc.foregroundPackage();
            return;
        }
        List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        try {
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            svc.collectPublic(root, nodes);
            pkg = svc.foregroundPackage(root);
            count = nodes.size();
            labels.clear();
            AccessibilityNodeInfo selected = null;
            for (AccessibilityNodeInfo node : nodes) {
                if (needsLabels) labels.add(svc.nodeLabelNormPublic(node));
                if (node.isFocused() || (selected == null && node.isAccessibilityFocused()))
                    selected = node;
            }
            focus = selected == null ? "" : TvAccessibilityService.labelOfNode(selected);
            normalizedFocus = TvAccessibilityService.normalizeText(focus);
        } finally {
            for (AccessibilityNodeInfo node : nodes) node.recycle();
        }
    }

    private String combine(String alternative) {
        return required.description.isEmpty() ? alternative : required + " AND (" + alternative + ")";
    }

    private String satisfied() {
        if (!required.matches()) return null;
        if (alternatives.isEmpty()) return required.description;
        for (Group group : alternatives) if (group.matches()) return combine(group.description);
        return null;
    }

    /** Takes the reference frame for screenChanged before the action being waited for. */
    void baseline() throws InterruptedException {
        if (!needsFrame) return;
        sampleFrame(5000);
        previous = null;
    }

    /** One immediate look, without waiting. */
    boolean holds() throws InterruptedException {
        if (needsFrame) sampleFrame(5000);
        observe();
        return satisfied() != null;
    }

    /** The names of the conditions, without their values. */
    String keys() {
        List<String> names = new ArrayList<>();
        List<Group> all = new ArrayList<>(alternatives);
        all.add(0, required);
        for (Group group : all) names.addAll(group.names);
        return String.join(", ", names);
    }

    JSONObject run() throws Exception {
        long start = SystemClock.uptimeMillis(), deadline = start + timeout;
        long remaining = timeout;
        while (remaining > 0) {
            Abort.check();
            polls++;
            if (needsFrame) sampleFrame(remaining);
            observe();
            String match = satisfied();
            long now = SystemClock.uptimeMillis();
            if (match != null && now <= deadline) {
                JSONObject data = new JSONObject().put("satisfied", match)
                        .put("elapsedMs", now - start).put("polls", polls).put("package", pkg);
                if (needsTree) data.put("nodeCount", count).put("focusedLabel", focus);
                return data;
            }
            if (now >= deadline) break;
            Abort.sleep(Math.min(interval, deadline - now));
            remaining = deadline - SystemClock.uptimeMillis();
        }
        List<String> groups = new ArrayList<>();
        for (Group group : alternatives) groups.add(group.description);
        String target = groups.isEmpty() ? required.description : combine(String.join(" OR ", groups));
        throw new Exception("wait_for timed out after " + timeout + "ms waiting for " + target
                + " (last: package=" + pkg
                + (needsTree ? ", nodes=" + count + ", focused=" + JSONObject.quote(focus) : "")
                + (failure == null ? "" : ", screenshot=" + failure) + ")");
    }
}
