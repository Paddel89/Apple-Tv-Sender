package de.atvsender;

import android.os.Handler;
import android.os.Looper;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** App-wide log shared by activity and service. The screen shows the important lines;
 *  "copy" always includes the technical details (for debugging). */
public final class LogBus {
    public interface Listener { void onLog(String visible, String status); }
    private static final StringBuilder ALL = new StringBuilder();
    private static final StringBuilder SIMPLE = new StringBuilder();
    private static String status = "Bereit";
    private static boolean details;
    private static final List<Listener> LISTENERS = new ArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss", Locale.GERMANY);
    private static final String[] TECH = {" -> ", "Apple TV Ereignis", "Apple TV Meldung", "SETUP ", "Event-Kanal", "Zeit-Sync",
        "Eingehende Verbindung", "Segment ", "TCP verbunden", "Apple TV lädt", "Verschlüsselte Verbindung", "Datei-Adresse",
        "Stream-Adresse", "Selbsttest", "Wiedergabe in Warteschlange", "Erstes Videobild", "Video: ", "Ton-Aufnahme aktiv",
        "Gefunden: ", "Suche AirPlay", "PIN sollte", "Apple TV Zustand"};

    private LogBus() {}

    private static boolean technical(String s) {
        if (s.startsWith("~")) return true;
        for (String t : TECH) if (s.contains(t)) return true;
        return false;
    }

    public static synchronized void log(String s) {
        boolean tech = technical(s);
        if (s.startsWith("~")) s = s.substring(1);
        String line = FMT.format(new Date()) + "  " + s + '\n';
        ALL.append(line);
        if (!tech) SIMPLE.append(line);
        trim(ALL); trim(SIMPLE);
        android.util.Log.i("ATVSender", s);
        fire();
    }

    private static void trim(StringBuilder b) { if (b.length() > 80000) b.delete(0, b.length() - 60000); }

    public static synchronized void status(String s) {
        if (s.equals(status)) return;
        status = s;
        String line = FMT.format(new Date()) + "  " + s + '\n';
        ALL.append(line).length(); SIMPLE.append(line);
        trim(ALL); trim(SIMPLE);
        android.util.Log.i("ATVSender", "Status: " + s);
        fire();
    }

    public static synchronized String all() { return ALL.toString(); }

    public static synchronized void setDetails(boolean d) { details = d; fire(); }

    public static synchronized void add(Listener l) { LISTENERS.add(l); l.onLog((details ? ALL : SIMPLE).toString(), status); }

    public static synchronized void remove(Listener l) { LISTENERS.remove(l); }

    private static void fire() {
        final String a = (details ? ALL : SIMPLE).toString(), st = status;
        final List<Listener> ls = new ArrayList<>(LISTENERS);
        MAIN.post(new Runnable() { public void run() { for (Listener l : ls) l.onLog(a, st); } });
    }

    public static final AirPlayClient.Log CLIENT = new AirPlayClient.Log() { public void log(String s) { LogBus.log(s); } };
    public static final HlsStream.Log HLS = new HlsStream.Log() { public void log(String s) { LogBus.log(s); } };
}
