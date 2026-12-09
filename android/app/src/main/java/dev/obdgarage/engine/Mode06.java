package dev.obdgarage.engine;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Mode 06 on-board monitoring test results (CAN format only). */
public final class Mode06 {
    public static final class Result {
        public int mid;
        public String monitor;
        public int tid;
        public double value;
        public double min;
        public double max;
        public String unit;
        public boolean passed;
        public String ecu;
    }

    private static final Map<Integer, String> MID_NAMES = new HashMap<>();
    /** uas -> {factor, offset}; unit in UNITS */
    private static final Map<Integer, double[]> SCALING = new HashMap<>();
    private static final Map<Integer, String> UNITS = new HashMap<>();

    private Mode06() {
    }

    private static void mid(int id, String name) {
        MID_NAMES.put(id, name);
    }

    private static void scale(int uas, double factor, double offset, String unit) {
        SCALING.put(uas, new double[]{factor, offset});
        UNITS.put(uas, unit);
    }

    static {
        mid(0x01, "O2 sensor B1S1");
        mid(0x02, "O2 sensor B1S2");
        mid(0x21, "Catalyst B1");
        mid(0x31, "EGR B1");
        mid(0x35, "Variable valve timing B1");
        mid(0x39, "EVAP (cap off)");
        mid(0x3A, "EVAP (large leak)");
        mid(0x3B, "EVAP (small leak)");
        mid(0x3C, "EVAP (very small leak)");
        mid(0x3D, "EVAP purge flow");
        mid(0x41, "O2 heater B1S1");
        mid(0x42, "O2 heater B1S2");
        mid(0x81, "Fuel system B1");
        mid(0xA1, "Misfire (all cylinders)");
        mid(0xA2, "Misfire cylinder 1");
        mid(0xA3, "Misfire cylinder 2");
        mid(0xA4, "Misfire cylinder 3");
        mid(0xA5, "Misfire cylinder 4");
        scale(0x01, 1, 0, "");
        scale(0x04, 0.001, 0, "");
        scale(0x07, 0.25, 0, "rpm");
        scale(0x0A, 0.000122, 0, "V");
        scale(0x0B, 0.001, 0, "V");
        scale(0x0E, 0.001, 0, "A");
        scale(0x10, 0.001, 0, "s");
        scale(0x16, 0.1, -40, "°C");
        scale(0x17, 0.01, 0, "kPa");
        scale(0x1D, 0.0000305, 0, "lambda");
        scale(0x24, 1, 0, "counts");
        scale(0x2F, 0.01, 0, "%");
        scale(0x81, 1, 0, "");
        scale(0x8D, 0.00390625, 0, "mA");
    }

    private static double sig4(double v) {
        return new BigDecimal(v).round(new MathContext(4)).doubleValue();
    }

    /** Parse a '46 ...' payload made of 9-byte test records. */
    public static List<Result> parse(int[] payload, String ecu) {
        List<Result> results = new ArrayList<>();
        for (int i = 1; i + 8 < payload.length; i += 9) {
            int uas = payload[i + 2];
            int value = payload[i + 3] * 256 + payload[i + 4];
            int low = payload[i + 5] * 256 + payload[i + 6];
            int high = payload[i + 7] * 256 + payload[i + 8];
            if ((uas & 0x80) != 0) {  // signed scaling ids
                value = value > 32767 ? value - 65536 : value;
                low = low > 32767 ? low - 65536 : low;
                high = high > 32767 ? high - 65536 : high;
            }
            double[] s = SCALING.get(uas);
            double factor = s == null ? 1 : s[0];
            double offset = s == null ? 0 : s[1];
            Result r = new Result();
            r.mid = payload[i];
            r.monitor = MID_NAMES.containsKey(r.mid) ? MID_NAMES.get(r.mid)
                    : String.format("Monitor 0x%02X", r.mid);
            r.tid = payload[i + 1];
            r.value = sig4(value * factor + offset);
            r.min = sig4(low * factor + offset);
            r.max = sig4(high * factor + offset);
            r.unit = s == null ? "raw" : UNITS.get(uas);
            r.passed = low <= value && value <= high;
            r.ecu = ecu;
            results.add(r);
        }
        return results;
    }
}
