"""Smoke test of the desktop window. Skipped when there is no display."""

import time
import unittest
from unittest import mock

try:
    import tkinter as tk
    _ROOT = tk.Tk()
    _ROOT.withdraw()
except Exception:  # no Tk or no display
    _ROOT = None

from obd_garage import cli, simulator


@unittest.skipIf(_ROOT is None, "no display available")
class Window(unittest.TestCase):
    def setUp(self):
        from obd_garage.gui import App
        self.app = App(_ROOT)
        self.app.dialogs = False
        self.addCleanup(self.cleanup)

    def cleanup(self):
        self.app.ctrl.shutdown()
        self.app._closing = True
        for child in _ROOT.winfo_children():
            child.destroy()

    def until(self, condition, timeout=20):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            _ROOT.update()
            self.app.process_events()
            if condition():
                return
            time.sleep(0.05)
        self.fail("condition not reached")

    def connect(self, car_index=0):
        self.app.adapter_box.set("Simulator (demo, no hardware)")
        self.app.car_box.current(car_index)
        self.app.toggle_connection()
        self.until(lambda: self.app.connected)

    def test_adapter_list_has_simulator_and_wifi(self):
        self.assertIn("Simulator (demo, no hardware)", self.app.adapters)
        self.assertEqual(self.app.adapters["Wi-Fi adapter (192.168.0.10, port 35000)"],
                         "wifi:")

    def test_connect_shows_live_tiles_and_graph(self):
        self.connect(0)
        self.assertIn("SIMULATED", self.app.status.get())
        self.until(lambda: self.app.tiles["rpm"]["value"].cget("text") != "--")
        self.until(lambda: len(self.app.history["rpm"]) >= 3)
        self.app.select("coolant")
        self.assertEqual(self.app.selected, "coolant")
        self.assertEqual(self.app.connect_btn.cget("text"), "Disconnect")

    def test_read_codes_fills_table(self):
        self.connect(0)
        self.app.read_codes()
        self.until(lambda: len(self.app.tree.get_children()) >= 3)
        rows = [self.app.tree.item(i, "values") for i in self.app.tree.get_children()]
        self.assertIn(("stored", "P0171", "10", "System too lean (bank 1)"), rows)

    def test_status_light_follows_the_connection(self):
        light = lambda: self.app.led_label.cget("text")
        self.assertEqual(light(), "Not connected")
        self.connect(0)
        self.assertEqual(light(), "Simulation")
        self.app.toggle_connection()
        self.until(lambda: light() == "Disconnected")
        self.app.adapter_box.set("wifi:127.0.0.1:1")
        self.app.toggle_connection()
        self.assertEqual(light(), "Connecting")
        self.until(lambda: light() == "Failure")
        self.until(lambda: self.app.events.empty())
        self.assertEqual(light(), "Failure")  # still shown after the disconnect event
        self.assertEqual(self.app.led.itemcget(self.app.led_dot, "fill"), "#c62828")

    def test_status_light_rules(self):
        from obd_garage import linkstate as ls
        self.assertEqual(len(set(ls.COLORS.values())), len(ls.COLORS))
        self.assertEqual(ls.after(ls.CONNECTING, "connected"), ls.CONNECTED)
        self.assertEqual(ls.after(ls.CONNECTING, "identity"), ls.NOT_CONNECTED)
        self.assertEqual(ls.after(ls.CONNECTED, "sample"), ls.CONNECTED)

    def test_detect_car_selects_the_matching_profile(self):
        self.app.adapter_box.set("Simulator (demo, no hardware)")
        self.app.car_box.current(1)  # the simulator plays the Civic
        self.app.detect_car()
        self.until(lambda: self.app.identity is not None)
        self.assertEqual(self.app.identity["match"], "honda")
        self.assertEqual(self.app.car_box.current(), 1)
        self.assertIn("Probably", self.app.status.get())
        self.assertFalse(self.app.connected)

    def test_unanswered_code_read_is_not_headlined_as_clean(self):
        self.app.on_dtcs({"stored": None, "pending": None, "permanent": None})
        text = self.app.codes_note.cget("text")
        self.assertIn("NOT", text)
        self.assertNotIn("No codes", text)

    def test_clear_refused_while_running_shows_notice(self):
        self.connect(0)
        self.app.clear_codes()
        self.until(lambda: "Stop the engine" in self.app.status.get())

    def test_clear_asks_first(self):
        self.connect(0)
        self.app.dialogs = True
        with mock.patch("obd_garage.gui.messagebox.askyesno", return_value=False) as ask, \
                mock.patch.object(self.app.ctrl, "clear_codes") as clear:
            self.app.clear_codes()
        ask.assert_called_once()
        clear.assert_not_called()

    def test_scan_and_disconnect(self):
        self.connect(1)
        self.app.run_scan()
        self.until(lambda: "Report:" in self.app.findings.get("1.0", "end"), timeout=60)
        self.assertIn("P1259", self.app.findings.get("1.0", "end"))
        self.app.toggle_connection()
        self.until(lambda: not self.app.connected)
        self.assertEqual(self.app.status.get(), "Disconnected")
        self.assertEqual(self.app.led_label.cget("text"), "Disconnected")

    def test_connection_error_is_shown_not_raised(self):
        self.app.adapter_box.set("wifi:127.0.0.1:1")
        self.app.toggle_connection()
        self.until(lambda: "Cannot reach" in self.app.status.get())
        self.assertFalse(self.app.connected)
        self.assertEqual(str(self.app.connect_btn.cget("text")), "Connect")


if __name__ == "__main__":
    unittest.main()
