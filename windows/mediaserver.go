package main

import (
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// MediaServer serves one local file over HTTP (with Range support) so the Apple TV can stream and seek.
type MediaServer struct {
	mu       sync.Mutex
	path     string
	token    string
	requests int
	log      func(string)
	srv      *http.Server
	port     int
	liveDir   string
	liveToken string
	liveFromStart bool
}

// SetLive serves an ffmpeg HLS directory (playlist live-<token>.m3u8, segments s<token>-N.ts).
// fromStart marks a converted file: the Apple TV must start at the beginning, not at the live edge.
func (m *MediaServer) SetLive(dir, token string, fromStart bool) {
	m.mu.Lock()
	m.liveDir, m.liveToken, m.liveFromStart = dir, token, fromStart
	m.mu.Unlock()
}

var mimeTypes = map[string]string{
	".mp4": "video/mp4", ".m4v": "video/x-m4v", ".mov": "video/quicktime", ".ts": "video/mp2t",
	".mp3": "audio/mpeg", ".m4a": "audio/mp4", ".aac": "audio/aac", ".wav": "audio/wav", ".aif": "audio/aiff", ".aiff": "audio/aiff",
	".flac": "audio/flac", ".mkv": "video/x-matroska", ".webm": "video/webm", ".avi": "video/x-msvideo",
}

func NewMediaServer(log func(string)) (*MediaServer, error) {
	m := &MediaServer{log: log}
	ln, err := net.Listen("tcp4", ":7100")
	if err != nil {
		if ln, err = net.Listen("tcp4", ":0"); err != nil {
			return nil, err
		}
	}
	m.port = ln.Addr().(*net.TCPAddr).Port
	m.srv = &http.Server{Handler: m, ReadHeaderTimeout: 30 * time.Second}
	go m.srv.Serve(ln)
	return m, nil
}

// SetFile makes path available under a fresh URL path and returns it.
func (m *MediaServer) SetFile(path string) string {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.path = path
	m.token = fmt.Sprintf("%x", time.Now().UnixNano())
	m.requests = 0
	return "/media-" + m.token + strings.ToLower(filepath.Ext(path))
}

func (m *MediaServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	m.mu.Lock()
	liveDir, liveToken, fromStart := m.liveDir, m.liveToken, m.liveFromStart
	m.mu.Unlock()
	if liveDir != "" {
		name := strings.TrimPrefix(r.URL.Path, "/")
		if name == "live-"+liveToken+".m3u8" || (strings.HasPrefix(name, "s"+liveToken+"-") && strings.HasSuffix(name, ".ts") && !strings.ContainsAny(name, `/\`)) {
			b, err := os.ReadFile(filepath.Join(liveDir, name))
			if err != nil {
				http.NotFound(w, r)
				return
			}
			if strings.HasSuffix(name, ".m3u8") {
				if fromStart && !strings.Contains(string(b), "#EXT-X-START") {
					b = []byte(strings.Replace(string(b), "#EXTM3U\n", "#EXTM3U\n#EXT-X-START:TIME-OFFSET=0,PRECISE=YES\n", 1))
				}
				w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
			} else {
				w.Header().Set("Content-Type", "video/mp2t")
			}
			w.Header().Set("Cache-Control", "no-cache")
			w.Write(b)
			return
		}
	}
	m.mu.Lock()
	path, token := m.path, m.token
	m.requests++
	n := m.requests
	m.mu.Unlock()
	if path == "" || !strings.HasPrefix(r.URL.Path, "/media-"+token) {
		http.NotFound(w, r)
		return
	}
	if n <= 3 {
		m.log("~Apple TV lädt Datei" + map[bool]string{true: " (" + r.Header.Get("Range") + ")", false: ""}[r.Header.Get("Range") != ""])
	}
	f, err := os.Open(path)
	if err != nil {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		http.Error(w, "error", http.StatusInternalServerError)
		return
	}
	if t, ok := mimeTypes[strings.ToLower(filepath.Ext(path))]; ok {
		w.Header().Set("Content-Type", t)
	}
	http.ServeContent(w, r, filepath.Base(path), st.ModTime(), f)
}
