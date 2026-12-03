# ATV Sender für Windows

Eigenständige Windows-App (eine einzige `ATV-Sender.exe`, keine Installation), die **Videos und Musik vom PC aufs Apple TV** schickt und eine **vollständige Apple-TV-Fernbedienung** mitbringt. Sie nutzt denselben, auf dem Handy erprobten Kern wie die Android-App.

## Funktionen

- 🎬 **Datei senden** – Video/Musik auswählen, das Apple TV spielt sie in voller Qualität ab (Pause, Weiter, Stopp, Spulen)
- 🎮 **Fernbedienung** – Steuerkreuz, OK, Zurück, TV/Home, Play/Pause, App-Start, Ein/Aus – auch per Tastatur
- 🔎 **Findet das Apple TV selbst** (Bonjour); notfalls IP-Adresse eingeben
- 🔒 Alles lokal im WLAN, verschlüsselt, ohne Konto

## Start

1. `ATV-Sender.exe` herunterladen und doppelklicken.
2. **Windows SmartScreen** („Der Computer wurde durch Windows geschützt“): *Weitere Informationen → Trotzdem ausführen*. Die Meldung erscheint, weil die Datei nicht kommerziell signiert ist.
3. **Windows-Firewall**: Zugriff für **private Netzwerke** erlauben – sonst kann das Apple TV die Datei nicht vom PC abholen.
4. Die Oberfläche öffnet sich im Browser. Apple TV auswählen → **Koppeln** → PIN vom Fernseher eingeben (einmalig).

> Das WLAN muss in Windows als **privates Netzwerk** eingestellt sein (*Einstellungen → Netzwerk und Internet → WLAN → Netzwerkprofil: Privat*).

## Bedienung

| Aktion | So geht's |
|---|---|
| Video abspielen | **Datei auswählen und abspielen …** oder Dateipfad einfügen |
| Spulen | Fortschrittsbalken ziehen |
| Fernbedienung | Buttons oder Tastatur: Pfeile, Enter = OK, Esc = Zurück, Leertaste = Play/Pause. Beim ersten Mal erscheint eine eigene PIN. |
| Apps starten | **▦ Apps** → App anklicken |
| Beenden | **Beenden** im Protokoll-Bereich (oder Browser schließen – die App beendet sich nach 5 Minuten von selbst, wenn nichts läuft) |

Gut geeignete Formate: **MP4, MOV, M4V** (H.264/HEVC), **MP3, M4A, AAC, WAV**. MKV/AVI spielt das Apple TV in der Regel nicht ab.

## Grenzen

- **YouTube & Co. im Browser** lassen sich nicht senden – das wäre Bildschirm-Spiegeln, das die PC-Version noch nicht kann. Tipp: YouTube direkt in der YouTube-App auf dem Apple TV öffnen (per Fernbedienung → Apps).
- Der PC muss eingeschaltet bleiben, solange ein Video läuft.

## Einstellungen & Daten

Kopplungen werden unter `%APPDATA%\ATV Sender\config.json` gespeichert. Löschen = alles zurücksetzen.

## Selbst bauen

Mit installiertem [Go](https://go.dev) (beliebiges Betriebssystem):

```bash
cd windows
./build.sh          # erzeugt ATV-Sender.exe
go test ./...       # Tests; mit FAKE_PY=<python mit pyatv> auch gegen nachgebaute Apple TVs
```

| Datei | Inhalt |
|---|---|
| `main.go`, `ui.go`, `ui.html` | Start, lokale Oberfläche (nur 127.0.0.1) |
| `app.go`, `config.go` | Ablauf: Koppeln, Abspielen, Fernbedienung, Einstellungen |
| `airplay.go` | AirPlay 2: Kopplung, Verschlüsselung, Wiedergabe |
| `companion.go` | Fernbedienung (Companion-Protokoll) |
| `discovery.go` | Bonjour-Suche |
| `mediaserver.go` | HTTP-Server für die Datei (mit Spulen) |
| `crypto.go`, `tlv8.go`, `bplist.go`, `opack.go` | Krypto & Datenformate |
| `platform_windows.go` | Datei-Dialog, Browser öffnen |
