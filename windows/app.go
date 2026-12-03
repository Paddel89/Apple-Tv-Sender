package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

type logLine struct {
	T    string `json:"t"`
	Msg  string `json:"msg"`
	Tech bool   `json:"tech"`
}

type App struct {
	mu      sync.Mutex
	cfg     *Config
	media   *MediaServer
	log     []logLine
	status  string
	devices map[string]Device
	scanning bool

	pairing    *AirPlayClient // waiting for PIN
	rPairing   *RemoteClient
	needPin    string // "airplay" / "remote" / ""

	player     *AirPlayClient
	mirror     *Mirror
	mirroring  bool
	playName   string
	playPath   string
	playGen    int
	restartAt  float64
	playOffset float64 // converted stream started this many seconds into the file
	playTotal  float64 // converted stream: full length of the file
	mirrorQuality int  // settings of the running mirror session (for a restart with a new volume level)
	mirrorAudio   bool

	remote     *RemoteClient
	remoteMu   sync.Mutex
	lastSeen   time.Time
}

func NewApp() *App {
	a := &App{cfg: loadConfig(), devices: map[string]Device{}, lastSeen: time.Now(), restartAt: -1}
	for id, d := range a.cfg.Devices {
		if d.IP != "" {
			a.devices[id] = Device{ID: id, Name: d.Name, IP: d.IP, Port: d.Port, CompanionPort: d.CompanionPort}
		}
	}
	return a
}

func (a *App) Log(s string) {
	tech := strings.HasPrefix(s, "~")
	s = strings.TrimPrefix(s, "~")
	a.mu.Lock()
	a.log = append(a.log, logLine{time.Now().Format("15:04:05"), s, tech})
	if len(a.log) > 2000 {
		a.log = a.log[len(a.log)-2000:]
	}
	a.mu.Unlock()
}

func (a *App) Status(s string) {
	a.mu.Lock()
	a.status = s
	a.mu.Unlock()
	a.Log(s)
}

func (a *App) selected() (Device, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	d, ok := a.devices[a.cfg.Selected]
	return d, ok
}

// ---------------- devices ----------------

func (a *App) Scan() {
	a.mu.Lock()
	if a.scanning {
		a.mu.Unlock()
		return
	}
	a.scanning = true
	a.mu.Unlock()
	defer func() { a.mu.Lock(); a.scanning = false; a.mu.Unlock() }()
	a.Status("Suche Apple TV im WLAN …")
	found := discover(3 * time.Second)
	for _, d := range found {
		a.Log(fmt.Sprintf("Gefunden: %s (%s, %s)", d.Name, d.Model, d.IP))
		a.addDevice(d)
	}
	if len(found) == 0 {
		a.mu.Lock()
		known, busy := len(a.devices) > 0, a.playName != ""
		a.mu.Unlock()
		if known || busy {
			a.Log("Suche: kein Apple TV geantwortet (gespeichertes Gerät wird weiter verwendet)")
		} else {
			a.Status("Kein Apple TV gefunden – gleiches WLAN? Windows-Firewall erlaubt? Sonst „＋ IP“ benutzen.")
		}
		return
	}
	if _, ok := a.selected(); !ok {
		a.Select(found[0].ID)
	}
	a.mu.Lock()
	busy := a.playName != ""
	a.mu.Unlock()
	if d, ok := a.selected(); ok && !busy {
		a.Status("Apple TV bereit: " + d.Name + a.pairHint(d.ID))
	}
}

func (a *App) pairHint(id string) string {
	if a.cfg.Dev(id).Cred == "" {
		return " – bitte einmal koppeln"
	}
	return ""
}

func (a *App) addDevice(d Device) {
	c := a.cfg.Dev(d.ID)
	c.Name, c.IP, c.Port = d.Name, d.IP, d.Port
	if d.CompanionPort > 0 {
		c.CompanionPort = d.CompanionPort
	} else {
		d.CompanionPort = c.CompanionPort
	}
	a.mu.Lock()
	a.devices[d.ID] = d
	a.mu.Unlock()
	a.cfg.Save()
}

func (a *App) AddManual(ip string) error {
	ip = strings.TrimSpace(ip)
	port := 7000
	if h, p, ok := strings.Cut(ip, ":"); ok {
		ip = h
		port, _ = strconv.Atoi(p)
	}
	if ip == "" {
		return errors.New("Bitte IP-Adresse eingeben")
	}
	d := Device{ID: ip, Name: "Apple TV", IP: ip, Port: port}
	a.addDevice(d)
	a.Select(d.ID)
	a.Status("Apple TV manuell hinzugefügt: " + ip + a.pairHint(d.ID))
	return nil
}

func (a *App) Select(id string) {
	a.mu.Lock()
	a.cfg.Selected = id
	a.mu.Unlock()
	a.cfg.Save()
	a.closeRemote()
}

// ---------------- AirPlay pairing ----------------

func (a *App) PairStart() error {
	d, ok := a.selected()
	if !ok {
		return errors.New("Noch kein Apple TV ausgewählt")
	}
	a.Status("Kopplung mit " + d.Name + " …")
	c := NewAirPlayClient(d.IP, d.Port, a.Log)
	if err := c.Connect(); err != nil {
		return err
	}
	if err := c.PairStart(); err != nil {
		c.Close()
		return err
	}
	a.mu.Lock()
	if a.pairing != nil {
		a.pairing.Close()
	}
	a.pairing, a.needPin = c, "airplay"
	a.mu.Unlock()
	a.Status("PIN vom Fernseher eingeben")
	return nil
}

func (a *App) PairFinish(pin string) error {
	a.mu.Lock()
	c := a.pairing
	a.pairing, a.needPin = nil, ""
	a.mu.Unlock()
	if c == nil {
		return errors.New("Kopplung nicht gestartet")
	}
	defer c.Close()
	cr, err := c.PairFinish(pin)
	if err != nil {
		return err
	}
	d, _ := a.selected()
	a.cfg.Dev(d.ID).Cred = cr.Serialize()
	a.cfg.Save()
	a.Status("Gekoppelt mit " + d.Name + " ✓")
	return nil
}

func (a *App) CancelPin() {
	a.mu.Lock()
	if a.pairing != nil {
		a.pairing.Close()
	}
	if a.rPairing != nil {
		a.rPairing.Close()
	}
	a.pairing, a.rPairing, a.needPin = nil, nil, ""
	a.mu.Unlock()
	a.Status("Kopplung abgebrochen")
}

// ---------------- playback ----------------

func (a *App) Play(path string) error { return a.playAt(path, 0, false) }

// playAt starts a file at startSec. restart = same file again (new volume level or seek past the
// converted part): no "Gestoppt" message.
func (a *App) playAt(path string, startSec float64, restart bool) error {
	path = strings.Trim(strings.TrimSpace(path), `"`)
	if st, err := os.Stat(path); err != nil || st.IsDir() {
		return errors.New("Datei nicht gefunden: " + path)
	}
	d, ok := a.selected()
	if !ok {
		return errors.New("Noch kein Apple TV ausgewählt")
	}
	cr := ParseCredentials(a.cfg.Dev(d.ID).Cred)
	if cr == nil {
		return errors.New("Bitte zuerst mit dem Apple TV koppeln")
	}
	a.stopPlayback(restart)
	a.mu.Lock()
	a.playGen++
	gen := a.playGen
	a.playPath, a.playName, a.restartAt = path, filepath.Base(path), -1
	a.playOffset, a.playTotal = startSec, 0
	boost := a.cfg.Boost
	a.mu.Unlock()
	keepAwake(false)
	// MKV, AVI … the Apple TV cannot play directly; with a volume level the sound is processed too.
	if boost > 0 || startSec > 0 || needsConversion(path) {
		go a.runMirror(gen, d, cr, func() (*Mirror, error) { return StartFileStream(path, startSec, boost, a.Log) }, true)
		return nil
	}
	go a.runFile(gen, d, cr, path)
	return nil
}

func (a *App) current(gen int) bool { a.mu.Lock(); defer a.mu.Unlock(); return gen == a.playGen }

func (a *App) runFile(gen int, d Device, cr *Credentials, path string) {
	start := 0.0
	retries := 0
	for a.current(gen) {
		a.Status(fmt.Sprintf("Verbinde mit %s …", d.Name))
		c := NewAirPlayClient(d.IP, d.Port, a.Log)
		err := c.Connect()
		if err == nil {
			err = c.Verify(cr)
		}
		if err != nil {
			c.Close()
			if a.current(gen) {
				a.Status("Fehler: " + err.Error())
				a.mu.Lock()
				a.playName = ""
				a.mu.Unlock()
			}
			return
		}
		urlPath := a.media.SetFile(path)
		url := fmt.Sprintf("http://%s:%d%s", c.LocalIP(), a.media.port, urlPath)
		a.mu.Lock()
		if gen != a.playGen {
			a.mu.Unlock()
			c.Close()
			return
		}
		a.player = c
		a.mu.Unlock()
		if err := c.PlayURL(url, start); err != nil {
			a.Status("Fehler: " + err.Error())
			c.Close()
			a.clearPlayer(gen, c)
			return
		}
		a.Status("Gesendet – Wiedergabe startet gleich …")
		outcome := a.monitor(gen, c, retries < 2)
		a.mu.Lock()
		restart := a.restartAt
		a.restartAt = -1
		a.mu.Unlock()
		if outcome == "stall" {
			retries++
			a.Status("Apple TV hängt beim Laden – versuche es nochmal …")
			c.Stop()
			start = 0
			continue
		}
		if outcome == "restart" && restart >= 0 {
			c.Stop()
			start = restart
			continue
		}
		c.Stop()
		a.clearPlayer(gen, c)
		return
	}
}

func (a *App) clearPlayer(gen int, c *AirPlayClient) {
	a.mu.Lock()
	if a.player == c {
		a.player = nil
	}
	if gen == a.playGen {
		a.playName = ""
	}
	a.mu.Unlock()
}

// monitor watches playback; returns "end", "stall" or "restart".
func (a *App) monitor(gen int, c *AirPlayClient, allowStallRetry bool) string {
	started := false
	t0 := time.Now()
	lastInfo := time.Time{}
	for {
		time.Sleep(500 * time.Millisecond)
		if !a.current(gen) {
			return "end"
		}
		a.mu.Lock()
		restart := a.restartAt >= 0
		a.mu.Unlock()
		if restart {
			return "restart"
		}
		if c.IsLost() {
			a.Status("Verbindung zum Apple TV beendet")
			return "end"
		}
		st, perr, _, _ := c.State()
		if perr != "" {
			a.Status("Apple TV kann die Datei nicht abspielen: " + perr)
			return "end"
		}
		if st == "playing" || st == "paused" {
			if !started {
				a.Status("Läuft auf dem Apple TV ✓")
			}
			started = true
		}
		if started && st == "stopped" {
			a.Status("Wiedergabe beendet")
			return "end"
		}
		if !started && allowStallRetry && time.Since(t0) > 12*time.Second {
			return "stall"
		}
		every := 3 * time.Second
		if started {
			every = 5 * time.Second
		}
		if time.Since(lastInfo) > every {
			lastInfo = time.Now()
			go c.RequestInfo()
		}
	}
}

func (a *App) withPlayer(f func(c *AirPlayClient) error) error {
	a.mu.Lock()
	c := a.player
	a.mu.Unlock()
	if c == nil {
		return errors.New("Es läuft gerade nichts")
	}
	return f(c)
}

func (a *App) Pause() error  { return a.withPlayer(func(c *AirPlayClient) error { a.Status("Pausiert"); return c.SetRate(0) }) }
func (a *App) Resume() error { return a.withPlayer(func(c *AirPlayClient) error { a.Status("Läuft weiter"); return c.SetRate(1) }) }

func (a *App) SeekTo(sec float64) error {
	a.mu.Lock()
	m, file, offset, path := a.mirror, !a.mirroring, a.playOffset, a.playPath
	a.mu.Unlock()
	target := sec
	if m != nil && file {
		// Converted stream: seek inside the part that is ready, otherwise restart ffmpeg there.
		conv := m.converted()
		if sec < offset || (sec > offset+conv-5 && !m.finishedOK()) || sec > offset+conv {
			a.Log(fmt.Sprintf("Springe zu %s (wird vorbereitet)", fmtTime(sec)))
			return a.playAt(path, sec, true)
		}
		sec -= offset
	}
	return a.withPlayer(func(c *AirPlayClient) error { a.Log(fmt.Sprintf("Springe zu %s", fmtTime(target))); return c.Seek(sec) })
}

// SetBoost stores the volume level; a running file restarts at the same position with the new level.
func (a *App) SetBoost(level int) error {
	if level < 0 || level >= len(boostNames) {
		return errors.New("Ungültige Lautstärke-Stufe")
	}
	a.mu.Lock()
	if a.cfg.Boost == level {
		a.mu.Unlock()
		return nil
	}
	a.cfg.Boost = level
	c, mirroring, path, offset, m := a.player, a.mirroring, a.playPath, a.playOffset, a.mirror
	mq, ma := a.mirrorQuality, a.mirrorAudio
	a.mu.Unlock()
	a.cfg.Save()
	if level == 0 {
		a.Log("Ton: Original")
	} else {
		a.Log(fmt.Sprintf("Ton: Stufe %d – %s", level, boostNames[level]))
	}
	if mirroring {
		if !ma {
			return nil // mirroring without sound: nothing to change
		}
		a.Status("Ton wird angepasst – Bild kommt in ein paar Sekunden wieder")
		return a.startMirror(mq, ma, true)
	}
	if c == nil || path == "" {
		return nil
	}
	_, _, pos, _ := c.State()
	if pos < 0 {
		pos = 0
	}
	if m != nil {
		pos += offset
	}
	return a.playAt(path, pos, true)
}

func (a *App) StopPlayback() { a.stopPlayback(false) }

func (a *App) stopPlayback(quiet bool) {
	a.mu.Lock()
	c := a.player
	a.player = nil
	a.playGen++
	wasPlaying := a.playName != ""
	a.playName = ""
	a.mu.Unlock()
	if c != nil {
		c.Stop()
	}
	a.stopMirrorProcess()
	allowSleep()
	if wasPlaying && !quiet {
		a.Status("Gestoppt")
	}
}

func (a *App) stopMirrorProcess() {
	a.mu.Lock()
	m := a.mirror
	a.mirror, a.mirroring = nil, false
	a.mu.Unlock()
	if m != nil {
		a.media.SetLive("", "", false)
		m.Stop()
	}
}

// ---------------- screen mirroring ----------------

func (a *App) StartMirror(quality int, audio bool) error { return a.startMirror(quality, audio, false) }

// startMirror (re)starts mirroring; restart = new volume level, no "Gestoppt" message.
func (a *App) startMirror(quality int, audio bool, restart bool) error {
	d, ok := a.selected()
	if !ok {
		return errors.New("Noch kein Apple TV ausgewählt")
	}
	cr := ParseCredentials(a.cfg.Dev(d.ID).Cred)
	if cr == nil {
		return errors.New("Bitte zuerst mit dem Apple TV koppeln")
	}
	a.stopPlayback(restart)
	a.mu.Lock()
	a.playGen++
	gen := a.playGen
	a.playName, a.mirroring = "Bildschirm wird gespiegelt", true
	a.mirrorQuality, a.mirrorAudio = quality, audio
	boost := a.cfg.Boost
	a.mu.Unlock()
	keepAwake(true)
	go a.runMirror(gen, d, cr, func() (*Mirror, error) { return StartMirror(quality, audio, boost, a.Log) }, false)
	return nil
}

func (a *App) runMirror(gen int, d Device, cr *Credentials, start func() (*Mirror, error), file bool) {
	fail := func(err error) {
		if a.current(gen) {
			a.Status("Fehler: " + err.Error())
			a.StopPlayback()
		}
	}
	if file {
		a.Status("Bereite Datei vor …")
	} else {
		a.Status("Starte Bildschirmaufnahme …")
	}
	m, err := start()
	if err != nil {
		fail(err)
		return
	}
	a.mu.Lock()
	if gen != a.playGen {
		a.mu.Unlock()
		m.Stop()
		return
	}
	a.mirror = m
	if file {
		a.playTotal = m.total
	}
	a.mu.Unlock()
	a.media.SetLive(m.dir, m.token, file)
	if err := m.WaitReady(map[bool]time.Duration{true: 60 * time.Second, false: 15 * time.Second}[file]); err != nil {
		fail(err)
		return
	}
	a.Status(fmt.Sprintf("Verbinde mit %s …", d.Name))
	c := NewAirPlayClient(d.IP, d.Port, a.Log)
	if err := c.Connect(); err != nil {
		c.Close()
		fail(err)
		return
	}
	if err := c.Verify(cr); err != nil {
		c.Close()
		fail(err)
		return
	}
	a.mu.Lock()
	if gen != a.playGen {
		a.mu.Unlock()
		c.Close()
		return
	}
	a.player = c
	a.mu.Unlock()
	url := fmt.Sprintf("http://%s:%d%s", c.LocalIP(), a.media.port, m.Playlist())
	if err := c.PlayURL(url, 0); err != nil {
		fail(err)
		return
	}
	if file {
		a.Status("Gesendet – Wiedergabe startet gleich …")
	} else {
		a.Status("Gesendet – Bild erscheint in ein paar Sekunden")
	}
	started, kicked, resent := false, false, 0
	t0, lastInfo := time.Now(), time.Time{}
	for a.current(gen) {
		time.Sleep(500 * time.Millisecond)
		if m.Exited() && !m.finishedOK() {
			fail(m.exitError())
			return
		}
		if c.IsLost() {
			if a.current(gen) {
				a.Status("Verbindung zum Apple TV beendet")
				a.StopPlayback()
			}
			return
		}
		st, perr, _, _ := c.State()
		if perr != "" {
			fail(errors.New("Apple TV kann den Stream nicht abspielen: " + perr))
			return
		}
		if st == "playing" && !started {
			started = true
			a.Status(map[bool]string{true: "Läuft auf dem Apple TV ✓", false: "Spiegeln läuft ✓"}[file])
		}
		if started && st == "stopped" {
			a.Status(map[bool]string{true: "Wiedergabe beendet", false: "Apple TV hat die Wiedergabe beendet"}[file])
			a.StopPlayback()
			return
		}
		// The Apple TV sometimes parks a fresh live stream in "paused": tell it to play.
		if !started && st == "paused" && !kicked && time.Since(t0) > 2*time.Second {
			kicked = true
			c.SetRate(1)
		}
		if !started && time.Since(t0) > 10*time.Second && resent < 2 {
			resent++
			t0 = time.Now()
			a.Status("Apple TV startet nicht – sende den Stream nochmal …")
			c.PlayURL(fmt.Sprintf("%s?r=%d", url, resent), 0)
		}
		if time.Since(lastInfo) > 10*time.Second {
			lastInfo = time.Now()
			go c.RequestInfo()
		}
	}
}

func fmtTime(sec float64) string {
	if sec < 0 {
		return "–:––"
	}
	t := int(sec)
	if t >= 3600 {
		return fmt.Sprintf("%d:%02d:%02d", t/3600, t/60%60, t%60)
	}
	return fmt.Sprintf("%d:%02d", t/60, t%60)
}

// ---------------- remote control ----------------

func (a *App) closeRemote() {
	a.remoteMu.Lock()
	if a.remote != nil {
		a.remote.Close()
		a.remote = nil
	}
	a.remoteMu.Unlock()
}

func (a *App) companionPort(d Device) int {
	if d.CompanionPort > 0 {
		return d.CompanionPort
	}
	if p := a.cfg.Dev(d.ID).CompanionPort; p > 0 {
		return p
	}
	return 49153
}

// remoteConn returns a ready remote session, connecting if needed. errNeedPair if not paired.
var errNeedPair = errors.New("Fernbedienung noch nicht gekoppelt")

func (a *App) remoteConn() (*RemoteClient, error) {
	a.remoteMu.Lock()
	defer a.remoteMu.Unlock()
	if a.remote != nil && !a.remote.IsClosed() {
		return a.remote, nil
	}
	d, ok := a.selected()
	if !ok {
		return nil, errors.New("Noch kein Apple TV ausgewählt")
	}
	cr := ParseCredentials(a.cfg.Dev(d.ID).RemoteCred)
	if cr == nil {
		return nil, errNeedPair
	}
	r := NewRemoteClient(d.IP, a.companionPort(d), a.Log)
	if err := r.Connect(); err != nil {
		return nil, fmt.Errorf("Fernbedienung: keine Verbindung (%v)", err)
	}
	if err := r.Verify(cr); err != nil {
		r.Close()
		return nil, err
	}
	if err := r.Start(a.cfg.RemoteID, cr); err != nil {
		r.Close()
		return nil, err
	}
	a.remote = r
	return r, nil
}

func (a *App) withRemote(f func(r *RemoteClient) error) error {
	for attempt := 0; attempt < 2; attempt++ {
		r, err := a.remoteConn()
		if err != nil {
			return err
		}
		if err = f(r); err == nil {
			return nil
		}
		a.closeRemote()
		if attempt == 1 {
			return err
		}
	}
	return nil
}

func (a *App) RemotePairStart() error {
	d, ok := a.selected()
	if !ok {
		return errors.New("Noch kein Apple TV ausgewählt")
	}
	a.closeRemote()
	r := NewRemoteClient(d.IP, a.companionPort(d), a.Log)
	if err := r.Connect(); err != nil {
		return fmt.Errorf("Fernbedienung: keine Verbindung (%v)", err)
	}
	if err := r.PairStart(); err != nil {
		r.Close()
		return err
	}
	a.mu.Lock()
	if a.rPairing != nil {
		a.rPairing.Close()
	}
	a.rPairing, a.needPin = r, "remote"
	a.mu.Unlock()
	a.Status("Fernbedienung: PIN vom Fernseher eingeben")
	return nil
}

func (a *App) RemotePairFinish(pin string) error {
	a.mu.Lock()
	r := a.rPairing
	a.rPairing, a.needPin = nil, ""
	a.mu.Unlock()
	if r == nil {
		return errors.New("Kopplung nicht gestartet")
	}
	cr, err := r.PairFinish(pin)
	r.Close()
	if err != nil {
		return err
	}
	d, _ := a.selected()
	a.cfg.Dev(d.ID).RemoteCred = cr.Serialize()
	a.cfg.Save()
	a.Status("Fernbedienung gekoppelt ✓")
	return nil
}

var buttonNames = map[string]int{"up": btnUp, "down": btnDown, "left": btnLeft, "right": btnRight, "menu": btnMenu,
	"select": btnSelect, "home": btnHome, "playpause": btnPlayPause, "volup": btnVolUp, "voldown": btnVolDown,
	"sleep": btnSleep, "wake": btnWake}

func (a *App) Press(name string, hold bool) error {
	b, ok := buttonNames[name]
	if !ok {
		return errors.New("unbekannte Taste")
	}
	return a.withRemote(func(r *RemoteClient) error {
		if hold {
			return r.Hold(b, time.Second)
		}
		return r.Press(b)
	})
}

func (a *App) Apps() ([]TVApp, error) {
	var apps []TVApp
	err := a.withRemote(func(r *RemoteClient) error { var e error; apps, e = r.Apps(); return e })
	return apps, err
}

func (a *App) Launch(id string) error {
	return a.withRemote(func(r *RemoteClient) error { return r.LaunchApp(id) })
}
