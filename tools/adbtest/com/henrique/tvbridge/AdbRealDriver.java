package com.henrique.tvbridge;

import java.io.File;
import java.security.KeyPair;

/** Runs one AdbClient operation against 127.0.0.1:args[1]; used by real_adbd.py. */
public class AdbRealDriver {
    public static void main(String[] args) throws Exception {
        KeyPair key = AdbClient.loadOrCreateKey(new File(args[0]));
        AdbClient adb = new AdbClient("127.0.0.1", Integer.parseInt(args[1]), key, "test@host");
        adb.promptTimeoutMs = 3000;
        try {
            switch (args[2]) {
                case "check": adb.check(); break;
                case "pair": adb.pair(() -> System.out.print("PROMPT ")); break;
                case "allow": adb.allowRestrictedSettings(); break;
                default: throw new IllegalArgumentException(args[2]);
            }
            System.out.println("OK");
        } catch (AdbClient.AdbException e) {
            System.out.println(e.reason + " " + e.getMessage());
        }
    }
}
