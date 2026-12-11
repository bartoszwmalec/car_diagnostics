"""The full diagnostic scan, its interpretation and the saved reports."""

import json
import re
from datetime import datetime
from pathlib import Path

from . import dtc, mode06, monitors, onboard, pids
from .elm327 import CAN_PROTOCOLS, PROTOCOL_NAMES, ElmError

DTC_MODES = (("stored", "03"), ("pending", "07"), ("permanent", "0A"))


def supported_pids(elm, mode="01"):
    """{ecu: set(pid)} discovered by walking the support bitmaps."""
    supported = {}
    for base in pids.SUPPORT_PIDS:
        suffix = "00" if mode == "02" else ""
        replies = elm.request(f"{mode}{base:02X}{suffix}")
        more = False
        for message in replies:
            data = message.data[3:] if mode == "02" else message.data[2:]
            if len(data) < 4:
                continue
            found = pids.parse_support_bitmap(base, data)
            supported.setdefault(message.ecu, set()).update(found)
            more = more or base + 0x20 in found
        if not more:
            break
    return supported


def read_value(elm, code):
    """{ecu: decoded value} for one live PID."""
    values = {}
    for message in elm.request(f"01{code:02X}"):
        if message.data[1:2] == [code]:
            value = pids.decode(code, message.data[2:])
            if value is not None:
                values[message.ecu] = value
    return values


def read_dtcs(elm):
    """{'stored'|'pending'|'permanent': {ecu: [codes]} or None if unanswered}."""
    result = {}
    is_can = elm.protocol in CAN_PROTOCOLS
    for kind, request in DTC_MODES:
        replies = elm.request(request, timeout=12)
        if not replies and kind != "permanent":
            replies = elm.request(request, timeout=12)  # slow K-line modules miss the first ask
        if not replies:
            result[kind] = None
            continue
        per_ecu = {}
        for message in replies:
            per_ecu.setdefault(message.ecu, []).extend(
                dtc.parse_dtc_payload(message.data, is_can))
        result[kind] = per_ecu
    return result


def codes_unanswered(dtcs):
    """True when the stored or pending list got no answer ("permanent" is optional)."""
    return dtcs.get("stored") is None or dtcs.get("pending") is None


def codes_headline(dtcs):
    """One line summing up a code read; never "no codes" unless the car answered."""
    total = sum(len(codes) for per_ecu in dtcs.values() if per_ecu
                for codes in per_ecu.values())
    if total:
        more = " (a list got no answer: there may be more)" if codes_unanswered(dtcs) else ""
        return f"{total} code(s) found{more}"
    if codes_unanswered(dtcs):
        return "Codes could NOT be read. This is not an all-clear."
    return "No codes reported"


def _ascii(data):
    return "".join(chr(b) for b in data if 32 <= b < 127).strip()


def read_vehicle_info(elm):
    """Mode 09: VIN, calibration IDs, verification numbers, module name."""
    info = {}
    is_can = elm.protocol in CAN_PROTOCOLS
    for item, key, width in ((0x02, "vin", 17), (0x04, "calibration_ids", 16),
                             (0x06, "cvns", 4), (0x0A, "ecu_name", 20),
                             (0x08, "usage_counters", 2)):
        if item == 0x08 and not is_can:
            continue  # in-use counters have a fixed layout only on CAN
        replies = elm.request(f"09{item:02X}", timeout=12)
        per_ecu = {}
        for message in sorted(replies, key=lambda m: (m.ecu, m.data[2:3])):
            # CAN: 49 item count data...  K-line: 49 item sequence 4-bytes
            per_ecu.setdefault(message.ecu, []).extend(message.data[3:])
        for ecu, data in per_ecu.items():
            if key == "vin":
                value = _ascii(data)[-17:]
            elif key == "ecu_name":
                value = _ascii(data)
            elif key == "usage_counters":
                value = ([f"ignition cycles {data[2] * 256 + data[3]}",
                          f"monitoring conditions met {data[0] * 256 + data[1]}"]
                         if len(data) >= 4 else [])
            elif key == "cvns":
                value = [bytes(data[i:i + 4]).hex().upper() for i in range(0, len(data) - 3, 4)]
            else:
                step = width if is_can or len(data) % width == 0 else len(data)
                value = [_ascii(data[i:i + step]) for i in range(0, len(data), step)]
                value = [v for v in value if v]
            if value:
                info.setdefault(ecu, {})[key] = value
    return info


def read_freeze_frame(elm):
    """{ecu: {'dtc': code, 'values': {...}}} for modules holding a freeze frame."""
    frames = {}
    for message in elm.request("020200"):
        if len(message.data) >= 5 and (message.data[3] or message.data[4]):
            frames[message.ecu] = {"dtc": dtc.decode_pair(*message.data[3:5]), "values": {}}
    if not frames:
        return {}
    supported = supported_pids(elm, mode="02")
    for ecu, frame in frames.items():
        for code in sorted(supported.get(ecu, ())):
            if code == 0x02 or code not in pids.PIDS:
                continue
            for message in elm.request(f"02{code:02X}00"):
                if message.ecu == ecu:
                    value = pids.decode(code, message.data[3:])
                    if value is not None:
                        frame["values"][pids.PIDS[code].key] = value
    return frames


def read_mode06(elm):
    if elm.protocol not in CAN_PROTOCOLS:
        return None  # the K-line variant of mode 06 is manufacturer-specific
    mids = {}
    for base in range(0x00, 0x100, 0x20):
        more = False
        for message in elm.request(f"06{base:02X}"):
            found = pids.parse_support_bitmap(base, message.data[2:])
            mids.setdefault(message.ecu, set()).update(found)
            more = more or base + 0x20 in found
        if not more:
            break
    results = []
    for mid in sorted(set().union(*mids.values()) if mids else ()):
        if mid % 0x20 == 0:
            continue
        for message in elm.request(f"06{mid:02X}", timeout=12):
            for record in mode06.parse(message.data):
                record["ecu"] = message.ecu
                results.append(record)
    return results


def _still_answers(elm):
    for _ in range(2):
        try:
            if elm.request("0100"):
                return True
        except ElmError:
            pass  # try once more, then reconnect
    return False


def run_scan(elm, car, status=print):
    """Run all eight steps and return a JSON-serialisable result."""
    result = {
        "car": car.key,
        "title": car.title,
        "time": datetime.now().isoformat(timespec="seconds"),
        "simulated": getattr(elm.transport, "simulated", False),
        "adapter": {"link": elm.transport.description},
        "errors": [],
    }

    def step(number, label, key, function, default):
        status(f"[{number}/8] {label}")
        try:
            result[key] = function()
        except ElmError as exc:
            result["errors"].append(f"{label}: {exc}")
            result[key] = default

    # Never reset the adapter while a connection is open: a K-line car (the Audi) keeps the
    # old session for some seconds and ignores the new request.
    already_open = elm.protocol is not None
    if not already_open:
        elm.initialize()
    result["adapter"].update(version=elm.version, unsupported=list(elm.unsupported))
    step(1, "Battery voltage", "voltage", elm.voltage, None)
    status("[2/8] Connecting to the control units")
    say = lambda text: status("      " + text)
    if already_open and _still_answers(elm):
        protocol = elm.protocol
        say("using the connection that is already open")
    elif already_open:
        protocol = elm.reconnect(car.protocols, status=say)
    else:
        protocol = elm.connect(car.protocols, status=say)
    result["protocol"] = {"number": protocol, "name": PROTOCOL_NAMES.get(protocol, "?")}
    result["protocol_text"] = elm.adapter_text("ATDP")
    result["key_words"] = None if protocol in CAN_PROTOCOLS else elm.adapter_text("ATKW")
    supported = supported_pids(elm)
    result["supported"] = {ecu: sorted(s) for ecu, s in supported.items()}
    step(3, "Vehicle information", "vehicle", lambda: read_vehicle_info(elm), {})

    def readiness():
        return {m.ecu: monitors.decode_status(m.data[2:])
                for m in elm.request("0101") if len(m.data) >= 6}

    step(4, "Check-engine light and readiness", "status", readiness, {})
    step(5, "Fault codes", "dtcs", lambda: read_dtcs(elm),
         {kind: None for kind, _ in DTC_MODES})
    step(6, "Freeze frame", "freeze_frame", lambda: read_freeze_frame(elm), {})

    def live():
        values = {}
        wanted = set().union(*supported.values()) if supported else set()
        for code in sorted(wanted):
            if code in pids.PIDS and code != 0x01:
                for ecu, value in read_value(elm, code).items():
                    values.setdefault(ecu, {})[pids.PIDS[code].key] = value
        return values

    step(7, "Live data", "live", live, {})
    step(8, "On-board test results", "mode06", lambda: read_mode06(elm), None)
    result["o2_tests"], result["legacy_tests"] = [], []
    if protocol not in CAN_PROTOCOLS:
        try:
            result["o2_tests"] = onboard.o2_tests(elm)
            result["legacy_tests"] = onboard.legacy_mode06(elm)
        except ElmError as exc:
            result["errors"].append(f"On-board test results: {exc}")
    result["findings"] = interpret(result, car)
    return result


def engine_ecu(result):
    """The module with the most live data is the engine controller."""
    live = result.get("live") or {}
    return max(live, key=lambda ecu: len(live[ecu]), default=None)


def interpret(result, car):
    """Plain-language findings as [(severity, text)]; severity: bad, warn, ok, info."""
    findings = []
    add = lambda severity, text: findings.append((severity, text))
    live = (result.get("live") or {}).get(engine_ecu(result), {})
    rpm = live.get("rpm")
    running = bool(rpm)
    coolant = live.get("coolant")
    warm = running and coolant is not None and coolant >= 75
    idle = running and live.get("speed", 0) == 0 and rpm < 1500

    volts = result.get("voltage")
    if volts is not None and rpm is not None:
        if running:
            low, high = car.running_volts
            if not low <= volts <= high:
                add("warn", f"Charging voltage {volts} V is outside {low}-{high} V.")
        elif volts < 12.0:
            add("bad", f"Battery is low at {volts} V with the engine off. Charge and test it.")
        elif volts < 12.4:
            add("warn", f"Battery resting voltage {volts} V is on the low side.")
        add("info", "Adapter voltage readings are approximate; confirm with a multimeter.")
    if rpm is None:
        add("warn", "No engine speed reading: voltage and idle checks were skipped.")
    elif not running:
        add("info", "Engine was not running: idle, fuel trim and airflow checks were skipped.")

    status = result.get("status") or {}
    if any(s["mil"] for s in status.values()):
        add("bad", "Check-engine light is commanded ON.")
    incomplete = sorted({name for s in status.values()
                         for name, done in s["monitors"].items() if not done})
    if incomplete:
        add("warn", "Readiness monitors not complete: " + ", ".join(incomplete) + ".")

    codes = []
    for kind, per_ecu in (result.get("dtcs") or {}).items():
        for ecu, found in (per_ecu or {}).items():
            for code in found:
                codes.append(code)
                add("bad" if kind != "pending" else "warn",
                    f"{kind.capitalize()} code {code} (module {ecu}): "
                    f"{dtc.describe(code, car.key)}.")
    for related, hint in car.weak_spots:
        if set(related) & set(codes):
            add("info", hint)
    dtcs = result.get("dtcs") or {}
    if dtcs.get("stored") is None or dtcs.get("pending") is None:
        add("warn", "Fault codes could not be read completely; do not treat this as 'no codes'.")
        if status:
            count = sum(s["dtc_count"] for s in status.values())
            light = "on" if any(s["mil"] for s in status.values()) else "off"
            add("info", f"The car's own status counts {count} stored code(s), check-engine light "
                        f"{light}. That is only a count, not the list.")
    elif not codes:
        add("ok", "No fault codes reported by the modules that answered.")

    if warm:
        total = live.get("stft1", 0) + live.get("ltft1", 0)
        if abs(total) > 10 and "stft1" in live:
            direction = "lean (adding fuel)" if total > 0 else "rich (removing fuel)"
            add("bad" if abs(total) > 20 else "warn",
                f"Total fuel trim {total:+.1f} % : running {direction}.")
        elif "stft1" in live:
            add("ok", f"Fuel trim {total:+.1f} % is within ±10 %.")
    if warm and idle:
        low, high = car.idle_rpm
        if not low <= rpm <= high:
            add("warn", f"Idle speed {rpm} rpm is outside the expected {low}-{high} rpm.")
        air = live.get(car.air_sensor)
        if air is not None:
            low, high = car.air_at_idle
            unit = "g/s" if car.air_sensor == "maf" else "kPa"
            if not low <= air <= high:
                add("warn", f"{car.air_sensor.upper()} at idle {air} {unit} is outside "
                            f"{low}-{high} {unit} (check with all loads off).")
    if running and coolant is not None:
        if coolant > car.coolant_warm[1]:
            add("bad", f"Coolant {coolant} °C is high. Watch for overheating.")
        elif coolant < car.coolant_warm[0]:
            if live.get("run_time", 0) > 900:
                add("warn", f"Coolant only {coolant} °C after 15+ minutes: suspect the "
                            "thermostat or temperature sensor.")
            else:
                add("info", f"Engine not warm yet ({coolant} °C): fuel trim and idle checks were "
                            "skipped. Scan again at about 80 °C.")
    if running:
        for key, value in live.items():
            if key.startswith("o2_nb_"):
                volts2 = float(str(value).split()[0])
                if volts2 > 1.0:
                    add("warn", f"O2 sensor {key[6:]} reads {volts2:g} V, above the usual "
                                "0.1-0.9 V. Check again with a warm engine; if it stays high, "
                                "suspect the sensor or its wiring.")
    for test in result.get("o2_tests") or []:
        if test["passed"] is False:
            add("warn", f"O2 test outside limits: {test['test']} = {test['value']}.")

    distance, warmups = live.get("clear_distance"), live.get("warmups")
    if (distance is not None and distance < 100) or (warmups is not None and warmups < 10):
        add("warn", f"Codes were cleared recently ({distance} km, {warmups} warm-ups ago). "
                    "Faults may not have reappeared yet.")

    failed = [t for t in result.get("mode06") or [] if not t["passed"]]
    for test in failed:
        add("warn", f"Mode 06: {test['monitor']} test {test['tid']} outside limits.")
    if result.get("mode06") and not failed:
        add("ok", f"All {len(result['mode06'])} mode 06 tests are within limits.")
    for error in result.get("errors", []):
        add("warn", f"Scan step failed - {error}")
    return findings


def to_markdown(result):
    out = [f"# {result['title']}", ""]
    if result["simulated"]:
        out += ["> **SIMULATED DATA - not from a real car.**", ""]
    out += [
        f"- Scanned: {result['time']}",
        f"- Adapter: {result['adapter'].get('version', '?')} via {scrub(result['adapter']['link'])}",
        f"- Protocol: {result['protocol']['name']}",
        *([f"- Adapter calls the protocol: {result['protocol_text']}"]
          if result.get("protocol_text") else []),
        *([f"- K-line key words: {result['key_words']}"] if result.get("key_words") else []),
        f"- Battery: {result.get('voltage')} V",
        "", "## Findings", "",
    ]
    marks = {"bad": "FAULT", "warn": "CHECK", "ok": "OK", "info": "NOTE"}
    out += [f"- **{marks[severity]}** {text}" for severity, text in result["findings"]]

    out += ["", "## Vehicle", ""]
    if not result.get("vehicle"):
        out.append("The car did not report a VIN or calibration data.")
    for ecu, info in (result.get("vehicle") or {}).items():
        for key, value in info.items():
            text = ", ".join(value) if isinstance(value, list) else value
            out.append(f"- {ecu} {key.replace('_', ' ')}: {text}")

    out += ["", "## Readiness", ""]
    for ecu, status in (result.get("status") or {}).items():
        out.append(f"Module {ecu}: light {'ON' if status['mil'] else 'off'}, "
                   f"{status['dtc_count']} code(s)")
        out += [f"- {name}: {'complete' if done else 'NOT complete'}"
                for name, done in status["monitors"].items()]
        out.append("")

    out += ["## Fault codes", ""]
    for kind, per_ecu in (result.get("dtcs") or {}).items():
        if per_ecu is None:
            out.append(f"- {kind}: no answer (mode not supported or read failed)")
            continue
        listed = [f"{code} ({dtc.describe(code, result['car'])}) [module {ecu}]"
                  for ecu, codes in per_ecu.items() for code in codes]
        out.append(f"- {kind}: {'; '.join(listed) or 'none'}")

    out += ["", "## Freeze frame", ""]
    if not result.get("freeze_frame"):
        out.append("None stored.")
    for ecu, frame in (result.get("freeze_frame") or {}).items():
        out.append(f"Module {ecu}, saved for {frame['dtc']}:")
        out += [_value_line(key, value) for key, value in frame["values"].items()]

    out += ["", "## Live data", ""]
    for ecu, values in (result.get("live") or {}).items():
        out += [f"### Module {ecu}", ""]
        out += [_value_line(key, value) for key, value in values.items()]
        out.append("")

    undecoded = sorted({f"0x{code:02X}" for codes in (result.get("supported") or {}).values()
                        for code in codes
                        if code % 0x20 and code != 0x01 and code not in pids.PIDS})
    if undecoded:
        out += ["The car also offers these, which this app cannot decode yet: "
                + ", ".join(undecoded), ""]
    for title, key in (("O2 sensor tests (mode 05)", "o2_tests"),
                       ("Mode 06 (K-line, raw maker-specific numbers)", "legacy_tests")):
        if result.get(key):
            out += [f"## {title}", ""]
            out += [f"- {t['test']}: {t['value']}"
                    + (f" ({t['limits']})" if t["limits"] else "")
                    + ("  FAIL" if t["passed"] is False else "") for t in result[key]]
            out.append("")

    out += ["## Mode 06", ""]
    if result.get("mode06") is None:
        out.append("CAN-format test results are not available on this car.")
    elif not result["mode06"]:
        out.append("No results reported.")
    else:
        out += ["| Monitor | Test | Value | Min | Max | Unit | Result |",
                "|---|---|---|---|---|---|---|"]
        out += [f"| {t['monitor']} | {t['tid']} | {t['value']} | {t['min']} | {t['max']} "
                f"| {t['unit']} | {'pass' if t['passed'] else 'FAIL'} |"
                for t in result["mode06"]]
    return "\n".join(out) + "\n"


def scrub(text):
    """Remove Bluetooth addresses, so a shared report does not identify the adapter."""
    address = r"([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"
    text = re.sub(r"\s*\(" + address + r"\)", "", text)
    return re.sub(address, "(address hidden)", text)


def _value_line(key, value):
    pid = pids.BY_KEY[key]
    return f"- {pid.name}: {value} {pid.unit}".rstrip()


def save(result, folder):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    stamp = result["time"].replace("-", "").replace(":", "").replace("T", "-")
    name = f"{result['car']}-{stamp}" + ("-SIM" if result["simulated"] else "")
    markdown, raw = folder / f"{name}.md", folder / f"{name}.json"
    counter = 2
    while markdown.exists() or raw.exists():  # never overwrite an earlier scan
        markdown, raw = folder / f"{name}-{counter}.md", folder / f"{name}-{counter}.json"
        counter += 1
    markdown.write_text(to_markdown(result), encoding="utf-8")
    raw.write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding="utf-8")
    return markdown, raw
