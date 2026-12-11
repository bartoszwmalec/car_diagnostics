"""Background worker for the desktop window.

All adapter traffic happens on one thread, so a live-data poll, a code read
and a scan can never interleave on the wire. Results come back through the
`emit(name, payload)` callback, which must be thread-safe.
"""

import csv
import queue
import threading
import time
from datetime import datetime
from pathlib import Path

from . import derived, discovery, monitors, pids, report, traffic, transport
from .cars import CARS
from .elm327 import CAN_PROTOCOLS, PROTOCOL_NAMES, Elm327, ElmError
from .transport import TransportError

DASHBOARD_KEYS = ("rpm", "speed", "coolant", "load", "stft1", "ltft1", derived.LAMBDA,
                  derived.O2_REAR, "maf", "map", "throttle", "iat", "timing", derived.FUEL_LH,
                  derived.FUEL_L100)
BATTERY = "battery"
SAMPLE_PERIOD = 0.25      # seconds; real adapters are slower than this anyway
VOLTAGE_PERIOD = 5.0
RECORDED_SAMPLES = 3     # live rounds written to the traffic log before it goes quiet

_CONNECTION_ERRORS = (ElmError, TransportError)


class Refused(Exception):
    """An action was declined for safety; the connection stays open."""


class Controller:
    def __init__(self, emit, log_folder=None):
        self.emit = emit
        self.traffic = traffic.TrafficLog(log_folder) if log_folder else None
        self._samples = 0
        self._last_connect = None
        self._reconnected = False
        self.elm = None
        self.car = None
        self.keys = []
        self.supported = set()
        self.latest = {}
        self.trip = derived.Trip()
        self.focus = None  # the graphed value (set by the window)
        self.polling = False
        self._jobs = queue.Queue()
        self._log = None
        self._last_voltage = 0.0
        self._thread = threading.Thread(target=self._run, daemon=True, name="obd-worker")
        self._thread.start()

    # -- thread-safe requests --------------------------------------------------

    def submit(self, name, function, *args):
        self._jobs.put((name, function, args))

    def connect(self, spec, car_key):
        self.submit("connected", self._connect, spec, car_key)

    def identify(self, spec, remembered):
        self.submit("identity", self._identify, spec, remembered)

    def disconnect(self):
        self.submit("disconnected", self._disconnect)

    def read_dtcs(self):
        self.submit("dtcs", self._read_dtcs)

    def clear_codes(self):
        self.submit("cleared", self._clear)

    def scan(self, folder):
        self.submit("scan", self._scan, folder)

    def set_polling(self, on):
        self.submit("polling", self._set_polling, on)

    def start_log(self, path):
        self.submit("logging", self._start_log, path)

    def stop_log(self):
        self.submit("logging", self._stop_log)

    def shutdown(self):
        self._jobs.put(None)
        self._thread.join(timeout=10)

    # -- worker loop -----------------------------------------------------------

    def _run(self):
        while True:
            try:
                job = self._jobs.get(timeout=0.01 if self.polling else 0.3)
            except queue.Empty:
                job = False
            if job is None:
                break
            if job:
                name, function, args = job
                try:
                    self.emit(name, function(*args))
                except Refused as exc:
                    self.emit("notice", str(exc))
                except _CONNECTION_ERRORS as exc:
                    self._fail(name, exc)
                except Exception as exc:  # keep the worker alive whatever happens
                    self.emit("error", {"job": name,
                                        "message": f"Unexpected {type(exc).__name__}: {exc}"})
            elif self.polling:
                started = time.monotonic()
                self._quiet(self._samples >= RECORDED_SAMPLES)
                try:
                    self._sample()
                except _CONNECTION_ERRORS as exc:
                    self._fail("poll", exc)
                    self._reconnect_once()
                    continue
                self._quiet(False)
                self._samples += 1
                if self._samples > RECORDED_SAMPLES:
                    self._reconnected = False  # the link has been stable again
                pause = SAMPLE_PERIOD - (time.monotonic() - started)
                if pause > 0:
                    time.sleep(pause)
        self._disconnect()

    def _quiet(self, on):
        if self.traffic:
            self.traffic.quiet = on

    def _reconnect_once(self):
        """After a lost link during live data, try one fresh connection."""
        if not self._reconnected and self._last_connect:
            self._reconnected = True
            self.emit("log", "Link lost - trying once to reconnect...")
            self.emit("reconnecting", None)
            self.connect(*self._last_connect)

    def _open(self, spec, purpose):
        """Open the adapter; real (not simulated) traffic is recorded."""
        link = transport.open_transport(spec)
        elm = Elm327(link, log=lambda text: self.emit("log", text))
        if self.traffic and not getattr(link, "simulated", False):
            self.traffic.start(f"{purpose} via {link.description}")
            elm.trace = self.traffic.line
        return elm

    def _identify(self, spec, remembered):
        self._disconnect()
        elm = self._open(spec, "detect the car")
        try:
            return discovery.identify(elm, remembered,
                                      status=lambda text: self.emit("log", text))
        finally:
            elm.close()

    def _fail(self, job, exc):
        if self.traffic:
            self.traffic.problem(f"{job}: {exc}")
        self.emit("error", {"job": job, "message": str(exc)})
        self._disconnect()
        self.emit("disconnected", None)

    # -- jobs (run on the worker thread) -----------------------------------------

    def _connect(self, spec, car_key):
        self._disconnect()
        car = CARS[car_key]
        self._samples = 0
        elm = self._open(spec, f"connect to {car_key}")
        link = elm.transport
        try:
            elm.initialize()
            self.emit("log", f"Adapter: {elm.version}")
            protocol = elm.connect(car.protocols, status=lambda t: self.emit("log", t))
            supported = report.supported_pids(elm)
            voltage = elm.voltage()
        except BaseException:
            elm.close()
            raise
        self.elm, self.car = elm, car
        self._last_connect = (spec, car_key)
        every = set().union(*supported.values()) if supported else set()
        available = {pids.PIDS[c].key for c in every if c in pids.PIDS and c != 0x01}
        self.supported = every
        possible = {derived.FUEL_LH: 0x10 in every,
                    derived.FUEL_L100: 0x10 in every and 0x0D in every,
                    derived.LAMBDA: derived.source_pid(derived.LAMBDA, every) in every,
                    derived.O2_REAR: 0x15 in every}
        self.keys = [k for k in DASHBOARD_KEYS if possible.get(k, k in available)]
        self.latest = {}
        if not self._reconnected:
            self.trip = derived.Trip()  # a dropped and restored link continues the trip
        self._last_voltage = time.monotonic()
        self.polling = True
        return {
            "car": car.key,
            "protocol": PROTOCOL_NAMES.get(protocol, str(protocol)),
            "adapter": elm.version,
            "voltage": voltage,
            "ecus": sorted(supported),
            "keys": self.keys + [BATTERY],
            "simulated": getattr(link, "simulated", False),
        }

    def _disconnect(self):
        self.polling = False
        self._stop_log()
        if self.elm is not None:
            elm, self.elm = self.elm, None
            elm.close()
        return None

    def _set_polling(self, on):
        self.polling = bool(on) and self.elm is not None
        return self.polling

    def _poll_order(self):
        """The keys to request this round; the graphed one is repeated on slow buses."""
        real = [k for k in self.keys if k not in derived.CALCULATED]
        if self.elm.protocol in CAN_PROTOCOLS or self.focus not in real:
            return real
        order = []
        for index, key in enumerate(k for k in real if k != self.focus):
            if index % 2 == 0:
                order.append(self.focus)
            order.append(key)
        return order

    def _sample(self):
        values = {}
        for key in self._poll_order():
            found = report.read_value(self.elm, derived.source_pid(key, self.supported))
            if found:
                value = derived.convert(key, found[min(found)])  # lowest address = engine
                if value is not None:
                    values[key] = self.latest[key] = value
            if not self._jobs.empty():
                break  # let a waiting command in; the partial sample is still shown
        if derived.FUEL_LH in self.keys and "maf" in self.latest:
            flow = derived.litres_per_hour(self.latest["maf"], self.latest.get(derived.LAMBDA))
            values[derived.FUEL_LH] = self.latest[derived.FUEL_LH] = flow
            speed = self.latest.get("speed", 0)
            if speed >= 5 and derived.FUEL_L100 in self.keys:
                values[derived.FUEL_L100] = round(flow / speed * 100, 1)
        self.trip.add(time.monotonic(), self.latest)
        self.emit("trip", self.trip.summary())
        if time.monotonic() - self._last_voltage >= VOLTAGE_PERIOD:
            self._last_voltage = time.monotonic()
            volts = self.elm.voltage()
            if volts is not None:
                values[BATTERY] = volts
        if self._log and values:
            handle, writer, columns = self._log
            writer.writerow([datetime.now().isoformat(timespec="milliseconds")]
                            + [values.get(k, "") for k in columns])
            handle.flush()
        self.emit("sample", values)

    def _require_connection(self):
        if self.elm is None:
            raise Refused("Connect to a car first.")

    def _read_dtcs(self):
        self._require_connection()
        states = [monitors.decode_status(m.data[2:])
                  for m in self.elm.request("0101") if len(m.data) >= 6]
        # the car's own count, useful when the list itself stays silent
        self.emit("codestatus", (
            f"The car itself counts {sum(s['dtc_count'] for s in states)} stored code(s); "
            f"check-engine light {'ON' if any(s['mil'] for s in states) else 'off'}.")
            if states else None)
        return report.read_dtcs(self.elm)

    def _clear(self):
        self._require_connection()
        rpm = report.read_value(self.elm, 0x0C)
        if not rpm:
            raise Refused("Cannot confirm the engine is stopped (no rpm reading); not clearing.")
        if any(rpm.values()):
            raise Refused("Stop the engine (ignition ON, engine OFF) before clearing codes.")
        return bool(self.elm.request("04", timeout=15))

    def _scan(self, folder):
        self._require_connection()
        result = report.run_scan(self.elm, self.car,
                                 status=lambda text: self.emit("log", text))
        markdown, raw = report.save(result, folder)
        return {"result": result, "markdown": str(markdown), "json": str(raw)}

    def _start_log(self, path):
        self._require_connection()
        self._stop_log()
        path = Path(path)
        path.parent.mkdir(parents=True, exist_ok=True)
        handle = path.open("w", newline="", encoding="utf-8")
        columns = self.keys + [BATTERY]
        writer = csv.writer(handle)
        writer.writerow(["time"] + columns)
        self._log = (handle, writer, columns)
        return {"path": str(path), "recording": True}

    def _stop_log(self):
        if self._log:
            self._log[0].close()
            self._log = None
            return {"path": None, "recording": False}
        return {"path": None, "recording": False}
