package dev.obdgarage.engine;

import java.util.LinkedHashMap;
import java.util.Map;

/** Mode 01 PID 01: check-engine light and readiness monitors. */
public final class Monitors {
    private static final String[] CONTINUOUS = {"Misfire", "Fuel system", "Components"};
    private static final String[] SPARK = {"Catalyst", "Heated catalyst", "Evaporative system",
            "Secondary air", "A/C refrigerant", "Oxygen sensor", "Oxygen sensor heater", "EGR / VVT"};
    private static final String[] DIESEL = {"NMHC catalyst", "NOx / SCR", null, "Boost pressure", null,
            "Exhaust gas sensor", "PM filter", "EGR / VVT"};

    public static final class Status {
        public boolean mil;
        public int dtcCount;
        public boolean compressionIgnition;
        /** monitor name -> true when complete */
        public final Map<String, Boolean> monitors = new LinkedHashMap<>();
    }

    private Monitors() {
    }

    public static Status decode(int[] data, int offset) {
        int a = data[offset];
        int b = data[offset + 1];
        int c = data[offset + 2];
        int d = data[offset + 3];
        Status status = new Status();
        status.mil = (a & 0x80) != 0;
        status.dtcCount = a & 0x7F;
        status.compressionIgnition = (b & 0x08) != 0;
        for (int bit = 0; bit < CONTINUOUS.length; bit++) {
            if ((b & (1 << bit)) != 0) {
                status.monitors.put(CONTINUOUS[bit], (b & (1 << (bit + 4))) == 0);
            }
        }
        String[] names = status.compressionIgnition ? DIESEL : SPARK;
        for (int bit = 0; bit < 8; bit++) {
            if (names[bit] != null && (c & (1 << bit)) != 0) {
                status.monitors.put(names[bit], (d & (1 << bit)) == 0);
            }
        }
        return status;
    }
}
