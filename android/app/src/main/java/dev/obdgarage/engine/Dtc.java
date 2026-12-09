package dev.obdgarage.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Diagnostic trouble code decoding and descriptions. */
public final class Dtc {
    private static final Map<String, String> GENERIC = new HashMap<>();
    private static final Map<String, Map<String, String>> MAKE = new HashMap<>();

    private Dtc() {
    }

    private static void g(String code, String text) {
        GENERIC.put(code, text);
    }

    private static void make(String make, String code, String text) {
        MAKE.computeIfAbsent(make, k -> new HashMap<>()).put(code, text);
    }

    static {
        g("P0010", "Intake camshaft position actuator circuit (bank 1)");
        g("P0011", "Intake camshaft timing over-advanced (bank 1)");
        g("P0012", "Intake camshaft timing over-retarded (bank 1)");
        g("P0014", "Exhaust camshaft timing over-advanced (bank 1)");
        g("P0016", "Crankshaft / camshaft position correlation (bank 1 intake)");
        g("P0030", "O2 sensor heater control circuit (B1S1)");
        g("P0036", "O2 sensor heater control circuit (B1S2)");
        g("P0101", "Mass air flow sensor range / performance");
        g("P0102", "Mass air flow sensor circuit low");
        g("P0103", "Mass air flow sensor circuit high");
        g("P0105", "Manifold pressure sensor circuit");
        g("P0106", "Manifold pressure sensor range / performance");
        g("P0107", "Manifold pressure sensor circuit low");
        g("P0108", "Manifold pressure sensor circuit high");
        g("P0112", "Intake air temperature sensor circuit low");
        g("P0113", "Intake air temperature sensor circuit high");
        g("P0116", "Coolant temperature sensor range / performance");
        g("P0117", "Coolant temperature sensor circuit low");
        g("P0118", "Coolant temperature sensor circuit high");
        g("P0121", "Throttle position sensor range / performance");
        g("P0122", "Throttle position sensor circuit low");
        g("P0123", "Throttle position sensor circuit high");
        g("P0125", "Coolant too cold for closed-loop fuel control");
        g("P0128", "Coolant below thermostat regulating temperature");
        g("P0130", "O2 sensor circuit (B1S1)");
        g("P0131", "O2 sensor circuit low voltage (B1S1)");
        g("P0132", "O2 sensor circuit high voltage (B1S1)");
        g("P0133", "O2 sensor slow response (B1S1)");
        g("P0134", "O2 sensor no activity (B1S1)");
        g("P0135", "O2 sensor heater circuit (B1S1)");
        g("P0136", "O2 sensor circuit (B1S2)");
        g("P0141", "O2 sensor heater circuit (B1S2)");
        g("P0171", "System too lean (bank 1)");
        g("P0172", "System too rich (bank 1)");
        g("P0201", "Injector circuit, cylinder 1");
        g("P0202", "Injector circuit, cylinder 2");
        g("P0203", "Injector circuit, cylinder 3");
        g("P0204", "Injector circuit, cylinder 4");
        g("P0234", "Turbocharger overboost");
        g("P0299", "Turbocharger underboost");
        g("P0300", "Random / multiple cylinder misfire");
        g("P0301", "Cylinder 1 misfire");
        g("P0302", "Cylinder 2 misfire");
        g("P0303", "Cylinder 3 misfire");
        g("P0304", "Cylinder 4 misfire");
        g("P0325", "Knock sensor 1 circuit");
        g("P0327", "Knock sensor 1 circuit low");
        g("P0328", "Knock sensor 1 circuit high");
        g("P0335", "Crankshaft position sensor circuit");
        g("P0336", "Crankshaft position sensor range / performance");
        g("P0340", "Camshaft position sensor circuit");
        g("P0341", "Camshaft position sensor range / performance");
        g("P0351", "Ignition coil A primary / secondary circuit");
        g("P0352", "Ignition coil B primary / secondary circuit");
        g("P0353", "Ignition coil C primary / secondary circuit");
        g("P0354", "Ignition coil D primary / secondary circuit");
        g("P0401", "EGR flow insufficient");
        g("P0411", "Secondary air injection incorrect flow");
        g("P0420", "Catalyst efficiency below threshold (bank 1)");
        g("P0440", "Evaporative emission system");
        g("P0441", "EVAP incorrect purge flow");
        g("P0442", "EVAP small leak");
        g("P0455", "EVAP large leak");
        g("P0456", "EVAP very small leak");
        g("P0500", "Vehicle speed sensor");
        g("P0505", "Idle air control system");
        g("P0506", "Idle speed lower than expected");
        g("P0507", "Idle speed higher than expected");
        g("P0560", "System voltage");
        g("P0562", "System voltage low");
        g("P0563", "System voltage high");
        g("P0601", "Control module memory checksum error");
        g("P0606", "Control module processor fault");
        g("P0700", "Transmission control system (ask the gearbox module)");
        g("U0100", "Lost communication with engine control module");
        g("U0101", "Lost communication with transmission control module");
        g("U0121", "Lost communication with ABS control module");

        make("audi", "P1128", "Long-term fuel trim, system too lean (bank 1)");
        make("audi", "P1136", "Long-term fuel trim add., system too lean (bank 1)");
        make("audi", "P1297", "Pressure drop between turbocharger and throttle body (hose)");
        make("honda", "P1259", "VTEC system malfunction");
        make("honda", "P1297", "Electrical load detector (ELD) circuit low");
        make("honda", "P1298", "Electrical load detector (ELD) circuit high");
        make("honda", "P1457", "EVAP leak (canister side)");
        make("toyota", "P1349", "Variable valve timing system (bank 1)");
    }

    /** Turn the two raw bytes of a DTC into the usual P0123 text. */
    public static String decodePair(int high, int low) {
        char letter = "PCBU".charAt((high >> 6) & 3);
        return String.format(Locale.ROOT, "%c%d%X%02X", letter, (high >> 4) & 3, high & 0x0F, low);
    }

    /** Inverse of decodePair (used by the simulator). */
    public static int[] encode(String code) {
        int high = ("PCBU".indexOf(code.charAt(0)) << 6)
                | (Character.digit(code.charAt(1), 10) << 4)
                | Character.digit(code.charAt(2), 16);
        return new int[]{high, Integer.parseInt(code.substring(3, 5), 16)};
    }

    /**
     * Parse a mode 03/07/0A reply, including its leading service byte. CAN
     * replies carry a count byte; K-line frames pad with zero pairs.
     */
    public static List<String> parsePayload(int[] payload, boolean isCan) {
        List<String> codes = new ArrayList<>();
        int start = 1;
        int end = payload.length;
        if (isCan && payload.length > 1) {
            end = Math.min(payload.length, 2 + payload[1] * 2);
            start = 2;
        }
        for (int i = start; i + 1 < end; i += 2) {
            if (payload[i] != 0 || payload[i + 1] != 0) {
                codes.add(decodePair(payload[i], payload[i + 1]));
            }
        }
        return codes;
    }

    public static String describe(String code, String make) {
        if (make != null && MAKE.containsKey(make) && MAKE.get(make).containsKey(code)) {
            return MAKE.get(make).get(code);
        }
        if (GENERIC.containsKey(code)) {
            return GENERIC.get(code);
        }
        char second = code.charAt(1);
        if (second == '1' || second == '3') {
            return "Manufacturer-specific code: check a service manual for this make";
        }
        return "Standard code without a built-in description: search the code number";
    }
}
