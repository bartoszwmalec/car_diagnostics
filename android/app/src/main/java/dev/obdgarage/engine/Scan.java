package dev.obdgarage.engine;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

/** The full diagnostic scan, its interpretation and the Markdown report. */
public final class Scan {
    private Scan() {
    }

    public static final class Finding {
        /** "bad", "warn", "ok" or "info" */
        public final String severity;
        public final String text;

        Finding(String severity, String text) {
            this.severity = severity;
            this.text = text;
        }
    }

    public static final class FreezeFrame {
        public String dtc;
        public final Map<String, Object> values = new LinkedHashMap<>();
    }

    public static final class Result {
        public String car;
        public String title;
        public String time;
        public boolean simulated;
        public String link;
        public String adapterVersion = "?";
        public List<String> unsupported = new ArrayList<>();
        public int protocolNumber;
        public String protocolName = "?";
        public Double voltage;
        public Map<String, Set<Integer>> supported = new TreeMap<>();
        public Map<String, Map<String, List<String>>> vehicle = new TreeMap<>();
        public Map<String, Monitors.Status> status = new TreeMap<>();
        /** kind (stored/pending/permanent) -> ecu -> codes; the value is null when nothing answered. */
        public Map<String, Map<String, List<String>>> dtcs = new LinkedHashMap<>();
        public Map<String, FreezeFrame> freezeFrame = new TreeMap<>();
        public Map<String, Map<String, Object>> live = new TreeMap<>();
        public List<Mode06.Result> mode06;
        /** K-line cars only: O2 sensor tests (mode 05) and the older mode 06 layout. */
        public List<OnBoardTests.Value> o2Tests = new ArrayList<>();
        public List<OnBoardTests.Value> legacyTests = new ArrayList<>();
        public String protocolText;
        public String keyWords;
        public List<String> errors = new ArrayList<>();
        public List<Finding> findings = new ArrayList<>();
    }

    interface Step<T> {
        T run() throws ElmException, TransportException;
    }

    private static final String[][] DTC_MODES = {{"stored", "03"}, {"pending", "07"}, {"permanent", "0A"}};

    // -- reading -------------------------------------------------------------------------

    private static int[] tail(int[] a, int from) {
        return from >= a.length ? new int[0] : Arrays.copyOfRange(a, from, a.length);
    }

    /** {ecu: supported PIDs} found by walking the support bitmaps. */
    public static Map<String, Set<Integer>> supportedPids(Elm327 elm, String mode)
            throws ElmException, TransportException {
        Map<String, Set<Integer>> supported = new TreeMap<>();
        boolean freeze = mode.equals("02");
        for (int base : Pids.SUPPORT_PIDS) {
            List<Elm327.Message> replies = elm.request(
                    String.format(Locale.ROOT, "%s%02X%s", mode, base, freeze ? "00" : ""));
            boolean more = false;
            for (Elm327.Message m : replies) {
                Set<Integer> found = Pids.parseSupportBitmap(base, m.data, freeze ? 3 : 2);
                supported.computeIfAbsent(m.ecu, k -> new TreeSet<>()).addAll(found);
                more = more || found.contains(base + 0x20);
            }
            if (!more) {
                break;
            }
        }
        return supported;
    }

    public static Map<String, Set<Integer>> supportedPids(Elm327 elm) throws ElmException, TransportException {
        return supportedPids(elm, "01");
    }

    /** {ecu: decoded value} for one live PID. */
    public static Map<String, Object> readValue(Elm327 elm, int code) throws ElmException, TransportException {
        Map<String, Object> values = new TreeMap<>();
        for (Elm327.Message m : elm.request(String.format(Locale.ROOT, "01%02X", code))) {
            if (m.data.length >= 2 && m.data[1] == code) {
                Object value = Pids.decode(code, tail(m.data, 2));
                if (value != null) {
                    values.put(m.ecu, value);
                }
            }
        }
        return values;
    }

    public static Map<String, Map<String, List<String>>> readDtcs(Elm327 elm)
            throws ElmException, TransportException {
        Map<String, Map<String, List<String>>> result = new LinkedHashMap<>();
        for (String[] mode : DTC_MODES) {
            List<Elm327.Message> replies = elm.request(mode[1], 12000);
            if (replies.isEmpty() && !mode[0].equals("permanent")) {
                replies = elm.request(mode[1], 12000);   // slow K-line modules sometimes miss the first ask
            }
            if (replies.isEmpty()) {
                result.put(mode[0], null);
                continue;
            }
            Map<String, List<String>> perEcu = new TreeMap<>();
            for (Elm327.Message m : replies) {
                perEcu.computeIfAbsent(m.ecu, k -> new ArrayList<>())
                        .addAll(Dtc.parsePayload(m.data, elm.isCan()));
            }
            result.put(mode[0], perEcu);
        }
        return result;
    }

    /**
     * One line summing up a fault-code read. It never says "no codes" unless the car actually
     * answered. "permanent" is left out of that test: older cars do not have that list.
     */
    public static String codesHeadline(Map<String, Map<String, List<String>>> dtcs) {
        int total = 0;
        for (Map<String, List<String>> perEcu : dtcs.values()) {
            if (perEcu != null) {
                for (List<String> codes : perEcu.values()) {
                    total += codes.size();
                }
            }
        }
        boolean unanswered = codesUnanswered(dtcs);
        if (total > 0) {
            return total + " code(s) found" + (unanswered ? " (a list got no answer: there may be more)" : "");
        }
        return unanswered ? "Codes could NOT be read. This is not an all-clear." : "No codes reported";
    }

    public static boolean codesUnanswered(Map<String, Map<String, List<String>>> dtcs) {
        return dtcs.get("stored") == null || dtcs.get("pending") == null;
    }

    private static String ascii(List<Integer> data) {
        StringBuilder sb = new StringBuilder();
        for (int b : data) {
            if (b >= 32 && b < 127) {
                sb.append((char) b);
            }
        }
        return sb.toString().trim();
    }

    /** Mode 09: VIN, calibration IDs, verification numbers, module name. */
    public static Map<String, Map<String, List<String>>> readVehicleInfo(Elm327 elm)
            throws ElmException, TransportException {
        Map<String, Map<String, List<String>>> info = new TreeMap<>();
        Object[][] items = {{0x02, "vin", 17}, {0x04, "calibration_ids", 16}, {0x06, "cvns", 4},
                {0x0A, "ecu_name", 20}, {0x08, "usage_counters", 2}};
        for (Object[] item : items) {
            int number = (Integer) item[0];
            String key = (String) item[1];
            int width = (Integer) item[2];
            if (number == 0x08 && !elm.isCan()) {
                continue;   // in-use counters have a fixed layout only on CAN
            }
            List<Elm327.Message> replies = new ArrayList<>(
                    elm.request(String.format(Locale.ROOT, "09%02X", number), 12000));
            replies.sort(Comparator.comparing((Elm327.Message m) -> m.ecu)
                    .thenComparingInt(m -> m.data.length > 2 ? m.data[2] : 0));
            Map<String, List<Integer>> perEcu = new TreeMap<>();
            for (Elm327.Message m : replies) {
                List<Integer> data = perEcu.computeIfAbsent(m.ecu, k -> new ArrayList<>());
                for (int b : tail(m.data, 3)) {
                    data.add(b);
                }
            }
            for (Map.Entry<String, List<Integer>> e : perEcu.entrySet()) {
                List<Integer> data = e.getValue();
                List<String> value = new ArrayList<>();
                if (key.equals("vin")) {
                    String text = ascii(data);
                    value.add(text.length() > 17 ? text.substring(text.length() - 17) : text);
                } else if (key.equals("ecu_name")) {
                    value.add(ascii(data));
                } else if (key.equals("usage_counters")) {
                    // pairs: conditions met for monitoring, then ignition cycles, then per-monitor counts
                    if (data.size() >= 4) {
                        value.add("ignition cycles " + (data.get(2) * 256 + data.get(3)));
                        value.add("monitoring conditions met " + (data.get(0) * 256 + data.get(1)));
                    }
                } else if (key.equals("cvns")) {
                    for (int i = 0; i + 3 < data.size(); i += 4) {
                        value.add(String.format(Locale.ROOT, "%02X%02X%02X%02X", data.get(i),
                                data.get(i + 1), data.get(i + 2), data.get(i + 3)));
                    }
                } else {
                    int step = elm.isCan() || data.size() % width == 0 ? width : Math.max(1, data.size());
                    for (int i = 0; i < data.size(); i += step) {
                        String text = ascii(data.subList(i, Math.min(data.size(), i + step)));
                        if (!text.isEmpty()) {
                            value.add(text);
                        }
                    }
                }
                value.removeIf(String::isEmpty);
                if (!value.isEmpty()) {
                    info.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>()).put(key, value);
                }
            }
        }
        return info;
    }

    public static Map<String, FreezeFrame> readFreezeFrame(Elm327 elm) throws ElmException, TransportException {
        Map<String, FreezeFrame> frames = new TreeMap<>();
        for (Elm327.Message m : elm.request("020200")) {
            if (m.data.length >= 5 && (m.data[3] != 0 || m.data[4] != 0)) {
                FreezeFrame frame = new FreezeFrame();
                frame.dtc = Dtc.decodePair(m.data[3], m.data[4]);
                frames.put(m.ecu, frame);
            }
        }
        if (frames.isEmpty()) {
            return frames;
        }
        Map<String, Set<Integer>> supported = supportedPids(elm, "02");
        for (Map.Entry<String, FreezeFrame> e : frames.entrySet()) {
            for (int code : supported.getOrDefault(e.getKey(), new TreeSet<>())) {
                if (code == 0x02 || !Pids.PIDS.containsKey(code)) {
                    continue;
                }
                for (Elm327.Message m : elm.request(String.format(Locale.ROOT, "02%02X00", code))) {
                    if (m.ecu.equals(e.getKey())) {
                        Object value = Pids.decode(code, tail(m.data, 3));
                        if (value != null) {
                            e.getValue().values.put(Pids.PIDS.get(code).key, value);
                        }
                    }
                }
            }
        }
        return frames;
    }

    /** Mode 06 test results; null when this protocol is not supported. */
    public static List<Mode06.Result> readMode06(Elm327 elm) throws ElmException, TransportException {
        if (!elm.isCan()) {
            return null;
        }
        Set<Integer> mids = new TreeSet<>();
        for (int base = 0x00; base < 0x100; base += 0x20) {
            boolean more = false;
            for (Elm327.Message m : elm.request(String.format(Locale.ROOT, "06%02X", base))) {
                Set<Integer> found = Pids.parseSupportBitmap(base, m.data, 2);
                mids.addAll(found);
                more = more || found.contains(base + 0x20);
            }
            if (!more) {
                break;
            }
        }
        List<Mode06.Result> results = new ArrayList<>();
        for (int mid : mids) {
            if (mid % 0x20 == 0) {
                continue;
            }
            for (Elm327.Message m : elm.request(String.format(Locale.ROOT, "06%02X", mid), 12000)) {
                results.addAll(Mode06.parse(m.data, m.ecu));
            }
        }
        return results;
    }

    // -- the scan ---------------------------------------------------------------------------

    private static <T> T step(Result result, Consumer<String> status, int number, String label,
                              Step<T> function, T fallback) throws TransportException {
        status.accept("[" + number + "/8] " + label);
        try {
            return function.run();
        } catch (ElmException e) {
            result.errors.add(label + ": " + e.getMessage());
            return fallback;
        }
    }

    private static boolean stillAnswers(Elm327 elm) throws TransportException {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (!elm.request("0100").isEmpty()) {
                    return true;
                }
            } catch (ElmException e) {
                // try once more, then reconnect
            }
        }
        return false;
    }

    /** Run all eight steps. Throws ElmException if the car cannot be reached at all. */
    public static Result run(Elm327 elm, Cars.Car car, Consumer<String> statusCallback)
            throws ElmException, TransportException {
        Consumer<String> status = statusCallback == null ? s -> { } : statusCallback;
        Result result = new Result();
        result.car = car.key;
        result.title = car.title;
        result.time = LocalDateTime.now().withNano(0).toString();
        result.simulated = elm.transport().isSimulated();
        result.link = elm.transport().description();

        // Never reset the adapter while a connection is open: a K-line car (the Audi) keeps the old
        // session for some seconds and ignores the new request, which looked like a lost link.
        boolean open = elm.protocol() > 0;
        if (!open) {
            elm.initialize();
        }
        result.adapterVersion = elm.version();
        result.unsupported = new ArrayList<>(elm.unsupported());
        result.voltage = step(result, status, 1, "Battery voltage", elm::voltage, null);
        status.accept("[2/8] Connecting to the control units");
        int protocol;
        if (open && stillAnswers(elm)) {
            protocol = elm.protocol();
            status.accept("      using the connection that is already open");
        } else if (open) {
            protocol = elm.reconnect(car.protocols, t -> status.accept("      " + t));
        } else {
            protocol = elm.connect(car.protocols, t -> status.accept("      " + t));
        }
        result.protocolNumber = protocol;
        result.protocolName = Elm327.PROTOCOL_NAMES.getOrDefault(protocol, "?");
        result.protocolText = elm.adapterText("ATDP");
        result.keyWords = elm.isCan() ? null : elm.adapterText("ATKW");
        Map<String, Set<Integer>> supported = supportedPids(elm);
        result.supported = supported;
        result.vehicle = step(result, status, 3, "Vehicle information", () -> readVehicleInfo(elm),
                new TreeMap<String, Map<String, List<String>>>());
        result.status = step(result, status, 4, "Check-engine light and readiness", () -> {
            Map<String, Monitors.Status> out = new TreeMap<>();
            for (Elm327.Message m : elm.request("0101")) {
                if (m.data.length >= 6) {
                    out.put(m.ecu, Monitors.decode(m.data, 2));
                }
            }
            return out;
        }, new TreeMap<String, Monitors.Status>());
        Map<String, Map<String, List<String>>> noCodes = new LinkedHashMap<>();
        for (String[] mode : DTC_MODES) {
            noCodes.put(mode[0], null);
        }
        result.dtcs = step(result, status, 5, "Fault codes", () -> readDtcs(elm), noCodes);
        result.freezeFrame = step(result, status, 6, "Freeze frame", () -> readFreezeFrame(elm),
                new TreeMap<String, FreezeFrame>());
        result.live = step(result, status, 7, "Live data", () -> {
            Map<String, Map<String, Object>> values = new TreeMap<>();
            Set<Integer> wanted = new TreeSet<>();
            for (Set<Integer> s : supported.values()) {
                wanted.addAll(s);
            }
            for (int code : wanted) {
                if (Pids.PIDS.containsKey(code) && code != 0x01) {
                    for (Map.Entry<String, Object> e : readValue(elm, code).entrySet()) {
                        values.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>())
                                .put(Pids.PIDS.get(code).key, e.getValue());
                    }
                }
            }
            return values;
        }, new TreeMap<String, Map<String, Object>>());
        result.mode06 = step(result, status, 8, "On-board test results",
                () -> readMode06(elm), null);
        if (!elm.isCan()) {
            try {
                result.o2Tests = OnBoardTests.o2Tests(elm);
                result.legacyTests = OnBoardTests.legacyMode06(elm);
            } catch (ElmException e) {
                result.errors.add("On-board test results: " + e.getMessage());
            }
        }
        result.findings = interpret(result, car);
        return result;
    }

    // -- interpretation -------------------------------------------------------------------------

    public static String engineEcu(Result result) {
        String best = null;
        int count = -1;
        for (Map.Entry<String, Map<String, Object>> e : result.live.entrySet()) {
            if (e.getValue().size() > count) {
                best = e.getKey();
                count = e.getValue().size();
            }
        }
        return best;
    }

    private static Double num(Object value) {
        return value instanceof Double ? (Double) value : null;
    }

    private static String fmt(double v) {
        return Pids.format(v);
    }

    /** Plain-language findings. Severity: bad, warn, ok, info. */
    public static List<Finding> interpret(Result result, Cars.Car car) {
        List<Finding> findings = new ArrayList<>();
        String engine = engineEcu(result);
        Map<String, Object> live = engine == null ? new LinkedHashMap<>() : result.live.get(engine);
        Double rpm = num(live.get("rpm"));
        boolean running = rpm != null && rpm != 0;
        Double coolant = num(live.get("coolant"));
        boolean warm = running && coolant != null && coolant >= 75;
        Double speed = num(live.get("speed"));
        boolean idle = running && (speed == null || speed == 0) && rpm < 1500;

        Double volts = result.voltage;
        if (volts != null && rpm != null) {
            if (running) {
                if (volts < car.voltsLow || volts > car.voltsHigh) {
                    findings.add(new Finding("warn", "Charging voltage " + fmt(volts) + " V is outside "
                            + fmt(car.voltsLow) + "-" + fmt(car.voltsHigh) + " V."));
                }
            } else if (volts < 12.0) {
                findings.add(new Finding("bad", "Battery is low at " + fmt(volts)
                        + " V with the engine off. Charge and test it."));
            } else if (volts < 12.4) {
                findings.add(new Finding("warn", "Battery resting voltage " + fmt(volts) + " V is on the low side."));
            }
            findings.add(new Finding("info", "Adapter voltage readings are approximate; confirm with a multimeter."));
        }
        if (rpm == null) {
            findings.add(new Finding("warn", "No engine speed reading: voltage and idle checks were skipped."));
        } else if (!running) {
            findings.add(new Finding("info", "Engine was not running: idle, fuel trim and airflow checks were skipped."));
        }

        boolean mil = false;
        Set<String> incomplete = new TreeSet<>();
        for (Monitors.Status s : result.status.values()) {
            mil = mil || s.mil;
            for (Map.Entry<String, Boolean> e : s.monitors.entrySet()) {
                if (!e.getValue()) {
                    incomplete.add(e.getKey());
                }
            }
        }
        if (mil) {
            findings.add(new Finding("bad", "Check-engine light is commanded ON."));
        }
        if (!incomplete.isEmpty()) {
            findings.add(new Finding("warn", "Readiness monitors not complete: " + String.join(", ", incomplete) + "."));
        }

        Set<String> codes = new LinkedHashSet<>();
        for (Map.Entry<String, Map<String, List<String>>> kind : result.dtcs.entrySet()) {
            if (kind.getValue() == null) {
                continue;
            }
            for (Map.Entry<String, List<String>> e : kind.getValue().entrySet()) {
                for (String code : e.getValue()) {
                    codes.add(code);
                    String name = kind.getKey().substring(0, 1).toUpperCase(Locale.ROOT) + kind.getKey().substring(1);
                    findings.add(new Finding(kind.getKey().equals("pending") ? "warn" : "bad",
                            name + " code " + code + " (module " + e.getKey() + "): "
                                    + Dtc.describe(code, car.key) + "."));
                }
            }
        }
        for (Cars.WeakSpot spot : car.weakSpots) {
            for (String code : spot.codes) {
                if (codes.contains(code)) {
                    findings.add(new Finding("info", spot.hint));
                    break;
                }
            }
        }
        if (result.dtcs.get("stored") == null || result.dtcs.get("pending") == null) {
            findings.add(new Finding("warn",
                    "Fault codes could not be read completely; do not treat this as 'no codes'."));
            if (!result.status.isEmpty()) {
                int count = 0;
                for (Monitors.Status s : result.status.values()) {
                    count += s.dtcCount;
                }
                findings.add(new Finding("info", "The car's own status counts " + count
                        + " stored code(s), check-engine light " + (mil ? "on" : "off")
                        + ". That is only a count, not the list."));
            }
        } else if (codes.isEmpty()) {
            findings.add(new Finding("ok", "No fault codes reported by the modules that answered."));
        }

        if (warm && live.containsKey("stft1")) {
            Double s = num(live.get("stft1"));
            Double l = num(live.get("ltft1"));
            double total = (s == null ? 0 : s) + (l == null ? 0 : l);
            if (Math.abs(total) > 10) {
                String direction = total > 0 ? "lean (adding fuel)" : "rich (removing fuel)";
                findings.add(new Finding(Math.abs(total) > 20 ? "bad" : "warn",
                        String.format(Locale.ROOT, "Total fuel trim %+.1f %% : running %s.", total, direction)));
            } else {
                findings.add(new Finding("ok",
                        String.format(Locale.ROOT, "Fuel trim %+.1f %% is within ±10 %%.", total)));
            }
        }
        if (warm && idle) {
            if (rpm < car.idleLow || rpm > car.idleHigh) {
                findings.add(new Finding("warn", "Idle speed " + fmt(rpm) + " rpm is outside the expected "
                        + car.idleLow + "-" + car.idleHigh + " rpm."));
            }
            Double air = num(live.get(car.maf ? "maf" : "map"));
            if (air != null && (air < car.airLow || air > car.airHigh)) {
                String unit = car.maf ? "g/s" : "kPa";
                findings.add(new Finding("warn", (car.maf ? "MAF" : "MAP") + " at idle " + fmt(air) + " " + unit
                        + " is outside " + fmt(car.airLow) + "-" + fmt(car.airHigh) + " " + unit
                        + " (check with all loads off)."));
            }
        }
        if (running && coolant != null) {
            if (coolant > car.coolantHigh) {
                findings.add(new Finding("bad", "Coolant " + fmt(coolant) + " °C is high. Watch for overheating."));
            } else if (coolant < car.coolantLow) {
                Double runTime = num(live.get("run_time"));
                if (runTime != null && runTime > 900) {
                    findings.add(new Finding("warn", "Coolant only " + fmt(coolant)
                            + " °C after 15+ minutes: suspect the thermostat or temperature sensor."));
                } else {
                    findings.add(new Finding("info", "Engine not warm yet (" + fmt(coolant)
                            + " °C): fuel trim and idle checks were skipped. Scan again at about 80 °C."));
                }
            }
        }
        if (running) {
            for (Map.Entry<String, Object> e : live.entrySet()) {
                if (e.getKey().startsWith("o2_nb_")) {
                    String text = String.valueOf(e.getValue());
                    double volts2 = Double.parseDouble(text.substring(0, text.indexOf(' ')));
                    if (volts2 > 1.0) {
                        findings.add(new Finding("warn", "O2 sensor " + e.getKey().substring(6) + " reads "
                                + fmt(volts2) + " V, above the usual 0.1-0.9 V. Check again with a warm engine; "
                                + "if it stays high, suspect the sensor or its wiring."));
                    }
                }
            }
        }
        for (OnBoardTests.Value t : result.o2Tests) {
            if (Boolean.FALSE.equals(t.passed)) {
                findings.add(new Finding("warn", "O2 test outside limits: " + t.test + " = " + t.value + "."));
            }
        }

        Double distance = num(live.get("clear_distance"));
        Double warmups = num(live.get("warmups"));
        if ((distance != null && distance < 100) || (warmups != null && warmups < 10)) {
            findings.add(new Finding("warn", "Codes were cleared recently ("
                    + (distance == null ? "?" : fmt(distance)) + " km, "
                    + (warmups == null ? "?" : fmt(warmups)) + " warm-ups ago). "
                    + "Faults may not have reappeared yet."));
        }

        if (result.mode06 != null) {
            int failed = 0;
            for (Mode06.Result t : result.mode06) {
                if (!t.passed) {
                    failed++;
                    findings.add(new Finding("warn", "Mode 06: " + t.monitor + " test " + t.tid + " outside limits."));
                }
            }
            if (failed == 0 && !result.mode06.isEmpty()) {
                findings.add(new Finding("ok", "All " + result.mode06.size() + " mode 06 tests are within limits."));
            }
        }
        for (String error : result.errors) {
            findings.add(new Finding("warn", "Scan step failed - " + error));
        }
        return findings;
    }

    // -- report ------------------------------------------------------------------------------------

    private static String valueLine(String key, Object value) {
        Pids.Pid pid = Pids.BY_KEY.get(key);
        return ("- " + pid.name + ": " + Pids.format(value) + " " + pid.unit).trim();
    }

    public static String toMarkdown(Result r) {
        StringBuilder out = new StringBuilder();
        out.append("# ").append(r.title).append("\n\n");
        if (r.simulated) {
            out.append("> **SIMULATED DATA - not from a real car.**\n\n");
        }
        out.append("- Scanned: ").append(r.time).append('\n');
        out.append("- Adapter: ").append(r.adapterVersion).append(" via ").append(scrub(r.link)).append('\n');
        out.append("- Protocol: ").append(r.protocolName).append('\n');
        if (r.protocolText != null) {
            out.append("- Adapter calls the protocol: ").append(r.protocolText).append('\n');
        }
        if (r.keyWords != null) {
            out.append("- K-line key words: ").append(r.keyWords).append('\n');
        }
        out.append("- Battery: ").append(r.voltage == null ? "?" : Pids.format(r.voltage)).append(" V\n");
        out.append("\n## Findings\n\n");
        Map<String, String> marks = new LinkedHashMap<>();
        marks.put("bad", "FAULT");
        marks.put("warn", "CHECK");
        marks.put("ok", "OK");
        marks.put("info", "NOTE");
        for (Finding f : r.findings) {
            out.append("- **").append(marks.get(f.severity)).append("** ").append(f.text).append('\n');
        }

        out.append("\n## Vehicle\n\n");
        if (r.vehicle.isEmpty()) {
            out.append("The car did not report a VIN or calibration data.\n");
        }
        for (Map.Entry<String, Map<String, List<String>>> e : r.vehicle.entrySet()) {
            for (Map.Entry<String, List<String>> item : e.getValue().entrySet()) {
                out.append("- ").append(e.getKey()).append(' ').append(item.getKey().replace('_', ' '))
                        .append(": ").append(String.join(", ", item.getValue())).append('\n');
            }
        }

        out.append("\n## Readiness\n\n");
        for (Map.Entry<String, Monitors.Status> e : r.status.entrySet()) {
            Monitors.Status s = e.getValue();
            out.append("Module ").append(e.getKey()).append(": light ").append(s.mil ? "ON" : "off")
                    .append(", ").append(s.dtcCount).append(" code(s)\n");
            for (Map.Entry<String, Boolean> m : s.monitors.entrySet()) {
                out.append("- ").append(m.getKey()).append(": ")
                        .append(m.getValue() ? "complete" : "NOT complete").append('\n');
            }
            out.append('\n');
        }

        out.append("## Fault codes\n\n");
        for (Map.Entry<String, Map<String, List<String>>> kind : r.dtcs.entrySet()) {
            if (kind.getValue() == null) {
                out.append("- ").append(kind.getKey()).append(": no answer (mode not supported or read failed)\n");
                continue;
            }
            List<String> listed = new ArrayList<>();
            for (Map.Entry<String, List<String>> e : kind.getValue().entrySet()) {
                for (String code : e.getValue()) {
                    listed.add(code + " (" + Dtc.describe(code, r.car) + ") [module " + e.getKey() + "]");
                }
            }
            out.append("- ").append(kind.getKey()).append(": ")
                    .append(listed.isEmpty() ? "none" : String.join("; ", listed)).append('\n');
        }

        out.append("\n## Freeze frame\n\n");
        if (r.freezeFrame.isEmpty()) {
            out.append("None stored.\n");
        }
        for (Map.Entry<String, FreezeFrame> e : r.freezeFrame.entrySet()) {
            out.append("Module ").append(e.getKey()).append(", saved for ").append(e.getValue().dtc).append(":\n");
            for (Map.Entry<String, Object> v : e.getValue().values.entrySet()) {
                out.append(valueLine(v.getKey(), v.getValue())).append('\n');
            }
        }

        out.append("\n## Live data\n\n");
        for (Map.Entry<String, Map<String, Object>> e : r.live.entrySet()) {
            out.append("### Module ").append(e.getKey()).append("\n\n");
            for (Map.Entry<String, Object> v : e.getValue().entrySet()) {
                out.append(valueLine(v.getKey(), v.getValue())).append('\n');
            }
            out.append('\n');
        }

        Set<String> undecoded = new TreeSet<>();
        for (Set<Integer> codes : r.supported.values()) {
            for (int code : codes) {
                if (code % 0x20 != 0 && code != 0x01 && !Pids.PIDS.containsKey(code)) {
                    undecoded.add(String.format(Locale.ROOT, "0x%02X", code));
                }
            }
        }
        if (!undecoded.isEmpty()) {
            out.append("The car also offers these, which this app cannot decode yet: ")
                    .append(String.join(", ", undecoded)).append("\n\n");
        }
        if (!r.o2Tests.isEmpty()) {
            out.append("## O2 sensor tests (mode 05)\n\n");
            for (OnBoardTests.Value t : r.o2Tests) {
                out.append("- ").append(t.test).append(": ").append(t.value)
                        .append(t.limits.isEmpty() ? "" : " (" + t.limits + ")")
                        .append(Boolean.FALSE.equals(t.passed) ? "  FAIL" : "").append('\n');
            }
            out.append('\n');
        }
        if (!r.legacyTests.isEmpty()) {
            out.append("## Mode 06 (K-line, raw maker-specific numbers)\n\n");
            for (OnBoardTests.Value t : r.legacyTests) {
                out.append("- ").append(t.test).append(": ").append(t.value).append(" (").append(t.limits)
                        .append(")\n");
            }
            out.append('\n');
        }

        out.append("## Mode 06\n\n");
        if (r.mode06 == null) {
            out.append("CAN-format test results are not available on this car.\n");
        } else if (r.mode06.isEmpty()) {
            out.append("No results reported.\n");
        } else {
            out.append("| Monitor | Test | Value | Min | Max | Unit | Result |\n|---|---|---|---|---|---|---|\n");
            for (Mode06.Result t : r.mode06) {
                out.append("| ").append(t.monitor).append(" | ").append(t.tid).append(" | ")
                        .append(Pids.format(t.value)).append(" | ").append(Pids.format(t.min)).append(" | ")
                        .append(Pids.format(t.max)).append(" | ").append(t.unit).append(" | ")
                        .append(t.passed ? "pass" : "FAIL").append(" |\n");
            }
        }
        return out.toString();
    }

    /** Remove Bluetooth addresses, so a shared report does not identify the adapter. */
    public static String scrub(String text) {
        return text == null ? null : text
                .replaceAll("\\s*\\(([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}\\)", "")
                .replaceAll("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}", "(address hidden)");
    }

    /** File name for a saved report; simulated scans are marked so they are never mistaken for real ones. */
    public static String fileName(Result r) {
        String stamp = r.time.replace("-", "").replace(":", "").replace("T", "-");
        return r.car + "-" + stamp + (r.simulated ? "-SIM" : "") + ".md";
    }
}
