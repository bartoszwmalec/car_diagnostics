"""Byte transports to the adapter.

The Vgate iCar2 is sold with three different radios, so each has a transport:

    com:COM5                 classic Bluetooth (3.0) through a Windows COM port
    bt:AA:BB:CC:DD:EE:FF[/1] classic Bluetooth, direct RFCOMM (no COM port needed)
    ble:AA:BB:CC:DD:EE:FF    Bluetooth LE (4.0), needs the "bleak" package
    ble:IOS-Vlink            Bluetooth LE, found by name
    wifi:192.168.0.10:35000  Wi-Fi version
    sim:audi                 built-in simulator (sim:audi:live makes values move)
"""

import queue
import re
import socket
import threading
import time

WIFI_DEFAULT = ("192.168.0.10", 35000)

ADAPTER_NAME_RE = re.compile(r"v-?link|vgate|icar|obd|elm|konnwei", re.I)


class TransportError(Exception):
    pass


class Transport:
    """Minimal interface: write bytes, read whatever has arrived."""

    description = "?"

    def write(self, data: bytes):
        raise NotImplementedError

    def read(self, timeout: float) -> bytes:
        """Return available bytes, or b'' if nothing arrived within timeout."""
        raise NotImplementedError

    def close(self):
        pass


class SocketTransport(Transport):
    def __init__(self, sock, description):
        self.sock = sock
        self.description = description

    def write(self, data):
        try:
            self.sock.settimeout(5)
            self.sock.sendall(data)
        except OSError as exc:
            raise TransportError(f"Lost the connection to the adapter: {exc}") from exc

    def read(self, timeout):
        try:
            self.sock.settimeout(max(timeout, 0.01))
            data = self.sock.recv(1024)
        except socket.timeout:
            return b""
        except OSError as exc:
            raise TransportError(f"Lost the connection to the adapter: {exc}") from exc
        if not data:
            raise TransportError("The adapter closed the connection.")
        return data

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


def open_wifi(host, port, timeout=6):
    try:
        sock = socket.create_connection((host, port), timeout=timeout)
    except OSError as exc:
        raise TransportError(
            f"Cannot reach the Wi-Fi adapter at {host}:{port} ({exc}). "
            "Is the PC connected to the adapter's Wi-Fi network?") from exc
    return SocketTransport(sock, f"Wi-Fi {host}:{port}")


def open_rfcomm(mac, channel=1, timeout=15):
    if not hasattr(socket, "AF_BLUETOOTH"):
        raise TransportError("This Python has no Bluetooth socket support; use com:COMx instead.")
    sock = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
    try:
        sock.settimeout(timeout)
        sock.connect((mac, channel))
    except OSError as exc:
        sock.close()
        raise TransportError(
            f"Bluetooth connection to {mac} failed ({exc}). Check that the adapter is "
            "plugged in, paired in Windows, and not connected to a phone.") from exc
    # no address in the description: it ends up in saved reports
    return SocketTransport(sock, f"Bluetooth (classic, channel {channel})")


class SerialTransport(Transport):
    def __init__(self, port, baud=38400):
        try:
            import serial
        except ImportError as exc:
            raise TransportError(
                "COM ports need pyserial:  py -m pip install pyserial\n"
                f"(import failed: {exc}). Or use bt:<MAC>, which needs nothing extra.") from exc
        try:
            self.port = serial.Serial(port, baud, timeout=0.1, write_timeout=5)
        except (serial.SerialException, OSError, ValueError) as exc:
            raise TransportError(
                f"Cannot open {port} ({exc}). Use the OUTGOING Bluetooth port, and close "
                "other apps that may be using it.") from exc
        self.description = f"serial port {port}"

    def write(self, data):
        try:
            self.port.write(data)
        except Exception as exc:  # pyserial raises several unrelated types
            raise TransportError(f"Serial write failed: {exc}") from exc

    def read(self, timeout):
        try:
            self.port.timeout = max(timeout, 0.01)
            first = self.port.read(1)
            if not first:
                return b""
            return first + self.port.read(self.port.in_waiting)
        except Exception as exc:
            raise TransportError(f"Serial read failed: {exc}") from exc

    def close(self):
        try:
            self.port.close()
        except Exception:
            pass


# (service, notify characteristic, write characteristic) seen on ELM327 BLE adapters.
BLE_PROFILES = (
    ("e7810a71-73ae-499d-8c15-faa9aef0c3f2",
     "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
     "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f"),
    ("0000fff0-0000-1000-8000-00805f9b34fb",
     "0000fff1-0000-1000-8000-00805f9b34fb",
     "0000fff2-0000-1000-8000-00805f9b34fb"),
    ("0000ffe0-0000-1000-8000-00805f9b34fb",
     "0000ffe1-0000-1000-8000-00805f9b34fb",
     "0000ffe1-0000-1000-8000-00805f9b34fb"),
)


def pick_ble_characteristics(services):
    """Choose (notify_uuid, write_uuid) from {service: {char: set(properties)}}."""
    lowered = {s.lower(): {c.lower(): p for c, p in chars.items()}
               for s, chars in services.items()}
    for service, notify, write in BLE_PROFILES:
        chars = lowered.get(service, {})
        if notify in chars and write in chars:
            return notify, write
    for service, chars in lowered.items():
        if service.startswith(("00001800", "00001801", "0000180a")):
            continue  # standard info services never carry serial data
        notify = next((c for c, p in chars.items() if p & {"notify", "indicate"}), None)
        write = next((c for c, p in chars.items()
                      if p & {"write", "write-without-response"}), None)
        if notify and write:
            return notify, write
    return None


def _import_bleak():
    try:
        import bleak
    except ImportError as exc:
        raise TransportError(
            f"Bluetooth LE needs bleak:  py -m pip install bleak  (import failed: {exc})") from exc
    return bleak


class BleTransport(Transport):
    """Runs bleak's asyncio loop in a background thread."""

    def __init__(self, target, timeout=20):
        bleak = _import_bleak()
        import asyncio
        self._asyncio = asyncio
        self._queue = queue.Queue()
        self._loop = asyncio.new_event_loop()
        self._thread = threading.Thread(target=self._loop.run_forever, daemon=True)
        self._thread.start()
        self._client = None
        try:
            self._run(self._connect(bleak, target, timeout), timeout * 2)
        except TransportError:
            self.close()
            raise
        except Exception as exc:
            self.close()
            raise TransportError(f"Bluetooth LE connection to {target} failed: {exc!r}") from exc
        self.description = "Bluetooth LE adapter"

    def _run(self, coroutine, timeout):
        return self._asyncio.run_coroutine_threadsafe(coroutine, self._loop).result(timeout)

    async def _connect(self, bleak, target, timeout):
        if re.fullmatch(r"([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}", target):
            device = await bleak.BleakScanner.find_device_by_address(target, timeout=timeout)
        else:
            device = await bleak.BleakScanner.find_device_by_filter(
                lambda d, adv: (d.name or adv.local_name or "").lower() == target.lower(),
                timeout=timeout)
        if device is None:
            raise TransportError(f"Bluetooth LE device {target} was not found. "
                                 "Is the ignition on and no phone connected to it?")
        client = bleak.BleakClient(device)
        await client.connect()
        self._client = client
        services = {s.uuid: {c.uuid: set(c.properties) for c in s.characteristics}
                    for s in client.services}
        chosen = pick_ble_characteristics(services)
        if not chosen:
            raise TransportError("Connected, but found no serial-like characteristics.")
        notify, self._write_uuid = chosen
        properties = {uuid.lower(): p for chars in services.values() for uuid, p in chars.items()}
        self._with_response = "write-without-response" not in properties[self._write_uuid]
        await client.start_notify(notify, lambda _, data: self._queue.put(bytes(data)))

    def write(self, data):
        try:
            # 20 bytes is the smallest BLE payload every adapter accepts.
            for i in range(0, len(data), 20):
                self._run(self._client.write_gatt_char(
                    self._write_uuid, data[i:i + 20], response=self._with_response), 5)
        except Exception as exc:
            raise TransportError(f"Bluetooth LE write failed: {exc!r}") from exc

    def read(self, timeout):
        try:
            data = self._queue.get(timeout=max(timeout, 0.01))
        except queue.Empty:
            if self._client is not None and not self._client.is_connected:
                raise TransportError("The Bluetooth LE adapter disconnected.")
            return b""
        while not self._queue.empty():
            data += self._queue.get_nowait()
        return data

    def close(self):
        if self._client is not None:
            try:
                self._run(self._client.disconnect(), 5)
            except Exception:
                pass
            self._client = None
        if self._loop.is_running():
            self._loop.call_soon_threadsafe(self._loop.stop)


def scan_ble(seconds=8):
    """Return [(name, address)] of nearby Bluetooth LE devices."""
    bleak = _import_bleak()
    import asyncio

    async def run():
        return await bleak.BleakScanner.discover(timeout=seconds)

    try:
        devices = asyncio.run(run())
    except Exception as exc:
        raise TransportError(f"Bluetooth LE scan failed: {exc!r}") from exc
    return [(d.name or "", d.address) for d in devices]


# ---------------------------------------------------------------------------
# Windows discovery (registry only, so it needs no extra packages)

def mac_from_hwid(hwid):
    """Extract the remote MAC from a BTHENUM instance ID; None for incoming ports."""
    match = re.search(r"&([0-9A-F]{12})_C[0-9A-F]{8}", hwid.upper())
    if not match or match.group(1) == "0" * 12:
        return None
    raw = match.group(1)
    return ":".join(raw[i:i + 2] for i in range(0, 12, 2))


def _reg_subkeys(winreg, key):
    index = 0
    while True:
        try:
            yield winreg.EnumKey(key, index)
        except OSError:
            return
        index += 1


def paired_bluetooth_devices():
    """{MAC: name} of devices paired in Windows."""
    try:
        import winreg
    except ImportError:
        return {}
    devices = {}
    path = r"SYSTEM\CurrentControlSet\Services\BTHPORT\Parameters\Devices"
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, path) as root:
            for sub in _reg_subkeys(winreg, root):
                mac = ":".join(sub[i:i + 2] for i in range(0, len(sub), 2)).upper()
                name = ""
                try:
                    with winreg.OpenKey(root, sub) as key:
                        raw = winreg.QueryValueEx(key, "Name")[0]
                        name = bytes(raw).split(b"\0")[0].decode("utf-8", "replace")
                except OSError:
                    pass
                devices[mac] = name
    except OSError:
        pass
    return devices


def bluetooth_com_ports():
    """{MAC: 'COMx'} for outgoing Bluetooth serial ports."""
    try:
        import winreg
    except ImportError:
        return {}
    ports = {}
    base = r"SYSTEM\CurrentControlSet\Enum\BTHENUM"
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, base) as root:
            for service in _reg_subkeys(winreg, root):
                if not service.upper().startswith("{00001101-"):  # serial port profile
                    continue
                with winreg.OpenKey(root, service) as service_key:
                    for instance in _reg_subkeys(winreg, service_key):
                        mac = mac_from_hwid(instance)
                        if not mac:
                            continue
                        try:
                            with winreg.OpenKey(service_key,
                                                instance + r"\Device Parameters") as params:
                                ports[mac] = winreg.QueryValueEx(params, "PortName")[0]
                        except OSError:
                            pass
    except OSError:
        pass
    return ports


# ---------------------------------------------------------------------------

def open_transport(spec):
    """Create a transport from an adapter spec string (see module docstring)."""
    kind, _, rest = spec.partition(":")
    kind = kind.lower()
    if kind == "sim":
        from .simulator import SimulatorTransport
        name, _, mode = rest.partition(":")  # sim:audi  or  sim:audi:live (wobbling values)
        try:
            return SimulatorTransport(name or "toyota", jitter=(mode == "live"))
        except ValueError as exc:
            raise TransportError(str(exc)) from exc
    if kind == "wifi":
        host, _, port = rest.partition(":")
        try:
            port = int(port) if port else WIFI_DEFAULT[1]
        except ValueError as exc:
            raise TransportError(f"Bad Wi-Fi port in '{spec}'.") from exc
        return open_wifi(host or WIFI_DEFAULT[0], port)
    if kind == "com" and rest:
        return SerialTransport(rest.upper())
    if kind == "bt" and rest:
        mac, _, channel = rest.partition("/")
        if not re.fullmatch(r"([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}", mac):
            raise TransportError(f"'{mac}' is not a Bluetooth address (AA:BB:CC:DD:EE:FF).")
        if channel and not channel.isdigit():
            raise TransportError(f"Bad Bluetooth channel in '{spec}'.")
        return open_rfcomm(mac, int(channel or 1))
    if kind == "ble" and rest:
        return BleTransport(rest)
    if re.fullmatch(r"(?i)com\d+", spec):
        return SerialTransport(spec.upper())
    raise TransportError(f"Unknown adapter '{spec}'. Use com:COM5, bt:<MAC>, ble:<MAC or name>, "
                         "wifi[:host:port] or sim:<car>.")


def candidate_specs():
    """Adapter specs worth trying, based on what Windows already knows."""
    ports = bluetooth_com_ports()
    specs = []
    for mac, name in paired_bluetooth_devices().items():
        if ADAPTER_NAME_RE.search(name):
            if mac in ports:
                try:
                    import serial  # noqa: F401
                    specs.append((f"com:{ports[mac]}", name))
                except ImportError:
                    pass
            specs.append((f"bt:{mac}", name))
    return specs


def wait_briefly():
    """Give a radio link a moment to settle after connecting."""
    time.sleep(0.5)
