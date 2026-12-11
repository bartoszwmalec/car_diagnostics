"""The real 2003 Audi's behaviour replayed, plus the calculated dashboard values."""

import time
import unittest

from obd_garage import derived, dtc, pids, report
from obd_garage.cars import CARS
from obd_garage.elm327 import Elm327, parse_frames
from obd_garage.session import Controller
from obd_garage.simulator import SimulatorTransport


class StrictKLine(SimulatorTransport):
    """Ignores a new connection request for a while after a session is dropped."""

    def __init__(self, hold=0.8):
        super().__init__("audi")
        self.hold = hold
        self.refuse_until = 0.0
        self.session = False
        self.sent = []

    def write(self, data):
        command = data.decode().strip()
        self.sent.append(command)
        if command in ("ATZ", "ATPC") and self.session:
            self.session = False
            self.refuse_until = time.monotonic() + self.hold
        is_request = command and all(c in "0123456789ABCDEF" for c in command)
        if is_request and not self.session and time.monotonic() < self.refuse_until:
            self._output += b"BUS INIT: ...ERROR\r\r>"
            return
        super().write(data)
        if command == "0100" and b"41 00" in self._output:
            self.session = True


def connected(link):
    elm = Elm327(link)
    elm.rest_s = 1.0
    elm.initialize()
    elm.connect(CARS["audi"].protocols)
    return elm


class AudiSession(unittest.TestCase):
    def test_scan_uses_the_open_connection(self):
        link = StrictKLine()
        elm = connected(link)
        before = len(link.sent)
        result = report.run_scan(elm, CARS["audi"], status=lambda _: None)
        self.assertNotIn("ATZ", link.sent[before:])
        self.assertNotIn("ATPC", link.sent[before:])
        self.assertEqual(result["errors"], [])
        self.assertEqual(result["dtcs"]["stored"], {"10": ["P0171", "P1297"]})

    def test_scan_reconnects_if_the_session_is_really_gone(self):
        link = StrictKLine()
        elm = connected(link)
        link.session, link.refuse_until = False, time.monotonic() + 0.8
        result = report.run_scan(elm, CARS["audi"], status=lambda _: None)
        self.assertEqual(result["errors"], [])

    def test_connect_while_an_old_session_is_held(self):
        link = StrictKLine()
        link.refuse_until = time.monotonic() + 0.7
        elm = connected(link)
        self.assertIsNotNone(elm.protocol)

    def test_real_replies(self):
        [stored] = parse_frames(["87 F1 10 43 04 20 00 00 00 00 EF"], 4)
        self.assertEqual(dtc.parse_dtc_payload(stored.data, False), ["P0420"])
        [page] = parse_frames(["86 F1 10 41 20 80 00 10 00 78"], 4)
        self.assertEqual(pids.parse_support_bitmap(0x20, page.data[2:]), {0x21, 0x34})


class Calculated(unittest.TestCase):
    def test_values(self):
        self.assertEqual(derived.convert(derived.LAMBDA, pids.decode(0x34, [128, 0, 128, 0])), 1.0)
        self.assertEqual(derived.convert(derived.O2_REAR, pids.decode(0x15, [90, 255])), 0.45)
        self.assertTrue(0.75 < derived.litres_per_hour(2.5, 1.0) < 0.9)
        self.assertLess(derived.litres_per_hour(2.5, 2.0), derived.litres_per_hour(2.5))

    def test_trip_ignores_gaps(self):
        trip = derived.Trip()
        latest = {"speed": 72, derived.FUEL_LH: 5.4}
        for second in range(101):
            trip.add(second, latest)
        trip.add(3600, latest)
        self.assertAlmostEqual(trip.km, 2.0, places=2)
        self.assertIn("7.5 L/100 km", trip.summary())

    def test_controller_offers_the_new_tiles(self):
        events = []
        ctrl = Controller(lambda n, p: events.append((n, p)))
        try:
            ctrl.connect("sim:audi", "audi")
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline and not any(n == "trip" for n, _ in events):
                time.sleep(0.1)
            info = next(p for n, p in events if n == "connected")
            for key in (derived.LAMBDA, derived.O2_REAR, derived.FUEL_LH, derived.FUEL_L100):
                self.assertIn(key, info["keys"])
            sample = next(p for n, p in events if n == "sample")
            self.assertEqual(sample[derived.LAMBDA], 1.0)
        finally:
            ctrl.shutdown()


if __name__ == "__main__":
    unittest.main()
