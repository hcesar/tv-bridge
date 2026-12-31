package com.henrique.tvbridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * probe_intents: asks PackageManager what an allowlisted app declares it accepts.
 * Read only: nothing is ever started.
 */
final class ProbeIntents {
    private static final int MAX_URLS = 10;
    private static final int MAX_FILTERS = 40;

    /** Example deep links. Every id is fictitious: they only test what resolves. */
    private static final Map<String, String[]> LINKS = new LinkedHashMap<>();
    static {
        LINKS.put("prime", new String[]{"https://www.primevideo.com/detail/B000000000",
                "https://app.primevideo.com/detail?gti=amzn1.dv.gti.00000000-0000-0000-0000-000000000000",
                "https://www.amazon.com/gp/video/detail/B000000000"});
        LINKS.put("netflix", new String[]{"https://www.netflix.com/title/00000000",
                "https://www.netflix.com/watch/00000000", "nflx://www.netflix.com/title/00000000"});
        LINKS.put("youtube", new String[]{"https://www.youtube.com/watch?v=00000000000",
                "https://www.youtube.com/results?search_query=example", "vnd.youtube:00000000000"});
        LINKS.put("disney", new String[]{"https://www.disneyplus.com/search",
                "disneyplus://search"});
        LINKS.put("max", new String[]{"https://play.max.com/show/00000000-0000-0000-0000-000000000000",
                "https://play.hbomax.com/search", "max://search"});
        LINKS.put("globoplay", new String[]{"https://globoplay.globo.com/v/0000000/",
                "https://globoplay.globo.com/busca/?q=example"});
    }

    private ProbeIntents() {}

    static JSONObject run(Context context, JSONObject cmd) throws Exception {
        String app = cmd.optString("app", "").toLowerCase(Locale.ROOT);
        String explicit = cmd.optString("package", "");
        String[] packages = null;
        if (!app.isEmpty()) {
            packages = CommandExecutor.APPS.get(app);
            if (packages == null) throw new Exception("app fora da allowlist: " + app);
        } else if (!explicit.isEmpty()) {
            for (Map.Entry<String, String[]> entry : CommandExecutor.APPS.entrySet()) {
                for (String p : entry.getValue()) {
                    if (p.equals(explicit)) {
                        app = entry.getKey();
                        packages = new String[]{p};
                    }
                }
            }
            if (packages == null) throw new Exception("pacote fora da allowlist: " + explicit);
        } else {
            throw new Exception("probe_intents needs {app} or {package}");
        }

        JSONArray urls = new JSONArray();
        String[] defaults = LINKS.get(app);
        if (defaults != null) for (String url : defaults) urls.put(url);
        JSONArray extra = cmd.optJSONArray("urls");
        if (extra != null) {
            if (extra.length() > MAX_URLS) throw new Exception("probe_intents: max " + MAX_URLS + " urls");
            for (int i = 0; i < extra.length(); i++) {
                String url = extra.optString(i);
                if (url.length() > 500) throw new Exception("probe_intents: url too long");
                urls.put(url);
            }
        }

        PackageManager pm = context.getPackageManager();
        JSONArray out = new JSONArray();
        for (String pkg : packages) {
            JSONObject entry = new JSONObject().put("package", pkg);
            out.put(entry);
            try {
                entry.put("versionName", String.valueOf(pm.getPackageInfo(pkg, 0).versionName));
                entry.put("installed", true);
            } catch (PackageManager.NameNotFoundException e) {
                entry.put("installed", false);
                continue;
            }
            Map<String, JSONObject> filters = new LinkedHashMap<>();
            JSONArray probes = new JSONArray();
            probes.put(launcher(pm, pkg, "launcher", Intent.CATEGORY_LAUNCHER, filters));
            probes.put(launcher(pm, pkg, "leanbackLauncher", Intent.CATEGORY_LEANBACK_LAUNCHER, filters));
            probes.put(probe(pm, "search", new Intent(Intent.ACTION_SEARCH).setPackage(pkg),
                    true, filters));
            probes.put(probe(pm, "mediaPlayFromSearch",
                    new Intent("android.media.action.MEDIA_PLAY_FROM_SEARCH").setPackage(pkg),
                    true, filters));
            probes.put(probe(pm, "gmsSearch",
                    new Intent("com.google.android.gms.actions.SEARCH_ACTION").setPackage(pkg),
                    true, filters));
            for (int i = 0; i < urls.length(); i++) {
                Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(urls.getString(i)))
                        .setPackage(pkg);
                probes.put(probe(pm, "view", view, true, filters).put("url", urls.getString(i)));
            }
            entry.put("probes", probes);
            JSONArray declared = new JSONArray();
            for (JSONObject filter : filters.values()) declared.put(filter);
            entry.put("intentFilters", declared);
        }
        return new JSONObject().put("app", app).put("packages", out)
                .put("note", "intentFilters lists only the filters matched by these probes;"
                        + " resolving does not prove the app honors the content");
    }

    private static JSONObject launcher(PackageManager pm, String pkg, String name, String category,
                                       Map<String, JSONObject> filters) throws Exception {
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(category).setPackage(pkg);
        return probe(pm, name, intent, false, filters);
    }

    private static JSONObject probe(PackageManager pm, String name, Intent intent,
                                    boolean needsDefault, Map<String, JSONObject> filters)
            throws Exception {
        // startActivity only reaches filters with CATEGORY_DEFAULT (except launchers).
        int flags = PackageManager.GET_RESOLVED_FILTER
                | (needsDefault ? PackageManager.MATCH_DEFAULT_ONLY : 0);
        List<ResolveInfo> found = pm.queryIntentActivities(intent, flags);
        JSONObject result = new JSONObject().put("probe", name).put("action", intent.getAction())
                .put("resolves", !found.isEmpty());
        if (found.isEmpty() && needsDefault) {
            found = pm.queryIntentActivities(intent, PackageManager.GET_RESOLVED_FILTER);
            if (!found.isEmpty()) result.put("declaredWithoutDefault", true);
        }
        JSONArray activities = new JSONArray();
        for (ResolveInfo info : found) {
            if (info.activityInfo == null) continue;
            String activity = new ComponentName(info.activityInfo.packageName,
                    info.activityInfo.name).flattenToShortString();
            JSONObject item = new JSONObject().put("activity", activity)
                    .put("exported", info.activityInfo.exported);
            if (info.activityInfo.permission != null) {
                item.put("permission", info.activityInfo.permission);
            }
            activities.put(item);
            if (info.filter != null && filters.size() < MAX_FILTERS) {
                JSONObject filter = describe(activity, info.filter);
                filters.put(filter.toString(), filter);
            }
        }
        return result.put("activities", activities);
    }

    private static JSONObject describe(String activity, IntentFilter filter) throws Exception {
        JSONArray actions = new JSONArray();
        for (int i = 0; i < filter.countActions(); i++) actions.put(filter.getAction(i));
        JSONArray categories = new JSONArray();
        for (int i = 0; i < filter.countCategories(); i++) categories.put(filter.getCategory(i));
        JSONArray schemes = new JSONArray();
        for (int i = 0; i < filter.countDataSchemes(); i++) schemes.put(filter.getDataScheme(i));
        JSONArray hosts = new JSONArray();
        for (int i = 0; i < filter.countDataAuthorities(); i++) {
            hosts.put(filter.getDataAuthority(i).getHost());
        }
        JSONArray paths = new JSONArray();
        for (int i = 0; i < filter.countDataPaths() && i < 30; i++) {
            paths.put(filter.getDataPath(i).getPath());
        }
        return new JSONObject().put("activity", activity).put("actions", actions)
                .put("categories", categories).put("schemes", schemes).put("hosts", hosts)
                .put("paths", paths);
    }
}
