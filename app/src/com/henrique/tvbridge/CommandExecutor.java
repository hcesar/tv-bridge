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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    public static final String VERSION = "1.16";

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

    /**
     * Executa a lista em sequência. Depois do primeiro erro os demais voltam com
     * skipped, sem executar; um id já executado volta com duplicate. Cada comando
     * tem um resultado, para o cliente não esperar por ids que nunca virão.
     */
    public static JSONArray executeBatch(Context context, JSONArray commands) {
        JSONArray results = new JSONArray();
        String failed = null;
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
        try {
            result.put("id", cmd.optString("id", ""));
            result.put("cmd", name);
            JSONObject data = dispatch(context, cmd, depth);
            result.put("ok", true);
            result.put("data", data);
        } catch (Exception e) {
            try {
                result.put("ok", false);
                result.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
            } catch (Exception ignored) {}
        }
        try {
            result.put("ms", SystemClock.uptimeMillis() - started);
            result.put("screen", screenSummary(cmd));
        } catch (Exception ignored) {}
        RemotePilot.get(context).noteCommand(
                name + " -> " + (result.optBoolean("ok") ? "ok" : "error"));
        return result;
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
            case "click_focused": return clickFocused();
            case "set_text": return setText(cmd);
            case "type_keyboard": return typeKeyboard(cmd);
            case "type_text": return typeText(cmd);
            case "key": return key(cmd);
            case "volume": return volume(context, cmd);
            case "media": return media(context, cmd);
            case "wait": {
                long ms = Math.min(30000, Math.max(0, cmd.optLong("ms", 0)));
                Thread.sleep(ms);
                return new JSONObject().put("waitedMs", ms);
            }
            case "wait_for": return new WaitFor(requireService(), cmd).run();
            case "wait_for_text": return waitForText(cmd);
            case "shortcut": return shortcut(cmd);
            case "save_shortcut": return saveShortcut(context, cmd);
            case "run_shortcut": return runShortcut(context, cmd, depth);
            case "list_shortcuts": return listShortcuts(context);
            case "delete_shortcut": return deleteShortcut(context, cmd);
            case "export_shortcuts": return listShortcuts(context);
            case "import_shortcuts": return importShortcuts(context, cmd);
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
            String digits = typedDigits(cmd);
            if (digits.length() > 1 || cmd.optBoolean(HIDE_LABEL)) return summary;
            boolean typing = "key".equals(cmd.optString("cmd"))
                    && cmd.optString("key").toLowerCase(Locale.ROOT).matches(TYPING_KEYS);
            summary.put("focusedLabel", focused == null ? JSONObject.NULL
                    : digits.isEmpty() && !typing ? TvAccessibilityService.labelOfNode(focused)
                    : labelWithoutFieldText(focused));
        } catch (Exception ignored) {}
        return summary;
    }

    /** Set on a run_shortcut command whose steps type a digit sequence. */
    private static final String HIDE_LABEL = "_hideFocusedLabel";

    /** The digits a key command types, or "" for any other command. */
    private static String typedDigits(JSONObject cmd) {
        String key = "key".equals(cmd.optString("cmd")) ? cmd.optString("key", "") : "";
        return key.matches("[0-9]+") ? key : "";
    }

    private static String labelWithoutFieldText(AccessibilityNodeInfo node) {
        return node.isEditable() ? String.valueOf(node.getClassName())
                : TvAccessibilityService.labelOfNode(node);
    }

    private static JSONObject readScreen(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) throw new Exception("sem janela ativa");
        int maxNodes = Math.min(900, Math.max(10, cmd.optInt("maxNodes", 500)));
        JSONArray nodes = new JSONArray();
        int[] counter = {0};
        dumpJson(root, -1, 0, maxNodes, counter, nodes);
        JSONObject data = new JSONObject();
        data.put("package", String.valueOf(root.getPackageName()));
        data.put("nodes", nodes);
        data.put("nodeCount", counter[0]);
        data.put("truncated", counter[0] >= maxNodes);
        return data;
    }

    private static void dumpJson(AccessibilityNodeInfo node, int parent, int depth,
                                 int maxNodes, int[] counter, JSONArray out) throws Exception {
        if (node == null || counter[0] >= maxNodes || depth > 24) return;
        int index = counter[0]++;
        out.put(nodeJson(node, index, parent, depth));
        for (int i = 0; i < node.getChildCount(); i++) {
            dumpJson(node.getChild(i), index, depth + 1, maxNodes, counter, out);
        }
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
                Thread.sleep(1200);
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
        String[] hosts = {"disneyplus.com", "max.com", "hbomax.com", "netflix.com",
                "primevideo.com", "amazon.com", "amazon.com.br", "globoplay.globo.com",
                "youtube.com", "youtu.be"};
        boolean ok = scheme.equals("disneyplus") || scheme.equals("max");
        if (scheme.equals("https") || scheme.equals("http")) {
            for (String h : hosts) if (host.equals(h) || host.endsWith("." + h)) ok = true;
        }
        if (!ok) throw new Exception("URL fora da allowlist: " + scheme + "://" + host);
        Intent intent = new Intent(Intent.ACTION_VIEW, uri);
        String app = cmd.optString("app", "").toLowerCase(Locale.ROOT);
        if (!app.isEmpty()) {
            String[] candidates = APPS.get(app);
            if (candidates == null) throw new Exception("app fora da allowlist: " + app);
            intent.setPackage(candidates[0]);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
        Thread.sleep(1500);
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
        String label = TvAccessibilityService.labelOfNode(found);
        if (!svc.clickNodePublic(found)) throw new Exception("clique falhou em " + label);
        Thread.sleep(800);
        return new JSONObject().put("clicked", label);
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
        if (!svc.tapAtPublic(x, y)) throw new Exception("gesto de toque recusado");
        Thread.sleep(cmd.optBoolean("quickTap") ? 110 : 800);
        return new JSONObject().put("tapped", x + "," + y);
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
        Thread.sleep(800);
        return new JSONObject().put("swiped", x1 + "," + y1 + "->" + x2 + "," + y2);
    }

    private static JSONObject clickFocused() throws Exception {
        TvAccessibilityService svc = requireService();
        AccessibilityNodeInfo focused = svc.focusedNode();
        if (focused == null) throw new Exception("nenhum elemento focado");
        String label = TvAccessibilityService.labelOfNode(focused);
        if (!svc.clickNodePublic(focused)) throw new Exception("clique no focado falhou: " + label);
        Thread.sleep(800);
        return new JSONObject().put("clicked", label);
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
        Thread.sleep(600);
        JSONObject data = new JSONObject().put("typed", text);
        if (cmd.optBoolean("submit", false)) {
            // Enter do IME via ação de acessibilidade (API 30+); nem todo app aceita.
            boolean submitted = false;
            try {
                submitted = field.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
            } catch (Exception ignored) {}
            data.put("submitted", submitted);
            Thread.sleep(800);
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
                        + "' (digitado até aqui: " + typed + ")");
            }
            if (!svc.clickNodePublic(keyNode)) {
                throw new Exception("clique na tecla '" + ch + "' falhou");
            }
            typed.append(ch);
            Thread.sleep(300);
        }
        Thread.sleep(600);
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

    private static JSONObject key(JSONObject cmd) throws Exception {
        TvAccessibilityService svc = requireService();
        String keyName = cmd.optString("key", "").toLowerCase(Locale.ROOT);
        if (keyName.matches("[0-9]+")) return digits(svc, keyName);
        if (keyName.matches(TYPING_KEYS)) return typingKey(svc, keyName);
        boolean ok;
        switch (keyName) {
            case "back": ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); break;
            case "home": ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); break;
            case "up": ok = dpad(svc, 16, android.view.View.FOCUS_UP); break;    // GLOBAL_ACTION_DPAD_UP
            case "down": ok = dpad(svc, 17, android.view.View.FOCUS_DOWN); break;
            case "left": ok = dpad(svc, 18, android.view.View.FOCUS_LEFT); break;
            case "right": ok = dpad(svc, 19, android.view.View.FOCUS_RIGHT); break;
            case "ok": ok = dpad(svc, 20, -1); break;                                 // GLOBAL_ACTION_DPAD_CENTER
            case "play_pause": return mediaKey(svc);
            default: throw new Exception("tecla desconhecida: " + keyName);
        }
        JSONObject data = new JSONObject().put("key", keyName).put("ok", ok);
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
            char digit = digits.charAt(i);
            if (typeIntoFocusedField(svc, digit, inField)) {
                usedField = true;
            } else if (pasteIntoMaskedField(svc, digit)) {
                usedPaste = true;
                inField.setLength(0);
            } else if (clickKeypadDigit(svc, digit)) {
                // Field and paste paths already wait for verification. Keep keypad debounce.
                Thread.sleep(300);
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
        Thread.sleep(200);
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
            Thread.sleep(300);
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

    /** D-pad de verdade via ação global (Android 13+); antes, busca de foco direcional. */
    private static boolean dpad(TvAccessibilityService svc, int globalAction, int focusDirection) {
        // Ação global de D-pad é Android 13+, mas alguns fabricantes aceitam antes.
        if (svc.performGlobalAction(globalAction)) return true;
        if (focusDirection == -1) { // ok
            AccessibilityNodeInfo focused = svc.focusedNode();
            return focused != null && svc.clickNodePublic(focused);
        }
        AccessibilityNodeInfo focused = svc.focusedNode();
        if (focused == null) {
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root == null) return false;
            List<AccessibilityNodeInfo> all = new ArrayList<>();
            svc.collectPublic(root, all);
            for (AccessibilityNodeInfo node : all) {
                if (node.isFocusable() && node.isVisibleToUser()) {
                    return node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                }
            }
            return false;
        }
        AccessibilityNodeInfo next = focused.focusSearch(focusDirection);
        if (next != null && (next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                || next.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS))) {
            return true;
        }
        // Fallback geométrico (Android 12/TCL: focusSearch volta nulo nos apps de TV):
        // escolhe o focável visível mais alinhado na direção pedida e foca nele.
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return false;
        android.graphics.Rect fb = new android.graphics.Rect();
        focused.getBoundsInScreen(fb);
        int fcx = fb.centerX(), fcy = fb.centerY();
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        svc.collectPublic(root, all);
        AccessibilityNodeInfo best = null;
        double bestScore = Double.MAX_VALUE;
        for (AccessibilityNodeInfo node : all) {
            if (node == focused || !node.isFocusable() || !node.isVisibleToUser()) continue;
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
        if (best == null) return false;
        return best.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                || best.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS);
    }

    private static JSONObject mediaKey(TvAccessibilityService svc) throws Exception {
        MediaController controller = pickMediaController(svc, null);
        if (controller != null) {
            controller.dispatchMediaButtonEvent(
                    new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
            controller.dispatchMediaButtonEvent(
                    new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
            Thread.sleep(500);
            return new JSONObject().put("key", "play_pause").put("via", "mediaSession");
        }
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root != null) {
            AccessibilityNodeInfo button = svc.findClickableByText(root, "pause");
            if (button == null) button = svc.findClickableByText(root, "play");
            if (button != null && svc.clickNodePublic(button)) {
                Thread.sleep(500);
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
        Thread.sleep(600);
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
            Thread.sleep(500);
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
                svc.postToMain(() -> svc.searchAndPlayOnMax(query));
                break;
            }
            case "resume_continue_watching":
                svc.postToMain(() -> svc.playOnMax(""));
                break;
            default:
                svc.autoDoneListener = null;
                throw new Exception("atalho desconhecido: " + action);
        }
        boolean finished = latch.await(90, TimeUnit.SECONDS);
        svc.autoDoneListener = null;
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
            if (stepCmd.isEmpty() || stepCmd.equals("save_shortcut")
                    || stepCmd.equals("delete_shortcut") || stepCmd.equals("run_shortcut")) {
                throw new Exception("passo inválido no atalho: " + stepCmd);
            }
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
        JSONArray stepResults = new JSONArray();
        for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.getJSONObject(i);
            if (!step.has("id")) step.put("id", name + "-" + (i + 1));
            if (typedDigits(step).length() > 1) cmd.put(HIDE_LABEL, true);
            JSONObject result = executeOne(context, step, depth + 1);
            stepResults.put(result);
            if (!result.optBoolean("ok")) {
                JSONObject data = new JSONObject()
                        .put("shortcut", name).put("stepResults", stepResults);
                throw new Exception("atalho " + name + " parou no passo " + (i + 1)
                        + ": " + result.optString("error") + " | " + data);
            }
        }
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
    private static Object substituteParams(Object node, Map<String, String> params)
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
