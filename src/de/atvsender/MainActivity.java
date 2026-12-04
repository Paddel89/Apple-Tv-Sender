package de.atvsender;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

public class MainActivity extends Activity implements LogBus.Listener {
    private static final int REQ_CAPTURE = 1, REQ_PERMS = 2, REQ_FILE = 3;
    private static final String TEST_URL = "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_ts/master.m3u8";

    /** A found AirPlay receiver. */
    private static final class Device { String name, ip, id, model; }

    private SharedPreferences prefs;
    private TextView statusView, logView, deviceView, pairView;
    private ScrollView logScroll;
    private CheckBox audioBox;
    private RadioGroup quality;
    private SeekBar boostBar;
    private TextView boostLabel;
    private LinearLayout foundList, advanced;
    private EditText ipField;
    private final Handler main = new Handler(Looper.getMainLooper());
    private NsdManager nsd;
    private NsdManager.DiscoveryListener discovery;
    private final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
    private boolean resolving;
    private final Map<String, Device> found = new LinkedHashMap<>();
    private Device selected;
    private volatile AirPlayClient testClient;
    private Runnable afterPair;
    private TextView progressView;
    private SeekBar seekBar;
    private boolean seeking;
    private Uri pendingShare;
    private final Runnable ticker = new Runnable() { public void run() { updateProgress(); main.postDelayed(this, 500); } };

    @Override protected void onCreate(Bundle b) {
        setTheme(android.R.style.Theme_DeviceDefault_DayNight); // light or dark, following the phone's setting
        super.onCreate(b);
        prefs = getSharedPreferences("atv", MODE_PRIVATE);
        selected = loadSelected();
        buildUi();
        LogBus.add(this);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            || (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS"}, REQ_PERMS);
        }
        startDiscovery();
        handleShare(getIntent());
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); setIntent(i); handleShare(i); }

    @Override protected void onResume() { super.onResume(); main.removeCallbacks(ticker); main.post(ticker); }

    @Override protected void onPause() { main.removeCallbacks(ticker); super.onPause(); }

    @Override protected void onDestroy() { LogBus.remove(this); stopDiscovery(); super.onDestroy(); }

    // ---------------- "Teilen" from gallery / WhatsApp / files ----------------
    private void handleShare(Intent i) {
        if (i == null || !Intent.ACTION_SEND.equals(i.getAction())) return;
        Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
        if (u == null && i.getClipData() != null && i.getClipData().getItemCount() > 0) u = i.getClipData().getItemAt(0).getUri();
        i.setAction(null); // don't resend on rotation
        if (u == null) { LogBus.status("Geteilte Datei nicht lesbar"); return; }
        pendingShare = u;
        LogBus.log("Geteilt: " + fileName(u));
        trySendShare();
    }

    /** Sends a shared file as soon as an Apple TV is known (discovery may still be running). */
    private void trySendShare() {
        if (pendingShare == null) return;
        if (selected == null) { LogBus.status("Suche Apple TV … dann geht's los"); return; }
        final Uri u = pendingShare; pendingShare = null;
        withPairing(new Runnable() { public void run() { sendFile(u); } });
    }

    private void updateBoostLabel(int p) {
        String[] names = {"Original", "sehr leise", "leise", "etwas leiser", "normal", "laut", "lauter", "sehr laut", "maximal"};
        boostLabel.setText("🔊 Ton: " + (p == 0 ? "Original (keine Bearbeitung)" : "Stufe " + p + " – " + names[p]));
    }

    private void updateProgress() {
        CastService s = CastService.instance;
        if (s == null || !CastService.running || !s.isFileMode()) { progressView.setVisibility(View.GONE); seekBar.setVisibility(View.GONE); return; }
        double pos = s.position(), dur = s.duration();
        progressView.setVisibility(View.VISIBLE);
        String t = s.title();
        progressView.setText((t != null ? t + "\n" : "") + CastService.fmtSec(pos) + " / " + (dur > 0 ? CastService.fmtSec(dur) : "–:––"));
        if (dur > 0) {
            seekBar.setVisibility(View.VISIBLE);
            seekBar.setMax((int) dur);
            if (!seeking) seekBar.setProgress((int) pos);
        } else seekBar.setVisibility(View.GONE);
    }

    // ---------------- UI ----------------
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private Button button(String text, View.OnClickListener l) {
        Button bt = new Button(this); bt.setText(text); bt.setAllCaps(false); bt.setOnClickListener(l); return bt;
    }

    private TextView label(String text, int sp, boolean bold) {
        TextView t = new TextView(this); t.setText(text); t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(8), 0, dp(4)); return t;
    }

    private LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        for (View v : views) r.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return r;
    }

    private void buildUi() {
        ScrollView outer = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(16));
        outer.addView(root);

        root.addView(label("Apple TV Sender", 24, true));
        root.addView(label("Schickt Videos, Musik oder deinen Bildschirm mit Ton an dein Apple TV (über WLAN).", 14, false));

        // --- device ---
        root.addView(label("Apple TV", 16, true));
        deviceView = label("", 15, false);
        root.addView(deviceView);
        pairView = label("", 13, false);
        root.addView(pairView);
        foundList = new LinearLayout(this); foundList.setOrientation(LinearLayout.VERTICAL);
        root.addView(foundList);
        root.addView(row(
            button("Neu suchen", new View.OnClickListener() { public void onClick(View v) { startDiscovery(); } }),
            button("Koppeln", new View.OnClickListener() { public void onClick(View v) { pair(null); } })));

        Button remote = button("🎮  Fernbedienung", new View.OnClickListener() { public void onClick(View v) {
            if (needDevice()) return;
            startActivity(new Intent(MainActivity.this, RemoteActivity.class)); } });
        remote.setTextSize(17);
        root.addView(remote);

        // --- send ---
        root.addView(label("Senden", 16, true));
        boostLabel = label("", 14, true);
        root.addView(boostLabel);
        boostBar = new SeekBar(this);
        boostBar.setMax(8);
        boostBar.setProgress(prefs.getInt("boostLevel", 5));
        boostBar.setPadding(dp(8), dp(4), dp(8), dp(4));
        updateBoostLabel(boostBar.getProgress());
        boostBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int p, boolean user) { updateBoostLabel(p); }
            public void onStartTrackingTouch(SeekBar b) { }
            public void onStopTrackingTouch(SeekBar b) {
                final int lvl = b.getProgress();
                prefs.edit().putInt("boostLevel", lvl).apply();
                final CastService s = CastService.instance;
                if (s != null && CastService.running && s.isFileMode())
                    new Thread(new Runnable() { public void run() { s.setBoostLevel(lvl); } }).start();
            }
        });
        root.addView(boostBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(button("🎬  Video oder Musik vom Handy senden", new View.OnClickListener() { public void onClick(View v) { pickFile(); } }));
        root.addView(button("📱  Bildschirm + Ton spiegeln", new View.OnClickListener() { public void onClick(View v) { startCast(); } }));
        root.addView(row(
            button("⏸ Pause", new View.OnClickListener() { public void onClick(View v) { rate(0); } }),
            button("▶ Weiter", new View.OnClickListener() { public void onClick(View v) { rate(1); } }),
            button("⏹ Stopp", new View.OnClickListener() { public void onClick(View v) { stopAllCasts(); } })));
        progressView = label("", 15, true); progressView.setVisibility(View.GONE);
        root.addView(progressView);
        seekBar = new SeekBar(this); seekBar.setVisibility(View.GONE); seekBar.setPadding(dp(8), dp(8), dp(8), dp(8));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int p, boolean user) {
                CastService s = CastService.instance;
                if (user && s != null) progressView.setText((s.title() != null ? s.title() + "\n" : "") + "→ " + CastService.fmtSec(p) + " / " + CastService.fmtSec(s.duration()));
            }
            public void onStartTrackingTouch(SeekBar b) { seeking = true; }
            public void onStopTrackingTouch(SeekBar b) {
                final int target = b.getProgress();
                final CastService s = CastService.instance;
                if (s != null) new Thread(new Runnable() { public void run() { s.seekTo(target); } }).start();
                main.postDelayed(new Runnable() { public void run() { seeking = false; } }, 2500);
            }
        });
        root.addView(seekBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusView = label("Bereit", 16, true);
        boolean night = (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        statusView.setTextColor(night ? Color.rgb(56, 189, 248) : Color.rgb(0, 120, 200));
        root.addView(statusView);

        // --- advanced ---
        final Button adv = button("Weitere Einstellungen ▾", null);
        root.addView(adv);
        advanced = new LinearLayout(this); advanced.setOrientation(LinearLayout.VERTICAL); advanced.setVisibility(View.GONE);
        adv.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            boolean show = advanced.getVisibility() != View.VISIBLE;
            advanced.setVisibility(show ? View.VISIBLE : View.GONE);
            adv.setText(show ? "Weitere Einstellungen ▴" : "Weitere Einstellungen ▾");
        } });
        root.addView(advanced);
        advanced.addView(label("Spiegeln: Qualität", 14, true));
        quality = new RadioGroup(this); quality.setOrientation(RadioGroup.HORIZONTAL);
        String[] q = {"Niedrig", "Mittel", "Hoch"};
        for (int i = 0; i < 3; i++) { RadioButton rb = new RadioButton(this); rb.setText(q[i]); rb.setId(100 + i); quality.addView(rb); }
        quality.check(100 + prefs.getInt("quality", 1));
        advanced.addView(quality);
        audioBox = new CheckBox(this); audioBox.setText("Beim Spiegeln Ton mitsenden"); audioBox.setChecked(prefs.getBoolean("audio", true));
        advanced.addView(audioBox);
        advanced.addView(button("Verbindungstest: Beispielvideo von Apple abspielen", new View.OnClickListener() { public void onClick(View v) { testVideo(); } }));
        advanced.addView(label("Falls die Suche nichts findet – IP von Hand (Apple TV → Einstellungen → Netzwerk):", 13, false));
        ipField = new EditText(this);
        ipField.setHint("z. B. 192.168.1.20");
        ipField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        advanced.addView(row(ipField, button("Übernehmen", new View.OnClickListener() { public void onClick(View v) {
            String ip = ipField.getText().toString().trim();
            if (ip.isEmpty()) return;
            Device d = new Device(); d.ip = ip; d.name = "Apple TV (" + ip + ")"; d.id = ip;
            select(d);
        } })));

        LinearLayout logRow = new LinearLayout(this);
        logRow.addView(label("Protokoll", 16, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        CheckBox det = new CheckBox(this); det.setText("Details");
        det.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) { LogBus.setDetails(on); } });
        logRow.addView(det);
        logRow.addView(button("Protokoll kopieren", new View.OnClickListener() { public void onClick(View v) { copyLog(); } }));
        root.addView(logRow);
        logScroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextSize(11); logView.setTypeface(Typeface.MONOSPACE); logView.setTextIsSelectable(true);
        logScroll.addView(logView);
        root.addView(logScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260)));

        root.addView(label("Tipp: Handy und Apple TV müssen im selben WLAN sein. Auf dem Apple TV unter Einstellungen → AirPlay und HomeKit "
            + "AirPlay einschalten und „Zugriff erlauben“ auf „Jeder im selben Netzwerk“ stellen. Wenn etwas nicht klappt: „Protokoll kopieren“ und an Claude schicken.", 12, false));
        setContentView(outer);
        updateDeviceInfo();
    }

    @Override public void onLog(String all, String status) {
        logView.setText(all);
        statusView.setText(status);
        logScroll.post(new Runnable() { public void run() { logScroll.fullScroll(View.FOCUS_DOWN); } });
    }

    private void copyLog() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("ATV Sender Protokoll", "ATV Sender v0.21\n" + LogBus.all()));
        Toast.makeText(this, "Protokoll kopiert", Toast.LENGTH_SHORT).show();
    }

    // ---------------- device selection ----------------
    private Device loadSelected() {
        String ip = prefs.getString("sel_ip", null);
        if (ip == null) return null;
        Device d = new Device(); d.ip = ip; d.id = prefs.getString("sel_id", ip); d.name = prefs.getString("sel_name", ip);
        return d;
    }

    private void select(Device d) {
        selected = d;
        prefs.edit().putString("sel_ip", d.ip).putString("sel_id", d.id).putString("sel_name", d.name).apply();
        LogBus.log("Ausgewählt: " + d.name + " (" + d.ip + ")");
        updateDeviceInfo();
    }

    private String cred() { return selected == null ? null : prefs.getString("cred_" + selected.id, null); }

    private void updateDeviceInfo() {
        if (selected == null) { deviceView.setText("Suche Apple TV im WLAN …"); pairView.setText(""); }
        else {
            deviceView.setText("📺 " + selected.name + "   (" + selected.ip + ")");
            pairView.setText(cred() != null ? "✓ gekoppelt" : "Noch nicht gekoppelt – passiert beim ersten Senden automatisch (PIN am Fernseher).");
        }
        foundList.removeAllViews();
        if (found.size() > 1 || (found.size() == 1 && selected != null && !found.containsKey(selected.id))) {
            for (final Device d : found.values()) {
                if (selected != null && d.id.equals(selected.id)) continue;
                foundList.addView(button("Stattdessen: " + d.name + (d.model != null ? " – " + d.model : ""), new View.OnClickListener() {
                    public void onClick(View v) { select(d); } }));
            }
        }
    }

    // ---------------- discovery (mDNS / Bonjour) ----------------
    private void startDiscovery() {
        stopDiscovery();
        found.clear();
        nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        LogBus.log("Suche AirPlay-Geräte im WLAN …");
        discovery = new NsdManager.DiscoveryListener() {
            public void onStartDiscoveryFailed(String t, int e) { LogBus.log("Suche fehlgeschlagen: " + e); }
            public void onStopDiscoveryFailed(String t, int e) { }
            public void onDiscoveryStarted(String t) { }
            public void onDiscoveryStopped(String t) { }
            public void onServiceLost(NsdServiceInfo s) { }
            public void onServiceFound(NsdServiceInfo s) {
                synchronized (resolveQueue) { resolveQueue.add(s); }
                main.post(new Runnable() { public void run() { resolveNext(); } });
            }
        };
        try { nsd.discoverServices("_airplay._tcp", NsdManager.PROTOCOL_DNS_SD, discovery); }
        catch (Exception e) { LogBus.log("Suche nicht möglich: " + e.getMessage()); }
        main.postDelayed(new Runnable() { public void run() {
            stopDiscovery();
            if (found.isEmpty()) LogBus.status(selected == null ? "Kein Apple TV gefunden – gleiches WLAN? AirPlay am Apple TV an?" : "Suche beendet");
        } }, 20000);
    }

    private void resolveNext() {
        if (resolving || nsd == null) return;
        final NsdServiceInfo s;
        synchronized (resolveQueue) { s = resolveQueue.poll(); }
        if (s == null) return;
        resolving = true;
        nsd.resolveService(s, new NsdManager.ResolveListener() {
            public void onResolveFailed(NsdServiceInfo si, int e) {
                main.post(new Runnable() { public void run() { resolving = false; resolveNext(); } });
            }
            public void onServiceResolved(final NsdServiceInfo si) {
                main.post(new Runnable() { public void run() { resolving = false; onResolved(si); resolveNext(); } });
            }
        });
    }

    private static String attr(NsdServiceInfo si, String k) {
        try { byte[] v = si.getAttributes().get(k); return v == null ? null : new String(v, "UTF-8"); } catch (Exception e) { return null; }
    }

    private void onResolved(NsdServiceInfo si) {
        if (si.getHost() == null) return;
        String ip = si.getHost().getHostAddress();
        if (ip == null || ip.contains(":")) return; // skip IPv6
        Device d = new Device();
        d.ip = ip; d.name = si.getServiceName(); d.model = attr(si, "model");
        String id = attr(si, "deviceid"); if (id == null) id = attr(si, "pi");
        d.id = id != null ? id.toUpperCase(java.util.Locale.US) : ip;
        boolean appleTv = d.model != null && d.model.startsWith("AppleTV");
        LogBus.log("Gefunden: " + d.name + " (" + d.model + ", " + ip + ")");
        if (!appleTv && d.model != null) return; // ignore speakers/TVs that are not Apple TVs
        found.put(d.id, d);
        if (selected == null || selected.id.equals(d.id) || (selected.ip.equals(d.ip) && selected.id.equals(selected.ip))) {
            if (selected != null && selected.id.equals(selected.ip) && !d.id.equals(d.ip)) {
                // migrate pairing stored under the IP to the stable device id
                String c = prefs.getString("cred_" + selected.ip, null);
                if (c != null) prefs.edit().putString("cred_" + d.id, c).apply();
            }
            select(d);
            LogBus.status("Apple TV gefunden: " + d.name);
            trySendShare();
        } else updateDeviceInfo();
    }

    private void stopDiscovery() {
        if (nsd != null && discovery != null) { try { nsd.stopServiceDiscovery(discovery); } catch (Exception ignored) { } }
        discovery = null;
    }

    private boolean needDevice() {
        if (selected != null) return false;
        Toast.makeText(this, "Noch kein Apple TV gefunden", Toast.LENGTH_LONG).show();
        startDiscovery();
        return true;
    }

    // ---------------- pairing ----------------
    /** Pairs with the selected Apple TV; runs next afterwards if pairing succeeded. */
    private void pair(final Runnable next) {
        if (needDevice()) return;
        final Device d = selected;
        afterPair = next;
        LogBus.status("Kopplung mit " + d.name + " …");
        new Thread(new Runnable() { public void run() {
            final AirPlayClient c = new AirPlayClient(d.ip, 7000, LogBus.CLIENT);
            try {
                c.connect();
                c.pairStart();
                main.post(new Runnable() { public void run() { askPin(c, d); } });
            } catch (Exception e) {
                c.close();
                LogBus.status("Kopplung fehlgeschlagen: " + e.getMessage());
            }
        } }).start();
    }

    private void askPin(final AirPlayClient c, final Device d) {
        final EditText pin = new EditText(this);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER);
        pin.setHint("PIN vom Fernseher");
        new AlertDialog.Builder(this).setTitle("PIN eingeben")
            .setMessage("Auf dem Fernseher wird jetzt eine 4-stellige PIN angezeigt. Bitte hier eingeben.")
            .setView(pin).setCancelable(false)
            .setPositiveButton("Koppeln", new DialogInterface.OnClickListener() { public void onClick(DialogInterface di, int w) {
                final String p = pin.getText().toString();
                new Thread(new Runnable() { public void run() {
                    boolean ok = false;
                    try {
                        AirPlayClient.Credentials cr = c.pairFinish(p);
                        prefs.edit().putString("cred_" + d.id, cr.serialize()).apply();
                        LogBus.status("Gekoppelt mit " + d.name + " ✓");
                        ok = true;
                    } catch (Exception e) {
                        LogBus.status("Kopplung fehlgeschlagen: " + e.getMessage());
                    } finally { c.close(); }
                    final boolean success = ok;
                    main.post(new Runnable() { public void run() {
                        updateDeviceInfo();
                        Runnable n = afterPair; afterPair = null;
                        if (success && n != null) n.run();
                    } });
                } }).start();
            } })
            .setNegativeButton("Abbrechen", new DialogInterface.OnClickListener() { public void onClick(DialogInterface di, int w) {
                c.close(); afterPair = null; LogBus.status("Abgebrochen"); } })
            .show();
    }

    /** Runs action now if paired, otherwise pairs first. */
    private void withPairing(Runnable action) {
        if (needDevice()) return;
        if (cred() != null) action.run(); else pair(action);
    }

    // ---------------- send a file ----------------
    private void pickFile() {
        withPairing(new Runnable() { public void run() {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "audio/*"});
            startActivityForResult(i, REQ_FILE);
        } });
    }

    private String fileName(Uri uri) {
        try {
            Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null) { try { if (c.moveToFirst()) return c.getString(0); } finally { c.close(); } }
        } catch (Exception ignored) { }
        return uri.getLastPathSegment();
    }

    private void sendFile(Uri uri) {
        stopAllCasts();
        String name = fileName(uri);
        String type = getContentResolver().getType(uri);
        if (type != null && (type.contains("matroska") || type.contains("x-msvideo") || type.contains("webm")))
            LogBus.log("Achtung: " + type + " kann das Apple TV meist nicht abspielen (MP4/MOV/M4V, MP3/M4A gehen).");
        final Intent i = new Intent(this, CastService.class)
            .putExtra(CastService.EXTRA_MODE, "file").putExtra(CastService.EXTRA_URI, uri).putExtra(CastService.EXTRA_NAME, name)
            .putExtra(CastService.EXTRA_HOST, selected.ip).putExtra(CastService.EXTRA_CRED, cred())
            .putExtra(CastService.EXTRA_BOOST, prefs.getInt("boostLevel", 5));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        // give the previous session a moment to shut down
        main.postDelayed(new Runnable() { public void run() { startForegroundService(i); } }, CastService.running ? 1200 : 0);
    }

    // ---------------- test video ----------------
    private void testVideo() {
        withPairing(new Runnable() { public void run() {
            final Device d = selected; final String cr = cred();
            stopAllCasts();
            LogBus.status("Starte Beispielvideo auf " + d.name + " …");
            new Thread(new Runnable() { public void run() {
                AirPlayClient c = new AirPlayClient(d.ip, 7000, LogBus.CLIENT);
                testClient = c;
                try {
                    c.connect();
                    c.verify(AirPlayClient.Credentials.parse(cr));
                    c.playUrl(TEST_URL);
                    LogBus.status("Beispielvideo gesendet – läuft es auf dem Fernseher?");
                    for (int i = 0; i < 400 && testClient == c; i++) {
                        Thread.sleep(3000);
                        Object info = c.playbackInfo();
                        if (i % 4 == 0 || String.valueOf(info).contains("error")) LogBus.log("Wiedergabe-Info: " + shortInfo(info));
                    }
                } catch (Exception e) {
                    if (testClient == c) LogBus.status("Test fehlgeschlagen: " + e.getMessage());
                } finally { c.close(); }
            } }).start();
        } });
    }

    private static String shortInfo(Object info) {
        String s = String.valueOf(info);
        return s.length() > 400 ? s.substring(0, 400) + " …" : s;
    }

    // ---------------- screen mirroring ----------------
    private void startCast() {
        withPairing(new Runnable() { public void run() {
            prefs.edit().putBoolean("audio", audioBox.isChecked()).putInt("quality", quality.getCheckedRadioButtonId() - 100).apply();
            stopAllCasts();
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        } });
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_FILE) {
            if (res == RESULT_OK && data != null && data.getData() != null) sendFile(data.getData());
            return;
        }
        if (req != REQ_CAPTURE) return;
        if (res != RESULT_OK || data == null) { LogBus.status("Bildschirmaufnahme abgelehnt"); return; }
        Intent i = new Intent(this, CastService.class)
            .putExtra(CastService.EXTRA_MODE, "screen")
            .putExtra(CastService.EXTRA_CODE, res).putExtra(CastService.EXTRA_DATA, data)
            .putExtra(CastService.EXTRA_HOST, selected.ip).putExtra(CastService.EXTRA_CRED, cred())
            .putExtra(CastService.EXTRA_AUDIO, audioBox.isChecked())
            .putExtra(CastService.EXTRA_QUALITY, quality.getCheckedRadioButtonId() - 100);
        startForegroundService(i);
    }

    private void rate(double r) {
        CastService s = CastService.instance;
        if (s != null) s.setRate(r); else Toast.makeText(this, "Gerade läuft nichts", Toast.LENGTH_SHORT).show();
    }

    private boolean volume(int dir) {
        CastService s = CastService.instance;
        if (s == null || !CastService.running) { Toast.makeText(this, "Gerade läuft nichts", Toast.LENGTH_SHORT).show(); return false; }
        s.adjustVolume(dir);
        return true;
    }


    private void stopTest() {
        final AirPlayClient c = testClient; testClient = null;
        if (c != null) new Thread(new Runnable() { public void run() { c.stop(); } }).start();
    }

    private void stopAllCasts() {
        stopTest();
        if (CastService.running) startService(new Intent(this, CastService.class).setAction("stop"));
    }

    @Override public void onRequestPermissionsResult(int r, String[] p, int[] g) {
        if (r == REQ_PERMS && g.length > 0 && g[0] != PackageManager.PERMISSION_GRANTED)
            LogBus.log("Hinweis: Ohne Aufnahme-Erlaubnis kann beim Spiegeln kein Ton gesendet werden");
    }
}
