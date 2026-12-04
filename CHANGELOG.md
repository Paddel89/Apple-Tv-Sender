# Änderungen

## 📱 Android

### v0.24 – aktuell
- **Neues Design:** Hauptbildschirm mit Karten, großen Haupt-Tasten und einem Wiedergabe-Bereich, der nur erscheint, wenn etwas läuft.
- **Hell & dunkel:** richtet sich nach dem Dunkelmodus des Handys (auch Status- und Navigationsleiste).
- **Aufgeräumt:** Einstellungen und Protokoll sind einklappbar, „Kopieren“ bleibt immer erreichbar. Der Verbindungstest mit Apples Beispielvideo und ungenutzter Code wurden entfernt.
- Funktionen und Verhalten entsprechen sonst v0.16. Die Versuche aus v0.16–v0.23 (Fernseher über das Apple TV schalten, Änderung beim Spiegeln) sind wieder entfernt.

### v0.16 – v0.23 (Versuche, wieder entfernt)
- Test-Tasten, um den Fernseher über das Apple TV (HDMI-CEC) ein- und auszuschalten. Ergebnis: Ältere Fernseher ohne CEC-Unterstützung reagieren darauf nicht, deshalb wieder entfernt.

### v0.15
- Spiegeln: Startet das Apple TV einen Stream pausiert, drückt die App selbst auf „Abspielen“ und sendet notfalls neu.

### v0.14
- Spiegeln einer einzelnen App: Bild wird vergrößert, wenn das Fenster kleiner wird (sofern Android das meldet).

### v0.13
- Spiegeln bleibt stabil, wenn kurz kein neues Bild kommt (z. B. App im Hintergrund).
- Automatischer zweiter Versuch, wenn das Apple TV nicht startet. Display bleibt beim Spiegeln an (gedimmt).

### v0.12
- Spiegeln im Querformat 16:9, damit Videos den Fernseher füllen.

### v0.11
- Spiegeln: eigene Dateinamen pro Sitzung (behebt Abbrüche beim zweiten Start), weniger Verzögerung, Absturz beim Abbrechen behoben.

### v0.10
- **Ton-Regler** mit Stufen 0–8 (Lautheit messen, anheben, gegen Übersteuern begrenzen), Änderung auch während der Wiedergabe.

### v0.9
- Ton-Verstärkung misst die Lautheit; erneuter Versuch, wenn das Apple TV beim Laden hängt.

### v0.7 – v0.8
- **Fernbedienung** über das Companion-Protokoll (eigene Kopplung): Tasten, Touchpad, Apps, Ein/Aus.
- Erste Ton-Verstärkung.

### v0.5 – v0.6
- **„Teilen“-Menü** (Auf Apple TV abspielen), Fortschrittsbalken mit Spulen, aufgeräumtes Protokoll.

### v0.1 – v0.4
- Kopplung mit PIN, Video/Musik senden (tvOS 18+), Bildschirm + Ton spiegeln, automatische Suche im WLAN.

## 💻 Windows

### v1.2 – aktuell
- Lautstärke-Verstärkung (auch beim Spiegeln), Spulen an jede Stelle.
- Fast alle Formate (MKV, AVI, FLAC …) durch Umwandlung während der Wiedergabe.
- Dateiauswahl-Fenster repariert. Anleitung als PDF mit Bildern.

### v1.1
- **Bildschirm + Ton spiegeln** (Hauptbildschirm, 720p/1080p, Systemton). PC geht währenddessen nicht in den Ruhezustand.

### v1.0
- Erste Windows-Version: Videos und Musik vom PC senden, komplette Fernbedienung, automatische Suche – als einzelne `.exe`.
