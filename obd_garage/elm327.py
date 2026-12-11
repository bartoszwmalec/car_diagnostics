"""ELM327 command layer, tolerant of the quirks of clone and iCar2 firmware."""

import re
import time

from .transport import TransportError

PROTOCOL_NAMES = {
    1: "SAE J1850 PWM", 2: "SAE J1850 VPW", 3: "ISO 9141-2 (K-line)",
    4: "ISO 14230 KWP2000, 5-baud init (K-line)", 5: "ISO 14230 KWP2000, fast init (K-line)",
    6: "ISO 15765 CAN 11-bit 500k", 7: "ISO 15765 CAN 29-bit 500k",
    8: "ISO 15765 CAN 11-bit 250k", 9: "ISO 15765 CAN 29-bit 250k",
}
CAN_PROTOCOLS = {6, 7, 8, 9}

# Replies that mean "no usable data" rather than data.
ERROR_PATTERNS = (
    "UNABLE TO CONNECT", "BUS INIT: ERROR", "BUS INIT: ...ERROR", "BUS ERROR", "BUS BUSY",
    "CAN ERROR", "FB ERROR", "DATA ERROR", "<DATA ERROR", "<RX ERROR", "RX ERROR",
    "BUFFER FULL", "LV RESET", "ACT ALERT", "LP ALERT", "ERR", "STOPPED", "NO DATA",
)


class ElmError(Exception):
    pass


class Message:
    """One complete reply from one control unit; data starts at the service byte."""

    def __init__(self, ecu, data):
        self.ecu = ecu
        self.data = data

    def __repr__(self):
        return f"Message({self.ecu!r}, {bytes(self.data).hex(' ')})"


def parse_frames(lines, protocol):
    """Turn header-on ELM327 output into Messages, reassembling CAN ISO-TP."""
    messages = []
    partial = {}  # ecu -> [expected length, data]
    for line in lines:
        compact = line.replace(" ", "")
        if not compact or not re.fullmatch(r"[0-9A-Fa-f]+", compact):
            continue
        if protocol in CAN_PROTOCOLS:
            header_len = 3 if protocol in (6, 8) else 8
            ecu, body = compact[:header_len], compact[header_len:]
            if len(body) < 2 or len(body) % 2:
                continue
            frame = list(bytes.fromhex(body))
            kind = frame[0] >> 4
            if kind == 0:  # single frame
                messages.append(Message(ecu.upper(), frame[1:1 + (frame[0] & 0x0F)]))
            elif kind == 1 and len(frame) > 1:  # first frame
                length = ((frame[0] & 0x0F) << 8) | frame[1]
                partial[ecu] = [length, frame[2:]]
            elif kind == 2 and ecu in partial:  # consecutive frame
                partial[ecu][1].extend(frame[1:])
            if ecu in partial and len(partial[ecu][1]) >= partial[ecu][0]:
                length, data = partial.pop(ecu)
                messages.append(Message(ecu.upper(), data[:length]))
        else:
            if len(compact) % 2:
                continue
            frame = list(bytes.fromhex(compact))
            header = 3
            # KWP2000 with the length in a separate byte uses a 4-byte header.
            if protocol in (4, 5) and frame and frame[0] & 0xC0 == 0x80 and not frame[0] & 0x3F:
                header = 4
            if len(frame) <= header + 1:
                continue
            messages.append(Message(f"{frame[2]:02X}", frame[header:-1]))  # drop checksum
    return messages


class Elm327:
    def __init__(self, transport, verbose=False, log=print):
        self.transport = transport
        self.verbose = verbose
        self.log = log
        self.protocol = None
        self.version = ""
        self.unsupported = []
        self.trace = lambda line: None  # receives every command and reply (see traffic.py)

    # -- low level ---------------------------------------------------------

    def command(self, text, timeout=5.0):
        """Send one line and return the reply lines up to the '>' prompt."""
        try:
            return self._exchange(text, timeout)
        except TransportError as exc:
            self.trace(f"!! {exc}")
            raise

    def adapter_text(self, command):
        """The adapter's text answer to an AT query, or None if it has none."""
        reply = self.command(command)
        text = " ".join(reply).strip()
        return None if not text or "?" in reply or text.upper() == "OK" else text

    def _exchange(self, text, timeout):
        self._drain()
        self.trace(f">> {text}")
        if self.verbose:
            self.log(f"  >> {text}")
        self.transport.write(text.encode("ascii") + b"\r")
        buffer = b""
        deadline = time.monotonic() + timeout
        while b">" not in buffer:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                self.trace(f"!! no complete answer within {timeout:.0f} s"
                           + (f"; received: {buffer!r}" if buffer else ""))
                raise ElmError(f"No answer to '{text}' within {timeout:.0f} s")
            buffer += self.transport.read(min(remaining, 0.5))
        reply = buffer.split(b">")[0].replace(b"\0", b"").decode("ascii", "replace")
        lines = [ln.strip() for ln in re.split(r"[\r\n]+", reply) if ln.strip()]
        if lines and lines[0].replace(" ", "").upper() == text.replace(" ", "").upper():
            lines = lines[1:]  # command echo, before ATE0 takes effect
        for line in lines or ["(empty)"]:
            self.trace(f"<< {line}")
        if self.verbose:
            for line in lines:
                self.log(f"  << {line}")
        return lines

    def _drain(self):
        for _ in range(20):
            if not self.transport.read(0.01):
                return

    def _at(self, command, required=False):
        reply = self.command(command)
        ok = bool(reply) and "?" not in reply
        if not ok:
            self.unsupported.append(command)
            if required:
                raise ElmError(f"The adapter rejected the essential command {command}")
        return ok

    # -- setup -------------------------------------------------------------

    def wake(self):
        """The iCar2 sleeps after about 30 idle minutes; nudge it awake.

        Never send a bare carriage return here: an ELM327 repeats its previous
        command on an empty line, which could repeat a "clear codes" request.
        """
        for _ in range(3):
            try:
                self.command("ATI", timeout=2)
                return
            except ElmError:
                continue
        raise ElmError("The adapter does not answer. Unplug it from the car for 10 seconds, "
                       "plug it back in and try again.")

    def initialize(self):
        self.wake()
        self.unsupported = []
        reset = self.command("ATZ", timeout=8)
        time.sleep(0.3)
        self._at("ATE0", required=True)
        self._at("ATL0")
        self._at("ATS1")
        self._at("ATH1", required=True)
        self._at("ATAT1")
        identity = self.command("ATI")
        self.version = identity[-1] if identity else (reset[-1] if reset else "unknown")

    def voltage(self):
        """Battery voltage measured by the adapter itself (works with ignition off)."""
        reply = self.command("ATRV")
        match = re.search(r"(\d+(?:\.\d+)?)\s*V", " ".join(reply), re.I)
        return float(match.group(1)) if match else None

    # A K-line engine computer may keep an abandoned session this long and ignore a new
    # request meanwhile (seen on a 2003 Audi A4).
    rest_s = 6.0

    def connect(self, protocols, status=None):
        """Try the given protocols, then automatic search. Returns the protocol number."""
        failures = []
        found = self._attempt(list(protocols) + [0], status, failures)
        k_line = [p for p in protocols if p in (3, 4, 5)]
        if found is None and k_line:
            if status:
                status("Waiting for the car's previous session to expire...")
            time.sleep(self.rest_s)
            found = self._attempt(k_line, status, failures)
        if found is not None:
            return found
        raise ElmError("Could not talk to the car. Is the ignition ON (position II)?\n  "
                       + "\n  ".join(dict.fromkeys(failures)))

    def reconnect(self, protocols, status=None):
        """Drop the session properly and open it again, the protocol that worked first."""
        previous, self.protocol = self.protocol, None
        self._recover()
        if previous and previous not in CAN_PROTOCOLS:
            time.sleep(self.rest_s)
        order = ([previous] if previous else []) + [p for p in protocols if p != previous]
        return self.connect(order, status)

    def _attempt(self, order, status, failures):
        """One pass over the protocols; returns the one that answered, or None."""
        for number in order:
            label = PROTOCOL_NAMES.get(number, "automatic search")
            if status:
                status(f"Trying {label}...")
            if not self._at(f"ATSP{number}"):
                failures.append(f"{label}: adapter does not support it")
                continue
            try:
                # K-line slow init and auto search can take well over 10 s.
                lines = self.command("0100", timeout=30 if number == 0 else 15)
            except ElmError as exc:
                failures.append(f"{label}: {exc}")
                self._recover()
                continue
            actual = number or self._current_protocol()
            if actual and any(m.data[:2] == [0x41, 0x00] for m in parse_frames(lines, actual)):
                self.protocol = actual
                if actual not in CAN_PROTOCOLS:
                    self._at("ATSTFF")  # slow K-line modules need the longest timeout
                return actual
            failures.append(f"{label}: {self._error_text(lines) or 'no valid reply'}")
            self._recover()
        return None

    def _recover(self):
        try:
            self.command("ATPC", timeout=3)
        except ElmError:
            self.wake()

    def _current_protocol(self):
        reply = "".join(self.command("ATDPN")).upper()
        match = re.fullmatch(r"A?([0-9A-F])", reply)
        return int(match.group(1), 16) if match else None

    @staticmethod
    def _error_text(lines):
        for line in lines:
            upper = line.upper()
            if upper == "?" or any(p in upper for p in ERROR_PATTERNS):
                return line
        return None

    # -- requests ----------------------------------------------------------

    def request(self, hex_request, timeout=8.0):
        """Send an OBD request; return Messages that answer it (may be empty)."""
        if self.protocol is None:
            raise ElmError("Not connected to the car")
        try:
            lines = self.command(hex_request, timeout=timeout)
        finally:
            if hex_request.startswith("04"):
                self.forget_last_command()
        if any("UNABLE TO CONNECT" in ln.upper() or "LV RESET" in ln.upper() for ln in lines):
            raise ElmError(f"Connection to the car was lost ({' / '.join(lines)})")
        service = int(hex_request[:2], 16) + 0x40
        return [m for m in parse_frames(lines, self.protocol) if m.data[:1] == [service]]

    def forget_last_command(self):
        """Replace the adapter's repeat buffer with something harmless."""
        try:
            self.command("ATI", timeout=3)
        except (ElmError, TransportError):
            pass

    def close(self):
        try:
            if self.protocol is not None:
                self.command("ATPC", timeout=2)  # end the K-line session politely
        except (ElmError, TransportError):
            pass
        self.forget_last_command()
        self.transport.close()

    # -- adapter self-check ------------------------------------------------

    PROBES = (
        ("ATAL", "long messages"), ("ATAT2", "aggressive adaptive timing"),
        ("ATSTFF", "adjustable timeout"), ("ATCAF1", "CAN formatting"),
        ("ATSH7DF", "custom CAN header"), ("ATIB10", "K-line baud selection"),
        ("ATKW0", "K-line key-word check control"), ("ATSW92", "K-line keep-alive timing"),
        ("ATSP3", "ISO 9141-2 (Honda)"), ("ATSP5", "KWP2000 (Audi)"),
        ("ATSP6", "CAN 500k (Toyota)"),
    )

    def probe(self):
        """Identify the adapter and test which commands its firmware accepts."""
        self.initialize()
        info = {"version": self.version, "voltage": self.voltage()}
        for key, command in (("description", "AT@1"), ("stn", "STI")):
            reply = self.command(command)
            info[key] = " ".join(reply) if reply and "?" not in reply else None
        results = []
        for command, label in self.PROBES:
            reply = self.command(command)
            results.append((command, label, "OK" in " ".join(reply).upper()))
        self.command("ATD")  # restore defaults after probing
        info["probes"] = results
        return info
