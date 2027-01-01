package com.henrique.tvbridge;

import org.json.JSONArray;
import org.json.JSONObject;

public class AppSchemaTest {
    interface Check { void run() throws Exception; }
    static void reject(Check check) throws Exception {
        try { check.run(); } catch (IllegalArgumentException e) { return; }
        catch (Exception e) {
            if (e.getClass() == Exception.class) return;
            throw e;
        }
        throw new AssertionError("expected rejection");
    }

    static JSONObject request(String app, String action) {
        return new JSONObject().put("app", app).put("action", action);
    }

    static JSONArray plan(String app, String action) throws Exception {
        return AppSchema.plan(AppSchema.normalize(Examples.load(app)),
                request(app, action).put("query", "Ice").put("title", "Ice"));
    }

    static JSONObject route(JSONObject step) {
        return new JSONObject().put("app", "Disney").put("open_title", new JSONArray().put(step));
    }

    public static void main(String[] args) throws Exception {
        reject(() -> StepPolicy.of(new JSONObject().put("cmd","experiment")));
        assert Experiment.globalCode("DPAD_UP") == 16;
        assert Experiment.globalCode("DPAD_CENTER") == 20;
        reject(() -> Experiment.globalCode("21"));
        reject(() -> Experiment.globalCode("MENU"));
        assert Experiment.nodeCode("CLICK") == 16;
        reject(() -> Experiment.nodeCode("SET_TEXT"));
        reject(() -> Experiment.nodeCode("16"));
        assert Experiment.coordinate(1, 1920, true) == 1919;
        assert Experiment.coordinate(0, 1080, false) == 0;
        reject(() -> Experiment.coordinate(1920, 1920, false));
        reject(() -> Experiment.coordinate(-0.1, 1080, true));
        reject(() -> Experiment.coordinate(Double.NaN, 1080, true));
        reject(() -> Experiment.coordinate("1", 1080, true));
        reject(() -> Experiment.integer(0.5, "index", 0, 899));
        reject(() -> Experiment.integer(4294967296L, "durationMs", 1, 10000));
        JSONObject gated = AppSchema.normalize(Examples.load("max").put("requires_adb",
                new JSONArray().put("open_title").put("play")));
        assert AppSchema.normalize(gated).getJSONArray("requiresAdb").get(0).equals("openTitle");
        reject(() -> AppSchema.checkAdb(gated, request("max", "open_title"), false));
        reject(() -> AppSchema.checkAdb(gated, request("max", "play"), false));
        AppSchema.checkAdb(gated, request("max", "pause"), false);
        AppSchema.checkAdb(gated, request("max", "play"), true);
        for (Object bad : new Object[]{"play", new JSONArray().put(1),
                new JSONArray().put("goToSearch"), new JSONArray().put("play").put("play"),
                new JSONArray().put("open_title").put("openTitle")})
            reject(() -> AppSchema.normalize(Examples.load("max").put("requiresAdb", bad)));

        CommandExecutor.ArrowRoutes onlySwipe = new CommandExecutor.ArrowRoutes(
                new JSONObject().put("routes", new JSONArray().put("gestureSwipe")));
        assert !onlySwipe.attempt("focus") && onlySwipe.attempt("gestureSwipe");
        assert !onlySwipe.attempt("keyEvents") && onlySwipe.attempts.length() == 1;
        for (Object bad : new Object[]{"focus", new JSONArray(), new JSONArray().put("unknown"),
                new JSONArray().put("focus").put("focus")})
            reject(() -> new CommandExecutor.ArrowRoutes(new JSONObject().put("routes", bad)));

        reject(() -> AppSchema.plan(null, request("disney", "play")));
        reject(() -> plan("disney", "continue_watching"));
        reject(() -> plan("claro", "pause"));
        assert plan("disney", "search").getJSONObject(0).getString("cmd").equals("open_url");
        assert plan("max", "search").getJSONObject(3).getString("cmd").equals("type_text");
        assert plan("claro", "search").getJSONObject(1).opt("keyEvents").equals(false);
        for (String app : new String[]{"prime","netflix"}) {
            JSONObject input = plan(app, "search").getJSONObject(1);
            assert input.getString("cmd").equals("type_on_keyboard");
            assert input.getString("name").equals(app.equals("prime") ? "prime-video" : app);
        }
        assert plan("prime", "open_title").getJSONObject(3).getString("key").equals("ok");
        assert plan("prime", "play").getJSONObject(2).getString("mediaPlaying").equals("prime");
        assert plan("disney", "resume").getJSONObject(0).getString("action").equals("play");
        assert plan("disney", "pause").length() == 1;
        assert plan("disney", "pause").getJSONObject(0).getString("package").equals("disney");
        assert plan("max", "openTitle").getJSONObject(0).getString("text").equals("Ice");
        JSONObject step = new JSONObject().put("cmd","click_text").put("text","{{title}}")
                .put("retry",2).put("expect",new JSONObject().put("minNodes",1)).put("onFail","stop");
        String title = "A \"quote\" {{title}}";
        assert AppSchema.plan(AppSchema.normalize(route(step)), request("disney","open_title")
                .put("title",title)).getJSONObject(0).getString("text").equals(title);
        JSONObject custom = new JSONObject().put("app","Test").put("package","com.test")
                .put("go_to_search", new JSONObject().put("intent",new JSONObject().put("url","https://max.com/")))
                .put("keyboard",new JSONObject().put("type","TREE_KEYBOARD").put("key_events",false))
                .put("continue_watching",new JSONArray().put(new JSONObject().put("cmd","click_focused")));
        assert AppSchema.plan(AppSchema.normalize(custom),request("test","continueWatching")).length()==1;
        reject(() -> AppSchema.plan(AppSchema.normalize(custom), request("test","search")));
        for (String cmd : new String[]{"save_keyboard","delete_app_schema","import_shortcuts",
                "experiment","run_shortcut","app_action","shell","open_app","key","media","wait_for"})
            reject(() -> AppSchema.normalize(route(new JSONObject().put("cmd",cmd))));
        for (String url : new String[]{"intent://x","https://max.com.example.org","file:///x"})
            reject(() -> AppSchema.normalize(route(new JSONObject().put("cmd","open_url").put("url",url))));
        reject(() -> AppSchema.normalize(route(new JSONObject().put("cmd","type_text").put("text","x").put("retry",1))));
        reject(() -> AppSchema.normalize(route(step.put("retry",6))));
        reject(() -> AppSchema.normalize(route(step.put("retry",0).put("onFail","retry"))));
        reject(() -> AppSchema.normalize(route(step.put("onFail","stop").put("userConfirmed",true))));
        reject(() -> AppSchema.normalize(Examples.load("max").put("confirm",new JSONObject().put("bad",true))));
        reject(() -> AppSchema.normalize(Examples.load("max").put("keyboard",new JSONObject().put("type","unknown"))));
        reject(() -> AppSchema.normalize(Examples.load("max").put("notes","x".repeat(2001))));
        JSONArray many = new JSONArray();
        for (int i=0;i<51;i++) many.put(new JSONObject().put("cmd","state"));
        reject(() -> AppSchema.normalize(new JSONObject().put("app","max").put("play",many)));
        new WaitFor(null, WaitFor.conditions(new JSONObject().put("cmd","wait_for").put("package","max")
                .put("_inShortcut",true).put("_hideFocusedLabel",true).put("retry",2)));
        JSONObject deep = new JSONObject().put("app","max").put("openTitle",
                new JSONObject().put("url","https://max.com/{{title}}"));
        assert AppSchema.plan(AppSchema.normalize(deep),request("max","openTitle").put("title","a b&c"))
                .getJSONObject(0).getString("url").equals("https://max.com/a%20b%26c");
        String[] prime = CommandExecutor.APPS.get("prime");
        JSONArray sessions = new JSONArray()
                .put(new JSONObject().put("package",prime[0]).put("state","paused"))
                .put(new JSONObject().put("package","other").put("state","playing"));
        assert !WaitFor.isPlaying(sessions, prime);
        sessions.put(new JSONObject().put("package",prime[1]).put("state","playing"));
        assert WaitFor.isPlaying(sessions, prime);
        String now = "2027-01-01T01:02:03Z";
        JSONObject restored = AppSchema.prepare(new JSONArray().put(gated), false, now, app -> 0).get("max");
        assert restored.getJSONArray("requiresAdb").get(1).equals("play");
        JSONArray batch = new JSONArray().put(Examples.load("disney").put("version", 7)
                .put("updated_at", "2026-01-01T00:00:00Z"));
        JSONObject saved = AppSchema.prepare(batch, true, now, app -> 2).get("disney");
        assert saved.get("version").equals(3) && saved.get("updatedAt").equals(now);
        JSONObject imported = AppSchema.prepare(batch, false, now, app -> 2).get("disney");
        assert imported.get("version").equals(7);
        assert imported.get("updatedAt").equals("2026-01-01T00:00:00Z");
        reject(() -> AppSchema.prepare(batch.put(Examples.load("disney")), false, now, app -> 0));
        reject(() -> AppSchema.prepare(new JSONArray().put(Examples.load("max"))
                .put(route(new JSONObject().put("cmd","app_action"))), false, now, app -> 0));
        for (String code : new String[]{"needs_user", "aborted_by_user"}) {
            JSONObject summary = CommandExecutor.appStepResult(new JSONObject().put("code",code)
                    .put("error","secret").put("screen",new JSONObject().put("focusedLabel","secret"))
                    .put("data",new JSONObject().put("typed","secret").put("verified",false)));
            assert summary.getString("code").equals(code);
            assert !summary.toString().contains("secret");
            assert summary.getJSONObject("data").get("verified").equals(false);
        }
        System.out.println("AppSchema tests passed");
    }
}
