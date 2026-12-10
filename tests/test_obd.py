"""Tests without hardware. Run: py -m unittest discover -s tests -v"""

import contextlib
import io
import socket
import tempfile
import threading
import unittest
from unittest import mock

from obd_garage import cli, dtc, monitors, pids, report, transport
from obd_garage.cars import CARS
from obd_garage.elm327 import Elm327, ElmError, parse_frames
from obd_garage.simulator import SimulatorTransport


def scan(key):
    elm = Elm327(SimulatorTransport(key))
    try:
        return report.run_scan(elm, CARS[key], status=lambda _: None)
    finally:
        elm.close()


class Decoding(unittest.TestCase):
    def test_dtc_round_trip(self):
        for code in ("P0171", "P1297", "C1234", "B0001", "U0100"):
            self.assertEqual(dtc.decode_pair(*dtc.encode(code)), code)

    def test_same_code_differs_per_make(self):
        self.assertIn("turbocharger", dtc.describe("P1297", "audi"))
        self.assertIn("load detector", dtc.describe("P1297", "honda"))

    def test_pid_values(self):
        self.assertEqual(pids.decode(0x0C, [0x1A, 0xF8]), 1726)
        self.assertEqual(pids.decode(0x05, [130]), 90)
        self.assertIsNone(pids.decode(0x0C, [0x1A]))

    def test_readiness(self):
        status = monitors.decode_status([0x82, 0x07, 0x65, 0x04])
        self.assertTrue(status["mil"])
        self.assertEqual(status["dtc_count"], 2)
        self.assertFalse(status["monitors"]["Evaporative system"])
        self.assertTrue(status["monitors"]["Catalyst"])

    def test_can_multiframe_and_padding(self):
        lines = ["7E8 10 14 49 02 01 41 42 43", "7E8 21 44 45 46 47 48 49 4A",
                 "7E8 22 4B 4C 4D 4E 4F 50 51", "SEARCHING..."]
        [message] = parse_frames(lines, 6)
        self.assertEqual(bytes(message.data[3:]).decode(), "ABCDEFGHIJKLMNOPQ")

    def test_k_line_headers(self):
        [iso] = parse_frames(["48 6B 10 41 0C 1A F8 22"], 3)
        self.assertEqual(iso.data, [0x41, 0x0C, 0x1A, 0xF8])
        [kwp] = parse_frames(["80 F1 10 04 41 0C 1A F8 22"], 5)
        self.assertEqual(kwp.data, [0x41, 0x0C, 0x1A, 0xF8])


class Scans(unittest.TestCase):
    def texts(self, result):
        return " ".join(text for _, text in result["findings"])

    def test_audi(self):
        result = scan("audi")
        self.assertEqual(result["protocol"]["number"], 5)
        self.assertEqual(result["dtcs"]["stored"], {"10": ["P0171", "P1297"]})
        self.assertIsNone(result["dtcs"]["permanent"])
        self.assertEqual(result["freeze_frame"]["10"]["dtc"], "P0171")
        self.assertIn("boost leaks", self.texts(result))
        self.assertIn("lean", self.texts(result))
        self.assertEqual(result["errors"], [])

    def test_honda(self):
        result = scan("honda")
        self.assertEqual(result["protocol"]["number"], 3)
        self.assertEqual(result["vehicle"]["10"]["vin"], "SIMHONDA000000001")
        self.assertEqual(result["dtcs"]["pending"], {"10": ["P1259"]})
        self.assertIn("cleared recently", self.texts(result))
        self.assertIsNone(result["mode06"])

    def test_toyota(self):
        result = scan("toyota")
        self.assertEqual(result["protocol"]["number"], 6)
        self.assertEqual(set(result["supported"]), {"7E8", "7E9"})
        self.assertEqual(result["vehicle"]["7E8"]["vin"], "SIMTOYOTA00000001")
        self.assertEqual(result["vehicle"]["7E8"]["ecu_name"], "ECM-EngineControl")
        self.assertEqual(len(result["mode06"]), 4)
        self.assertTrue(all(t["passed"] for t in result["mode06"]))
        self.assertFalse(any(sev == "bad" for sev, _ in result["findings"]))

    def test_reports_are_marked_and_never_overwritten(self):
        result = scan("toyota")
        with tempfile.TemporaryDirectory() as folder:
            first, _ = report.save(result, folder)
            second, _ = report.save(result, folder)
            self.assertIn("-SIM", first.name)
            self.assertNotEqual(first, second)
            self.assertIn("SIMULATED", first.read_text(encoding="utf-8"))

    def test_wrong_protocol_falls_back(self):
        elm = Elm327(SimulatorTransport("honda"))
        elm.initialize()
        self.assertEqual(elm.connect((6, 5)), 3)  # found by automatic search

    def test_headline_never_claims_no_codes_without_an_answer(self):
        silent = {"stored": None, "pending": None, "permanent": None}
        self.assertIn("NOT", report.codes_headline(silent))
        self.assertNotIn("No codes", report.codes_headline(silent))
        self.assertIn("NOT", report.codes_headline({"stored": {}, "pending": None}))
        self.assertEqual(report.codes_headline({"stored": {"10": []}, "pending": {"10": []},
                                                "permanent": None}), "No codes reported")
        self.assertEqual(report.codes_headline({"stored": {"10": ["P0171"]}, "pending": {}}),
                         "1 code(s) found")
        self.assertIn("may be more", report.codes_headline({"stored": {"10": ["P0171"]},
                                                            "pending": None}))

    def test_unreadable_codes_are_not_reported_as_clean(self):
        findings = report.interpret({"dtcs": {"stored": None, "pending": None}}, CARS["audi"])
        texts = " ".join(text for _, text in findings)
        self.assertIn("could not be read", texts)
        self.assertNotIn("No fault codes", texts)


class Adapter(unittest.TestCase):
    def test_probe(self):
        info = Elm327(SimulatorTransport("toyota")).probe()
        self.assertEqual(info["version"], "ELM327 v2.3")
        self.assertIsNone(info["stn"])
        self.assertTrue(all(ok for _, _, ok in info["probes"]))

    def test_silent_adapter_gives_a_helpful_error(self):
        class Silent(transport.Transport):
            def write(self, data):
                pass

            def read(self, timeout):
                return b""

        elm = Elm327(Silent())
        elm.command = mock.Mock(side_effect=ElmError("timeout"))
        with self.assertRaisesRegex(ElmError, "Unplug"):
            elm.wake()

    def test_wifi_transport_against_fake_adapter(self):
        """A real TCP socket, with replies split into small pieces."""
        server = socket.create_server(("127.0.0.1", 0))
        port = server.getsockname()[1]

        def serve():
            connection, _ = server.accept()
            car = SimulatorTransport("toyota")
            with connection:
                while True:
                    data = connection.recv(100)
                    if not data:
                        return
                    car.write(data)
                    reply = car.read(0)
                    for i in range(0, len(reply), 5):
                        connection.sendall(reply[i:i + 5])

        thread = threading.Thread(target=serve, daemon=True)
        thread.start()
        elm = Elm327(transport.open_transport(f"wifi:127.0.0.1:{port}"))
        try:
            result = report.run_scan(elm, CARS["toyota"], status=lambda _: None)
        finally:
            elm.close()
            server.close()
        self.assertEqual(result["vehicle"]["7E8"]["vin"], "SIMTOYOTA00000001")
        self.assertFalse(result["simulated"])

    def test_bluetooth_port_mac(self):
        self.assertEqual(transport.mac_from_hwid("8&1a2b3c4d&0&001122AABBCC_C00000000"),
                         "00:11:22:AA:BB:CC")
        self.assertIsNone(transport.mac_from_hwid("8&1a2b3c4d&0&000000000000_00000000"))

    def test_ble_characteristic_choice(self):
        vgate = {"E7810A71-73AE-499D-8C15-FAA9AEF0C3F2": {
            "BEF8D6C9-9C21-4C9E-B632-BD58C1009F9F": {"notify", "write"}}}
        self.assertEqual(transport.pick_ble_characteristics(vgate)[0][:8], "bef8d6c9")
        other = {"00001801-x": {"a": {"indicate", "write"}},
                 "abcd": {"n": {"notify"}, "w": {"write-without-response"}}}
        self.assertEqual(transport.pick_ble_characteristics(other), ("n", "w"))
        self.assertIsNone(transport.pick_ble_characteristics({}))

    def test_clear_request_is_never_left_repeatable(self):
        link = SimulatorTransport("audi")
        elm = Elm327(link)
        elm.initialize()
        elm.connect((5,))
        self.assertTrue(elm.request("04"))
        self.assertEqual(link.last_command, "ATI")
        elm.wake()
        elm.close()
        self.assertEqual(link.history.count("04"), 1)
        self.assertEqual(link.last_command, "ATI")

    def test_ble_transport_with_fake_bleak(self):
        """Exercises the threading and chunking; no real radio involved."""
        import types

        car = SimulatorTransport("toyota")
        uuid = "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f"
        written = []

        class Client:
            def __init__(self, device):
                characteristic = types.SimpleNamespace(uuid=uuid.upper(),
                                                       properties=["notify", "write"])
                self.services = [types.SimpleNamespace(
                    uuid="e7810a71-73ae-499d-8c15-faa9aef0c3f2",
                    characteristics=[characteristic])]
                self.is_connected = False

            async def connect(self):
                self.is_connected = True

            async def start_notify(self, _, callback):
                self.callback = callback

            async def write_gatt_char(self, _, data, response):
                written.append(len(data))
                car.write(bytes(data))
                reply = car.read(0)
                for i in range(0, len(reply), 20):
                    self.callback(None, bytearray(reply[i:i + 20]))

            async def disconnect(self):
                self.is_connected = False

        class Scanner:
            @staticmethod
            async def find_device_by_address(address, timeout):
                return object()

            @staticmethod
            async def find_device_by_filter(match, timeout):
                return None

        fake = types.SimpleNamespace(BleakClient=Client, BleakScanner=Scanner)
        with mock.patch.dict("sys.modules", {"bleak": fake}):
            elm = Elm327(transport.open_transport("ble:AA:BB:CC:DD:EE:FF"))
            try:
                result = report.run_scan(elm, CARS["toyota"], status=lambda _: None)
            finally:
                elm.close()
            with self.assertRaisesRegex(transport.TransportError, "not found"):
                transport.open_transport("ble:IOS-Vlink")
        self.assertEqual(result["vehicle"]["7E8"]["vin"], "SIMTOYOTA00000001")
        self.assertLessEqual(max(written), 20)

    def test_serial_transport_with_fake_pyserial(self):
        import types

        car = SimulatorTransport("honda")

        class Port:
            def __init__(self, *args, **kwargs):
                self.buffer = b""
                self.timeout = 0

            def write(self, data):
                car.write(data)
                self.buffer += car.read(0)

            @property
            def in_waiting(self):
                return len(self.buffer)

            def read(self, size):
                out, self.buffer = self.buffer[:size], self.buffer[size:]
                return out

            def close(self):
                pass

        fake = types.SimpleNamespace(Serial=Port, SerialException=OSError)
        with mock.patch.dict("sys.modules", {"serial": fake}):
            elm = Elm327(transport.open_transport("com:COM7"))
            try:
                result = report.run_scan(elm, CARS["honda"], status=lambda _: None)
            finally:
                elm.close()
        self.assertEqual(result["dtcs"]["pending"], {"10": ["P1259"]})

    def test_bad_specs(self):
        for spec in ("nonsense", "bt:123", "wifi:host:abc", "com:"):
            with self.assertRaises(transport.TransportError):
                transport.open_transport(spec)


class CommandLine(unittest.TestCase):
    def run_cli(self, *argv, answers=()):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out), \
                mock.patch("builtins.input", side_effect=list(answers)):
            code = cli.run(list(argv))
        return code, out.getvalue()

    def test_check_dtc_live(self):
        for key in CARS:
            for command in ("check", "dtc"):
                code, text = self.run_cli(command, "--car", key, "--adapter", "sim")
                self.assertEqual(code, 0, text)
        with tempfile.TemporaryDirectory() as folder:
            path = f"{folder}/sub/log.csv"
            code, text = self.run_cli("live", "--car", "honda", "--adapter", "sim",
                                      "--count", "2", "--interval", "0", "--csv", path)
            self.assertEqual(code, 0, text)
            with open(path, encoding="utf-8") as handle:
                lines = handle.read().splitlines()
            self.assertEqual(len(lines), 3)
            self.assertNotIn("maf", lines[0])  # unsupported values are dropped

    def test_clear_refuses_while_running(self):
        code, text = self.run_cli("clear", "--car", "audi", "--adapter", "sim")
        self.assertEqual(code, 1)
        self.assertIn("Stop the engine", text)

    def test_clear_needs_typed_confirmation(self):
        from obd_garage import simulator
        engine = simulator.CARS["audi"]["ecus"][0x10]
        with mock.patch.dict(engine["pids"], {0x0C: [0, 0]}):
            code, text = self.run_cli("clear", "--car", "audi", "--adapter", "sim",
                                      answers=["no"])
            self.assertIn("Nothing was changed", text)
            code, text = self.run_cli("clear", "--car", "audi", "--adapter", "sim",
                                      answers=["CLEAR"])
            self.assertIn("accepted", text)

    def test_every_guide_renders(self):
        for topic in ("connect", *CARS):
            code, text = self.run_cli("guide", topic)
            self.assertEqual(code, 0)
            self.assertGreater(len(text), 200)


if __name__ == "__main__":
    unittest.main()
