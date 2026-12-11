package dev.obdgarage.engine;

import java.util.Locale;
import java.util.Map;

/**
 * Totals for the time the app was actually reading the car. Gaps (app in the background,
 * paused, reconnecting) are left out rather than guessed.
 */
public final class Trip {
    private static final long MAX_GAP_MS = 10000;

    private long last = -1;
    private double seconds;
    private double km;
    private double litres;
    private double fuelKm;
    private double maxSpeed;
    private double maxRpm;
    private double maxCoolant = -100;

    /** Add one round of readings; the map holds the latest value of each dashboard key. */
    public void add(long nowMs, Map<String, Double> latest) {
        long gap = last < 0 ? 0 : nowMs - last;
        last = nowMs;
        double dt = gap > MAX_GAP_MS ? 0 : gap / 1000.0;
        double speed = latest.getOrDefault("speed", 0.0);
        seconds += dt;
        km += speed * dt / 3600;
        Double flow = latest.get(Derived.FUEL_LH);
        if (flow != null) {
            litres += flow * dt / 3600;
            fuelKm += speed * dt / 3600;
        }
        maxSpeed = Math.max(maxSpeed, speed);
        maxRpm = Math.max(maxRpm, latest.getOrDefault("rpm", 0.0));
        maxCoolant = Math.max(maxCoolant, latest.getOrDefault("coolant", -100.0));
    }

    public double km() {
        return km;
    }

    public double litres() {
        return litres;
    }

    public String summary() {
        long whole = Math.round(seconds);
        StringBuilder s = new StringBuilder(String.format(Locale.ROOT,
                "Measured %d:%02d | %.1f km | max %.0f km/h, %.0f rpm", whole / 60, whole % 60, km,
                maxSpeed, maxRpm));
        if (maxCoolant > -100) {
            s.append(String.format(Locale.ROOT, ", %.0f °C", maxCoolant));
        }
        if (litres > 0) {
            s.append(String.format(Locale.ROOT, " | about %.2f L", litres));
            if (fuelKm >= 0.5) {
                s.append(String.format(Locale.ROOT, " (%.1f L/100 km)", litres / fuelKm * 100));
            }
        }
        return s.toString();
    }
}
