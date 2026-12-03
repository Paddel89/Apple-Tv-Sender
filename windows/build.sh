#!/bin/bash
# Builds ATV-Sender.exe (Windows 10/11, 64 bit) – works on Linux, macOS or Windows (Git Bash) with Go installed.
# The bundled FFmpeg (for screen mirroring) is fetched once from the npm registry.
set -e
cd "$(dirname "$0")"
if [ ! -s ffmpeg/ffmpeg.exe.gz ]; then
  echo "Lade FFmpeg für Windows (einmalig) …"
  mkdir -p ffmpeg
  tmp=$(mktemp -d)
  curl -fL --retry 3 -o "$tmp/ff.tgz" https://registry.npmjs.org/@ffmpeg-installer/win32-x64/-/win32-x64-4.1.0.tgz
  tar xzf "$tmp/ff.tgz" -C "$tmp" package/ffmpeg.exe
  gzip -9 -c "$tmp/package/ffmpeg.exe" > ffmpeg/ffmpeg.exe.gz
  rm -r "$tmp"
fi
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-H windowsgui -s -w" -o ATV-Sender.exe .
echo "OK: windows/ATV-Sender.exe ($(wc -c < ATV-Sender.exe) Bytes)"
