"""Find out which car the adapter is plugged into, using read-only requests.

A VIN settles the make. Many older cars report none, so the app then uses what
you confirmed before for the same electronics ("remembered"), and otherwise
guesses from the bus type and sensors. A guess is always labelled as one.
"""

from . import monitors, onboard, report
from .cars import CARS
from .elm327 import CAN_PROTOCOLS, PROTOCOL_NAMES

_MAKER_PREFIXES = {
    "Audi": "WAU WUA TRU", "Volkswagen": "WVW WVG WV1 WV2", "Skoda": "TMB", "SEAT": "VSS",
    "Honda": "JHM JHL SHH SHS NLA 1HG 2HG",
    "Toyota": "JTD JTE JTM JTN JTH SB1 VNK NMT 4T1 5TD",
    "BMW": "WBA WBS WBY", "Mercedes-Benz": "WDB WDD WDC W1K W1N", "Opel": "W0L W0V",
    "Ford": "WF0 1FA", "Renault": "VF1", "Peugeot": "VF3", "Citroen": "VF7", "Fiat": "ZFA",
    "Volvo": "YV1 YV4", "Mazda": "JMZ JM1", "Nissan": "JN1 SJN VSK", "Hyundai": "KMH TMA",
    "Kia": "KNA KNE U5Y", "Suzuki": "JSA TSM", "Mitsubishi": "JMB", "Subaru": "JF1 JF2",
    "Dacia": "UU1", "Land Rover": "SAL",
}
MAKERS = {prefix: name for name, prefixes in _MAKER_PREFIXES.items()
          for prefix in prefixes.split()}
REGIONS = {"J": "Japan", "K": "South Korea", "S": "United Kingdom", "W": "Germany",
           "V": "France or Spain", "Z": "Italy", "T": "Czechia or Hungary",
           "U": "Slovakia or Romania", "Y": "Sweden", "N": "Turkey", "1": "USA",
           "4": "USA", "5": "USA", "2": "Canada"}
_YEAR_CODES = "123456789ABCDEFGHJKLMNPRSTVWXY"  # 2001 ... 2030


def maker_of(vin):
    return MAKERS.get(vin[:3].upper()) if vin else None


def model_year_of(vin):
    """Model year from the 10th VIN character; not every maker uses it."""
    if not vin or len(vin) != 17 or vin[9] not in _YEAR_CODES:
        return None
    return str(2001 + _YEAR_CODES.index(vin[9]))


def fingerprint(identity):
    """What makes these electronics recognisable next time."""
    if identity.get("vin"):
        return "vin=" + identity["vin"]
    extra = ("cal=" + ",".join(identity["calibration_ids"]) if identity["calibration_ids"]
             else "pids=" + ",".join(map(str, identity["supported"])))
    return f"{identity['protocol']}|{','.join(identity['modules'])}|{extra}"


def match(identity, remembered):
    """Set identity['match'], ['confidence'] and ['reason']."""
    known = remembered.get(fingerprint(identity))
    if known in CARS:
        result = known, "remembered", "You confirmed this car before for the same electronics."
    elif identity.get("maker"):
        key = identity["maker"].lower()
        if key in CARS:
            result = key, "VIN", f"The VIN names the maker: {identity['maker']}."
        else:
            result = "other", "VIN", (f"The VIN says {identity['maker']}, which has no profile "
                                      "here; generic limits are used.")
    else:
        can = identity["protocol"] in CAN_PROTOCOLS
        if not can and identity["has_map"] and not identity["has_maf"] and identity["protocol"] == 3:
            result = "honda", "likely", ("A guess: older K-line bus (ISO 9141-2) and a manifold "
                                         "pressure sensor, like the Civic.")
        elif not can and identity["has_maf"] and identity["protocol"] in (4, 5):
            result = "audi", "likely", ("A guess: K-line KWP2000 bus and a mass air flow sensor, "
                                        "like the A4.")
        elif can:
            result = "other", "unknown", ("No VIN maker to go on, and almost every newer car "
                                          "uses this bus.")
        else:
            result = "other", "unknown", ("The bus and sensors do not point to one of the three "
                                          "profiles.")
    identity["match"], identity["confidence"], identity["reason"] = result
    return identity


def identify(elm, remembered=None, status=print):
    """Connect on whatever bus answers and collect everything that identifies the car."""
    status("Detecting the car: adapter and battery")
    elm.initialize()
    identity = {"adapter": elm.version, "voltage": elm.voltage()}
    protocol = elm.connect((6, 4, 3, 5), status=lambda text: status("  " + text))
    identity.update(protocol=protocol, protocol_name=PROTOCOL_NAMES.get(protocol, str(protocol)),
                    protocol_text=elm.adapter_text("ATDP"),
                    key_words=None if protocol in CAN_PROTOCOLS else elm.adapter_text("ATKW"))

    status("Detecting the car: control modules and values")
    supported = report.supported_pids(elm)
    every = sorted(set().union(*supported.values())) if supported else []
    identity.update(modules=sorted(supported), supported=every,
                    has_maf=0x10 in every or 0x66 in every, has_map=0x0B in every)

    status("Detecting the car: identification numbers")
    identity.update(vin=None, calibration_ids=[], cvns=[], ecu_name=None, usage=[])
    for info in report.read_vehicle_info(elm).values():
        if not identity["vin"] and len(info.get("vin", "")) == 17:
            identity["vin"] = info["vin"]
        identity["calibration_ids"] += info.get("calibration_ids", [])
        identity["cvns"] += info.get("cvns", [])
        identity["usage"] += info.get("usage_counters", [])
        identity["ecu_name"] = identity["ecu_name"] or info.get("ecu_name")
    vin = identity["vin"]
    identity["maker"] = maker_of(vin)
    identity["region"] = REGIONS.get(vin[0]) if identity["maker"] else None
    identity["model_year"] = model_year_of(vin) if identity["maker"] else None

    status("Detecting the car: status")
    for pid, key in ((0x1C, "obd_standard"), (0x51, "fuel_type")):
        values = report.read_value(elm, pid) if pid in every else {}
        identity[key] = values[min(values)] if values else None
    identity["oxygen_sensors"] = ([onboard.sensor_name(b) for b in onboard.o2_sensor_bits(elm)]
                                  if 0x13 in every else [])
    states = [monitors.decode_status(m.data[2:]) for m in elm.request("0101") if len(m.data) >= 6]
    identity["mil"] = any(s["mil"] for s in states) if states else None
    identity["dtc_count"] = sum(s["dtc_count"] for s in states) if states else None
    return match(identity, remembered or {})


def describe(identity):
    """The identity card as text."""
    light = identity.get("mil")
    rows = (
        ("VIN", identity.get("vin") or "not reported by this car"),
        ("Maker", identity.get("maker")), ("Built in", identity.get("region")),
        ("Model year (from VIN)", identity.get("model_year")),
        ("Bus", identity.get("protocol_name")),
        ("Adapter calls it", identity.get("protocol_text")),
        ("K-line key words", identity.get("key_words")),
        ("Modules answering", ", ".join(identity.get("modules", []))),
        ("Module name", identity.get("ecu_name")),
        ("Software (calibration) ID", ", ".join(identity.get("calibration_ids", []))),
        ("Software check numbers", ", ".join(identity.get("cvns", []))),
        ("Usage counters", ", ".join(identity.get("usage", []))),
        ("OBD standard", identity.get("obd_standard")), ("Fuel", identity.get("fuel_type")),
        ("Air measurement", "mass air flow sensor" if identity.get("has_maf")
         else "manifold pressure sensor" if identity.get("has_map") else None),
        ("Oxygen sensors", ", ".join(identity.get("oxygen_sensors", []))),
        ("Values it can report", len(identity.get("supported", []))),
        ("Check-engine light", None if light is None else "ON" if light else "off"),
        ("Stored codes counted", identity.get("dtc_count")),
        ("Battery", None if identity.get("voltage") is None else f"{identity['voltage']} V"),
    )
    return "\n".join(f"{label}: {value}" for label, value in rows
                     if value is not None and value != "")
