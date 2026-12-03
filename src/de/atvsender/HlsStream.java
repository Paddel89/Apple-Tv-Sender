package de.atvsender;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Locale;

/** Live HLS: muxes H.264 (Annex B) + AAC (ADTS) into MPEG-TS segments and serves them over HTTP. */
public class HlsStream {
    public interface Log { void log(String s); }

    private static final int PID_PMT = 0x1000, PID_VIDEO = 0x100, PID_AUDIO = 0x101;
    private static final int KEEP = 8;           // segments kept in memory
    private static final int LIST = 3;           // segments listed in the playlist (fewer = closer to live)
    /** Unique per session so the Apple TV never asks for segments of an earlier session. */
    public final String token = Long.toHexString(System.currentTimeMillis() & 0xffffffffL);
    private static final double MIN_SEG = 0.9;   // seconds before cutting at next keyframe

    private final boolean hasAudio;
    private final Log log;
    private final int[] cc = new int[0x2000];
    private ByteArrayOutputStream cur;
    private long curStartPts = -1, lastVideoPts = -1;
    private int seq = 0;
    private final ArrayDeque<Segment> segs = new ArrayDeque<>();
    private ServerSocket server;
    private volatile boolean running;
    private int requests;

    private static final class Segment { int n; double dur; byte[] data; }

    public HlsStream(boolean hasAudio, Log log) { this.hasAudio = hasAudio; this.log = log; }

    // ---------------- HTTP ----------------
    public int start(int port) throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        running = true;
        Thread t = new Thread(new Runnable() { public void run() { acceptLoop(); } }, "hls-http");
        t.setDaemon(true); t.start();
        return server.getLocalPort();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = server.accept();
                Thread t = new Thread(new Runnable() { public void run() { serve(s); } }, "hls-conn");
                t.setDaemon(true); t.start();
            } catch (IOException e) { return; }
        }
    }

    private void serve(Socket s) {
        try {
            s.setSoTimeout(20000);
            InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream();
            while (running) {
                String req = line(in);
                if (req == null) break;
                if (req.isEmpty()) continue;
                String l; while ((l = line(in)) != null && !l.isEmpty()) { /* ignore headers */ }
                String[] p = req.split(" ");
                String path = p.length > 1 ? p[1] : "/";
                int q = path.indexOf('?'); if (q >= 0) path = path.substring(0, q);
                byte[] body = null; String type = "text/plain";
                if (path.equals("/live-" + token + ".m3u8")) {
                    body = waitPlaylist(); type = "application/vnd.apple.mpegurl";
                } else if (path.startsWith("/s" + token + "-") && path.endsWith(".ts")) {
                    try { body = segment(Integer.parseInt(path.substring(token.length() + 3, path.length() - 3))); } catch (NumberFormatException ignored) { }
                    type = "video/mp2t";
                }
                if (requests++ < 6 || requests % 50 == 0) log.log("Apple TV lädt " + path + (body == null ? " (nicht gefunden)" : ""));
                boolean head = req.startsWith("HEAD");
                String status = body == null ? "404 Not Found" : "200 OK";
                if (body == null) body = new byte[0];
                String h = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                    + "\r\nCache-Control: no-cache\r\nConnection: keep-alive\r\n\r\n";
                out.write(h.getBytes(StandardCharsets.US_ASCII));
                if (!head) out.write(body);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally { try { s.close(); } catch (IOException ignored) { } }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder(); int c;
        while ((c = in.read()) != -1) { if (c == '\n') return b.toString(); if (c != '\r') b.append((char) c); }
        return b.length() == 0 ? null : b.toString();
    }

    private byte[] waitPlaylist() {
        long until = System.currentTimeMillis() + 8000;
        synchronized (this) {
            while (segs.size() < 2 && System.currentTimeMillis() < until) {
                try { wait(500); } catch (InterruptedException e) { break; }
            }
            return playlist().getBytes(StandardCharsets.US_ASCII);
        }
    }

    private int targetDur = 1;   // only ever grows, as HLS requires

    public synchronized String playlist() {
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + targetDur + "\n#EXT-X-START:TIME-OFFSET=-1.5\n");
        Segment[] all = segs.toArray(new Segment[0]);
        int from = Math.max(0, all.length - LIST);
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(all.length == 0 ? 0 : all[from].n).append('\n');
        for (int i = from; i < all.length; i++)
            sb.append(String.format(Locale.US, "#EXTINF:%.3f,\ns%s-%d.ts\n", all[i].dur, token, all[i].n));
        return sb.toString();
    }

    private synchronized byte[] segment(int n) { for (Segment s : segs) if (s.n == n) return s.data; return null; }

    public synchronized int segmentCount() { return seq; }

    public String playlistPath() { return "/live-" + token + ".m3u8"; }

    // ---------------- muxing ----------------
    /** pts in 90 kHz units. data = one access unit in Annex B format (incl. SPS/PPS for keyframes). */
    public synchronized void writeVideo(byte[] data, long pts, boolean key) {
        if (cur == null) { if (!key) return; openSegment(pts); }
        else if (key && (pts - curStartPts) / 90000.0 >= MIN_SEG) { closeSegment(pts); openSegment(pts); }
        lastVideoPts = pts;
        byte[] aud = {0, 0, 0, 1, 9, (byte) 0xF0};
        writePes(PID_VIDEO, 0xE0, Crypto.concat(aud, data), pts, key, true);
    }

    /** One ADTS frame. */
    public synchronized void writeAudio(byte[] adts, long pts) {
        if (cur == null || !hasAudio) return;
        writePes(PID_AUDIO, 0xC0, adts, pts, false, false);
    }

    private void openSegment(long pts) {
        cur = new ByteArrayOutputStream(512 * 1024);
        curStartPts = pts;
        writePsi(0, pat());
        writePsi(PID_PMT, pmt());
    }

    private void closeSegment(long endPts) {
        Segment s = new Segment();
        s.n = seq++; s.dur = Math.max(0.1, (endPts - curStartPts) / 90000.0); s.data = cur.toByteArray();
        segs.addLast(s);
        targetDur = Math.max(targetDur, (int) Math.round(s.dur));
        while (segs.size() > KEEP) segs.removeFirst();
        if (s.n < 3 || s.n % 30 == 0) log.log(String.format(Locale.US, "Segment %d fertig (%.2fs, %d KB)", s.n, s.dur, s.data.length / 1024));
        notifyAll();
    }

    private byte[] pat() {
        return section(0x00, 1, new byte[]{0, 1, (byte) (0xE0 | (PID_PMT >> 8)), (byte) PID_PMT});
    }

    private byte[] pmt() {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0xE0 | (PID_VIDEO >> 8)); b.write(PID_VIDEO & 0xff); // PCR PID
        b.write(0xF0); b.write(0);
        b.write(0x1B); b.write(0xE0 | (PID_VIDEO >> 8)); b.write(PID_VIDEO & 0xff); b.write(0xF0); b.write(0);
        if (hasAudio) { b.write(0x0F); b.write(0xE0 | (PID_AUDIO >> 8)); b.write(PID_AUDIO & 0xff); b.write(0xF0); b.write(0); }
        return section(0x02, 1, b.toByteArray());
    }

    private static byte[] section(int tableId, int ext, byte[] payload) {
        int len = 5 + payload.length + 4;
        byte[] s = new byte[3 + len];
        s[0] = (byte) tableId; s[1] = (byte) (0xB0 | (len >> 8)); s[2] = (byte) len;
        s[3] = (byte) (ext >> 8); s[4] = (byte) ext; s[5] = (byte) 0xC1; s[6] = 0; s[7] = 0;
        System.arraycopy(payload, 0, s, 8, payload.length);
        int crc = crc32(s, s.length - 4);
        s[s.length - 4] = (byte) (crc >> 24); s[s.length - 3] = (byte) (crc >> 16); s[s.length - 2] = (byte) (crc >> 8); s[s.length - 1] = (byte) crc;
        return s;
    }

    private static int crc32(byte[] d, int n) {
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < n; i++) {
            crc ^= (d[i] & 0xff) << 24;
            for (int k = 0; k < 8; k++) crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
        }
        return crc;
    }

    private void writePsi(int pid, byte[] sec) {
        byte[] p = new byte[188];
        java.util.Arrays.fill(p, (byte) 0xFF);
        p[0] = 0x47; p[1] = (byte) (0x40 | (pid >> 8)); p[2] = (byte) pid; p[3] = (byte) (0x10 | (cc[pid]++ & 0xF));
        p[4] = 0; // pointer field
        System.arraycopy(sec, 0, p, 5, sec.length);
        cur.write(p, 0, 188);
    }

    private void writePes(int pid, int streamId, byte[] es, long pts, boolean key, boolean pcr) {
        byte[] hdr = new byte[14];
        hdr[0] = 0; hdr[1] = 0; hdr[2] = 1; hdr[3] = (byte) streamId;
        int pesLen = es.length + 8;
        if (pesLen > 0xFFFF || streamId == 0xE0) pesLen = 0;
        hdr[4] = (byte) (pesLen >> 8); hdr[5] = (byte) pesLen;
        hdr[6] = (byte) 0x80; hdr[7] = (byte) 0x80; hdr[8] = 5;
        hdr[9] = (byte) (0x21 | ((pts >> 29) & 0x0E)); hdr[10] = (byte) (pts >> 22);
        hdr[11] = (byte) (0x01 | ((pts >> 14) & 0xFE)); hdr[12] = (byte) (pts >> 7); hdr[13] = (byte) (0x01 | ((pts << 1) & 0xFE));
        byte[] pes = Crypto.concat(hdr, es);
        int pos = 0; boolean first = true;
        byte[] pkt = new byte[188];
        while (pos < pes.length) {
            byte[] af = null; // adaptation field body (without its length byte)
            if (first && pcr) {
                long base = Math.max(0, pts - 9000); // PCR a little before PTS
                af = new byte[]{(byte) ((key ? 0x40 : 0) | 0x10), (byte) (base >> 25), (byte) (base >> 17), (byte) (base >> 9),
                    (byte) (base >> 1), (byte) (((base & 1) << 7) | 0x7E), 0};
            } else if (first && key) af = new byte[]{(byte) 0x40};
            int afTotal = af == null ? 0 : 1 + af.length;
            int remain = pes.length - pos;
            if (remain < 184 - afTotal) {
                int need = 184 - remain; // bytes for adaptation field incl. length byte
                byte[] nb = new byte[need - 1];
                if (nb.length > 0) {
                    java.util.Arrays.fill(nb, (byte) 0xFF);
                    if (af != null && af.length > 0) System.arraycopy(af, 0, nb, 0, af.length); else nb[0] = 0;
                }
                af = nb; afTotal = need;
            }
            pkt[0] = 0x47;
            pkt[1] = (byte) ((first ? 0x40 : 0) | (pid >> 8)); pkt[2] = (byte) pid;
            pkt[3] = (byte) ((af != null ? 0x30 : 0x10) | (cc[pid]++ & 0xF));
            int o = 4;
            if (af != null) { pkt[o++] = (byte) af.length; System.arraycopy(af, 0, pkt, o, af.length); o += af.length; }
            int n = 188 - o;
            System.arraycopy(pes, pos, pkt, o, n);
            pos += n; first = false;
            cur.write(pkt, 0, 188);
        }
    }

    // ---------------- helpers for encoders ----------------
    /** 7-byte ADTS header for AAC-LC. */
    public static byte[] adts(int frameLen, int sampleRateIndex, int channels) {
        int len = frameLen + 7;
        return new byte[]{(byte) 0xFF, (byte) 0xF1, (byte) ((1 << 6) | (sampleRateIndex << 2) | (channels >> 2)),
            (byte) (((channels & 3) << 6) | (len >> 11)), (byte) ((len >> 3) & 0xFF), (byte) (((len & 7) << 5) | 0x1F), (byte) 0xFC};
    }
}
