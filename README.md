# SpotBridge

Ein schlanker Spotify-Player für alte Android-Tablets und -Handys (ab Android 4.0), auf denen
weder die offizielle Spotify-App noch der Web-Player im veralteten Browser funktionieren.

Die fertige App liegt unter [`dist/SpotBridge-1.0.0.apk`](dist/SpotBridge-1.0.0.apk).

SpotBridge ist kein Produkt von Spotify und steht in keiner Verbindung zu Spotify AB.

## Was die App kann

- Anmeldung mit dem eigenen Spotify-Konto, ohne Browser und ohne Passworteingabe auf dem Tablet
- Bibliothek: Lieblingssongs und Playlists
- Suche nach Titeln, Künstlern, Alben und Playlists; Künstler- und Albumseiten
- Wiedergabe direkt auf dem Gerät mit Play/Pause, Vor/Zurück, Spulen und Zufallswiedergabe
- Läuft im Hintergrund weiter, Steuerung über die Benachrichtigung (ab Android 4.1 mit Tasten)
- Das Tablet erscheint ausserdem als Spotify-Connect-Gerät und lässt sich vom Handy fernsteuern
- Audioqualität wählbar (96, 160 oder 320 kbit/s)

Voraussetzung ist ein **Spotify-Premium-Konto** – Spotify erlaubt die Wiedergabe über diese
Schnittstelle nur für Premium.

## Installation

1. `SpotBridge-1.0.0.apk` auf das Tablet kopieren (USB-Kabel, SD-Karte oder Download).
2. In den Android-Einstellungen unter *Sicherheit* die Option **Unbekannte Quellen** (bzw.
   *Unbekannte Apps installieren*) erlauben.
3. Die APK-Datei auf dem Tablet mit dem Dateimanager antippen und installieren.

Die App benötigt ein Gerät mit ARM-Prozessor (ARMv7, 32 oder 64 Bit) und Android 4.0 oder neuer.
Das trifft auf praktisch alle Huawei-Tablets seit 2011 zu.

Wichtig: **Datum und Uhrzeit des Tablets müssen stimmen**, sonst schlagen die verschlüsselten
Verbindungen fehl. Die App weist darauf hin, wenn die Uhr offensichtlich falsch geht.

## Anmelden

Es gibt zwei Wege; das Passwort wird in keinem Fall auf dem Tablet eingegeben.

**Mit Code:** Die App zeigt nach dem Start einen kurzen Code. Auf dem Handy oder Computer die
Seite `spotify.com/pair` öffnen, bei Spotify anmelden und den Code eingeben. Das Tablet meldet
sich wenige Sekunden später von selbst an.

**Über die Spotify-App im selben WLAN:** In der Spotify-App auf dem Handy oder Computer auf das
Geräte-Symbol tippen und „SpotBridge …“ auswählen.

Die Anmeldung bleibt gespeichert, bis man im Menü *Abmelden* wählt.

## Datenschutz

- Die App verbindet sich ausschliesslich mit Servern von Spotify: Anmeldung
  (`accounts.spotify.com`, `login5.spotify.com`), Zugangspunkte und Schnittstellen
  (`*.spotify.com`), Titelbilder (`*.scdn.co`, `*.spotifycdn.com`) und Audiodaten.
- Audiodaten kommen von den Auslieferungsservern, die Spotify für den jeweiligen Titel nennt.
  SpotBridge bevorzugt dabei Adressen unter Spotifys eigenen Domains (`spotify.com`,
  `spotifycdn.com`, `scdn.co`). Nur wenn Spotify für einen Titel keine solche Adresse liefert
  oder sie nicht erreichbar ist, wird eine von Spotify genannte Adresse eines
  Auslieferungspartners verwendet.
- Keine Werbung, keine Statistik, keine Absturzberichte, keine Update-Prüfung, keine Server von
  Dritten oder vom Entwickler.
- Im lokalen WLAN meldet sich das Gerät per mDNS als Spotify-Connect-Gerät an (das ist die
  Grundlage der Anmeldung über die Spotify-App). Diese Pakete verlassen das Heimnetz nicht.
- Namensauflösung (DNS) erledigt wie bei jeder App das Android-System über den eingestellten
  DNS-Server des Netzwerks.
- Verschlüsselung und Zertifikatsprüfung bringt die App selbst mit (rustls mit den
  Mozilla-Stammzertifikaten). Sie ist damit unabhängig vom veralteten System und Browser.
- Auf dem Gerät gespeichert werden der von Spotify ausgestellte Anmeldeschlüssel, die
  Einstellungen und ein Audio-Zwischenspeicher (höchstens 200 MB). *Abmelden* löscht den
  Anmeldeschlüssel.

## Wenn etwas nicht funktioniert

Im Menü (drei Punkte) zeigt **Diagnose** das Protokoll der App. Die Schaltfläche **Testton**
dort spielt eine Sekunde lang einen Ton über dieselbe Tonausgabe wie die Musik – so lässt sich
prüfen, ob das Tablet überhaupt Ton ausgibt, auch ohne Anmeldung. Häufige Ursachen:

| Anzeige | Ursache |
| --- | --- |
| Code erscheint nicht | Keine Internetverbindung oder falsche Uhrzeit auf dem Tablet |
| „Premium erforderlich“ | Das Konto ist kein Premium-Konto |
| Tablet taucht in der Spotify-App nicht auf | Geräte sind nicht im selben WLAN, oder der Router trennt WLAN-Geräte voneinander |
| Ton setzt aus | Im Menü eine niedrigere Audioqualität wählen |

## Stand der Tests

Geprüft wurde in Android-Emulatoren (x86) mit Android 4.0.4, 4.1.2, 4.4.2 und 8.0:
Installation, Start des nativen Kerns, Anmeldebildschirm und Bekanntgabe im lokalen Netz; mit
Android 4.0.4 bis 4.4.2 ausserdem die Oberfläche mit Beispieldaten (Bibliothek, Listen, Suche,
Künstlerseite, Player-Leiste, Benachrichtigung, Menü, Abmelden) und mit Android 4.1.2 und 4.4.2
die Tonausgabe vom nativen Kern bis zum Audiosystem (Testton).

Die ARM-Fassung wurde in einer ARM-Emulation (qemu-user) mit den originalen
Systembibliotheken von Android 4.1 und 4.4 geprüft: Die ausgelieferte Bibliothek wird vom
Android-Linker geladen, und der Kern startet, erzeugt Schlüssel, beantwortet Anfragen der
Spotify-App im lokalen Netz und beendet sich sauber. Die Bekanntgabe im lokalen Netz (JmDNS)
wurde zusätzlich mit einem unabhängigen mDNS-Client gegengeprüft.

Nicht geprüft werden konnte bisher die Verbindung zu den echten Spotify-Servern (Anmeldung,
Bibliothek, Suche, Wiedergabe) und der Betrieb auf einem echten Gerät, weil die
Entwicklungsumgebung Spotify nicht erreichen kann. Der Protokollteil stammt aus
[librespot](https://github.com/librespot-org/librespot), das genau diese Funktionen
bereitstellt.

## Aufbau

- `native/` – Kern in Rust auf Basis von librespot (Anmeldung, Spotify Connect, Streaming,
  Dekodierung, Bibliothek und Suche). `native/patches/librespot.patch` enthält die wenigen
  Anpassungen an librespot, `native/shim/compat.c` die Funktionen, die der C-Bibliothek alter
  Android-Versionen fehlen.
- `app/` – Android-App in Java ohne Zusatzbibliotheken ausser JmDNS (mDNS im WLAN). Die
  Oberfläche entsteht vollständig im Code; die Tonausgabe läuft über `AudioTrack`.
- `app/src-test/` – Beispieldaten für Oberflächentests, nur in Testbuilds enthalten.

## Selbst bauen

Benötigt werden Linux, ein JDK (17 oder neuer), Rust mit dem Ziel `armv7-linux-androideabi`,
das Android SDK (Plattform 34, Build-Tools 35.0.0) und das Android NDK r23c – das letzte NDK,
das noch für Android 4.x linken kann.

```sh
export ANDROID_HOME=/pfad/zum/sdk
export ANDROID_NDK=/pfad/zum/android-ndk-r23c
./build.sh                          # ergibt dist/SpotBridge-<Version>.apk
ABIS="armeabi-v7a x86" ./build.sh   # Testbuild für den Emulator: build/SpotBridge-test.apk
```

Beim ersten Lauf lädt das Skript librespot in der festgelegten Version und wendet den Patch an.

Der Testbuild lässt sich im Emulator mit Beispieldaten starten:

```sh
adb shell am start -n org.spotbridge/.MainActivity --ez demo true
```

Der Kern lässt sich auch ohne Android-Oberfläche starten, auf dem PC oder – für ARM gebaut –
unter `qemu-arm` mit den Systembibliotheken (`/system/bin/linker`, `/system/lib`) aus einem
Android-Systemabbild:

```sh
cd native
cargo run --example host -- /tmp/spotbridge-state
cargo build --release --target armv7-linux-androideabi --example host
qemu-arm -L /pfad/zum/android-sysroot target/armv7-linux-androideabi/release/examples/host /tmp/state
```

### Signatur

Der Signaturschlüssel liegt bewusst nicht im Repository. `build.sh` erzeugt beim ersten Lauf
einen neuen unter `signing/spotbridge.jks`. Android installiert ein Update nur, wenn es mit
demselben Schlüssel signiert ist wie die installierte App – wer den Schlüssel wechselt, muss
die App vorher deinstallieren und sich danach neu anmelden. Einen eigenen Schlüssel übergibt
man mit `SPOTBRIDGE_KEYSTORE` und `SPOTBRIDGE_KEYSTORE_PASSWORD`.

## Lizenzen der verwendeten Bibliotheken

- [librespot](https://github.com/librespot-org/librespot) – MIT-Lizenz
- [JmDNS](https://github.com/jmdns/jmdns) 3.4.1 – Apache-Lizenz 2.0
- weitere Rust-Bibliotheken laut `native/Cargo.lock`, überwiegend MIT oder Apache 2.0
