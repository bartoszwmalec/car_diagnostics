"""A fake ELM327 plugged into fake cars. All data here is invented."""

import math
import time

from . import dtc
from .elm327 import PROTOCOL_NAMES
from .transport import Transport


def _trim(percent):
    return round(percent * 128 / 100) + 128


def _u16(value):
    return [(value >> 8) & 0xFF, value & 0xFF]


def _pids_engine(**kw):
    """Mode 01 raw data bytes for a plausible warm, idling petrol engine."""
    data = {
        0x01: kw["status"], 0x03: [2, 0], 0x04: [kw.get("load", 55)], 0x05: [kw["coolant"] + 40],
        0x06: [_trim(kw["stft"])], 0x07: [_trim(kw["ltft"])], 0x0C: _u16(kw["rpm"] * 4),
        0x0D: [0], 0x0E: [148], 0x0F: [24 + 40], 0x11: [38], 0x1C: [6], 0x1F: _u16(900),
        0x21: _u16(kw["mil_km"]), 0x31: _u16(kw["clear_km"]), 0x30: [kw["warmups"]],
    }
    if "maf" in kw:
        data[0x10] = _u16(round(kw["maf"] * 100))
    if "map" in kw:
        data[0x0B] = [kw["map"]]
    data.update(kw.get("extra", {}))
    return data


def _support(pids, base):
    value = 0
    for pid in pids:
        if base < pid <= base + 32:
            value |= 1 << (32 - (pid - base))
    if any(pid > base + 32 for pid in pids):
        value |= 1  # next support page exists
    return list(value.to_bytes(4, "big"))


CARS = {
    "audi": {
        "protocol": 5, "voltage": "14.1V",
        "ecus": {0x10: {
            "pids": _pids_engine(status=[0x82, 0x07, 0x65, 0x00], coolant=90, stft=4.7,
                                 ltft=7.8, rpm=840, maf=3.1, mil_km=120, clear_km=2300,
                                 warmups=60),
            "stored": ["P0171", "P1297"], "pending": [], "permanent": None,
            "freeze": "P0171", "info": {0x04: ["SIM-AUDI-ME75"]},
        }},
    },
    "honda": {
        "protocol": 3, "voltage": "13.9V",
        "ecus": {0x10: {
            "pids": _pids_engine(status=[0x00, 0x07, 0x65, 0x04], coolant=88, stft=1.6,
                                 ltft=-2.3, rpm=720, map=31, mil_km=0, clear_km=85,
                                 warmups=4),
            "stored": [], "pending": ["P1259"], "permanent": None, "freeze": None,
            "info": {0x02: ["SIMHONDA000000001"], 0x04: ["SIM-HONDA-D16"]},
            # K-line mode 05 {tid, sensor, value, min, max}; one is out of limits on purpose
            "o2_tests": [(5, 1, 20, 0, 25), (8, 1, 170, 0, 0), (7, 2, 60, 0, 40)],
            "legacy_tests": [(0x01, 0x11, 300, 1000)],  # {tid, component, value, limit}
        }},
    },
    "toyota": {
        "protocol": 6, "voltage": "14.3V",
        "ecus": {
            0x7E8: {
                "pids": _pids_engine(status=[0x00, 0x07, 0x65, 0x00], coolant=91, stft=0.8,
                                     ltft=1.6, rpm=680, maf=2.3, mil_km=0, clear_km=18400,
                                     warmups=255, extra={0x42: _u16(14250), 0x33: [100],
                                                         0x2F: [140]}),
                "stored": [], "pending": [], "permanent": [], "freeze": None,
                "usage": (812, 1043),  # monitoring conditions, ignition cycles
                "info": {0x02: ["SIMTOYOTA00000001"], 0x04: ["SIM-3ZR-CAL-001"],
                         0x0A: ["ECM-EngineControl"]},
                "tests": [(0x01, 0x01, 0x0B, 450, 0, 1000), (0x21, 0x80, 0x01, 120, 0, 600),
                          (0xA2, 0x0B, 0x24, 0, 0, 65), (0x81, 0x80, 0x01, 20, 0, 400)],
            },
            0x7E9: {
                "pids": {0x01: [0x00, 0x04, 0x00, 0x00], 0x05: [75 + 40], 0x0D: [0]},
                "stored": [], "pending": [], "permanent": [], "freeze": None, "info": {},
            },
        },
    },
}


CARS["honda"]["ecus"][0x10]["pids"].update({0x13: [0x03], 0x14: [90, 140], 0x15: [120, 255]})
# rear O2 sensor and wideband (lambda 1.000), as the real Audi reports them
CARS["audi"]["ecus"][0x10]["pids"].update({0x15: [90, 255], 0x34: [0x80, 0x00, 0x80, 0x00]})


class SimulatedCar:
    def __init__(self, name, jitter=False):
        name = "toyota" if name == "other" else name  # generic profile: show the CAN car
        if name not in CARS:
            raise ValueError(f"No simulated car '{name}'")
        self.spec = CARS[name]
        self.ecus = {k: dict(v) for k, v in self.spec["ecus"].items()}
        self.can = self.spec["protocol"] >= 6
        self.jitter = jitter  # makes live values wander, for the desktop demo

    def _live(self, pid, data):
        """Wobble a few values around their base so graphs have something to show."""
        if not self.jitter:
            return data
        t = time.time()
        wave = math.sin(t / 2.0)
        if pid == 0x0C:
            rpm = (data[0] * 256 + data[1]) / 4
            return _u16(round(rpm * (1 + 0.08 * wave + 0.02 * math.sin(t * 7)) * 4))
        if pid in (0x04, 0x11):
            return [max(0, min(255, round(data[0] * (1 + 0.15 * wave))))]
        if pid == 0x05:
            return [data[0] + round(1.5 * math.sin(t / 30))]
        if pid == 0x10:
            return _u16(round((data[0] * 256 + data[1]) * (1 + 0.12 * wave)))
        if pid in (0x06, 0x07):
            return [max(0, min(255, data[0] + round(3 * math.sin(t / 3 + pid))))]
        return data

    def answer(self, ecu, request):
        """Return a list of payloads (each starting with the service byte)."""
        mode, args = request[0], request[1:]
        if mode == 0x01 and args:
            pid = args[0]
            if pid % 0x20 == 0:
                bits = _support(ecu["pids"], pid)
                return [[0x41, pid, *bits]] if any(bits) else []
            if pid not in ecu["pids"]:
                return []
            return [[0x41, pid, *self._live(pid, ecu["pids"][pid])]]
        if mode == 0x02 and args and ecu["freeze"]:
            pid = args[0]
            frozen = (0x04, 0x05, 0x06, 0x07, 0x0C, 0x0D)
            if pid == 0x00:
                return [[0x42, 0, 0, *_support({0x02, *frozen}, 0)]]
            if pid == 0x02:
                return [[0x42, 2, 0, *dtc.encode(ecu["freeze"])]]
            if pid in frozen:
                return [[0x42, pid, 0, *ecu["pids"][pid]]]
            return []
        if mode in (0x03, 0x07, 0x0A):
            codes = ecu[{0x03: "stored", 0x07: "pending", 0x0A: "permanent"}[mode]]
            if codes is None:
                return []
            raw = [b for code in codes for b in dtc.encode(code)]
            if self.can:
                return [[mode + 0x40, len(codes), *raw]]
            raw = raw or [0, 0]
            return [[mode + 0x40, *(raw[i:i + 6] + [0] * 6)[:6]] for i in range(0, len(raw), 6)]
        if mode == 0x04:
            ecu.update(stored=[], pending=[], freeze=None)
            return [[0x44]]
        if mode == 0x06 and args and self.can and ecu.get("tests"):
            mid = args[0]
            mids = {t[0] for t in ecu["tests"]}
            if mid % 0x20 == 0:
                bits = _support(mids, mid)
                return [[0x46, mid, *bits]] if any(bits) else []
            records = []
            for m, tid, uas, value, low, high in ecu["tests"]:
                if m == mid:
                    records += [m, tid, uas, *_u16(value), *_u16(low), *_u16(high)]
            return [[0x46, *records]] if records else []
        if mode == 0x09 and args and args[0] in ecu["info"]:
            return self._info(args[0], ecu["info"][args[0]])
        if mode == 0x09 and args == [0x08] and self.can and ecu.get("usage"):
            return [[0x49, 0x08, 2, *_u16(ecu["usage"][0]), *_u16(ecu["usage"][1])]]
        if mode == 0x05 and not self.can and len(args) == 2:
            tid, sensor = args
            mine = [t for t in ecu.get("o2_tests", []) if t[1] == sensor]
            if tid == 0 and mine:
                return [[0x45, 0, sensor, *_support({t[0] for t in mine}, 0)]]
            return [[0x45, tid, sensor, *t[2:]] for t in mine if t[0] == tid]
        if mode == 0x06 and not self.can and args and ecu.get("legacy_tests"):
            tid, tests = args[0], ecu["legacy_tests"]
            if tid == 0:
                return [[0x46, 0, 0xFF, *_support({t[0] for t in tests}, 0)]]
            return [[0x46, tid, t[1], *_u16(t[2]), *_u16(t[3])] for t in tests if t[0] == tid]
        return []

    def _info(self, item, values):
        width = {0x02: 17, 0x04: 16, 0x0A: 20}[item]
        data = [b for v in values for b in v.encode().ljust(width, b"\0")]
        if self.can:
            return [[0x49, item, len(values), *data]]
        if item == 0x02:
            data = [0, 0, 0] + data  # K-line VIN is padded to five full messages
        return [[0x49, item, i // 4 + 1, *data[i:i + 4]] for i in range(0, len(data), 4)]

    def frames(self, address, payload):
        """Format one payload the way an ELM327 prints it with headers on."""
        def line(values):
            return " ".join(f"{v:02X}" for v in values)

        if not self.can:
            head = [0x48, 0x6B, address] if self.spec["protocol"] == 3 \
                else [0x80 | len(payload), 0xF1, address]
            body = head + payload
            return [line(body + [sum(body) & 0xFF])]
        if len(payload) <= 7:
            return [f"{address:03X} " + line(([len(payload)] + payload + [0] * 7)[:8])]
        out = [f"{address:03X} " + line([0x10 | (len(payload) >> 8), len(payload) & 0xFF]
                                        + payload[:6])]
        rest = payload[6:]
        for n, i in enumerate(range(0, len(rest), 7), start=1):
            out.append(f"{address:03X} " + line([0x20 | (n & 0x0F)]
                                                + (rest[i:i + 7] + [0] * 7)[:7]))
        return out


class SimulatorTransport(Transport):
    """Speaks the ELM327 text protocol, including echo until ATE0."""

    def __init__(self, car, jitter=False):
        self.car = SimulatedCar(car, jitter)
        self.description = f"SIMULATOR ({car})"
        self.simulated = True
        self._echo = True
        self._protocol = 0
        self._input = b""
        self._output = b""
        self.last_command = ""
        self.history = []

    def write(self, data):
        self._input += data
        while b"\r" in self._input:
            line, self._input = self._input.split(b"\r", 1)
            command = line.decode("ascii", "replace").replace(" ", "").upper()
            command = command or self.last_command  # like a real ELM327
            self.last_command = command
            self.history.append(command)
            reply = self._handle(command)
            if self._echo and command:
                reply = [command] + reply
            self._output += ("\r".join(reply) + "\r\r>").encode("ascii")

    def read(self, timeout):
        out, self._output = self._output, b""
        return out

    def _handle(self, command):
        if not command:
            return []
        if command.startswith("AT"):
            return self._at(command[2:])
        if command.startswith("ST"):
            return ["?"]
        try:
            request = list(bytes.fromhex(command))
        except ValueError:
            return ["?"]
        if self._protocol not in (0, self.car.spec["protocol"]):
            return ["BUS INIT: ...ERROR"] if self._protocol < 6 else ["UNABLE TO CONNECT"]
        lines = []
        for address, ecu in self.car.ecus.items():
            for payload in self.car.answer(ecu, request):
                lines += self.car.frames(address, payload)
        return lines or ["NO DATA"]

    def _at(self, arg):
        if arg in ("Z", "I"):
            if arg == "Z":
                self._echo = True
                self._protocol = 0
            return ["ELM327 v2.3"]
        if arg == "E0":
            self._echo = False
        elif arg == "RV":
            return [self.car.spec["voltage"]]
        elif arg == "@1":
            return ["OBDII to RS232 Interpreter"]
        elif arg == "DPN":
            number = self._protocol or self.car.spec["protocol"]
            return [("A" if not self._protocol else "") + f"{number:X}"]
        elif arg == "DP":
            return [PROTOCOL_NAMES[self.car.spec["protocol"]]]
        elif arg == "KW":
            return ["1:08 2:08"]
        elif arg.startswith("SP"):
            self._protocol = int(arg[2:], 16)
        return ["OK"]
