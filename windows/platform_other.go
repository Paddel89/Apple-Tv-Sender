//go:build !windows

package main

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
)

func openFileDialog() (string, error) {
	return "", errors.New("Dateiauswahl gibt es nur unter Windows – bitte Pfad eingeben")
}

func openBrowser(url string) { exec.Command("xdg-open", url).Start() }

func fatal(msg string) { fmt.Fprintln(os.Stderr, msg); os.Exit(1) }
