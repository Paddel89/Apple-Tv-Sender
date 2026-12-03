package main

import (
	"bufio"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// Mirror captures the screen (+ system sound) with ffmpeg into a live HLS stream that the Apple TV plays.
type Mirror struct {
	cmd       *exec.Cmd
	dir       string
	token     string
	stopAudio chan struct{}
	audioDone chan struct{}
	exited    chan struct{}
	exitErr   string
	total     float64 // converted files: full length in seconds (0 = unknown)
	mu        sync.Mutex
	log       func(string)
}

func (m *Mirror) Playlist() string { return "/live-" + m.token + ".m3u8" }

// mirrorGainDB is the volume change for a level while mirroring: level 4 "normal" = unchanged,
// each level ±3 dB (level 8 = +12 dB). A plain gain + limiter adds only ~5 ms, so picture and sound
// stay in sync (loudnorm as for files would delay the sound by about 3 s).
func mirrorGainDB(level int) int { return (level - 4) * 3 }

// StartMirror launches ffmpeg; quality 0 = 720p, 1 = 1080p; boost = volume level 0–8 (0 = original).
func StartMirror(quality int, withAudio bool, boost int, log func(string)) (*Mirror, error) {
	ff, err := ffmpegPath()
	if err != nil {
		return nil, err
	}
	m := &Mirror{token: fmt.Sprintf("%x", time.Now().UnixNano()&0xffffffffff), log: log, exited: make(chan struct{})}
	m.dir, err = os.MkdirTemp("", "atvsender-live-")
	if err != nil {
		return nil, err
	}
	w, h, vb := 1280, 720, "4M"
	if quality == 1 {
		w, h, vb = 1920, 1080, "8M"
	}
	args := []string{"-hide_banner", "-loglevel", "warning", "-nostats"}
	args = append(args, videoInputArgs()...)
	rate := 0
	var stdin io.WriteCloser
	if withAudio {
		rate = audioRate()
		if rate > 0 {
			args = append(args, "-thread_queue_size", "1024", "-f", "f32le", "-ar", fmt.Sprint(rate), "-ac", "2", "-i", "pipe:0")
		}
	}
	args = append(args, "-map", "0:v")
	if rate > 0 {
		args = append(args, "-map", "1:a", "-c:a", "aac", "-b:a", "160k")
		if g := mirrorGainDB(boost); boost > 0 && g != 0 {
			af := fmt.Sprintf("volume=%ddB", g)
			if g > 0 {
				af += ",alimiter=limit=0.9:attack=5:release=50:level=false"
			}
			args = append(args, "-af", af)
		}
	}
	args = append(args,
		"-vf", fmt.Sprintf("scale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:(ow-iw)/2:(oh-ih)/2,format=yuv420p", w, h, w, h),
		"-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-profile:v", "main",
		"-b:v", vb, "-maxrate", vb, "-bufsize", "2M", "-g", "30", "-keyint_min", "30", "-sc_threshold", "0",
		"-force_key_frames", "expr:gte(t,n_forced*1)",
		"-f", "hls", "-hls_time", "1", "-hls_list_size", "4", "-hls_flags", "delete_segments+temp_file",
		"-hls_segment_filename", filepath.Join(m.dir, "s"+m.token+"-%d.ts"),
		filepath.Join(m.dir, "live-"+m.token+".m3u8"))
	m.cmd = exec.Command(ff, args...)
	hideWindow(m.cmd)
	if rate > 0 {
		if stdin, err = m.cmd.StdinPipe(); err != nil {
			return nil, err
		}
	}
	stderr, _ := m.cmd.StderrPipe()
	if err := m.cmd.Start(); err != nil {
		os.RemoveAll(m.dir)
		return nil, fmt.Errorf("Bildschirmaufnahme konnte nicht starten: %v", err)
	}
	vol := ""
	if rate > 0 && boost > 0 {
		vol = fmt.Sprintf(", Lautstärke Stufe %d – %s (%+d dB)", boost, boostNames[boost], mirrorGainDB(boost))
	}
	log(fmt.Sprintf("Bildschirmaufnahme läuft (%dx%d%s%s)", w, h, map[bool]string{true: ", mit Ton", false: ", ohne Ton"}[rate > 0], vol))
	go func() {
		s := bufio.NewScanner(stderr)
		n := 0
		for s.Scan() {
			line := strings.TrimSpace(s.Text())
			if line == "" || n > 40 {
				continue
			}
			n++
			m.mu.Lock()
			m.exitErr = line
			m.mu.Unlock()
			log("~ffmpeg: " + line)
		}
	}()
	go func() { m.cmd.Wait(); close(m.exited) }()
	if rate > 0 {
		m.stopAudio, m.audioDone = make(chan struct{}), make(chan struct{})
		go func() {
			defer close(m.audioDone)
			defer stdin.Close()
			if err := captureAudio(stdin, rate, m.stopAudio, log); err != nil {
				log("Ton-Aufnahme: " + err.Error())
			}
		}()
	}
	return m, nil
}

// WaitReady waits until the playlist lists at least two segments.
func (m *Mirror) WaitReady(timeout time.Duration) error {
	until := time.Now().Add(timeout)
	for time.Now().Before(until) {
		select {
		case <-m.exited:
			if _, err := os.Stat(filepath.Join(m.dir, "live-"+m.token+".m3u8")); err == nil && m.finishedOK() {
				return nil // short file, already fully converted
			}
			return m.exitError()
		default:
		}
		if b, err := os.ReadFile(filepath.Join(m.dir, "live-"+m.token+".m3u8")); err == nil && strings.Count(string(b), "#EXTINF") >= 2 {
			return nil
		}
		time.Sleep(200 * time.Millisecond)
	}
	return errors.New("Bildschirmaufnahme liefert kein Bild")
}

func (m *Mirror) exitError() error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.exitErr != "" {
		return errors.New("Bildschirmaufnahme beendet: " + m.exitErr)
	}
	return errors.New("Bildschirmaufnahme beendet")
}

func (m *Mirror) Exited() bool {
	select {
	case <-m.exited:
		return true
	default:
		return false
	}
}

func (m *Mirror) Stop() {
	if m.stopAudio != nil {
		close(m.stopAudio)
		<-m.audioDone
		m.stopAudio = nil
	}
	if m.cmd != nil && m.cmd.Process != nil {
		m.cmd.Process.Kill()
		<-m.exited
	}
	os.RemoveAll(m.dir)
}

// pacedAudio writes captured stereo float32 frames and pads silence so the stream stays real-time
// (system loopback delivers nothing while no sound plays).
type pacedAudio struct {
	w       io.Writer
	rate    int
	start   time.Time
	written int64
	queue   chan []byte
	dropped bool
	log     func(string)
}

func newPacedAudio(w io.Writer, rate int, log func(string)) *pacedAudio {
	p := &pacedAudio{w: w, rate: rate, start: time.Now(), queue: make(chan []byte, 400), log: log}
	go func() {
		for b := range p.queue {
			if _, err := p.w.Write(b); err != nil {
				for range p.queue {
				}
				return
			}
		}
	}()
	return p
}

func (p *pacedAudio) push(b []byte) {
	p.written += int64(len(b) / 8)
	select {
	case p.queue <- b:
	default:
		if !p.dropped {
			p.dropped = true
			p.log("~Ton: Puffer voll, verwerfe Daten")
		}
	}
}

// padSilence fills up to real time if more than 40 ms are missing.
func (p *pacedAudio) padSilence() {
	expected := int64(time.Since(p.start).Seconds() * float64(p.rate))
	missing := expected - p.written
	if missing > int64(p.rate)/25 {
		p.push(make([]byte, missing*8))
	}
}

func (p *pacedAudio) close() { close(p.queue) }
