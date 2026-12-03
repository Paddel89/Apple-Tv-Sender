package de.atvsender;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.Surface;
import android.view.WindowManager;
import java.nio.ByteBuffer;
import java.util.Map;

/** Foreground service: captures screen + audio, serves them as HLS and tells the Apple TV to play it. */
public class CastService extends Service {
    public static final String EXTRA_CODE = "code", EXTRA_DATA = "data", EXTRA_HOST = "host", EXTRA_CRED = "cred",
        EXTRA_AUDIO = "audio", EXTRA_QUALITY = "quality", EXTRA_MODE = "mode", EXTRA_URI = "uri", EXTRA_NAME = "name";
    public static volatile boolean running;
    public static volatile CastService instance;
    private MediaServer media;
    private volatile int session;
    private static final int HLS_PORT = 7100;

    private MediaProjection projection;
    private VirtualDisplay display;
    private volatile int contentW, contentH, vdW, vdH, vdDpi, shownW;

    /** Shrinks the virtual display to the shared content so a small window (mini player) fills the TV picture. */
    private synchronized void fitDisplay() {
        VirtualDisplay d = display;
        int cw = contentW, ch = contentH;
        if (d == null || cw <= 0 || ch <= 0 || vdW <= 0) return;
        int bw = Math.max(cw, (ch * 16 + 8) / 9);
        int nw, nh;
        if (bw >= vdW) { nw = vdW; nh = vdH; }
        else { nw = Math.max(160, bw / 2 * 2); nh = Math.max(90, (nw * 9 / 16) / 2 * 2); }
        if (nw == shownW) return;
        try {
            d.resize(nw, nh, vdDpi);
            LogBus.log(nw < vdW ? "Kleines Fenster erkannt (" + cw + "x" + ch + ") – Bild wird vergrößert" : "~Bildgröße wieder normal");
            shownW = nw;
        } catch (Exception e) { LogBus.log("~Größe anpassen: " + e.getMessage()); }
    }
    private MediaCodec videoEnc, audioEnc;
    private AudioRecord rec;
    private HlsStream hls;
    private AirPlayClient client;
    private volatile boolean active;
    private long baseUs;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifiLock;
    private volatile int boostLevel = 5;
    private volatile boolean rebuildPending;
    private android.net.Uri scanUri; private double[] scanResult;

    /** Loudness slider: 0 = original, 1..8 = target loudness (stage 5 ≈ normal music loudness). */
    public int boostLevel() { return boostLevel; }

    /** Changes the loudness while a file plays: re-processes the audio and continues at the current position. */
    public void setBoostLevel(int level) {
        if (level == boostLevel) return;
        boostLevel = level;
        if (!fileMode || client == null) return;
        double pos = position();
        rebuildPending = true;
        LogBus.status(level == 0 ? "Ton: Original …" : "Ton: Stufe " + level + " – wird neu berechnet …");
        restartAt = Math.max(0, pos - 1);
    }

    /** Applies the loudness level to the file's audio; returns null to play the original. */
    private Booster.Result processAudio(android.net.Uri uri, final int my) {
        int level = boostLevel;
        if (level <= 0) return null;
        long t0 = System.currentTimeMillis();
        Booster.Progress prog = new Booster.Progress() {
            public void update(int pct) { if (pct % 25 == 0) LogBus.status("Ton wird berechnet … " + pct + " %"); }
            public boolean cancelled() { return !active || my != session; }
        };
        try {
            if (scanResult == null || !uri.equals(scanUri)) {
                LogBus.status("Messe Lautstärke …");
                scanResult = Booster.scan(this, uri, prog); scanUri = uri;
            }
            if (scanResult == null) { LogBus.log("Datei hat keine Tonspur"); return null; }
            double peak = scanResult[0], loud = scanResult[1];
            double target = Math.pow(10, (-27 + 3 * level) / 20.0);   // stage 5 = -12 dBFS RMS
            float gain = (float) Math.max(0.05, Math.min(200.0, target / Math.max(loud, 0.0003)));
            LogBus.log("Ton-Stufe " + level + ": Original laut " + Math.round(loud * 100) + " % (Spitze " + Math.round(peak * 100)
                + " %) → Verstärkung " + String.format(java.util.Locale.GERMANY, "%.1f", gain) + "×");
            if (Math.abs(gain - 1) < 0.1) return null;
            Booster.Result r = Booster.boost(this, uri, gain, prog);
            if (r != null) {
                double[] after = Booster.scan(this, android.net.Uri.fromFile(r.file), null);
                if (after != null) LogBus.log("Nachgemessen: laut " + Math.round(after[1] * 100) + " % (vorher " + Math.round(loud * 100) + " %), Spitze "
                    + Math.round(after[0] * 100) + " % · " + (System.currentTimeMillis() - t0) / 1000 + " s");
            }
            return r;
        } catch (Exception e) {
            if (active && my == session) {
                LogBus.log("Ton bearbeiten nicht möglich (" + e.getMessage() + ") – spiele Original");
                LogBus.log("~" + android.util.Log.getStackTraceString(e));
            }
            return null;
        }
    }
    private int stallRetries;
    private volatile String castUrl;
    public static final String EXTRA_BOOST = "boost";
    private MediaSession msession;
    private VolumeProvider volProvider;
    private final Object volLock = new Object();
    private int volWanted = -1, volSent = -1;
    private boolean volWorker, volWarned;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "stop".equals(intent.getAction())) { stopAll(); stopSelf(); return START_NOT_STICKY; }
        instance = this;
        final int my = ++session;
        if ("file".equals(intent.getStringExtra(EXTRA_MODE))) {
            final android.net.Uri uri = intent.getParcelableExtra(EXTRA_URI);
            final String host = intent.getStringExtra(EXTRA_HOST), cred = intent.getStringExtra(EXTRA_CRED);
            final String name = intent.getStringExtra(EXTRA_NAME);
            boostLevel = intent.getIntExtra(EXTRA_BOOST, 5);
            startForegroundNow(false, name);
            running = true; active = true;
            new Thread(new Runnable() { public void run() { runFile(host, cred, uri, name, my); } }, "file").start();
            return START_NOT_STICKY;
        }
        startForegroundNow(true, null);
        final int code = intent.getIntExtra(EXTRA_CODE, 0);
        final Intent data = intent.getParcelableExtra(EXTRA_DATA);
        final String host = intent.getStringExtra(EXTRA_HOST);
        final String cred = intent.getStringExtra(EXTRA_CRED);
        final boolean wantAudio = intent.getBooleanExtra(EXTRA_AUDIO, true);
        final int quality = intent.getIntExtra(EXTRA_QUALITY, 1);
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        try {
            projection = mpm.getMediaProjection(code, data);
        } catch (Exception e) {
            LogBus.log("Bildschirmaufnahme nicht möglich: " + e);
            stopSelf(); return START_NOT_STICKY;
        }
        if (projection == null) { LogBus.status("Bildschirmaufnahme abgelehnt"); stopSelf(); return START_NOT_STICKY; }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { LogBus.log("Aufnahme vom System beendet"); stopAll(); stopSelf(); }
            // Android 14+: size of the shared app's window (e.g. shrinks when YouTube goes to the mini player).
            public void onCapturedContentResize(int cw, int ch) { contentW = cw; contentH = ch; fitDisplay(); }
        }, null);
        running = true; active = true;
        new Thread(new Runnable() { public void run() { runCast(host, cred, wantAudio, quality, my); } }, "cast").start();
        return START_NOT_STICKY;
    }

    // ---------------- volume (phone volume keys -> Apple TV) ----------------
    public int volume() { return getSharedPreferences("atv", MODE_PRIVATE).getInt("vol", 100); }

    public void adjustVolume(int steps) { setVolume(volume() + steps * 5); }

    /** Sends the volume to the Apple TV; rapid key presses are coalesced to one request. */
    public void setVolume(int pct) {
        pct = Math.max(0, Math.min(100, pct));
        getSharedPreferences("atv", MODE_PRIVATE).edit().putInt("vol", pct).apply();
        if (volProvider != null) volProvider.setCurrentVolume(pct);
        LogBus.status("Lautstärke Apple TV: " + pct + " %");
        synchronized (volLock) {
            volWanted = pct;
            if (volWorker) return;
            volWorker = true;
        }
        new Thread(new Runnable() { public void run() {
            while (true) {
                int v;
                synchronized (volLock) {
                    if (volWanted == volSent) { volWorker = false; return; }
                    v = volWanted;
                }
                AirPlayClient c = client;
                int code = -1;
                try { if (c != null) code = c.setVolume(v); } catch (Exception e) { LogBus.log("Lautstärke: " + e.getMessage()); }
                if (code != 200 && !volWarned) { volWarned = true; LogBus.log("Apple TV nimmt die Lautstärke nicht an (" + code + ") – bitte am Fernseher regeln"); }
                synchronized (volLock) { volSent = v; }
            }
        } }, "volume").start();
    }

    private void startMediaSession(String name) {
        try {
            msession = new MediaSession(this, "ATVSender");
            volProvider = new VolumeProvider(VolumeProvider.VOLUME_CONTROL_ABSOLUTE, 100, volume()) {
                @Override public void onSetVolumeTo(int v) { setVolume(v); }
                @Override public void onAdjustVolume(int dir) { if (dir != 0) adjustVolume(dir); }
            };
            msession.setPlaybackToRemote(volProvider);
            msession.setPlaybackState(new PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, 0, 1f).setActions(PlaybackState.ACTION_PLAY_PAUSE).build());
            msession.setActive(true);
        } catch (Exception e) { LogBus.log("~MediaSession: " + e); }
    }

    private void startForegroundNow(boolean screen, String name) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("cast", "Senden", NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, CastService.class).setAction("stop");
        PendingIntent pi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "cast")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Sende an Apple TV")
            .setContentText(screen ? "Bildschirm und Ton werden gesendet" : (name != null ? name : "Datei wird gesendet"))
            .setContentIntent(open)
            .addAction(new Notification.Action.Builder(null, "Stopp", pi).build())
            .setOngoing(true).build();
        startForeground(1, n, screen ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
    }

    private void runCast(String host, String cred, boolean wantAudio, int quality, int my) {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            // Android ends screen capture when the display turns off, so keep it on (dimmed) while mirroring.
            wake = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "ATVSender:cast"); wake.acquire();
            stallRetries = 0;
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ATVSender:wifi"); wifiLock.acquire();

            LogBus.status("Verbinde mit Apple TV " + host);
            client = new AirPlayClient(host, 7000, LogBus.CLIENT);
            client.connect();
            client.verify(AirPlayClient.Credentials.parse(cred));
            String myIp = client.localIp();

            baseUs = System.nanoTime() / 1000;
            boolean audioOk = wantAudio && setupAudio();
            hls = new HlsStream(audioOk, LogBus.HLS);
            int port;
            try { port = hls.start(HLS_PORT); } catch (Exception e) { port = hls.start(0); }
            setupVideo(quality);
            if (audioOk) startAudioThreads();
            LogBus.status("Stream läuft lokal, warte auf erste Segmente …");
            long until = System.currentTimeMillis() + 10000;
            while (hls.segmentCount() < 2 && System.currentTimeMillis() < until && active) Thread.sleep(200);
            if (hls.segmentCount() == 0) LogBus.log("Warnung: noch keine Videosegmente (Bildschirm bewegt sich nicht?)");
            AirPlayClient cl = client;
            if (!active || cl == null) { LogBus.status("Übertragung wurde beendet, bevor sie starten konnte"); return; }
            String url = "http://" + myIp + ":" + port + hls.playlistPath();
            castUrl = url;
            LogBus.log("Stream-Adresse: " + url);
            cl.playUrl(url);
            LogBus.status("Gesendet – Bild sollte in ein paar Sekunden erscheinen" + (audioOk ? "" : " (ohne Ton)"));
            monitor(false);
        } catch (Exception e) {
            LogBus.status("Fehler: " + e.getMessage());
            LogBus.log(android.util.Log.getStackTraceString(e));
        } finally {
            if (my == session) { stopAll(); stopSelf(); }
        }
    }

    private void runFile(String host, String cred, android.net.Uri uri, String name, int my) {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ATVSender:file"); wake.acquire();
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ATVSender:wifi"); wifiLock.acquire();
            Booster.Result br0 = processAudio(uri, my);
            media = br0 != null ? new MediaServer(getContentResolver(), android.net.Uri.fromFile(br0.file), br0.type)
                                : new MediaServer(getContentResolver(), uri);
            LogBus.log("Datei: " + name + " (" + media.type() + ", " + (media.size() / (1024 * 1024)) + " MB)");
            int port = media.start(HLS_PORT);
            fileMode = true; title = name;
            stallRetries = 0;
            double start = 0; boolean first = true;
            while (active) {
                String token = Long.toHexString(System.currentTimeMillis()); // new URL each pass: Apple TV must not reuse a cached copy
                LogBus.status(first ? "Verbinde mit Apple TV …" : "Springe zu " + fmtSec(start) + " …");
                AirPlayClient c = new AirPlayClient(host, 7000, LogBus.CLIENT);
                client = c;
                c.connect();
                c.verify(AirPlayClient.Credentials.parse(cred));
                String myIp = c.localIp();
                String ext = media.type().startsWith("audio") ? (media.type().contains("mpeg") ? ".mp3" : ".m4a") : (media.type().contains("quicktime") ? ".mov" : ".mp4");
                String url = "http://" + myIp + ":" + port + "/media-" + token + ext;
                if (first) { selfTest(myIp, port); LogBus.log("Datei-Adresse: " + url); }
                int before = media.fileRequests;
                c.playUrl(url, start);
                if (first && !waitForFetch(12, before)) {
                    LogBus.log("Apple TV hat die Datei nach 12 s noch nicht abgerufen (Zeit-Sync-Anfragen: " + c.timingRequests() + ").");
                    LogBus.status("Versuche alternative AirPlay-Methode …");
                    c.close();
                    c = new AirPlayClient(host, 7000, LogBus.CLIENT);
                    client = c;
                    c.connect();
                    c.verify(AirPlayClient.Credentials.parse(cred));
                    c.playUrlLegacy(url);
                    if (!waitForFetch(12, before)) LogBus.status("Apple TV ruft die Datei nicht ab – Protokoll an Claude schicken");
                }
                first = false;
                monitor(true);
                if (restartAt >= 0 && active) {
                    start = restartAt; restartAt = -1;
                    final AirPlayClient old = c;
                    try { old.stop(); } catch (Exception ignored) { }
                    if (rebuildPending) {
                        rebuildPending = false;
                        try {
                            Booster.Result r = processAudio(uri, my);
                            if (r != null) media.swap(android.net.Uri.fromFile(r.file), r.type);
                            else { String t = getContentResolver().getType(uri); media.swap(uri, t != null ? t : "video/mp4"); }
                        } catch (Exception e) { LogBus.log("Ton neu berechnen fehlgeschlagen: " + e.getMessage()); }
                        if (!active || my != session) break;
                    }
                    Thread.sleep(500);
                    continue;
                }
                break;
            }
            fileMode = false;
        } catch (Exception e) {
            LogBus.status("Fehler: " + e.getMessage());
            LogBus.log(android.util.Log.getStackTraceString(e));
        } finally {
            if (my == session) { stopAll(); stopSelf(); }
        }
    }

    /** Watches the Apple TV state until playback ends, fails or the user stops. */
    private void monitor(boolean endOnStop) throws InterruptedException {
        boolean started = false; long lastInfo = 0, t0 = System.currentTimeMillis();
        boolean kicked = false;
        while (active) {
            Thread.sleep(1000);
            if (restartAt >= 0) break;
            AirPlayClient c = client;
            if (c == null || c.isLost()) { LogBus.status("Verbindung zum Apple TV beendet"); break; }
            if (c.playbackError() != null) { LogBus.status("Apple TV kann es nicht abspielen: " + c.playbackError()); break; }
            String st = c.playbackState();
            if ("playing".equals(st) || (endOnStop && "paused".equals(st))) {
                if (!started) LogBus.status("Läuft auf dem Apple TV ✓");
                started = true;
            }
            if (endOnStop && started && "stopped".equals(st)) { LogBus.status("Wiedergabe beendet"); break; }
            if (endOnStop && !started && System.currentTimeMillis() - t0 > 10000 && stallRetries < 2) {
                stallRetries++;
                LogBus.status("Apple TV hängt beim Laden – versuche es nochmal …");
                restartAt = 0;
                break;
            }
            // Apple TV sometimes parks a fresh mirror stream in "paused": just tell it to play.
            if (!endOnStop && !started && "paused".equals(st) && !kicked && System.currentTimeMillis() - t0 > 2000) {
                kicked = true;
                LogBus.log("~Apple TV wartet auf Pause – starte Wiedergabe");
                try { c.setRate(1); } catch (Exception e) { LogBus.log("~Start: " + e.getMessage()); }
            }
            if (!endOnStop && !started && castUrl != null && System.currentTimeMillis() - t0 > 10000 && stallRetries < 2) {
                stallRetries++; t0 = System.currentTimeMillis();
                LogBus.status("Apple TV startet nicht – sende den Stream nochmal …");
                try { c.playUrl(castUrl + "?r=" + stallRetries); } catch (Exception e) { LogBus.log("Neu senden: " + e.getMessage()); }
            }
            if (System.currentTimeMillis() - lastInfo > (started ? 10000 : 3000)) {
                lastInfo = System.currentTimeMillis();
                try {
                    Object info = c.playbackInfo();
                    if (info instanceof Map) {
                        Map<?, ?> m = (Map<?, ?>) info;
                        LogBus.log("~Info: Zustand=" + m.get("playbackState") + " bereit=" + m.get("readyToPlay")
                            + " Position=" + fmtTime(m.get("position")) + " / " + fmtTime(m.get("duration")));
                    }
                } catch (Exception e) { LogBus.log("Info-Abfrage: " + e.getMessage()); }
            }
        }
    }

    private static String fmtTime(Object o) {
        double sec;
        if (o instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) o;
            if (!(m.get("value") instanceof Number) || !(m.get("timescale") instanceof Number)) return "?";
            long ts = ((Number) m.get("timescale")).longValue(); if (ts <= 0) return "?";
            sec = ((Number) m.get("value")).doubleValue() / ts;
        } else if (o instanceof Number) sec = ((Number) o).doubleValue();
        else return "?";
        int t = (int) sec;
        return String.format(java.util.Locale.US, "%d:%02d", t / 60, t % 60);
    }

    private boolean waitForFetch(int seconds, int before) throws InterruptedException {
        for (int i = 0; i < seconds * 5 && active; i++) {
            if (media != null && media.fileRequests > before) return true;
            Thread.sleep(200);
        }
        return media != null && media.fileRequests > before;
    }

    /** Checks the phone's own server is reachable via its Wi-Fi address. */
    private void selfTest(String ip, int port) {
        try {
            java.net.Socket s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress(ip, port), 2000);
            s.getOutputStream().write(("HEAD /selftest HTTP/1.1\r\nHost: x\r\n\r\n").getBytes("US-ASCII"));
            s.setSoTimeout(3000);
            int c = s.getInputStream().read();
            s.close();
            LogBus.log(c > 0 ? "Selbsttest: Handy-Server erreichbar unter " + ip + ":" + port : "Selbsttest: keine Antwort");
        } catch (Exception e) { LogBus.log("Selbsttest fehlgeschlagen: " + e); }
    }

    private static String fmt(Object o) {
        if (!(o instanceof Number)) return String.valueOf(o);
        int t = (int) ((Number) o).doubleValue();
        return String.format(java.util.Locale.US, "%d:%02d", t / 60, t % 60);
    }

    private volatile boolean fileMode;
    private volatile String title;
    private volatile double restartAt = -1;

    public boolean isFileMode() { return fileMode; }
    public String title() { return title; }
    public double position() { AirPlayClient c = client; return c == null ? -1 : c.position(); }
    public double duration() { AirPlayClient c = client; return c == null ? -1 : c.duration(); }
    public String state() { AirPlayClient c = client; return c == null ? null : c.playbackState(); }

    static String fmtSec(double sec) {
        if (sec < 0 || Double.isNaN(sec) || Double.isInfinite(sec)) return "–:––";
        int t = (int) sec;
        return t >= 3600 ? String.format(java.util.Locale.US, "%d:%02d:%02d", t / 3600, (t / 60) % 60, t % 60)
            : String.format(java.util.Locale.US, "%d:%02d", t / 60, t % 60);
    }

    /** Jump to a position: tries the seek command, restarts at that position if the Apple TV ignores it. */
    public void seekTo(final double sec) {
        final AirPlayClient c = client;
        if (c == null || !fileMode) return;
        new Thread(new Runnable() { public void run() {
            try {
                LogBus.status("Springe zu " + fmtSec(sec) + " …");
                c.seek(sec);
                Thread.sleep(1500);
                c.playbackInfo();
                double now = c.position();
                if (now >= 0 && Math.abs(now - sec) < 4) { LogBus.status("Läuft ab " + fmtSec(now)); return; }
                LogBus.log("~Spulbefehl ignoriert (Position " + fmtSec(now) + ") – starte an neuer Stelle neu");
                restartAt = sec;
            } catch (Exception e) {
                LogBus.log("Spulen: " + e.getMessage());
                restartAt = sec;
            }
        } }).start();
    }

    /** Pause (rate 0) or resume (rate 1) on the Apple TV. */
    public void setRate(final double rate) {
        final AirPlayClient c = client;
        if (c == null) return;
        new Thread(new Runnable() { public void run() {
            try { c.setRate(rate); LogBus.status(rate == 0 ? "Pausiert" : "Läuft weiter"); }
            catch (Exception e) { LogBus.log("Pause/Weiter fehlgeschlagen: " + e.getMessage()); }
        } }).start();
    }

    // ---------------- video ----------------
    private void setupVideo(int quality) throws Exception {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        int longSide = quality == 2 ? 1920 : quality == 0 ? 960 : 1280;
        // Always a 16:9 landscape canvas like the TV: landscape apps/videos fill the screen,
        // portrait content is centred by Android (otherwise a single shared app stays tiny).
        int w = longSide, h = (longSide * 9 / 16 + 15) / 16 * 16;
        int bitrate = quality == 2 ? 8_000_000 : quality == 0 ? 2_000_000 : 4_000_000;
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        videoEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        videoEnc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface s = videoEnc.createInputSurface();
        videoEnc.start();
        display = projection.createVirtualDisplay("ATVSender", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, null);
        vdW = w; vdH = h; vdDpi = dm.densityDpi; shownW = w;
        fitDisplay();
        LogBus.log("Video: " + w + "x" + h + " @ " + (bitrate / 1000) + " kbit/s (" + videoEnc.getName() + ")");
        new Thread(new Runnable() { public void run() { drainVideo(); } }, "video").start();
    }

    private void drainVideo() {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        byte[] csd = null, lastKey = null; long lastSync = 0, lastFrame = System.currentTimeMillis(), lastFill = 0, lastPts = 0; int frames = 0;
        boolean filling = false;
        while (active) {
            int idx;
            try { idx = videoEnc.dequeueOutputBuffer(bi, 100_000); } catch (Exception e) { break; }
            long now = System.currentTimeMillis();
            if (now - lastSync > 900) {
                lastSync = now;
                try { Bundle b = new Bundle(); b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0); videoEnc.setParameters(b); } catch (Exception ignored) { }
            }
            if (idx < 0) {
                // The shared app delivers no frames (in background, mini player, still screen):
                // repeat the last picture so the Apple TV doesn't run dry and fall behind.
                if (lastKey != null && now - lastFrame > 700 && now - lastFill >= 500) {
                    lastFill = now;
                    long pts = 90000 + (System.nanoTime() / 1000 - baseUs) * 9 / 100;
                    if (pts > lastPts) { lastPts = pts; hls.writeVideo(lastKey, pts, true); }
                    if (!filling) { filling = true; LogBus.log("~Kein neues Bild – halte den Stream mit dem letzten Bild am Laufen"); }
                }
                continue;
            }
            ByteBuffer buf = videoEnc.getOutputBuffer(idx);
            byte[] d = new byte[bi.size];
            buf.position(bi.offset); buf.get(d);
            videoEnc.releaseOutputBuffer(idx, false);
            if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) { csd = d; continue; }
            boolean key = (bi.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            long rel = bi.presentationTimeUs - baseUs;
            if (rel < 0) continue;
            long pts = 90000 + rel * 9 / 100;
            if (key && csd != null) d = Crypto.concat(csd, d);
            if (key) lastKey = d;
            if (pts <= lastPts) continue;
            lastPts = pts; lastFrame = now; filling = false;
            hls.writeVideo(d, pts, key);
            if (frames++ == 0) LogBus.log("Erstes Videobild codiert");
        }
    }

    // ---------------- audio ----------------
    private boolean setupAudio() {
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build();
            AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            int min = AudioRecord.getMinBufferSize(44100, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(Math.max(min * 2, 32768))
                .setAudioPlaybackCaptureConfig(cfg).build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("AudioRecord nicht bereit");
            MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2);
            af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            af.setInteger(MediaFormat.KEY_BIT_RATE, 160_000);
            af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            audioEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            audioEnc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            audioEnc.start();
            rec.startRecording();
            LogBus.log("Ton-Aufnahme aktiv (44,1 kHz Stereo, AAC)");
            return true;
        } catch (SecurityException e) {
            LogBus.log("Ton: Mikrofon-/Aufnahme-Erlaubnis fehlt – sende ohne Ton");
        } catch (Exception e) {
            LogBus.log("Ton-Aufnahme nicht möglich (" + e.getMessage() + ") – sende ohne Ton");
        }
        if (rec != null) { rec.release(); rec = null; }
        return false;
    }

    private void startAudioThreads() {
        new Thread(new Runnable() { public void run() { feedAudio(); } }, "audio-in").start();
        new Thread(new Runnable() { public void run() { drainAudio(); } }, "audio-out").start();
    }

    private void feedAudio() {
        byte[] pcm = new byte[4096];
        long total = 0, loud = 0; long lastReport = System.currentTimeMillis();
        while (active) {
            int n = rec.read(pcm, 0, pcm.length);
            if (n <= 0) { if (n < 0) { LogBus.log("AudioRecord Fehler " + n); break; } continue; }
            long ptsUs = System.nanoTime() / 1000 - (n / 4) * 1_000_000L / 44100;
            for (int i = 0; i + 1 < n; i += 64) { int v = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8)); if (Math.abs(v) > 200) loud++; total++; }
            if (System.currentTimeMillis() - lastReport > 10000) {
                lastReport = System.currentTimeMillis();
                LogBus.log(loud * 100 / Math.max(1, total) > 1 ? "Ton: Signal vorhanden" : "Ton: nur Stille (läuft Musik? Medienlautstärke > 0?)");
                total = loud = 0;
            }
            try {
                int idx = audioEnc.dequeueInputBuffer(50_000);
                if (idx < 0) continue;
                ByteBuffer in = audioEnc.getInputBuffer(idx);
                in.clear(); in.put(pcm, 0, n);
                audioEnc.queueInputBuffer(idx, 0, n, ptsUs, 0);
            } catch (Exception e) { break; }
        }
    }

    private void drainAudio() {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (active) {
            int idx;
            try { idx = audioEnc.dequeueOutputBuffer(bi, 100_000); } catch (Exception e) { break; }
            if (idx < 0) continue;
            ByteBuffer buf = audioEnc.getOutputBuffer(idx);
            byte[] d = new byte[bi.size];
            buf.position(bi.offset); buf.get(d);
            audioEnc.releaseOutputBuffer(idx, false);
            if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || d.length == 0) continue;
            long rel = bi.presentationTimeUs - baseUs;
            if (rel < 0) continue;
            hls.writeAudio(Crypto.concat(HlsStream.adts(d.length, 4, 2), d), 90000 + rel * 9 / 100);
        }
    }

    // ---------------- cleanup ----------------
    private synchronized void stopAll() {
        if (!running && !active) return;
        active = false; running = false;
        final AirPlayClient c = client; client = null;
        if (c != null) new Thread(new Runnable() { public void run() { c.stop(); } }).start();
        try { if (display != null) display.release(); } catch (Exception ignored) { }
        try { if (videoEnc != null) { videoEnc.stop(); videoEnc.release(); } } catch (Exception ignored) { }
        try { if (rec != null) { rec.stop(); rec.release(); } } catch (Exception ignored) { }
        try { if (audioEnc != null) { audioEnc.stop(); audioEnc.release(); } } catch (Exception ignored) { }
        try { if (projection != null) projection.stop(); } catch (Exception ignored) { }
        if (hls != null) hls.stop();
        if (media != null) media.stop();
        instance = null;
        try { if (msession != null) { msession.setActive(false); msession.release(); } } catch (Exception ignored) { }
        msession = null; volProvider = null; volSent = -1; volWarned = false;
        if (wake != null && wake.isHeld()) wake.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        display = null; contentW = 0; contentH = 0; vdW = 0; videoEnc = null; rec = null; audioEnc = null; projection = null;
        LogBus.status("Gestoppt");
    }

    @Override public void onDestroy() { stopAll(); super.onDestroy(); }
}
