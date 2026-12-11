"""Desktop window (Tkinter, which ships with Python).

Private by design: the only network traffic is the connection to your own
adapter (Bluetooth, or Wi-Fi to the adapter's own network). No ads, no
analytics, no accounts, no update checks.
"""

import os
import queue
import threading
import tkinter as tk
from collections import deque
from datetime import datetime
from tkinter import messagebox, ttk

from . import cli, derived, discovery, dtc, linkstate, report, transport
from .cars import CARS
from .session import Controller

FONT = "Segoe UI"
HISTORY = 150
TILE_WIDTH = 212
TILE_HEIGHT = 92
GRAPH_COLOR = "#1565c0"
TILE_BORDER = "#c8ccd2"
ERROR_COLOR = "#c62828"
LOGS = cli.ROOT / "logs"

SIM_LABEL = "Simulator (demo, no hardware)"
WIFI_LABEL = "Wi-Fi adapter (192.168.0.10, port 35000)"


class App:
    def __init__(self, root):
        self.root = root
        self.dialogs = True            # tests switch dialogs off
        self.events = queue.Queue()
        self.ctrl = Controller(lambda name, payload: self.events.put((name, payload)),
                               log_folder=cli.LOGS)
        self.code_status = None
        self.identity = None
        self.detect_spec = ""
        self.car = None
        self.connected = False
        self.connecting = False
        self.paused = False
        self.tiles = {}
        self.history = {}
        self.selected = "rpm"
        self.adapters = {}
        self.car_keys = list(CARS)
        self._closing = False

        root.title("OBD Garage")
        width = min(1000, root.winfo_screenwidth() - 60)
        height = min(720, root.winfo_screenheight() - 110)
        root.geometry(f"{width}x{height}")
        root.minsize(min(700, width), min(520, height))
        self._build()
        self.refresh_adapters()
        root.protocol("WM_DELETE_WINDOW", self.close)
        root.after(50, self._tick)

    # -- layout ------------------------------------------------------------------

    def _build(self):
        top = ttk.Frame(self.root, padding=(10, 10, 10, 4))
        top.pack(fill="x")
        ttk.Label(top, text="Car").grid(row=0, column=0, sticky="w")
        self.car_box = ttk.Combobox(top, state="readonly", width=46,
                                    values=[c.title for c in CARS.values()])
        self.car_box.current(0)
        self.car_box.grid(row=0, column=1, padx=6, sticky="w")
        ttk.Label(top, text="Adapter").grid(row=1, column=0, sticky="w", pady=(6, 0))
        self.adapter_box = ttk.Combobox(top, width=46)
        self.adapter_box.grid(row=1, column=1, padx=6, pady=(6, 0), sticky="w")
        buttons = ttk.Frame(top)
        buttons.grid(row=1, column=2, sticky="w", pady=(6, 0))
        ttk.Button(buttons, text="Refresh", command=self.refresh_adapters).pack(side="left")
        ttk.Button(buttons, text="Scan BLE", command=self.scan_ble).pack(side="left", padx=4)
        self.connect_btn = ttk.Button(top, text="Connect", width=14, command=self.toggle_connection)
        self.connect_btn.grid(row=0, column=2, sticky="w")
        self.detect_btn = ttk.Button(top, text="Detect car", width=14, command=self.detect_car)
        self.detect_btn.grid(row=0, column=3, sticky="w", padx=4)
        top.columnconfigure(4, weight=1)  # pushes the status light to the top right corner
        light = ttk.Frame(top)
        light.grid(row=0, column=4, sticky="ne")
        self.led = tk.Canvas(light, width=18, height=18, highlightthickness=0)
        self.led_dot = self.led.create_oval(2, 2, 16, 16, outline="#555555")
        self.led.pack(side="left")
        self.led_label = tk.Label(light, font=(FONT, 10, "bold"))
        self.led_label.pack(side="left", padx=(4, 0))
        self.link_state = None
        self.had_session = False
        self.show_link_state(linkstate.NOT_CONNECTED)
        self.status = tk.StringVar(value="Not connected")
        self.status_label = tk.Label(top, textvariable=self.status, anchor="w", fg="#555",
                                     font=(FONT, 10, "bold"))
        self.status_label.grid(row=2, column=0, columnspan=5, sticky="w", pady=(8, 0))

        self.tabs = ttk.Notebook(self.root)
        self.tabs.pack(fill="both", expand=True, padx=10, pady=6)
        self._build_dashboard()
        self._build_codes()
        self._build_scan()
        self._build_log()

        footer = tk.Label(self.root, anchor="w", fg="#2e7d32", font=(FONT, 8),
                          text="Private: no internet access, no ads, no analytics. "
                               "Data stays on this PC.")
        footer.pack(fill="x", padx=12, pady=(0, 6))

    def _build_dashboard(self):
        page = ttk.Frame(self.tabs, padding=8)
        self.tabs.add(page, text="Dashboard")
        self.tile_frame = ttk.Frame(page)
        self.tile_frame.pack(fill="x")
        self.tile_frame.bind("<Configure>", self._layout_tiles)
        self.hint = ttk.Label(page, text="Connect to see live values. Click a tile to graph it.")
        self.hint.pack(anchor="w", pady=4)
        self.trip_label = ttk.Label(page, text="")
        self.trip_label.pack(anchor="w")
        # The buttons are placed first at the bottom, so many tiles can never push them away.
        controls = ttk.Frame(page)
        controls.pack(side="bottom", fill="x")
        self.graph = tk.Canvas(page, height=90, bg="white", highlightthickness=1,
                               highlightbackground=TILE_BORDER)
        self.graph.pack(fill="both", expand=True, pady=6)
        self.pause_btn = ttk.Button(controls, text="Pause", command=self.toggle_pause)
        self.pause_btn.pack(side="left")
        self.record_var = tk.BooleanVar(value=False)
        ttk.Checkbutton(controls, text="Record to CSV", variable=self.record_var,
                        command=self.toggle_record).pack(side="left", padx=12)
        self.record_label = ttk.Label(controls, text="")
        self.record_label.pack(side="left")

    def _build_codes(self):
        page = ttk.Frame(self.tabs, padding=8)
        self.tabs.add(page, text="Fault codes")
        bar = ttk.Frame(page)
        bar.pack(fill="x")
        ttk.Button(bar, text="Read codes", command=self.read_codes).pack(side="left")
        ttk.Button(bar, text="Clear codes...", command=self.clear_codes).pack(side="left", padx=8)
        self.codes_note = ttk.Label(bar, text="")
        self.codes_note.pack(side="left", padx=8)
        self.tree = ttk.Treeview(page, columns=("kind", "code", "module", "text"),
                                 show="headings", height=12)
        for column, title, width in (("kind", "Kind", 90), ("code", "Code", 80),
                                     ("module", "Module", 80), ("text", "Meaning", 600)):
            self.tree.heading(column, text=title)
            self.tree.column(column, width=width, anchor="w")
        self.tree.pack(fill="both", expand=True, pady=8)

    def _build_scan(self):
        page = ttk.Frame(self.tabs, padding=8)
        self.tabs.add(page, text="Full scan")
        bar = ttk.Frame(page)
        bar.pack(fill="x")
        self.scan_btn = ttk.Button(bar, text="Run full scan", command=self.run_scan)
        self.scan_btn.pack(side="left")
        ttk.Button(bar, text="Open reports folder", command=self.open_reports).pack(
            side="left", padx=8)
        self.scan_note = ttk.Label(bar, text="")
        self.scan_note.pack(side="left", padx=8)
        self.findings = self._text(page)

    def _build_log(self):
        page = ttk.Frame(self.tabs, padding=8)
        self.tabs.add(page, text="Adapter log")
        bar = ttk.Frame(page)
        bar.pack(fill="x")
        ttk.Button(bar, text="Open raw logs folder", command=self.open_logs).pack(side="left")
        ttk.Label(bar, text="Real adapter traffic is recorded on this PC only; VIN and address "
                            "are left out.").pack(side="left", padx=8)
        self.log_text = self._text(page)

    @staticmethod
    def _text(parent):
        frame = ttk.Frame(parent)
        frame.pack(fill="both", expand=True, pady=8)
        text = tk.Text(frame, wrap="word", state="disabled", font=("Consolas", 10), height=12)
        scroll = ttk.Scrollbar(frame, command=text.yview)
        text.configure(yscrollcommand=scroll.set)
        scroll.pack(side="right", fill="y")
        text.pack(side="left", fill="both", expand=True)
        return text

    @staticmethod
    def _append(widget, line):
        widget.configure(state="normal")
        widget.insert("end", line + "\n")
        widget.see("end")
        widget.configure(state="disabled")

    # -- adapters ------------------------------------------------------------------

    def refresh_adapters(self):
        entries = {SIM_LABEL: "sim", WIFI_LABEL: "wifi:"}
        try:
            devices = transport.paired_bluetooth_devices()
        except Exception:
            devices = {}
        ranked = sorted(devices.items(), key=lambda kv: (
            not transport.ADAPTER_NAME_RE.search(kv[1]), kv[1].lower()))
        for mac, name in ranked:
            star = "* " if transport.ADAPTER_NAME_RE.search(name) else ""
            entries[f"{star}{name or mac} (Bluetooth)"] = f"bt:{mac}"
        saved = cli.load_adapter()
        if saved and saved not in entries.values():
            entries[f"Saved: {saved}"] = saved
        self.adapters = entries
        self.adapter_box.configure(values=list(entries))
        if not self.adapter_box.get():
            starred = [label for label in entries if label.startswith("* ")]
            saved_label = next((k for k, v in entries.items() if v == saved), None)
            self.adapter_box.set(saved_label or (starred[0] if starred else SIM_LABEL))

    def scan_ble(self):
        self.set_status("Scanning for Bluetooth LE devices (8 s)...")

        def work():
            try:
                self.events.put(("ble", transport.scan_ble()))
            except transport.TransportError as exc:
                self.events.put(("error", {"job": "ble", "message": str(exc)}))

        threading.Thread(target=work, daemon=True).start()

    def _selected_spec(self):
        text = self.adapter_box.get().strip()
        return self.adapters.get(text, text)

    # -- actions ---------------------------------------------------------------------

    def toggle_connection(self):
        if self.connected:
            self.set_status("Disconnecting...")
            self.ctrl.disconnect()
            return
        spec = self._selected_spec()
        if not spec:
            self.set_status("Choose an adapter first.", "#c62828")
            return
        car_key = self.car_keys[self.car_box.current()]
        if spec == "sim":
            spec = f"sim:{car_key}:live"
        self.connecting = True
        self.connect_btn.state(["disabled"])
        self.show_link_state(linkstate.CONNECTING)
        self.set_status("Connecting... (K-line cars can take over 10 seconds)")
        self.ctrl.connect(spec, car_key)

    def detect_car(self):
        if self.connected:
            self.set_status("Disconnect first to detect the car.", ERROR_COLOR)
            return
        spec = self._selected_spec()
        if not spec:
            self.set_status("Choose an adapter first.", ERROR_COLOR)
            return
        if spec == "sim":
            spec = f"sim:{self.car_keys[self.car_box.current()]}"
        self.detect_spec = spec
        self.connect_btn.state(["disabled"])
        self.detect_btn.state(["disabled"])
        self.show_link_state(linkstate.CONNECTING)
        self.set_status("Detecting the car... (can take up to a minute)")
        self.ctrl.identify(spec, cli.load_known_cars())

    def open_logs(self):
        LOGS.mkdir(parents=True, exist_ok=True)
        if hasattr(os, "startfile"):
            os.startfile(LOGS)

    def on_identity(self, identity):
        self.identity = identity
        self.connect_btn.state(["!disabled"])
        self.detect_btn.state(["!disabled"])
        title = CARS[identity["match"]].title
        heading = {"VIN": "From the VIN", "remembered": "Recognised",
                   "likely": "Probably (please confirm)"}.get(identity["confidence"],
                                                              "Not recognised")
        self.set_status(f"{heading}: {title}")
        card = discovery.describe(identity)
        self._append(self.log_text, f"Detected: {title} ({identity['confidence']})\n{card}")
        self.car_box.current(self.car_keys.index(identity["match"]))
        if self.dialogs and messagebox.askyesno(
                heading, f"{title}\n{identity['reason']}\n\n{card}\n\nUse this car and connect?\n"
                         "(No = pick another car from the list yourself.)"):
            if not self.detect_spec.startswith("sim"):
                cli.remember_car(identity, identity["match"])
            self.toggle_connection()

    def on_reconnecting(self, _):
        self.connect_btn.state(["disabled"])
        self.set_status("Link lost. Trying once to reconnect...", "#e65100")

    def on_codestatus(self, text):
        self.code_status = text

    def toggle_pause(self):
        self.paused = not self.paused
        self.pause_btn.configure(text="Resume" if self.paused else "Pause")
        self.ctrl.set_polling(not self.paused)

    def toggle_record(self):
        if self.record_var.get():
            if not self.connected:
                self.record_var.set(False)
                self.set_status("Connect before recording.", "#c62828")
                return
            name = f"{self.car.key}-{datetime.now():%Y%m%d-%H%M%S}.csv"
            self.ctrl.start_log(LOGS / name)
        else:
            self.ctrl.stop_log()

    def read_codes(self):
        self.codes_note.configure(text="Reading...")
        self.ctrl.read_dtcs()

    def clear_codes(self):
        if not self.connected:
            self.set_status("Connect to a car first.", "#c62828")
            return
        if self.dialogs and not messagebox.askyesno(
                "Clear fault codes",
                "Clearing erases fault codes, the freeze frame and readiness status.\n"
                "It does not repair anything, and the engine must be OFF.\n\n"
                "Run a full scan first if you want a record.\n\nClear the codes now?",
                icon="warning", default="no"):
            return
        self.ctrl.clear_codes()

    def run_scan(self):
        self.scan_btn.state(["disabled"])
        self.scan_note.configure(text="Scanning... (can take a minute on K-line cars)")
        self._set_text(self.findings, "")
        self.ctrl.scan(str(cli.REPORTS))

    def open_reports(self):
        cli.REPORTS.mkdir(parents=True, exist_ok=True)
        if hasattr(os, "startfile"):
            os.startfile(cli.REPORTS)

    def close(self):
        if self._closing:
            return
        self._closing = True
        self.ctrl.shutdown()
        self.root.destroy()

    # -- events from the worker --------------------------------------------------------

    def _tick(self):
        if self._closing:
            return
        self.process_events()
        self.root.after(50, self._tick)

    def process_events(self):
        for _ in range(200):
            try:
                name, payload = self.events.get_nowait()
            except queue.Empty:
                return
            self.had_session = self.had_session or name == "connected"
            simulated = name == "connected" and payload["simulated"]
            self.show_link_state(linkstate.after(self.link_state, name, simulated,
                                                 self.had_session))
            handler = getattr(self, f"on_{name}", None)
            if handler:
                handler(payload)

    def on_connected(self, info):
        self.connecting = False
        self.connected = True
        self.paused = False
        self.car = CARS[info["car"]]
        self.connect_btn.configure(text="Disconnect")
        self.connect_btn.state(["!disabled"])
        self.pause_btn.configure(text="Pause")
        tag = "SIMULATED  " if info["simulated"] else ""
        volts = f"  |  {info['voltage']} V" if info["voltage"] is not None else ""
        self.set_status(f"{tag}Connected: {info['protocol']}  |  modules {', '.join(info['ecus'])}"
                        f"{volts}", "#2e7d32")
        self._make_tiles(info["keys"])
        self.hint.configure(text="Live values. Click a tile to graph it."
                                 + ("  (demo data, not a real car)" if info["simulated"] else ""))

    def on_disconnected(self, _):
        self.connecting = False
        self.connected = False
        self.connect_btn.configure(text="Connect")
        self.connect_btn.state(["!disabled"])
        self.record_var.set(False)
        self.record_label.configure(text="")
        self.scan_btn.state(["!disabled"])
        if str(self.status_label.cget("fg")) != ERROR_COLOR:  # keep an error message visible
            self.set_status(self.link_state)  # same words as the light

    def on_sample(self, values):
        if self.paused:
            return
        for key, value in values.items():
            tile = self.tiles.get(key)
            if tile is None or not isinstance(value, (int, float)):
                continue
            tile["lo"] = value if tile["lo"] is None else min(tile["lo"], value)
            tile["hi"] = value if tile["hi"] is None else max(tile["hi"], value)
            self.history[key].append(value)
            tile["value"].configure(text=f"{value:g}", fg=self._color(key, value))
            tile["range"].configure(
                text=f"{tile['unit']}    min {tile['lo']:g}   max {tile['hi']:g}")
        self._draw_graph()

    def on_dtcs(self, result):
        self.tree.delete(*self.tree.get_children())
        key = self.car.key if self.car else None
        for kind, per_ecu in result.items():
            if per_ecu is None:
                self.tree.insert("", "end", values=(kind, "-", "-", "no answer (not supported "
                                                                      "or read failed)"))
                continue
            for ecu, codes in per_ecu.items():
                for code in codes:
                    self.tree.insert("", "end", values=(kind, code, ecu,
                                                        dtc.describe(code, key)))
        extra = (f"  {self.code_status}"
                 if report.codes_unanswered(result) and self.code_status else "")
        self.codes_note.configure(
            text=report.codes_headline(result) + extra,
            foreground=ERROR_COLOR if report.codes_unanswered(result) else "")

    def on_cleared(self, accepted):
        self.codes_note.configure(
            text="The car accepted the clear request. Turn the ignition off for 30 s."
            if accepted else "No confirmation from the car; read the codes again.")
        self.ctrl.read_dtcs()

    def on_scan(self, payload):
        self.scan_btn.state(["!disabled"])
        self.scan_note.configure(text="Done. Report saved.")
        marks = {"bad": "FAULT", "warn": "CHECK", "ok": "OK", "info": "NOTE"}
        lines = [f"[{marks[s]}] {t}" for s, t in payload["result"]["findings"]]
        self._set_text(self.findings, "\n".join(lines) + f"\n\nReport: {payload['markdown']}")

    def on_polling(self, _):
        pass

    def on_logging(self, info):
        self.record_label.configure(text=f"Recording to {info['path']}" if info["recording"]
                                    else "")

    def on_log(self, line):
        self._append(self.log_text, line)

    def on_notice(self, message):
        self.set_status(message, "#e65100")
        if self.dialogs:
            messagebox.showinfo("OBD Garage", message)

    def on_error(self, info):
        self.connecting = False
        self.connect_btn.state(["!disabled"])
        self.detect_btn.state(["!disabled"])
        self.scan_btn.state(["!disabled"])
        self.scan_note.configure(text="")
        self._append(self.log_text, f"ERROR ({info['job']}): {info['message']}")
        self.set_status(info["message"].splitlines()[0], ERROR_COLOR)
        if self.dialogs and info["job"] != "poll":
            messagebox.showerror("OBD Garage", info["message"])

    def on_ble(self, devices):
        lines = [f"ble:{address}   {name or '(unnamed)'}" for name, address in sorted(devices)]
        self._append(self.log_text, "Bluetooth LE devices:\n  " + "\n  ".join(lines or ["none"]))
        for name, address in devices:
            if transport.ADAPTER_NAME_RE.search(name or ""):
                self.adapters[f"* {name} (Bluetooth LE)"] = f"ble:{address}"
        self.adapter_box.configure(values=list(self.adapters))
        self.set_status(f"Found {len(devices)} Bluetooth LE device(s); see the Adapter log tab.")

    # -- helpers --------------------------------------------------------------------------

    def show_link_state(self, state):
        self.link_state = state
        color = linkstate.COLORS[state]
        self.led.itemconfigure(self.led_dot, fill=color)
        self.led_label.configure(text=state, fg=color)

    def set_status(self, text, color="#555"):
        self.status.set(text)
        self.status_label.configure(fg=color)

    def _set_text(self, widget, text):
        widget.configure(state="normal")
        widget.delete("1.0", "end")
        widget.insert("end", text)
        widget.configure(state="disabled")

    def _make_tiles(self, keys):
        for child in self.tile_frame.winfo_children():
            child.destroy()
        self.tiles, self.history = {}, {}
        for index, key in enumerate(keys):
            title, unit = derived.title_unit(key)
            # Fixed-size tiles, so the grid can reflow to whatever width the window has.
            frame = tk.Frame(self.tile_frame, bg="white", highlightthickness=2,
                             highlightbackground=TILE_BORDER, padx=8, pady=4,
                             width=TILE_WIDTH, height=TILE_HEIGHT)
            frame.pack_propagate(False)
            name = tk.Label(frame, text=title, bg="white", fg="#555", anchor="w",
                            font=(FONT, 9))
            value = tk.Label(frame, text="--", bg="white", anchor="w", fg="#1b1b1b",
                             font=(FONT, 20, "bold"))
            detail = tk.Label(frame, text=unit, bg="white", fg="#888", anchor="w",
                              font=(FONT, 8))
            for widget in (name, value, detail):
                widget.pack(fill="x")
            for widget in (frame, name, value, detail):
                widget.bind("<Button-1>", lambda _e, k=key: self.select(k))
            self.tiles[key] = {"frame": frame, "value": value, "range": detail,
                               "unit": unit, "lo": None, "hi": None, "title": title}
            self.history[key] = deque(maxlen=HISTORY)
        self._layout_tiles()
        self.select(self.selected if self.selected in self.tiles else keys[0])

    def _layout_tiles(self, _event=None):
        """Re-flow the tiles into as many columns as the window width allows."""
        if not self.tiles:
            return
        width = self.tile_frame.winfo_width()
        columns = max(1, min(len(self.tiles), (width if width > 1 else 900) // (TILE_WIDTH + 12)))
        for index, tile in enumerate(self.tiles.values()):
            tile["frame"].grid(row=index // columns, column=index % columns, padx=4, pady=4)

    def on_trip(self, summary):
        self.trip_label.configure(text=summary)

    def select(self, key):
        self.selected = key
        self.ctrl.focus = key  # on K-line cars the graphed value is then read more often
        for name, tile in self.tiles.items():
            tile["frame"].configure(
                highlightbackground=GRAPH_COLOR if name == key else TILE_BORDER)
        self._draw_graph()

    def _color(self, key, value):
        if key == "coolant" and self.car:
            low, high = self.car.coolant_warm
            return "#c62828" if value > high else "#1565c0" if value < low else "#1b1b1b"
        if key in ("stft1", "ltft1"):
            return "#c62828" if abs(value) > 20 else "#e65100" if abs(value) > 10 else "#1b1b1b"
        return "#1b1b1b"

    def _draw_graph(self):
        canvas = self.graph
        canvas.delete("all")
        tile = self.tiles.get(self.selected)
        data = list(self.history.get(self.selected, ()))
        if tile is None:
            return
        canvas.create_text(10, 10, anchor="nw", fill="#333", font=(FONT, 10, "bold"),
                           text=f"{tile['title']} ({tile['unit']})")
        if len(data) < 2:
            return
        width = max(canvas.winfo_width(), 300)
        height = max(canvas.winfo_height(), 120)
        left, right, top, bottom = 52, 12, 34, 14
        low, high = min(data), max(data)
        if high - low < 1e-9:
            low, high = low - 1, high + 1
        points = []
        for i, value in enumerate(data):
            x = left + (width - left - right) * i / (HISTORY - 1)
            y = height - bottom - (height - top - bottom) * (value - low) / (high - low)
            points += [x, y]
        canvas.create_line(left, top, left, height - bottom, fill=TILE_BORDER)
        canvas.create_line(left, height - bottom, width - right, height - bottom,
                           fill=TILE_BORDER)
        canvas.create_text(left - 6, top, anchor="e", text=f"{high:g}", fill="#666",
                           font=(FONT, 8))
        canvas.create_text(left - 6, height - bottom, anchor="e", text=f"{low:g}",
                           fill="#666", font=(FONT, 8))
        canvas.create_line(*points, fill=GRAPH_COLOR, width=2)


def run_gui():
    try:  # sharp text on high-DPI screens
        import ctypes
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        pass
    root = tk.Tk()
    App(root)
    root.mainloop()
    return 0
