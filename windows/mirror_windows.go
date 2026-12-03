//go:build windows

package main

import (
	"bytes"
	"compress/gzip"
	_ "embed"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows/registry"
)

//go:embed ffmpeg/ffmpeg.exe.gz
var ffmpegGz []byte

const ffmpegName = "ffmpeg-4.1.0.exe"

var (
	ole32                       = syscall.NewLazyDLL("ole32.dll")
	procCoInitializeEx          = ole32.NewProc("CoInitializeEx")
	procCoUninitialize          = ole32.NewProc("CoUninitialize")
	procCoCreateInstance        = ole32.NewProc("CoCreateInstance")
	procCoTaskMemFree           = ole32.NewProc("CoTaskMemFree")
	procGetSystemMetrics        = user32.NewProc("GetSystemMetrics")
	procSetDpiAwarenessContext  = user32.NewProc("SetProcessDpiAwarenessContext")
	procSetProcessDPIAware      = user32.NewProc("SetProcessDPIAware")
	procSetThreadExecutionState = kernel32.NewProc("SetThreadExecutionState")
)

func init() {
	// Physical pixels for the screen size (otherwise Windows scaling would shrink the capture).
	if procSetDpiAwarenessContext.Find() == nil {
		procSetDpiAwarenessContext.Call(^uintptr(3)) // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2
	} else {
		procSetProcessDPIAware.Call()
	}
}

// ffmpegPath extracts the bundled ffmpeg once to %LOCALAPPDATA%\ATV Sender.
func ffmpegPath() (string, error) {
	base, err := os.UserCacheDir()
	if err != nil {
		base = os.TempDir()
	}
	dir := filepath.Join(base, "ATV Sender")
	p := filepath.Join(dir, ffmpegName)
	if st, err := os.Stat(p); err != nil || st.Size() < 1<<20 {
		os.MkdirAll(dir, 0o755)
		zr, err := gzip.NewReader(bytes.NewReader(ffmpegGz))
		if err != nil {
			return "", err
		}
		tmp := p + ".tmp"
		f, err := os.Create(tmp)
		if err != nil {
			return "", err
		}
		if _, err := io.Copy(f, zr); err != nil {
			f.Close()
			return "", err
		}
		f.Close()
		if err := os.Rename(tmp, p); err != nil {
			return "", err
		}
	}
	// Let ffmpeg see the screen in physical pixels too (compatibility flag "high DPI aware").
	if k, _, err := registry.CreateKey(registry.CURRENT_USER, `Software\Microsoft\Windows NT\CurrentVersion\AppCompatFlags\Layers`, registry.SET_VALUE); err == nil {
		k.SetStringValue(p, "~ HIGHDPIAWARE")
		k.Close()
	}
	return p, nil
}

func videoInputArgs() []string {
	w, _, _ := procGetSystemMetrics.Call(0) // SM_CXSCREEN (primary monitor)
	h, _, _ := procGetSystemMetrics.Call(1)
	args := []string{"-thread_queue_size", "512", "-f", "gdigrab", "-framerate", "30", "-draw_mouse", "1"}
	if w > 0 && h > 0 {
		args = append(args, "-offset_x", "0", "-offset_y", "0", "-video_size", fmt.Sprintf("%dx%d", w&^1, h&^1))
	}
	return append(args, "-i", "desktop")
}

func hideWindow(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000} // CREATE_NO_WINDOW
}

// keepAwake stops Windows from sleeping (and, while mirroring, from turning the display off).
func keepAwake(display bool) {
	flags := uintptr(0x80000000 | 0x00000001) // ES_CONTINUOUS | ES_SYSTEM_REQUIRED
	if display {
		flags |= 0x00000002 // ES_DISPLAY_REQUIRED
	}
	procSetThreadExecutionState.Call(flags)
}

func allowSleep() { procSetThreadExecutionState.Call(0x80000000) }

// ---------------- WASAPI loopback (system sound) ----------------

type guid struct {
	d1     uint32
	d2, d3 uint16
	d4     [8]byte
}

func mkGUID(d1 uint32, d2, d3 uint16, d4 ...byte) guid {
	g := guid{d1: d1, d2: d2, d3: d3}
	copy(g.d4[:], d4)
	return g
}

var (
	clsidMMDeviceEnumerator = mkGUID(0xBCDE0395, 0xE52F, 0x467C, 0x8E, 0x3D, 0xC4, 0x57, 0x92, 0x91, 0x69, 0x2E)
	iidIMMDeviceEnumerator  = mkGUID(0xA95664D2, 0x9614, 0x4F35, 0xA7, 0x46, 0xDE, 0x8D, 0xB6, 0x36, 0x17, 0xE6)
	iidIAudioClient         = mkGUID(0x1CB9AD4C, 0xDBFA, 0x4C32, 0xB1, 0x78, 0xC2, 0xF5, 0x68, 0xA7, 0x03, 0xB2)
	iidIAudioCaptureClient  = mkGUID(0xC8ADBD64, 0xE71E, 0x48A0, 0xA4, 0xDE, 0x18, 0x5C, 0x39, 0x5C, 0xD3, 0x17)
	subtypeFloat            = mkGUID(0x00000003, 0x0000, 0x0010, 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71)
)

type waveFormatEx struct {
	formatTag      uint16
	channels       uint16
	samplesPerSec  uint32
	avgBytesPerSec uint32
	blockAlign     uint16
	bitsPerSample  uint16
	cbSize         uint16
}


// vcall calls method idx of a COM object.
func vcall(obj uintptr, idx int, args ...uintptr) uintptr {
	vtbl := *(*uintptr)(unsafe.Pointer(obj))
	fn := *(*uintptr)(unsafe.Pointer(vtbl + uintptr(idx)*unsafe.Sizeof(uintptr(0))))
	r, _, _ := syscall.SyscallN(fn, append([]uintptr{obj}, args...)...)
	return r
}

type loopback struct {
	enum, dev, client, capture uintptr
	format                     uintptr
	channels, bits             int
	float                      bool
}

func (l *loopback) release() {
	for _, o := range []uintptr{l.capture, l.client, l.dev, l.enum} {
		if o != 0 {
			vcall(o, 2)
		}
	}
	if l.format != 0 {
		procCoTaskMemFree.Call(l.format)
	}
}

func openLoopback() (*loopback, uint32, error) {
	l := &loopback{}
	if r, _, _ := procCoCreateInstance.Call(uintptr(unsafe.Pointer(&clsidMMDeviceEnumerator)), 0, 0x17,
		uintptr(unsafe.Pointer(&iidIMMDeviceEnumerator)), uintptr(unsafe.Pointer(&l.enum))); r != 0 {
		return nil, 0, fmt.Errorf("Audio-Geräte nicht verfügbar (0x%x)", r)
	}
	if r := vcall(l.enum, 4, 0, 0, uintptr(unsafe.Pointer(&l.dev))); r != 0 { // GetDefaultAudioEndpoint(eRender, eConsole)
		l.release()
		return nil, 0, fmt.Errorf("kein Wiedergabegerät (0x%x)", r)
	}
	if r := vcall(l.dev, 3, uintptr(unsafe.Pointer(&iidIAudioClient)), 0x17, 0, uintptr(unsafe.Pointer(&l.client))); r != 0 {
		l.release()
		return nil, 0, fmt.Errorf("Audio-Client nicht verfügbar (0x%x)", r)
	}
	if r := vcall(l.client, 8, uintptr(unsafe.Pointer(&l.format))); r != 0 { // GetMixFormat
		l.release()
		return nil, 0, fmt.Errorf("Audio-Format unbekannt (0x%x)", r)
	}
	wf := (*waveFormatEx)(unsafe.Pointer(l.format))
	l.channels, l.bits = int(wf.channels), int(wf.bitsPerSample)
	l.float = wf.formatTag == 3
	if wf.formatTag == 0xFFFE && wf.cbSize >= 22 {
		// WAVEFORMATEX is byte-packed (18 bytes): Samples@18, dwChannelMask@20, SubFormat@24
		l.float = *(*guid)(unsafe.Pointer(l.format + 24)) == subtypeFloat
	}
	if !(l.float && l.bits == 32) && !(!l.float && (l.bits == 16 || l.bits == 32)) || l.channels < 1 {
		l.release()
		return nil, 0, fmt.Errorf("Audio-Format nicht unterstützt (%d Bit)", l.bits)
	}
	// AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK, 200 ms buffer
	if r := vcall(l.client, 3, 0, 0x00020000, 2000000, 0, l.format, 0); r != 0 {
		l.release()
		return nil, 0, fmt.Errorf("Ton-Aufnahme nicht möglich (0x%x)", r)
	}
	if r := vcall(l.client, 14, uintptr(unsafe.Pointer(&iidIAudioCaptureClient)), uintptr(unsafe.Pointer(&l.capture))); r != 0 {
		l.release()
		return nil, 0, fmt.Errorf("Ton-Aufnahme nicht möglich (0x%x)", r)
	}
	return l, wf.samplesPerSec, nil
}

// audioRate returns the system mix rate (0 if sound cannot be captured).
func audioRate() int {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	procCoInitializeEx.Call(0, 0)
	defer procCoUninitialize.Call()
	l, rate, err := openLoopback()
	if err != nil {
		return 0
	}
	l.release()
	return int(rate)
}

func captureAudio(w io.Writer, rate int, stop chan struct{}, log func(string)) error {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	procCoInitializeEx.Call(0, 0) // COINIT_MULTITHREADED
	defer procCoUninitialize.Call()
	l, r, err := openLoopback()
	if err != nil {
		return err
	}
	defer l.release()
	if int(r) != rate {
		return errors.New("Audio-Format hat sich geändert")
	}
	if hr := vcall(l.client, 10); hr != 0 { // Start
		return fmt.Errorf("Ton-Aufnahme startet nicht (0x%x)", hr)
	}
	defer vcall(l.client, 11) // Stop
	log("~Ton-Aufnahme aktiv (" + fmt.Sprint(rate) + " Hz)")
	p := newPacedAudio(w, rate, log)
	defer p.close()
	t := time.NewTicker(10 * time.Millisecond)
	defer t.Stop()
	bytesPerSample := l.bits / 8
	frameSize := bytesPerSample * l.channels
	for {
		select {
		case <-stop:
			return nil
		case <-t.C:
		}
		for {
			var next uint32
			if hr := vcall(l.capture, 5, uintptr(unsafe.Pointer(&next))); hr != 0 {
				return fmt.Errorf("Ton-Aufnahme unterbrochen (0x%x)", hr)
			}
			if next == 0 {
				break
			}
			var data uintptr
			var frames, flags uint32
			if hr := vcall(l.capture, 3, uintptr(unsafe.Pointer(&data)), uintptr(unsafe.Pointer(&frames)), uintptr(unsafe.Pointer(&flags)), 0, 0); hr != 0 {
				return fmt.Errorf("Ton-Aufnahme unterbrochen (0x%x)", hr)
			}
			out := make([]byte, int(frames)*8)
			if flags&2 == 0 && data != 0 { // not AUDCLNT_BUFFERFLAGS_SILENT
				src := unsafe.Slice((*byte)(unsafe.Pointer(data)), int(frames)*frameSize)
				for i := 0; i < int(frames); i++ {
					fr := src[i*frameSize:]
					left := sample(fr, 0, l)
					right := left
					if l.channels > 1 {
						right = sample(fr, bytesPerSample, l)
					}
					binary.LittleEndian.PutUint32(out[i*8:], math.Float32bits(left))
					binary.LittleEndian.PutUint32(out[i*8+4:], math.Float32bits(right))
				}
			}
			vcall(l.capture, 4, uintptr(frames)) // ReleaseBuffer
			p.push(out)
		}
		p.padSilence()
	}
}

func sample(b []byte, off int, l *loopback) float32 {
	switch {
	case l.float:
		return math.Float32frombits(binary.LittleEndian.Uint32(b[off:]))
	case l.bits == 16:
		return float32(int16(binary.LittleEndian.Uint16(b[off:]))) / 32768
	default:
		return float32(int32(binary.LittleEndian.Uint32(b[off:]))) / 2147483648
	}
}
