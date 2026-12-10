package dev.obdgarage.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Test results that non-CAN (K-line) cars keep about their own sensors: mode 05 (oxygen
 * sensors) and the pre-CAN layout of mode 06. Written from the J1979 description; not yet
 * confirmed against a real car, and cars may simply not answer.
 */
public final class OnBoardTests {
    public static final class Value {
        public final String test;
        public final String value;
        public final String limits;
        /** null when the result cannot be judged */
        public final Boolean passed;

        Value(String test, String value, String limits, Boolean passed) {
            this.test = test;
            this.value = value;
            this.limits = limits;
            this.passed = passed;
        }
    }

    private static final String[] O2_TESTS = {null,
            "rich-to-lean threshold", "lean-to-rich threshold", "low voltage for switch time",
            "high voltage for switch time", "rich-to-lean switch time", "lean-to-rich switch time",
            "minimum voltage", "maximum voltage", "time between transitions"};

    private OnBoardTests() {
    }

    private static String o2Name(int sensor) {
        for (int bit = 0; bit < 8; bit++) {
            if (sensor == 1 << bit) {
                return "Bank " + (bit / 4 + 1) + " sensor " + (bit % 4 + 1);
            }
        }
        return "Sensor " + sensor;
    }

    private static String scaled(int tid, int raw) {
        if (tid == 5 || tid == 6) {
            return String.format(Locale.ROOT, "%.3f s", raw * 0.004);
        }
        if (tid == 9) {
            return String.format(Locale.ROOT, "%.2f s", raw * 0.04);
        }
        return String.format(Locale.ROOT, "%.3f V", raw * 0.005);
    }

    /** Mode 05 results for every oxygen sensor the car says it has. */
    public static List<Value> o2Tests(Elm327 elm) throws ElmException, TransportException {
        Set<Integer> sensors = new TreeSet<>();
        for (Elm327.Message m : elm.request("0113")) {
            if (m.data.length >= 3) {
                for (int bit = 0; bit < 8; bit++) {
                    if ((m.data[2] & (1 << bit)) != 0) {
                        sensors.add(1 << bit);
                    }
                }
            }
        }
        List<Value> results = new ArrayList<>();
        for (int sensor : sensors) {
            Set<Integer> tests = new TreeSet<>();
            for (Elm327.Message m : elm.request(String.format(Locale.ROOT, "0500%02X", sensor))) {
                tests.addAll(Pids.parseSupportBitmap(0, m.data, 3));
            }
            for (int tid : tests) {
                if (tid < 1 || tid >= O2_TESTS.length) {
                    continue;
                }
                for (Elm327.Message m : elm.request(String.format(Locale.ROOT, "05%02X%02X", tid, sensor))) {
                    if (m.data.length < 4) {
                        continue;
                    }
                    String limits = "";
                    Boolean passed = null;
                    if (m.data.length >= 6 && (m.data[4] != 0 || m.data[5] != 0)) {
                        limits = "limits " + scaled(tid, m.data[4]) + " to " + scaled(tid, m.data[5]);
                        passed = m.data[3] >= m.data[4] && m.data[3] <= m.data[5];
                    }
                    results.add(new Value(o2Name(sensor) + ", " + O2_TESTS[tid], scaled(tid, m.data[3]),
                            limits, passed));
                }
            }
        }
        return results;
    }

    /** Mode 06 in its pre-CAN layout: raw numbers whose meaning depends on the maker. */
    public static List<Value> legacyMode06(Elm327 elm) throws ElmException, TransportException {
        Set<Integer> tests = new TreeSet<>();
        for (int base = 0x00; base < 0x100; base += 0x20) {
            boolean more = false;
            for (Elm327.Message m : elm.request(String.format(Locale.ROOT, "06%02X", base))) {
                Set<Integer> found = Pids.parseSupportBitmap(base, m.data, 3);
                tests.addAll(found);
                more = more || found.contains(base + 0x20);
            }
            if (!more) {
                break;
            }
        }
        List<Value> results = new ArrayList<>();
        for (int tid : tests) {
            if (tid % 0x20 == 0) {
                continue;
            }
            for (Elm327.Message m : elm.request(String.format(Locale.ROOT, "06%02X", tid))) {
                if (m.data.length >= 7) {
                    int value = m.data[3] * 256 + m.data[4];
                    int limit = m.data[5] * 256 + m.data[6];
                    results.add(new Value(String.format(Locale.ROOT, "Test 0x%02X component 0x%02X",
                            tid, m.data[2] & 0x7F), String.valueOf(value),
                            ((m.data[2] & 0x80) != 0 ? "minimum " : "maximum ") + limit, null));
                }
            }
        }
        return results;
    }
}
