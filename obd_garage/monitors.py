"""Mode 01 PID 01: check-engine light and readiness monitors."""

CONTINUOUS = ("Misfire", "Fuel system", "Components")
SPARK = ("Catalyst", "Heated catalyst", "Evaporative system", "Secondary air",
         "A/C refrigerant", "Oxygen sensor", "Oxygen sensor heater", "EGR / VVT")
DIESEL = ("NMHC catalyst", "NOx / SCR", None, "Boost pressure", None,
          "Exhaust gas sensor", "PM filter", "EGR / VVT")


def decode_status(data):
    """Decode the four bytes of PID 01 into MIL, code count and monitors."""
    a, b, c, d = data[:4]
    monitors = {}
    for bit, name in enumerate(CONTINUOUS):
        if b & (1 << bit):
            monitors[name] = not b & (1 << (bit + 4))  # True = complete
    names = DIESEL if b & 0x08 else SPARK
    for bit, name in enumerate(names):
        if name and c & (1 << bit):
            monitors[name] = not d & (1 << bit)
    return {
        "mil": bool(a & 0x80),
        "dtc_count": a & 0x7F,
        "ignition": "compression" if b & 0x08 else "spark",
        "monitors": monitors,
    }
