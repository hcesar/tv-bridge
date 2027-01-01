package org.json;

import java.util.Iterator;
import java.util.LinkedHashMap;

// Host-only containers for the subset used by the planner. Android SDK methods are stubs.
public class JSONObject {
    private final LinkedHashMap<String,Object> map = new LinkedHashMap<>();
    public JSONObject put(String k, Object v) { map.put(k, v); return this; }
    public JSONObject put(String k, int v) { return put(k, Integer.valueOf(v)); }
    public JSONObject put(String k, boolean v) { return put(k, Boolean.valueOf(v)); }
    public Object opt(String k) { return map.get(k); }
    public boolean has(String k) { return map.containsKey(k); }
    public int length() { return map.size(); }
    public Iterator<String> keys() { return map.keySet().iterator(); }
    public Object get(String k) {
        if (!has(k)) throw new IllegalArgumentException(k);
        return opt(k);
    }
    public String getString(String k) { return (String)get(k); }
    public String optString(String k) { return optString(k, ""); }
    public String optString(String k, String fallback) { return has(k) ? getString(k) : fallback; }
    public JSONObject getJSONObject(String k) { return (JSONObject)get(k); }
    public JSONObject optJSONObject(String k) { return opt(k) instanceof JSONObject ? getJSONObject(k) : null; }
    public JSONArray getJSONArray(String k) { return (JSONArray)get(k); }
    public JSONArray optJSONArray(String k) { return opt(k) instanceof JSONArray ? getJSONArray(k) : null; }
    public static String quote(String s) { return "\"" + s + "\""; }
    public String toString() { return map.toString(); }
}
