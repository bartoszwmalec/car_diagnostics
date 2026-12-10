"""Command-line interface and interactive menu."""

import argparse
import csv
import json
import sys
import time
from datetime import datetime
from pathlib import Path

from . import discovery, dtc, guide, pids, report, traffic, transport
from .cars import CARS, PROFILES
from .elm327 import PROTOCOL_NAMES, Elm327, ElmError

ROOT = Path(__file__).resolve().parent.parent
CONFIG = ROOT / "config.json"
KNOWN_CARS = ROOT / "known_cars.json"   # holds VINs: excluded from git
REPORTS = ROOT / "reports"
LOGS = ROOT / "logs"
LIVE_DEFAULT = "rpm,speed,coolant,load,stft1,ltft1,maf,map,throttle,timing"


def load_adapter():
    try:
        return json.loads(CONFIG.read_text(encoding="utf-8")).get("adapter")
    except (OSError, ValueError, AttributeError):
        return None


def save_adapter(spec):
    if spec.startswith("sim"):
        print("The simulator is not saved as the default adapter.")
        return
    CONFIG.write_text(json.dumps({"adapter": spec}, indent=2), encoding="utf-8")
    print(f"Saved '{spec}' as the default adapter.")


def resolve_spec(args):
    """--adapter, else the saved default, else a paired OBD-looking device."""
    spec = args.adapter or load_adapter()
    if spec in (None, "auto"):
        found = transport.candidate_specs()
        if not found:
            raise transport.TransportError(
                "No adapter configured and none found among paired devices.\n"
                "Run 'obd guide connect', then 'obd discover'.")
        spec, name = found[0]
        print(f"Using paired device '{name}' ({spec}).")
    if spec == "wifi":
        spec = "wifi:"
    if spec == "sim":
        spec = f"sim:{getattr(args, 'car', None) or 'toyota'}"
    return spec


def open_elm(args):
    spec = resolve_spec(args)
    print(f"Opening {spec} ...")
    link = transport.open_transport(spec)
    if not getattr(link, "simulated", False):
        transport.wait_briefly()
    elm = Elm327(link, verbose=args.verbose)
    if not getattr(link, "simulated", False):
        log = traffic.TrafficLog(LOGS)
        log.start(f"{args.command} via {link.description}")
        elm.trace = log.line
    return spec, elm


def connect_car(elm, car):
    elm.initialize()
    protocol = elm.connect(car.protocols, status=lambda text: print("  " + text))
    print(f"Connected: {PROTOCOL_NAMES.get(protocol, protocol)}")
    return protocol


# -- commands ----------------------------------------------------------------

def cmd_discover(args):
    paired = transport.paired_bluetooth_devices()
    ports = transport.bluetooth_com_ports()
    print("Paired Bluetooth devices:")
    if not paired:
        print("  none found")
    for mac, name in sorted(paired.items(), key=lambda kv: kv[1]):
        likely = bool(transport.ADAPTER_NAME_RE.search(name))
        com = f"  or com:{ports[mac]}" if mac in ports else ""
        print(f"  {'*' if likely else ' '} {name or '(unnamed)':24} bt:{mac}{com}")
    print("  (* = looks like an OBD adapter)")
    if args.ble:
        print("\nScanning for Bluetooth LE devices (8 s)...")
        for name, address in sorted(transport.scan_ble()):
            likely = bool(transport.ADAPTER_NAME_RE.search(name))
            print(f"  {'*' if likely else ' '} {name or '(unnamed)':24} ble:{address}")
    else:
        print("\nFor the Bluetooth 4.0 version run: obd discover --ble")
    return 0


def cmd_adapter(args):
    """Identify the adapter and test its firmware. The car need not be running."""
    spec, elm = open_elm(args)
    try:
        info = elm.probe()
    finally:
        elm.close()
    print(f"\nReports itself as : {info['version']}")
    print(f"Description       : {info['description'] or 'not reported'}")
    print(f"STN chip          : {info['stn'] or 'no (ELM327-compatible)'}")
    print(f"Voltage at port   : {info['voltage']} V")
    print("\nFirmware command check:")
    for command, label, ok in info["probes"]:
        print(f"  {'ok     ' if ok else 'MISSING'} {command:8} {label}")
    print("\nAccepting a command does not prove it works; a real scan of each car does.")
    if args.save:
        save_adapter(spec)
    return 0


def load_known_cars():
    try:
        return dict(json.loads(KNOWN_CARS.read_text(encoding="utf-8")))
    except (OSError, ValueError, TypeError):
        return {}


def remember_car(identity, key):
    known = load_known_cars()
    known[discovery.fingerprint(identity)] = key
    KNOWN_CARS.write_text(json.dumps(known, indent=2), encoding="utf-8")


def cmd_identify(args):
    spec, elm = open_elm(args)
    try:
        identity = discovery.identify(elm, load_known_cars())
    finally:
        elm.close()
    car = CARS[identity["match"]]
    print(f"\n{discovery.describe(identity)}\n")
    print(f"Match: {car.title}  ({identity['confidence']})\n{identity['reason']}")
    if args.remember:
        if spec.startswith("sim"):
            print("Simulated cars are not remembered.")
        else:
            remember_car(identity, args.remember)
            print(f"Remembered these electronics as: {CARS[args.remember].title}")
    return 0


def cmd_check(args):
    car = CARS[args.car]
    spec, elm = open_elm(args)
    try:
        connect_car(elm, car)
        print(f"Adapter: {elm.version}")
        print(f"Voltage: {elm.voltage()} V")
        replies = elm.request("0100")
        print("Modules answering: " + ", ".join(sorted({m.ecu for m in replies})))
        if elm.unsupported:
            print("Commands this adapter rejected: " + ", ".join(elm.unsupported))
    finally:
        elm.close()
    if args.save:
        save_adapter(spec)
    return 0


def cmd_scan(args):
    car = CARS[args.car]
    _, elm = open_elm(args)
    try:
        result = report.run_scan(elm, car)
    finally:
        elm.close()
    markdown, raw = report.save(result, args.out)
    print("\nFindings:")
    for severity, text in result["findings"]:
        print(f"  [{severity.upper():4}] {text}")
    print(f"\nReport:   {markdown}\nRaw data: {raw}")
    return 0


def cmd_dtc(args):
    car = CARS[args.car]
    _, elm = open_elm(args)
    try:
        connect_car(elm, car)
        results = report.read_dtcs(elm)
    finally:
        elm.close()
    for kind, per_ecu in results.items():
        print(f"\n{kind.capitalize()} codes:")
        if per_ecu is None:
            print("  no answer (mode not supported or read failed)")
            continue
        codes = [(ecu, code) for ecu, found in per_ecu.items() for code in found]
        if not codes:
            print("  none")
        for ecu, code in codes:
            print(f"  {code}  [module {ecu}]  {dtc.describe(code, car.key)}")
    return 0


def cmd_live(args):
    car = CARS[args.car]
    keys = [k.strip() for k in args.pids.split(",") if k.strip()]
    unknown = [k for k in keys if k not in pids.BY_KEY]
    if unknown:
        print(f"Unknown parameter(s): {', '.join(unknown)}")
        print("Available: " + ", ".join(sorted(pids.BY_KEY)))
        return 2
    _, elm = open_elm(args)
    handle = None
    try:
        connect_car(elm, car)
        supported = set().union(*report.supported_pids(elm).values() or [set()])
        keys = [k for k in keys if pids.BY_KEY[k].code in supported]
        if not keys:
            print("The car supports none of the requested parameters.")
            return 1
        writer = None
        if args.csv:
            path = Path(args.csv)
            path.parent.mkdir(parents=True, exist_ok=True)
            handle = path.open("w", newline="", encoding="utf-8")
            writer = csv.writer(handle)
            writer.writerow(["time"] + keys)
        print("Press Ctrl+C to stop.\n")
        sample = 0
        try:
            while not args.count or sample < args.count:
                values = {}
                for key in keys:
                    found = report.read_value(elm, pids.BY_KEY[key].code)
                    # Several modules may answer; the lowest address is the engine.
                    values[key] = found[min(found)] if found else ""
                print("   ".join(f"{k}: {values[k]} {pids.BY_KEY[k].unit}".rstrip()
                                 for k in keys))
                if writer:
                    writer.writerow([datetime.now().isoformat(timespec="milliseconds")]
                                    + [values[k] for k in keys])
                    handle.flush()
                sample += 1
                if not args.count or sample < args.count:
                    time.sleep(args.interval)
        except KeyboardInterrupt:
            print("\nStopped.")
    finally:
        if handle:
            handle.close()
        elm.close()
    if args.csv:
        print(f"Saved {args.csv}")
    return 0


def cmd_clear(args):
    car = CARS[args.car]
    _, elm = open_elm(args)
    try:
        connect_car(elm, car)
        rpm = report.read_value(elm, 0x0C)
        if not rpm:
            print("Cannot confirm the engine is stopped (no rpm reading); not clearing.")
            return 1
        if any(rpm.values()):
            print("Stop the engine (ignition ON, engine OFF) before clearing codes.")
            return 1
        current = report.read_dtcs(elm)
        listed = sorted({c for per in current.values() if per for cs in per.values() for c in cs})
        print("Current codes: " + report.codes_headline(current)
              + (f" - {', '.join(listed)}" if listed else ""))
        print("Clearing erases codes, the freeze frame, readiness monitors and test results.\n"
              "It does not repair anything. Run 'scan' first to keep a copy.")
        if input("Type CLEAR to continue: ").strip() != "CLEAR":
            print("Nothing was changed.")
            return 0
        if elm.request("04", timeout=15):
            print("The car accepted the clear request. Turn the ignition off for 30 s.")
            return 0
        print("No confirmation from the car; read the codes again to check.")
        return 1
    finally:
        elm.close()


RAW_DANGEROUS = ("04", "08", "ATPP", "ATMA", "ATBRD", "ATLP")


def cmd_raw(args):
    _, elm = open_elm(args)
    print("Type ELM327 / OBD commands (e.g. ATRV, ATDP, 010C). Empty line quits.")
    try:
        elm.initialize()
        while True:
            try:
                text = input("obd> ").strip()
            except (EOFError, KeyboardInterrupt):
                print()
                break
            if not text:
                break
            if text.replace(" ", "").upper().startswith(RAW_DANGEROUS):
                if input("This can change the car or adapter. Type YES to send: ") != "YES":
                    continue
            try:
                print("\n".join(elm.command(text, timeout=30)))
            except ElmError as exc:
                print(exc)
            finally:
                if text.replace(" ", "").startswith(("04", "08")):
                    elm.forget_last_command()
    finally:
        elm.close()
    return 0


def cmd_demo(args):
    for key, car in ((k, CARS[k]) for k in PROFILES):
        print(f"\n=== {car.title} (SIMULATED) ===")
        elm = Elm327(transport.open_transport(f"sim:{key}"), verbose=args.verbose)
        try:
            result = report.run_scan(elm, car)
        finally:
            elm.close()
        markdown, _ = report.save(result, args.out)
        for severity, text in result["findings"]:
            print(f"  [{severity.upper():4}] {text}")
        print(f"Report: {markdown}")
    print("\nAll of the above is invented demo data.")
    return 0


def cmd_guide(args):
    print(guide.show(args.topic))
    return 0


def cmd_gui(args):
    from .gui import run_gui
    return run_gui()


# -- parsing -------------------------------------------------------------------

def build_parser():
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--adapter", help="com:COM5, bt:<MAC>, ble:<MAC|name>, wifi, sim")
    common.add_argument("--verbose", action="store_true", help="show raw adapter traffic")

    parser = argparse.ArgumentParser(prog="obd", description="OBD Garage diagnostics")
    sub = parser.add_subparsers(dest="command")

    def add(name, function, help_text, car=False):
        p = sub.add_parser(name, help=help_text, parents=[common])
        p.set_defaults(function=function)
        if car:
            p.add_argument("--car", required=True, choices=CARS)
        return p

    add("discover", cmd_discover, "find the adapter").add_argument("--ble", action="store_true")
    add("adapter", cmd_adapter, "identify and test the adapter").add_argument(
        "--save", action="store_true")
    identify = add("identify", cmd_identify, "detect which car is connected")
    identify.add_argument("--car", choices=CARS, help="with sim: which car to simulate")
    identify.add_argument("--remember", choices=CARS,
                          help="remember these electronics as this car")
    add("check", cmd_check, "test the connection to a car", car=True).add_argument(
        "--save", action="store_true")
    add("scan", cmd_scan, "full diagnostic scan", car=True).add_argument(
        "--out", default=str(REPORTS))
    add("dtc", cmd_dtc, "read fault codes", car=True)
    live = add("live", cmd_live, "show live data", car=True)
    live.add_argument("--pids", default=LIVE_DEFAULT)
    live.add_argument("--interval", type=float, default=0.5)
    live.add_argument("--count", type=int, default=0, help="stop after N samples")
    live.add_argument("--csv", help="also log to this CSV file")
    add("clear", cmd_clear, "clear fault codes (asks first)", car=True)
    add("raw", cmd_raw, "type adapter commands yourself")
    add("gui", cmd_gui, "open the desktop window")
    add("menu", lambda args: menu(), "text menu instead of the window")
    add("demo", cmd_demo, "simulated scan of all three cars").add_argument(
        "--out", default=str(REPORTS))
    add("guide", cmd_guide, "connection and car guides").add_argument(
        "topic", choices=["connect", *CARS])
    return parser


SESSION = {"adapter": None}   # adapter chosen from the menu, used until you quit
NEEDS_ADAPTER = {"adapter", "identify", "check", "scan", "dtc", "live", "clear", "raw"}

MENU = (
    ("Connection guide", ["guide", "connect"]),
    ("Find the adapter", ["discover"]),
    ("Find the adapter (Bluetooth 4.0 / BLE)", ["discover", "--ble"]),
    ("Choose the adapter for this session (sim, bt:..., auto)", ["_choose"]),
    ("Test the adapter (and save it)", ["adapter", "--save", "--adapter"]),
    ("Detect which car is connected", ["identify"]),
    ("Test the connection to a car", ["check", "--car"]),
    ("Full scan", ["scan", "--car"]),
    ("Read fault codes", ["dtc", "--car"]),
    ("Live data", ["live", "--car"]),
    ("Clear fault codes", ["clear", "--car"]),
    ("Car information sheet", ["guide"]),
    ("Demo (simulated)", ["demo"]),
)


def menu():
    while True:
        print("\nOBD Garage")
        for number, (label, _) in enumerate(MENU, start=1):
            print(f"  {number:2}. {label}")
        print("   0. Quit")
        try:
            choice = input("> ").strip()
            if choice in ("0", "q", ""):
                return 0
            if not choice.isdigit() or not 1 <= int(choice) <= len(MENU):
                continue
            argv = list(MENU[int(choice) - 1][1])
            if argv == ["_choose"]:
                SESSION["adapter"] = input("Adapter (sim, com:COM5, bt:<MAC>, ble:<MAC>, "
                                           "wifi, auto): ").strip() or None
                print(f"Adapter for this session: {SESSION['adapter'] or 'saved default'}")
                continue
            if argv[-1] == "--car" or argv == ["guide"]:
                key = input(f"Car ({', '.join(CARS)}): ").strip().lower()
                if key not in CARS:
                    print("Unknown car.")
                    continue
                argv.append(key)
            elif argv[-1] == "--adapter":
                spec = input("Adapter (Enter = auto-detect): ").strip()
                argv.append(spec or "auto")
        except (EOFError, KeyboardInterrupt):
            print()
            return 0
        run(argv)


def run(argv):
    if (SESSION["adapter"] and argv and argv[0] in NEEDS_ADAPTER
            and "--adapter" not in argv):
        argv = argv + ["--adapter", SESSION["adapter"]]
    args = build_parser().parse_args(argv)
    try:
        return args.function(args)
    except (transport.TransportError, ElmError) as exc:
        print(f"\nError: {exc}", file=sys.stderr)
        return 1
    except OSError as exc:
        print(f"\nFile or system error: {exc}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nInterrupted.")
        return 130


def main(argv=None):
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="replace")  # old Windows code pages
    argv = sys.argv[1:] if argv is None else argv
    if argv:
        return run(argv)
    try:
        import tkinter  # noqa: F401
    except ImportError:
        return menu()  # no desktop toolkit: fall back to the text menu
    return run(["gui"])
