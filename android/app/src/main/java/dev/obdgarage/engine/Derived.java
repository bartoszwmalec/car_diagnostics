package dev.obdgarage.engine;

import java.util.Set;

/** Dashboard values that are not a plain number from one PID: taken out of one, or calculated. */
public final class Derived {
    public static final String LAMBDA = "lambda";
    public static final String O2_REAR = "o2_rear";
    public static final String FUEL_LH = "fuel_lh";
    public static final String FUEL_L100 = "fuel_l100";

    /** Petrol: 14.7 kg of air per kg of fuel at lambda 1, 745 g per litre. */
    private static final double AIR_PER_FUEL = 14.7;
    private static final double GRAMS_PER_LITRE = 745;

    private Derived() {
    }

    public static boolean isCalculated(String key) {
        return key.equals(FUEL_LH) || key.equals(FUEL_L100);
    }

    /** The PID to request for a dashboard key, or -1 for calculated ones. */
    public static int sourcePid(String key, Set<Integer> supported) {
        if (key.equals(LAMBDA)) {
            return supported.contains(0x34) ? 0x34 : 0x24;
        }
        if (key.equals(O2_REAR)) {
            return 0x15;   // bank 1, sensor 2: behind the catalytic converter
        }
        Pids.Pid pid = Pids.BY_KEY.get(key);
        return pid == null ? -1 : pid.code;
    }

    /** The number to show: sensor PIDs decode to text, whose first number is wanted. */
    public static Double convert(String key, Object raw) {
        if (raw instanceof Double) {
            return (Double) raw;
        }
        String text = String.valueOf(raw);
        if (key.equals(LAMBDA) && text.startsWith("lambda ")) {
            return Double.valueOf(text.substring(7, text.indexOf(',')));
        }
        if (key.equals(O2_REAR) && text.indexOf(' ') > 0) {
            return Double.valueOf(text.substring(0, text.indexOf(' ')));
        }
        return null;
    }

    /** Estimated fuel flow from the air the engine takes in; overestimates when fuel is cut. */
    public static double litresPerHour(double mafGramsPerSecond, Double lambda) {
        // up to 2.0 is real (the sensor sits there when fuel is cut); anything else is not trusted
        double mixture = lambda == null || lambda < 0.5 || lambda > 2.0 ? 1.0 : lambda;
        return Math.round(mafGramsPerSecond / (AIR_PER_FUEL * mixture) / GRAMS_PER_LITRE * 3600 * 100) / 100.0;
    }

    public static String title(String key) {
        switch (key) {
            case LAMBDA: return "Mixture (lambda, wideband)";
            case O2_REAR: return "Rear O2 sensor";
            case FUEL_LH: return "Fuel use (estimate)";
            case FUEL_L100: return "Consumption (estimate)";
            case Controller.BATTERY: return "Battery (adapter)";
            default: return Pids.BY_KEY.containsKey(key) ? Pids.BY_KEY.get(key).name : key;
        }
    }

    public static String unit(String key) {
        switch (key) {
            case LAMBDA: return "";
            case O2_REAR: return "V";
            case FUEL_LH: return "L/h";
            case FUEL_L100: return "L/100 km";
            case Controller.BATTERY: return "V";
            default: return Pids.BY_KEY.containsKey(key) ? Pids.BY_KEY.get(key).unit : "";
        }
    }
}
