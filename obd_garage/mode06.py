"""Mode 06 on-board monitoring test results (CAN format only)."""

MID_NAMES = {
    0x01: "O2 sensor B1S1", 0x02: "O2 sensor B1S2",
    0x21: "Catalyst B1", 0x31: "EGR B1", 0x35: "Variable valve timing B1",
    0x39: "EVAP (cap off)", 0x3A: "EVAP (large leak)", 0x3B: "EVAP (small leak)",
    0x3C: "EVAP (very small leak)", 0x3D: "EVAP purge flow",
    0x41: "O2 heater B1S1", 0x42: "O2 heater B1S2",
    0x81: "Fuel system B1", 0xA1: "Misfire (all cylinders)",
    0xA2: "Misfire cylinder 1", 0xA3: "Misfire cylinder 2",
    0xA4: "Misfire cylinder 3", 0xA5: "Misfire cylinder 4",
}

# Unit-and-scaling IDs: (factor, offset, unit). Unknown IDs are shown raw.
SCALING = {
    0x01: (1, 0, ""), 0x04: (0.001, 0, ""), 0x07: (0.25, 0, "rpm"),
    0x0A: (0.000122, 0, "V"), 0x0B: (0.001, 0, "V"), 0x0E: (0.001, 0, "A"),
    0x10: (0.001, 0, "s"), 0x16: (0.1, -40, "°C"), 0x17: (0.01, 0, "kPa"),
    0x1D: (0.0000305, 0, "lambda"), 0x24: (1, 0, "counts"),
    0x2F: (0.01, 0, "%"), 0x81: (1, 0, ""), 0x8D: (0.00390625, 0, "mA"),
}


def parse(payload):
    """Parse a '46 ...' payload made of 9-byte test records."""
    results = []
    body = list(payload[1:])
    for i in range(0, len(body) - 8, 9):
        mid, tid, uas, *rest = body[i:i + 9]
        value, low, high = (rest[j] * 256 + rest[j + 1] for j in (0, 2, 4))
        if uas & 0x80:  # signed scaling IDs
            value, low, high = (v - 65536 if v > 32767 else v for v in (value, low, high))
        factor, offset, unit = SCALING.get(uas, (1, 0, "raw"))

        def scale(v):
            return float(f"{v * factor + offset:.4g}")

        results.append({
            "mid": mid,
            "monitor": MID_NAMES.get(mid, f"Monitor 0x{mid:02X}"),
            "tid": tid,
            "value": scale(value),
            "min": scale(low),
            "max": scale(high),
            "unit": unit,
            "passed": low <= value <= high,
        })
    return results
