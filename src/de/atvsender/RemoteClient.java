package de.atvsender;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/** Apple TV remote control over the Companion protocol (the one the iPhone's
 *  Control Center remote uses): own HAP pairing, then HID button presses and app launching. */
public class RemoteClient {
    public static final int UP = 1, DOWN = 2, LEFT = 3, RIGHT = 4, MENU = 5, SELECT = 6, HOME = 7,
        VOL_UP = 8, VOL_DOWN = 9, SIRI = 10, SCREENSAVER = 11, SLEEP = 12, WAKE = 13, PLAY_PAUSE = 14,
        CH_UP = 15, CH_DOWN = 16, GUIDE = 17, PAGE_UP = 18, PAGE_DOWN = 19;

    private static final int PS_START = 3, PS_NEXT = 4, PV_START = 5, PV_NEXT = 6, U_OPACK = 7, E_OPACK = 8, P_OPACK = 9;

    private final String host; private final int port; private final AirPlayClient.Log log;
    private Socket sock; private InputStream in; private OutputStream out;
    private byte[] outKey, inKey; private long outCtr, inCtr;
    private final BlockingQueue<Map<?, ?>> authQueue = new ArrayBlockingQueue<>(4);
    private final Map<Long, BlockingQueue<Map<?, ?>>> waiting = new HashMap<>();
    private long xid = 1000 + (long) (Math.random() * 30000);
    private volatile boolean closed;
    private byte[] psSalt, psServerPub;

    public RemoteClient(String host, int port, AirPlayClient.Log log) { this.host = host; this.port = port; this.log = log; }

    public void connect() throws IOException {
        sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), 5000);
        sock.setTcpNoDelay(true);
        in = sock.getInputStream(); out = sock.getOutputStream();
        Thread t = new Thread(new Runnable() { public void run() { readLoop(); } }, "companion-rx");
        t.setDaemon(true); t.start();
        log.log("Fernbedienung: verbunden mit " + host + ":" + port);
    }

    public boolean isClosed() { return closed; }

    public void close() {
        closed = true;
        try { if (sock != null) sock.close(); } catch (IOException ignored) { }
    }

    // ---------------- framing ----------------
    private static byte[] nonce(long c) { byte[] n = new byte[12]; for (int i = 0; i < 8; i++) n[i] = (byte) (c >>> (8 * i)); return n; }

    private synchronized void send(int type, byte[] payload) throws IOException {
        int len = payload.length + (outKey != null && payload.length > 0 ? 16 : 0);
        byte[] hdr = {(byte) type, (byte) (len >>> 16), (byte) (len >>> 8), (byte) len};
        if (outKey != null && payload.length > 0) payload = Crypto.aeadEncrypt(outKey, nonce(outCtr++), hdr, payload);
        out.write(Crypto.concat(hdr, payload)); out.flush();
    }

    private void readLoop() {
        try {
            DataInputStream din = new DataInputStream(in);
            byte[] hdr = new byte[4];
            while (!closed) {
                din.readFully(hdr);
                int len = ((hdr[1] & 0xff) << 16) | ((hdr[2] & 0xff) << 8) | (hdr[3] & 0xff);
                byte[] p = new byte[len]; din.readFully(p);
                if (inKey != null && len > 0) {
                    p = Crypto.aeadDecrypt(inKey, nonce(inCtr++), hdr, p);
                    if (p == null) { log.log("Fernbedienung: Entschlüsselung fehlgeschlagen"); break; }
                }
                int type = hdr[0] & 0xff;
                if (len == 0) continue;
                Object o;
                try { o = Opack.unpack(p); } catch (Exception e) { log.log("~Fernbedienung: unlesbar (Typ " + type + ")"); continue; }
                if (!(o instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) o;
                if (type >= PS_START && type <= PV_NEXT) { authQueue.offer(m); continue; }
                if (type != E_OPACK && type != U_OPACK && type != P_OPACK) continue;
                Object t = m.get("_t");
                if (t instanceof Long && (Long) t == 3) {
                    Object x = m.get("_x");
                    BlockingQueue<Map<?, ?>> q;
                    synchronized (waiting) { q = x instanceof Long ? waiting.remove(x) : null; }
                    if (q != null) q.offer(m);
                } else if (t instanceof Long && (Long) t == 1) {
                    Object id = m.get("_i");
                    // TVSystemStatus tells whether the Apple TV sees the TV (HDMI-CEC) as on/off – show it.
                    if ("TVSystemStatus".equals(id)) log.log("Apple TV meldet Fernseher-Status: " + m.get("_c"));
                    else log.log("~Apple TV Fernbedienung-Ereignis: " + id);
                } else if (t instanceof Long && (Long) t == 2) {
                    log.log("~Apple TV fragt: " + m.get("_i"));
                }
            }
        } catch (IOException e) {
            if (!closed) log.log("Fernbedienung: Verbindung getrennt");
        } finally { closed = true; }
    }

    private Map<Integer, byte[]> auth(int type, Map<String, Object> msg) throws IOException {
        authQueue.clear();
        send(type, Opack.pack(msg));
        Map<?, ?> r;
        try { r = authQueue.poll(type == PS_NEXT ? 30 : 8, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IOException("unterbrochen"); }
        if (r == null) throw new IOException("Apple TV antwortet nicht (Kopplung)");
        Object pd = r.get("_pd");
        if (!(pd instanceof byte[])) throw new IOException("Kopplungsdaten fehlen: " + r);
        Map<Integer, byte[]> tlv = Tlv8.read((byte[]) pd);
        if (tlv.containsKey(Tlv8.ERROR)) {
            int e = tlv.get(Tlv8.ERROR)[0] & 0xff;
            throw new IOException("Apple TV meldet Fehler (" + (e == 2 ? "falsche PIN / Kopplung ungültig" : e == 3 ? "zu viele Versuche, kurz warten" : "Code " + e) + ")");
        }
        return tlv;
    }


    private static Map<String, Object> pd(byte[] tlv) { Map<String, Object> m = new LinkedHashMap<>(); m.put("_pd", tlv); return m; }

    // ---------------- pairing ----------------
    public void pairStart() throws IOException {
        Map<String, Object> m = pd(Tlv8.write(Tlv8.METHOD, Tlv8.b(0), Tlv8.SEQ, Tlv8.b(1)));
        m.put("_pwTy", 1);
        Map<Integer, byte[]> r = auth(PS_START, m);
        psSalt = r.get(Tlv8.SALT); psServerPub = r.get(Tlv8.PUBLIC_KEY);
        if (psSalt == null || psServerPub == null) throw new IOException("Kopplung: Antwort unvollständig");
        log.log("Fernbedienung: PIN sollte jetzt auf dem Fernseher stehen");
    }

    public AirPlayClient.Credentials pairFinish(String pin) throws IOException {
        byte[] seed = Crypto.random(32), ltpk = Crypto.ed25519PublicKey(seed);
        byte[] pairingId = UUID.randomUUID().toString().toUpperCase(java.util.Locale.US).getBytes(StandardCharsets.UTF_8);
        Crypto.SrpClient srp = new Crypto.SrpClient(psSalt, psServerPub, pin.trim(), Crypto.random(32));
        Map<String, Object> m3 = pd(Tlv8.write(Tlv8.SEQ, Tlv8.b(3), Tlv8.PUBLIC_KEY, srp.A, Tlv8.PROOF, srp.M1)); m3.put("_pwTy", 1);
        Map<Integer, byte[]> r4 = auth(PS_NEXT, m3);
        byte[] proof = r4.get(Tlv8.PROOF);
        if (proof == null || !srp.verifyServer(proof)) throw new IOException("PIN falsch?");
        byte[] devX = Crypto.hkdf("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", srp.K);
        byte[] key = Crypto.hkdf("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", srp.K);
        byte[] sig = Crypto.ed25519Sign(seed, Crypto.concat(devX, pairingId, ltpk));
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", "ATV Sender (Android)"); info.put("model", "Android");
        byte[] inner = Tlv8.write(Tlv8.IDENTIFIER, pairingId, Tlv8.PUBLIC_KEY, ltpk, Tlv8.SIGNATURE, sig, 0x11, Opack.pack(info));
        byte[] enc = Crypto.aeadEncrypt(key, "PS-Msg05".getBytes(StandardCharsets.US_ASCII), null, inner);
        Map<String, Object> m5 = pd(Tlv8.write(Tlv8.SEQ, Tlv8.b(5), Tlv8.ENCRYPTED, enc)); m5.put("_pwTy", 1);
        Map<Integer, byte[]> r6 = auth(PS_NEXT, m5);
        byte[] dec = Crypto.aeadDecrypt(key, "PS-Msg06".getBytes(StandardCharsets.US_ASCII), null, r6.get(Tlv8.ENCRYPTED));
        if (dec == null) throw new IOException("Kopplung: Antwort nicht entschlüsselbar");
        Map<Integer, byte[]> t = Tlv8.read(dec);
        AirPlayClient.Credentials c = new AirPlayClient.Credentials();
        c.atvId = t.get(Tlv8.IDENTIFIER); c.atvLtpk = t.get(Tlv8.PUBLIC_KEY); c.ourSeed = seed; c.clientId = pairingId;
        if (c.atvId == null || c.atvLtpk == null) throw new IOException("Kopplung unvollständig");
        log.log("Fernbedienung gekoppelt ✓");
        return c;
    }

    public void verify(AirPlayClient.Credentials c) throws IOException {
        byte[] priv = Crypto.random(32), pub = Crypto.x25519Base(priv);
        Map<String, Object> m1 = pd(Tlv8.write(Tlv8.SEQ, Tlv8.b(1), Tlv8.PUBLIC_KEY, pub)); m1.put("_auTy", 4);
        Map<Integer, byte[]> r2 = auth(PV_START, m1);
        byte[] atvPub = r2.get(Tlv8.PUBLIC_KEY);
        if (atvPub == null) throw new IOException("Prüfung: Antwort unvollständig");
        byte[] shared = Crypto.x25519(priv, atvPub);
        byte[] key = Crypto.hkdf("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared);
        byte[] dec = Crypto.aeadDecrypt(key, "PV-Msg02".getBytes(StandardCharsets.US_ASCII), null, r2.get(Tlv8.ENCRYPTED));
        if (dec == null) throw new IOException("Prüfung: nicht entschlüsselbar");
        Map<Integer, byte[]> t = Tlv8.read(dec);
        byte[] id = t.get(Tlv8.IDENTIFIER), sig = t.get(Tlv8.SIGNATURE);
        if (id == null || !Arrays.equals(id, c.atvId) || !Crypto.ed25519Verify(c.atvLtpk, Crypto.concat(atvPub, id, pub), sig))
            log.log("~Fernbedienung: Apple-TV-Signatur passt nicht zur Kopplung");
        byte[] mySig = Crypto.ed25519Sign(c.ourSeed, Crypto.concat(pub, c.clientId, atvPub));
        byte[] enc = Crypto.aeadEncrypt(key, "PV-Msg03".getBytes(StandardCharsets.US_ASCII), null,
            Tlv8.write(Tlv8.IDENTIFIER, c.clientId, Tlv8.SIGNATURE, mySig));
        auth(PV_NEXT, pd(Tlv8.write(Tlv8.SEQ, Tlv8.b(3), Tlv8.ENCRYPTED, enc)));
        outKey = Crypto.hkdf("", "ClientEncrypt-main", shared);
        inKey = Crypto.hkdf("", "ServerEncrypt-main", shared);
        log.log("~Fernbedienung: verschlüsselt");
    }

    // ---------------- messages ----------------
    /** Sends a request and waits for the response (null on timeout). */
    public Map<?, ?> request(String id, Map<String, Object> content) throws IOException {
        long x;
        BlockingQueue<Map<?, ?>> q = new ArrayBlockingQueue<>(1);
        synchronized (waiting) { x = xid++; waiting.put(x, q); }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("_i", id); m.put("_t", 2); m.put("_c", content); m.put("_x", x);
        send(E_OPACK, Opack.pack(m));
        Map<?, ?> r;
        try { r = q.poll(5, TimeUnit.SECONDS); } catch (InterruptedException e) { r = null; }
        synchronized (waiting) { waiting.remove(x); }
        if (r != null && r.containsKey("_em")) log.log("Fernbedienung: " + id + " → " + r.get("_em"));
        return r;
    }

    public void event(String id, Map<String, Object> content) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        long x; synchronized (waiting) { x = xid++; }
        m.put("_i", id); m.put("_t", 1); m.put("_c", content); m.put("_x", x);
        send(E_OPACK, Opack.pack(m));
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /** Opens the remote session after verify. */
    public void start(String deviceIdHex, AirPlayClient.Credentials c) throws IOException {
        request("_systemInfo", map("_bf", 0, "_cf", 512, "_clFl", 128, "_i", deviceIdHex, "_idsID", new String(c.clientId, StandardCharsets.UTF_8),
            "_pubID", deviceIdHex, "_sf", 256, "_sv", "170.18", "model", "iPhone10,6", "name", "ATV Sender"));
        request("_touchStart", map("_height", 1000.0, "_tFl", 0, "_width", 1000.0));
        long sid = (long) (Math.random() * 0xffffffffL);
        Map<?, ?> r = request("_sessionStart", map("_srvT", "com.apple.tvremoteservices", "_sid", sid));
        if (r == null) throw new IOException("Apple TV startet keine Fernbedienungs-Sitzung");
        try { request("TVRCSessionStart", map("ProtocolVersionKey", "1.2")); } catch (Exception ignored) { }
        log.log("Fernbedienung bereit ✓");
    }

    /** Short button press. */
    private static final String[] NAMES = {"", "Hoch", "Runter", "Links", "Rechts", "Zurück", "OK", "TV", "Lauter", "Leiser", "Siri",
        "Bildschirmschoner", "Aus", "An", "Play/Pause", "Kanal+", "Kanal-", "Guide", "Seite hoch", "Seite runter"};

    public void press(int button) throws IOException {
        log.log("~Taste: " + (button < NAMES.length ? NAMES[button] : String.valueOf(button)));
        request("_hidC", map("_hBtS", 1, "_hidC", button));
        request("_hidC", map("_hBtS", 2, "_hidC", button));
    }

    /** Long press (e.g. hold TV button = Control Center, hold Select = context menu). */
    public void hold(int button, long ms) throws IOException {
        request("_hidC", map("_hBtS", 1, "_hidC", button));
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
        request("_hidC", map("_hBtS", 2, "_hidC", button));
    }

    public void launchApp(String bundleId) throws IOException { request("_launchApp", map("_bundleID", bundleId)); }

    /** Returns installed apps sorted by name: name -> bundle id. */
    public Map<String, String> apps() throws IOException {
        Map<?, ?> r = request("FetchLaunchableApplicationsEvent", new LinkedHashMap<String, Object>());
        Map<String, String> res = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (r != null && r.get("_c") instanceof Map)
            for (Map.Entry<?, ?> e : ((Map<?, ?>) r.get("_c")).entrySet()) res.put(String.valueOf(e.getValue()), String.valueOf(e.getKey()));
        return res;
    }
}
