"""Records the raw conversation with the adapter, one file per connection.

The VIN and Bluetooth addresses are removed before anything is written. While
"quiet" (live polling) lines are only kept in memory and written out if
something goes wrong.
"""

import re
from collections import deque
from datetime import datetime
from pathlib import Path

_ADDRESS = re.compile(r"([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
_HEX_BYTES = re.compile(r"([0-9A-Fa-f]{2} ?){4,}")
KEEP_SESSIONS = 10
MAX_BYTES = 2_000_000


class TrafficLog:
    def __init__(self, folder, keep=KEEP_SESSIONS, max_bytes=MAX_BYTES):
        self.folder = Path(folder)
        self.keep = keep
        self.max_bytes = max_bytes
        self.path = None
        self.quiet = False
        self._context = deque(maxlen=40)
        self._vin_request = False
        self._full = False

    def start(self, header):
        now = datetime.now()
        try:
            self.folder.mkdir(parents=True, exist_ok=True)
        except OSError:
            self.path = None
            return
        self.path = self.folder / f"traffic-{now:%Y%m%d-%H%M%S-%f}.log"
        self.quiet = self._full = self._vin_request = False
        self._context.clear()
        self._write(f"== {now:%Y-%m-%dT%H:%M:%S}  {self._redact(header)}")
        for old in sorted(self.folder.glob("traffic-*.log"))[:-self.keep]:
            old.unlink(missing_ok=True)

    def line(self, text):
        if self.path is None:
            return
        stamped = f"{datetime.now():%H:%M:%S.%f}"[:12] + " " + self._redact(text)
        if self.quiet:
            self._context.append(stamped)
        else:
            self._write(stamped)

    def problem(self, reason):
        if self.path is None:
            return
        self.quiet = False
        if self._context:
            self._write("-- last lines of live polling before the problem:")
            for line in self._context:
                self._write(line)
            self._context.clear()
        self.line("!! " + reason)

    def _redact(self, text):
        safe = _ADDRESS.sub("XX:XX:XX:XX:XX:XX", text)
        if safe.startswith(">> "):
            self._vin_request = safe.replace(" ", "").startswith(">>0902")
        elif self._vin_request and _HEX_BYTES.search(safe):
            return safe[:2] + " [VIN reply hidden]"
        return safe

    def _write(self, line):
        if self.path is None or self._full:
            return
        try:
            if self.path.exists() and self.path.stat().st_size > self.max_bytes:
                self._full = True
                line = "-- log is full; nothing more is recorded for this connection"
            with self.path.open("a", encoding="utf-8") as handle:
                handle.write(line + "\n")
        except OSError:
            pass  # logging must never disturb the diagnostics
