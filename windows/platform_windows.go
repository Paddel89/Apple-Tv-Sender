//go:build windows

package main

import (
	"errors"
	"os/exec"
	"runtime"
	"sync"
	"syscall"
	"unicode/utf16"
	"unsafe"
)

var dialogMu sync.Mutex // only one file dialog at a time

var (
	comdlg32                 = syscall.NewLazyDLL("comdlg32.dll")
	user32                   = syscall.NewLazyDLL("user32.dll")
	kernel32                 = syscall.NewLazyDLL("kernel32.dll")
	procGetOpenFileNameW     = comdlg32.NewProc("GetOpenFileNameW")
	procCommDlgExtendedError = comdlg32.NewProc("CommDlgExtendedError")
	procMessageBoxW          = user32.NewProc("MessageBoxW")
	procGetParent            = user32.NewProc("GetParent")
	procSetForegroundWindow  = user32.NewProc("SetForegroundWindow")
	procBringWindowToTop     = user32.NewProc("BringWindowToTop")
	procGetForegroundWindow  = user32.NewProc("GetForegroundWindow")
	procGetWindowThreadPID   = user32.NewProc("GetWindowThreadProcessId")
	procAttachThreadInput    = user32.NewProc("AttachThreadInput")
	procGetCurrentThreadId   = kernel32.NewProc("GetCurrentThreadId")
)

type openFileNameW struct {
	lStructSize       uint32
	hwndOwner         uintptr
	hInstance         uintptr
	lpstrFilter       *uint16
	lpstrCustomFilter *uint16
	nMaxCustFilter    uint32
	nFilterIndex      uint32
	lpstrFile         *uint16
	nMaxFile          uint32
	lpstrFileTitle    *uint16
	nMaxFileTitle     uint32
	lpstrInitialDir   *uint16
	lpstrTitle        *uint16
	flags             uint32
	nFileOffset       uint16
	nFileExtension    uint16
	lpstrDefExt       *uint16
	lCustData         uintptr
	lpfnHook          uintptr
	lpTemplateName    *uint16
	pvReserved        uintptr
	dwReserved        uint32
	flagsEx           uint32
}

const (
	ofnExplorer       = 0x00080000
	ofnFileMustExist  = 0x00001000
	ofnPathMustExist  = 0x00000800
	ofnNoChangeDir    = 0x00000008
	ofnEnableHook     = 0x00000020
	ofnEnableSizing   = 0x00800000
	ofnHideReadOnly   = 0x00000004
	wmInitDialog      = 0x0110
)

// hookProc brings the dialog to the front (the browser has the focus when the user clicks).
var hookProc = syscall.NewCallback(func(hwnd, msg, wparam, lparam uintptr) uintptr {
	if msg == wmInitDialog {
		dlg, _, _ := procGetParent.Call(hwnd)
		if dlg == 0 {
			dlg = hwnd
		}
		fg, _, _ := procGetForegroundWindow.Call()
		fgThread, _, _ := procGetWindowThreadPID.Call(fg, 0)
		me, _, _ := procGetCurrentThreadId.Call()
		if fgThread != 0 && fgThread != me {
			procAttachThreadInput.Call(me, fgThread, 1)
			procBringWindowToTop.Call(dlg)
			procSetForegroundWindow.Call(dlg)
			procAttachThreadInput.Call(me, fgThread, 0)
		} else {
			procSetForegroundWindow.Call(dlg)
		}
	}
	return 0
})

func utf16z(s string) *uint16 {
	p, _ := syscall.UTF16PtrFromString(s)
	return p
}

func openFileDialog() (string, error) {
	if !dialogMu.TryLock() {
		return "", errors.New("Die Dateiauswahl ist schon geöffnet (evtl. hinter dem Browser-Fenster)")
	}
	defer dialogMu.Unlock()
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	// The Explorer-style dialog needs COM (single-threaded apartment) on this thread.
	if hr, _, _ := procCoInitializeEx.Call(0, 0x2|0x4); hr == 0 || hr == 1 { // APARTMENTTHREADED | DISABLE_OLE1DDE
		defer procCoUninitialize.Call()
	}
	filter := "Videos und Musik\x00*.mp4;*.m4v;*.mov;*.mkv;*.avi;*.webm;*.wmv;*.flv;*.mpg;*.mpeg;*.m2ts;*.mts;*.ts;*.vob;*.divx;*.3gp;*.mp3;*.m4a;*.aac;*.ac3;*.dts;*.mka;*.wav;*.aif;*.aiff;*.flac;*.ogg;*.opus;*.wma\x00Alle Dateien\x00*.*\x00\x00"
	fu := utf16.Encode([]rune(filter)) // contains NUL separators: syscall.StringToUTF16 would panic
	buf := make([]uint16, 32768)
	ofn := openFileNameW{
		lpstrFilter: &fu[0], nFilterIndex: 1, lpstrFile: &buf[0], nMaxFile: uint32(len(buf)),
		lpstrTitle: utf16z("Video oder Musik zum Apple TV senden"),
		flags:      ofnExplorer | ofnFileMustExist | ofnPathMustExist | ofnNoChangeDir | ofnHideReadOnly | ofnEnableHook | ofnEnableSizing,
		lpfnHook:   hookProc,
	}
	ofn.lStructSize = uint32(unsafe.Sizeof(ofn))
	r, _, _ := procGetOpenFileNameW.Call(uintptr(unsafe.Pointer(&ofn)))
	if r == 0 {
		if e, _, _ := procCommDlgExtendedError.Call(); e != 0 {
			return "", errors.New("Dateiauswahl konnte nicht geöffnet werden")
		}
		return "", nil // cancelled
	}
	return syscall.UTF16ToString(buf), nil
}

func openBrowser(url string) {
	cmd := exec.Command("rundll32", "url.dll,FileProtocolHandler", url)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	cmd.Start()
}

func fatal(msg string) {
	procMessageBoxW.Call(0, uintptr(unsafe.Pointer(utf16z(msg))), uintptr(unsafe.Pointer(utf16z("ATV Sender"))), 0x10)
	panic(msg)
}
