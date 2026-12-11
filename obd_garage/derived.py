"""Dashboard values taken out of a sensor reading or calculated, and the trip totals."""

from . import pids

LAMBDA, O2_REAR, FUEL_LH, FUEL_L100 = "lambda", "o2_rear", "fuel_lh", "fuel_l100"
CALCULATED = (FUEL_LH, FUEL_L100)
_AIR_PER_FUEL = 14.7        # petrol, by mass, at lambda 1
_GRAMS_PER_LITRE = 745
_TITLES = {LAMBDA: ("Mixture (lambda, wideband)", ""), O2_REAR: ("Rear O2 sensor", "V"),
           FUEL_LH: ("Fuel use (estimate)", "L/h"),
           FUEL_L100: ("Consumption (estimate)", "L/100 km"),
           "battery": ("Battery (adapter)", "V")}


def title_unit(key):
    if key in _TITLES:
        return _TITLES[key]
    return pids.BY_KEY[key].name, pids.BY_KEY[key].unit


def source_pid(key, supported):
    """The PID to request for a dashboard key, or None for calculated ones."""
    if key == LAMBDA:
        return 0x34 if 0x34 in supported else 0x24
    if key == O2_REAR:
        return 0x15  # bank 1 sensor 2: behind the catalytic converter
    pid = pids.BY_KEY.get(key)
    return pid.code if pid else None


def convert(key, raw):
    """The number to show; sensor PIDs decode to text whose first number is wanted."""
    if isinstance(raw, (int, float)):
        return raw
    text = str(raw)
    if key == LAMBDA and text.startswith("lambda "):
        return float(text[7:text.index(",")])
    if key == O2_REAR and " " in text:
        return float(text.split()[0])
    return None


def litres_per_hour(maf, lam=None):
    """Estimated from the air the engine takes in; overestimates when fuel is cut."""
    mixture = lam if lam is not None and 0.5 <= lam <= 2.0 else 1.0
    return round(maf / (_AIR_PER_FUEL * mixture) / _GRAMS_PER_LITRE * 3600, 2)


class Trip:
    """Totals for the time the app was actually reading the car; gaps are left out."""

    MAX_GAP = 10.0

    def __init__(self):
        self.last = None
        self.seconds = self.km = self.litres = self.fuel_km = 0.0
        self.max_speed = self.max_rpm = 0
        self.max_coolant = None

    def add(self, now, latest):
        gap = 0 if self.last is None else now - self.last
        self.last = now
        dt = 0 if gap > self.MAX_GAP else gap
        speed = latest.get("speed", 0)
        self.seconds += dt
        self.km += speed * dt / 3600
        if FUEL_LH in latest:
            self.litres += latest[FUEL_LH] * dt / 3600
            self.fuel_km += speed * dt / 3600
        self.max_speed = max(self.max_speed, speed)
        self.max_rpm = max(self.max_rpm, latest.get("rpm", 0))
        if "coolant" in latest:
            self.max_coolant = max(latest["coolant"], self.max_coolant or latest["coolant"])

    def summary(self):
        minutes, seconds = divmod(round(self.seconds), 60)
        text = (f"Measured {minutes}:{seconds:02d} | {self.km:.1f} km | "
                f"max {self.max_speed:.0f} km/h, {self.max_rpm:.0f} rpm")
        if self.max_coolant is not None:
            text += f", {self.max_coolant:.0f} °C"
        if self.litres > 0:
            text += f" | about {self.litres:.2f} L"
            if self.fuel_km >= 0.5:
                text += f" ({self.litres / self.fuel_km * 100:.1f} L/100 km)"
        return text
