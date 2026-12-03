package main

import (
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"time"
)

const appVersion = "1.0"
const uiPortDefault = 47800

func main() {
	// Already running? Just bring up the window of the running instance.
	if c, err := (&http.Client{Timeout: time.Second}).Get(fmt.Sprintf("http://127.0.0.1:%d/api/ping", uiPortDefault)); err == nil {
		b, _ := io.ReadAll(c.Body)
		c.Body.Close()
		if string(b) == "atvsender" {
			openBrowser(fmt.Sprintf("http://127.0.0.1:%d/", uiPortDefault))
			return
		}
	}
	a := NewApp()
	a.Log("ATV Sender für Windows " + appVersion)
	m, err := NewMediaServer(a.Log)
	if err != nil {
		fatal("Datei-Server konnte nicht starten: " + err.Error())
	}
	a.media = m
	ln, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", uiPortDefault))
	if err != nil {
		if ln, err = net.Listen("tcp4", "127.0.0.1:0"); err != nil {
			fatal("Oberfläche konnte nicht starten: " + err.Error())
		}
	}
	port := ln.Addr().(*net.TCPAddr).Port
	url := fmt.Sprintf("http://127.0.0.1:%d/", port)
	go func() {
		// The first scan can be lost while Windows asks for firewall permission – try again.
		for i := 0; i < 3; i++ {
			a.Scan()
			a.mu.Lock()
			n := len(a.devices)
			a.mu.Unlock()
			if n > 0 {
				return
			}
			time.Sleep(8 * time.Second)
		}
	}()
	if os.Getenv("ATV_NO_BROWSER") == "" {
		go func() { time.Sleep(300 * time.Millisecond); openBrowser(url) }()
	}
	go a.idleWatch()
	fmt.Println("ATV Sender läuft:", url)
	http.Serve(ln, a.handler(port))
}

// idleWatch quits when the browser window has been closed for a while and nothing is playing.
func (a *App) idleWatch() {
	for {
		time.Sleep(10 * time.Second)
		a.mu.Lock()
		idle := time.Since(a.lastSeen)
		busy := a.playName != "" || a.needPin != ""
		a.mu.Unlock()
		if idle > 5*time.Minute && !busy {
			os.Exit(0)
		}
	}
}
