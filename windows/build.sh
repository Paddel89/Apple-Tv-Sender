#!/bin/bash
# Builds ATV-Sender.exe (Windows 10/11, 64 bit) – works on Linux, macOS or Windows with Go installed.
set -e
cd "$(dirname "$0")"
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-H windowsgui -s -w" -o ATV-Sender.exe .
echo "OK: windows/ATV-Sender.exe ($(wc -c < ATV-Sender.exe) Bytes)"
