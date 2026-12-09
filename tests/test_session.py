"""Controller tests (the window's background worker), no hardware and no display."""

import csv
import queue
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

from obd_garage import simulator
from obd_garage.session import BATTERY, Controller


class ControllerCase(unittest.TestCase):
    def setUp(self):
        self.events = queue.Queue()
        self.seen = []
        self.ctrl = Controller(lambda name, payload: self.events.put((name, payload)))
        self.addCleanup(self.ctrl.shutdown)

    def wait(self, name, timeout=20):
        """Return the payload of the next `name` event; keep everything else in self.seen."""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                got, payload = self.events.get(timeout=0.2)
            except queue.Empty:
                continue
            self.seen.append((got, payload))
            if got == name:
                return payload
        self.fail(f"no '{name}' event; saw {[n for n, _ in self.seen][-10:]}")

    def connect(self, car="audi"):
        self.ctrl.connect(f"sim:{car}:live", car)
        return self.wait("connected")


class Connecting(ControllerCase):
    def test_connect_and_live_samples(self):
        info = self.connect("toyota")
        self.assertEqual(info["protocol"], "ISO 15765 CAN 11-bit 500k")
        self.assertEqual(info["ecus"], ["7E8", "7E9"])
        self.assertTrue(info["simulated"])
        self.assertIn("rpm", info["keys"])
        self.assertEqual(info["keys"][-1], BATTERY)
        samples = [self.wait("sample") for _ in range(3)]
        self.assertTrue(all(isinstance(s.get("rpm"), (int, float)) for s in samples))
        self.assertTrue(all(400 < s["rpm"] < 900 for s in samples))

    def test_k_line_car_exposes_only_what_it_supports(self):
        info = self.connect("honda")
        self.assertIn("map", info["keys"])
        self.assertNotIn("maf", info["keys"])  # the Civic has no airflow sensor

    def test_failed_connection_reports_and_stays_usable(self):
        self.ctrl.connect("wifi:127.0.0.1:1", "audi")  # nothing listens on port 1
        error = self.wait("error")
        self.assertEqual(error["job"], "connected")
        self.wait("disconnected")
        self.connect("audi")  # the worker is still alive

    def test_commands_before_connecting_are_refused_politely(self):
        self.ctrl.read_dtcs()
        self.assertIn("Connect", self.wait("notice"))

    def test_disconnect_stops_samples(self):
        self.connect()
        self.wait("sample")
        self.ctrl.disconnect()
        self.wait("disconnected")
        while not self.events.empty():
            self.events.get_nowait()
        time.sleep(0.6)
        self.assertTrue(self.events.empty())


class Actions(ControllerCase):
    def test_read_codes_while_polling(self):
        self.connect("audi")
        self.ctrl.read_dtcs()
        result = self.wait("dtcs")
        self.assertEqual(result["stored"], {"10": ["P0171", "P1297"]})
        self.wait("sample")  # polling resumed afterwards

    def test_clear_is_refused_while_engine_runs_and_connection_survives(self):
        self.connect("audi")
        self.ctrl.clear_codes()
        self.assertIn("Stop the engine", self.wait("notice"))
        self.wait("sample")

    def test_clear_when_engine_stopped(self):
        engine = simulator.CARS["audi"]["ecus"][0x10]
        with mock.patch.dict(engine["pids"], {0x0C: [0, 0]}):
            self.connect("audi")
            self.ctrl.clear_codes()
            self.assertTrue(self.wait("cleared"))

    def test_scan_saves_a_report(self):
        self.connect("honda")
        with tempfile.TemporaryDirectory() as folder:
            self.ctrl.scan(folder)
            payload = self.wait("scan", timeout=60)
            self.assertTrue(Path(payload["markdown"]).exists())
            self.assertEqual(payload["result"]["dtcs"]["pending"], {"10": ["P1259"]})
            self.wait("sample")  # live data carries on after a scan

    def test_pause_and_resume(self):
        self.connect()
        self.wait("sample")
        self.ctrl.set_polling(False)
        self.assertFalse(self.wait("polling"))
        while not self.events.empty():
            self.events.get_nowait()
        time.sleep(0.6)
        self.assertTrue(all(n != "sample" for n, _ in list(self.events.queue)))
        self.ctrl.set_polling(True)
        self.assertTrue(self.wait("polling"))
        self.wait("sample")

    def test_csv_recording(self):
        self.connect("toyota")
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "sub" / "log.csv"
            self.ctrl.start_log(path)
            self.assertTrue(self.wait("logging")["recording"])
            for _ in range(3):
                self.wait("sample")
            self.ctrl.stop_log()
            self.assertFalse(self.wait("logging")["recording"])
            with path.open(encoding="utf-8") as handle:
                rows = list(csv.reader(handle))
        self.assertEqual(rows[0][0], "time")
        self.assertIn("rpm", rows[0])
        self.assertGreaterEqual(len(rows), 3)
        self.assertTrue(rows[1][rows[0].index("rpm")])


if __name__ == "__main__":
    unittest.main()
