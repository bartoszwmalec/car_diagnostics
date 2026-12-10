"""Car detection, extra data, retries, reconnecting and the raw traffic log."""

import contextlib
import io
import queue
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

from obd_garage import cli, discovery, pids, report, traffic, transport
from obd_garage.cars import CARS
from obd_garage.elm327 import Elm327
from obd_garage.session import Controller
from obd_garage.simulator import SimulatorTransport


def identify(name, remembered=None):
    elm = Elm327(SimulatorTransport(name))
    try:
        return discovery.identify(elm, remembered, status=lambda _: None)
    finally:
        elm.close()


def scan(name):
    elm = Elm327(SimulatorTransport(name))
    try:
        return report.run_scan(elm, CARS[name], status=lambda _: None)
    finally:
        elm.close()


def matched(protocol, vin, maf, mapped):
    identity = {"protocol": protocol, "vin": vin, "maker": discovery.maker_of(vin),
                "has_maf": maf, "has_map": mapped, "modules": [], "calibration_ids": [],
                "supported": []}
    return discovery.match(identity, {})


class Detection(unittest.TestCase):
    def test_vin_decides_the_make(self):
        self.assertEqual(matched(5, "WAUZZZ8E03A000000", True, False)["match"], "audi")
        self.assertEqual(matched(6, "JTMBFREV10D000000", True, False)["match"], "toyota")
        bmw = matched(6, "WBA3A5C50CF000000", True, True)
        self.assertEqual((bmw["match"], bmw["confidence"]), ("other", "VIN"))
        self.assertEqual(discovery.model_year_of("WAUZZZ8E03A000000"), "2003")

    def test_without_vin_guesses_are_labelled(self):
        self.assertEqual(matched(3, None, False, True)["confidence"], "likely")
        self.assertEqual(matched(3, None, False, True)["match"], "honda")
        self.assertEqual(matched(6, None, True, False)["confidence"], "unknown")

    def test_simulated_cars(self):
        honda = identify("honda")
        self.assertEqual(honda["match"], "honda")
        self.assertEqual(honda["calibration_ids"], ["SIM-HONDA-D16"])
        self.assertEqual(honda["oxygen_sensors"], ["bank 1 sensor 1", "bank 1 sensor 2"])
        self.assertEqual(identify("audi")["match"], "audi")
        toyota = identify("toyota")
        self.assertIn("ignition cycles 1043", toyota["usage"])
        self.assertIn("SIMTOYOTA00000001", discovery.describe(toyota))

    def test_remembered_answer_wins(self):
        known = {discovery.fingerprint(identify("audi")): "other"}
        again = identify("audi", known)
        self.assertEqual((again["match"], again["confidence"]), ("other", "remembered"))

    def test_command_line(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = cli.run(["identify", "--car", "honda", "--adapter", "sim"])
        self.assertEqual(code, 0, out.getvalue())
        self.assertIn("Civic", out.getvalue())


class ExtraData(unittest.TestCase):
    def test_k_line_tests_and_flags(self):
        result = scan("honda")
        self.assertEqual(len(result["o2_tests"]), 3)
        self.assertEqual(len(result["legacy_tests"]), 1)
        self.assertIn("O2 test outside limits", " ".join(t for _, t in result["findings"]))
        self.assertIn("O2 sensor tests (mode 05)", report.to_markdown(result))

    def test_new_values(self):
        self.assertEqual(pids.decode(0x62, [125]), 0)
        self.assertEqual(pids.decode(0x66, [1, 0x0C, 0x80]), 100.0)
        self.assertEqual(pids.decode(0x41, [0, 7, 0x65, 0]), "none")

    def test_high_o2_voltage_is_flagged(self):
        result = {"live": {"0E": {"rpm": 1192, "coolant": 32,
                                  "o2_nb_2": "1.170 V, trim +9.4 %"}}}
        text = " ".join(t for _, t in report.interpret(result, CARS["honda"]))
        self.assertIn("O2 sensor 2 reads 1.17 V", text)

    def test_report_has_no_address(self):
        result = scan("audi")
        result["adapter"]["link"] = "Bluetooth KONN (AA:BB:CC:DD:EE:FF)"
        self.assertNotIn("AA:BB:CC", report.to_markdown(result))


class Traffic(unittest.TestCase):
    def test_hides_vin_and_address(self):
        with tempfile.TemporaryDirectory() as folder:
            log = traffic.TrafficLog(folder)
            log.start("scan via KONN AA:BB:CC:DD:EE:FF")
            elm = Elm327(SimulatorTransport("honda"))
            elm.trace = log.line
            report.run_scan(elm, CARS["honda"], status=lambda _: None)
            elm.close()
            text = log.path.read_text(encoding="utf-8")
        self.assertIn(">> 03", text)
        self.assertIn("[VIN reply hidden]", text)
        self.assertNotIn("48 6B 10 49 02", text)
        self.assertNotIn("AA:BB:CC", text)

    def test_session_records_real_links_and_reconnects_once(self):
        opened, broken = [], set()

        def fake_open(spec):
            car = SimulatorTransport("audi")
            car.simulated = False
            car.description = f"link {len(opened) + 1}"
            number = len(opened) + 1
            original = car.write

            def write(data):
                if number in broken:
                    raise transport.TransportError("Broken pipe")
                original(data)

            car.write = write
            opened.append(car)
            return car

        events = queue.Queue()

        def wait(name):
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                try:
                    if events.get(timeout=0.2)[0] == name:
                        return
                except queue.Empty:
                    pass
            self.fail(f"no {name}")

        with tempfile.TemporaryDirectory() as folder, \
                mock.patch.object(transport, "open_transport", fake_open):
            ctrl = Controller(lambda n, p: events.put((n, p)), log_folder=folder)
            try:
                ctrl.connect("bt:fake", "audi")
                wait("connected")
                wait("sample")
                broken.add(1)
                wait("reconnecting")
                wait("connected")
                wait("sample")
                broken.add(2)
                wait("disconnected")
                time.sleep(0.8)
                self.assertEqual(len(opened), 2)  # no endless retrying
            finally:
                ctrl.shutdown()
            logs = " ".join(p.read_text(encoding="utf-8") for p in Path(folder).glob("*.log"))
        self.assertIn("connect to audi via link 1", logs)
        self.assertIn("Broken pipe", logs)


if __name__ == "__main__":
    unittest.main()
