//go:build !windows

package main

import (
	"encoding/binary"
	"io"
	"math"
	"os/exec"
	"time"
)

// Test implementation for non-Windows systems: synthetic picture and tone.

func ffmpegPath() (string, error) { return exec.LookPath("ffmpeg") }

func videoInputArgs() []string {
	return []string{"-re", "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30"}
}

func audioRate() int { return 48000 }

func hideWindow(cmd *exec.Cmd) {}

func keepAwake(display bool) {}

func allowSleep() {}

func captureAudio(w io.Writer, rate int, stop chan struct{}, log func(string)) error {
	p := newPacedAudio(w, rate, log)
	defer p.close()
	t := time.NewTicker(10 * time.Millisecond)
	defer t.Stop()
	phase := 0.0
	for {
		select {
		case <-stop:
			return nil
		case <-t.C:
			n := rate / 100
			b := make([]byte, n*8)
			for i := 0; i < n; i++ {
				v := float32(0.2 * math.Sin(phase))
				phase += 2 * math.Pi * 440 / float64(rate)
				binary.LittleEndian.PutUint32(b[i*8:], math.Float32bits(v))
				binary.LittleEndian.PutUint32(b[i*8+4:], math.Float32bits(v))
			}
			p.push(b)
			p.padSilence()
		}
	}
}
