package de.atvsender;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** AirPlay 2 client for an Apple TV: HAP pair-setup (PIN), pair-verify, encrypted control
 *  channel and "play URL" (the Apple TV fetches and plays an HTTP/HLS stream). */
public class AirPlayClient {
    public interface Log { void log(String s); }

    /** Long-term pairing data, stored on the phone after pairing once. */
    public static final class Credentials {
        public byte[] atvLtpk, ourSeed, atvId, clientId;
        public String serialize() {
            return hex(atvLtpk) + ":" + hex(ourSeed) + ":" + hex(atvId) + ":" + hex(clientId);
        }
        public static Credentials parse(String s) {
            if (s == null) return null;
            String[] p = s.split(":");
            if (p.length != 4) return null;
            Credentials c = new Credentials();
            c.atvLtpk = unhex(p[0]); c.ourSeed = unhex(p[1]); c.atvId = unhex(p[2]); c.clientId = unhex(p[3]);
            return c;
        }
    }

    public static final class Response {
        public int code; public String status = "";
        public Map<String, String> headers = new LinkedHashMap<>();
        public byte[] body = new byte[0];
        public String header(String k) {
            for (Map.Entry<String, String> e : headers.entrySet()) if (e.getKey().equalsIgnoreCase(k)) return e.getValue();
            return null;
        }
        @Override public String toString() { return code + " " + status + " (" + body.length + " B)"; }
    }

    private final String host; private final int port; private final Log log;
    private Socket sock; private InputStream rawIn; private OutputStream rawOut;
    private HapStream hap; // non-null once encrypted
    private byte[] verifyShared; // X25519 shared secret from pair-verify
    private final String dacpId = String.format(Locale.US, "%016X", Crypto.RND.nextLong());
    private final String activeRemote = Long.toString(Crypto.RND.nextInt() & 0xffffffffL);
    private final long sessionId = Crypto.RND.nextInt() & 0x7fffffffL;
    private final String sessionUuid = UUID.randomUUID().toString().toUpperCase(Locale.US);
    private int cseq = 0;
    private volatile int timingCount;
    private final Map<String, String> lastNoisy = new java.util.HashMap<>();
    public int timingRequests() { return timingCount; }
    private volatile boolean closed;
    private DatagramSocket timing; private Socket eventSock; private Thread feedbackThread;

    // pair-setup state
    private byte[] psSalt, psServerPub;

    public AirPlayClient(String host, int port, Log log) { this.host = host; this.port = port; this.log = log; }

    public void connect() throws IOException {
        sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), 5000);
        sock.setTcpNoDelay(true); sock.setSoTimeout(15000);
        rawIn = sock.getInputStream(); rawOut = sock.getOutputStream();
        log.log("TCP verbunden mit " + host + ":" + port);
    }

    public String localIp() { return sock.getLocalAddress().getHostAddress(); }

    // ---------------- generic request ----------------
    public synchronized Response request(String method, String uri, String protocol, Map<String, String> hdrs, byte[] body) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(uri).append(' ').append(protocol).append("\r\n");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("CSeq", Integer.toString(++cseq));
        h.put("DACP-ID", dacpId); h.put("Active-Remote", activeRemote); h.put("Client-Instance", dacpId);
        h.put("User-Agent", "AirPlay/550.10");
        if (hdrs != null) h.putAll(hdrs);
        h.put("Content-Length", Integer.toString(body == null ? 0 : body.length));
        for (Map.Entry<String, String> e : h.entrySet()) sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        sb.append("\r\n");
        byte[] head = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] all = body == null ? head : Crypto.concat(head, body);
        if (hap != null) hap.write(all); else { rawOut.write(all); rawOut.flush(); }
        Response r = readResponse(hap != null ? hap.in : rawIn);
        boolean noisy = uri.equals("/feedback") || uri.equals("/playback-info");
        String key = uri + r.code;
        if (!noisy || !key.equals(lastNoisy.get(uri))) log.log(method + " " + uri + " -> " + r);
        if (noisy) lastNoisy.put(uri, key);
        return r;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c == -1 && b.size() == 0) throw new IOException("Verbindung vom Apple TV geschlossen");
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    static Response readResponse(InputStream in) throws IOException {
        Response r = new Response();
        String first = readLine(in);
        while (first.isEmpty()) first = readLine(in);
        String[] p = first.split(" ", 3);
        if (p.length < 2) throw new IOException("Unerwartete Antwort: " + first);
        r.code = Integer.parseInt(p[1].trim());
        r.status = p.length > 2 ? p[2] : "";
        String line;
        while (!(line = readLine(in)).isEmpty()) {
            int i = line.indexOf(':');
            if (i > 0) r.headers.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
        }
        String cl = r.header("Content-Length");
        if (cl != null) {
            int n = Integer.parseInt(cl.trim());
            byte[] b = new byte[n]; int off = 0;
            while (off < n) { int k = in.read(b, off, n - off); if (k < 0) throw new IOException("EOF im Body"); off += k; }
            r.body = b;
        }
        return r;
    }

    private static Map<String, String> hkpHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Connection", "keep-alive");
        h.put("X-Apple-HKP", "3");
        h.put("Content-Type", "application/octet-stream");
        return h;
    }

    private Map<Integer, byte[]> tlvPost(String path, byte[] tlv) throws IOException {
        Response r = request("POST", path, "HTTP/1.1", hkpHeaders(), tlv);
        if (r.code != 200) throw new IOException(path + " fehlgeschlagen: HTTP " + r.code + " " + r.status);
        Map<Integer, byte[]> m = Tlv8.read(r.body);
        if (m.containsKey(Tlv8.ERROR)) {
            int e = m.get(Tlv8.ERROR)[0] & 0xff;
            String why = e == 2 ? "falsche PIN / Authentifizierung" : e == 3 ? "zu viele Versuche, bitte warten" :
                e == 4 ? "max. Anzahl Kopplungen erreicht" : e == 6 ? "nicht verfügbar" : e == 7 ? "beschäftigt" : "Code " + e;
            throw new IOException(path + ": Apple TV meldet Fehler (" + why + ")");
        }
        return m;
    }

    // ---------------- pair-setup ----------------
    /** Step 1: asks the Apple TV to show a PIN on the TV screen. */
    public void pairStart() throws IOException {
        Response r = request("POST", "/pair-pin-start", "HTTP/1.1", hkpHeaders(), null);
        if (r.code != 200) log.log("Hinweis: /pair-pin-start antwortete " + r.code);
        Map<Integer, byte[]> m = tlvPost("/pair-setup", Tlv8.write(Tlv8.METHOD, Tlv8.b(0), Tlv8.SEQ, Tlv8.b(1)));
        psSalt = m.get(Tlv8.SALT); psServerPub = m.get(Tlv8.PUBLIC_KEY);
        if (psSalt == null || psServerPub == null) throw new IOException("pair-setup M2 unvollständig");
        log.log("PIN sollte jetzt auf dem Fernseher stehen");
    }

    /** Step 2: finishes pairing with the PIN shown on the TV. */
    public Credentials pairFinish(String pin) throws IOException {
        byte[] seed = Crypto.random(32);
        byte[] ltpk = Crypto.ed25519PublicKey(seed);
        byte[] pairingId = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
        Crypto.SrpClient srp = new Crypto.SrpClient(psSalt, psServerPub, pin.trim(), Crypto.random(32));
        Map<Integer, byte[]> m4 = tlvPost("/pair-setup", Tlv8.write(Tlv8.SEQ, Tlv8.b(3), Tlv8.PUBLIC_KEY, srp.A, Tlv8.PROOF, srp.M1));
        byte[] proof = m4.get(Tlv8.PROOF);
        if (proof == null || !srp.verifyServer(proof)) throw new IOException("Apple TV Beweis passt nicht (PIN falsch?)");
        byte[] devX = Crypto.hkdf("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", srp.K);
        byte[] key = Crypto.hkdf("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", srp.K);
        byte[] sig = Crypto.ed25519Sign(seed, Crypto.concat(devX, pairingId, ltpk));
        byte[] inner = Tlv8.write(Tlv8.IDENTIFIER, pairingId, Tlv8.PUBLIC_KEY, ltpk, Tlv8.SIGNATURE, sig);
        byte[] enc = Crypto.aeadEncrypt(key, "PS-Msg05".getBytes(StandardCharsets.US_ASCII), null, inner);
        Map<Integer, byte[]> m6 = tlvPost("/pair-setup", Tlv8.write(Tlv8.SEQ, Tlv8.b(5), Tlv8.ENCRYPTED, enc));
        byte[] dec = Crypto.aeadDecrypt(key, "PS-Msg06".getBytes(StandardCharsets.US_ASCII), null, m6.get(Tlv8.ENCRYPTED));
        if (dec == null) throw new IOException("M6 konnte nicht entschlüsselt werden");
        Map<Integer, byte[]> t = Tlv8.read(dec);
        Credentials c = new Credentials();
        c.atvId = t.get(Tlv8.IDENTIFIER); c.atvLtpk = t.get(Tlv8.PUBLIC_KEY); c.ourSeed = seed; c.clientId = pairingId;
        if (c.atvId == null || c.atvLtpk == null) throw new IOException("M6 unvollständig");
        log.log("Gekoppelt! Apple-TV-ID " + new String(c.atvId, StandardCharsets.UTF_8));
        return c;
    }

    // ---------------- pair-verify ----------------
    public void verify(Credentials c) throws IOException {
        byte[] priv = Crypto.random(32), pub = Crypto.x25519Base(priv);
        Map<Integer, byte[]> m2 = tlvPost("/pair-verify", Tlv8.write(Tlv8.SEQ, Tlv8.b(1), Tlv8.PUBLIC_KEY, pub));
        byte[] atvPub = m2.get(Tlv8.PUBLIC_KEY);
        if (atvPub == null) throw new IOException("pair-verify M2 unvollständig");
        byte[] shared = Crypto.x25519(priv, atvPub);
        byte[] key = Crypto.hkdf("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared);
        byte[] dec = Crypto.aeadDecrypt(key, "PV-Msg02".getBytes(StandardCharsets.US_ASCII), null, m2.get(Tlv8.ENCRYPTED));
        if (dec == null) throw new IOException("PV-Msg02 konnte nicht entschlüsselt werden");
        Map<Integer, byte[]> t = Tlv8.read(dec);
        byte[] id = t.get(Tlv8.IDENTIFIER), sig = t.get(Tlv8.SIGNATURE);
        if (id == null || !Arrays.equals(id, c.atvId)) log.log("Warnung: Apple-TV-ID passt nicht zur Kopplung");
        else if (!Crypto.ed25519Verify(c.atvLtpk, Crypto.concat(atvPub, id, pub), sig)) log.log("Warnung: Signatur des Apple TV ungültig");
        byte[] mySig = Crypto.ed25519Sign(c.ourSeed, Crypto.concat(pub, c.clientId, atvPub));
        byte[] enc = Crypto.aeadEncrypt(key, "PV-Msg03".getBytes(StandardCharsets.US_ASCII), null,
            Tlv8.write(Tlv8.IDENTIFIER, c.clientId, Tlv8.SIGNATURE, mySig));
        tlvPost("/pair-verify", Tlv8.write(Tlv8.SEQ, Tlv8.b(3), Tlv8.ENCRYPTED, enc));
        verifyShared = shared;
        hap = new HapStream(rawIn, rawOut,
            Crypto.hkdf("Control-Salt", "Control-Write-Encryption-Key", shared),
            Crypto.hkdf("Control-Salt", "Control-Read-Encryption-Key", shared));
        log.log("Verschlüsselte Verbindung aktiv");
    }

    // ---------------- play URL ----------------
    private Map<String, String> plistHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/x-apple-binary-plist");
        return h;
    }

    private String rtspUri;
    private String streamId;            // remote-control stream (tvOS 18+)
    private final String cmdSessionId = UUID.randomUUID().toString().toUpperCase(Locale.US);
    private volatile String playbackState;   // loading / playing / paused / stopped (pushed by the Apple TV)
    private volatile String playbackError;
    private volatile Map<?, ?> lastInfo;
    private volatile int infoMessageId;
    private int messageId = 0;

    public String playbackState() { return playbackState; }
    private volatile double posSec = -1, durSec = -1, rate = 0; private volatile long posAt;
    private String itemUuid;
    /** Current position in seconds (extrapolated while playing), or -1 if unknown. */
    public double position() {
        if (posSec < 0) return -1;
        double p = posSec + ("playing".equals(playbackState) ? rate * (System.currentTimeMillis() - posAt) / 1000.0 : 0);
        return durSec > 0 ? Math.min(p, durSec) : p;
    }
    public double duration() { return durSec; }
    private void setPos(Object cm) { double v = cmSeconds(cm); if (v >= 0) { posSec = v; posAt = System.currentTimeMillis(); } }
    public static double cmSeconds(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (!(o instanceof Map)) return -1;
        Map<?, ?> m = (Map<?, ?>) o;
        if (!(m.get("value") instanceof Number) || !(m.get("timescale") instanceof Number)) return -1;
        if (m.get("flags") instanceof Number && (((Number) m.get("flags")).longValue() & 1) == 0) return -1;
        long ts = ((Number) m.get("timescale")).longValue();
        return ts > 0 ? ((Number) m.get("value")).doubleValue() / ts : -1;
    }
    private void absorbInfo(Map<?, ?> m) {
        if (m.containsKey("position")) setPos(m.get("position"));
        double d = cmSeconds(m.get("duration")); if (d > 0) durSec = d;
        if (m.get("rate") instanceof Number) rate = ((Number) m.get("rate")).doubleValue();
    }
    private static Map<String, Object> cmTime(double sec) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("value", Math.round(sec * 1000)); t.put("timescale", 1000); t.put("flags", 1); t.put("epoch", 0);
        return t;
    }
    public String playbackError() { return playbackError; }
    private volatile boolean lost;
    public boolean isLost() { return closed || lost; }

    /** SETUP (session) + event channel + feedback + RECORD. */
    private void setupBase() throws IOException {
        startTimingServer();
        Map<String, Object> setup = new LinkedHashMap<>();
        setup.put("deviceID", "AA:BB:CC:DD:EE:FF");
        setup.put("sessionUUID", sessionUuid);
        setup.put("timingPort", timing.getLocalPort());
        setup.put("timingProtocol", "NTP");
        setup.put("isMultiSelectAirPlay", true);
        setup.put("groupContainsGroupLeader", false);
        setup.put("macAddress", "AA:BB:CC:DD:EE:FF");
        setup.put("model", "iPhone14,3");
        setup.put("name", "ATV Sender");
        setup.put("osBuildVersion", "20F66");
        setup.put("osName", "iPhone OS");
        setup.put("osVersion", "16.5");
        setup.put("senderSupportsRelay", false);
        setup.put("sourceVersion", "690.7.1");
        setup.put("statsCollectionEnabled", false);
        rtspUri = "rtsp://" + localIp() + "/" + sessionId;
        Response r = request("SETUP", rtspUri, "RTSP/1.0", plistHeaders(), BPlist.write(setup));
        if (r.code != 200) throw new IOException("SETUP fehlgeschlagen: " + r.code + " " + r.status);
        Object resp = BPlist.read(r.body);
        log.log("SETUP Antwort: " + resp);
        if (resp instanceof Map && ((Map<?, ?>) resp).get("eventPort") instanceof Long) {
            int ep = (int) (long) (Long) ((Map<?, ?>) resp).get("eventPort");
            if (ep > 0) startEventChannel(ep);
        }
        request("POST", "/feedback", "RTSP/1.0", null, null);
        request("RECORD", rtspUri, "RTSP/1.0", null, null);
        startFeedback();
    }

    /** tvOS 18+ method: play queue over a remote-control stream (type 130) with POST /command. */
    public void playUrl(String url) throws IOException { playUrl(url, 0); }

    public void playUrl(String url, double startSec) throws IOException {
        setupBase();
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("type", 130);
        st.put("controlType", 1);
        st.put("channelID", UUID.randomUUID().toString().toUpperCase(Locale.US));
        st.put("clientUUID", UUID.randomUUID().toString().toUpperCase(Locale.US));
        st.put("clientTypeUUID", "A6B27562-B43A-4F2D-B75F-82391E250194");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("streams", java.util.Collections.singletonList(st));
        Response r = request("SETUP", rtspUri, "RTSP/1.0", plistHeaders(), BPlist.write(body));
        Object resp = BPlist.read(r.body);
        log.log("SETUP Steuer-Stream -> " + r.code + " " + resp);
        Object sid = null;
        if (resp instanceof Map) {
            Object streams = ((Map<?, ?>) resp).get("streams");
            if (streams instanceof List && !((List<?>) streams).isEmpty() && ((List<?>) streams).get(0) instanceof Map)
                sid = ((Map<?, ?>) ((List<?>) streams).get(0)).get("streamID");
        }
        if (r.code != 200 || sid == null) {
            log.log("Kein Steuer-Stream – nehme alte /play-Methode");
            playOld(url);
            return;
        }
        streamId = String.valueOf(sid);
        Map<String, Object> item = new LinkedHashMap<>();
        itemUuid = UUID.randomUUID().toString().toUpperCase(Locale.US);
        item.put("uuid", itemUuid);
        item.put("mediaType", "file");
        item.put("Content-Location", url);
        if (startSec > 0) item.put("Start-Position", cmTime(startSec));
        Map<String, Object> c1 = new LinkedHashMap<>();
        c1.put("type", "insertPlayQueueItem"); c1.put("item", item);
        command(c1);
        Map<String, Object> c2 = new LinkedHashMap<>();
        c2.put("type", "setProperty"); c2.put("property", "actionAtItemEnd"); c2.put("value", 1);
        command(c2);
        setRate(1.0);
        log.log("Wiedergabe in Warteschlange gestellt: " + url);
    }

    private Response command(Map<String, Object> data) throws IOException {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("data", BPlist.write(data));
        Map<String, Object> outer = new LinkedHashMap<>();
        outer.put("params", params);
        Map<String, String> h = plistHeaders();
        h.put("X-Apple-ProtocolVersion", "1");
        h.put("X-Apple-Session-ID", cmdSessionId);
        h.put("X-Apple-StreamID", streamId);
        Response r = request("POST", "/command", "HTTP/1.1", h, BPlist.write(outer));
        if (r.code >= 400) throw new IOException("Befehl " + data.get("type") + " abgelehnt: " + r.code + " " + bodyText(r));
        return r;
    }

    /** Old flow (tvOS < 18): POST /play + /rate. */
    private void playOld(String url) throws IOException {
        Map<String, Object> play = new LinkedHashMap<>();
        play.put("Content-Location", url);
        play.put("Start-Position-Seconds", 0.0);
        play.put("uuid", UUID.randomUUID().toString());
        play.put("streamType", 1);
        play.put("mediaType", "file");
        play.put("mightSupportStorePastisKeyRequests", true);
        play.put("playbackRestrictions", 0);
        play.put("volume", 1.0);
        play.put("SenderMACAddress", "AA:BB:CC:DD:EE:FF");
        play.put("model", "iPhone14,3");
        play.put("clientBundleID", "de.atvsender");
        play.put("rate", 1.0);
        Map<String, String> ph = plistHeaders();
        ph.put("X-Apple-ProtocolVersion", "1");
        ph.put("X-Apple-Stream-ID", "1");
        ph.put("X-Apple-Session-ID", sessionUuid.toLowerCase(Locale.US));
        Response r = request("POST", "/play", "HTTP/1.1", ph, BPlist.write(play));
        if (r.code >= 400) throw new IOException("/play abgelehnt: " + r.code + " " + r.status + " " + bodyText(r));
        setProp("actionAtItemEnd", 0);
        request("POST", "/rate?value=1.000000", "RTSP/1.0", null, null);
        log.log("Wiedergabe (alte Methode) gestartet: " + url);
    }

    /** Fallback without any session setup. */
    public void playUrlLegacy(String url) throws IOException {
        Map<String, Object> play = new LinkedHashMap<>();
        play.put("Content-Location", url);
        play.put("Start-Position", 0.0);
        play.put("X-Apple-Session-ID", UUID.randomUUID().toString());
        Map<String, String> ph = plistHeaders();
        ph.put("X-Apple-ProtocolVersion", "1");
        ph.put("X-Apple-Stream-ID", "1");
        Response r = request("POST", "/play", "HTTP/1.1", ph, BPlist.write(play));
        if (r.code >= 400) throw new IOException("/play (alt) abgelehnt: " + r.code + " " + r.status + " " + bodyText(r));
        log.log("Wiedergabe (älteste Methode) gestartet: " + url);
    }

    private void setProp(String name, Object value) throws IOException {
        Map<String, Object> b = new LinkedHashMap<>(); b.put("value", value);
        request("PUT", "/setProperty?" + name, "RTSP/1.0", plistHeaders(), BPlist.write(b));
    }

    public void setRate(double rate) throws IOException {
        if (streamId != null) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("type", "setRate"); c.put("rate", rate);
            command(c);
        } else request("POST", String.format(Locale.US, "/rate?value=%.6f", rate), "RTSP/1.0", null, null);
    }

    /** Asks the Apple TV to jump to a position (may be ignored by some tvOS versions). */
    public void seek(double sec) throws IOException {
        if (streamId == null) {
            request("POST", String.format(Locale.US, "/scrub?position=%.3f", sec), "HTTP/1.1", null, null);
            return;
        }
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("type", "seek"); c.put("time", cmTime(sec));
        Map<String, Object> it = new LinkedHashMap<>(); it.put("uuid", itemUuid); c.put("item", it);
        command(c);
    }

    /** Sets the Apple TV's AirPlay volume (0-100 %). Returns the HTTP status, -1 if no session. */
    public int setVolume(int pct) throws IOException {
        if (rtspUri == null) return -1;
        double db = pct <= 0 ? -144.0 : -30.0 + 30.0 * Math.min(100, pct) / 100.0;
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "text/parameters");
        Response r = request("SET_PARAMETER", rtspUri, "RTSP/1.0", h,
            String.format(Locale.US, "volume: %.6f\r\n", db).getBytes(StandardCharsets.UTF_8));
        return r.code;
    }

    public void stopPlayback() throws IOException {
        if (streamId != null) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("type", "stop");
            command(c);
        }
    }

    /** Requests playback info; on tvOS 18+ the answer arrives on the event channel. */
    public Object playbackInfo() throws IOException {
        if (streamId == null) {
            Response r = request("GET", "/playback-info", "HTTP/1.1", null, null);
            return BPlist.read(r.body);
        }
        int id = ++messageId;
        infoMessageId = id; lastInfo = null;
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("type", "playbackInfo"); c.put("kind", "request"); c.put("messageID", id);
        command(c);
        for (int i = 0; i < 25 && lastInfo == null; i++) { try { Thread.sleep(100); } catch (InterruptedException e) { break; } }
        return lastInfo;
    }

    private void handleEvent(Object msg) {
        if (!(msg instanceof Map)) return;
        Object params = ((Map<?, ?>) msg).get("params");
        Object data = params instanceof Map ? ((Map<?, ?>) params).get("data") : null;
        if (!(data instanceof byte[])) {
            Object type = ((Map<?, ?>) msg).get("type");
            log.log("Apple TV Meldung: " + type);
            return;
        }
        Object ev = BPlist.read((byte[]) data);
        if (!(ev instanceof Map)) return;
        Map<?, ?> e = (Map<?, ?>) ev;
        if ("response".equals(e.get("kind"))) {
            Object mid = e.get("messageID");
            if (mid instanceof Long && (Long) mid == infoMessageId) {
                Object info = e.get("info");
                lastInfo = info instanceof Map ? (Map<?, ?>) info : new LinkedHashMap<String, Object>();
                absorbInfo(lastInfo);
            }
            return;
        }
        if ("error".equals(e.get("type"))) {
            playbackError = String.valueOf(e.get("error"));
            log.log("Apple TV Fehler: " + playbackError);
        } else if ("playbackState".equals(e.get("type"))) {
            absorbInfo(e);
            if (!"playing".equals(e.get("name"))) { posSec = position(); posAt = System.currentTimeMillis(); }
            playbackState = String.valueOf(e.get("name"));
            log.log("Apple TV Zustand: " + playbackState);
        } else {
            if ("timeJumped".equals(e.get("name"))) setPos(e.get("position"));
            log.log("Apple TV Ereignis: " + e.get("name") + (e.containsKey("value") ? "=" + e.get("value") : ""));
        }
    }

    private static String bodyText(Response r) {
        Object o = BPlist.read(r.body);
        if (o != null) return o.toString();
        return new String(r.body, StandardCharsets.UTF_8);
    }

    private void startFeedback() {
        feedbackThread = new Thread(new Runnable() { public void run() {
            while (!closed) {
                try { Thread.sleep(2000); request("POST", "/feedback", "RTSP/1.0", null, null); }
                catch (Exception e) { if (!closed) { log.log("Verbindung zum Apple TV unterbrochen: " + e.getMessage()); lost = true; } return; }
            }
        } }, "feedback");
        feedbackThread.setDaemon(true); feedbackThread.start();
    }

    private void startTimingServer() throws IOException {
        timing = new DatagramSocket(0);
        Thread t = new Thread(new Runnable() { public void run() {
            byte[] buf = new byte[128];
            while (!closed) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    timing.receive(p);
                    if (p.getLength() < 32) continue;
                    if (timingCount++ < 2) log.log("Zeit-Sync-Anfrage vom Apple TV erhalten (" + p.getAddress().getHostAddress() + ")");
                    byte[] o = new byte[32];
                    o[0] = buf[0]; o[1] = (byte) 0xd3; o[2] = 0; o[3] = 7;
                    System.arraycopy(buf, 24, o, 8, 8); // reference = their send time
                    long now = ntpNow();
                    for (int i = 0; i < 8; i++) { o[16 + i] = (byte) (now >>> (56 - 8 * i)); o[24 + i] = o[16 + i]; }
                    timing.send(new DatagramPacket(o, 32, p.getSocketAddress()));
                } catch (IOException e) { return; }
            }
        } }, "timing");
        t.setDaemon(true); t.start();
    }

    static long ntpNow() {
        long ms = System.currentTimeMillis();
        long sec = ms / 1000 + 0x83AA7E80L; long frac = ((ms % 1000) << 32) / 1000;
        return (sec << 32) | frac;
    }

    private void startEventChannel(final int ep) {
        Thread t = new Thread(new Runnable() { public void run() {
            try {
                for (int i = 0; i < 5 && eventSock == null; i++) {
                    try { Socket s = new Socket(); s.connect(new InetSocketAddress(host, ep), 3000); eventSock = s; }
                    catch (IOException e) { Thread.sleep(1000); }
                }
                if (eventSock == null) { log.log("Event-Kanal: keine Verbindung"); return; }
                log.log("Event-Kanal verbunden (Port " + ep + ")");
                HapStream es = new HapStream(eventSock.getInputStream(), eventSock.getOutputStream(),
                    Crypto.hkdf("Events-Salt", "Events-Read-Encryption-Key", verifyShared),
                    Crypto.hkdf("Events-Salt", "Events-Write-Encryption-Key", verifyShared));
                while (!closed) {
                    String first = readLine(es.in);
                    if (first.isEmpty()) continue;
                    Map<String, String> h = new LinkedHashMap<>(); String line; int len = 0;
                    while (!(line = readLine(es.in)).isEmpty()) {
                        int i = line.indexOf(':');
                        if (i > 0) h.put(line.substring(0, i).trim().toLowerCase(Locale.US), line.substring(i + 1).trim());
                    }
                    if (h.containsKey("content-length")) len = Integer.parseInt(h.get("content-length"));
                    byte[] body = new byte[len]; int off = 0;
                    while (off < len) { int k = es.in.read(body, off, len - off); if (k < 0) break; off += k; }
                    if (len > 0) handleEvent(BPlist.read(body));
                    String proto = first.substring(first.lastIndexOf(' ') + 1);
                    StringBuilder resp = new StringBuilder(proto + " 200 OK\r\nContent-Length: 0\r\nAudio-Latency: 0\r\n");
                    if (h.containsKey("cseq")) resp.append("CSeq: ").append(h.get("cseq")).append("\r\n");
                    if (h.containsKey("server")) resp.append("Server: ").append(h.get("server")).append("\r\n");
                    resp.append("\r\n");
                    es.write(resp.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) { if (!closed) log.log("Event-Kanal beendet: " + e.getMessage()); }
        } }, "events");
        t.setDaemon(true); t.start();
    }

    public void stop() {
        if (closed) return;
        try { if (hap != null && streamId != null) stopPlayback(); else if (hap != null) request("POST", "/stop", "HTTP/1.1", null, null); } catch (Exception ignored) { }
        close();
    }

    public void close() {
        closed = true;
        try { if (sock != null) sock.close(); } catch (IOException ignored) { }
        try { if (eventSock != null) eventSock.close(); } catch (IOException ignored) { }
        if (timing != null) timing.close();
    }

    // ---------------- HAP framed encryption ----------------
    static final class HapStream {
        final InputStream in; private final OutputStream out;
        private final byte[] outKey, inKey; private long outCtr, inCtr;
        HapStream(InputStream rawIn, OutputStream rawOut, byte[] outKey, byte[] inKey) {
            this.out = rawOut; this.outKey = outKey; this.inKey = inKey;
            this.in = new InputStream() {
                byte[] buf = new byte[0]; int pos = 0;
                private boolean fill() throws IOException {
                    byte[] lenb = readFully(rawIn, 2);
                    if (lenb == null) return false;
                    int n = (lenb[0] & 0xff) | (lenb[1] & 0xff) << 8;
                    byte[] ct = readFully(rawIn, n + 16);
                    if (ct == null) return false;
                    byte[] pt;
                    synchronized (HapStream.this) { pt = Crypto.aeadDecrypt(HapStream.this.inKey, Crypto.counterNonce(inCtr++), lenb, ct); }
                    if (pt == null) throw new IOException("Entschlüsselung fehlgeschlagen");
                    buf = pt; pos = 0; return true;
                }
                @Override public int read() throws IOException {
                    while (pos >= buf.length) if (!fill()) return -1;
                    return buf[pos++] & 0xff;
                }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    while (pos >= buf.length) if (!fill()) return -1;
                    int n = Math.min(len, buf.length - pos);
                    System.arraycopy(buf, pos, b, off, n); pos += n; return n;
                }
            };
        }
        synchronized void write(byte[] data) throws IOException {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            for (int p = 0; p < data.length; p += 1024) {
                int n = Math.min(1024, data.length - p);
                byte[] lenb = {(byte) n, (byte) (n >> 8)};
                o.write(lenb);
                o.write(Crypto.aeadEncrypt(outKey, Crypto.counterNonce(outCtr++), lenb, Arrays.copyOfRange(data, p, p + n)));
            }
            out.write(o.toByteArray()); out.flush();
        }
    }

    static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] b = new byte[n]; int off = 0;
        while (off < n) { int k = in.read(b, off, n - off); if (k < 0) return null; off += k; }
        return b;
    }

    // ---------------- helpers ----------------
    public static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format(Locale.US, "%02x", x)); return s.toString();
    }
    public static byte[] unhex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }
    static List<String> list(String... s) { return new ArrayList<>(Arrays.asList(s)); }
}
