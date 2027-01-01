package com.henrique.tvbridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Validates records and compiles one request into ordinary shortcut steps. */
final class AppSchema {
    private static final String[] ACTIONS = {
            "search", "openTitle", "play", "pause", "resume", "continueWatching"
    };
    private static final String[] ROUTES = {
            "goToSearch", "openTitle", "play", "pause", "resume", "continueWatching"
    };

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    private static String string(JSONObject obj, String key, int max) {
        Object value = obj.opt(key);
        require(value instanceof String && !((String) value).trim().isEmpty()
                && ((String) value).length() <= max, key + " must be a non-empty string up to " + max);
        return (String) value;
    }

    static String slug(JSONObject obj, String key) {
        String value = string(obj, key, 40).toLowerCase(Locale.ROOT);
        require(value.matches("[a-z0-9][a-z0-9_-]*"), "invalid " + key + " slug");
        return value;
    }

    private static String canonical(String raw, String... names) {
        for (String name : names) {
            if (raw.equalsIgnoreCase(name) || raw.equalsIgnoreCase(
                    name.replaceAll("([A-Z])", "_$1"))) return name;
        }
        throw new IllegalArgumentException("unknown field or action: " + raw);
    }

    private static JSONObject fields(JSONObject src, String... names) throws Exception {
        JSONObject out = new JSONObject();
        for (Iterator<String> it = src.keys(); it.hasNext();) {
            String raw = it.next();
            String key = canonical(raw, names);
            require(!out.has(key), "duplicate field: " + key);
            out.put(key, src.get(raw));
        }
        return out;
    }

    private static JSONObject keyboard(JSONObject src) throws Exception {
        JSONObject kb = fields(src, "type", "name", "keyEvents");
        String type = canonical(string(kb, "type", 32), "inputText", "treeKeyboard", "blindKeyboard");
        require(kb.has("name") == type.equals("blindKeyboard"), "only blindKeyboard requires name");
        if (kb.has("name")) kb.put("name", slug(kb, "name"));
        if (kb.has("keyEvents")) require(type.equals("treeKeyboard")
                && Boolean.FALSE.equals(kb.opt("keyEvents")), "treeKeyboard requires keyEvents false");
        if (type.equals("treeKeyboard")) kb.put("keyEvents", false);
        return kb.put("type", type);
    }

    static boolean allowedUrl(String scheme, String host) {
        if (scheme.equals("disneyplus") || scheme.equals("max")) return true;
        if (!scheme.equals("https") && !scheme.equals("http")) return false;
        for (String h : new String[]{"disneyplus.com", "max.com", "hbomax.com", "netflix.com",
                "primevideo.com", "amazon.com", "amazon.com.br", "globoplay.globo.com",
                "youtube.com", "youtu.be"}) {
            if (host.equals(h) || host.endsWith("." + h)) return true;
        }
        return false;
    }

    private static void validateUrl(JSONObject obj) {
        String url = string(obj, "url", 2048);
        URI uri = URI.create(url.replace("{{title}}", "title"));
        require(uri.getScheme() != null && uri.getRawUserInfo() == null
                && allowedUrl(uri.getScheme().toLowerCase(Locale.ROOT),
                uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT)),
                "URL outside open_url allowlist");
        if (obj.has("app")) require(CommandExecutor.APPS.containsKey(slug(obj, "app")), "unknown link app");
    }

    private static JSONObject link(JSONObject obj) throws Exception {
        if (obj.has("intent")) {
            require(obj.length() == 1, "intent must contain only a link");
            obj = obj.getJSONObject("intent");
        }
        JSONObject out = fields(obj, "url", "app");
        validateUrl(out);
        return out;
    }

    private static JSONObject command(String name) throws Exception {
        return new JSONObject().put("cmd", name);
    }

    private static void validateStep(JSONObject step, String target) throws Exception {
        String cmd = string(step, "cmd", 32);
        StepPolicy.of(step);
        for (String flag : new String[]{"submit", "append", "keyEvents", "inputMethod", "clear", "fallback"})
            require(!step.has(flag) || step.opt(flag) instanceof Boolean, flag + " must be boolean");
        for (Iterator<String> it = step.keys(); it.hasNext();) {
            String key = it.next();
            require(!key.startsWith("_") && !key.equals("id") && !key.equals("intent")
                    && !key.equals("steps") && !key.equals("params"),
                    "unexpected step field: " + key);
        }
        switch (cmd) {
            case "open_url": validateUrl(step); break;
            case "open_app":
                if (step.has("app")) {
                    require(CommandExecutor.APPS.containsKey(slug(step, "app")), "unknown app");
                } else {
                    String pkg = string(step, "package", 255);
                    boolean known = false;
                    for (String[] packages : CommandExecutor.APPS.values())
                        known |= Arrays.asList(packages).contains(pkg);
                    require(known, "unknown package");
                }
                break;
            case "wait_for": new WaitFor(null, WaitFor.conditions(step)); break;
            case "wait":
                Object ms = step.opt("ms");
                require((ms instanceof Integer || ms instanceof Long) && ((Number) ms).longValue() >= 0
                        && ((Number) ms).longValue() <= 30000, "wait requires integer ms from 0 to 30000");
                break;
            case "key":
                require(string(step, "key", 32).matches("back|home|up|down|left|right|ok|play_pause|[0-9]+|[a-z]|space|delete|enter"),
                        "invalid key");
                break;
            case "type_on_keyboard":
                step.put("name", slug(step, "name"));
                string(step, "text", 200);
                if (step.has("delayMs")) {
                    Object delay = step.opt("delayMs");
                    require((delay instanceof Integer || delay instanceof Long)
                            && ((Number) delay).longValue() >= 0 && ((Number) delay).longValue() <= 1000,
                            "invalid delayMs");
                }
                break;
            case "click_text": case "wait_for_text": case "type_text": case "type_keyboard":
            case "ensure_text": case "set_text":
                string(step, "text", 200);
                break;
            case "type_prime_grid":
                new PrimeGrid(string(step, "text", 200), step.optString("start", "a"));
                break;
            case "media":
                require(target.contains(".") || CommandExecutor.APPS.containsKey(target),
                        "set package for " + target);
                require(string(step, "action", 16).matches("play|pause|next|previous"), "invalid media action");
                require(!step.has("package") || target.equals(step.opt("package")), "wrong media package");
                step.put("package", target);
                break;
            case "click_focused": case "state": case "read_screen": case "read_windows":
            case "screenshot": break;
            default: throw new IllegalArgumentException("unsupported app step: " + cmd);
        }
    }

    static JSONObject normalize(JSONObject src) throws Exception {
        JSONObject out = fields(src, "app", "package", "keyboard", "goToSearch", "openTitle",
                "play", "pause", "resume", "continueWatching", "confirm", "intents", "notes", "requiresAdb",
                "version", "updatedAt");
        String app = slug(out, "app");
        out.put("app", app);
        if (out.has("package")) {
            String pkg = string(out, "package", 255);
            require(pkg.matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+"), "invalid package");
            String[] known = CommandExecutor.APPS.get(app);
            require(known == null || Arrays.asList(known).contains(pkg), "package does not match app");
        }
        if (out.has("version")) {
            Object version = out.opt("version");
            require((version instanceof Integer || version instanceof Long)
                    && ((Number) version).longValue() > 0 && ((Number) version).longValue() < Integer.MAX_VALUE,
                    "invalid version");
        }
        if (out.has("updatedAt")) java.time.Instant.parse(string(out, "updatedAt", 64));
        if (out.has("requiresAdb")) {
            require(out.opt("requiresAdb") instanceof JSONArray, "requiresAdb must be an array");
            JSONArray actions = out.getJSONArray("requiresAdb");
            java.util.Set<String> seen = new java.util.HashSet<>();
            JSONArray normalized = new JSONArray();
            for (int i = 0; i < actions.length(); i++) {
                Object raw = actions.get(i);
                require(raw instanceof String, "requiresAdb entries must be action names");
                String name = canonical((String) raw, ACTIONS);
                require(seen.add(name), "duplicate requiresAdb action: " + name);
                normalized.put(name);
            }
            out.put("requiresAdb", normalized);
        }
        if (out.has("notes")) require(out.opt("notes") instanceof String
                && out.optString("notes").length() <= 2000, "invalid notes");
        if (out.has("keyboard")) out.put("keyboard", keyboard(out.getJSONObject("keyboard")));
        require(out.has("goToSearch") == out.has("keyboard"), "search needs both goToSearch and keyboard");
        if (out.has("confirm")) {
            JSONObject confirm = out.getJSONObject("confirm");
            require(!confirm.has("cmd") && !confirm.has("id"), "confirm takes conditions only");
            new WaitFor(null, confirm);
        }
        if (out.has("intents")) {
            JSONArray links = out.getJSONArray("intents");
            require(links.length() <= 10, "too many intents");
            for (int i = 0; i < links.length(); i++) links.put(i, link(links.getJSONObject(i)));
        }
        int count = 0;
        for (String route : ROUTES) {
            if (!out.has(route)) continue;
            JSONArray steps = out.optJSONArray(route);
            if (steps == null) {
                steps = new JSONArray().put(link(out.getJSONObject(route)).put("cmd", "open_url"));
                out.put(route, steps);
            }
            count += steps.length();
            require(steps.length() > 0 && count <= 50, "expected nonempty routes and at most 50 steps");
            for (int i = 0; i < steps.length(); i++)
                validateStep(steps.getJSONObject(i), out.optString("package", app));
        }
        checkSize(out);
        return out;
    }

    interface Versions {
        int previous(String app) throws Exception;
    }

    /** Stage the entire batch before opening a preferences editor. */
    static Map<String, JSONObject> prepare(JSONArray list, boolean save, String now,
                                           Versions versions) throws Exception {
        require(list.length() <= 50, "At most 50 schemas per import");
        Map<String, JSONObject> records = new LinkedHashMap<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject record = normalize(list.getJSONObject(i));
            String app = record.getString("app");
            require(!records.containsKey(app), "Duplicate app schema: " + app);
            if (save || !record.has("version")) {
                int previous = versions.previous(app);
                require(previous < Integer.MAX_VALUE - 1, "Schema version exhausted");
                record.put("version", previous + 1);
            }
            if (save || !record.has("updatedAt")) record.put("updatedAt", now);
            checkSize(record);
            records.put(app, record);
        }
        return records;
    }

    private static void checkSize(JSONObject out) {
        require(out.toString().length() <= 16384, "schema exceeds 16384 characters");
    }

    static String action(JSONObject cmd) {
        return canonical(string(cmd, "action", 32), ACTIONS);
    }

    static void checkAdb(JSONObject schema, JSONObject cmd, boolean paired) throws Exception {
        if (paired || schema == null || !schema.has("requiresAdb")) return;
        String requested = action(cmd);
        JSONArray actions = schema.getJSONArray("requiresAdb");
        for (int i = 0; i < actions.length(); i++) {
            require(!requested.equals(actions.get(i)), "The " + schema.optString("app")
                    + " schema declares requiresAdb for " + requested
                    + ". Pair ADB or adjust the schema before running this action.");
        }
    }

    /** Consumes a freshly loaded record. Substitute before adding literal keyboard input. */
    static JSONArray plan(JSONObject schema, JSONObject cmd) throws Exception {
        String app = slug(cmd, "app");
        if (schema == null) throw new IllegalArgumentException("No schema for " + app
                + ". Use import_app_schemas or save_app_schema first.");
        require(app.equals(schema.optString("app")), "schema app mismatch");
        String action = action(cmd);
        String target = schema.optString("package", app);
        JSONArray steps = schema.optJSONArray(action.equals("search") ? "goToSearch" : action);
        if (action.equals("search")) {
            require(steps != null, "search is not configured for " + app);
            JSONObject kb = schema.getJSONObject("keyboard");
            String type = kb.getString("type");
            boolean blind = type.equals("blindKeyboard");
            JSONObject input = command(blind ? "type_on_keyboard" : "type_text");
            if (blind) input.put("name", kb.getString("name"));
            if (type.equals("treeKeyboard")) input.put("keyEvents", false);
            steps.put(input.put("text", string(cmd, "query", 200)));
        } else if (action.equals("openTitle")) {
            String title = string(cmd, "title", 200);
            if (steps == null) steps = new JSONArray().put(command("click_text").put("text", title));
            else {
                String encoded = java.net.URLEncoder.encode(title, "UTF-8").replace("+", "%20");
                for (int i = 0; i < steps.length(); i++) {
                    JSONObject step = steps.getJSONObject(i);
                    String url = step.optString("url", "");
                    CommandExecutor.substituteParams(step, Collections.singletonMap("title", title));
                    if (step.getString("cmd").equals("open_url"))
                        step.put("url", url.replace("{{title}}", encoded));
                }
            }
        } else if (steps == null) {
            require(!action.equals("continueWatching"), "continueWatching is not configured for " + app);
            require(schema.has("package") || CommandExecutor.APPS.containsKey(app), "set package for " + app);
            steps = new JSONArray().put(command("media").put("package", target)
                    .put("action", action.equals("pause") ? "pause" : "play"));
        }
        if (schema.has("confirm") && (action.equals("play") || action.equals("resume")
                || action.equals("continueWatching"))) {
            steps.put(schema.getJSONObject("confirm").put("cmd", "wait_for"));
        }
        for (int i = 0; i < steps.length(); i++) validateStep(steps.getJSONObject(i), target);
        return steps;
    }
}
