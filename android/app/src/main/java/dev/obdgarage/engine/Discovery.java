package dev.obdgarage.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * Finds out which car the adapter is plugged into, using read-only requests.
 *
 * <p>A VIN settles the make. Many older cars report none, so the app then uses what you
 * confirmed before for the same electronics ("remembered"), and otherwise guesses from the
 * bus type and sensors. A guess is always labelled as one and needs your confirmation.
 */
public final class Discovery {
    public static final class Identity {
        public int protocol;
        public String protocolName;
        public String protocolText;
        public String keyWords;
        public Double voltage;
        public String adapter;
        public List<String> modules = new ArrayList<>();
        public String vin;
        public String maker;
        public String region;
        public String modelYear;
        public List<String> calibrationIds = new ArrayList<>();
        public List<String> verificationNumbers = new ArrayList<>();
        public String moduleName;
        public List<String> usage = new ArrayList<>();
        public String obdStandard;
        public String fuelType;
        public boolean hasMaf;
        public boolean hasMap;
        public Set<Integer> supported = new TreeSet<>();
        public List<String> oxygenSensors = new ArrayList<>();
        public Boolean checkEngine;
        public Integer codeCount;
        /** key in Cars.ALL */
        public String match = "other";
        /** "VIN", "remembered", "likely" or "unknown" */
        public String confidence = "unknown";
        public String reason = "";

        /** What makes these electronics recognisable next time. Kept on the phone only. */
        public String fingerprint() {
            if (vin != null) {
                return "vin=" + vin;
            }
            return protocol + "|" + modules + "|"
                    + (calibrationIds.isEmpty() ? "pids=" + supported : "cal=" + calibrationIds);
        }

        public String toText() {
            StringBuilder s = new StringBuilder();
            line(s, "VIN", vin == null ? "not reported by this car" : vin);
            line(s, "Maker", maker);
            line(s, "Built in", region);
            line(s, "Model year (from VIN)", modelYear);
            line(s, "Bus", protocolName);
            line(s, "Adapter calls it", protocolText);
            line(s, "K-line key words", keyWords);
            line(s, "Modules answering", String.join(", ", modules));
            line(s, "Module name", moduleName);
            line(s, "Software (calibration) ID", String.join(", ", calibrationIds));
            line(s, "Software check numbers", String.join(", ", verificationNumbers));
            line(s, "Usage counters", String.join(", ", usage));
            line(s, "OBD standard", obdStandard);
            line(s, "Fuel", fuelType);
            line(s, "Air measurement", hasMaf ? "mass air flow sensor" : hasMap ? "manifold pressure sensor" : null);
            line(s, "Oxygen sensors", String.join(", ", oxygenSensors));
            line(s, "Values it can report", String.valueOf(supported.size()));
            line(s, "Check-engine light", checkEngine == null ? null : checkEngine ? "ON" : "off");
            line(s, "Stored codes counted", codeCount == null ? null : String.valueOf(codeCount));
            line(s, "Battery", voltage == null ? null : Pids.format(voltage) + " V");
            return s.toString().trim();
        }

        private static void line(StringBuilder s, String label, String value) {
            if (value != null && !value.isEmpty()) {
                s.append(label).append(": ").append(value).append('\n');
            }
        }
    }

    private static final Map<String, String> MAKERS = new LinkedHashMap<>();

    private static void maker(String name, String... prefixes) {
        for (String p : prefixes) {
            MAKERS.put(p, name);
        }
    }

    static {
        maker("Audi", "WAU", "WUA", "TRU");
        maker("Volkswagen", "WVW", "WVG", "WV1", "WV2");
        maker("Skoda", "TMB");
        maker("SEAT", "VSS");
        maker("Honda", "JHM", "JHL", "SHH", "SHS", "NLA", "1HG", "2HG");
        maker("Toyota", "JTD", "JTE", "JTM", "JTN", "JTH", "SB1", "VNK", "NMT", "4T1", "5TD");
        maker("BMW", "WBA", "WBS", "WBY");
        maker("Mercedes-Benz", "WDB", "WDD", "WDC", "W1K", "W1N");
        maker("Opel", "W0L", "W0V");
        maker("Ford", "WF0", "1FA");
        maker("Renault", "VF1");
        maker("Peugeot", "VF3");
        maker("Citroen", "VF7");
        maker("Fiat", "ZFA");
        maker("Volvo", "YV1", "YV4");
        maker("Mazda", "JMZ", "JM1");
        maker("Nissan", "JN1", "SJN", "VSK");
        maker("Hyundai", "KMH", "TMA");
        maker("Kia", "KNA", "KNE", "U5Y");
        maker("Suzuki", "JSA", "TSM");
        maker("Mitsubishi", "JMB");
        maker("Subaru", "JF1", "JF2");
        maker("Dacia", "UU1");
        maker("Land Rover", "SAL");
    }

    private Discovery() {
    }

    public static String makerOf(String vin) {
        return vin == null || vin.length() < 3 ? null : MAKERS.get(vin.substring(0, 3).toUpperCase(Locale.ROOT));
    }

    public static String regionOf(String vin) {
        if (vin == null || vin.length() < 3 || makerOf(vin) == null) {
            return null;
        }
        switch (vin.charAt(0)) {
            case 'J': return "Japan";
            case 'K': return "South Korea";
            case 'S': return "United Kingdom";
            case 'W': return "Germany";
            case 'V': return "France or Spain";
            case 'Z': return "Italy";
            case 'T': return "Czechia or Hungary";
            case 'U': return "Slovakia or Romania";
            case 'Y': return "Sweden";
            case 'N': return "Turkey";
            case '1': case '4': case '5': return "USA";
            case '2': return "Canada";
            default: return null;
        }
    }

    /** Model year from the 10th VIN character; not every maker uses it. */
    public static String modelYearOf(String vin) {
        if (vin == null || vin.length() != 17) {
            return null;
        }
        String codes = "123456789ABCDEFGHJKLMNPRSTVWXY";   // 2001 ... 2030
        int index = codes.indexOf(vin.charAt(9));
        return index < 0 ? null : String.valueOf(2001 + index);
    }

    /** Fill match, confidence and reason. remembered maps fingerprint -> car key. */
    public static void match(Identity id, Map<String, String> remembered) {
        String known = remembered.get(id.fingerprint());
        if (known != null && Cars.ALL.containsKey(known)) {
            id.match = known;
            id.confidence = "remembered";
            id.reason = "You confirmed this car before for the same electronics.";
            return;
        }
        if (id.maker != null) {
            String key = id.maker.toLowerCase(Locale.ROOT);
            id.match = Cars.ALL.containsKey(key) ? key : "other";
            id.confidence = "VIN";
            id.reason = Cars.ALL.containsKey(key) ? "The VIN names the maker: " + id.maker + "."
                    : "The VIN says " + id.maker + ", which has no profile here; generic limits are used.";
            return;
        }
        boolean can = Elm327.isCan(id.protocol);
        if (!can && id.hasMap && !id.hasMaf && id.protocol == 3) {
            id.match = "honda";
            id.confidence = "likely";
            id.reason = "A guess: older K-line bus (ISO 9141-2) and a manifold pressure sensor, like the Civic.";
        } else if (!can && id.hasMaf && (id.protocol == 4 || id.protocol == 5)) {
            id.match = "audi";
            id.confidence = "likely";
            id.reason = "A guess: K-line KWP2000 bus and a mass air flow sensor, like the A4.";
        } else {
            id.match = "other";
            id.confidence = "unknown";
            id.reason = can
                    ? "No VIN maker to go on, and almost every newer car uses this bus."
                    : "The bus and sensors do not point to one of the three profiles.";
        }
    }

    private static Object first(Elm327 elm, int pid) throws ElmException, TransportException {
        Map<String, Object> values = Scan.readValue(elm, pid);
        return values.isEmpty() ? null : values.values().iterator().next();
    }

    /** Connect on whatever bus answers and collect everything that identifies the car. */
    public static Identity identify(Elm327 elm, Map<String, String> remembered, Consumer<String> status)
            throws ElmException, TransportException {
        Consumer<String> say = status == null ? s -> { } : status;
        Identity id = new Identity();
        say.accept("Detecting the car: adapter and battery");
        elm.initialize();
        id.adapter = elm.version();
        id.voltage = elm.voltage();
        id.protocol = elm.connect(new int[]{6, 4, 3, 5}, say);
        id.protocolName = Elm327.PROTOCOL_NAMES.getOrDefault(id.protocol, String.valueOf(id.protocol));
        id.protocolText = elm.adapterText("ATDP");
        id.keyWords = elm.isCan() ? null : elm.adapterText("ATKW");

        say.accept("Detecting the car: control modules and values");
        for (Map.Entry<String, Set<Integer>> e : Scan.supportedPids(elm).entrySet()) {
            id.modules.add(e.getKey());
            id.supported.addAll(e.getValue());
        }
        id.hasMaf = id.supported.contains(0x10) || id.supported.contains(0x66);
        id.hasMap = id.supported.contains(0x0B);

        say.accept("Detecting the car: identification numbers");
        for (Map<String, List<String>> info : Scan.readVehicleInfo(elm).values()) {
            if (id.vin == null && info.containsKey("vin") && info.get("vin").get(0).length() == 17) {
                id.vin = info.get("vin").get(0);
            }
            id.calibrationIds.addAll(info.getOrDefault("calibration_ids", new ArrayList<>()));
            id.verificationNumbers.addAll(info.getOrDefault("cvns", new ArrayList<>()));
            id.usage.addAll(info.getOrDefault("usage_counters", new ArrayList<>()));
            if (id.moduleName == null && info.containsKey("ecu_name")) {
                id.moduleName = info.get("ecu_name").get(0);
            }
        }
        id.maker = makerOf(id.vin);
        id.region = regionOf(id.vin);
        id.modelYear = id.maker == null ? null : modelYearOf(id.vin);

        say.accept("Detecting the car: status");
        Object standard = id.supported.contains(0x1C) ? first(elm, 0x1C) : null;
        Object fuel = id.supported.contains(0x51) ? first(elm, 0x51) : null;
        id.obdStandard = standard == null ? null : standard.toString();
        id.fuelType = fuel == null ? null : fuel.toString();
        if (id.supported.contains(0x13)) {
            for (Elm327.Message m : elm.request("0113")) {
                for (int bit = 0; m.data.length >= 3 && bit < 8; bit++) {
                    String name = "bank " + (bit / 4 + 1) + " sensor " + (bit % 4 + 1);
                    if ((m.data[2] & (1 << bit)) != 0 && !id.oxygenSensors.contains(name)) {
                        id.oxygenSensors.add(name);
                    }
                }
            }
        }
        for (Elm327.Message m : elm.request("0101")) {
            if (m.data.length >= 6) {
                Monitors.Status s = Monitors.decode(m.data, 2);
                id.checkEngine = (id.checkEngine != null && id.checkEngine) || s.mil;
                id.codeCount = (id.codeCount == null ? 0 : id.codeCount) + s.dtcCount;
            }
        }
        match(id, remembered);
        return id;
    }
}
