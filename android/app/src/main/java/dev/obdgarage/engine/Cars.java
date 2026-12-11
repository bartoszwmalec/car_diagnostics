package dev.obdgarage.engine;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Car-specific expectations. These come from general knowledge of each model,
 * NOT from measurements on the owner's cars. The app falls back to other
 * protocols if the expected one does not answer.
 */
public final class Cars {
    public static final class WeakSpot {
        public final String[] codes;
        public final String hint;

        WeakSpot(String hint, String... codes) {
            this.codes = codes;
            this.hint = hint;
        }
    }

    public static final class Car {
        public final String key;
        public final String title;
        public final int[] protocols;
        public final String portLocation;
        public final int idleLow, idleHigh;
        public final boolean maf;               // false = manifold pressure sensor
        public final double airLow, airHigh;
        public final int coolantLow, coolantHigh;
        public final double voltsLow, voltsHigh;
        public final String[] notes;
        public final WeakSpot[] weakSpots;

        Car(String key, String title, int[] protocols, String portLocation, int idleLow, int idleHigh,
            boolean maf, double airLow, double airHigh, int coolantLow, int coolantHigh,
            double voltsLow, double voltsHigh, String[] notes, WeakSpot... weakSpots) {
            this.key = key;
            this.title = title;
            this.protocols = protocols;
            this.portLocation = portLocation;
            this.idleLow = idleLow;
            this.idleHigh = idleHigh;
            this.maf = maf;
            this.airLow = airLow;
            this.airHigh = airHigh;
            this.coolantLow = coolantLow;
            this.coolantHigh = coolantHigh;
            this.voltsLow = voltsLow;
            this.voltsHigh = voltsHigh;
            this.notes = notes;
            this.weakSpots = weakSpots;
        }
    }

    public static final Map<String, Car> ALL = new LinkedHashMap<>();

    private Cars() {
    }

    static {
        ALL.put("audi", new Car("audi", "2003 Audi A4 B6 Avant 1.8T (BEX), FWD",
                new int[]{4, 5, 3, 6},   // the owner's car answers only the 5-baud start (4)
                "Driver side, under the dashboard, below/left of the steering column.",
                700, 980, true, 2.0, 5.0, 80, 105, 13.2, 14.8,
                new String[]{
                        "K-line car: expect a slow connection and a few readings per second.",
                        "VIN is often not reported over generic OBD on 2003 EU cars.",
                        "ABS, airbag and instrument cluster need VCDS or a similar VAG tool."},
                new WeakSpot("1.8T: check for vacuum / boost leaks (PCV hoses, diverter valve, charge pipes and clamps).",
                        "P0171", "P1128", "P1136", "P1297", "P0299"),
                new WeakSpot("1.8T: ignition coil packs and spark plugs are common failures.",
                        "P0300", "P0301", "P0302", "P0303", "P0304", "P0351", "P0352", "P0353", "P0354"),
                new WeakSpot("1.8T: check the cam chain tensioner and cam sensor; also verify timing belt history.",
                        "P0016", "P0011", "P0340"),
                new WeakSpot("1.8T: coolant temperature sensor and thermostat are common failures.",
                        "P0116", "P0125", "P0128"),
                new WeakSpot("Catalyst code: check for exhaust leaks and the oxygen sensors before replacing "
                        + "the converter. With a warm engine, the rear O2 voltage should stay fairly steady; "
                        + "one that swings like the front sensor points to a weak converter.", "P0420")));
        ALL.put("honda", new Car("honda", "2005 Honda Civic 1.6 (D16V1)",
                new int[]{3, 5, 4},
                "Under the dashboard on the driver side; if it is not there, look for a trim cover "
                        + "near the bottom of the centre console.",
                620, 850, false, 20, 42, 78, 102, 12.3, 14.8,
                new String[]{
                        "K-line car (ISO 9141-2): the first connection takes several seconds.",
                        "No mass air flow sensor; the engine uses a manifold pressure sensor.",
                        "Charging voltage near 12.5 V at light load can be normal (load-controlled charging).",
                        "ABS and airbag need Honda HDS."},
                new WeakSpot("VTEC: check oil level and oil condition first, then the VTEC solenoid, "
                        + "its filter screen and pressure switch.", "P1259"),
                new WeakSpot("Electrical load detector in the under-hood fuse box is a known failure.",
                        "P1297", "P1298"),
                new WeakSpot("Clean the throttle body / idle control passages.", "P0505", "P0506", "P0507"),
                new WeakSpot("Check for exhaust leaks and O2 sensors before replacing the catalyst.", "P0420")));
        ALL.put("toyota", new Car("toyota", "2015 Toyota RAV4 2.0 (3ZR-FAE, XA40)",
                new int[]{6, 7},
                "Driver side, under the dashboard, left of the steering column.",
                550, 850, true, 1.2, 4.5, 78, 102, 12.4, 14.9,
                new String[]{
                        "CAN car: fast connection and fast live data.",
                        "The gearbox module answers separately if the car has a CVT.",
                        "Charging voltage varies by design (charge control).",
                        "ABS, airbag and tyre pressure monitoring need Techstream."},
                new WeakSpot("Check oil level / quality and the VVT oil control valve.",
                        "P0010", "P0011", "P0012", "P1349"),
                new WeakSpot("Check the fuel filler cap and EVAP hoses first.", "P0441", "P0455", "P0456"),
                new WeakSpot("Check for intake leaks and a dirty mass air flow sensor.", "P0171")));
        // Any other car: wide limits so that nothing car-specific is claimed.
        ALL.put("other", new Car("other", "Other car (generic OBD-II)",
                new int[]{6, 7, 8, 9, 5, 4, 3},
                "Usually under the dashboard on the driver side.",
                500, 1100, true, 0, 1000, 70, 110, 12.3, 14.9,
                new String[]{"Generic limits only: no car-specific advice."}));
    }
}
