package com.henrique.tvremote;

// This file is duplicated byte for byte (except the package line) in
// remote/src/com/henrique/tvremote/AdbClient.java: there is no Gradle and no
// shared module. Change both; tools/test_adb.sh fails if they differ.

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * Minimal ADB client for classic "network debugging" (plain TCP, RSA key
 * authentication). It is NOT a shell: it only runs the two fixed permission commands
 * below and {@code input} with key codes from a closed list (see {@link #keyCommand}).
 *
 * Wireless debugging (TLS + pairing code) is not implemented; a daemon that
 * asks for TLS is reported as {@link Reason#TLS_REQUIRED}.
 *
 * No Android classes here, so it is tested on the JVM.
 */
final class AdbClient {
    static final int PORT = 5555;

    private static final String EXIT_MARK = "tvbridge-exit:";
    static final String ALLOW_COMMAND =
            "appops set com.henrique.tvbridge ACCESS_RESTRICTED_SETTINGS allow";
    private static final String GRANT_COMMAND =
            "pm grant com.henrique.tvbridge android.permission.WRITE_SECURE_SETTINGS";

    enum Reason { UNREACHABLE, NOT_AUTHORIZED, TLS_REQUIRED, PROTOCOL, COMMAND_FAILED }

    static final class AdbException extends IOException {
        final Reason reason;
        /** True only when it is certain that the command did nothing on the device. */
        final boolean notRun;

        AdbException(Reason reason, String message) {
            this(reason, message, false);
        }

        AdbException(Reason reason, String message, boolean notRun) {
            super(message);
            this.reason = reason;
            this.notRun = notRun;
        }
    }

    /** Called when the public key was offered and the device is showing its dialog. */
    interface PromptListener {
        void onPrompt();
    }

    /** A literal private or link-local IPv4 address: the only kind TV Remote talks to. */
    static boolean isLanAddress(String text) {
        if (text == null || !text.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        String[] part = text.split("\\.");
        int[] b = new int[4];
        for (int i = 0; i < 4; i++) {
            b[i] = Integer.parseInt(part[i]);
            if (b[i] > 255) return false;
        }
        return b[0] == 10 || (b[0] == 172 && b[1] >= 16 && b[1] <= 31)
                || (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254);
    }

    // ---------- key events ----------

    private static final int SHIFT_LEFT = 59;
    /** Most key events in one {@code input} call: enough to clear a 200 character field. */
    static final int MAX_KEYS = 201;

    /**
     * The closed list: unknown (does nothing, used as a probe), 0-9, *, #, a-z, comma,
     * period, space, enter, delete, - = ; ' / @ +, move-to-end, and D-pad arrows and center (19-23).
     */
    static boolean allowedKey(int code) {
        return code == 0 || (code >= 7 && code <= 18) || (code >= 29 && code <= 56)
                || (code >= 19 && code <= 23) || code == 62 || code == 66 || code == 67 || code == 69 || code == 70
                || (code >= 74 && code <= 77) || code == 81 || code == 123;
    }

    /**
     * The only way a key command is built: decimal integers from the closed list, so no
     * text of any caller can reach the shell. With shift, exactly one key (Android 12+).
     */
    static String keyCommand(boolean shift, int... codes) {
        if (codes.length == 0 || codes.length > MAX_KEYS || (shift && codes.length != 1)) {
            throw new IllegalArgumentException("bad number of keys");
        }
        StringBuilder command = new StringBuilder(
                shift ? "input keycombination " + SHIFT_LEFT : "input keyevent");
        for (int code : codes) {
            if (!allowedKey(code)) throw new IllegalArgumentException("key not allowed");
            command.append(' ').append(code);
        }
        return command.toString();
    }

    /** Opens one authorized connection to send keys through; never shows a dialog. */
    Keys openKeys() throws IOException, GeneralSecurityException {
        return new Keys(connect(null));
    }

    final class Keys implements AutoCloseable {
        private final Connection connection;
        private int stream = 1;

        private Keys(Connection connection) {
            this.connection = connection;
        }

        /** Key events in order, in a single command. Error messages never name the keys. */
        void press(boolean shift, int... codes) throws AdbException {
            String command = keyCommand(shift, codes) + "; echo " + EXIT_MARK + "$?";
            String output;
            try {
                output = connection.shell(command, stream++);
            } catch (AdbException e) {
                throw e;
            } catch (IOException e) {
                throw new AdbException(Reason.PROTOCOL, "the connection to the TV was lost");
            }
            int mark = output.lastIndexOf(EXIT_MARK);
            if (mark < 0) throw new AdbException(Reason.PROTOCOL, "the TV did not confirm the keys");
            String said = output.substring(0, mark).toLowerCase(java.util.Locale.ROOT);
            boolean complained = said.contains("error") || said.contains("exception")
                    || said.contains("unknown command") || said.contains("usage:")
                    || said.contains("not found");
            if (complained || !output.substring(mark + EXIT_MARK.length()).trim().equals("0")) {
                // Both are refused before any event is injected.
                boolean refused = said.contains("unknown command")
                        || said.contains("securityexception");
                throw new AdbException(Reason.COMMAND_FAILED, "the TV refused the key events",
                        refused);
            }
        }

        @Override
        public void close() {
            try {
                connection.close();
            } catch (IOException ignored) {
                // Nothing left to send.
            }
        }
    }

    // ---------- wire format ----------

    static final int CNXN = 0x4e584e43;
    static final int AUTH = 0x48545541;
    static final int STLS = 0x534c5453;
    static final int OPEN = 0x4e45504f;
    static final int OKAY = 0x59414b4f;
    static final int WRTE = 0x45545257;
    static final int CLSE = 0x45534c43;

    static final int AUTH_TOKEN = 1;
    static final int AUTH_SIGNATURE = 2;
    static final int AUTH_RSAPUBLICKEY = 3;

    /** The last protocol version in which both sides must send checksums. */
    static final int VERSION = 0x01000000;
    static final int MAX_DATA = 4096;
    private static final int MAX_PAYLOAD = 1 << 20;

    static final class Message {
        final int command;
        final int arg0;
        final int arg1;
        final byte[] data;

        Message(int command, int arg0, int arg1, byte[] data) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data;
        }
    }

    static int checksum(byte[] data) {
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        return sum;
    }

    static byte[] encode(Message m) {
        ByteBuffer b = ByteBuffer.allocate(24 + m.data.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(m.command).putInt(m.arg0).putInt(m.arg1).putInt(m.data.length)
                .putInt(checksum(m.data)).putInt(~m.command).put(m.data);
        return b.array();
    }

    static Message read(DataInputStream in) throws IOException {
        byte[] header = new byte[24];
        in.readFully(header);
        ByteBuffer b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int command = b.getInt();
        int arg0 = b.getInt();
        int arg1 = b.getInt();
        int length = b.getInt();
        int sum = b.getInt();
        if (b.getInt() != ~command) throw new AdbException(Reason.PROTOCOL, "bad packet magic");
        if (length < 0 || length > MAX_PAYLOAD) {
            throw new AdbException(Reason.PROTOCOL, "bad packet length");
        }
        byte[] data = new byte[length];
        in.readFully(data);
        if (checksum(data) != sum) throw new AdbException(Reason.PROTOCOL, "bad packet checksum");
        return new Message(command, arg0, arg1, data);
    }

    // ---------- key ----------

    /**
     * Loads the RSA key from the app's private storage, creating it the first
     * time. A damaged file is replaced, which means pairing again.
     */
    static synchronized KeyPair loadOrCreateKey(File file)
            throws IOException, GeneralSecurityException {
        if (file.isFile()) {
            try {
                ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(file.toPath()));
                byte[] priv = new byte[b.getInt()];
                b.get(priv);
                byte[] pub = new byte[b.remaining()];
                b.get(pub);
                KeyFactory factory = KeyFactory.getInstance("RSA");
                return new KeyPair(factory.generatePublic(new X509EncodedKeySpec(pub)),
                        factory.generatePrivate(new PKCS8EncodedKeySpec(priv)));
            } catch (RuntimeException | GeneralSecurityException damaged) {
                // Fall through and make a new one.
            }
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        byte[] priv = pair.getPrivate().getEncoded();
        byte[] pub = pair.getPublic().getEncoded();
        File temp = new File(file.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(temp)) {
            out.write(ByteBuffer.allocate(4 + priv.length + pub.length)
                    .putInt(priv.length).put(priv).put(pub).array());
        }
        if (!temp.renameTo(file)) throw new IOException("could not save the ADB key");
        return pair;
    }

    /**
     * adbd treats the 20-byte token as an already computed SHA-1 digest, so it
     * is signed raw behind the SHA-1 DigestInfo prefix.
     */
    static byte[] sign(KeyPair key, byte[] token) throws GeneralSecurityException {
        byte[] prefix = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02,
                0x1a, 0x05, 0x00, 0x04, 0x14};
        Signature signature = Signature.getInstance("NONEwithRSA");
        signature.initSign(key.getPrivate());
        signature.update(prefix);
        signature.update(token);
        return signature.sign();
    }

    /**
     * Android's RSAPublicKey struct (little endian: word count, n0inv, modulus,
     * R^2 mod n, exponent) in base64, followed by " name" and a NUL.
     */
    static byte[] androidPublicKey(RSAPublicKey key, String name) {
        BigInteger n = key.getModulus();
        if (n.bitLength() != 2048) throw new IllegalArgumentException("RSA-2048 key required");
        BigInteger word = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = n.mod(word).modInverse(word).negate().mod(word);
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);
        ByteBuffer b = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(64).putInt(n0inv.intValue());
        b.put(littleEndian(n, 256)).put(littleEndian(rr, 256));
        b.putInt(key.getPublicExponent().intValue());
        return (base64(b.array()) + " " + name + "\0").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] littleEndian(BigInteger value, int length) {
        byte[] big = value.toByteArray();
        byte[] out = new byte[length];
        for (int i = 0; i < big.length && i < length; i++) out[i] = big[big.length - 1 - i];
        return out;
    }

    // java.util.Base64 needs API 26 and TV Remote supports API 24.
    static String base64(byte[] data) {
        String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < data.length; i += 3) {
            int left = data.length - i;
            int v = (data[i] & 0xff) << 16
                    | (left > 1 ? (data[i + 1] & 0xff) << 8 : 0)
                    | (left > 2 ? data[i + 2] & 0xff : 0);
            s.append(abc.charAt(v >> 18)).append(abc.charAt((v >> 12) & 63))
                    .append(left > 1 ? abc.charAt((v >> 6) & 63) : '=')
                    .append(left > 2 ? abc.charAt(v & 63) : '=');
        }
        return s.toString();
    }

    // ---------- operations ----------

    private final String host;
    private final int port;
    private final KeyPair key;
    private final String keyName;

    int connectTimeoutMs = 4000;
    int replyTimeoutMs = 10000;
    /** How long the person has to accept the dialog on the TV. */
    int promptTimeoutMs = 60000;

    AdbClient(String host, int port, KeyPair key, String keyName) {
        this.host = host;
        this.port = port;
        this.key = key;
        this.keyName = keyName;
    }

    /**
     * First-time authorization. Offers the public key, waits for the person to
     * accept on the device, then reconnects without offering it: that fails
     * unless "Always allow" was ticked.
     */
    void pair(PromptListener listener) throws IOException, GeneralSecurityException {
        try (Connection c = connect(listener)) {
            // Authorized.
        }
        try {
            check();
        } catch (AdbException e) {
            if (e.reason != Reason.NOT_AUTHORIZED) throw e;
            throw new AdbException(Reason.NOT_AUTHORIZED, "allowed only once. Pair again and tick"
                    + " \"Always allow from this computer\"");
        }
    }

    /** Connects and authenticates with the already accepted key; never shows a dialog. */
    void check() throws IOException, GeneralSecurityException {
        try (Connection c = connect(null)) {
            // Authorized. Connecting also refreshes Android's 7-day expiry of the key.
        }
    }

    /** Lifts Android's "restricted setting" block and grants TV Bridge permission to re-enable accessibility. Never shows a dialog. */
    void allowRestrictedSettings() throws IOException, GeneralSecurityException {
        try (Connection c = connect(null)) {
            String output = c.allowRestrictedSettings();
            int mark = output.lastIndexOf(EXIT_MARK);
            if (mark < 0 || !output.substring(mark + EXIT_MARK.length()).trim().equals("0:0")) {
                String said = (mark < 0 ? output : output.substring(0, mark)).trim();
                if (said.length() > 200) said = said.substring(0, 200);
                throw new AdbException(Reason.COMMAND_FAILED,
                        "the TV could not apply both permissions" + (said.isEmpty() ? "" : ": " + said));
            }
        }
    }

    private Connection connect(PromptListener listener)
            throws IOException, GeneralSecurityException {
        Socket socket = new Socket();
        boolean ok = false;
        boolean offered = false;
        try {
            try {
                socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            } catch (IOException e) {
                throw new AdbException(Reason.UNREACHABLE, "nothing is listening on " + host + ":"
                        + port + ". Is Network debugging on?");
            }
            socket.setSoTimeout(replyTimeoutMs);
            Connection c = new Connection(socket);
            c.send(CNXN, VERSION, MAX_DATA, "host::\0".getBytes(StandardCharsets.UTF_8));
            boolean signed = false;
            while (true) {
                Message m = read(c.in);
                if (m.command == CNXN) {
                    ok = true;
                    return c;
                }
                if (m.command == STLS) {
                    throw new AdbException(Reason.TLS_REQUIRED, "this port needs Wireless debugging"
                            + " (TLS), which is not supported. Use Network debugging");
                }
                if (m.command != AUTH || m.arg0 != AUTH_TOKEN || m.data.length != 20) {
                    throw new AdbException(Reason.PROTOCOL, "unexpected answer from the TV");
                }
                if (!signed) {
                    signed = true;
                    c.send(AUTH, AUTH_SIGNATURE, 0, sign(key, m.data));
                } else if (listener != null && !offered) {
                    offered = true;
                    socket.setSoTimeout(promptTimeoutMs);
                    c.send(AUTH, AUTH_RSAPUBLICKEY, 0,
                            androidPublicKey((RSAPublicKey) key.getPublic(), keyName));
                    listener.onPrompt();
                } else {
                    throw new AdbException(Reason.NOT_AUTHORIZED,
                            "the TV does not trust this key. Pair again");
                }
            }
        } catch (SocketTimeoutException e) {
            throw offered
                    ? new AdbException(Reason.NOT_AUTHORIZED,
                            "the debugging dialog was not accepted on the TV")
                    : new AdbException(Reason.PROTOCOL, "the TV stopped answering");
        } catch (EOFException e) {
            throw new AdbException(Reason.PROTOCOL, "the TV closed the connection");
        } finally {
            if (!ok) socket.close();
        }
    }

    private final class Connection implements AutoCloseable {
        private final Socket socket;
        final DataInputStream in;
        private final OutputStream out;

        Connection(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new DataInputStream(socket.getInputStream());
            this.out = socket.getOutputStream();
        }

        void send(int command, int arg0, int arg1, byte[] data) throws IOException {
            out.write(encode(new Message(command, arg0, arg1, data)));
            out.flush();
        }

        /** Runs both fixed commands and returns their output, read until CLSE. */
        String allowRestrictedSettings() throws IOException {
            return shell(ALLOW_COMMAND + "; first=$?; " + GRANT_COMMAND
                    + "; echo " + EXIT_MARK + "$first:$?", 1);
        }

        /** Private: callers only pass the fixed commands and keyCommand output. */
        private String shell(String command, int local) throws IOException {
            socket.setSoTimeout(replyTimeoutMs);
            long deadline = System.currentTimeMillis() + 3L * replyTimeoutMs;
            send(OPEN, local, 0, ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            boolean opened = false;
            try {
                while (System.currentTimeMillis() < deadline && output.size() < 65536) {
                    Message m = read(in);
                    if (m.arg1 != local) continue;
                    if (m.command == OKAY) {
                        opened = true;
                    } else if (m.command == WRTE) {
                        output.write(m.data);
                        send(OKAY, local, m.arg0, new byte[0]);
                    } else if (m.command == CLSE) {
                        if (!opened) {
                            throw new AdbException(Reason.COMMAND_FAILED,
                                    "the TV would not open a shell", true);
                        }
                        send(CLSE, local, m.arg0, new byte[0]);
                        return new String(output.toByteArray(), StandardCharsets.UTF_8);
                    }
                }
            } catch (SocketTimeoutException e) {
                // Reported below.
            }
            throw new AdbException(Reason.PROTOCOL, "the TV did not finish the command");
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
