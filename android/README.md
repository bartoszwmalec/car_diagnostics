# OBD Garage for Android

An original, private OBD-II diagnostics app for the Vgate iCar2 (and other ELM327-type
adapters), written from scratch in Java with the Android framework only.

It is not a copy of, and has no connection with, any other OBD app. The OBD protocol
engine is the same one as in the Windows version, ported to Java.

**Status: tested on the PC with a simulator and run on a Samsung Galaxy S24+. First real
test (2005 Civic, 10 December 2026): connecting, scanning and live data worked, but the car
did not answer the fault-code requests; the raw traffic log was added to find out why.
Audi A4 1.8T (10 December 2026): connecting (KWP2000, 5-baud start), live data and fault
codes worked; the full scan failed because it reset the adapter while the session was open.
Fixed and covered by tests, not yet re-run in the car. The Toyota has not been tried.**

## Live values

Besides the usual engine values the dashboard shows, where the car supports them, the
wideband mixture (lambda) and the rear oxygen sensor, plus **estimated** fuel use and
consumption from the air flow, and totals for the time the app was reading. On K-line cars
the value you are graphing is read more often than the others.

## Status light

Top right: **Not connected** (grey), **Connecting** (amber), **Simulation** (purple),
**Connected** (green, a real car), **Disconnected** (orange), **Failure** (red: could not
connect, or the link was lost).

## Detect car

Tap **Detect car** before connecting. The app shows what the car reports about itself and
which profile fits: from the VIN, from your earlier confirmation of the same electronics,
or a labelled guess from the bus and sensors. Nothing is applied until you confirm.
Unrecognised cars use a generic profile with wide limits.

## What a scan reads

Fault codes (a silent stored or pending request is asked twice), readiness for all time
and for this drive cycle, freeze frame, every supported live value, VIN, software IDs,
protocol details, and on-board test results: mode 06 on CAN cars; oxygen sensor tests
(mode 05) and raw mode 06 on K-line cars. The K-line test reading follows the standard but
has not been confirmed on a real car. Past reports can be reopened, shared and deleted.
If the link drops during live data the app tries to reconnect once.

## Raw traffic log

Every command and reply between app and a real adapter (not the simulator) is recorded in the app's private storage
(one file per connection, the last 10 kept, 2 MB at most each). The VIN and Bluetooth
address are removed before writing. Live polling is recorded for the first three rounds,
then only if something goes wrong. On the **Log** tab, **Share raw log** sends it to an
app you choose and **Delete raw logs** removes it.

## What it does

- Connects over classic Bluetooth, Bluetooth LE or Wi-Fi, or to a built-in simulator.
- Live dashboard with min/max and a graph (tap a tile to graph it).
- Fault codes with plain-language meanings, and a guarded "clear codes".
- One-tap full scan: findings, readiness, freeze frame, live values, mode 06 on CAN cars.
  Reports are plain text (Markdown) that you can share to any app you choose.
- Adapter test: identifies the adapter and checks which commands it accepts.
- Profiles for the three cars (2003 Audi A4 1.8T, 2005 Honda Civic 1.6, 2015 Toyota RAV4 2.0).
  The expected values are general knowledge, not measured on your cars.

## Privacy

- **No dependencies at all.** `app/build.gradle` has no `dependencies` block, so no ad,
  analytics, crash-reporting or tracking library can be present. The APK is under 100 KB.
- **No advertising ID, no location, no storage permissions, no accounts, no backups.**
- **No internet access in practice.** The `INTERNET` permission exists only because Android
  requires it for the Wi-Fi adapter's local socket. The only socket in the app is in
  `WifiTransport`, and `AddressRules` refuses any address that is not a private network
  address (no DNS, IP literals only).
- All of this is enforced by `engine-tests/.../PrivacyTests.java`.
- Scan reports are kept in the app's private storage and leave the phone only when you tap Share.

## Permissions

| Permission | Why |
|---|---|
| Bluetooth connect / scan (Android 12+ "Nearby devices") | talk to your adapter; scan is flagged `neverForLocation` |
| Bluetooth, Bluetooth admin, fine location (Android 11 and older only) | the old way of scanning and connecting |
| Internet, network state | only the Wi-Fi adapter's local connection |

## Build (no downloads needed)

Uses Android Studio's own Java and only libraries already in your Gradle cache:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat --offline assembleDebug
```

The APK is `app\build\outputs\apk\debug\app-debug.apk`. You can also open this `android`
folder in Android Studio.

## Test

```powershell
.\run-engine-tests.cmd
```

Compiles the engine and runs 66 tests (decoding, scans of the three simulated cars, the
safety rules for clearing codes, the controller, and the privacy checks). No phone needed.

## Install on a phone

Enable USB debugging, connect the phone, then:

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
```

## Limits

- Not tested with real hardware. Bluetooth LE and Wi-Fi are the least certain.
- Generic OBD reaches the engine module (and a CVT on the RAV4). ABS, airbags and body
  modules need VCDS, HDS or Techstream.
- The adapter's device names, PIN (usually 1234) and 30-minute sleep come from seller pages.
- Debug-signed build for personal use.
