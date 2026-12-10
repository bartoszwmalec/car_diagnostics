"""SAE J1979 mode 01/02 parameter definitions and decoders."""

from dataclasses import dataclass
from typing import Callable


@dataclass(frozen=True)
class Pid:
    code: int
    key: str
    name: str
    unit: str
    size: int
    decode: Callable


def _u8(d):
    return d[0]


def _u16(d):
    return d[0] * 256 + d[1]


def _percent(d):
    return round(d[0] * 100 / 255, 1)


def _temp(d):
    return d[0] - 40


def _trim(d):
    return round((d[0] - 128) * 100 / 128, 1)


def _cat_temp(d):
    return round(_u16(d) / 10 - 40, 1)


def _o2_narrow(d):
    volts = d[0] * 0.005
    trim = "" if d[1] == 0xFF else f", trim {_trim(d[1:2]):+.1f} %"
    return f"{volts:.3f} V{trim}"


def _o2_wide_voltage(d):
    return f"lambda {_u16(d) * 2 / 65536:.3f}, {((d[2] << 8) | d[3]) * 8 / 65536:.3f} V"


def _o2_wide_current(d):
    return f"lambda {_u16(d) * 2 / 65536:.3f}, {((d[2] << 8) | d[3]) / 256 - 128:.2f} mA"


def _open_this_cycle(d):
    from .monitors import decode_status
    names = [name for name, done in decode_status(d)["monitors"].items() if not done]
    return ", ".join(names) or "none"


_FUEL_SYSTEM = {
    0: "not present",
    1: "open loop (cold)",
    2: "closed loop",
    4: "open loop (load / fuel cut)",
    8: "open loop (FAULT)",
    16: "closed loop (sensor FAULT)",
}

_OBD_STANDARD = {
    1: "OBD-II (CARB)", 2: "OBD (EPA)", 3: "OBD and OBD-II", 6: "EOBD",
    7: "EOBD and OBD-II", 9: "EOBD, OBD and OBD-II", 10: "JOBD",
    11: "JOBD and OBD-II", 12: "JOBD and EOBD", 13: "JOBD, EOBD and OBD-II",
}

_FUEL_TYPE = {1: "petrol", 2: "methanol", 3: "ethanol", 4: "diesel", 5: "LPG",
              6: "CNG", 9: "bi-fuel on petrol", 12: "bi-fuel on LPG"}

PIDS = {p.code: p for p in [
    Pid(0x03, "fuel_system", "Fuel system status", "", 2,
        lambda d: _FUEL_SYSTEM.get(d[0], f"0x{d[0]:02X}")),
    Pid(0x04, "load", "Calculated engine load", "%", 1, _percent),
    Pid(0x05, "coolant", "Coolant temperature", "°C", 1, _temp),
    Pid(0x06, "stft1", "Short-term fuel trim B1", "%", 1, _trim),
    Pid(0x07, "ltft1", "Long-term fuel trim B1", "%", 1, _trim),
    Pid(0x08, "stft2", "Short-term fuel trim B2", "%", 1, _trim),
    Pid(0x09, "ltft2", "Long-term fuel trim B2", "%", 1, _trim),
    Pid(0x0A, "fuel_pressure", "Fuel pressure", "kPa", 1, lambda d: d[0] * 3),
    Pid(0x0B, "map", "Intake manifold pressure", "kPa", 1, _u8),
    Pid(0x0C, "rpm", "Engine speed", "rpm", 2, lambda d: round(_u16(d) / 4)),
    Pid(0x0D, "speed", "Vehicle speed", "km/h", 1, _u8),
    Pid(0x0E, "timing", "Ignition timing advance", "°", 1, lambda d: d[0] / 2 - 64),
    Pid(0x0F, "iat", "Intake air temperature", "°C", 1, _temp),
    Pid(0x10, "maf", "Mass air flow", "g/s", 2, lambda d: round(_u16(d) / 100, 2)),
    Pid(0x11, "throttle", "Throttle position", "%", 1, _percent),
    Pid(0x12, "sec_air", "Secondary air status", "", 1, lambda d: f"0x{d[0]:02X}"),
    Pid(0x13, "o2_present", "O2 sensors present (bitmap)", "", 1, lambda d: f"0x{d[0]:02X}"),
    *[Pid(0x14 + i, f"o2_nb_{i + 1}", f"O2 sensor {i + 1} (voltage)", "", 2, _o2_narrow)
      for i in range(8)],
    Pid(0x1C, "obd_standard", "OBD standard", "", 1,
        lambda d: _OBD_STANDARD.get(d[0], f"code {d[0]}")),
    Pid(0x1D, "o2_present_4b", "O2 sensors present (4 banks)", "", 1, lambda d: f"0x{d[0]:02X}"),
    Pid(0x1F, "run_time", "Time since engine start", "s", 2, _u16),
    Pid(0x21, "mil_distance", "Distance with check-engine light on", "km", 2, _u16),
    Pid(0x22, "rail_pressure_rel", "Fuel rail pressure (relative)", "kPa", 2,
        lambda d: round(_u16(d) * 0.079, 1)),
    Pid(0x23, "rail_pressure", "Fuel rail gauge pressure", "kPa", 2, lambda d: _u16(d) * 10),
    *[Pid(0x24 + i, f"o2_wv_{i + 1}", f"Wideband O2 {i + 1} (voltage)", "", 4, _o2_wide_voltage)
      for i in range(8)],
    Pid(0x2C, "egr_cmd", "Commanded EGR", "%", 1, _percent),
    Pid(0x2D, "egr_error", "EGR error", "%", 1, _trim),
    Pid(0x2E, "evap_purge", "Commanded EVAP purge", "%", 1, _percent),
    Pid(0x2F, "fuel_level", "Fuel tank level", "%", 1, _percent),
    Pid(0x30, "warmups", "Warm-ups since codes cleared", "", 1, _u8),
    Pid(0x31, "clear_distance", "Distance since codes cleared", "km", 2, _u16),
    Pid(0x32, "evap_pressure", "EVAP vapour pressure", "Pa", 2,
        lambda d: (_u16(d) - 65536 if d[0] & 0x80 else _u16(d)) / 4),
    Pid(0x33, "baro", "Barometric pressure", "kPa", 1, _u8),
    *[Pid(0x34 + i, f"o2_wc_{i + 1}", f"Wideband O2 {i + 1} (current)", "", 4, _o2_wide_current)
      for i in range(8)],
    *[Pid(0x3C + i, f"cat_temp_{i + 1}", f"Catalyst temperature {i + 1}", "°C", 2, _cat_temp)
      for i in range(4)],
    Pid(0x42, "module_voltage", "Control module voltage", "V", 2,
        lambda d: round(_u16(d) / 1000, 2)),
    Pid(0x43, "abs_load", "Absolute load", "%", 2, lambda d: round(_u16(d) * 100 / 255, 1)),
    Pid(0x44, "lambda_cmd", "Commanded lambda", "", 2, lambda d: round(_u16(d) * 2 / 65536, 3)),
    Pid(0x45, "throttle_rel", "Relative throttle position", "%", 1, _percent),
    Pid(0x46, "ambient", "Ambient air temperature", "°C", 1, _temp),
    Pid(0x47, "throttle_b", "Absolute throttle position B", "%", 1, _percent),
    Pid(0x48, "throttle_c", "Absolute throttle position C", "%", 1, _percent),
    Pid(0x49, "pedal_d", "Accelerator pedal position D", "%", 1, _percent),
    Pid(0x4A, "pedal_e", "Accelerator pedal position E", "%", 1, _percent),
    Pid(0x4B, "pedal_f", "Accelerator pedal position F", "%", 1, _percent),
    Pid(0x4C, "throttle_cmd", "Commanded throttle actuator", "%", 1, _percent),
    Pid(0x4D, "mil_time", "Engine run time with light on", "min", 2, _u16),
    Pid(0x4E, "clear_time", "Time since codes cleared", "min", 2, _u16),
    Pid(0x51, "fuel_type", "Fuel type", "", 1, lambda d: _FUEL_TYPE.get(d[0], f"code {d[0]}")),
    Pid(0x52, "ethanol", "Ethanol fuel percentage", "%", 1, _percent),
    Pid(0x5C, "oil_temp", "Engine oil temperature", "°C", 1, _temp),
    Pid(0x5E, "fuel_rate", "Engine fuel rate", "L/h", 2, lambda d: round(_u16(d) / 20, 2)),
    Pid(0x41, "this_cycle", "Monitors still open this drive cycle", "", 4, _open_this_cycle),
    Pid(0x55, "stft_o2_b1", "Short-term secondary O2 trim B1", "%", 1, _trim),
    Pid(0x56, "ltft_o2_b1", "Long-term secondary O2 trim B1", "%", 1, _trim),
    Pid(0x57, "stft_o2_b2", "Short-term secondary O2 trim B2", "%", 1, _trim),
    Pid(0x58, "ltft_o2_b2", "Long-term secondary O2 trim B2", "%", 1, _trim),
    Pid(0x59, "rail_pressure_abs", "Fuel rail absolute pressure", "kPa", 2,
        lambda d: _u16(d) * 10),
    Pid(0x5A, "pedal_rel", "Relative accelerator pedal position", "%", 1, _percent),
    Pid(0x5D, "injection_timing", "Fuel injection timing", "°", 2,
        lambda d: round(_u16(d) / 128 - 210, 2)),
    Pid(0x61, "torque_demand", "Driver demanded torque", "%", 1, lambda d: d[0] - 125),
    Pid(0x62, "torque_actual", "Actual engine torque", "%", 1, lambda d: d[0] - 125),
    Pid(0x63, "torque_reference", "Engine reference torque", "Nm", 2, _u16),
    Pid(0x66, "maf_sensor", "Mass air flow sensor A", "g/s", 3,
        lambda d: round((d[1] * 256 + d[2]) / 32, 2)),
    Pid(0x67, "coolant_sensor", "Coolant temperature sensor 1", "°C", 2, lambda d: d[1] - 40),
    Pid(0x68, "iat_sensor", "Intake air temperature sensor 1", "°C", 2, lambda d: d[1] - 40),
]}

BY_KEY = {p.key: p for p in PIDS.values()}

# PIDs whose request only returns the bitmap of supported PIDs.
SUPPORT_PIDS = (0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0)


def parse_support_bitmap(base, data):
    """Return the PID numbers flagged in a 4-byte "supported PIDs" reply."""
    value = int.from_bytes(bytes(data[:4]), "big")
    return {base + 1 + i for i in range(32) if value & (1 << (31 - i))}


def decode(code, data):
    """Decode one PID; returns None for unknown PIDs or short data."""
    pid = PIDS.get(code)
    if pid is None or len(data) < pid.size:
        return None
    return pid.decode(list(data))
