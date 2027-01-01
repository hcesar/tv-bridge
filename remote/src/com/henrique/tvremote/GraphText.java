package com.henrique.tvremote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Offsets refer to the same plain text used for Copy and Share. */
final class GraphText {
    private static final String[] FLAGS = {"clickable", "focusable", "focused",
            "accessibilityFocused", "editable", "selected", "scrollable", "disabled"};

    final String header, body;
    final List<Integer> focused = new ArrayList<>();

    GraphText(JSONObject data, String time) {
        JSONArray nodes = data.optJSONArray("nodes");
        if (nodes == null) throw new IllegalArgumentException("Missing nodes");
        header = data.optString("package", "Unknown package") + " • " + time
                + "\n" + nodes.length() + " received / "
                + (data.has("nodeCount") ? data.opt("nodeCount") : nodes.length()) + " nodes"
                + (Boolean.TRUE.equals(data.opt("truncated")) ? " • truncated" : "");

        StringBuilder out = new StringBuilder();
        if (nodes.length() == 0 || (nodes.length() == 1 && unlabeled(nodes.optJSONObject(0)))) {
            out.append("Empty accessibility tree — this app exposes no usable view graph "
                    + "(common with Netflix/Prime). Use the screenshot instead.\n\n");
        }
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.optJSONObject(i);
            if (node == null) throw new IllegalArgumentException("Invalid node");
            if (Boolean.TRUE.equals(node.opt("focused"))
                    || Boolean.TRUE.equals(node.opt("accessibilityFocused"))) {
                focused.add(out.length());
                out.append("▶ ");
            } else {
                out.append("  ");
            }
            Object depth = node.opt("depth");
            int indent = depth instanceof Number ? Math.min(12, ((Number) depth).intValue()) : 0;
            for (int j = 0; j < indent; j++) out.append("  ");
            out.append(node.optString("class", "?"));
            String text = node.optString("text");
            String desc = node.optString("desc");
            if (!text.isEmpty()) out.append(' ').append(JSONObject.quote(text));
            if (!desc.isEmpty()) out.append(" desc=").append(JSONObject.quote(desc));
            for (String flag : FLAGS) {
                if (Boolean.TRUE.equals(node.opt(flag))) {
                    out.append(' ').append(flag.equals("focused") ? "FOCUSED" : flag);
                }
            }
            out.append(' ').append(node.optJSONArray("bounds")).append('\n');
        }
        body = out.toString();
    }

    private static boolean unlabeled(JSONObject node) {
        return node != null && node.optString("text").trim().isEmpty()
                && node.optString("desc").trim().isEmpty();
    }

    @Override public String toString() {
        return header + "\n\n" + body;
    }
}
