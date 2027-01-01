package org.json;

import java.util.ArrayList;

public class JSONArray {
    private final ArrayList<Object> items = new ArrayList<>();
    public int length() { return items.size(); }
    public Object get(int i) { return items.get(i); }
    public JSONObject getJSONObject(int i) { return (JSONObject)get(i); }
    public JSONObject optJSONObject(int i) { return get(i) instanceof JSONObject ? getJSONObject(i) : null; }
    public JSONArray put(Object value) { items.add(value); return this; }
    public JSONArray put(int i, Object value) { items.set(i, value); return this; }
    public String toString() { return items.toString(); }
}
