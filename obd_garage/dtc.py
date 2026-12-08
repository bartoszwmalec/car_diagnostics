"""Diagnostic trouble code decoding and descriptions."""

GENERIC = {
    "P0010": "Intake camshaft position actuator circuit (bank 1)",
    "P0011": "Intake camshaft timing over-advanced (bank 1)",
    "P0012": "Intake camshaft timing over-retarded (bank 1)",
    "P0014": "Exhaust camshaft timing over-advanced (bank 1)",
    "P0016": "Crankshaft / camshaft position correlation (bank 1 intake)",
    "P0030": "O2 sensor heater control circuit (B1S1)",
    "P0036": "O2 sensor heater control circuit (B1S2)",
    "P0101": "Mass air flow sensor range / performance",
    "P0102": "Mass air flow sensor circuit low",
    "P0103": "Mass air flow sensor circuit high",
    "P0105": "Manifold pressure sensor circuit",
    "P0106": "Manifold pressure sensor range / performance",
    "P0107": "Manifold pressure sensor circuit low",
    "P0108": "Manifold pressure sensor circuit high",
    "P0112": "Intake air temperature sensor circuit low",
    "P0113": "Intake air temperature sensor circuit high",
    "P0116": "Coolant temperature sensor range / performance",
    "P0117": "Coolant temperature sensor circuit low",
    "P0118": "Coolant temperature sensor circuit high",
    "P0121": "Throttle position sensor range / performance",
    "P0122": "Throttle position sensor circuit low",
    "P0123": "Throttle position sensor circuit high",
    "P0125": "Coolant too cold for closed-loop fuel control",
    "P0128": "Coolant below thermostat regulating temperature",
    "P0130": "O2 sensor circuit (B1S1)",
    "P0131": "O2 sensor circuit low voltage (B1S1)",
    "P0132": "O2 sensor circuit high voltage (B1S1)",
    "P0133": "O2 sensor slow response (B1S1)",
    "P0134": "O2 sensor no activity (B1S1)",
    "P0135": "O2 sensor heater circuit (B1S1)",
    "P0136": "O2 sensor circuit (B1S2)",
    "P0141": "O2 sensor heater circuit (B1S2)",
    "P0171": "System too lean (bank 1)",
    "P0172": "System too rich (bank 1)",
    "P0201": "Injector circuit, cylinder 1",
    "P0202": "Injector circuit, cylinder 2",
    "P0203": "Injector circuit, cylinder 3",
    "P0204": "Injector circuit, cylinder 4",
    "P0234": "Turbocharger overboost",
    "P0299": "Turbocharger underboost",
    "P0300": "Random / multiple cylinder misfire",
    "P0301": "Cylinder 1 misfire",
    "P0302": "Cylinder 2 misfire",
    "P0303": "Cylinder 3 misfire",
    "P0304": "Cylinder 4 misfire",
    "P0325": "Knock sensor 1 circuit",
    "P0327": "Knock sensor 1 circuit low",
    "P0328": "Knock sensor 1 circuit high",
    "P0335": "Crankshaft position sensor circuit",
    "P0336": "Crankshaft position sensor range / performance",
    "P0340": "Camshaft position sensor circuit",
    "P0341": "Camshaft position sensor range / performance",
    "P0351": "Ignition coil A primary / secondary circuit",
    "P0352": "Ignition coil B primary / secondary circuit",
    "P0353": "Ignition coil C primary / secondary circuit",
    "P0354": "Ignition coil D primary / secondary circuit",
    "P0401": "EGR flow insufficient",
    "P0411": "Secondary air injection incorrect flow",
    "P0420": "Catalyst efficiency below threshold (bank 1)",
    "P0440": "Evaporative emission system",
    "P0441": "EVAP incorrect purge flow",
    "P0442": "EVAP small leak",
    "P0455": "EVAP large leak",
    "P0456": "EVAP very small leak",
    "P0500": "Vehicle speed sensor",
    "P0505": "Idle air control system",
    "P0506": "Idle speed lower than expected",
    "P0507": "Idle speed higher than expected",
    "P0560": "System voltage",
    "P0562": "System voltage low",
    "P0563": "System voltage high",
    "P0601": "Control module memory checksum error",
    "P0606": "Control module processor fault",
    "P0700": "Transmission control system (ask the gearbox module)",
    "U0100": "Lost communication with engine control module",
    "U0101": "Lost communication with transmission control module",
    "U0121": "Lost communication with ABS control module",
}

# Manufacturer-specific codes: the same number means different things per make.
MAKE_SPECIFIC = {
    "audi": {
        "P1128": "Long-term fuel trim, system too lean (bank 1)",
        "P1136": "Long-term fuel trim add., system too lean (bank 1)",
        "P1297": "Pressure drop between turbocharger and throttle body (hose)",
    },
    "honda": {
        "P1259": "VTEC system malfunction",
        "P1297": "Electrical load detector (ELD) circuit low",
        "P1298": "Electrical load detector (ELD) circuit high",
        "P1457": "EVAP leak (canister side)",
    },
    "toyota": {
        "P1349": "Variable valve timing system (bank 1)",
    },
}


def decode_pair(high, low):
    """Turn the two raw bytes of a DTC into the usual P0123 text."""
    letter = "PCBU"[(high >> 6) & 3]
    return f"{letter}{(high >> 4) & 3}{high & 0x0F:X}{low:02X}"


def encode(code):
    """Inverse of decode_pair (used by the simulator)."""
    high = ("PCBU".index(code[0]) << 6) | (int(code[1]) << 4) | int(code[2], 16)
    return [high, int(code[3:5], 16)]


def parse_dtc_payload(payload, is_can):
    """Parse a mode 03/07/0A reply, including its leading service byte.

    CAN replies carry a count byte after the service byte; K-line replies do
    not and pad each frame with zero pairs.
    """
    body = list(payload[1:])
    if is_can and body:
        count, body = body[0], body[1:]
        body = body[: count * 2]
    codes = []
    for i in range(0, len(body) - 1, 2):
        if body[i] or body[i + 1]:
            codes.append(decode_pair(body[i], body[i + 1]))
    return codes


def describe(code, make=None):
    if make and code in MAKE_SPECIFIC.get(make, {}):
        return MAKE_SPECIFIC[make][code]
    if code in GENERIC:
        return GENERIC[code]
    if code[1] in "13":
        return "Manufacturer-specific code: check a service manual for this make"
    return "Standard code without a built-in description: search the code number"
