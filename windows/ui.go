package main

import (
	_ "embed"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"os"
	"strings"
	"time"
)

//go:embed ui.html
var uiHTML []byte

type apiReq struct {
	ID     string  `json:"id"`
	IP     string  `json:"ip"`
	PIN    string  `json:"pin"`
	Path   string  `json:"path"`
	Sec    float64 `json:"sec"`
	Button string  `json:"button"`
	Hold   bool    `json:"hold"`
	Quality int    `json:"quality"`
	Audio  bool    `json:"audio"`
	Level  int     `json:"level"`
}

func (a *App) stateJSON() map[string]any {
	a.mu.Lock()
	a.lastSeen = time.Now()
	devs := make([]map[string]any, 0, len(a.devices))
	for _, d := range a.devices {
		devs = append(devs, map[string]any{"id": d.ID, "name": d.Name, "ip": d.IP})
	}
	sel := a.cfg.Selected
	logCopy := append([]logLine(nil), a.log...)
	status, needPin, scanning := a.status, a.needPin, a.scanning
	player, playName, mirroring := a.player, a.playName, a.mirroring
	converted, offset, total := a.mirror != nil && !a.mirroring, a.playOffset, a.playTotal
	boost := a.cfg.Boost
	a.mu.Unlock()
	paired := sel != "" && a.cfg.Dev(sel).Cred != ""
	remotePaired := sel != "" && a.cfg.Dev(sel).RemoteCred != ""
	var playing map[string]any
	if playName != "" {
		playing = map[string]any{"name": playName, "state": "loading", "pos": -1.0, "dur": -1.0, "mirror": mirroring}
		if player != nil {
			st, _, pos, dur := player.State()
			if st != "" {
				playing["state"] = st
			}
			if converted { // show the position in the whole file, not in the converted part
				if pos >= 0 {
					pos += offset
				}
				if total > 0 {
					dur = total
				}
			}
			playing["pos"], playing["dur"] = pos, dur
		}
	}
	return map[string]any{"devices": devs, "selected": sel, "paired": paired, "remotePaired": remotePaired,
		"status": status, "needPin": needPin, "scanning": scanning, "log": logCopy, "playing": playing,
		"version": appVersion, "boost": boost, "boostNames": boostNames}
}

func (a *App) handler(uiPort int) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		w.Write(uiHTML)
	})
	mux.HandleFunc("/api/ping", func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("atvsender")) })
	mux.HandleFunc("/api/state", func(w http.ResponseWriter, r *http.Request) { writeJSON(w, a.stateJSON()) })
	post := func(path string, f func(q apiReq) (any, error)) {
		mux.HandleFunc(path, func(w http.ResponseWriter, r *http.Request) {
			if r.Method != http.MethodPost || r.Header.Get("X-ATV") != "1" {
				http.Error(w, "forbidden", http.StatusForbidden)
				return
			}
			var q apiReq
			json.NewDecoder(r.Body).Decode(&q)
			res, err := f(q)
			out := map[string]any{"ok": err == nil}
			if err != nil {
				out["error"] = err.Error()
				if errors.Is(err, errNeedPair) {
					out["needPair"] = true
				}
			}
			if res != nil {
				out["data"] = res
			}
			writeJSON(w, out)
		})
	}
	post("/api/scan", func(q apiReq) (any, error) { go a.Scan(); return nil, nil })
	post("/api/select", func(q apiReq) (any, error) { a.Select(q.ID); return nil, nil })
	post("/api/manual", func(q apiReq) (any, error) { return nil, a.AddManual(q.IP) })
	post("/api/pair/start", func(q apiReq) (any, error) { return nil, a.PairStart() })
	post("/api/pair/finish", func(q apiReq) (any, error) {
		a.mu.Lock()
		kind := a.needPin
		a.mu.Unlock()
		if kind == "remote" {
			return nil, a.RemotePairFinish(q.PIN)
		}
		return nil, a.PairFinish(q.PIN)
	})
	post("/api/pair/cancel", func(q apiReq) (any, error) { a.CancelPin(); return nil, nil })
	post("/api/browse", func(q apiReq) (any, error) {
		a.Log("~Dateiauswahl geöffnet")
		p, err := openFileDialog()
		if err != nil || p == "" {
			if err == nil {
				a.Log("~Dateiauswahl abgebrochen")
			}
			return nil, err
		}
		a.Log("Ausgewählt: " + p)
		return p, a.Play(p)
	})
	post("/api/play", func(q apiReq) (any, error) { return nil, a.Play(q.Path) })
	post("/api/boost", func(q apiReq) (any, error) { return nil, a.SetBoost(q.Level) })
	post("/api/mirror", func(q apiReq) (any, error) { return nil, a.StartMirror(q.Quality, q.Audio) })
	post("/api/pause", func(q apiReq) (any, error) { return nil, a.Pause() })
	post("/api/resume", func(q apiReq) (any, error) { return nil, a.Resume() })
	post("/api/stop", func(q apiReq) (any, error) { a.StopPlayback(); return nil, nil })
	post("/api/seek", func(q apiReq) (any, error) { return nil, a.SeekTo(q.Sec) })
	post("/api/remote/press", func(q apiReq) (any, error) { return nil, a.Press(q.Button, q.Hold) })
	post("/api/remote/apps", func(q apiReq) (any, error) { return a.Apps() })
	post("/api/remote/launch", func(q apiReq) (any, error) { return nil, a.Launch(q.ID) })
	post("/api/remote/pair/start", func(q apiReq) (any, error) { return nil, a.RemotePairStart() })
	post("/api/quit", func(q apiReq) (any, error) {
		go func() { time.Sleep(300 * time.Millisecond); a.StopPlayback(); os.Exit(0) }()
		return nil, nil
	})
	// Only answer requests addressed to our loopback address (protects against DNS rebinding).
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		host, _, _ := net.SplitHostPort(r.Host)
		if host != "127.0.0.1" && !strings.EqualFold(host, "localhost") {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		mux.ServeHTTP(w, r)
	})
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	json.NewEncoder(w).Encode(v)
}
