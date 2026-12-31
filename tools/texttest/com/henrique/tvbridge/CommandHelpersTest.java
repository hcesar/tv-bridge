package com.henrique.tvbridge;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Host tests for shortcut params, the executed-id ledger and media session choice. */
public class CommandHelpersTest {
    private static int checks;

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    public static void main(String[] args) {
        Map<String, String> params = new HashMap<>();
        params.put("query", "\"A\" \\ $1 {{other}}\",\"cmd\":\"x");
        params.put("other", "no");
        params.put("a.b", "dot");
        check(ShortcutParams.substitute("<{{query}}>", params)
                .equals("<" + params.get("query") + ">"), "raw value, single pass");
        check(ShortcutParams.substitute("{{other}}-{{a.b}}-{{aXb}}-{{missing}}", params)
                .equals("no-dot-{{aXb}}-{{missing}}"), "literal names, missing stays");
        check(ShortcutParams.substitute("{{x}}", new HashMap<>()).equals("{{x}}"), "no params");

        IdLedger ledger = new IdLedger("");
        String odd = "a b\nc%";
        check(ledger.claim(odd, 1000), "first use");
        check(!ledger.claim(odd, 2000), "duplicate");
        ledger = new IdLedger(ledger.serialize());
        check(!ledger.claim(odd, 1000 + IdLedger.TTL_MS - 1), "persisted");
        check(ledger.claim(odd, 1000 + IdLedger.TTL_MS), "expired");
        check(ledger.claim(odd, 0), "clock set far back");
        for (int i = 0; i < IdLedger.MAX_ENTRIES; i++) ledger.claim("n" + i, 1);
        check(ledger.serialize().split("\n").length == IdLedger.MAX_ENTRIES, "cap");
        check(ledger.claim(odd, 2), "oldest evicted");
        check(new IdLedger("garbage\nx y\n5 ok").claim("z", 6), "damaged store");

        List<String> apps = Arrays.asList("music", "disney", "youtube");
        List<Boolean> playing = Arrays.asList(true, false, false);
        check(MediaPick.choose(apps, playing, null, "disney") == 1, "foreground first");
        check(MediaPick.choose(apps, playing, null, "launcher") == 0, "else the playing one");
        check(MediaPick.choose(apps, playing, new String[]{"youtube"}, "disney") == 2, "package");
        check(MediaPick.choose(apps, playing, new String[]{"max"}, "disney") == -1, "no fallback");
        check(MediaPick.choose(Arrays.asList("d", "d"), Arrays.asList(false, true), null, "d") == 1,
                "playing within the app");
        check(MediaPick.choose(Arrays.asList(), Arrays.asList(), null, null) == -1, "none");
        System.out.println("CommandHelpersTest: " + checks + " checks passed");
    }
}
