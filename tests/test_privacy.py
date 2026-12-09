"""The app's privacy promise, enforced: it can only talk to your own adapter."""

import ast
import unittest
from pathlib import Path

PACKAGE = Path(__file__).resolve().parent.parent / "obd_garage"

# Anything that could reach the wider internet, or tracks/advertises.
FORBIDDEN_MODULES = {
    "urllib", "urllib3", "http", "requests", "httpx", "aiohttp", "ssl", "ftplib",
    "smtplib", "telnetlib", "xmlrpc", "webbrowser", "websockets", "websocket",
    "firebase_admin", "sentry_sdk", "analytics", "mixpanel", "google",
}
# Raw sockets are only allowed where the adapter connection is made.
SOCKET_ALLOWED_IN = {"transport.py"}


def imports(path):
    tree = ast.parse(path.read_text(encoding="utf-8"))
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            yield from (alias.name.split(".")[0] for alias in node.names)
        elif isinstance(node, ast.ImportFrom) and node.module and node.level == 0:
            yield node.module.split(".")[0]


class Privacy(unittest.TestCase):
    def test_no_internet_or_tracking_modules(self):
        for path in PACKAGE.glob("*.py"):
            bad = FORBIDDEN_MODULES & set(imports(path))
            self.assertFalse(bad, f"{path.name} imports {sorted(bad)}")

    def test_sockets_only_in_the_transport_layer(self):
        for path in PACKAGE.glob("*.py"):
            if path.name not in SOCKET_ALLOWED_IN:
                self.assertNotIn("socket", set(imports(path)), path.name)

    def test_only_local_or_adapter_addresses_are_hard_coded(self):
        source = (PACKAGE / "transport.py").read_text(encoding="utf-8")
        self.assertIn('WIFI_DEFAULT = ("192.168.0.10", 35000)', source)
        for path in PACKAGE.glob("*.py"):
            self.assertNotIn("http://", path.read_text(encoding="utf-8"), path.name)
            self.assertNotIn("https://", path.read_text(encoding="utf-8"), path.name)

    def test_optional_dependencies_are_the_two_expected_local_ones(self):
        allowed = {"serial", "bleak"}
        stdlib_free = set()
        for path in PACKAGE.glob("*.py"):
            stdlib_free |= {m for m in imports(path)
                            if m not in __import__("sys").stdlib_module_names
                            and m != "obd_garage"}
        self.assertLessEqual(stdlib_free, allowed, stdlib_free)


if __name__ == "__main__":
    unittest.main()
