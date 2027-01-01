package com.henrique.tvbridge;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Comandos JSON da pilotagem remota. Lista fechada e validada:
 * nada de shell, intent arbitrário ou pacote fora da allowlist.
 *
 * Formato de cada comando: {"id":"c1","cmd":"state", ...params}
 * Resultado: {"id":"c1","cmd":"state","ok":true,"ms":12,"data":{...}}
 * ou {"ok":false,"error":"..."}.
 */
public final class CommandExecutor {
    public static final String VERSION = "1.23";

    // Allowlist de apps que open_app pode abrir (nome -> pacotes, em ordem).
    static final Map<String, String[]> APPS = new LinkedHashMap<>();
    static {
        APPS.put("max", new String[]{"com.wbd.stream"});
        APPS.put("netflix", new String[]{"com.netflix.ninja", "com.netflix.mediaclient"});
        APPS.put("youtube", new String[]{"com.google.android.youtube.tv", "com.google.android.youtube"});
        APPS.put("prime", new String[]{"com.amazon.amazonvideo.livingroom", "com.amazon.avod.thirdpartyclient"});
        APPS.put("disney", new String[]{"com.disney.disneyplus"});
        APPS.put("globoplay", new String[]{"com.globo.globoplay", "com.globoplay"});
        APPS.put("tvbridge", new String[]{"com.henrique.tvbridge"});
    }

    private CommandExecutor() {}

    /** Commands that only look at the TV or at stored shortcuts. */
    private static final Set<String> READ_ONLY = new HashSet<>(Arrays.asList(
            "state", "read_screen", "read_windows", "screenshot", "probe_intents",
            "save_shortcut", "list_shortcuts", "delete_shortcut", "export_shortcuts",
            "import_shortcuts", "save_keyboard", "list_keyboards", "delete_keyboard",
            "export_keyboards", "import_keyboards", "save_app_schema", "list_app_schemas",
            "export_app_schemas", "import_app_schemas", "delete_app_schema"));
    /** Commands that act on the screen; a batch with one of them is an automation. */
    private static final Set<String> ACTING = new HashSet<>(Arrays.asList(
            "open_app", "open_url", "click_text", "click_xy", "swipe", "click_focused",
            "set_text", "type_keyboard", "type_text", "type_prime_grid", "ensure_text", "key", "media",
            "experiment", "shortcut", "run_shortcut", "app_action", "type_on_keyboard"));

    /**
     * Executa a lista em sequência. Depois do primeiro erro os demais voltam com
     * skipped, sem executar; um id já executado volta com duplicate. Cada comando
     * tem um resultado, para o cliente não esperar por ids que nunca virão.
     */
    public static JSONArray executeBatch(Context context, JSONArray commands) {
        return executeBatch(context, commands, Abort.generation());
    }

    /**
     * Executa a lista em sequência; para no primeiro erro. {@code received} is the abort
     * generation when the batch arrived: a key pressed since then stops it.
     */
    static JSONArray executeBatch(Context context, JSONArray commands, long received) {
        JSONArray results = new JSONArray();
        String failed = null;
        boolean automation = false;
        for (int i = 0; i < commands.length(); i++) {
            automation |= ACTING.contains(unwrap(commands.optJSONObject(i)).optString("cmd"));
        }
        if (automation) Abort.begin(received);
        try {
            for (int i = 0; i < commands.length(); i++) {
                JSONObject cmd = unwrap(commands.optJSONObject(i));
                String id = cmd.optString("id", "");
                JSONObject result;
                // Checked even after a failure: "skipped" would wrongly say it never ran.
                if (!id.isEmpty() && (failed == null ? !claimId(context, id) : seenId(context, id))) {
                    result = notRun(cmd, "duplicate",
                            "duplicate command id: already executed, not run again");
                } else if (failed != null) {
                    result = notRun(cmd, "skipped",
                            "skipped: an earlier command in this batch failed (" + failed + ")");
                } else {
                    result = executeOne(context, cmd, 0);
                }
                results.put(result);
                if (failed == null && !result.optBoolean("ok")) failed = id;
            }
        } finally {
            if (automation) Abort.end();
        }
        return results;
    }

    /** Relay entrega {id, cmd:{...}, ts}; aceita também o comando direto. */
    static JSONObject unwrap(JSONObject item) {
        if (item == null) return new JSONObject();
        JSONObject cmd = item.optJSONObject("cmd");
        return cmd != null ? cmd : item;
    }

    /** Result of a command that was not executed; flag is "skipped" or "duplicate". */
    static JSONObject notRun(JSONObject cmd, String flag, String error) {
        JSONObject result = new JSONObject();
        try {
            result.put("id", cmd.optString("id", ""));
            result.put("cmd", cmd.optString("cmd", ""));
            result.put("ok", false);
            result.put(flag, true);
            result.put("error", error);
        } catch (Exception ignored) {}
        return result;
    }

    // Actions and screenshots run on two threads; both go through these two methods.
    private static synchronized boolean claimId(Context context, String id) {
        SharedPreferences prefs = context.getSharedPreferences("executed_ids", Context.MODE_PRIVATE);
        IdLedger ledger = new IdLedger(prefs.getString("ids", ""));
        if (!ledger.claim(id, System.currentTimeMillis())) return false;
        // commit, before executing: a process death midway must not allow a second run.
        prefs.edit().putString("ids", ledger.serialize()).commit();
        return true;
    }

    /** Like claimId, without recording: a skipped command has not run. */
    private static synchronized boolean seenId(Context context, String id) {
        SharedPreferences prefs = context.getSharedPreferences("executed_ids", Context.MODE_PRIVATE);
        return !new IdLedger(prefs.getString("ids", "")).claim(id, System.currentTimeMillis());
    }

    static JSONObject executeOne(Context context, JSONObject cmd, int depth) {
        long started = SystemClock.uptimeMillis();
        String name = cmd.optString("cmd", "");
        JSONObject result = new JSONObject();
        Gate.Found warning = null;
        try {
            result.put("id", cmd.optString("id", ""));
            result.put("cmd", name);
            boolean acts = !READ_ONLY.contains(name);
            if (depth == 0) {
                cmd.remove(IN_SHORTCUT);
                cmd.remove(HIDE_LABEL);
            }
            if (acts) Abort.check();
            warning = guard(cmd, depth);
            JSONObject data;
            if ("experiment".equals(name)) {
                if (depth != 0) throw new Exception("experiment is a top-level command only");
                data = new JSONObject().put("op", cmd.optString("op"));
                result.put("data", data); // Keep raw outcomes even if capture fails.
                Experiment.run(requireService(), cmd, data);
            } else {
                data = dispatch(context, cmd, depth);
            }
            // Pressed while this command ran: say so instead of reporting success.
            if (acts) Abort.check();
            result.put("ok", true);
            result.put("data", data);
        } catch (Exception e) {
            try {
                result.put("ok", false);
                result.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                if (e instanceof Abort.Aborted || Abort.aborted() && !READ_ONLY.contains(name)) {
                    result.put("code", CommandError.ABORTED);
                    result.put("error", Abort.MESSAGE);
                }
                if (e instanceof CommandError) {
                    CommandError error = (CommandError) e;
                    result.put("code", error.code);
                    Iterator<String> keys = error.fields.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        result.put(key, error.fields.get(key));
                    }
                    if (CommandError.NEEDS_USER.equals(error.code)) cmd.put(HIDE_LABEL, true);
                }
            } catch (Exception ignored) {}
        }
        try {
            // Not blocked (the person's own remote app uses these), but never silent.
            if (warning != null && !result.has("needsUser")) {
                result.put("needsUser", CommandError.describe(warning, foreground()));
            }
            result.put("ms", SystemClock.uptimeMillis() - started);
            JSONObject screen = screenSummary(cmd);
            result.put("screen", screen);
            if ("experiment".equals(name)) {
                if (!result.has("data")) result.put("data", new JSONObject().put("op", cmd.optString("op")));
                result.getJSONObject("data").put("after", screen);
            }
        } catch (Exception ignored) {}
        RemotePilot.get(context).noteCommand(
                name + " -> " + (result.optBoolean("ok") ? "ok" : "error"));
        return result;
    }

    // ---------- screens that need the person (see Gate) ----------

    private static String foreground() {
        TvAccessibilityService svc = TvAccessibilityService.instance;
        return svc == null ? null : svc.foregroundPackage();
    }

    static Gate.Found screenGate(TvAccessibilityService svc) {
        AccessibilityNodeInfo root = svc == null ? null : svc.getRootInActiveWindow();
        if (root == null) return null;
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        svc.collectPublic(root, all);
        List<Gate.Node> nodes = new ArrayList<>();
        for (AccessibilityNodeInfo node : all) {
            if (!node.isVisibleToUser()) continue;
            nodes.add(new Gate.Node(node.getText(), node.getContentDescription(),
                    node.isEditable(), node.isPassword()));
        }
        return Gate.screen(nodes);
    }

    /**
     * Throws when the command would cross a gate on its own; returns a gate that is only
     * reported. Inside a shortcut every click, OK and typing is blocked. Outside, only the
     * semantic commands that an agent uses are; click_xy, key and type_text are how the
     * person drives the TV from TV Remote.
     */
    private static Gate.Found guard(JSONObject cmd, int depth) throws Exception {
        String name = cmd.optString("cmd", "");
        String key = "key".equals(name) ? cmd.optString("key", "").toLowerCase(Locale.ROOT) : "";
        boolean semantic = name.equals("experiment") || name.equals("click_text") || name.equals("click_focused")
                || name.equals("ensure_text") || name.equals("set_text")
                || name.equals("type_keyboard") || name.equals("type_prime_grid")
                || name.equals("type_on_keyboard");
        boolean explicit = name.equals("click_xy") || name.equals("type_text")
                || key.matches("ok|[0-9]+|[a-z]|space|delete|enter");
        if (!semantic && !explicit) return null;
        TvAccessibilityService svc = TvAccessibilityService.instance;
        Gate.Found found = screenGate(svc);
        if (found == null) return null;
        // Purchases cannot be confirmed away.
        boolean confirmed = depth == 0 && cmd.optBoolean("userConfirmed")
                && !found.type.equals(Gate.PURCHASE);
        if (confirmed) return null;
        if (depth > 0 || semantic) throw CommandError.needsUser(found, svc.foregroundPackage());
        return found;
    }

    /** Refuses to activate a buy, rent or subscribe control. */
    static void refusePurchase(TvAccessibilityService svc, AccessibilityNodeInfo node)
            throws Exception {
        if (node == null) return;
        List<AccessibilityNodeInfo> subtree = new ArrayList<>();
        svc.collectPublic(node, subtree);
        // A small subtree is the button's own text; a big one is a row or a page.
        int count = subtree.size() <= 8 ? subtree.size() : 1;
        String app = svc.foregroundPackage();
        for (int i = 0; i < count; i++) {
            String label = TvAccessibilityService.labelOfNode(subtree.get(i));
            if (Gate.isPurchaseAction(label, app)) {
                throw CommandError.needsUser(new Gate.Found(Gate.PURCHASE,
                        label.length() > 60 ? label.substring(0, 60) : label), app);
            }
        }
    }

    private static JSONObject dispatch(Context context, JSONObject cmd, int depth) throws Exception {
        String name = cmd.optString("cmd", "");
        switch (name) {
            case "state": return state(context);
            case "read_screen": return readScreen(cmd);
            case "screenshot": return requireService().screenshotJpeg(cmd);
            case "open_app": return openApp(context, cmd);
            case "open_url": return openUrl(context, cmd);
            case "read_windows": return readWindows(cmd);
            case "click_text": return clickText(cmd);
            case "click_xy": return clickXy(cmd);
            case "swipe": return swipe(cmd);
            case "click_focused": return clickFocused(cmd);
            case "set_text": return setText(cmd);
            case "type_keyboard": return typeKeyboard(cmd);
            case "type_prime_grid": return typePrimeGrid(cmd, depth);
            case "type_text": return typeText(cmd);
            case "key": return key(cmd);
            case "volume": return volume(context, cmd);
            case "media": return media(context, cmd);
            case "ensure_text": return ensureText(cmd);
            case "probe_intents": return ProbeIntents.run(context, cmd);
            case "wait": {
                long ms = Math.min(30000, Math.max(0, cmd.optLong("ms", 0)));
                Abort.sleep(ms);
                return new JSONObject().put("waitedMs", ms);
            }
            case "wait_for": return new WaitFor(requireService(), WaitFor.conditions(cmd)).run();
            case "wait_for_text": return waitForText(cmd);
            case "shortcut": return shortcut(cmd);
            case "save_shortcut": return saveShortcut(context, cmd);
            case "run_shortcut": return runShortcut(context, cmd, depth);
            case "list_shortcuts": return listShortcuts(context);
            case "delete_shortcut": return deleteShortcut(context, cmd);
            case "export_shortcuts": return listShortcuts(context);
            case "import_shortcuts": return importShortcuts(context, cmd);
            case "save_app_schema": case "list_app_schemas": case "export_app_schemas":
            case "import_app_schemas": case "delete_app_schema": case "app_action":
                return appSchemas(context, cmd, depth);
            case "save_keyboard": return saveKeyboard(context, cmd);
            case "list_keyboards": return listKeyboards(context);
            case "export_keyboards": return listKeyboards(context);
            case "import_keyboards": return importKeyboards(context, cmd);
            case "delete_keyboard": return deleteKeyboard(context, cmd);
            case "type_on_keyboard": return typeOnKeyboard(context, cmd);
            default: throw new Exception("comando desconhecido: " + name);
        }
    }

    private static TvAccessibilityService requireService() throws Exception {
        TvAccessibilityService svc = TvAccessibilityService.instance;
        if (svc == null) throw new Exception("TV Bridge accessibility is off");
        return svc;
    }

    // ---------- estado / leitura ----------

    private static JSONObject state(Context context) throws Exception {
        JSONObject data = new JSONObject();
        data.put("version", VERSION);
        data.put("package", "com.henrique.tvbridge");
        data.put("device", Build.MANUFACTURER + " " + Build.MODEL);
        data.put("adbPaired", AdbFix.isPaired(context));
        data.put("androidSdk", Build.VERSION.SDK_INT);
        TvAccessibilityService svc = TvAccessibilityService.instance;
        data.put("accessibility", svc != null);
        data.put("foregroundPackage", svc == null ? JSONObject.NULL : svc.foregroundPackage());
        AccessibilityNodeInfo focused = svc == null ? null : svc.focusedNode();
        data.put("focused", focused == null ? JSONObject.NULL : nodeJson(focused, -1, -1, 0));
        data.put("media", mediaSessionsJson(context));
        JSONArray shortcuts = new JSONArray();
        for (String shortcutName : shortcutNames(context)) shortcuts.put(shortcutName);
        data.put("shortcuts", shortcuts);
        JSONArray keyboards = new JSONArray();
        for (String keyboardName : keyboardNames(context)) keyboards.put(keyboardName);
        data.put("keyboards", keyboards);
        JSONArray apps = new JSONArray();
        for (String app : APPS.keySet()) apps.put(app);
        data.put("apps", apps);
        RemotePilot pilot = RemotePilot.get(context);
        data.put("pilotStatus", pilot.status());
        data.put("pilotEnabled", pilot.isEnabled());
        return data;
    }

    /**
     * Results stay on the relay for a while and typed digits may be a PIN: after digits
     * the summary never carries a field's text, and after a sequence no label at all.
     */
    private static JSONObject screenSummary(JSONObject cmd) {
        JSONObject summary = new JSONObject();
        try {
            TvAccessibilityService svc = TvAccessibilityService.instance;
            summary.put("package", svc == null ? JSONObject.NULL : svc.foregroundPackage());
            AccessibilityNodeInfo focused = svc == null ? null : svc.focusedNode();
            if ("experiment".equals(cmd.optString("cmd"))) {
                AccessibilityNodeInfo root = svc == null ? null : svc.getRootInActiveWindow();
                summary.put("nodeCount", walk(root, -1, 0, 900, 0, null));
                if (!cmd.optBoolean(HIDE_LABEL)) {
                    summary.put("focusedLabel", focused == null ? JSONObject.NULL : labelWithoutFieldText(focused));
                    summary.put("focusedBounds", focused == null ? JSONObject.NULL : Experiment.bounds(focused));
                }
                return summary;
            }
            String digits = typedDigits(cmd);
            if (digits.length() > 1 || cmd.optBoolean(HIDE_LABEL)) return summary;
            boolean typing = "ensure_text".equals(cmd.optString("cmd"))
                    || "key".equals(cmd.optString("cmd"))
                    && cmd.optString("key").toLowerCase(Locale.ROOT).matches(TYPING_KEYS);
            summary.put("focusedLabel", focused == null ? JSONObject.NULL
                    : digits.isEmpty() && !typing ? TvAccessibilityService.labelOfNode(focused)
                    : labelWithoutFieldText(focused));
        } catch (Exception ignored) {}
        return summary;
    }

    /** Set on a run_shortcut command whose steps type a digit sequence. */
    private static final String HIDE_LABEL = "_hideFocusedLabel";

    /** Set on every step run by run_shortcut. */
    private static final String IN_SHORTCUT = "_inShortcut";

    /** The digits a key command types, or "" for any other command. */
    private static String typedDigits(JSONObject cmd) {
        String key = "key".equals(cmd.optString("cmd")) ? cmd.optString("key", "") : "";
        return key.matches("[0-9]+") ? key : "";
    }

    static String labelWithoutFieldText(AccessibilityNodeInfo node) {
        return node.isEditable() || node.isPassword() ? String.valueOf(node.getClassName())
                : TvAccessibilityService.labelOfNode(node);
    }

    private static JSONObject readScreen(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) throw new Exception("sem janela ativa");
        int maxNodes = Math.min(900, Math.max(10, cmd.optInt("maxNodes", 500)));
        JSONArray nodes = new JSONArray();
        int count = walk(root, -1, 0, maxNodes, 0,
                (node, index, parent, depth) -> nodes.put(nodeJson(node, index, parent, depth)));
        return new JSONObject().put("package", String.valueOf(root.getPackageName()))
                .put("nodes", nodes).put("nodeCount", count).put("truncated", count >= maxNodes);
    }

    interface Visitor {
        void visit(AccessibilityNodeInfo node, int index, int parent, int depth) throws Exception;
    }

    // Single source of read_screen indices, including invisible and non-clickable nodes.
    static int walk(AccessibilityNodeInfo node, int parent, int depth, int limit,
                    int next, Visitor visitor) throws Exception {
        if (node == null || next >= limit || depth > 24) return next;
        int index = next++;
        if (visitor != null) visitor.visit(node, index, parent, depth);
        for (int i = 0; next < limit && i < node.getChildCount(); i++) {
            next = walk(node.getChild(i), index, depth + 1, limit, next, visitor);
        }
        return next;
    }

    static JSONObject nodeJson(AccessibilityNodeInfo node, int index, int parent, int depth)
            throws Exception {
        JSONObject json = new JSONObject();
        json.put("i", index);
        json.put("parent", parent);
        json.put("depth", depth);
        CharSequence text = node.getText();
        CharSequence desc = node.getContentDescription();
        if (text != null && text.length() > 0) json.put("text", text.toString());
        if (desc != null && desc.length() > 0) json.put("desc", desc.toString());
        String cls = node.getClassName() == null ? "" : node.getClassName().toString();
        int dot = cls.lastIndexOf('.');
        json.put("class", dot >= 0 ? cls.substring(dot + 1) : cls);
        if (node.isClickable()) json.put("clickable", true);
        if (node.isFocusable()) json.put("focusable", true);
        if (node.isFocused()) json.put("focused", true);
        if (node.isAccessibilityFocused()) json.put("accessibilityFocused", true);
        if (node.isEditable()) json.put("editable", true);
        if (node.isSelected()) json.put("selected", true);
        if (node.isScrollable()) json.put("scrollable", true);
        if (!node.isEnabled()) json.put("disabled", true);
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        json.put("bounds", new JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom));
        return json;
    }

    // ---------- ações primitivas ----------

    private static JSONObject openApp(Context context, JSONObject cmd) throws Exception {
        String app = cmd.optString("app", "").toLowerCase(Locale.ROOT);
        String pkg = cmd.optString("package", "");
        String[] candidates = null;
        if (!app.isEmpty()) {
            candidates = APPS.get(app);
            if (candidates == null) throw new Exception("app fora da allowlist: " + app);
        } else if (!pkg.isEmpty()) {
            for (String[] packages : APPS.values()) {
                for (String p : packages) if (p.equals(pkg)) candidates = new String[]{pkg};
            }
            if (candidates == null) throw new Exception("pacote fora da allowlist: " + pkg);
        } else {
            throw new Exception("open_app precisa de {app} ou {package}");
        }
        for (String candidate : candidates) {
            Intent intent = context.getPackageManager().getLeanbackLaunchIntentForPackage(candidate);
            if (intent == null) intent = context.getPackageManager().getLaunchIntentForPackage(candidate);
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                Abort.sleep(1200);
                return new JSONObject().put("opened", candidate);
            }
        }
        throw new Exception("app não instalado: " + String.join(", ", candidates));
    }

    /** Deep link só para domínios/esquemas dos streamings da allowlist. */
    private static JSONObject openUrl(Context context, JSONObject cmd) throws Exception {
        String url = cmd.optString("url", "").trim();
        android.net.Uri uri = android.net.Uri.parse(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!AppSchema.allowedUrl(scheme, host)) throw new Exception("URL fora da allowlist: " + scheme + "://" + host);
        Intent intent = new Intent(Intent.ACTION_VIEW, uri);
        String app = cmd.optString("app", "").toLowerCase(Locale.ROOT);
        if (!app.isEmpty()) {
            String[] candidates = APPS.get(app);
            if (candidates == null) throw new Exception("app fora da allowlist: " + app);
            intent.setPackage(candidates[0]);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
        Abort.sleep(1500);
        return new JSONObject().put("openedUrl", url);
    }

    /** Todas as janelas de acessibilidade (a barra lateral pode morar fora da ativa). */
    private static JSONObject readWindows(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        JSONArray windows = new JSONArray();
        for (android.view.accessibility.AccessibilityWindowInfo w : svc.windowsPublic()) {
            JSONObject entry = new JSONObject();
            entry.put("type", w.getType());
            entry.put("title", String.valueOf(w.getTitle()));
            entry.put("active", w.isActive());
            entry.put("focused", w.isFocused());
            Rect wb = new Rect();
            w.getBoundsInScreen(wb);
            entry.put("bounds", new JSONArray().put(wb.left).put(wb.top).put(wb.right).put(wb.bottom));
            AccessibilityNodeInfo root = w.getRoot();
            JSONArray nodes = new JSONArray();
            if (root != null) {
                entry.put("package", String.valueOf(root.getPackageName()));
                List<AccessibilityNodeInfo> all = new ArrayList<>();
                svc.collectPublic(root, all);
                entry.put("nodeCount", all.size());
                for (AccessibilityNodeInfo node : all) {
                    String label = TvAccessibilityService.labelOfNode(node);
                    boolean hasLabel = node.getText() != null && node.getText().length() > 0
                            || node.getContentDescription() != null
                            && node.getContentDescription().length() > 0;
                    if (!hasLabel && !node.isFocusable()) continue;
                    Rect b = new Rect();
                    node.getBoundsInScreen(b);
                    JSONObject n = new JSONObject();
                    n.put("label", label);
                    n.put("class", String.valueOf(node.getClassName()));
                    n.put("clickable", node.isClickable());
                    n.put("focusable", node.isFocusable());
                    n.put("focused", node.isFocused() || node.isAccessibilityFocused());
                    n.put("bounds", new JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom));
                    nodes.put(n);
                    if (nodes.length() >= 250) break;
                }
            }
            entry.put("nodes", nodes);
            windows.put(entry);
        }
        return new JSONObject().put("windows", windows);
    }

    private static JSONObject clickText(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        String text = cmd.optString("text", "").trim();
        if (text.isEmpty()) throw new Exception("click_text precisa de {text}");
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) throw new Exception("sem janela ativa");
        AccessibilityNodeInfo found = svc.findClickableByText(root, text);
        if (found == null) {
            for (android.view.accessibility.AccessibilityWindowInfo w : svc.windowsPublic()) {
                AccessibilityNodeInfo wroot = w.getRoot();
                if (wroot == null) continue;
                found = svc.findClickableByText(wroot, text);
                if (found != null) break;
            }
        }
        if (found == null) throw new Exception("não achei elemento clicável com \"" + text + "\"");
        return click(svc, found, cmd);
    }

    /**
     * Activates a node, in this order: ACTION_CLICK; when that is refused or changes
     * nothing visible, ACTION_FOCUS and a real DPAD_CENTER; and, only if ACTION_CLICK was
     * refused, a tap at its coordinates.
     */
    private static JSONObject click(TvAccessibilityService svc, AccessibilityNodeInfo node,
                                    JSONObject cmd) throws Exception {
        String label = TvAccessibilityService.labelOfNode(node);
        AccessibilityNodeInfo target = node;
        while (target != null && !target.isClickable()) target = target.getParent();
        refusePurchase(svc, node);
        if (target != null && target != node) refusePurchase(svc, target);
        // A second activation of a search field could submit it or move away.
        boolean fallback = cmd.optBoolean("fallback", true) && !node.isEditable()
                && (target == null || !target.isEditable());
        String before = fallback ? signature(svc) : null;
        JSONObject data = new JSONObject().put("clicked", label);
        Abort.check();
        boolean accepted = target != null
                && target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        if (!fallback) {
            if (!accepted) tap(svc, node, label);
            Abort.sleep(800);
            return data.put("via", accepted ? "actionClick" : "tap");
        }
        if (accepted && changed(svc, before, 2000)) {
            return data.put("via", "actionClick").put("changed", true);
        }
        String skipped = focusOk(svc, target != null ? target : node);
        if (skipped == null) {
            boolean moved = changed(svc, before, 1500);
            if (moved || accepted) return data.put("via", "focusOk").put("changed", moved);
        }
        if (skipped != null) data.put("focusOkSkipped", skipped);
        // An accepted click is never repeated as a tap: it could act twice.
        if (accepted) return data.put("via", "actionClick").put("changed", false);
        Abort.check();
        tap(svc, node, label);
        Abort.sleep(800);
        return data.put("via", "tap").put("changed", !signature(svc).equals(before));
    }

    private static void tap(TvAccessibilityService svc, AccessibilityNodeInfo node, String label)
            throws Exception {
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        android.util.DisplayMetrics dm = svc.getResources().getDisplayMetrics();
        int x = Math.max(10, Math.min(dm.widthPixels - 10, b.centerX()));
        int y = Math.max(10, Math.min(dm.heightPixels - 10, b.centerY()));
        if (!svc.tapAtPublic(x, y)) throw new Exception("clique falhou em " + label);
    }

    /** True as soon as the screen differs from {@code before}; then settles to 800 ms. */
    private static boolean changed(TvAccessibilityService svc, String before, long timeoutMs)
            throws Exception {
        long start = SystemClock.uptimeMillis();
        while (SystemClock.uptimeMillis() - start < timeoutMs) {
            Abort.sleep(200);
            if (!signature(svc).equals(before)) {
                Abort.sleep(Math.max(0, start + 800 - SystemClock.uptimeMillis()));
                return true;
            }
        }
        return false;
    }

    /** What can be observed about the screen: the tree, the windows and the media state. */
    private static String signature(TvAccessibilityService svc) {
        return signature(svc, false);
    }

    private static String signature(TvAccessibilityService svc, boolean includeAccessibilityFocus) {
        StringBuilder sb = new StringBuilder();
        sb.append(svc.foregroundPackage()).append(svc.windowsPublic().size());
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        if (root != null) svc.collectPublic(root, all);
        Rect b = new Rect();
        for (AccessibilityNodeInfo node : all) {
            node.getBoundsInScreen(b);
            sb.append('\n').append(node.getText()).append('|').append(node.getContentDescription())
                    .append(b.left).append(',').append(b.top).append(',').append(b.right)
                    .append(',').append(b.bottom).append(node.isFocused())
                    .append(node.isSelected()).append(node.isChecked()).append(node.isEnabled());
            if (includeAccessibilityFocus) sb.append(node.isAccessibilityFocused());
        }
        JSONArray media = mediaSessionsJson(svc);
        for (int i = 0; i < media.length(); i++) {
            JSONObject session = media.optJSONObject(i);
            sb.append(session.optString("package")).append(session.optString("state"))
                    .append(session.optString("title"));
        }
        return sb.toString();
    }

    /** Focuses the node and presses a real OK on it. Null when sent, else why not. */
    private static String focusOk(TvAccessibilityService svc, AccessibilityNodeInfo node)
            throws Exception {
        AccessibilityNodeInfo target = node;
        for (int level = 0; target != null && level < 3 && !target.isFocusable(); level++) {
            target = target.getParent();
        }
        if (target == null || !target.isFocusable()) return "no focusable node";
        if (!target.refresh()) return "the node is gone";
        if (!target.isFocused()) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            Abort.sleep(200);
        }
        if (!target.refresh() || !target.isFocused()) {
            AccessibilityNodeInfo focused = svc.focusedNode();
            if (focused == null || !sameControl(focused, target)) return "focus did not land on it";
        }
        refusePurchase(svc, target);
        Abort.check();
        return realOk(svc) ? null
                : "no real OK key (needs Android 13+ or the paired ADB)";
    }

    private static boolean sameControl(AccessibilityNodeInfo a, AccessibilityNodeInfo b) {
        Rect x = new Rect();
        Rect y = new Rect();
        a.getBoundsInScreen(x);
        b.getBoundsInScreen(y);
        return x.equals(y) && TvAccessibilityService.labelOfNode(a)
                .equals(TvAccessibilityService.labelOfNode(b));
    }

    /** DPAD_CENTER as a key: the global action, else {@code input} over the paired ADB. */
    private static boolean realOk(TvAccessibilityService svc) {
        try (Abort.AutoCloseableKey own = Abort.ownKeys(KeyMap.DPAD_CENTER)) {
            if (svc.performGlobalAction(20)) return true; // GLOBAL_ACTION_DPAD_CENTER
            try (TextTyper.Keys keys = new TvTextScreen(svc).keys()) {
                keys.press(false, KeyMap.DPAD_CENTER);
                return true;
            } catch (TextTyper.KeyFailure e) {
                return false;
            }
        }
    }

    /** Toque por coordenada: {x,y} absolutos ou {nx,ny} fração da tela (0..1).
     *  Para ícones sem rótulo na árvore (ex.: lupa da Disney+ na TV). */
    private static JSONObject clickXy(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        android.util.DisplayMetrics dm = svc.getResources().getDisplayMetrics();
        int x, y;
        if (cmd.has("nx") || cmd.has("ny")) {
            x = (int) Math.round(cmd.optDouble("nx", 0.5) * dm.widthPixels);
            y = (int) Math.round(cmd.optDouble("ny", 0.5) * dm.heightPixels);
        } else {
            x = cmd.optInt("x", -1);
            y = cmd.optInt("y", -1);
        }
        if (x < 0 || y < 0 || x >= dm.widthPixels || y >= dm.heightPixels) {
            throw new Exception("click_xy fora da tela: " + x + "," + y
                    + " (" + dm.widthPixels + "x" + dm.heightPixels + ")");
        }
        // TV Remote taps are the person's own; agent taps outside shortcuts are too.
        if (cmd.optBoolean(IN_SHORTCUT)) refusePurchase(svc, nodeAt(svc, x, y));
        if (!svc.tapAtPublic(x, y)) throw new Exception("gesto de toque recusado");
        Abort.sleep(cmd.optBoolean("quickTap") ? 110 : 800);
        return new JSONObject().put("tapped", x + "," + y);
    }

    /** The smallest visible control containing the point. */
    static AccessibilityNodeInfo nodeAt(TvAccessibilityService svc, int x, int y) {
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return null;
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        svc.collectPublic(root, all);
        AccessibilityNodeInfo best = null;
        long bestArea = Long.MAX_VALUE;
        Rect b = new Rect();
        for (AccessibilityNodeInfo node : all) {
            if (!node.isClickable() && !node.isFocusable()) continue;
            node.getBoundsInScreen(b);
            long area = (long) b.width() * b.height();
            if (b.contains(x, y) && area < bestArea) {
                best = node;
                bestArea = area;
            }
        }
        return best;
    }

    private static JSONObject swipe(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        android.util.DisplayMetrics dm = svc.getResources().getDisplayMetrics();
        int x1 = (int) Math.round(cmd.optDouble("nx1", 0.5) * dm.widthPixels);
        int y1 = (int) Math.round(cmd.optDouble("ny1", 0.7) * dm.heightPixels);
        int x2 = (int) Math.round(cmd.optDouble("nx2", 0.5) * dm.widthPixels);
        int y2 = (int) Math.round(cmd.optDouble("ny2", 0.3) * dm.heightPixels);
        if (!svc.swipePublic(x1, y1, x2, y2, cmd.optInt("ms", 350))) {
            throw new Exception("gesto de arrastar recusado");
        }
        Abort.sleep(800);
        return new JSONObject().put("swiped", x1 + "," + y1 + "->" + x2 + "," + y2);
    }

    private static JSONObject clickFocused(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        AccessibilityNodeInfo focused = svc.focusedNode();
        if (focused == null) throw new Exception("nenhum elemento focado");
        return click(svc, focused, cmd);
    }

    private static JSONObject setText(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        String text = cmd.optString("text", "");
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) throw new Exception("sem janela ativa");
        AccessibilityNodeInfo field = svc.focusedEditable(root);
        if (field == null) field = svc.findSearchFieldPublic(root);
        if (field == null) throw new Exception("nenhum campo editável na tela");
        svc.clickNodePublic(field);
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (!ok) throw new Exception("ACTION_SET_TEXT recusado pelo app");
        Abort.sleep(600);
        JSONObject data = new JSONObject().put("typed", text);
        if (cmd.optBoolean("submit", false)) {
            // Enter do IME via ação de acessibilidade (API 30+); nem todo app aceita.
            boolean submitted = false;
            try {
                submitted = field.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
            } catch (Exception ignored) {}
            data.put("submitted", submitted);
            Abort.sleep(800);
        }
        return data;
    }

    /** Digita no teclado na tela dos apps de TV, tecla a tecla pelo texto exato. */
    private static JSONObject typeKeyboard(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        String text = cmd.optString("text", "");
        if (text.isEmpty()) throw new Exception("type_keyboard precisa de {text}");
        StringBuilder typed = new StringBuilder();
        for (char ch : text.toLowerCase(Locale.ROOT).toCharArray()) {
            Abort.check();
            String want = ch == ' ' ? "espaco" : svc.normalizePublic(String.valueOf(ch));
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root == null) throw new Exception("sem janela ativa");
            List<AccessibilityNodeInfo> all = new ArrayList<>();
            svc.collectPublic(root, all);
            AccessibilityNodeInfo keyNode = null;
            for (AccessibilityNodeInfo node : all) {
                if (node.isEditable()) continue;
                String label = svc.nodeLabelNormPublic(node);
                for (String part : label.split("\\|")) {
                    if (part.trim().equals(want)) { keyNode = node; break; }
                }
                if (keyNode != null) break;
            }
            if (keyNode == null) {
                throw new Exception("tecla não encontrada no teclado: '" + ch
                        + "' (typed so far: " + typed.length() + " characters)");
            }
            if (!svc.clickNodePublic(keyNode)) {
                throw new Exception("clique na tecla '" + ch + "' falhou");
            }
            typed.append(ch);
            Abort.sleep(300);
        }
        Abort.sleep(600);
        return new JSONObject().put("typed", typed.toString());
    }

    /** A whole text, by input method, key events, field or keyboard; see {@link TextTyper}. */
    private static JSONObject typeText(JSONObject cmd) throws Exception {
        Object text = cmd.opt("text");
        return new JSONObject(TextTyper.type(new TvTextScreen(requireService()),
                text instanceof String ? (String) text : null,
                cmd.optBoolean("submit", false), cmd.optBoolean("append", false),
                cmd.optBoolean("keyEvents", true), cmd.optBoolean("inputMethod", true),
                cmd.isNull("clear") ? null : cmd.getBoolean("clear")));
    }

    /** Makes the field hold exactly the text; repeating it types nothing. */
    private static JSONObject ensureText(JSONObject cmd) throws Exception {
        Object text = cmd.opt("text");
        return new JSONObject(TextTyper.ensure(new TvTextScreen(requireService()),
                text instanceof String ? (String) text : null,
                cmd.optBoolean("submit", false), cmd.optBoolean("keyEvents", true)));
    }

    private static JSONObject typePrimeGrid(JSONObject cmd, int depth) throws Exception {
        TvAccessibilityService svc = requireService();
        PrimeGrid plan = new PrimeGrid(cmd.getString("text"), cmd.optString("start", "a"));
        List<String> packages = Arrays.asList(APPS.get("prime"));
        if (!packages.contains(foreground()))
            throw new Exception("Open Prime Video search and check the grid focus with a screenshot first");
        for (String direction : plan.keys) {
            Abort.check();
            if (!packages.contains(foreground()))
                throw new Exception("Prime Video lost foreground. Check search and focus before continuing");
            if ("ok".equals(direction)) guard(cmd, depth);
            // Apply the shortcut purchase guard even for a standalone grid command.
            key(new JSONObject().put("key", direction).put(IN_SHORTCUT, true));
            Abort.sleep(120);
        }
        return new JSONObject().put("via", "primeGrid").put("verified", false)
                .put("chars", plan.typed).put("deletes", plan.deletes)
                .put("presses", plan.keys.size()).put("finalKey", plan.finalKey())
                .put("row", plan.row).put("column", plan.column)
                .put("normalized", new JSONArray(plan.normalized))
                .put("skipped", new JSONArray(plan.skipped)).put("skippedCount", plan.skipped.size());
    }

    private static JSONObject key(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        String keyName = cmd.optString("key", "").toLowerCase(Locale.ROOT);
        boolean standaloneArrow = !cmd.optBoolean(IN_SHORTCUT) && keyName.matches("up|down|left|right");
        if (cmd.has("routes") && !standaloneArrow)
            throw new Exception("routes is only supported for standalone D-pad arrows");
        ArrowRoutes routes = new ArrowRoutes(cmd);
        if (keyName.matches("[0-9]+")) return digits(svc, keyName);
        if (keyName.matches(TYPING_KEYS)) return typingKey(svc, keyName);
        boolean ok;
        String via = null;
        switch (keyName) {
            case "back": ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); break;
            case "home": ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); break;
            case "up": case "down": case "left": case "right": case "ok":
                if (keyName.equals("ok") && cmd.optBoolean(IN_SHORTCUT)) {
                    refusePurchase(svc, svc.focusedNode());
                }
                via = dpad(svc, keyName, standaloneArrow, routes);
                ok = true;
                break;
            case "play_pause": return mediaKey(svc);
            default: throw new Exception("tecla desconhecida: " + keyName);
        }
        JSONObject data = new JSONObject().put("key", keyName).put("ok", ok);
        if (via != null) data.put("via", via);
        if (standaloneArrow) data.put("attempts", routes.attempts);
        AccessibilityNodeInfo focused = svc.focusedNode();
        data.put("focusedLabel", focused == null ? JSONObject.NULL
                : TvAccessibilityService.labelOfNode(focused));
        if (!ok) throw new Exception("tecla " + keyName + " não foi aceita");
        return data;
    }

    /** Keys that exist only as real key events. */
    private static final String TYPING_KEYS = "[a-z]|space|delete|enter";

    private static JSONObject typingKey(TvAccessibilityService svc, String keyName)
            throws Exception {
        int code = keyName.equals("space") ? KeyMap.SPACE : keyName.equals("delete") ? KeyMap.DEL
                : keyName.equals("enter") ? KeyMap.ENTER : KeyMap.of(keyName.charAt(0)).code;
        try (TextTyper.Keys keys = new TvTextScreen(svc).keys()) {
            keys.press(false, code);
        } catch (TextTyper.KeyFailure e) {
            throw new Exception("key " + keyName + " needs ADB key events: " + e.getMessage());
        }
        AccessibilityNodeInfo focused = svc.focusedNode();
        return new JSONObject().put("key", keyName).put("ok", true).put("via", "keyEvents")
                .put("focusedLabel", focused == null ? JSONObject.NULL
                        : labelWithoutFieldText(focused));
    }

    private static final int MAX_DIGITS = 32;

    /**
     * Types one or more digits, one at a time. An AccessibilityService cannot inject
     * KEYCODE_0..9 into another app, so each digit goes into the focused editable
     * field or, failing that, is clicked on an on-screen numeric keypad.
     * Errors never echo the digits (they may be a PIN).
     */
    private static JSONObject digits(TvAccessibilityService svc, String digits) throws Exception {
        if (digits.length() > MAX_DIGITS) {
            throw new Exception("too many digits (max " + MAX_DIGITS + ")");
        }
        boolean usedField = false;
        boolean usedPaste = false;
        boolean usedKeypad = false;
        // What this command already put in the current field (masked fields cannot be read).
        StringBuilder inField = new StringBuilder();
        for (int i = 0; i < digits.length(); i++) {
            Abort.check();
            char digit = digits.charAt(i);
            if (typeIntoFocusedField(svc, digit, inField)) {
                usedField = true;
            } else if (pasteIntoMaskedField(svc, digit)) {
                usedPaste = true;
                inField.setLength(0);
            } else if (clickKeypadDigit(svc, digit)) {
                // Field and paste paths already wait for verification. Keep keypad debounce.
                Abort.sleep(300);
                usedKeypad = true;
                inField.setLength(0);
            } else {
                throw new Exception("could not type digit " + (i + 1) + " of " + digits.length()
                        + " (" + i + " typed): no focused editable field accepted it and no "
                        + "on-screen numeric keypad (all of 0-9) was found");
            }
        }
        List<String> via = new ArrayList<>();
        if (usedField) via.add("focusedField");
        if (usedPaste) via.add("clipboardPaste");
        if (usedKeypad) via.add("screenKeypad");
        JSONObject data = new JSONObject().put("ok", true).put("via", String.join("+", via));
        // A sequence is never echoed back (see screenSummary).
        if (digits.length() > 1) return data.put("digits", digits.length());
        AccessibilityNodeInfo focused = svc.focusedNode();
        return data.put("key", digits)
                .put("focusedLabel", focused == null ? JSONObject.NULL
                        : labelWithoutFieldText(focused));
    }

    /** Inserts the digit at the cursor of the focused field; false if nothing changed. */
    private static boolean typeIntoFocusedField(TvAccessibilityService svc, char digit,
                                                StringBuilder inField) throws Exception {
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo field = svc.focusedEditable(root);
        if (field == null) return false;
        String before = fieldText(field);
        int start = field.getTextSelectionStart();
        int end = field.getTextSelectionEnd();
        String value;
        int cursor;
        if (field.isPassword()) {
            // The text comes back masked: rewriting it is only safe if we know all of it.
            if (before.isEmpty()) inField.setLength(0);
            else if (before.length() != inField.length()) return false;
            value = inField.toString() + digit;
            cursor = value.length();
        } else if (start >= 0 && end >= 0 && start <= before.length() && end <= before.length()) {
            int from = Math.min(start, end);
            value = before.substring(0, from) + digit + before.substring(Math.max(start, end));
            cursor = from + 1;
        } else {
            value = before + digit;
            cursor = value.length();
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false;
        Abort.sleep(200);
        // A field that is gone (e.g. the PIN was submitted) cannot be re-read.
        if (field.refresh()) {
            String after = fieldText(field);
            if (field.isPassword()) {
                if (!maskedChange(before.length(), after.length(), value.length())) return false;
            } else if (!after.equals(value) && after.equals(before)) {
                return false;
            }
            if (cursor < value.length() && after.equals(value)) {
                Bundle selection = new Bundle();
                selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor);
                selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor);
                field.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection);
            }
        }
        inField.setLength(0);
        inField.append(value);
        return true;
    }

    /**
     * For a masked field that already holds text we do not know (e.g. the remote sends one
     * digit per command). SET_TEXT would have to rewrite the whole value, so this pastes
     * the digit at the cursor instead: ACTION_PASTE is the only accessibility action that
     * inserts without the current text. The digit is on the clipboard just for the paste.
     */
    private static boolean pasteIntoMaskedField(TvAccessibilityService svc, char digit)
            throws Exception {
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo field = svc.focusedEditable(root);
        if (field == null || !field.isPassword() || fieldText(field).isEmpty()) return false;

        ClipboardManager clipboard = onMain(svc,
                () -> (ClipboardManager) svc.getSystemService(Context.CLIPBOARD_SERVICE));
        // Android 10+ hides the clipboard from background apps: this is usually null.
        ClipData previous = onMain(svc, clipboard::getPrimaryClip);
        ClipData clip = ClipData.newPlainText("", String.valueOf(digit));
        if (Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        try {
            onMain(svc, () -> { clipboard.setPrimaryClip(clip); return null; });
            // Text fields only offer ACTION_PASTE once the clipboard has something.
            if (!field.refresh() || !field.getActionList()
                    .contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)) {
                return false;
            }
            int length = fieldText(field).length();
            int selected = Math.abs(field.getTextSelectionEnd() - field.getTextSelectionStart());
            if (!field.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return false;
            Abort.sleep(300);
            // A field that is gone (e.g. the PIN was submitted) cannot be re-read.
            return !field.refresh()
                    || maskedChange(length, fieldText(field).length(), length - selected + 1);
        } finally {
            onMain(svc, () -> {
                if (previous != null) clipboard.setPrimaryClip(previous);
                else clipboard.clearPrimaryClip();
                return null;
            });
        }
    }

    /**
     * True when a masked field reached the expected length, false when it did not move (the
     * next route may be tried). Anything else must not be retried: it could type twice.
     */
    private static boolean maskedChange(int before, int after, int expected) throws Exception {
        if (after == expected) return true;
        if (after == before) return false;
        throw new Exception("the masked field changed unexpectedly; check the screen before retrying");
    }

    /** ClipboardManager is used from the main thread. */
    private static <T> T onMain(TvAccessibilityService svc, Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<>(task);
        svc.postToMain(future);
        return future.get(5, TimeUnit.SECONDS);
    }

    private static String fieldText(AccessibilityNodeInfo field) {
        CharSequence text = field.getText();
        return text == null || field.isShowingHintText() ? "" : text.toString();
    }

    /**
     * Clicks the digit on a numeric keypad. A window only counts as having one when all
     * ten digits are visible as separate clickable/focusable keys, so that a lone "1"
     * (episode, rank, profile) is never clicked by mistake.
     */
    private static boolean clickKeypadDigit(TvAccessibilityService svc, char digit) {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        AccessibilityNodeInfo active = svc.getRootInActiveWindow();
        if (active != null) roots.add(active);
        for (android.view.accessibility.AccessibilityWindowInfo w : svc.windowsPublic()) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root != null && !root.equals(active)) roots.add(root);
        }
        for (AccessibilityNodeInfo root : roots) {
            List<AccessibilityNodeInfo> all = new ArrayList<>();
            svc.collectPublic(root, all);
            Map<Character, AccessibilityNodeInfo> keys = new java.util.HashMap<>();
            for (AccessibilityNodeInfo node : all) {
                if (node.isEditable() || !node.isVisibleToUser()) continue;
                for (String part : svc.nodeLabelNormPublic(node).split("\\|")) {
                    String label = part.trim();
                    if (!label.matches("[0-9]")) continue;
                    AccessibilityNodeInfo target = keyTarget(node);
                    if (target != null) keys.putIfAbsent(label.charAt(0), target);
                }
            }
            if (keys.size() == 10) {
                // ACTION_CLICK only: a tap gesture "succeeds" even when a TV app ignores it.
                return keys.get(digit).performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
        }
        return false;
    }

    /** The node itself or a close ancestor that acts as the key. */
    private static AccessibilityNodeInfo keyTarget(AccessibilityNodeInfo node) {
        for (int level = 0; node != null && level < 3; level++, node = node.getParent()) {
            if (node.isClickable() || node.isFocusable()) return node;
        }
        return null;
    }

    static final class ArrowRoutes {
        private static final List<String> NAMES = Arrays.asList("globalAction", "focus", "geometric",
                "accessibilityFocus", "scrollAction", "movementGranularity", "gestureSwipe", "keyEvents");
        private final Set<String> filter = new HashSet<>();
        final JSONArray attempts = new JSONArray();

        ArrowRoutes(JSONObject cmd) throws Exception {
            if (cmd == null || !cmd.has("routes")) return;
            JSONArray list = cmd.optJSONArray("routes");
            if (list == null || list.length() == 0)
                throw new IllegalArgumentException("routes must be a nonempty array of D-pad route names");
            for (int i = 0; i < list.length(); i++) {
                Object name = list.get(i);
                if (!NAMES.contains(name) || !filter.add((String) name))
                    throw new IllegalArgumentException("Expected unique D-pad routes from " + NAMES);
            }
        }

        boolean attempt(String name) {
            if (!filter.isEmpty() && !filter.contains(name)) return false;
            attempts.put(name);
            return true;
        }
    }

    private static String dpad(TvAccessibilityService svc, String key, boolean allowProbes,
                               ArrowRoutes routes) throws Exception {
        int globalAction, focusDirection;
        switch (key) {
            case "up": globalAction = 16; focusDirection = android.view.View.FOCUS_UP; break;
            case "down": globalAction = 17; focusDirection = android.view.View.FOCUS_DOWN; break;
            case "left": globalAction = 18; focusDirection = android.view.View.FOCUS_LEFT; break;
            case "right": globalAction = 19; focusDirection = android.view.View.FOCUS_RIGHT; break;
            case "ok": globalAction = 20; focusDirection = -1; break;
            default: throw new Exception("Unknown D-pad key: " + key);
        }
        // Ação global de D-pad é Android 13+, mas alguns fabricantes aceitam antes.
        // The global action codes map to DPAD_UP (19) .. DPAD_CENTER (23).
        if (routes.attempt("globalAction")) {
            try (Abort.AutoCloseableKey own = Abort.ownKeys(globalAction + 3)) {
                if (svc.performGlobalAction(globalAction)) return "globalAction";
            }
        }
        if (focusDirection == -1) { // ok
            AccessibilityNodeInfo focused = svc.focusedNode();
            if (focused != null && svc.clickNodePublic(focused)) return "focusedClick";
            throw new Exception("key ok: global action failed and no focused node accepted the click");
        }
        String via = moveFocus(svc, focusDirection, routes);
        if (via != null) return via;
        if (allowProbes) {
            via = probeArrow(svc, focusDirection, routes);
            if (via != null) return via;
        }
        Abort.check();
        String reason = "";
        if (routes.attempt("keyEvents")) {
            // TvTextScreen.press registers the injected key with Abort.ownKeys.
            try (TextTyper.Keys keys = new TvTextScreen(svc).keys()) {
                keys.press(false, globalAction + 3);
                return "keyEvents";
            } catch (TextTyper.KeyFailure e) {
                reason = " " + e.getMessage();
            }
        }
        Abort.check();
        throw new CommandError("dpad_failed", "key " + key
                + ": no D-pad route moved focus on this TV (tried " + routes.attempts + ")."
                + reason + " Check the screen with a screenshot or try paired ADB.",
                new JSONObject().put("data", new JSONObject().put("attempts", routes.attempts)));
    }

    private static String moveFocus(TvAccessibilityService svc, int focusDirection, ArrowRoutes routes) {
        boolean search = routes.attempt("focus");
        AccessibilityNodeInfo focused = svc.focusedNode();
        if (focused == null) {
            if (!search) {
                routes.attempt("geometric"); // No origin for directional geometry.
                return null;
            }
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root == null) return null;
            List<AccessibilityNodeInfo> all = new ArrayList<>();
            svc.collectPublic(root, all);
            for (AccessibilityNodeInfo node : all) {
                if (node.isFocusable() && node.isVisibleToUser()) {
                    return node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ? "focus" : null;
                }
            }
            return null;
        }
        AccessibilityNodeInfo next = search ? focused.focusSearch(focusDirection) : null;
        if (next != null && (next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                || next.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS))) {
            return "focus";
        }
        if (!routes.attempt("geometric")) return null;
        AccessibilityNodeInfo best = directionalNode(svc, focused, focusDirection, false);
        if (best == null) return null;
        return (best.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                || best.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS))
                ? "geometric" : null;
    }

    private static AccessibilityNodeInfo directionalNode(TvAccessibilityService svc,
            AccessibilityNodeInfo focused, int focusDirection, boolean relaxed) {
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return null;
        Rect fb = new Rect();
        if (focused != null) focused.getBoundsInScreen(fb);
        if (relaxed && fb.isEmpty()) {
            android.util.DisplayMetrics dm = svc.getResources().getDisplayMetrics();
            fb.set(0, 0, dm.widthPixels, dm.heightPixels);
        }
        int fcx = fb.centerX(), fcy = fb.centerY();
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        svc.collectPublic(root, all);
        AccessibilityNodeInfo best = null;
        double bestScore = Double.MAX_VALUE;
        for (AccessibilityNodeInfo node : all) {
            if (node.equals(focused) || !node.isVisibleToUser()) continue;
            if (!node.isFocusable() && !(relaxed && (node.isClickable()
                    || !android.text.TextUtils.isEmpty(node.getText())
                    || !android.text.TextUtils.isEmpty(node.getContentDescription())))) continue;
            android.graphics.Rect b = new android.graphics.Rect();
            node.getBoundsInScreen(b);
            if (b.width() <= 0 || b.height() <= 0) continue;
            int cx = b.centerX(), cy = b.centerY();
            int dx = cx - fcx, dy = cy - fcy;
            int primary, perp;
            switch (focusDirection) {
                case android.view.View.FOCUS_LEFT:  primary = -dx; perp = Math.abs(dy); break;
                case android.view.View.FOCUS_RIGHT: primary = dx;  perp = Math.abs(dy); break;
                case android.view.View.FOCUS_UP:    primary = -dy; perp = Math.abs(dx); break;
                default:                            primary = dy;  perp = Math.abs(dx); break;
            }
            if (primary <= 10) continue;
            double score = primary + perp * 2.5;
            if (score < bestScore) { bestScore = score; best = node; }
        }
        return best;
    }

    /** A successful dispatch alone says nothing about whether the app responded. */
    private static boolean probe(TvAccessibilityService svc, java.util.function.BooleanSupplier send)
            throws Exception {
        Abort.check();
        String before = signature(svc, true);
        AccessibilityNodeInfo focus = svc.focusedNode();
        Abort.check();
        if (!send.getAsBoolean()) return false;
        long deadline = SystemClock.uptimeMillis() + 500;
        do {
            Abort.sleep(100);
            if (!java.util.Objects.equals(focus, svc.focusedNode())
                    || !before.equals(signature(svc, true))) return true;
        } while (SystemClock.uptimeMillis() < deadline);
        return false;
    }

    private static String probeArrow(TvAccessibilityService svc, int direction, ArrowRoutes routes)
            throws Exception {
        AccessibilityNodeInfo focus = svc.focusedNode();
        if (routes.attempt("accessibilityFocus")) {
            AccessibilityNodeInfo target = directionalNode(svc, focus, direction, true);
            if (target != null && (probe(svc, () -> target.performAction(
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS))
                    || probe(svc, () -> target.performAction(AccessibilityNodeInfo.ACTION_FOCUS))))
                return "accessibilityFocus";
        }

        boolean forward = direction == android.view.View.FOCUS_DOWN
                || direction == android.view.View.FOCUS_RIGHT;
        Set<AccessibilityNodeInfo> nodes = new LinkedHashSet<>();
        for (AccessibilityNodeInfo n = focus; n != null && nodes.size() < 32; n = n.getParent()) {
            if (!nodes.add(n)) break;
        }
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root != null) {
            nodes.add(root);
            List<AccessibilityNodeInfo> all = new ArrayList<>();
            svc.collectPublic(root, all);
            for (AccessibilityNodeInfo n : all)
                if (n.isScrollable() && n.isVisibleToUser()) nodes.add(n);
        }
        // Each accepted-but-invisible probe waits ~500 ms: cap the tries so one
        // arrow cannot stall for many seconds before the gesture/ADB routes.
        if (routes.attempt("scrollAction")) {
            int action = forward ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
            int tried = 0;
            for (AccessibilityNodeInfo n : nodes) {
                if (tried++ >= 6) break;
                if (probe(svc, () -> n.performAction(action))) return "scrollAction";
            }
        }
        int units = AccessibilityNodeInfo.MOVEMENT_GRANULARITY_LINE
                | AccessibilityNodeInfo.MOVEMENT_GRANULARITY_PAGE;
        if (nodes.stream().anyMatch(n -> (n.getMovementGranularities() & units) != 0)
                && routes.attempt("movementGranularity")) {
            int action = forward ? AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY
                    : AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY;
            int tried = 0;
            for (AccessibilityNodeInfo n : nodes) {
                for (int unit : new int[]{AccessibilityNodeInfo.MOVEMENT_GRANULARITY_LINE,
                        AccessibilityNodeInfo.MOVEMENT_GRANULARITY_PAGE}) {
                    if ((n.getMovementGranularities() & unit) == 0 || tried++ >= 6) continue;
                    Bundle args = new Bundle();
                    args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT, unit);
                    if (probe(svc, () -> n.performAction(action, args))) return "movementGranularity";
                }
            }
        }
        if (routes.attempt("gestureSwipe")) {
            android.util.DisplayMetrics dm = svc.getResources().getDisplayMetrics();
            int x = dm.widthPixels / 2, y = dm.heightPixels / 2;
            boolean horizontal = direction == android.view.View.FOCUS_LEFT
                    || direction == android.view.View.FOCUS_RIGHT;
            int delta = Math.round((horizontal ? dm.widthPixels : dm.heightPixels)
                    * (forward ? -0.18f : 0.18f));
            if (probe(svc, () -> svc.swipePublic(x, y, horizontal ? x + delta : x,
                    horizontal ? y : y + delta, 120))) return "gestureSwipe";
        }
        return null;
    }

    private static JSONObject mediaKey(TvAccessibilityService svc) throws Exception {
        MediaController controller = pickMediaController(svc, null);
        if (controller != null) {
            controller.dispatchMediaButtonEvent(
                    new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
            controller.dispatchMediaButtonEvent(
                    new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
            Abort.sleep(500);
            return new JSONObject().put("key", "play_pause").put("via", "mediaSession");
        }
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root != null) {
            AccessibilityNodeInfo button = svc.findClickableByText(root, "pause");
            if (button == null) button = svc.findClickableByText(root, "play");
            if (button != null && svc.clickNodePublic(button)) {
                Abort.sleep(500);
                return new JSONObject().put("key", "play_pause").put("via", "botaoNaTela");
            }
        }
        throw new Exception("sem sessão de mídia nem botão play/pause na tela");
    }

    private static JSONObject volume(Context context, JSONObject cmd) throws Exception {
        int delta = Math.max(-10, Math.min(10, cmd.optInt("delta", 0)));
        if (delta == 0 && cmd.has("level")) {
            AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int level = Math.max(0, Math.min(max, cmd.optInt("level", 0)));
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0);
            return new JSONObject().put("level", level).put("max", max);
        }
        if (delta == 0) throw new Exception("volume precisa de {delta} ou {level}");
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        int direction = delta > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
        for (int i = 0; i < Math.abs(delta); i++) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0);
        }
        return new JSONObject()
                .put("level", audio.getStreamVolume(AudioManager.STREAM_MUSIC))
                .put("max", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
    }

    private static JSONObject media(Context context, JSONObject cmd) throws Exception {
        String action = cmd.optString("action", "").toLowerCase(Locale.ROOT);
        String[] wanted = null;
        if (cmd.has("package")) {
            Object value = cmd.opt("package");
            String raw = value instanceof String ? ((String) value).trim() : "";
            if (raw.isEmpty()) throw new Exception("media: package must be a non-empty string");
            wanted = APPS.get(raw.toLowerCase(Locale.ROOT));
            if (wanted == null) wanted = new String[]{raw};
        }
        MediaController controller = pickMediaController(context, wanted);
        if (controller == null) {
            throw new Exception(wanted == null
                    ? "nenhuma sessão de mídia (acesso a notificações ativado?)"
                    : "no media session for " + cmd.optString("package")
                            + " (is it playing something? is notification access on?)");
        }
        switch (action) {
            case "play": controller.getTransportControls().play(); break;
            case "pause": controller.getTransportControls().pause(); break;
            case "next": controller.getTransportControls().skipToNext(); break;
            case "previous": controller.getTransportControls().skipToPrevious(); break;
            default: throw new Exception("ação de mídia desconhecida: " + action);
        }
        Abort.sleep(600);
        return new JSONObject().put("action", action)
                .put("package", controller.getPackageName())
                .put("sessions", mediaSessionsJson(context));
    }

    private static JSONObject waitForText(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        String text = cmd.optString("text", "").trim();
        if (text.isEmpty()) throw new Exception("wait_for_text precisa de {text}");
        long timeout = Math.min(60000, Math.max(1000, cmd.optLong("timeoutMs", 15000)));
        long deadline = SystemClock.uptimeMillis() + timeout;
        String needle = svc.normalizePublic(text);
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root != null) {
                List<AccessibilityNodeInfo> all = new ArrayList<>();
                svc.collectPublic(root, all);
                for (AccessibilityNodeInfo node : all) {
                    if (svc.nodeLabelNormPublic(node).contains(needle)) {
                        return new JSONObject().put("found", TvAccessibilityService.labelOfNode(node));
                    }
                }
            }
            Abort.sleep(500);
        }
        throw new Exception("texto \"" + text + "\" não apareceu em " + timeout + "ms");
    }

    // ---------- atalhos ----------

    private static JSONObject shortcut(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        String action = cmd.optString("action", "");
        String app = cmd.optString("app", "max").toLowerCase(Locale.ROOT);
        if (!"max".equals(app)) {
            throw new Exception("atalho pronto só existe para o Max por enquanto: " + app);
        }
        if (svc.isAutoRunning()) throw new Exception("já há uma automação rodando");
        CountDownLatch latch = new CountDownLatch(1);
        long generation = Abort.generation();
        boolean[] ok = {false};
        String[] message = {""};
        svc.autoDoneListener = (success, msg) -> {
            ok[0] = success;
            message[0] = msg;
            latch.countDown();
        };
        switch (action) {
            case "search_play": {
                String query = cmd.optString("query", "").trim();
                if (query.isEmpty()) throw new Exception("search_play precisa de {query}");
                svc.postToMain(() -> {
                    if (generation == Abort.generation()) svc.searchAndPlayOnMax(query);
                });
                break;
            }
            case "resume_continue_watching":
                svc.postToMain(() -> {
                    if (generation == Abort.generation()) svc.playOnMax("");
                });
                break;
            default:
                svc.autoDoneListener = null;
                throw new Exception("atalho desconhecido: " + action);
        }
        long deadline = SystemClock.uptimeMillis() + 90000;
        boolean finished = false;
        while (!finished && SystemClock.uptimeMillis() < deadline) {
            finished = latch.await(200, TimeUnit.MILLISECONDS);
            if (Abort.aborted()) break;
        }
        svc.autoDoneListener = null;
        Abort.check();
        Gate.Found gate = svc.autoGate();
        if (gate != null) throw CommandError.needsUser(gate, svc.foregroundPackage());
        if (!finished) throw new Exception("automação não terminou em 90s");
        JSONObject data = new JSONObject()
                .put("action", action)
                .put("message", message[0])
                .put("log", svc.autoLogText());
        if (!ok[0]) throw new Exception(message[0]);
        return data;
    }

    private static SharedPreferences shortcutPrefs(Context context) {
        return context.getSharedPreferences("shortcuts", Context.MODE_PRIVATE);
    }

    private static List<String> shortcutNames(Context context) {
        List<String> names = new ArrayList<>(shortcutPrefs(context).getAll().keySet());
        java.util.Collections.sort(names);
        return names;
    }

    private static JSONObject saveShortcut(Context context, JSONObject cmd) throws Exception {
        String name = cmd.optString("name", "").trim();
        JSONArray steps = cmd.optJSONArray("steps");
        if (name.isEmpty() || steps == null || steps.length() == 0) {
            throw new Exception("save_shortcut precisa de {name, steps:[...]}");
        }
        if (steps.length() > 50) throw new Exception("atalho com passos demais (máx. 50)");
        for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            String stepCmd = step == null ? "" : step.optString("cmd", "");
            // Keyboard registrations are not steps; typing on one is.
            if (stepCmd.isEmpty() || stepCmd.equals("app_action") || stepCmd.contains("_app_schema")
                    || stepCmd.equals("save_shortcut")
                    || stepCmd.equals("delete_shortcut") || stepCmd.equals("run_shortcut")
                    || stepCmd.equals("save_keyboard") || stepCmd.equals("delete_keyboard")
                    || stepCmd.equals("import_keyboards")) {
                throw new Exception("passo inválido no atalho: " + stepCmd);
            }
            checkStep(step, i);
        }
        JSONObject stored = new JSONObject()
                .put("description", cmd.optString("description", ""))
                .put("steps", steps);
        shortcutPrefs(context).edit().putString(name, stored.toString()).apply();
        return new JSONObject().put("saved", name).put("steps", steps.length());
    }

    private static JSONObject runShortcut(Context context, JSONObject cmd, int depth) throws Exception {
        if (depth > 0) throw new Exception("run_shortcut aninhado não é permitido");
        String name = cmd.optString("name", "").trim();
        String stored = shortcutPrefs(context).getString(name, null);
        if (stored == null) throw new Exception("shortcut not found: " + name);
        JSONArray steps = storedSteps(stored);
        substituteParams(steps, shortcutParams(cmd));
        return runSteps(context, cmd, depth, name, steps, null);
    }

    private static JSONObject runSteps(Context context, JSONObject cmd, int depth, String name,
                                       JSONArray steps, JSONObject actionData) throws Exception {
        // Validate everything before touching the TV.
        List<StepPolicy> policies = new ArrayList<>();
        for (int i = 0; i < steps.length(); i++) {
            policies.add(checkStep(steps.getJSONObject(i), i));
        }
        JSONArray stepResults = new JSONArray();
        JSONArray failed = new JSONArray();
        boolean typed = actionData != null;
        JSONObject data = actionData == null ? shortcutData(name, stepResults)
                : actionData.put("stepResults", stepResults);
        try {
            for (int i = 0; i < steps.length(); i++) {
                Abort.check();
                if (actionData != null) checkGate();
                JSONObject step = steps.getJSONObject(i);
                StepPolicy policy = policies.get(i);
                if (!step.has("id")) step.put("id", name + "-" + (i + 1));
                step.put(IN_SHORTCUT, true);
                // From the first typing step on, results never carry field contents.
                typed |= isTyping(step);
                if (typed) {
                    step.put(HIDE_LABEL, true);
                    cmd.put(HIDE_LABEL, true);
                }
                JSONObject result = runStep(context, step, policy, i, depth);
                if (actionData != null) result = appStepResult(result);
                else if (typed) redact(result);
                stepResults.put(result);
                if (result.optBoolean("ok")) continue;
                String code = result.optString("code");
                if (actionData != null && (!policy.continueOnFail || !code.isEmpty())) {
                    if (code.isEmpty()) checkGate();
                    JSONObject fields = new JSONObject().put("data", data);
                    if (result.has("needsUser")) fields.put("needsUser", result.get("needsUser"));
                    throw new CommandError(code.isEmpty() ? "app_action_failed" : code,
                            CommandError.ABORTED.equals(code) ? Abort.MESSAGE :
                            "App action stopped at step " + (i + 1) + " (" + step.getString("cmd") + ")", fields);
                }
                // Never retried nor skipped over: the person decides.
                if (CommandError.ABORTED.equals(code) || CommandError.NEEDS_USER.equals(code)) {
                    throw stoppedShortcut(name, i, result, stepResults);
                }
                if (policy.continueOnFail) {
                    failed.put(i + 1);
                    continue;
                }
                checkGate();
                throw stoppedShortcut(name, i, result, stepResults);
            }
            // The last step may have landed on one of these screens.
            checkGate();
        } catch (Abort.Aborted e) {
            throw new CommandError(CommandError.ABORTED, e.getMessage(), new JSONObject()
                    .put("data", data));
        } catch (CommandError e) {
            if (!e.fields.has("data")) e.fields.put("data", data);
            throw e;
        }
        if (failed.length() > 0) data.put("failedSteps", failed);
        return data;
    }

    private static StepPolicy checkStep(JSONObject step, int index) throws Exception {
        try {
            return StepPolicy.of(step);
        } catch (Exception e) {
            throw new Exception("step " + (index + 1) + ": " + e.getMessage());
        }
    }

    private static JSONObject shortcutData(String name, JSONArray stepResults) throws Exception {
        return new JSONObject().put("shortcut", name).put("stepResults", stepResults);
    }

    /** params as strings. Anything but strings, numbers and booleans is refused. */
    private static Map<String, String> shortcutParams(JSONObject cmd) throws Exception {
        Map<String, String> values = new LinkedHashMap<>();
        if (!cmd.has("params") || cmd.isNull("params")) return values;
        JSONObject params = cmd.optJSONObject("params");
        if (params == null) throw new Exception("params must be an object");
        for (java.util.Iterator<String> keys = params.keys(); keys.hasNext();) {
            String key = keys.next();
            Object value = params.get(key);
            if (!(value instanceof String || value instanceof Number || value instanceof Boolean)) {
                throw new Exception("param " + key + " must be a string, number or boolean");
            }
            values.put(key, params.optString(key));
        }
        return values;
    }

    /** Substitutes inside string values only, at any depth; keys and structure never change. */
    static Object substituteParams(Object node, Map<String, String> params)
            throws Exception {
        if (node instanceof String) return ShortcutParams.substitute((String) node, params);
        if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.length(); i++) {
                array.put(i, substituteParams(array.get(i), params));
            }
        } else if (node instanceof JSONObject) {
            JSONObject object = (JSONObject) node;
            List<String> keys = new ArrayList<>();
            object.keys().forEachRemaining(keys::add);
            for (String key : keys) object.put(key, substituteParams(object.get(key), params));
        }
        return node;
    }

    private static void checkGate() throws Exception {
        TvAccessibilityService svc = TvAccessibilityService.instance;
        Gate.Found found = screenGate(svc);
        if (found != null) throw CommandError.needsUser(found, svc.foregroundPackage());
    }

    private static Exception stoppedShortcut(String name, int index, JSONObject result,
                                             JSONArray stepResults) throws Exception {
        String message = "atalho " + name + " parou no passo " + (index + 1) + ": "
                + result.optString("error") + " | " + shortcutData(name, stepResults);
        String code = result.optString("code");
        if (code.isEmpty()) return new Exception(message);
        JSONObject fields = new JSONObject().put("data", shortcutData(name, stepResults));
        if (result.has("needsUser")) fields.put("needsUser", result.get("needsUser"));
        return new CommandError(code, message, fields);
    }

    /** One step with its expect and retries. */
    private static JSONObject runStep(Context context, JSONObject step, StepPolicy policy,
                                      int index, int depth) throws Exception {
        WaitFor expect = policy.expect == null ? null
                : new WaitFor(requireService(), policy.expect);
        // screenChanged compares with the screen as it was before the step.
        if (expect != null) expect.baseline();
        JSONObject result = null;
        String expected = expect == null ? "none" : "notRun";
        int attempts = 0;
        boolean commandOk = false;
        while (attempts <= policy.retry) {
            if (attempts > 0) {
                Abort.sleep(StepPolicy.RETRY_DELAY_MS);
                // It worked, only slowly: doing it again would act on the new screen.
                if (commandOk && expect.holds()) {
                    expected = "ok";
                    result.put("ok", true);
                    result.remove("error");
                    break;
                }
            }
            attempts++;
            result = executeOne(context, step, depth + 1);
            commandOk = result.optBoolean("ok");
            String code = result.optString("code");
            if (CommandError.ABORTED.equals(code) || CommandError.NEEDS_USER.equals(code)) break;
            if (commandOk && expect != null) {
                try {
                    expect.run();
                    expected = "ok";
                } catch (Abort.Aborted e) {
                    throw e;
                } catch (Exception e) {
                    expected = "failed";
                    // The full message quotes the conditions, which may hold typed text.
                    result.put("ok", false);
                    result.put("error", "expect not met in time: " + expect.keys());
                }
            }
            if (result.optBoolean("ok")) break;
        }
        boolean ok = result.optBoolean("ok");
        if (policy.declared || !ok) {
            JSONObject report = new JSONObject().put("index", index + 1)
                    .put("attempts", attempts).put("expect", expected);
            if (!ok) report.put("onFail", policy.continueOnFail ? "continue" : "stop");
            result.put("step", report);
        }
        return result;
    }

    private static boolean isTyping(JSONObject step) {
        String cmd = step.optString("cmd");
        return cmd.equals("type_prime_grid") || cmd.equals("type_text") || cmd.equals("ensure_text")
                || cmd.equals("set_text") || cmd.equals("type_keyboard")
                || cmd.equals("type_on_keyboard") || !typedDigits(step).isEmpty()
                || cmd.equals("key") && step.optString("key").toLowerCase(Locale.ROOT)
                        .matches(TYPING_KEYS);
    }

    /** Removes what was typed, and anything that could echo it, from a step result. */
    private static void redact(JSONObject result) throws Exception {
        // wait_for errors quote the conditions and the focused label.
        if (result.optString("cmd").startsWith("wait_for") && result.has("error")) {
            result.put("error", result.optString("error")
                    .replaceAll("\"(?:[^\"\\\\]|\\\\.)*\"", "\"...\""));
        }
        JSONObject data = result.optJSONObject("data");
        if (data == null) return;
        for (String key : new String[]{"typed", "fieldText", "normalized", "skipped",
                "focusedLabel", "satisfied", "finalKey", "row", "column"}) {
            data.remove(key);
        }
    }

    private static JSONObject listShortcuts(Context context) throws Exception {
        JSONArray list = new JSONArray();
        SharedPreferences prefs = shortcutPrefs(context);
        for (String name : shortcutNames(context)) {
            String stored = prefs.getString(name, "[]");
            list.put(new JSONObject().put("name", name)
                    .put("description", storedDescription(stored))
                    .put("steps", storedSteps(stored)));
        }
        return new JSONObject().put("shortcuts", list);
    }

    private static JSONArray storedSteps(String stored) throws Exception {
        stored = stored.trim();
        if (stored.startsWith("{")) return new JSONObject(stored).optJSONArray("steps");
        return new JSONArray(stored); // formato antigo: só a lista de passos
    }

    private static String storedDescription(String stored) {
        try {
            stored = stored.trim();
            if (stored.startsWith("{")) return new JSONObject(stored).optString("description", "");
        } catch (Exception ignored) { }
        return "";
    }

    private static JSONObject importShortcuts(Context context, JSONObject cmd) throws Exception {
        JSONArray list = cmd.optJSONArray("shortcuts");
        if (list == null) throw new Exception("import_shortcuts precisa de {shortcuts:[{name,description,steps}]}");
        int imported = 0;
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.getJSONObject(i);
            JSONObject save = new JSONObject()
                    .put("name", item.optString("name", ""))
                    .put("description", item.optString("description", ""))
                    .put("steps", item.optJSONArray("steps"));
            saveShortcut(context, save);
            imported++;
        }
        return new JSONObject().put("imported", imported);
    }

    private static JSONObject deleteShortcut(Context context, JSONObject cmd) throws Exception {
        String name = cmd.optString("name", "").trim();
        if (!shortcutPrefs(context).contains(name)) {
            throw new Exception("shortcut not found: " + name);
        }
        shortcutPrefs(context).edit().remove(name).apply();
        return new JSONObject().put("deleted", name);
    }

    private static JSONObject appSchemas(Context context, JSONObject cmd, int depth) throws Exception {
        if (depth != 0) throw new Exception("App schema commands must be standalone");
        SharedPreferences prefs = context.getSharedPreferences("app_schemas", Context.MODE_PRIVATE);
        String name = cmd.getString("cmd");
        if (name.equals("list_app_schemas") || name.equals("export_app_schemas")) {
            JSONArray list = new JSONArray();
            for (String key : new java.util.TreeSet<>(prefs.getAll().keySet()))
                list.put(new JSONObject(prefs.getString(key, "{}")));
            return new JSONObject().put("schemas", list);
        }
        if (name.equals("delete_app_schema")) {
            String app = AppSchema.slug(cmd, "app");
            if (!prefs.contains(app)) throw new Exception("Schema not found: " + app);
            prefs.edit().remove(app).apply();
            return new JSONObject().put("deleted", app);
        }
        if (name.equals("app_action")) {
            cmd.put(HIDE_LABEL, true);
            String app = AppSchema.slug(cmd, "app");
            String stored = prefs.getString(app, null);
            JSONObject schema = stored == null ? null : AppSchema.normalize(new JSONObject(stored));
            AppSchema.checkAdb(schema, cmd, AdbFix.isPaired(context));
            JSONArray steps = AppSchema.plan(schema, cmd);
            for (int i = 0; i < steps.length(); i++) {
                JSONObject step = steps.getJSONObject(i);
                if ("type_on_keyboard".equals(step.getString("cmd"))) {
                    String keyboard = step.getString("name");
                    if (!keyboardPrefs(context).contains(keyboard))
                        throw new Exception("Keyboard not found: " + keyboard + ". Use save_keyboard first.");
                }
            }
            JSONObject data = new JSONObject().put("app", app).put("action", AppSchema.action(cmd))
                    .put("schemaVersion", schema.get("version")).put("updatedAt", schema.get("updatedAt"));
            return runSteps(context, cmd, depth, app, steps, data);
        }
        boolean save = name.equals("save_app_schema");
        JSONArray list;
        if (save) {
            JSONObject record = cmd.has("schema") ? cmd.getJSONObject("schema") : new JSONObject(cmd.toString());
            if (!cmd.has("schema")) {
                record.remove("cmd");
                record.remove("id");
            }
            list = new JSONArray().put(record);
        } else {
            list = cmd.getJSONArray("schemas");
        }
        Map<String, JSONObject> records = AppSchema.prepare(list, save, nowIso(),
                app -> new JSONObject(prefs.getString(app, "{}")).optInt("version"));
        SharedPreferences.Editor edit = prefs.edit();
        for (Map.Entry<String, JSONObject> entry : records.entrySet())
            edit.putString(entry.getKey(), entry.getValue().toString());
        edit.apply();
        return save ? records.values().iterator().next() : new JSONObject()
                .put("imported", records.size()).put("apps", new JSONArray(records.keySet()));
    }

    // Report execution without echoing labels, screenshots, URLs, typed text or media titles.
    static JSONObject appStepResult(JSONObject result) throws Exception {
        JSONObject summary = new JSONObject();
        for (String key : new String[]{"cmd", "ok", "ms", "step", "code", "needsUser"})
            if (result.has(key)) summary.put(key, result.get(key));
        JSONObject data = result.optJSONObject("data");
        if (data != null) {
            JSONObject details = new JSONObject();
            for (String key : new String[]{"via", "verified", "chars", "characters", "mismatch",
                    "skippedCount", "submitted", "elapsedMs", "polls", "cursor", "keyboard"})
                if (data.has(key)) details.put(key, data.get(key));
            if (details.length() > 0) summary.put("data", details);
        }
        return summary;
    }

    // ---------- blind keyboards ----------

    private static SharedPreferences keyboardPrefs(Context context) {
        return context.getSharedPreferences("keyboards", Context.MODE_PRIVATE);
    }

    private static List<String> keyboardNames(Context context) {
        List<String> names = new ArrayList<>(keyboardPrefs(context).getAll().keySet());
        java.util.Collections.sort(names);
        return names;
    }

    /** A keyboard as the agent sent it, validated; version/updatedAt only when it carried them. */
    private static final class KeyboardSpec {
        String name;
        String app;
        String pkg;
        JSONArray rows;
        int cursorRow, cursorCol;
        boolean wrapX, wrapY;
        String source = "";
        String notes = "";
        int version;        // 0: not given
        String updatedAt;   // null: not given
    }

    private static final java.util.regex.Pattern KEYBOARD_NAME =
            java.util.regex.Pattern.compile("[a-z0-9][a-z0-9_-]{0,39}");
    private static final java.util.regex.Pattern PACKAGE_NAME =
            java.util.regex.Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    private static String keyboardText(JSONObject src, String field, int max) throws Exception {
        if (!src.has(field) || src.isNull(field)) return "";
        Object value = src.get(field);
        if (!(value instanceof String)) throw new Exception(field + " must be a string");
        if (((String) value).length() > max) {
            throw new Exception(field + " too long (max " + max + " characters)");
        }
        return (String) value;
    }

    /** Reads flat fields or the same under "keyboard"; throws a clear error when invalid. */
    private static KeyboardSpec parseKeyboard(JSONObject cmd) throws Exception {
        JSONObject nested = cmd.optJSONObject("keyboard");
        JSONObject src = nested != null ? nested : cmd;
        KeyboardSpec spec = new KeyboardSpec();
        Object rawName = src.has("name") ? src.get("name") : cmd.opt("name");
        spec.name = rawName instanceof String ? ((String) rawName).trim().toLowerCase(Locale.ROOT) : "";
        if (!KEYBOARD_NAME.matcher(spec.name).matches()) {
            throw new Exception("keyboard name must be a simple slug: lowercase letters, digits,"
                    + " '-' and '_', up to 40 characters (e.g. prime-video)");
        }
        // app: an allowlisted alias; package: a package name. Either field may carry either.
        for (String field : new String[]{"app", "package"}) {
            if (!src.has(field) || src.isNull(field)) continue;
            Object value = src.get(field);
            String raw = value instanceof String ? ((String) value).trim() : "";
            if (raw.isEmpty()) throw new Exception(field + " must be a non-empty string");
            String alias = raw.toLowerCase(Locale.ROOT);
            if (APPS.containsKey(alias)) {
                spec.app = alias;
            } else if (PACKAGE_NAME.matcher(raw).matches()) {
                spec.pkg = raw;
            } else {
                throw new Exception(field + " is neither an app alias (" + APPS.keySet()
                        + ") nor a package name: " + raw);
            }
        }
        if (spec.pkg == null && spec.app != null) spec.pkg = APPS.get(spec.app)[0];
        spec.rows = src.optJSONArray("rows");
        if (spec.rows == null) throw new Exception("rows must be a list of rows of key labels");
        List<List<String>> grid = new ArrayList<>();
        for (int r = 0; r < spec.rows.length(); r++) {
            JSONArray row = spec.rows.optJSONArray(r);
            if (row == null) throw new Exception("row " + r + " must be a list of labels");
            List<String> cells = new ArrayList<>();
            for (int c = 0; c < row.length(); c++) {
                Object cell = row.isNull(c) ? null : row.get(c);
                if (cell != null && !(cell instanceof String)) {
                    throw new Exception("label at row " + r + " col " + c
                            + " must be a string (use \"\" or null for a hole)");
                }
                cells.add((String) cell);
            }
            grid.add(cells);
        }
        int[] cursor = parseCursor(src.opt("cursor"), "cursor");
        spec.cursorRow = cursor[0];
        spec.cursorCol = cursor[1];
        JSONObject wrap = src.optJSONObject("wrap");
        spec.wrapX = wrap != null ? wrap.optBoolean("x", false) : src.optBoolean("wrapX", false);
        spec.wrapY = wrap != null ? wrap.optBoolean("y", false) : src.optBoolean("wrapY", false);
        try {
            BlindKeyboard.create(grid, spec.cursorRow, spec.cursorCol, spec.wrapX, spec.wrapY);
        } catch (IllegalArgumentException e) {
            throw new Exception("keyboard " + spec.name + ": " + e.getMessage());
        }
        spec.source = keyboardText(src, "source", 200);
        spec.notes = keyboardText(src, "notes", 1000);
        if (src.has("version") && !src.isNull("version")) {
            Object value = src.get("version");
            if (!(value instanceof Integer || value instanceof Long)
                    || ((Number) value).longValue() < 1 || ((Number) value).longValue() > 1000000) {
                throw new Exception("version must be a positive integer");
            }
            spec.version = ((Number) value).intValue();
        }
        if (src.has("updatedAt") && !src.isNull("updatedAt")) {
            spec.updatedAt = keyboardText(src, "updatedAt", 40);
        }
        return spec;
    }

    /** {row,col} or [row,col]. */
    private static int[] parseCursor(Object value, String field) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject o = (JSONObject) value;
            if (o.opt("row") instanceof Integer && o.opt("col") instanceof Integer) {
                return new int[]{o.getInt("row"), o.getInt("col")};
            }
        } else if (value instanceof JSONArray) {
            JSONArray a = (JSONArray) value;
            if (a.length() == 2 && a.opt(0) instanceof Integer && a.opt(1) instanceof Integer) {
                return new int[]{a.getInt(0), a.getInt(1)};
            }
        }
        throw new Exception(field + " must be {row, col} or [row, col] (integers, from 0)");
    }

    private static BlindKeyboard buildKeyboard(JSONObject stored, int row, int col) {
        JSONArray rows = stored.optJSONArray("rows");
        List<List<String>> grid = new ArrayList<>();
        for (int r = 0; r < rows.length(); r++) {
            JSONArray line = rows.optJSONArray(r);
            List<String> cells = new ArrayList<>();
            for (int c = 0; c < line.length(); c++) cells.add(line.isNull(c) ? null : line.optString(c));
            grid.add(cells);
        }
        JSONObject wrap = stored.optJSONObject("wrap");
        return BlindKeyboard.create(grid, row, col, wrap != null && wrap.optBoolean("x"),
                wrap != null && wrap.optBoolean("y"));
    }

    private static String nowIso() {
        java.text.SimpleDateFormat format =
                new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        format.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return format.format(new java.util.Date());
    }

    private static int storedVersion(Context context, String name) {
        String stored = keyboardPrefs(context).getString(name, null);
        if (stored == null) return 0;
        try {
            return new JSONObject(stored).optInt("version", 1);
        } catch (Exception e) {
            return 1;
        }
    }

    /** The record that is persisted, exported and returned: holes are "". */
    private static JSONObject keyboardRecord(KeyboardSpec spec, int version, String updatedAt)
            throws Exception {
        BlindKeyboard keyboard = BlindKeyboard.create(rowsToList(spec.rows), spec.cursorRow,
                spec.cursorCol, spec.wrapX, spec.wrapY);
        JSONArray rows = new JSONArray();
        for (String[] row : keyboard.rows) {
            JSONArray line = new JSONArray();
            for (String cell : row) line.put(cell == null ? "" : cell);
            rows.put(line);
        }
        JSONObject record = new JSONObject().put("name", spec.name);
        if (spec.app != null) record.put("app", spec.app);
        if (spec.pkg != null) record.put("package", spec.pkg);
        record.put("rows", rows)
                .put("cursor", new JSONObject().put("row", spec.cursorRow).put("col", spec.cursorCol))
                .put("wrap", new JSONObject().put("x", spec.wrapX).put("y", spec.wrapY))
                .put("source", spec.source)
                .put("notes", spec.notes)
                .put("version", version)
                .put("updatedAt", updatedAt);
        return record;
    }

    private static List<List<String>> rowsToList(JSONArray rows) {
        List<List<String>> grid = new ArrayList<>();
        for (int r = 0; r < rows.length(); r++) {
            JSONArray line = rows.optJSONArray(r);
            List<String> cells = new ArrayList<>();
            for (int c = 0; c < line.length(); c++) cells.add(line.isNull(c) ? null : line.optString(c));
            grid.add(cells);
        }
        return grid;
    }

    private static JSONObject saveKeyboard(Context context, JSONObject cmd) throws Exception {
        KeyboardSpec spec = parseKeyboard(cmd);
        JSONObject record = keyboardRecord(spec, storedVersion(context, spec.name) + 1, nowIso());
        keyboardPrefs(context).edit().putString(spec.name, record.toString()).apply();
        return record;
    }

    private static JSONObject listKeyboards(Context context) throws Exception {
        JSONArray list = new JSONArray();
        SharedPreferences prefs = keyboardPrefs(context);
        for (String name : keyboardNames(context)) {
            list.put(new JSONObject(prefs.getString(name, "{}")));
        }
        return new JSONObject().put("keyboards", list);
    }

    private static JSONObject importKeyboards(Context context, JSONObject cmd) throws Exception {
        JSONArray list = cmd.optJSONArray("keyboards");
        if (list == null) throw new Exception("import_keyboards needs {keyboards:[{name, rows, cursor, ...}]}");
        // Validate everything before writing anything.
        List<JSONObject> records = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) throw new Exception("keyboards[" + i + "] must be an object");
            KeyboardSpec spec;
            try {
                spec = parseKeyboard(item);
            } catch (Exception e) {
                throw new Exception("keyboards[" + i + "]: " + e.getMessage());
            }
            if (!names.add(spec.name)) throw new Exception("duplicate keyboard name: " + spec.name);
            int version = spec.version > 0 ? spec.version : storedVersion(context, spec.name) + 1;
            records.add(keyboardRecord(spec, version,
                    spec.updatedAt != null && !spec.updatedAt.isEmpty() ? spec.updatedAt : nowIso()));
        }
        SharedPreferences.Editor editor = keyboardPrefs(context).edit();
        JSONArray imported = new JSONArray();
        for (JSONObject record : records) {
            editor.putString(record.getString("name"), record.toString());
            imported.put(record.getString("name"));
        }
        editor.apply();
        return new JSONObject().put("imported", records.size()).put("names", imported);
    }

    private static JSONObject deleteKeyboard(Context context, JSONObject cmd) throws Exception {
        String name = cmd.optString("name", "").trim().toLowerCase(Locale.ROOT);
        if (!keyboardPrefs(context).contains(name)) throw new Exception("keyboard not found: " + name);
        keyboardPrefs(context).edit().remove(name).apply();
        return new JSONObject().put("deleted", name);
    }

    /**
     * Types on a registered blind keyboard: plans every press first, then sends D-pad
     * moves and OK. The cursor must be where the keyboard registers it (or the override).
     */
    private static JSONObject typeOnKeyboard(Context context, JSONObject cmd) throws Exception {
        String name = cmd.optString("name", "").trim().toLowerCase(Locale.ROOT);
        String stored = keyboardPrefs(context).getString(name, null);
        if (stored == null) {
            throw new Exception("keyboard not found: " + name + " (list_keyboards shows the"
                    + " registered ones; save_keyboard registers one from a screenshot)");
        }
        Object text = cmd.opt("text");
        if (!(text instanceof String)) throw new Exception("type_on_keyboard needs {name, text}");
        for (String flag : new String[]{"submit", "clear"}) {
            if (cmd.has(flag) && !(cmd.opt(flag) instanceof Boolean)) {
                throw new Exception(flag + " must be true or false");
            }
        }
        long delay = 150;
        if (cmd.has("delayMs")) {
            Object value = cmd.opt("delayMs");
            if (!(value instanceof Integer || value instanceof Long)
                    || ((Number) value).longValue() < 0 || ((Number) value).longValue() > 1000) {
                throw new Exception("delayMs must be an integer from 0 to 1000");
            }
            delay = ((Number) value).longValue();
        }
        JSONObject record = new JSONObject(stored);
        int startRow = record.getJSONObject("cursor").getInt("row");
        int startCol = record.getJSONObject("cursor").getInt("col");
        if (cmd.has("cursor") && !cmd.isNull("cursor")) {
            int[] cursor = parseCursor(cmd.get("cursor"), "cursor");
            startRow = cursor[0];
            startCol = cursor[1];
        }
        BlindKeyboard keyboard;
        BlindKeyboard.Plan plan;
        try {
            keyboard = buildKeyboard(record, startRow, startCol);
            plan = keyboard.plan((String) text, cmd.optBoolean("clear", false),
                    cmd.optBoolean("submit", false));
        } catch (IllegalArgumentException e) {
            throw new Exception("keyboard " + name + ": " + e.getMessage());
        }
        TvAccessibilityService svc = requireService();
        // The screen must be that app: pressing arrows elsewhere would move things around.
        Set<String> expected = new LinkedHashSet<>();
        if (record.has("package")) expected.add(record.getString("package"));
        String app = record.optString("app", "");
        if (APPS.containsKey(app)) expected.addAll(Arrays.asList(APPS.get(app)));
        if (!expected.isEmpty()) {
            String current = svc.foregroundPackage();
            if (current == null || !expected.contains(current)) {
                throw new Exception("the screen is not keyboard " + name + ": expected package "
                        + (expected.size() == 1 ? expected.iterator().next() : expected)
                        + ", foreground is " + current + ". Nothing was typed. Open the app's"
                        + " search first, or register another keyboard for this screen");
            }
        }
        // Where the cursor is presumed to be, and how many characters entered, as it goes.
        int row = startRow, col = startCol, characters = 0;
        boolean cleared = !cmd.optBoolean("clear", false);
        List<String> actions = plan.actions;
        for (int i = 0; i < actions.size(); i++) {
            Abort.check();
            String action = actions.get(i);
            try {
                dpad(svc, action, false, new ArrowRoutes(null));
            } catch (Abort.Aborted e) {
                throw e;
            } catch (Exception e) {
                throw new Exception("keyboard " + name + ": the TV refused '" + action
                        + "' after " + characters + " of " + plan.characters + " characters ("
                        + (cleared ? "" : "the clear key was not pressed yet; ")
                        + "presumed cursor row " + row + ", col " + col
                        + "). Check with a screenshot, then retry with cursor set. " + e.getMessage(), e);
            }
            if (action.equals(BlindKeyboard.OK)) {
                // The first OK is "clear" when asked; later ones are characters (and enter).
                if (!cleared) cleared = true;
                else if (characters < plan.characters) characters++;
            } else {
                int[] moved = moveCursor(row, col, action, keyboard);
                row = moved[0];
                col = moved[1];
            }
            if (i < actions.size() - 1) Abort.sleep(delay);
        }
        Abort.sleep(300);
        return new JSONObject().put("keyboard", name).put("version", record.optInt("version", 1))
                .put("typed", plan.typed).put("characters", plan.characters)
                .put("moves", plan.moves)
                .put("cursor", new JSONObject().put("row", plan.row).put("col", plan.col));
    }

    /** Where the cursor lands after a direction; mirrors the plan, which only uses valid moves. */
    private static int[] moveCursor(int row, int col, String dir, BlindKeyboard keyboard) {
        BlindKeyboard.Pos pos = keyboard.next(row, col, dir);
        return pos == null ? new int[]{row, col} : new int[]{pos.row, pos.col};
    }

    // ---------- sessão de mídia ----------

    /** wanted: packages to restrict to, or null to prefer the foreground app. */
    private static MediaController pickMediaController(Context context, String[] wanted) {
        try {
            MediaSessionManager manager =
                    (MediaSessionManager) context.getSystemService(Context.MEDIA_SESSION_SERVICE);
            List<MediaController> sessions = manager.getActiveSessions(
                    new ComponentName(context, MediaListener.class));
            List<String> packages = new ArrayList<>();
            List<Boolean> playing = new ArrayList<>();
            for (MediaController controller : sessions) {
                PlaybackState state = controller.getPlaybackState();
                packages.add(controller.getPackageName());
                playing.add(state != null && state.getState() == PlaybackState.STATE_PLAYING);
            }
            TvAccessibilityService svc = TvAccessibilityService.instance;
            int index = MediaPick.choose(packages, playing, wanted,
                    svc == null ? null : svc.foregroundPackage());
            return index < 0 ? null : sessions.get(index);
        } catch (Exception e) {
            return null;
        }
    }

    static JSONArray mediaSessionsJson(Context context) {
        JSONArray out = new JSONArray();
        try {
            MediaSessionManager manager =
                    (MediaSessionManager) context.getSystemService(Context.MEDIA_SESSION_SERVICE);
            List<MediaController> sessions = manager.getActiveSessions(
                    new ComponentName(context, MediaListener.class));
            for (MediaController controller : sessions) {
                JSONObject json = new JSONObject();
                json.put("package", controller.getPackageName());
                MediaMetadata metadata = controller.getMetadata();
                if (metadata != null) {
                    json.put("title", metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
                    json.put("artist", metadata.getString(MediaMetadata.METADATA_KEY_ARTIST));
                    json.put("album", metadata.getString(MediaMetadata.METADATA_KEY_ALBUM));
                    long duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    if (duration > 0) json.put("durationSec", duration / 1000);
                }
                PlaybackState state = controller.getPlaybackState();
                if (state != null) {
                    json.put("state", stateName(state.getState()));
                    json.put("positionSec", state.getPosition() / 1000);
                }
                out.put(json);
            }
        } catch (Exception ignored) {
            // Sem acesso a notificações: lista vazia.
        }
        return out;
    }

    private static String stateName(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING: return "playing";
            case PlaybackState.STATE_PAUSED: return "paused";
            case PlaybackState.STATE_BUFFERING: return "buffering";
            case PlaybackState.STATE_STOPPED: return "stopped";
            default: return "code_" + state;
        }
    }
}
