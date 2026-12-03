package de.atvsender;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Serves one local file (content:// URI) over HTTP with Range support, so the Apple TV can stream and seek. */
public class MediaServer {
    private final ContentResolver cr;
    private volatile Uri uri;
    private volatile String type;
    private volatile long size;
    private ServerSocket server;
    private volatile boolean running;
    private int requests;
    public volatile int connections, fileRequests;
    private final String externalIp = null;

    public MediaServer(ContentResolver cr, Uri uri) throws IOException { this(cr, uri, null); }

    public MediaServer(ContentResolver cr, Uri uri, String forcedType) throws IOException {
        this.cr = cr; this.uri = uri;
        String t = forcedType != null ? forcedType : cr.getType(uri);
        this.type = t != null ? t : "video/mp4";
        ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "r");
        if (pfd == null) throw new IOException("Datei kann nicht geöffnet werden");
        this.size = pfd.getStatSize();
        pfd.close();
        if (size <= 0) throw new IOException("Dateigröße unbekannt");
    }

    /** Serves a different file from now on (e.g. re-processed audio). */
    public void swap(Uri u, String t) throws IOException {
        ParcelFileDescriptor pfd = cr.openFileDescriptor(u, "r");
        if (pfd == null) throw new IOException("Datei kann nicht geöffnet werden");
        long sz = pfd.getStatSize(); pfd.close();
        uri = u; type = t; size = sz;
    }

    public String type() { return type; }
    public long size() { return size; }

    public int start(int port) throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        try { server.bind(new InetSocketAddress(port)); } catch (IOException e) { server.bind(new InetSocketAddress(0)); }
        running = true;
        Thread t = new Thread(new Runnable() { public void run() {
            while (running) {
                try {
                    final Socket s = server.accept();
                    String from = s.getInetAddress().getHostAddress();
                    if (connections++ < 5 && !s.getInetAddress().isLoopbackAddress()) LogBus.log("Eingehende Verbindung von " + from);
                    Thread c = new Thread(new Runnable() { public void run() { serve(s); } }, "media-conn");
                    c.setDaemon(true); c.start();
                } catch (IOException e) { return; }
            }
        } }, "media-http");
        t.setDaemon(true); t.start();
        return server.getLocalPort();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder(); int c;
        while ((c = in.read()) != -1) { if (c == '\n') return b.toString(); if (c != '\r') b.append((char) c); }
        return b.length() == 0 ? null : b.toString();
    }

    private void serve(Socket s) {
        try {
            s.setSoTimeout(60000);
            InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream();
            while (running) {
                String req = line(in);
                if (req == null) break;
                if (req.isEmpty()) continue;
                String range = null, l;
                while ((l = line(in)) != null && !l.isEmpty()) {
                    if (l.toLowerCase(Locale.US).startsWith("range:")) range = l.substring(6).trim();
                }
                boolean head = req.startsWith("HEAD");
                long start = 0, end = size - 1; boolean partial = false;
                if (range != null && range.startsWith("bytes=")) {
                    String r = range.substring(6); int comma = r.indexOf(','); if (comma > 0) r = r.substring(0, comma);
                    int dash = r.indexOf('-');
                    try {
                        if (dash == 0) { start = Math.max(0, size - Long.parseLong(r.substring(1))); }
                        else {
                            start = Long.parseLong(r.substring(0, dash));
                            if (dash < r.length() - 1) end = Math.min(size - 1, Long.parseLong(r.substring(dash + 1)));
                        }
                        partial = true;
                    } catch (NumberFormatException ignored) { }
                }
                String ua = null;
                if (!req.contains("/selftest")) fileRequests++;
                if (requests++ < 5 && !req.contains("/selftest")) LogBus.log("Apple TV lädt Datei" + (partial ? " (Bytes " + start + "–" + end + ")" : ""));
                if (start >= size || start > end) {
                    out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + size + "\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush(); continue;
                }
                long len = end - start + 1;
                StringBuilder h = new StringBuilder();
                h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
                h.append("Content-Type: ").append(type).append("\r\n");
                h.append("Accept-Ranges: bytes\r\nContent-Length: ").append(len).append("\r\n");
                if (partial) h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n");
                h.append("Connection: keep-alive\r\n\r\n");
                out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
                if (!head) sendRange(out, start, len);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally { try { s.close(); } catch (IOException ignored) { } }
    }

    private void sendRange(OutputStream out, long start, long len) throws IOException {
        ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "r");
        if (pfd == null) throw new IOException("Datei weg");
        FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
        try {
            FileChannel ch = fis.getChannel();
            ch.position(start);
            byte[] buf = new byte[256 * 1024];
            long left = len;
            while (left > 0) {
                int n = fis.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n); left -= n;
            }
        } finally { fis.close(); pfd.close(); }
    }
}
