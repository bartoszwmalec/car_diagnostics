"""Car-specific knowledge.

These are expectations from general knowledge of each model, NOT values
verified on the owner's cars. The app falls back to other protocols if the
expected one does not answer.
"""

from dataclasses import dataclass


@dataclass(frozen=True)
class Car:
    key: str
    title: str
    protocols: tuple          # ELM327 protocol numbers, most likely first
    port_location: str
    idle_rpm: tuple
    air_sensor: str           # "maf" or "map"
    air_at_idle: tuple        # g/s for MAF, kPa for MAP
    coolant_warm: tuple
    running_volts: tuple
    notes: tuple
    weak_spots: tuple         # (codes, hint)


CARS = {
    "audi": Car(
        key="audi",
        title="2003 Audi A4 B6 Avant 1.8T (BEX), FWD",
        protocols=(4, 5, 3, 6),  # the owner's car answers only the 5-baud start (4)
        port_location="Driver side, under the dashboard, below/left of the steering column.",
        idle_rpm=(700, 980),
        air_sensor="maf",
        air_at_idle=(2.0, 5.0),
        coolant_warm=(80, 105),
        running_volts=(13.2, 14.8),
        notes=(
            "K-line car: expect a slow connection and a few readings per second.",
            "VIN is often not reported over generic OBD on 2003 EU cars.",
            "ABS, airbag and instrument cluster need VCDS or a similar VAG tool.",
        ),
        weak_spots=(
            (("P0171", "P1128", "P1136", "P1297", "P0299"),
             "1.8T: check for vacuum / boost leaks (PCV hoses, diverter valve, "
             "charge pipes and clamps)."),
            (("P0300", "P0301", "P0302", "P0303", "P0304",
              "P0351", "P0352", "P0353", "P0354"),
             "1.8T: ignition coil packs and spark plugs are common failures."),
            (("P0016", "P0011", "P0340"),
             "1.8T: check the cam chain tensioner and cam sensor; also verify timing belt history."),
            (("P0116", "P0125", "P0128"),
             "1.8T: coolant temperature sensor and thermostat are common failures."),
            (("P0420",),
             "Catalyst code: check for exhaust leaks and the oxygen sensors before replacing "
             "the converter. With a warm engine, the rear O2 voltage should stay fairly "
             "steady; one that swings like the front sensor points to a weak converter."),
        ),
    ),
    "honda": Car(
        key="honda",
        title="2005 Honda Civic 1.6 (D16V1)",
        protocols=(3, 5, 4),
        port_location=("Under the dashboard on the driver side; if it is not there, look for a "
                       "trim cover near the bottom of the centre console."),
        idle_rpm=(620, 850),
        air_sensor="map",
        air_at_idle=(20, 42),
        coolant_warm=(78, 102),
        running_volts=(12.3, 14.8),
        notes=(
            "K-line car (ISO 9141-2): the first connection takes several seconds.",
            "No mass air flow sensor; the engine uses a manifold pressure sensor.",
            "Charging voltage near 12.5 V at light load can be normal (load-controlled charging).",
            "ABS and airbag need Honda HDS.",
        ),
        weak_spots=(
            (("P1259",),
             "VTEC: check oil level and oil condition first, then the VTEC solenoid, "
             "its filter screen and pressure switch."),
            (("P1297", "P1298"),
             "Electrical load detector in the under-hood fuse box is a known failure."),
            (("P0505", "P0506", "P0507"), "Clean the throttle body / idle control passages."),
            (("P0420",), "Check for exhaust leaks and O2 sensors before replacing the catalyst."),
        ),
    ),
    "toyota": Car(
        key="toyota",
        title="2015 Toyota RAV4 2.0 (3ZR-FAE, XA40)",
        protocols=(6, 7),
        port_location="Driver side, under the dashboard, left of the steering column.",
        idle_rpm=(550, 850),
        air_sensor="maf",
        air_at_idle=(1.2, 4.5),
        coolant_warm=(78, 102),
        running_volts=(12.4, 14.9),
        notes=(
            "CAN car: fast connection and fast live data.",
            "The gearbox module answers separately if the car has a CVT.",
            "Charging voltage varies by design (charge control).",
            "ABS, airbag and tyre pressure monitoring need Techstream.",
        ),
        weak_spots=(
            (("P0010", "P0011", "P0012", "P1349"),
             "Check oil level / quality and the VVT oil control valve."),
            (("P0441", "P0455", "P0456"), "Check the fuel filler cap and EVAP hoses first."),
            (("P0171",), "Check for intake leaks and a dirty mass air flow sensor."),
        ),
    ),
    # Any other car: wide limits so that nothing car-specific is claimed.
    "other": Car(
        key="other",
        title="Other car (generic OBD-II)",
        protocols=(6, 7, 8, 9, 5, 4, 3),
        port_location="Usually under the dashboard on the driver side.",
        idle_rpm=(500, 1100),
        air_sensor="maf",
        air_at_idle=(0, 1000),
        coolant_warm=(70, 110),
        running_volts=(12.3, 14.9),
        notes=("Generic limits only: no car-specific advice.",),
        weak_spots=(),
    ),
}

PROFILES = ("audi", "honda", "toyota")  # the cars with their own data
