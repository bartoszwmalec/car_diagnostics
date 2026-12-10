"""Tests non-CAN (K-line) cars keep about their own sensors: mode 05 and pre-CAN mode 06.

Written from the J1979 description; not yet confirmed against a real car.
"""

from . import pids

O2_TESTS = {
    1: "rich-to-lean threshold", 2: "lean-to-rich threshold", 3: "low voltage for switch time",
    4: "high voltage for switch time", 5: "rich-to-lean switch time",
    6: "lean-to-rich switch time", 7: "minimum voltage", 8: "maximum voltage",
    9: "time between transitions",
}


def sensor_name(bit):
    return f"bank {bit // 4 + 1} sensor {bit % 4 + 1}"


def _scaled(tid, raw):
    if tid in (5, 6):
        return f"{raw * 0.004:.3f} s"
    if tid == 9:
        return f"{raw * 0.04:.2f} s"
    return f"{raw * 0.005:.3f} V"


def o2_sensor_bits(elm):
    bits = set()
    for message in elm.request("0113"):
        if len(message.data) >= 3:
            bits |= {bit for bit in range(8) if message.data[2] & (1 << bit)}
    return sorted(bits)


def o2_tests(elm):
    """[{'test', 'value', 'limits', 'passed'}] for every oxygen sensor."""
    results = []
    for bit in o2_sensor_bits(elm):
        sensor = 1 << bit
        supported = set()
        for message in elm.request(f"0500{sensor:02X}"):
            supported |= pids.parse_support_bitmap(0, message.data[3:])
        for tid in sorted(supported & set(O2_TESTS)):
            for message in elm.request(f"05{tid:02X}{sensor:02X}"):
                data = message.data
                if len(data) < 4:
                    continue
                limits, passed = "", None
                if len(data) >= 6 and (data[4] or data[5]):
                    limits = f"limits {_scaled(tid, data[4])} to {_scaled(tid, data[5])}"
                    passed = data[4] <= data[3] <= data[5]
                results.append({"test": f"{sensor_name(bit).capitalize()}, {O2_TESTS[tid]}",
                                "value": _scaled(tid, data[3]), "limits": limits,
                                "passed": passed})
    return results


def legacy_mode06(elm):
    """Pre-CAN mode 06: raw numbers whose meaning depends on the maker."""
    supported = set()
    for base in range(0, 0x100, 0x20):
        more = False
        for message in elm.request(f"06{base:02X}"):
            found = pids.parse_support_bitmap(base, message.data[3:])
            supported |= found
            more = more or base + 0x20 in found
        if not more:
            break
    results = []
    for tid in sorted(t for t in supported if t % 0x20):
        for message in elm.request(f"06{tid:02X}"):
            data = message.data
            if len(data) >= 7:
                kind = "minimum" if data[2] & 0x80 else "maximum"
                results.append({"test": f"Test 0x{tid:02X} component 0x{data[2] & 0x7F:02X}",
                                "value": str(data[3] * 256 + data[4]),
                                "limits": f"{kind} {data[5] * 256 + data[6]}", "passed": None})
    return results
