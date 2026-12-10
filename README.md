# OBD Garage (Windows, Vgate iCar2)

Diagnostics for three cars through a Vgate iCar2 ELM327-type adapter:

| Key | Car | Expected bus |
|---|---|---|
| `audi` | 2003 Audi A4 B6 Avant 1.8T (BEX) | K-line, KWP2000 |
| `honda` | 2005 Honda Civic 1.6 D16V1 | K-line, ISO 9141-2 |
| `toyota` | 2015 Toyota RAV4 2.0 3ZR-FAE | CAN 500k |

Status: tested only against a built-in simulator. **Not yet tried with the real
adapter or any car.**

This is a rebuild of an earlier Linux version, written from that session's
description rather than its code.

## Start

Needs Python 3.10 or newer (with Tkinter, which is included by default).
Double-click `obd.cmd`, or in PowerShell from this folder:

```powershell
.\obd.cmd
```

This opens the desktop window: live gauges with min/max and a graph (click a
tile to graph it), a fault-code table, a one-click full scan that saves a
report, CSV recording, and an adapter log. Pick **Simulator (demo)** as the
adapter to try everything without hardware. Other entry points:

```powershell
.\obd.cmd demo
```

```powershell
.\obd.cmd guide connect
```

```powershell
.\obd.cmd menu
```

## Android app

An original Android version lives in [`android/`](android/README.md): the same engine
ported to Java, no third-party libraries, and its own privacy tests. It builds offline
with Android Studio's tools. Run on a phone with the simulator; not yet with a real adapter or a car.

## Detecting the car

**Detect car** (window) or `.\obd.cmd identify` connects on whatever bus answers and
shows what the car says about itself: VIN and maker if reported, bus, modules, software
IDs, sensors, light and code count. A VIN settles the make. Without one the app uses what
you confirmed before for the same electronics, and otherwise guesses from the bus and
sensors, always labelled as a guess. Unrecognised cars get a generic profile.

## Privacy

The app is built to be private, and a test (`tests\test_privacy.py`) enforces it:
no ads, no analytics, no accounts, no update checks, no internet libraries. It
only connects to your own adapter (Bluetooth, or the adapter's own Wi-Fi). Scan
reports and CSV logs stay in `reports\` and `logs\` and are excluded from git
because they can contain your VIN.

## Which iCar2 do you have?

| Version | Adapter setting | Extra install |
|---|---|---|
| Bluetooth 3.0 | `bt:<MAC>` | none |
| Bluetooth 3.0 via COM port | `com:COM5` | `py -m pip install pyserial` |
| Bluetooth 4.0 / BLE | `ble:<MAC>` | `py -m pip install bleak` |
| Wi-Fi | `wifi` | none |

`.\obd.cmd discover` (add `--ble` for the 4.0 version) shows what to type.

## First time in a car

```powershell
.\obd.cmd adapter --adapter bt:AA:BB:CC:DD:EE:FF --save
```

```powershell
.\obd.cmd check --car toyota
```

```powershell
.\obd.cmd scan --car toyota
```

## Commands

| Command | What it does |
|---|---|
| `discover` | list paired and nearby adapters |
| `adapter` | identify the adapter and test its firmware commands |
| `check --car X` | connect and show protocol, voltage, modules |
| `scan --car X` | full scan; saves Markdown and JSON in `reports\` |
| `dtc --car X` | stored, pending and permanent codes |
| `live --car X [--csv file]` | live values |
| `clear --car X` | clear codes (engine off, asks you to type CLEAR) |
| `identify` | detect which car is connected |
| `raw` | type commands to the adapter |
| `gui` / `menu` | desktop window / text menu |
| `demo` | simulated scan, files marked `-SIM` |
| `guide connect\|audi\|honda\|toyota` | built-in help |

Add `--verbose` to see raw traffic, `--adapter sim` to try any command without hardware.

## Troubleshooting

- `DLL load failed while importing _ctypes`: the Python install is missing
  `libffi-8.dll`. The app itself still works (use `bt:<MAC>`), but pyserial
  (`com:COMx`) needs ctypes. Repair or reinstall Python from python.org to fix it.

## Limits

- Generic OBD reaches the engine (and a CVT on the RAV4). ABS, airbags, body
  modules and cluster mileage need VCDS, HDS or Techstream.
- Car details and typical values are general knowledge, not verified on your cars.
- Mode 06 is read on CAN only.
- Device names, PIN and sleep time of the iCar2 come from seller pages.

## Tests

```powershell
py -m unittest discover -s tests -v
```
