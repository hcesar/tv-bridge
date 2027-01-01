package com.henrique.tvbridge;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * Host tests for AdbClient (run by tools/test_adb.sh). The daemon here is a fake
 * written from the protocol description; tools/adbtest/real_adbd.py tests
 * against a real adbd. Writes key material to args[0] for openssl and adb.
 */
public class AdbClientTest {
    private static int checks;

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        KeyPair key = AdbClient.loadOrCreateKey(new File(dir, "adbkey"));
        wire();
        keys(dir, key);
        lan();
        fakeDaemon(key);
        keyCommands();
        keySession(key);
        System.out.println("AdbClientTest: " + checks + " checks passed");
    }

    private static void wire() throws Exception {
        check(AdbClient.CNXN == le("CNXN") && AdbClient.AUTH == le("AUTH")
                && AdbClient.OPEN == le("OPEN") && AdbClient.OKAY == le("OKAY")
                && AdbClient.WRTE == le("WRTE") && AdbClient.CLSE == le("CLSE")
                && AdbClient.STLS == le("STLS"), "command constants");
        check(AdbClient.checksum(new byte[] {1, 2, (byte) 0xff}) == 258, "unsigned checksum");
        byte[] wire = AdbClient.encode(new AdbClient.Message(AdbClient.WRTE, 7, 9,
                "hi".getBytes(StandardCharsets.UTF_8)));
        ByteBuffer b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN);
        check(wire.length == 26 && b.getInt(0) == AdbClient.WRTE && b.getInt(4) == 7
                && b.getInt(8) == 9 && b.getInt(12) == 2 && b.getInt(16) == 'h' + 'i'
                && b.getInt(20) == ~AdbClient.WRTE, "header layout");
        AdbClient.Message m = parse(wire);
        check(m.arg0 == 7 && m.arg1 == 9 && new String(m.data).equals("hi"), "round trip");
        for (int offset : new int[] {20, 16, 24, 15}) {
            byte[] bad = wire.clone();
            bad[offset] ^= 0x40;
            try {
                parse(bad);
                check(false, "corrupt byte " + offset + " accepted");
            } catch (AdbClient.AdbException e) {
                check(e.reason == AdbClient.Reason.PROTOCOL, "corrupt packet reason");
            }
        }
    }

    private static int le(String s) {
        return ByteBuffer.wrap(s.getBytes()).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static AdbClient.Message parse(byte[] wire) throws IOException {
        return AdbClient.read(new DataInputStream(new java.io.ByteArrayInputStream(wire)));
    }

    private static void keys(File dir, KeyPair key) throws Exception {
        KeyPair again = AdbClient.loadOrCreateKey(new File(dir, "adbkey"));
        check(again.getPrivate().equals(key.getPrivate())
                && again.getPublic().equals(key.getPublic()), "key is persisted");
        File damaged = new File(dir, "damaged");
        Files.write(damaged.toPath(), new byte[] {1, 2, 3, 4, 5});
        check(AdbClient.loadOrCreateKey(damaged).getPrivate() != null, "damaged file replaced");

        for (int n = 0; n < 40; n++) {
            byte[] data = new byte[n];
            new java.util.Random(n).nextBytes(data);
            check(AdbClient.base64(data).equals(Base64.getEncoder().encodeToString(data)),
                    "base64 length " + n);
        }

        RSAPublicKey pub = (RSAPublicKey) key.getPublic();
        byte[] blob = AdbClient.androidPublicKey(pub, "test@host");
        check(blob[blob.length - 1] == 0, "NUL terminated");
        String text = new String(blob, 0, blob.length - 1, StandardCharsets.UTF_8);
        check(text.endsWith(" test@host"), "name");
        byte[] raw = Base64.getDecoder().decode(text.split(" ")[0]);
        ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        check(raw.length == 524 && b.getInt(0) == 64, "struct size");
        BigInteger word = BigInteger.ONE.shiftLeft(32);
        BigInteger n0 = BigInteger.valueOf(b.getInt(8) & 0xffffffffL);
        BigInteger n0inv = BigInteger.valueOf(b.getInt(4) & 0xffffffffL);
        check(n0.multiply(n0inv).add(BigInteger.ONE).mod(word).signum() == 0, "n0inv");
        check(number(raw, 8).equals(pub.getModulus()), "modulus");
        check(number(raw, 264).equals(
                BigInteger.valueOf(2).modPow(BigInteger.valueOf(4096), pub.getModulus())), "rr");
        check(b.getInt(520) == 65537, "exponent");
        Files.write(new File(dir, "android.pub").toPath(),
                text.split(" ")[0].getBytes(StandardCharsets.UTF_8));

        byte[] token = new byte[20];
        new java.security.SecureRandom().nextBytes(token);
        Files.write(new File(dir, "token").toPath(), token);
        Files.write(new File(dir, "sig").toPath(), AdbClient.sign(key, token));
        Files.write(new File(dir, "pub.pem").toPath(), pem("PUBLIC KEY", key.getPublic().getEncoded()));
        Files.write(new File(dir, "priv.pem").toPath(),
                pem("PRIVATE KEY", key.getPrivate().getEncoded()));
    }

    private static byte[] pem(String type, byte[] der) {
        return ("-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der)
                + "\n-----END " + type + "-----\n").getBytes();
    }

    private static BigInteger number(byte[] raw, int offset) {
        byte[] big = new byte[256];
        for (int i = 0; i < 256; i++) big[i] = raw[offset + 255 - i];
        return new BigInteger(1, big);
    }

    private static void lan() {
        for (String ok : new String[] {"192.168.1.20", "10.0.0.1", "172.16.0.9",
                "172.31.255.1", "169.254.1.1"}) {
            check(AdbClient.isLanAddress(ok), ok);
        }
        for (String no : new String[] {null, "", "8.8.8.8", "172.32.0.1", "127.0.0.1",
                "192.168.1", "192.168.1.256", "tv.example.com", "192.168.1.2:5555"}) {
            check(!AdbClient.isLanAddress(no), String.valueOf(no));
        }
    }

    // ---------- key events ----------

    private static void keyCommands() {
        for (int code : new int[] {19, 20, 21, 22, 23}) {
            check(AdbClient.allowedKey(code), "D-pad " + code);
            check(AdbClient.keyCommand(false, code).equals("input keyevent " + code),
                    "D-pad command " + code);
        }
        check(AdbClient.keyCommand(false, 29, 62, 7).equals("input keyevent 29 62 7"), "keyevent");
        check(AdbClient.keyCommand(true, 29).equals("input keycombination 59 29"), "shift");
        for (int code = -5; code < 400; code++) {
            if (AdbClient.allowedKey(code)) continue;
            try {
                AdbClient.keyCommand(false, code);
                check(false, "key " + code + " allowed");
            } catch (IllegalArgumentException expected) {
                checks++;
            }
        }
        // Power, home, volume and the like are not in the list.
        for (int code : new int[] {3, 4, 24, 25, 26, 82, 85, 187, 223}) {
            check(!AdbClient.allowedKey(code), "device key " + code);
        }
        int[][] bad = {{}, new int[AdbClient.MAX_KEYS + 1]};
        for (int[] codes : bad) {
            try {
                AdbClient.keyCommand(false, codes);
                check(false, "bad length accepted");
            } catch (IllegalArgumentException expected) {
                checks++;
            }
        }
        try {
            AdbClient.keyCommand(true, 29, 30);
            check(false, "two shifted keys");
        } catch (IllegalArgumentException expected) {
            checks++;
        }
    }

    /** Several commands on one connection, then each way a command can fail. */
    private static void keySession(KeyPair key) throws Exception {
        String[] answers = {"tvbridge-exit:0\n", "tvbridge-exit:0\n",
                "Error: Unknown command: keycombination\ntvbridge-exit:0\n",
                "java.lang.SecurityException: INJECT_EVENTS\ntvbridge-exit:255\n",
                "tvbridge-exit:1\n", null};
        List<String> opened = new ArrayList<>();
        try (ServerSocket server = new ServerSocket(0)) {
            Thread t = new Thread(() -> {
                try (Socket s = server.accept()) {
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    AdbClient.read(in);
                    send(s, AdbClient.CNXN, AdbClient.VERSION, 4096, "device::".getBytes());
                    for (String answer : answers) {
                        AdbClient.Message open = AdbClient.read(in);
                        while (open.command != AdbClient.OPEN) open = AdbClient.read(in);
                        opened.add(new String(open.data, 0, open.data.length - 1));
                        if (answer == null) return; // Hangs up mid command.
                        send(s, AdbClient.OKAY, 42, open.arg0, new byte[0]);
                        send(s, AdbClient.WRTE, 42, open.arg0, answer.getBytes());
                        AdbClient.read(in);
                        send(s, AdbClient.CLSE, 42, open.arg0, new byte[0]);
                    }
                } catch (Exception ignored) {
                    // The client hanging up ends the script.
                }
            });
            t.start();
            AdbClient adb = new AdbClient("127.0.0.1", server.getLocalPort(), key, "t@t");
            adb.replyTimeoutMs = 1000;
            try (AdbClient.Keys keys = adb.openKeys()) {
                keys.press(false, 29, 30);
                keys.press(true, 31);
                check(fails(keys).notRun, "unknown command did not run");
                check(fails(keys).notRun, "refused injection did not run");
                check(!fails(keys).notRun, "other failures may have typed");
                check(!fails(keys).notRun, "a lost connection may have typed");
            }
            t.join(3000);
        }
        check(opened.size() == 6 && opened.get(0).equals(
                "shell:input keyevent 29 30; echo tvbridge-exit:$?")
                && opened.get(1).equals(
                "shell:input keycombination 59 31; echo tvbridge-exit:$?"), "streams " + opened);
    }

    private static AdbClient.AdbException fails(AdbClient.Keys keys) {
        try {
            keys.press(false, 29);
        } catch (AdbClient.AdbException e) {
            check(!e.getMessage().contains("29"), "error does not name keys");
            return e;
        }
        throw new AssertionError("the key command did not fail");
    }

    // ---------- fake daemon ----------

    interface Script {
        void serve(DataInputStream in, Socket socket) throws Exception;
    }

    private static void send(Socket s, int command, int arg0, int arg1, byte[] data)
            throws IOException {
        s.getOutputStream().write(
                AdbClient.encode(new AdbClient.Message(command, arg0, arg1, data)));
    }

    private static AdbClient.Reason attempt(KeyPair key, Script script, String... expectedOutput)
            throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            Thread t = new Thread(() -> {
                try (Socket s = server.accept()) {
                    script.serve(new DataInputStream(s.getInputStream()), s);
                } catch (Exception ignored) {
                    // The client hanging up ends the script.
                }
            });
            t.start();
            AdbClient adb = new AdbClient("127.0.0.1", server.getLocalPort(), key, "t@t");
            adb.replyTimeoutMs = 500;
            adb.promptTimeoutMs = 500;
            try {
                adb.allowRestrictedSettings();
                return null;
            } catch (AdbClient.AdbException e) {
                for (String text : expectedOutput) {
                    check(e.getMessage().contains(text), "failure includes " + text);
                }
                return e.reason;
            } finally {
                t.join(3000);
            }
        }
    }

    /** A daemon that accepts anyone and answers the shell with the given chunks. */
    private static Script shell(List<String> opened, String... chunks) {
        return (in, s) -> {
            AdbClient.read(in);
            send(s, AdbClient.CNXN, AdbClient.VERSION, 4096, "device::".getBytes());
            AdbClient.Message open = AdbClient.read(in);
            opened.add(new String(open.data, 0, open.data.length - 1));
            send(s, AdbClient.OKAY, 42, open.arg0, new byte[0]);
            for (String chunk : chunks) {
                send(s, AdbClient.WRTE, 42, open.arg0, chunk.getBytes());
                check(AdbClient.read(in).command == AdbClient.OKAY, "WRTE acknowledged");
            }
            send(s, AdbClient.CLSE, 42, open.arg0, new byte[0]);
            AdbClient.read(in);
        };
    }

    private static void fakeDaemon(KeyPair key) throws Exception {
        List<String> opened = new ArrayList<>();
        check(attempt(key, shell(opened, "tvbridge-ex", "it:0:0\n")) == null,
                "split output, success");
        check(opened.equals(Arrays.asList("shell:appops set com.henrique.tvbridge"
                + " ACCESS_RESTRICTED_SETTINGS allow; first=$?; "
                + "pm grant com.henrique.tvbridge android.permission.WRITE_SECURE_SETTINGS"
                + "; echo tvbridge-exit:$first:$?")), "both fixed commands in order");
        for (String codes : new String[] {"255:0", "0:1", "1:2", "0", "0:"}) {
            check(attempt(key, shell(opened, "Error: refused\ntvbridge-exit:" + codes + "\n"),
                    "Error: refused") == AdbClient.Reason.COMMAND_FAILED, "exit " + codes);
        }
        check(attempt(key, shell(opened)) == AdbClient.Reason.COMMAND_FAILED,
                "no exit mark is not success");
        check(attempt(key, (in, s) -> {
            AdbClient.read(in);
            send(s, AdbClient.STLS, 0x01000000, 0, new byte[0]);
            in.read();
        }) == AdbClient.Reason.TLS_REQUIRED, "TLS port");
        check(attempt(key, (in, s) -> {
            AdbClient.read(in);
            for (int i = 0; i < 2; i++) {
                send(s, AdbClient.AUTH, AdbClient.AUTH_TOKEN, 0, new byte[20]);
                AdbClient.Message reply = AdbClient.read(in);
                check(reply.arg0 == AdbClient.AUTH_SIGNATURE, "only signatures, never the key");
            }
        }) == AdbClient.Reason.NOT_AUTHORIZED, "unknown key, no prompt");
        check(attempt(key, (in, s) -> {
            while (in.read() >= 0) { }
        }) == AdbClient.Reason.PROTOCOL, "silent daemon times out");
        check(attempt(key, (in, s) -> AdbClient.read(in)) == AdbClient.Reason.PROTOCOL,
                "daemon hangs up");
        try {
            int port;
            try (ServerSocket s = new ServerSocket(0)) {
                port = s.getLocalPort();
            }
            new AdbClient("127.0.0.1", port, key, "t@t").check();
            check(false, "connected to a closed port");
        } catch (AdbClient.AdbException e) {
            check(e.reason == AdbClient.Reason.UNREACHABLE, "closed port");
        }
    }
}
