# TV Mirror – AirPlay receiver for Android TV / Google TV

TV Mirror turns an Android TV device into an AirPlay receiver. iPhone, iPad and Mac can mirror their
screen to the TV with sound, and "send" videos (YouTube, Safari, …) that the TV then plays by itself.

> **Developed specifically for the Xiaomi TV Box S (3rd Gen)** (Google TV, Android 14) and tested only
> on that device. It should also run on other Android TV / Google TV devices, see
> [Compatibility](#compatibility).

Built on the AirPlay server library of [UxPlay](https://github.com/FDH2/UxPlay), with Android's
hardware decoders (MediaCodec) and [Media3 ExoPlayer](https://developer.android.com/media/media3).

## Features
- **Screen mirroring** with sound (H.264 up to 1920×1080 at 60 fps, hardware decoded, AAC-ELD audio,
  volume controlled from the Apple device, portrait and landscape)
- **Send video**: YouTube app, Safari and other apps with an AirPlay button hand over the video and the
  TV plays it in full quality; pause, seek and volume are controlled from the iPhone
- **Always ready**: runs in the background and starts with the device; the picture opens by itself when
  a device connects, whatever app is on screen
- **Device approval**: a new device has to enter a 4-digit code shown on the TV the first time it
  connects; known devices can be managed in the settings
- The UI is in English and German

## Compatibility
| | |
|---|---|
| Developed and tested on | **Xiaomi TV Box S (3rd Gen)**, Google TV, Android 14 |
| Should work on | Android TV / Google TV devices with Android 7.0 or newer and an ARM CPU (32 or 64 bit) |
| Not tested | Every other device, including Fire TV, Nvidia Shield, Chromecast with Google TV, TVs with built-in Android TV |

The app contains no Xiaomi-specific code. Things that may differ on other devices:
- **Standby**: the section [Standby](#standby-turn-the-tv-on-first) describes the Xiaomi firmware.
  Other devices may stay reachable in standby, or may not.
- **"Display over other apps"**: some devices have a settings page for this permission, so ADB is not
  needed there.
- **HDMI-CEC**: whether waking the device also turns on the TV depends on the device and the TV.

Feedback about other devices is welcome (open an issue).

## Installation
There is no prebuilt APK yet (see [License](#license) for why): [build it yourself](#building), then
install the APK as below. The APK contains 64-bit and 32-bit ARM code.

### Option A: USB stick or file transfer app
1. Allow unknown sources: *Settings → Apps → Security & restrictions → Unknown sources* → allow the app
   you install with (e.g. "Send Files to TV" or a file manager).
2. Copy the APK to the device, e.g. with **Send Files to TV** (phone → TV) or a USB stick.
3. Open the APK in the file manager → **Install**.

### Option B: ADB over the network
1. On the device: *Settings → System → About* → click **Android TV OS build** 7 times (developer options).
2. *Settings → System → Developer options* → enable **USB debugging** (on some firmware it is called
   "Network debugging" or "Wireless debugging").
3. On your computer (the device's IP address is under *Settings → Network & Internet*):
   ```bash
   adb connect <device-ip>:5555
   ```
   ```bash
   adb install -r TVMirror-AirPlay.apk
   ```
   Confirm **"Allow"** on the TV the first time.
4. So that the picture opens by itself when a device connects, grant the "Display over other apps"
   permission once (Google TV usually has no settings page for it). **Repeat after every app update**,
   the Xiaomi box resets the permission when the app is updated:
   ```bash
   adb shell appops set com.tvmirror.receiver SYSTEM_ALERT_WINDOW allow
   ```

## Usage
1. **Open TV Mirror once** after installing. From then on the receiver runs in the background while the
   device is on, also after a restart ("Always ready"). The app does not have to be open.
2. The Apple device and the TV device must be on the **same network** (Wi-Fi or LAN, no guest network).
3. iPhone/iPad: Control Center → **Screen Mirroring** → choose the receiver.
   Mac: Control Center → **Screen Mirroring** → choose the receiver.
   The picture opens by itself, whatever app is running.
4. Settings: press **OK** on the remote on the app's start screen.
   - **Change name**
   - **Device approval** (default: on): new devices enter a code on their first connection
   - **Known devices**: list of approved devices; remove one or all
   - **Always ready** (default: on): runs in the background and starts with the device.
     Off = only active while the app is open.
   - **On connection, turn on the TV and open the picture** (default: on)

   By default the receiver is called "<device name> AirPlay" (e.g. "Xiaomi TV-Box AirPlay"). If the
   name equals the device name, the app appends "AirPlay": Android 14 never finishes announcing a
   service with the name the device already uses for its own services.
5. Stop: **Back** or **Home** on the remote, or "Stop Mirroring" on the Apple device. If the app opened
   by itself, it closes again afterwards and the TV shows what was on before.

## Device approval (code on first connection)
So that not every device on the network can put its screen on the TV:
1. A new iPhone/iPad/Mac connects → it asks for a code, and the TV shows a large 4-digit code (it opens
   by itself, even if another app is running).
2. Enter the code → the device is known from now on and connects without a code.
3. If nobody enters the code, it disappears after 90 seconds and becomes invalid.

Manage devices: press OK on the app's start screen → **Known devices**. A removed device has to enter
the code again next time. To switch it off: **Device approval** → "Off".

Limitation: Apple devices always ask for the code. A self-made AirPlay client could bypass it because of
how UxPlay implements pairing. It is meant to keep out guests and flatmates, not attackers on your
network.

## Send video
Instead of mirroring the screen, the iPhone only hands over the video and the TV device plays it itself
(ExoPlayer): full quality, the iPhone can be locked or used for something else, and its battery lasts
longer.
- **YouTube app:** open a video → Cast icon → **"AirPlay & Bluetooth devices"** → choose the receiver.
  (Choosing the device directly in the Cast menu uses the device's built-in Chromecast, not this app.)
- **Safari / other apps:** play the video → AirPlay icon → choose the receiver.
- Pause, seek and stop on the iPhone control the TV; the progress bar on the iPhone follows, and the
  volume buttons set the volume.
- On the TV: **OK** shows the controls, left/right seeks, **Back** ends the video.
- Tested with the YouTube app and a video website in Safari. Services with DRM (Netflix, Apple TV+,
  Disney+ …) do not work. The player identifies itself like an Apple TV (`AppleCoreMedia`) because some
  video servers only deliver to Apple's player.

## Standby: turn the TV on first
On the Xiaomi TV Box S, the receiver is **not reachable in standby**. The iPhone often still lists it,
but the connection fails. The reason is the firmware (verified in the system logs):
- About 10 seconds after switching off, it puts the box into deep sleep and ignores the wake locks of
  all apps.
- It only wakes up for network ports registered by system apps (Chromecast, Google TV remote), and even
  that works only during the first minute or two and not reliably. A wake port for AirPlay could be
  registered via ADB, but did not wake the box. The energy mode setting makes no difference.

**The convenient way:** turn the TV on. When the TV switches to the box's input, it wakes the box via
HDMI-CEC. Then connect from the iPhone; the picture opens by itself.
- HDMI-CEC must be on: *Settings → Display & Sound → HDMI-CEC* (the name varies by firmware). On the TV,
  CEC is called e.g. Anynet+ (Samsung), SimpLink (LG), Bravia Sync (Sony).
- Without the "Display over other apps" permission (installation, step 4) the picture does not open by
  itself; the app then shows a yellow hint.
- If a device connects while the screen is off but the box is awake, the app turns the screen on, and
  Android TV then also turns on the TV via HDMI-CEC.

Other devices may behave differently, see [Compatibility](#compatibility).

## What works / limitations
- ✅ Screen mirroring (H.264, up to 1920×1080, 60 fps) with hardware decoder
- ✅ Sound while mirroring (AAC-ELD), volume controlled from the Apple device
- ✅ Portrait and landscape (correct aspect ratio)
- ✅ Send video (YouTube app, Safari and other apps with an AirPlay button)
- ✅ Device approval: new devices need a one-time code from the TV
- ⚠️ Audio-only AirPlay (e.g. Music app without screen) uses ALAC; Android usually has no decoder for
  it, so it stays silent.
- ⚠️ DRM-protected content (Netflix, Apple TV+, Disney+) works neither by sending nor by mirroring; iOS
  shows it black when mirroring.
- ⚠️ Picture and sound are output immediately (low latency) and not synchronised by timestamp.
  Measured on the Xiaomi box: the picture comes about 80 ms before the sound (log tag `AVSync`), which
  is below what most people notice.
- ⚠️ Not reachable in standby on the Xiaomi box, see [Standby](#standby-turn-the-tv-on-first).

## Troubleshooting
- **Connection fails although the receiver is listed:** the device is in standby. Turn on the TV/device
  and connect again.
- **The iPhone keeps asking for the code:** enter the code currently shown on the TV (not an older one).
  If that does not help, remove the iPhone under "Known devices" and connect again.
- **Receiver not listed after a restart:** was the app opened once after installing? Is "Always ready" on?
- **Receiver not listed on the iPhone:** same network? Some routers block multicast/mDNS between Wi-Fi
  and LAN or between 2.4 and 5 GHz (disable "AP/client isolation").
- **Connection drops / black picture:** close and reopen the app. Logs via ADB:
  ```bash
  adb logcat -s UxPlay AirPlayNative AirPlayServer AirPlayService VideoDecoder AudioDecoder VideoPlayback AVSync
  ```

## Building
UxPlay and libplist are git submodules under `third_party/`. After cloning:
```bash
git submodule update --init
```
Requirements: JDK 17, Android SDK with platform 34, NDK 26.3 and CMake 3.22.1 (set `sdk.dir` in
`local.properties` or `ANDROID_HOME`).

```bash
./gradlew assembleRelease
```
Result: `app/build/outputs/apk/release/app-release.apk`. The release build is signed with the local
debug key (`~/.android/debug.keystore`) so it can be sideloaded directly; updates can only be installed
over a build signed with the same key.

## Project structure
| Part | File |
|---|---|
| AirPlay protocol (pairing, FairPlay, RTSP, RTP, NTP, HLS) | `third_party/UxPlay/lib` (UxPlay, GPL-3.0) |
| Binary plists | `third_party/libplist` (LGPL-2.1) |
| Cryptography | OpenSSL 1.1.1 (Google NDK package `com.android.ndk.thirdparty:openssl`) |
| JNI bridge | `app/src/main/cpp/airplay_jni.c` |
| mDNS via Android NsdManager | `app/src/main/cpp/dnssd_android.c`, `AirPlayServer.java` |
| Video decoder (MediaCodec → Surface) | `VideoDecoder.java` |
| Audio decoder (MediaCodec → AudioTrack) | `AudioDecoder.java` |
| Background service, opening the picture | `AirPlayService.java`, `BootReceiver.java` |
| Settings, known devices | `Prefs.java` |
| Send video (HLS/URL → ExoPlayer) | `VideoPlayback.java`, `PlayerActivity.java` (Media3, Apache-2.0) |
| A/V offset measurement | `SyncStats.java` |
| UI (Leanback/TV) | `MainActivity.java`, `res/layout/activity_main.xml` |

## License
TV Mirror is licensed under the **GNU General Public License v3.0** (see [LICENSE](LICENSE)), because it
includes code from UxPlay (GPL-3.0). Third-party components: libplist (LGPL-2.1), OpenSSL (OpenSSL
license), Media3 ExoPlayer (Apache-2.0).

**About distributing APKs:** the build currently bundles OpenSSL 1.1.1 (Google's NDK package). The
OpenSSL 1.x license is not compatible with the GPL for distributing compiled programs, and on Android
OpenSSL is not a system library (UxPlay points this out for its own packagers). Building for your own
use is fine; to distribute APKs, the app would first have to be linked against OpenSSL 3.0 or later
(Apache-2.0). That is why no prebuilt APK is published. Anyone distributing an APK must also provide
the source code under the GPL-3.0.

"AirPlay" is a trademark of Apple Inc. This app is not an Apple product and is not authorised by,
affiliated with or endorsed by Apple. It is also not affiliated with Xiaomi or Google.
