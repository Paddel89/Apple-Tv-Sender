<p align="center">
  <img src="docs/images/banner.svg" alt="ATV Sender – Videos, Musik und den Handy-Bildschirm per AirPlay 2 aufs Apple TV" width="100%">
</p>

<p align="center">
  <b>Android-App, die Videos, Musik und den Bildschirm mit Ton per AirPlay&nbsp;2 an ein Apple TV schickt –<br>
  inklusive vollständiger Apple-TV-Fernbedienung.</b><br><br>
  📄 <a href="docs/ATV-Sender-Anleitung.pdf"><b>Anleitung als PDF</b></a> ·
  🚀 <a href="#-einrichtung">Einrichtung</a> ·
  🛠️ <a href="#-selbst-bauen">Selbst bauen</a> ·
  ❓ <a href="#-hilfe-bei-problemen">Hilfe</a>
</p>

---

## ⬇️ Download

| | Für | Download | Anleitung |
|---|---|---|---|
| 📱 | **Android** (Handy/Tablet), v0.24 | [ATV_Sender_v0.24.apk](https://github.com/Paddel89/Apple-Tv-Sender/releases/download/android-v0.24/ATV_Sender_v0.24.apk) | [PDF](docs/ATV-Sender-Anleitung.pdf) · [unten](#-einrichtung) |
| 💻 | **Windows** 10/11, v1.2 | [ATV-Sender.exe](https://github.com/Paddel89/Apple-Tv-Sender/releases/download/windows-v1.2/ATV-Sender.exe) | [PDF](docs/ATV-Sender-Windows-Anleitung.pdf) · [Windows-Seite](windows/README.md) |

Alle Versionen: [Releases](https://github.com/Paddel89/Apple-Tv-Sender/releases) · Was sich geändert hat: [CHANGELOG](CHANGELOG.md). Beide Programme finden jedes Apple TV im eigenen Netzwerk automatisch – einfach herunterladen, koppeln, loslegen.

<p align="center"><a href="windows/README.md"><img src="docs/images/windows-banner.svg" alt="ATV Sender für Windows" width="100%"></a></p>

> 💻 **Windows-Version** – Filme, Serien und Musik vom PC oder NAS (MKV, AVI, MP4, FLAC …), Lautstärke-Verstärkung, Bildschirm spiegeln und Fernbedienung – als einzelne `.exe`. → **[Mehr zur Windows-Version](windows/README.md)**

## ✨ Funktionen

| | Funktion | Beschreibung |
|---|---|---|
| 🎬 | **Video oder Musik senden** | Datei vom Handy auswählen, das Apple TV spielt sie in voller Qualität ab. Pause, Weiter, Stopp und Spulen über die App. |
| 📤 | **„Teilen“-Menü** | In Galerie, WhatsApp, Dateien usw. auf *Teilen → Auf Apple TV abspielen* tippen. |
| 🔊 | **Ton-Verstärkung** | Schieberegler (Stufe 0–8) gleicht leise Videos an: die Lautheit wird gemessen, angehoben und gegen Übersteuern begrenzt. Änderungen werden sofort übernommen. |
| 📱 | **Bildschirm + Ton spiegeln** | Ganzer Bildschirm oder eine einzelne App (Android 14+), Ton wird direkt mitgeschickt – auch wenn das Handy leise gestellt ist. |
| 🎮 | **Fernbedienung** | Touchpad (Wischen = Pfeile, Tippen = OK), Pfeiltasten, Zurück, TV/Home, Play/Pause, App-Start, Apple TV ein/aus. |
| 🔎 | **Findet das Apple TV selbst** | Keine IP-Adresse nötig – das Gerät wird im WLAN per Bonjour gefunden. |
| 🌙 | **Hell & dunkel** | Die App richtet sich nach dem Dunkelmodus des Handys. |
| 🔒 | **Lokal & verschlüsselt** | Alles läuft im eigenen WLAN. Keine Cloud, kein Konto, keine Werbung. |

## 📋 Voraussetzungen

- **Android-Handy** mit Android 10 oder neuer (getestet: Samsung Galaxy S24 Ultra). Eine einzelne App spiegeln: Android 14+.
- **Apple TV** mit tvOS 18 oder neuer (getestet: Apple TV HD, tvOS 26).
- Handy und Apple TV im **selben WLAN**.

## 🚀 Einrichtung

<p align="center"><img src="docs/images/einrichtung.svg" alt="Einrichtung in 4 Schritten" width="100%"></p>

1. **Apple TV vorbereiten**
   *Einstellungen → AirPlay und HomeKit*: AirPlay einschalten, Zugriff erlauben für **„Jeder im selben Netzwerk“** (oder „Jeder“).
2. **App installieren**
   Die [APK](https://github.com/Paddel89/Apple-Tv-Sender/releases/download/android-v0.24/ATV_Sender_v0.24.apk) aufs Handy laden und öffnen. Android fragt einmalig, ob Apps aus dieser Quelle installiert werden dürfen → erlauben.
3. **Koppeln (einmalig)**
   App öffnen – sie sucht das Apple TV automatisch. Auf **Koppeln** tippen, die **PIN** vom Fernseher eintippen. Die Kopplung wird gespeichert.
4. **Loslegen**
   Datei senden, Bildschirm spiegeln oder die Fernbedienung öffnen. Läuft alles, zeigt die App **„Läuft auf dem Apple TV ✓“**.

> **Fernbedienung:** Beim ersten Öffnen erscheint auf dem Fernseher eine eigene, zweite PIN – diese ebenfalls eintippen.

## 📖 Bedienung

### Der Hauptbildschirm

<p align="center">
  <img src="docs/images/android-start.png" width="260" alt="Hauptbildschirm">&nbsp;&nbsp;
  <img src="docs/images/android-fernbedienung.png" width="260" alt="Fernbedienung">
</p>

| Bereich | Inhalt |
|---|---|
| **Kopf** | Name und Statuszeile („Läuft auf dem Apple TV ✓“ usw.) |
| **📺 Apple TV** | gefundenes Gerät mit IP und Kopplungsstatus, **Suchen** und **Koppeln** |
| **Haupt-Tasten** | **Video oder Musik senden** · **Bildschirm + Ton spiegeln** · **Fernbedienung** |
| **Wiedergabe** | erscheint nur, während etwas läuft: Titel, Zeit, Spulbalken, Pause / Weiter / Stopp (beim Spiegeln nur Stopp) |
| **🔊 Ton** | Verstärkung für leise Videos und Musik vom Handy (Stufe 0–8) |
| **⚙️ Einstellungen** | eingeklappt: Qualität und Ton beim Spiegeln, IP-Adresse von Hand |
| **📋 Protokoll** | eingeklappt, **Kopieren** ist immer erreichbar; „Technische Details anzeigen“ für die Fehlersuche |

### 🎬 Video oder Musik senden
*„Video oder Musik vom Handy senden“* → Datei wählen. Mit **Pause / Weiter / Stopp** und dem **Fortschrittsbalken** steuerst du die Wiedergabe.
Der **Ton-Regler** darüber hebt leise Aufnahmen an (Stufe 5 = „laut“ ist ein guter Standard, 0 = Original).

### 📱 Bildschirm + Ton spiegeln
*„Bildschirm + Ton spiegeln“* → Android fragt, ob der **ganze Bildschirm** oder **eine App** geteilt werden soll.

- **Ganzer Bildschirm** läuft am stabilsten.
- Das Bild kommt mit ein paar Sekunden Verzögerung an – das ist bei dieser Übertragungsart normal (das Apple TV puffert vor).
- Während des Spiegelns bleibt das Display an (gedimmt). **Seitentaste nicht drücken** – Android beendet das Spiegeln, sobald das Display ausgeht. Tipp: Helligkeit ganz herunterdrehen.
- Apps wie Netflix oder Disney+ sperren die Aufnahme absichtlich – dann bleibt das Bild schwarz.

### 🎮 Fernbedienung
*„🎮 Fernbedienung“* öffnet eine dunkle Fernbedienung:
Touchpad (wischen/tippen, lang drücken = halten), Pfeiltasten, **Zurück**, **TV** (lang = Kontrollzentrum), **⏯**, **Lauter/Leiser**, **Apps** (Liste der installierten Apple-TV-Apps) sowie **Aus/An** für das Apple TV.
Die Lautstärketasten am Handy regeln, solange die Fernbedienung offen ist, ebenfalls die Lautstärke.

## 🧩 So funktioniert's

<p align="center"><img src="docs/images/so-funktionierts.svg" alt="Handy – WLAN – Apple TV" width="100%"></p>

Die App spricht direkt die Protokolle, die auch Apple-Geräte nutzen:

- **Kopplung** wie bei HomeKit (PIN, SRP, Ed25519/X25519, ChaCha20-Poly1305) – danach ist jede Verbindung verschlüsselt.
- **Wiedergabe** über AirPlay 2: Das Handy stellt die Datei bzw. den Live-Stream per HTTP bereit, das Apple TV holt ihn ab.
- **Fernbedienung** über das Companion-Protokoll des Apple TV.

<p align="center"><img src="docs/images/spiegeln-technik.svg" alt="Technischer Ablauf beim Spiegeln" width="100%"></p>

## ❓ Hilfe bei Problemen

| Problem | Lösung |
|---|---|
| Apple TV wird nicht gefunden | Gleiches WLAN? AirPlay am Apple TV eingeschaltet? Gast-WLAN/„AP-Isolation“ am Router blockiert Geräte untereinander. |
| Keine PIN auf dem Fernseher | Fernseher auf den Apple-TV-Eingang schalten, dann erneut *Koppeln*. |
| Video bleibt beim Laden hängen | Die App versucht es automatisch erneut. Sonst *Stopp* und nochmal senden. |
| Video zu leise | Ton-Regler höher stellen (Stufe 6–8). Lautstärke am Fernseher selbst regeln. |
| Spiegeln bricht ab | Display ging aus oder Freigabe wurde beendet → neu starten. Kodi: „Bildwiederholrate anpassen“ ausschalten. |
| Beim Spiegeln kein Ton | Manche Apps verbieten die Tonaufnahme. Lautstärke des Handys spielt keine Rolle. |
| Sonstiges | In der App **„Protokoll kopieren“** tippen und das Protokoll weitergeben – darin steht genau, was passiert ist. |

## ⚠️ Bekannte Einschränkungen

- **Fernseher ein-/ausschalten:** „Aus/An“ schaltet das Apple TV. Ob der Fernseher mitschaltet, hängt davon ab, ob er Befehle über HDMI-CEC annimmt – ältere Geräte tun das oft nicht (dann nur mit der Original-Fernbedienung per Infrarot).
- **Lautstärke des Fernsehers** lässt sich nicht vom Handy steuern, wenn der Fernseher keine Lautstärke über HDMI-CEC annimmt.
- **Display aus beim Spiegeln** ist durch Android nicht möglich. Beim *Senden einer Datei* darf das Display aus sein.
- **Mini-Player** (Bild-im-Bild) erscheint beim Spiegeln so klein wie auf dem Handy.
- **Kopierschutz:** Inhalte, die eine App vor Aufnahme schützt, können nicht gespiegelt werden.

## 🛠️ Selbst bauen

Das Projekt braucht **kein Android-SDK** – nur Java (JDK 17+), Python 3, `zip` und `curl`:

```bash
./tools/fetch-sdk.sh   # lädt 3 Jars von Maven Central nach ./sdk
./build.sh             # erzeugt build/ATV_Sender.apk (signiert, v2)
```

Beim ersten Bauen wird ein Signaturschlüssel `keystore.p12` erzeugt. **Diesen Schlüssel sicher aufbewahren und nicht hochladen** – nur mit demselben Schlüssel lassen sich Updates über eine installierte Version installieren.

Im Ordner `test/` liegen Tests, die ohne echtes Gerät laufen: Krypto (`CryptoTest`), HLS-Muxer (`HlsTest`), AirPlay-Client gegen ein nachgebautes Apple TV (`ClientTest` + `fake_atv.py`) und Fernbedienung gegen eine nachgebaute Companion-Gegenstelle (`RemoteTest` + `fake_companion.py`, basiert auf [pyatv](https://pyatv.dev)).

### Projektstruktur

```
AndroidManifest.xml        App-Beschreibung (Rechte, Teilen-Ziel)
build.sh                   Build ohne Android-SDK
src/de/atvsender/
  MainActivity.java        Hauptbildschirm
  RemoteActivity.java      Fernbedienung
  CastService.java         Senden & Spiegeln (Vordergrund-Dienst)
  AirPlayClient.java       AirPlay 2: Kopplung, Verschlüsselung, Wiedergabe
  RemoteClient.java        Companion-Protokoll (Fernbedienung)
  HlsStream.java           Live-Stream: H.264/AAC → MPEG-TS → HLS
  MediaServer.java         HTTP-Server für Dateien (mit Spulen)
  Booster.java             Ton-Verstärkung (Messen, Anheben, Begrenzen)
  Crypto.java, Tlv8.java, BPlist.java, Opack.java   Krypto & Datenformate
  LogBus.java              Protokoll in der App
test/                      Tests + nachgebaute Apple-TV-Gegenstellen
tools/                     Manifest-Encoder, Signier-Werkzeug, SDK-Download
docs/                      Anleitung (PDF) und Grafiken
windows/                   Windows-Version (Go, eine .exe)
```

## 🔐 Datenschutz

Die App sendet nichts ins Internet. Sie kommuniziert ausschließlich im lokalen Netzwerk mit dem gekoppelten Apple TV. Die Kopplungsschlüssel bleiben auf dem Handy.

---

<p align="center"><sub>Privates Projekt · nicht mit Apple verbunden · „Apple TV“ und „AirPlay“ sind Marken von Apple Inc.</sub></p>
