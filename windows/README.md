<p align="center">
  <img src="../docs/images/windows-banner.svg" alt="ATV Sender für Windows – Filme, Serien, Musik und den PC-Bildschirm per AirPlay 2 aufs Apple TV" width="100%">
</p>

<p align="center">
  <b>Eine einzige <code>.exe</code> für Windows: Filme, Serien und Musik vom PC oder NAS aufs Apple TV schicken,<br>
  den Bildschirm mit Ton spiegeln – inklusive vollständiger Apple-TV-Fernbedienung.</b><br><br>
  ⬇️ <a href="https://github.com/Paddel89/Apple-Tv-Sender/releases/download/windows-v1.2/ATV-Sender.exe"><b>ATV-Sender.exe herunterladen</b></a> ·
  📄 <a href="../docs/ATV-Sender-Windows-Anleitung.pdf"><b>Anleitung als PDF</b></a> ·
  🚀 <a href="#-einrichtung">Einrichtung</a> ·
  ❓ <a href="#-hilfe-bei-problemen">Hilfe</a>
</p>

---

<p align="center"><img src="../docs/images/windows-oberflaeche.png" alt="Oberfläche von ATV Sender für Windows" width="640"></p>

## ✨ Funktionen

| | Funktion | Beschreibung |
|---|---|---|
| 🎬 | **Fast jedes Format** | MP4, **MKV**, **AVI**, MOV, FLV, VOB, MPG, M2TS, MP3, **FLAC**, M4A, WMA … Was das Apple TV nicht selbst kann, wandelt das eingebaute FFmpeg unterwegs um – bei H.264-Videos ohne Qualitätsverlust. |
| 🔊 | **Lautstärke-Verstärkung** | Regler mit Stufe 0–8 macht leise Filme und Musik lauter, mit weichem Begrenzer gegen Übersteuern. Wirkt sofort, auch während der Wiedergabe – und beim Spiegeln (dort ±3 dB pro Stufe, Bild und Ton bleiben synchron). |
| ⏩ | **Spulen überall hin** | Auch in umgewandelten Dateien – das Programm startet die Übertragung bei Bedarf an der neuen Stelle neu. |
| 🗣️ | **Deutsche Tonspur zuerst** | Bei mehreren Tonspuren (z. B. „German DL“) wird automatisch die deutsche gewählt. |
| 🖥️ | **Bildschirm + Ton spiegeln** | z. B. YouTube im Browser, Fotos, Präsentationen – 720p oder 1080p. |
| 🎮 | **Fernbedienung** | Steuerkreuz, OK, Zurück, TV/Home, Play/Pause, App-Start, Ein/Aus – auch per Tastatur. |
| 🔎 | **Findet das Apple TV selbst** | Jedes Apple TV im eigenen Netzwerk wird per Bonjour gefunden, notfalls IP-Adresse eingeben. |
| 🔒 | **Lokal & verschlüsselt** | Keine Installation, kein Konto, keine Cloud, keine Werbung. |

## 📋 Voraussetzungen

- **Windows 10 oder 11** (64 Bit)
- **Apple TV** mit tvOS 18 oder neuer (getestet: Apple TV HD)
- PC und Apple TV im **selben Netzwerk**, in Windows als **privates Netzwerk** eingestellt

## 🚀 Einrichtung

<p align="center"><img src="../docs/images/windows-einrichtung.svg" alt="Einrichtung in 4 Schritten" width="100%"></p>

1. **Apple TV vorbereiten** – *Einstellungen → AirPlay und HomeKit*: AirPlay ein, Zugriff für **„Jeder im selben Netzwerk“**.
2. **[ATV-Sender.exe herunterladen](https://github.com/Paddel89/Apple-Tv-Sender/releases/download/windows-v1.2/ATV-Sender.exe)** und doppelklicken.
   - **SmartScreen** („Der Computer wurde durch Windows geschützt“): *Weitere Informationen → Trotzdem ausführen* (die Datei ist nicht kommerziell signiert).
   - **Firewall**: Zugriff für **private Netzwerke** erlauben – sonst kann das Apple TV die Datei nicht abholen.
3. **Koppeln (einmalig)** – Die Oberfläche öffnet sich im Browser und findet das Apple TV. **Koppeln** klicken, **PIN** vom Fernseher eingeben.
4. **Loslegen** – Datei auswählen oder Pfad einfügen. Läuft alles, steht dort **„Läuft auf dem Apple TV ✓“**.

## 📖 Bedienung

| Aktion | So geht's |
|---|---|
| Video/Musik abspielen | **Datei auswählen und abspielen …** oder Pfad einfügen (auch Netzlaufwerke, z. B. `Y:\Serien\…\Folge.mkv`) |
| Lauter machen | 🔊-Regler: 0 = Original, **5 = guter Standard**, 8 = maximal |
| Spulen | Fortschrittsbalken ziehen |
| Bildschirm spiegeln | **🖥️ Bildschirm + Ton spiegeln** – Hauptbildschirm, ca. 3–5 s Verzögerung. Der PC darf dabei stumm sein, der Ton kommt trotzdem am Fernseher an. |
| Fernbedienung | Buttons oder Tastatur: Pfeile, Enter = OK, Esc = Zurück, Leertaste = Play/Pause (beim ersten Mal eigene PIN) |
| Apps starten | **▦ Apps** → App anklicken |
| Beenden | **Beenden** im Protokoll-Bereich – oder Browser schließen (das Programm beendet sich nach 5 Minuten ohne Wiedergabe selbst) |

## 🧩 So funktioniert's

<p align="center"><img src="../docs/images/windows-formate.svg" alt="So kommt jede Datei aufs Apple TV" width="100%"></p>

- **Kopplung** wie bei HomeKit (PIN, SRP, Ed25519/X25519, ChaCha20-Poly1305) – danach ist jede Verbindung verschlüsselt.
- **Wiedergabe** über AirPlay 2: Der PC stellt die Datei bzw. einen HLS-Stream per HTTP bereit, das Apple TV holt ihn ab.
- **Umwandeln**: Das eingebaute FFmpeg prüft jede Datei. H.264-Bild und AAC/AC3-Ton werden nur umgepackt, alles andere wird umgewandelt. Die Lautstärke-Stufe nutzt `loudnorm` (Ziel-Lautheit) und einen True-Peak-Begrenzer.
- **Fernbedienung** über das Companion-Protokoll des Apple TV.

## ❓ Hilfe bei Problemen

| Problem | Lösung |
|---|---|
| Apple TV wird nicht gefunden | Gleiches Netzwerk? Netzwerk in Windows auf „Privat“? Gast-WLAN/„AP-Isolation“ blockiert Geräte untereinander. Notfalls **+ IP**. |
| Keine PIN auf dem Fernseher | Fernseher auf den Apple-TV-Eingang schalten, dann erneut *Koppeln*. |
| Video bleibt bei „lädt …“ | Firewall: *ATV Sender* für private Netzwerke erlauben (*Windows-Sicherheit → Firewall → App durch Firewall zulassen*). |
| Video zu leise | 🔊-Regler auf Stufe 5–8. |
| Sonstiges | **Protokoll kopieren** und weitergeben – dort steht genau, was passiert ist. |

## ⚠️ Grenzen

- **Spiegeln**: ca. 3–5 s Verzögerung, geschützte Inhalte (Netflix & Co.) bleiben schwarz, PC nicht sperren.
- **Untertitel** werden nicht übertragen.
- Beim Umwandeln liegen Zwischendateien im Temp-Ordner (bis zur Größe des Films); sie werden beim Stoppen gelöscht.
- Der PC muss eingeschaltet bleiben, solange ein Video läuft.

## 🔐 Einstellungen & Datenschutz

Das Programm sendet nichts ins Internet – es spricht nur im lokalen Netzwerk mit dem gekoppelten Apple TV. Kopplungen und die Lautstärke-Stufe liegen unter `%APPDATA%\ATV Sender\config.json` (löschen = alles zurücksetzen).

## 🛠️ Selbst bauen

**Unter Windows** (PowerShell, [Go](https://go.dev) installiert – z. B. `winget install GoLang.Go`):

```powershell
powershell -ExecutionPolicy Bypass -File windows\build.ps1 -Out "$env:USERPROFILE\Desktop"
```

**Unter Linux/macOS:**

```bash
cd windows
./build.sh          # erzeugt ATV-Sender.exe
go test ./...       # Tests; mit FAKE_PY=<python mit pyatv> auch gegen nachgebaute Apple TVs
```

| Datei | Inhalt |
|---|---|
| `main.go`, `ui.go`, `ui.html` | Start, lokale Oberfläche (nur 127.0.0.1) |
| `app.go`, `config.go` | Ablauf: Koppeln, Abspielen, Lautstärke, Fernbedienung, Einstellungen |
| `airplay.go` | AirPlay 2: Kopplung, Verschlüsselung, Wiedergabe |
| `filestream.go` | Formate prüfen, umpacken/umwandeln (FFmpeg → HLS), Lautstärke-Stufen |
| `companion.go` | Fernbedienung (Companion-Protokoll) |
| `discovery.go` | Bonjour-Suche |
| `mediaserver.go` | HTTP-Server für Datei und Live-Stream |
| `mirror.go`, `mirror_windows.go` | Spiegeln: Bildschirmaufnahme (FFmpeg/gdigrab, H.264) + Systemton (WASAPI-Loopback) → HLS |
| `crypto.go`, `tlv8.go`, `bplist.go`, `opack.go` | Krypto & Datenformate |
| `platform_windows.go` | Datei-Dialog, Browser öffnen |

## 📦 Drittsoftware

Die `.exe` enthält **FFmpeg 4.1** (Windows-Build aus dem npm-Paket `@ffmpeg-installer/win32-x64`, Lizenz GPLv3, Quellcode: <https://ffmpeg.org>). Es wird beim ersten Bedarf nach `%LOCALAPPDATA%\ATV Sender` entpackt.

---

<p align="center"><sub>Privates Projekt · nicht mit Apple verbunden · „Apple TV“ und „AirPlay“ sind Marken von Apple Inc.</sub></p>
