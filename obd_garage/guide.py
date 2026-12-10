"""Built-in help: connecting the Vgate iCar2 and per-car sheets."""

from .cars import CARS
from .elm327 import PROTOCOL_NAMES

CONNECT = """\
CONNECTING THE VGATE iCar2 TO A WINDOWS PC
==========================================

The iCar2 exists with three radios. The box or listing says which; if not, the
steps below find out. (The device names and PIN come from seller pages and may
differ on your unit.)

Always first:
  1. Ignition OFF. Plug the adapter into the car's OBD port.
  2. Ignition ON (position II). A light on the adapter should come on.
  3. Make sure no phone is connected to the adapter - it takes one client only.

A) Bluetooth 3.0 version ("Android / PC", often named Android-Vlink)
  - Windows Settings > Devices > Bluetooth & other devices > Add device.
    PIN 1234 (try 0000 if refused).
  - Run:  obd discover
  - Use the shown bt:<MAC> (nothing to install) or com:COMx (needs pyserial).
    If you pick a COM port yourself, use the OUTGOING one.

B) Bluetooth 4.0 / BLE version ("iOS", often named IOS-Vlink)
  - Do NOT pair it in Windows.
  - Run:  py -m pip install bleak
  - Run:  obd discover --ble
  - Use the shown ble:<MAC>.

C) Wi-Fi version
  - Connect the PC to the adapter's Wi-Fi network (the PC loses internet).
  - Use adapter:  wifi   (that is 192.168.0.10 port 35000)

Then test it and save it as the default:
  obd adapter --adapter <spec> --save
  obd check --car toyota

Start with the Toyota: CAN is the easiest. If the Toyota works but BOTH the
Audi and the Honda fail with "BUS INIT: ERROR", the adapter's K-line support is
the likely problem, not the cars.

Care:
  - The adapter sleeps after about 30 minutes without traffic. If it stops
    answering, unplug it for 10 seconds.
  - Unplug it when you finish: it draws power from the car battery.
  - Never operate the laptop while driving; have a passenger do it.
"""


def car_sheet(key):
    car = CARS[key]
    if key == "other":
        return (f"{car.title}\n{'=' * len(car.title)}\n\n"
                f"OBD port: {car.port_location}\n"
                "Any OBD-II car. Only wide, generic limits are applied and no car-specific\n"
                "advice is given. Use 'identify' to read what the car says about itself.\n")
    unit = "g/s" if car.air_sensor == "maf" else "kPa"
    protocols = "\n".join(f"  - {PROTOCOL_NAMES[n]}" for n in car.protocols)
    notes = "\n".join(f"  - {n}" for n in car.notes)
    weak = "\n".join(f"  - {', '.join(codes)}\n      {hint}" for codes, hint in car.weak_spots)
    return (
        f"{car.title}\n{'=' * len(car.title)}\n\n"
        "Expected values (general knowledge, not verified on your car)\n"
        f"OBD port: {car.port_location}\n\n"
        f"Protocols, in the order tried:\n{protocols}\n\n"
        "Warm idle:\n"
        f"  - Engine speed {car.idle_rpm[0]}-{car.idle_rpm[1]} rpm\n"
        f"  - {car.air_sensor.upper()} {car.air_at_idle[0]}-{car.air_at_idle[1]} {unit}\n"
        f"  - Coolant {car.coolant_warm[0]}-{car.coolant_warm[1]} °C\n"
        f"  - Charging {car.running_volts[0]}-{car.running_volts[1]} V\n"
        "  - Total fuel trim within ±10 %\n\n"
        f"Notes:\n{notes}\n  - If the car runs on LPG, scan once on petrol and once on LPG.\n\n"
        f"Common trouble spots:\n{weak}\n"
    )


def show(topic):
    return CONNECT if topic == "connect" else car_sheet(topic)
