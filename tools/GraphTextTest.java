package com.henrique.tvremote;

import org.json.JSONArray;
import org.json.JSONObject;

public class GraphTextTest {
    public static void main(String[] args) {
        JSONArray nodes = new JSONArray();
        JSONObject data = new JSONObject().put("package", "tv.test").put("nodes", nodes);
        assert new GraphText(data, "12:00").body.contains("Empty accessibility tree");
        JSONObject root = new JSONObject().put("class", "Frame").put("scrollable", true)
                .put("bounds", new JSONArray().put(0).put(0).put(1280).put(720));
        nodes.put(root);
        GraphText empty = new GraphText(data, "12:00");
        assert empty.body.contains("Empty accessibility tree") && empty.body.contains("Frame");
        root.put("desc", "Menu").put("accessibilityFocused", true);
        assert !new GraphText(data, "12:00").body.contains("Empty accessibility tree");

        String label = "Á".repeat(5000);
        nodes.put(new JSONObject().put("depth", 2).put("class", "Button").put("text", label)
                .put("desc", "Play").put("focused", true).put("clickable", true)
                .put("focusable", true).put("editable", true).put("selected", true)
                .put("disabled", true).put("bounds", root.opt("bounds")));
        data.put("nodeCount", 3).put("truncated", true);
        GraphText graph = new GraphText(data, "12:00");
        assert graph.header.equals("tv.test • 12:00\n2 received / 3 nodes • truncated");
        assert graph.focused.size() == 2;
        assert graph.body.startsWith("▶ Frame desc=\"Menu\" accessibilityFocused scrollable");
        assert graph.body.startsWith("▶     Button \"" + label + "\" desc=\"Play\" clickable focusable "
                + "FOCUSED editable selected disabled [", graph.focused.get(1));
        assert graph.toString().replace(" ", "").contains("[0,0,1280,720]");
        root.put("depth", 999);
        while (nodes.length() < 900) nodes.put(root);
        GraphText large = new GraphText(data.put("nodeCount", 900), "12:01");
        assert large.focused.size() == 900 && large.body.indexOf("Frame") == 26;
        System.out.println("GraphText tests passed");
    }
}
