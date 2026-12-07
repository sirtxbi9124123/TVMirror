# TV Mirror – AirPlay-Empfänger für Google TV (Xiaomi TV Box S, 3. Gen.)

Mit dieser App wird die TV-Box zum AirPlay-Empfänger. iPhone, iPad und Mac können ihren Bildschirm
live auf den Fernseher spiegeln, inklusive Ton.

**Fertige APK:** `TVMirror-AirPlay.apk` (in diesem Ordner, enthält 64-Bit- und 32-Bit-ARM)

## Installation auf der Xiaomi TV Box S

### Variante A: per USB-Stick oder Cloud (ohne Computer-Kenntnisse)
1. Auf der Box die Unbekannten Quellen erlauben:
   *Einstellungen → Apps → Sicherheit & Einschränkungen → Unbekannte Quellen* → die App erlauben,
   mit der du installierst (z. B. „Send Files to TV“ oder einen Dateimanager wie „File Commander“).
2. Die APK auf die Box bringen, z. B. mit der App **Send Files to TV** (Handy → TV) oder per USB-Stick.
3. Die APK im Dateimanager öffnen → **Installieren**.

### Variante B: per ADB über das Netzwerk (vom Mac aus)
1. Auf der Box: *Einstellungen → System → Info* → 7× auf **Android TV OS-Build** klicken (Entwickleroptionen an).
2. *Einstellungen → System → Entwickleroptionen* → **USB-Debugging** einschalten. Je nach Firmware heißt die Option auch „Netzwerk-Debugging“ oder „Kabelloses Debugging“.
3. Auf dem Mac (IP der Box steht unter *Einstellungen → Netzwerk & Internet*):
   ```bash
   /opt/homebrew/share/android-commandlinetools/platform-tools/adb connect <IP-der-Box>:5555
   ```
   ```bash
   /opt/homebrew/share/android-commandlinetools/platform-tools/adb install -r TVMirror-AirPlay.apk
   ```
   Beim ersten Verbinden auf dem Fernseher **„Zulassen“** bestätigen.
4. Damit sich das Bild bei einer Verbindung von selbst öffnet, einmalig die Berechtigung
   „Über anderen Apps einblenden“ geben (Google TV hat dafür meist keine Einstellungsseite).
   **Nach jedem Update der App erneut ausführen**, die Box setzt die Berechtigung dabei zurück:
   ```bash
   /opt/homebrew/share/android-commandlinetools/platform-tools/adb shell appops set com.tvmirror.receiver SYSTEM_ALERT_WINDOW allow
   ```

## Benutzung
1. **TV Mirror** nach der Installation **einmal öffnen**. Danach läuft der Empfänger im Hintergrund
   weiter, solange die Box an ist, auch nach einem Neustart (Einstellung „Immer bereit“).
   Die App muss also nicht geöffnet sein. Im Standby ist die Box aber nicht erreichbar (siehe unten).
2. Apple-Gerät und Box müssen im **selben Netzwerk** sein (WLAN oder LAN, kein Gäste-Netz).
3. iPhone/iPad: Kontrollzentrum → **Bildschirmsynchronisierung** → Name der Box wählen.
   Mac: Kontrollzentrum → **Bildschirmsynchronisierung** → Name der Box wählen.
   Das Bild öffnet sich von selbst, egal welche App gerade läuft.
4. Einstellungen: Auf dem Startbildschirm der App die **OK-Taste** der Fernbedienung drücken.
   - **Name ändern**
   - **Geräte-Freigabe** (Standard: an): neue Geräte geben beim ersten Verbinden einen Code ein (siehe unten).
   - **Bekannte Geräte**: Liste der freigegebenen Geräte, einzeln oder alle entfernen.
   - **Immer bereit** (Standard: an): Empfänger läuft im Hintergrund, startet mit der Box.
     Aus = wie früher, nur aktiv, solange die App offen ist.
   - **Bei Verbindung Fernseher einschalten und Bild öffnen** (Standard: an)

   Standardmäßig heißt der Empfänger „<Gerätename> AirPlay“ (z. B. „Xiaomi TV-Box AirPlay“).
   Ist der Name gleich dem Gerätenamen der Box, hängt die App „AirPlay“ an. Sonst schließt Android 14
   die Anmeldung im Netzwerk nicht ab, weil die Box diesen Namen schon für eigene Dienste nutzt.
5. Beenden: **Zurück** oder **Home** auf der Fernbedienung, oder am Apple-Gerät „Synchronisierung beenden“.
   Hat sich die App selbst geöffnet, schließt sie sich nach dem Beenden wieder. Der Fernseher zeigt
   dann wieder das, was vorher lief.

## Geräte-Freigabe (Code beim ersten Verbinden)
Damit nicht jedes Gerät im WLAN ungefragt sein Bild auf den Fernseher bringen kann:
1. Ein neues iPhone/iPad/Mac verbindet sich → am Gerät erscheint eine Code-Abfrage, auf dem Fernseher
   ein großer 4-stelliger Code (öffnet sich von selbst, auch wenn gerade eine andere App läuft).
2. Code eingeben → das Gerät ist ab jetzt bekannt und verbindet sich künftig ohne Code.
3. Niemand gibt den Code ein → die Anzeige verschwindet nach 90 Sekunden, der Code wird ungültig.

Verwalten: OK-Taste auf dem Startbildschirm der App → **Bekannte Geräte**. Ein entferntes Gerät muss
beim nächsten Mal wieder den Code eingeben. Ausschalten: **Geräte-Freigabe** auf „Aus“.

Grenze: Apple-Geräte fragen immer nach dem Code. Ein selbst gebauter AirPlay-Client könnte die Abfrage
wegen der Art, wie UxPlay die Kopplung umsetzt, umgehen. Gegen Gäste und Mitbewohner reicht das, als
Sicherheitsgrenze gegen Angreifer im eigenen Netz ist es nicht gedacht.

## Videos direkt senden
Statt den Bildschirm zu spiegeln, übergibt das iPhone nur das Video. Die Box spielt es selbst ab
(ExoPlayer): volle Qualität, das iPhone kann gesperrt oder anders benutzt werden, der Akku hält länger.
- **YouTube-App:** Video öffnen → Cast-Symbol → **„AirPlay- & Bluetooth-Geräte“** → Box wählen.
  (Das Cast-Symbol direkt auf die Box zu wählen nutzt Chromecast der Box, nicht diese App.)
- **Safari / andere Apps:** Video abspielen → AirPlay-Symbol → Box wählen.
- Pause, Vorspulen und Stopp am iPhone steuern die Box; die Fortschrittsanzeige am iPhone läuft mit,
  die Lautstärketasten regeln die Lautstärke.
- Auf der Box: **OK** zeigt die Bedienleiste, links/rechts spult, **Zurück** beendet das Video.
- Getestet mit der YouTube-App und einer Video-Seite in Safari. Seiten mit DRM (Netflix, Apple TV+,
  Disney+ …) gehen nicht. Der Player meldet sich wie ein Apple TV (`AppleCoreMedia`), weil manche
  Video-Server ihre Videos nur an Apples Player ausliefern.

## Standby: Box zuerst einschalten
Im Standby ist die Box für AirPlay **nicht erreichbar**. Das iPhone zeigt sie zwar oft noch an,
die Verbindung schlägt aber fehl. Grund ist die Firmware der Xiaomi TV Box S (auf Logs geprüft):
- Etwa 10 Sekunden nach dem Ausschalten legt sie die Box in den Tiefschlaf und ignoriert dabei die
  Wachhalte-Sperren aller Apps.
- Aufwecken lässt sie sich nur über Netzwerk-Ports, die System-Apps freigeben (Chromecast,
  Google-TV-Fernbedienung). Selbst das klappt nur in den ersten ein bis zwei Minuten und nicht
  zuverlässig. Ein eigener Port für AirPlay ließ sich zwar eintragen, weckte die Box aber nicht.
  Der Energiemodus bringt dafür nichts, die mittlere Stufe reicht.

**So geht es trotzdem bequem:** Fernseher einschalten. Schaltet der Fernseher auf den Eingang der Box,
weckt er sie per HDMI-CEC auf. Dann am iPhone verbinden, das Bild öffnet sich von selbst.
- Auf der Box muss HDMI-CEC an sein: *Einstellungen → Displays & Sound → HDMI-CEC* (Name je nach
  Firmware leicht anders). Am Fernseher heißt CEC je nach Hersteller z. B. Anynet+ (Samsung),
  SimpLink (LG), Bravia Sync (Sony).
- Ohne die Berechtigung „Über anderen Apps einblenden“ (Installation, Schritt 4) öffnet sich das Bild
  nicht von selbst. Die App zeigt dann einen gelben Hinweis.
- Kommt eine Verbindung, während der Bildschirm der Box aus ist, die Box aber gerade wach ist, schaltet
  die App den Bildschirm ein. Android TV schaltet dann per HDMI-CEC auch den Fernseher ein.

## Was funktioniert / Einschränkungen
- ✅ Bildschirmsynchronisierung (H.264, bis 1920×1080, 60 fps) mit Hardware-Decoder
- ✅ Ton während der Spiegelung (AAC-ELD), Lautstärke vom Apple-Gerät steuerbar
- ✅ Hoch- und Querformat (das Bild wird mit dem richtigen Seitenverhältnis angezeigt)
- ⚠️ Reines Audio-Streaming (z. B. Musik-App → AirPlay ohne Bildschirm) nutzt das Format ALAC.
  Android hat dafür meist keinen eingebauten Decoder, dann bleibt es stumm.
- ✅ Videos direkt senden (YouTube-App, Safari und andere Seiten mit AirPlay-Knopf), siehe „Videos direkt senden“.
- ⚠️ DRM-geschützte Inhalte (Netflix, Apple TV+, Disney+) gehen weder per Senden noch per Spiegelung,
  iOS zeigt sie bei der Spiegelung schwarz.
- ⚠️ Bild und Ton werden sofort ausgegeben (niedrige Latenz), aber nicht exakt per Zeitstempel synchronisiert.
- ⚠️ Im Standby nicht erreichbar, siehe „Standby: Box zuerst einschalten“.
- ✅ Geräte-Freigabe: neue Geräte brauchen einmalig einen Code vom Fernseher.

## Fehlersuche
- **Verbindung schlägt fehl, obwohl die Box angezeigt wird:** Box ist im Standby. Fernseher bzw. Box
  einschalten und erneut verbinden.
- **Code-Abfrage am iPhone kommt immer wieder:** Code vom Fernseher eingeben (nicht ein älterer).
  Hilft das nicht: in der App unter „Bekannte Geräte“ das iPhone entfernen und neu verbinden.
- **Box wird nach einem Neustart nicht angezeigt:** App nach der Installation einmal geöffnet?
  „Immer bereit“ an?
- **Box wird am iPhone nicht angezeigt:** App geöffnet? Selbes Netz? Manche Router blockieren
  Multicast/mDNS zwischen WLAN und LAN oder zwischen 2,4 und 5 GHz („AP-/Client-Isolation“ abschalten).
- **Verbindung bricht ab / schwarzes Bild:** App schließen und neu öffnen. Logs per ADB:
  ```bash
  /opt/homebrew/share/android-commandlinetools/platform-tools/adb logcat -s UxPlay AirPlayNative AirPlayServer AirPlayService VideoDecoder AudioDecoder
  ```

## Selbst bauen
UxPlay und libplist sind Git-Submodule unter `third_party/`. Nach einem frischen Klonen zuerst holen:
```bash
git submodule update --init
```
Voraussetzungen (bereits installiert): JDK 17 (`brew install openjdk@17`), Android SDK unter
`/opt/homebrew/share/android-commandlinetools` mit Platform 34, NDK 26.3 und CMake 3.22.1.

```bash
cd /Users/tobi/AirPlay && JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ./gradlew assembleRelease
```
Ergebnis: `app/build/outputs/apk/release/app-release.apk`. Signiert ist sie mit dem lokalen
Debug-Schlüssel (`~/.android/debug.keystore`). Updates lassen sich daher nur vom selben Mac aus drüberinstallieren.

## Aufbau
| Teil | Datei |
|---|---|
| AirPlay-Protokoll (Pairing, FairPlay, RTSP, RTP, NTP) | `third_party/UxPlay/lib` (UxPlay, GPL-3.0) |
| Binäre Plists | `third_party/libplist` (LGPL-2.1) |
| Kryptografie | OpenSSL 1.1.1 (Google-NDK-Paket `com.android.ndk.thirdparty:openssl`) |
| JNI-Brücke | `app/src/main/cpp/airplay_jni.c` |
| mDNS über Android NsdManager | `app/src/main/cpp/dnssd_android.c`, `AirPlayServer.java` |
| Video-Decoder (MediaCodec → Surface) | `VideoDecoder.java` |
| Audio-Decoder (MediaCodec → AudioTrack) | `AudioDecoder.java` |
| Hintergrunddienst, Box wecken, Bild öffnen | `AirPlayService.java`, `BootReceiver.java` |
| Einstellungen | `Prefs.java` |
| Videos senden (HLS/URL → ExoPlayer) | `VideoPlayback.java`, `PlayerActivity.java` (Media3, Apache-2.0) |
| Oberfläche (Leanback/TV) | `MainActivity.java`, `res/layout/activity_main.xml` |

## Lizenz
Die App enthält Code aus UxPlay (GPL-3.0). Für die private Nutzung ist das unproblematisch. Wer die APK
weitergibt, muss den Quellcode unter der GPL-3.0 mitliefern. „AirPlay“ ist eine Marke von Apple Inc.
Diese App ist kein Apple-Produkt und nicht von Apple autorisiert.
