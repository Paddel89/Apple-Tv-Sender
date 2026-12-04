package de.atvsender;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Full Apple TV remote (Companion protocol): touch pad, buttons, volume, apps. */
public class RemoteActivity extends Activity {
    private static final int DEFAULT_PORT = 49153;
    private SharedPreferences prefs;
    private String host, devId, devName;
    private TextView status;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile RemoteClient client;
    private volatile boolean connecting, visible;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("atv", MODE_PRIVATE);
        host = prefs.getString("sel_ip", null);
        devId = prefs.getString("sel_id", host);
        devName = prefs.getString("sel_name", host);
        if (host == null) { Toast.makeText(this, "Noch kein Apple TV gefunden", Toast.LENGTH_LONG).show(); finish(); return; }
        buildUi();
    }

    @Override protected void onStart() { super.onStart(); visible = true; ensureConnected(null); }

    @Override protected void onStop() {
        visible = false;
        final RemoteClient c = client; client = null;
        if (c != null) worker.execute(new Runnable() { public void run() { c.close(); } });
        super.onStop();
    }

    @Override protected void onDestroy() { worker.shutdown(); super.onDestroy(); }

    // ---------------- UI ----------------
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private Button key(String text, final int button, final int holdButton) {
        Button bt = new Button(this);
        bt.setText(text); bt.setAllCaps(false); bt.setTextSize(17); bt.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable(); bg.setColor(Color.rgb(48, 48, 52)); bg.setCornerRadius(dp(14));
        bt.setBackground(bg);
        bt.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); press(button); } });
        if (holdButton > 0) bt.setOnLongClickListener(new View.OnLongClickListener() { public boolean onLongClick(View v) {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); hold(holdButton); return true; } });
        return bt;
    }

    private LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        for (View v : views) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(58), 1);
            lp.setMargins(dp(5), dp(5), dp(5), dp(5));
            r.addView(v, lp);
        }
        return r;
    }

    private void buildUi() {
        ScrollView outer = new ScrollView(this);
        outer.setBackgroundColor(Color.rgb(18, 18, 20));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(14), dp(14), dp(14));
        outer.addView(root);

        TextView title = new TextView(this);
        title.setText("📺 " + devName); title.setTextSize(20); title.setTypeface(Typeface.DEFAULT_BOLD); title.setTextColor(Color.WHITE);
        root.addView(title);
        status = new TextView(this); status.setTextColor(Color.rgb(150, 150, 160)); status.setTextSize(13); status.setPadding(0, dp(2), 0, dp(10));
        status.setText("Verbinde …");
        root.addView(status);

        // touch pad
        TextView pad = new TextView(this);
        pad.setText("Wischen = Pfeile\nTippen = OK\nLange drücken = Optionen");
        pad.setGravity(Gravity.CENTER); pad.setTextColor(Color.rgb(120, 120, 130)); pad.setTextSize(14);
        GradientDrawable pbg = new GradientDrawable(); pbg.setColor(Color.rgb(36, 36, 40)); pbg.setCornerRadius(dp(24));
        pad.setBackground(pbg);
        pad.setOnTouchListener(new PadListener());
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(270));
        plp.setMargins(dp(5), 0, dp(5), dp(8));
        root.addView(pad, plp);

        root.addView(row(key("◀", RemoteClient.LEFT, 0), key("▲", RemoteClient.UP, 0), key("▼", RemoteClient.DOWN, 0), key("▶", RemoteClient.RIGHT, 0)));
        root.addView(row(key("‹ Zurück", RemoteClient.MENU, RemoteClient.HOME), key("📺 TV", RemoteClient.HOME, RemoteClient.HOME), key("⏯", RemoteClient.PLAY_PAUSE, 0)));
        root.addView(row(key("🔉 Leiser", RemoteClient.VOL_DOWN, 0), key("🔊 Lauter", RemoteClient.VOL_UP, 0)));
        Button apps = key("📋 Apps", 0, 0);
        apps.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showApps(); } });
        root.addView(row(apps, key("💤 Aus", RemoteClient.SLEEP, 0), key("☀ An", RemoteClient.WAKE, 0)));

        // Experiments: switch the TV itself via the Apple TV (HDMI-CEC), the way the Siri Remote does it.
        Button tvOn = key("🧪 TV an (Test)", 0, 0);
        tvOn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            ensureConnected(new Action() { public void run(RemoteClient c) throws Exception {
                setStatus("Test: Apple TV wecken, dann TV-Taste …");
                LogBus.log("Test TV an: Wecken");
                c.press(RemoteClient.WAKE);
                Thread.sleep(1500);
                LogBus.log("Test TV an: TV-Taste");
                c.press(RemoteClient.HOME);
                setStatus("Test fertig – ist der Fernseher angegangen?");
            } });
        } });
        Button tvOff = key("🧪 TV aus (Test)", 0, 0);
        tvOff.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            ensureConnected(new Action() { public void run(RemoteClient c) throws Exception {
                setStatus("Test: Kontrollzentrum öffnen, dann Ausschalten …");
                LogBus.log("Test TV aus: TV-Taste lang (Kontrollzentrum)");
                c.hold(RemoteClient.HOME, 1200);
                Thread.sleep(5000); // the Control Center only accepts input after a few seconds (a manual OK after ~6 s worked)
                LogBus.log("Test TV aus: OK (Ausschalten-Symbol)");
                c.press(RemoteClient.SELECT);
                setStatus("Test fertig – ist der Fernseher ausgegangen?");
            } });
        } });
        root.addView(row(tvOn, tvOff));

        TextView hint = new TextView(this);
        hint.setTextColor(Color.rgb(120, 120, 130)); hint.setTextSize(12); hint.setPadding(dp(5), dp(10), dp(5), 0);
        hint.setText("Tipps: „TV“ lange drücken = Kontrollzentrum. „Zurück“ lange drücken = Startbildschirm. "
            + "Beim ersten Mal zeigt der Fernseher eine PIN zum Koppeln. "
            + "🧪-Tasten: Test, ob der Fernseher über das Apple TV mitschaltet – bei „TV aus“ auf den Fernseher schauen, was im Kontrollzentrum markiert ist.");
        root.addView(hint);
        setContentView(outer);
    }

    private void setStatus(final String s) {
        main.post(new Runnable() { public void run() { status.setText(s); } });
        LogBus.log(s);
    }

    /** Swipe = arrow keys, tap = select, long press = hold select. */
    private final class PadListener implements View.OnTouchListener {
        float sx, sy; long t0; boolean moved, held;
        final Runnable longPress = new Runnable() { public void run() {
            if (!moved) { held = true; status.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); hold(RemoteClient.SELECT); } } };
        public boolean onTouch(View v, MotionEvent e) {
            float th = dp(40);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    sx = e.getX(); sy = e.getY(); t0 = System.currentTimeMillis(); moved = false; held = false;
                    main.postDelayed(longPress, 600);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getX() - sx, dy = e.getY() - sy;
                    if (Math.abs(dx) > th || Math.abs(dy) > th) {
                        moved = true; main.removeCallbacks(longPress);
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        press(Math.abs(dx) > Math.abs(dy) ? (dx > 0 ? RemoteClient.RIGHT : RemoteClient.LEFT) : (dy > 0 ? RemoteClient.DOWN : RemoteClient.UP));
                        sx = e.getX(); sy = e.getY(); // keep swiping = more steps
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    main.removeCallbacks(longPress);
                    if (!moved && !held) { v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); press(RemoteClient.SELECT); }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    main.removeCallbacks(longPress); return true;
            }
            return false;
        }
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_UP) { press(RemoteClient.VOL_UP); return true; }
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN) { press(RemoteClient.VOL_DOWN); return true; }
        return super.onKeyDown(code, e);
    }

    // ---------------- commands ----------------
    private interface Action { void run(RemoteClient c) throws Exception; }

    private void press(final int button) {
        ensureConnected(new Action() { public void run(RemoteClient c) throws Exception { c.press(button); } });
    }

    private void hold(final int button) {
        ensureConnected(new Action() { public void run(RemoteClient c) throws Exception { c.hold(button, 1000); } });
    }

    private void showApps() {
        ensureConnected(new Action() { public void run(RemoteClient c) throws Exception {
            final Map<String, String> apps = c.apps();
            main.post(new Runnable() { public void run() {
                if (apps.isEmpty()) { Toast.makeText(RemoteActivity.this, "Keine Apps gemeldet", Toast.LENGTH_SHORT).show(); return; }
                final List<String> names = new ArrayList<>(apps.keySet());
                new AlertDialog.Builder(RemoteActivity.this).setTitle("App öffnen")
                    .setItems(names.toArray(new String[0]), new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                        final String id = apps.get(names.get(w));
                        ensureConnected(new Action() { public void run(RemoteClient c2) throws Exception { c2.launchApp(id); } });
                    } }).show();
            } });
        } });
    }

    /** Runs the action on the worker thread, connecting (and pairing) first if needed. */
    private void ensureConnected(final Action a) {
        worker.execute(new Runnable() { public void run() {
            RemoteClient c = client;
            if (c == null || c.isClosed()) {
                if (connecting) return;
                c = connect();
                if (c == null) return;
            }
            if (a != null) {
                try { a.run(c); }
                catch (Exception e) {
                    LogBus.log("Fernbedienung: " + e.getMessage());
                    c.close(); client = null;
                    // one retry with a fresh connection
                    RemoteClient c2 = connect();
                    if (c2 != null) { try { a.run(c2); } catch (Exception e2) { setStatus("Befehl fehlgeschlagen: " + e2.getMessage()); } }
                }
            }
        } });
    }

    private String credKey() { return "ccred_" + devId; }

    private String rpId() {
        String id = prefs.getString("rp_id", null);
        if (id == null) { id = AirPlayClient.hex(Crypto.random(6)); prefs.edit().putString("rp_id", id).apply(); }
        return id;
    }

    /** Called on the worker thread. Returns a ready client or null. */
    private RemoteClient connect() {
        if (!visible) return null;
        connecting = true;
        try {
            int port = findPort();
            String cr = prefs.getString(credKey(), null);
            if (cr == null) {
                if (!pair(port)) return null;
                cr = prefs.getString(credKey(), null);
            }
            AirPlayClient.Credentials creds = AirPlayClient.Credentials.parse(cr);
            setStatus("Verbinde mit " + devName + " …");
            RemoteClient c = new RemoteClient(host, port, LogBus.CLIENT);
            try { c.connect(); }
            catch (Exception e) {
                prefs.edit().remove("cport_" + devId).apply(); // port may have changed; search again next time
                setStatus("Fernbedienung nicht erreichbar: " + e.getMessage());
                return null;
            }
            try {
                c.verify(creds);
                c.start(rpId(), creds);
            } catch (Exception e) {
                c.close();
                String m = String.valueOf(e.getMessage());
                if (m.contains("Kopplung ungültig") || m.contains("falsche PIN")) {
                    prefs.edit().remove(credKey()).apply();
                    setStatus("Kopplung abgelaufen – bitte neu koppeln (Taste drücken)");
                } else setStatus("Fernbedienung nicht verbunden: " + m);
                return null;
            }
            client = c;
            setStatus("Verbunden ✓");
            return c;
        } finally { connecting = false; }
    }

    /** Pairs (PIN on TV). Blocks the worker thread until the user typed the PIN. */
    private boolean pair(int port) {
        setStatus("Koppeln: PIN erscheint gleich auf dem Fernseher …");
        final RemoteClient c = new RemoteClient(host, port, LogBus.CLIENT);
        try {
            c.connect();
            c.pairStart();
            final String[] pin = {null};
            final Object lock = new Object();
            main.post(new Runnable() { public void run() {
                final EditText f = new EditText(RemoteActivity.this);
                f.setInputType(InputType.TYPE_CLASS_NUMBER); f.setHint("PIN vom Fernseher");
                new AlertDialog.Builder(RemoteActivity.this).setTitle("Fernbedienung koppeln")
                    .setMessage("Gib die 4-stellige PIN ein, die jetzt auf dem Fernseher steht.")
                    .setView(f).setCancelable(false)
                    .setPositiveButton("Koppeln", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                        synchronized (lock) { pin[0] = f.getText().toString(); lock.notifyAll(); } } })
                    .setNegativeButton("Abbrechen", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                        synchronized (lock) { pin[0] = ""; lock.notifyAll(); } } })
                    .show();
            } });
            synchronized (lock) { while (pin[0] == null) lock.wait(); }
            if (pin[0].isEmpty()) { setStatus("Koppeln abgebrochen"); return false; }
            AirPlayClient.Credentials cr = c.pairFinish(pin[0]);
            prefs.edit().putString(credKey(), cr.serialize()).apply();
            return true;
        } catch (Exception e) {
            setStatus("Koppeln fehlgeschlagen: " + e.getMessage());
            return false;
        } finally { c.close(); }
    }

    /** Finds the Companion port via Bonjour (_companion-link._tcp), cached per device. */
    private int findPort() {
        int cached = prefs.getInt("cport_" + devId, 0);
        if (cached > 0) return cached;
        final int[] found = {0};
        final Object lock = new Object();
        final NsdManager nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        final List<NsdServiceInfo> queue = new ArrayList<>();
        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            public void onStartDiscoveryFailed(String t, int e) { synchronized (lock) { lock.notifyAll(); } }
            public void onStopDiscoveryFailed(String t, int e) { }
            public void onDiscoveryStarted(String t) { }
            public void onDiscoveryStopped(String t) { }
            public void onServiceLost(NsdServiceInfo s) { }
            public void onServiceFound(NsdServiceInfo s) { synchronized (lock) { queue.add(s); lock.notifyAll(); } }
        };
        try { nsd.discoverServices("_companion-link._tcp", NsdManager.PROTOCOL_DNS_SD, dl); } catch (Exception e) { return DEFAULT_PORT; }
        long end = System.currentTimeMillis() + 6000;
        try {
            while (found[0] == 0 && System.currentTimeMillis() < end) {
                NsdServiceInfo next = null;
                synchronized (lock) {
                    if (queue.isEmpty()) { try { lock.wait(Math.max(1, end - System.currentTimeMillis())); } catch (InterruptedException ignored) { } }
                    if (!queue.isEmpty()) next = queue.remove(0);
                }
                if (next == null) continue;
                final boolean[] done = {false};
                nsd.resolveService(next, new NsdManager.ResolveListener() {
                    public void onResolveFailed(NsdServiceInfo si, int e) { synchronized (lock) { done[0] = true; lock.notifyAll(); } }
                    public void onServiceResolved(NsdServiceInfo si) {
                        synchronized (lock) {
                            String ip = si.getHost() == null ? null : si.getHost().getHostAddress();
                            if (host.equals(ip)) found[0] = si.getPort();
                            done[0] = true; lock.notifyAll();
                        }
                    }
                });
                synchronized (lock) { long w = System.currentTimeMillis() + 3000; while (!done[0] && System.currentTimeMillis() < w) { try { lock.wait(500); } catch (InterruptedException ignored) { } } }
            }
        } finally { try { nsd.stopServiceDiscovery(dl); } catch (Exception ignored) { } }
        if (found[0] > 0) {
            prefs.edit().putInt("cport_" + devId, found[0]).apply();
            LogBus.log("~Fernbedienungs-Port: " + found[0]);
            return found[0];
        }
        LogBus.log("~Fernbedienungs-Port nicht gefunden, nehme " + DEFAULT_PORT);
        return DEFAULT_PORT;
    }
}
