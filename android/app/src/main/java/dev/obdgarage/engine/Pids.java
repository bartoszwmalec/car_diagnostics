package dev.obdgarage.engine;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** SAE J1979 mode 01/02 parameter definitions. Decoded values are Double or String. */
public final class Pids {
    public interface Decoder {
        Object decode(int[] d);
    }

    public static final class Pid {
        public final int code;
        public final String key;
        public final String name;
        public final String unit;
        public final int size;
        final Decoder decoder;

        Pid(int code, String key, String name, String unit, int size, Decoder decoder) {
            this.code = code;
            this.key = key;
            this.name = name;
            this.unit = unit;
            this.size = size;
            this.decoder = decoder;
        }
    }

    public static final int[] SUPPORT_PIDS = {0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0};
    public static final Map<Integer, Pid> PIDS = new LinkedHashMap<>();
    public static final Map<String, Pid> BY_KEY = new LinkedHashMap<>();

    private static final Map<Integer, String> FUEL_SYSTEM = new LinkedHashMap<>();
    private static final Map<Integer, String> OBD_STANDARD = new LinkedHashMap<>();
    private static final Map<Integer, String> FUEL_TYPE = new LinkedHashMap<>();

    private Pids() {
    }

    private static double u16(int[] d) {
        return d[0] * 256 + d[1];
    }

    private static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }

    private static double percent(int[] d) {
        return round(d[0] * 100.0 / 255, 1);
    }

    private static double trim(int d) {
        return round((d - 128) * 100.0 / 128, 1);
    }

    private static String hex(int[] d) {
        return String.format(Locale.ROOT, "0x%02X", d[0]);
    }

    private static void add(int code, String key, String name, String unit, int size, Decoder decoder) {
        Pid pid = new Pid(code, key, name, unit, size, decoder);
        PIDS.put(code, pid);
        BY_KEY.put(key, pid);
    }

    static {
        FUEL_SYSTEM.put(0, "not present");
        FUEL_SYSTEM.put(1, "open loop (cold)");
        FUEL_SYSTEM.put(2, "closed loop");
        FUEL_SYSTEM.put(4, "open loop (load / fuel cut)");
        FUEL_SYSTEM.put(8, "open loop (FAULT)");
        FUEL_SYSTEM.put(16, "closed loop (sensor FAULT)");
        OBD_STANDARD.put(1, "OBD-II (CARB)");
        OBD_STANDARD.put(2, "OBD (EPA)");
        OBD_STANDARD.put(3, "OBD and OBD-II");
        OBD_STANDARD.put(6, "EOBD");
        OBD_STANDARD.put(7, "EOBD and OBD-II");
        OBD_STANDARD.put(9, "EOBD, OBD and OBD-II");
        OBD_STANDARD.put(10, "JOBD");
        FUEL_TYPE.put(1, "petrol");
        FUEL_TYPE.put(2, "methanol");
        FUEL_TYPE.put(3, "ethanol");
        FUEL_TYPE.put(4, "diesel");
        FUEL_TYPE.put(5, "LPG");
        FUEL_TYPE.put(6, "CNG");
        FUEL_TYPE.put(9, "bi-fuel on petrol");
        FUEL_TYPE.put(12, "bi-fuel on LPG");

        add(0x03, "fuel_system", "Fuel system status", "", 2,
                d -> FUEL_SYSTEM.containsKey(d[0]) ? FUEL_SYSTEM.get(d[0]) : hex(d));
        add(0x04, "load", "Calculated engine load", "%", 1, Pids::percent);
        add(0x05, "coolant", "Coolant temperature", "°C", 1, d -> d[0] - 40.0);
        add(0x06, "stft1", "Short-term fuel trim B1", "%", 1, d -> trim(d[0]));
        add(0x07, "ltft1", "Long-term fuel trim B1", "%", 1, d -> trim(d[0]));
        add(0x08, "stft2", "Short-term fuel trim B2", "%", 1, d -> trim(d[0]));
        add(0x09, "ltft2", "Long-term fuel trim B2", "%", 1, d -> trim(d[0]));
        add(0x0A, "fuel_pressure", "Fuel pressure", "kPa", 1, d -> d[0] * 3.0);
        add(0x0B, "map", "Intake manifold pressure", "kPa", 1, d -> (double) d[0]);
        add(0x0C, "rpm", "Engine speed", "rpm", 2, d -> (double) Math.round(u16(d) / 4.0));
        add(0x0D, "speed", "Vehicle speed", "km/h", 1, d -> (double) d[0]);
        add(0x0E, "timing", "Ignition timing advance", "°", 1, d -> d[0] / 2.0 - 64);
        add(0x0F, "iat", "Intake air temperature", "°C", 1, d -> d[0] - 40.0);
        add(0x10, "maf", "Mass air flow", "g/s", 2, d -> round(u16(d) / 100, 2));
        add(0x11, "throttle", "Throttle position", "%", 1, Pids::percent);
        add(0x12, "sec_air", "Secondary air status", "", 1, Pids::hex);
        add(0x13, "o2_present", "O2 sensors present (bitmap)", "", 1, Pids::hex);
        for (int i = 0; i < 8; i++) {
            add(0x14 + i, "o2_nb_" + (i + 1), "O2 sensor " + (i + 1) + " (voltage)", "", 2,
                    d -> String.format(Locale.ROOT, "%.3f V%s", d[0] * 0.005,
                            d[1] == 0xFF ? "" : String.format(Locale.ROOT, ", trim %+.1f %%", trim(d[1]))));
        }
        add(0x1C, "obd_standard", "OBD standard", "", 1,
                d -> OBD_STANDARD.containsKey(d[0]) ? OBD_STANDARD.get(d[0]) : "code " + d[0]);
        add(0x1D, "o2_present_4b", "O2 sensors present (4 banks)", "", 1, Pids::hex);
        add(0x1F, "run_time", "Time since engine start", "s", 2, Pids::u16);
        add(0x21, "mil_distance", "Distance with check-engine light on", "km", 2, Pids::u16);
        add(0x22, "rail_pressure_rel", "Fuel rail pressure (relative)", "kPa", 2, d -> round(u16(d) * 0.079, 1));
        add(0x23, "rail_pressure", "Fuel rail gauge pressure", "kPa", 2, d -> u16(d) * 10);
        for (int i = 0; i < 8; i++) {
            add(0x24 + i, "o2_wv_" + (i + 1), "Wideband O2 " + (i + 1) + " (voltage)", "", 4,
                    d -> String.format(Locale.ROOT, "lambda %.3f, %.3f V", u16(d) * 2 / 65536.0,
                            (d[2] * 256 + d[3]) * 8 / 65536.0));
        }
        add(0x2C, "egr_cmd", "Commanded EGR", "%", 1, Pids::percent);
        add(0x2D, "egr_error", "EGR error", "%", 1, d -> trim(d[0]));
        add(0x2E, "evap_purge", "Commanded EVAP purge", "%", 1, Pids::percent);
        add(0x2F, "fuel_level", "Fuel tank level", "%", 1, Pids::percent);
        add(0x30, "warmups", "Warm-ups since codes cleared", "", 1, d -> (double) d[0]);
        add(0x31, "clear_distance", "Distance since codes cleared", "km", 2, Pids::u16);
        add(0x32, "evap_pressure", "EVAP vapour pressure", "Pa", 2,
                d -> (d[0] >= 0x80 ? u16(d) - 65536 : u16(d)) / 4.0);
        add(0x33, "baro", "Barometric pressure", "kPa", 1, d -> (double) d[0]);
        for (int i = 0; i < 4; i++) {
            add(0x3C + i, "cat_temp_" + (i + 1), "Catalyst temperature " + (i + 1), "°C", 2,
                    d -> round(u16(d) / 10 - 40, 1));
        }
        add(0x42, "module_voltage", "Control module voltage", "V", 2, d -> round(u16(d) / 1000, 2));
        add(0x43, "abs_load", "Absolute load", "%", 2, d -> round(u16(d) * 100 / 255, 1));
        add(0x44, "lambda_cmd", "Commanded lambda", "", 2, d -> round(u16(d) * 2 / 65536.0, 3));
        add(0x45, "throttle_rel", "Relative throttle position", "%", 1, Pids::percent);
        add(0x46, "ambient", "Ambient air temperature", "°C", 1, d -> d[0] - 40.0);
        add(0x47, "throttle_b", "Absolute throttle position B", "%", 1, Pids::percent);
        add(0x49, "pedal_d", "Accelerator pedal position D", "%", 1, Pids::percent);
        add(0x4A, "pedal_e", "Accelerator pedal position E", "%", 1, Pids::percent);
        add(0x4C, "throttle_cmd", "Commanded throttle actuator", "%", 1, Pids::percent);
        add(0x4D, "mil_time", "Engine run time with light on", "min", 2, Pids::u16);
        add(0x4E, "clear_time", "Time since codes cleared", "min", 2, Pids::u16);
        add(0x51, "fuel_type", "Fuel type", "", 1,
                d -> FUEL_TYPE.containsKey(d[0]) ? FUEL_TYPE.get(d[0]) : "code " + d[0]);
        add(0x52, "ethanol", "Ethanol fuel percentage", "%", 1, Pids::percent);
        add(0x5C, "oil_temp", "Engine oil temperature", "°C", 1, d -> d[0] - 40.0);
        add(0x5E, "fuel_rate", "Engine fuel rate", "L/h", 2, d -> round(u16(d) / 20, 2));
        for (int i = 0; i < 8; i++) {   // wideband sensors that report current (used by Toyota A/F sensors)
            add(0x34 + i, "o2_wc_" + (i + 1), "Wideband O2 " + (i + 1) + " (current)", "", 4,
                    d -> String.format(Locale.ROOT, "lambda %.3f, %.2f mA", u16(d) * 2 / 65536.0,
                            (d[2] * 256 + d[3]) / 256.0 - 128));
        }
        add(0x41, "this_cycle", "Monitors still open this drive cycle", "", 4, d -> {
            List<String> open = new ArrayList<>();
            for (Map.Entry<String, Boolean> e : Monitors.decode(d, 0).monitors.entrySet()) {
                if (!e.getValue()) {
                    open.add(e.getKey());
                }
            }
            return open.isEmpty() ? "none" : String.join(", ", open);
        });
        add(0x48, "throttle_c", "Absolute throttle position C", "%", 1, Pids::percent);
        add(0x4B, "pedal_f", "Accelerator pedal position F", "%", 1, Pids::percent);
        add(0x55, "stft_o2_b1", "Short-term secondary O2 trim B1", "%", 1, d -> trim(d[0]));
        add(0x56, "ltft_o2_b1", "Long-term secondary O2 trim B1", "%", 1, d -> trim(d[0]));
        add(0x57, "stft_o2_b2", "Short-term secondary O2 trim B2", "%", 1, d -> trim(d[0]));
        add(0x58, "ltft_o2_b2", "Long-term secondary O2 trim B2", "%", 1, d -> trim(d[0]));
        add(0x59, "rail_pressure_abs", "Fuel rail absolute pressure", "kPa", 2, d -> u16(d) * 10);
        add(0x5A, "pedal_rel", "Relative accelerator pedal position", "%", 1, Pids::percent);
        add(0x5D, "injection_timing", "Fuel injection timing", "°", 2, d -> round(u16(d) / 128 - 210, 2));
        add(0x61, "torque_demand", "Driver demanded torque", "%", 1, d -> d[0] - 125.0);
        add(0x62, "torque_actual", "Actual engine torque", "%", 1, d -> d[0] - 125.0);
        add(0x63, "torque_reference", "Engine reference torque", "Nm", 2, Pids::u16);
        add(0x66, "maf_sensor", "Mass air flow sensor A", "g/s", 3,
                d -> round((d[1] * 256 + d[2]) / 32.0, 2));
        add(0x67, "coolant_sensor", "Coolant temperature sensor 1", "°C", 2, d -> d[1] - 40.0);
        add(0x68, "iat_sensor", "Intake air temperature sensor 1", "°C", 2, d -> d[1] - 40.0);
    }

    /** PIDs flagged in a 4-byte "supported PIDs" reply starting at data[offset]. */
    public static Set<Integer> parseSupportBitmap(int base, int[] data, int offset) {
        Set<Integer> found = new TreeSet<>();
        if (data.length < offset + 4) {
            return found;
        }
        long value = 0;
        for (int i = 0; i < 4; i++) {
            value = (value << 8) | data[offset + i];
        }
        for (int i = 0; i < 32; i++) {
            if ((value & (1L << (31 - i))) != 0) {
                found.add(base + 1 + i);
            }
        }
        return found;
    }

    /** Decode one PID from its data bytes; null for unknown PIDs or short data. */
    public static Object decode(int code, int[] data) {
        Pid pid = PIDS.get(code);
        if (pid == null || data.length < pid.size) {
            return null;
        }
        return pid.decoder.decode(data);
    }

    /** Short text for a decoded value: 840 instead of 840.0. */
    public static String format(Object value) {
        if (value instanceof Double) {
            double v = (Double) value;
            if (Double.isNaN(v) || Double.isInfinite(v)) {
                return "--";
            }
            return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
        }
        return String.valueOf(value);
    }
}
