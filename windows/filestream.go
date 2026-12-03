package main

import (
	"bufio"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

// Formats the Apple TV plays directly over AirPlay. Everything else (MKV, AVI, WebM, FLAC …) is
// repackaged by ffmpeg into an HLS stream on the fly.
var nativeExt = map[string]bool{
	".mp4": true, ".m4v": true, ".mov": true, ".ts": true,
	".mp3": true, ".m4a": true, ".aac": true, ".wav": true, ".aif": true, ".aiff": true,
}

// needsConversion decides by extension and, for MP4/MOV/TS, by the codecs inside
// (e.g. HEVC/x265, MPEG-2 or DTS in an MP4 or TS file cannot be played directly either).
func needsConversion(path string) bool {
	ext := strings.ToLower(filepath.Ext(path))
	if !nativeExt[ext] {
		return true
	}
	if ext != ".mp4" && ext != ".m4v" && ext != ".mov" && ext != ".ts" {
		return false // plain audio formats the Apple TV knows
	}
	ff, err := ffmpegPath()
	if err != nil {
		return false
	}
	videos, audios := probeFile(ff, path)
	if len(videos) > 0 && !videoCopyable(videos[0]) {
		return true
	}
	if len(audios) > 0 && !audioCopyable(audios[0]) {
		return true
	}
	return false
}

func videoCopyable(v probeStream) bool {
	return v.codec == "h264" && strings.Contains(v.line, "yuv420p") && !strings.Contains(v.line, "yuv420p10")
}

func audioCopyable(a probeStream) bool {
	return a.codec == "aac" || a.codec == "ac3" || a.codec == "eac3" || a.codec == "mp3"
}

type probeStream struct {
	index int // index among streams of the same kind (for -map 0:v:N / 0:a:N)
	codec string
	lang  string
	line  string
}

var streamRe = regexp.MustCompile(`Stream #0:\d+(?:\[[^\]]*\])?(?:\(([a-z]{3})\))?: (Video|Audio): ([a-z0-9_]+)`)

// probeFile lists the video and audio streams of a file using "ffmpeg -i".
func probeFile(ff, path string) (videos, audios []probeStream) {
	cmd := exec.Command(ff, "-hide_banner", "-i", path)
	hideWindow(cmd)
	out, _ := cmd.CombinedOutput() // exits with an error because no output is given
	s := bufio.NewScanner(strings.NewReader(string(out)))
	for s.Scan() {
		line := s.Text()
		m := streamRe.FindStringSubmatch(line)
		if m == nil {
			continue
		}
		ps := probeStream{codec: m[3], lang: m[1], line: line}
		if m[2] == "Video" {
			if strings.Contains(line, "attached pic") {
				continue
			}
			ps.index = len(videos)
			videos = append(videos, ps)
		} else {
			ps.index = len(audios)
			audios = append(audios, ps)
		}
	}
	return
}

// StartFileStream converts a file the Apple TV cannot play itself into an HLS stream.
// H.264 video is copied unchanged (fast); other video is re-encoded.
func StartFileStream(path string, log func(string)) (*Mirror, error) {
	ff, err := ffmpegPath()
	if err != nil {
		return nil, err
	}
	videos, audios := probeFile(ff, path)
	if len(videos) == 0 && len(audios) == 0 {
		return nil, fmt.Errorf("Datei kann nicht gelesen werden: %s", filepath.Base(path))
	}
	m := &Mirror{token: fmt.Sprintf("%x", time.Now().UnixNano()&0xffffffffff), log: log, exited: make(chan struct{})}
	m.dir, err = os.MkdirTemp("", "atvsender-file-")
	if err != nil {
		return nil, err
	}
	args := []string{"-hide_banner", "-loglevel", "error", "-nostats", "-i", path, "-sn", "-dn"}
	desc := []string{}
	if len(videos) > 0 {
		v := videos[0]
		args = append(args, "-map", fmt.Sprintf("0:v:%d", v.index))
		if videoCopyable(v) {
			args = append(args, "-c:v", "copy")
			desc = append(desc, "Bild unverändert")
		} else {
			args = append(args, "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-profile:v", "high", "-level", "4.1",
				"-vf", "scale='min(1920,iw)':-2,format=yuv420p")
			desc = append(desc, "Bild wird umgewandelt ("+v.codec+")")
		}
	}
	if len(audios) > 0 {
		a := audios[0]
		for _, x := range audios { // prefer a German track
			if x.lang == "ger" || x.lang == "deu" {
				a = x
				break
			}
		}
		args = append(args, "-map", fmt.Sprintf("0:a:%d", a.index))
		switch {
		case audioCopyable(a):
			args = append(args, "-c:a", "copy")
		case strings.Contains(a.line, "5.1") || strings.Contains(a.line, "7.1"):
			args = append(args, "-c:a", "ac3", "-b:a", "640k", "-ac", "6")
		default:
			args = append(args, "-c:a", "aac", "-b:a", "192k", "-ac", "2")
		}
		lang := a.lang
		if lang == "" {
			lang = "Spur 1"
		}
		desc = append(desc, "Ton: "+lang+" ("+a.codec+")")
	}
	args = append(args,
		"-f", "hls", "-hls_time", "6", "-hls_list_size", "0", "-hls_playlist_type", "event",
		"-hls_segment_filename", filepath.Join(m.dir, "s"+m.token+"-%d.ts"),
		filepath.Join(m.dir, "live-"+m.token+".m3u8"))
	m.cmd = exec.Command(ff, args...)
	hideWindow(m.cmd)
	stderr, _ := m.cmd.StderrPipe()
	if err := m.cmd.Start(); err != nil {
		os.RemoveAll(m.dir)
		return nil, fmt.Errorf("Umwandlung konnte nicht starten: %v", err)
	}
	log("Datei wird für den Apple TV umgepackt: " + strings.Join(desc, ", "))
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
	return m, nil
}

// finishedOK reports whether ffmpeg finished the whole file without error.
func (m *Mirror) finishedOK() bool {
	select {
	case <-m.exited:
		return m.cmd.ProcessState != nil && m.cmd.ProcessState.Success()
	default:
		return false
	}
}
