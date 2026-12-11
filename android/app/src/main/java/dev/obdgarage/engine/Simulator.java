package dev.obdgarage.engine;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/** A fake ELM327 plugged into fake cars. All data here is invented. */
public final class Simulator {
    private Simulator() {
    }

    static final class Ecu {
        Map<Integer, int[]> pids = new HashMap<>();
        List<String> stored = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        List<String> permanent;                 // null = mode not supported
        String freeze;
        Map<Integer, List<String>> info = new HashMap<>();
        List<int[]> tests = new ArrayList<>();  // {mid, tid, uas, value, low, high}
        List<int[]> o2Tests = new ArrayList<>();      // K-line mode 05: {tid, sensor, value, min, max}
        List<int[]> legacyTests = new ArrayList<>();  // K-line mode 06: {tid, component, value, limit}
        int[] usage;                                  // CAN mode 09 08: {conditions, ignition cycles}
    }

    static final class CarSpec {
        int protocol;
        String voltage;
        Map<Integer, Ecu> ecus = new LinkedHashMap<>();
    }

    private static int[] u16(int value) {
        return new int[]{(value >> 8) & 0xFF, value & 0xFF};
    }

    private static int trim(double percent) {
        return (int) Math.round(percent * 128 / 100) + 128;
    }

    private static Map<Integer, int[]> engine(int[] status, int coolant, double stft, double ltft, int rpm,
                                              Double maf, Integer map, int milKm, int clearKm, int warmups) {
        Map<Integer, int[]> d = new HashMap<>();
        d.put(0x01, status);
        d.put(0x03, new int[]{2, 0});
        d.put(0x04, new int[]{55});
        d.put(0x05, new int[]{coolant + 40});
        d.put(0x06, new int[]{trim(stft)});
        d.put(0x07, new int[]{trim(ltft)});
        d.put(0x0C, u16(rpm * 4));
        d.put(0x0D, new int[]{0});
        d.put(0x0E, new int[]{148});
        d.put(0x0F, new int[]{64});
        d.put(0x11, new int[]{38});
        d.put(0x1C, new int[]{6});
        d.put(0x1F, u16(900));
        d.put(0x21, u16(milKm));
        d.put(0x31, u16(clearKm));
        d.put(0x30, new int[]{warmups});
        if (maf != null) {
            d.put(0x10, u16((int) Math.round(maf * 100)));
        }
        if (map != null) {
            d.put(0x0B, new int[]{map});
        }
        return d;
    }

    private static int[] support(Iterable<Integer> pids, int base) {
        long value = 0;
        boolean next = false;
        for (int pid : pids) {
            if (pid > base && pid <= base + 32) {
                value |= 1L << (32 - (pid - base));
            }
            if (pid > base + 32) {
                next = true;
            }
        }
        if (next) {
            value |= 1;
        }
        return new int[]{(int) (value >> 24) & 0xFF, (int) (value >> 16) & 0xFF,
                (int) (value >> 8) & 0xFF, (int) value & 0xFF};
    }

    private static List<String> list(String... s) {
        return new ArrayList<>(Arrays.asList(s));
    }

    static Map<String, CarSpec> buildCars() {
        Map<String, CarSpec> cars = new HashMap<>();

        CarSpec audi = new CarSpec();
        audi.protocol = 5;
        audi.voltage = "14.1V";
        Ecu a = new Ecu();
        a.pids = engine(new int[]{0x82, 0x07, 0x65, 0x00}, 90, 4.7, 7.8, 840, 3.1, null, 120, 2300, 60);
        a.pids.put(0x15, new int[]{90, 255});                     // rear O2 sensor
        a.pids.put(0x34, new int[]{0x80, 0x00, 0x80, 0x00});      // wideband, lambda 1.000
        a.stored = list("P0171", "P1297");
        a.freeze = "P0171";
        a.info.put(0x04, list("SIM-AUDI-ME75"));
        audi.ecus.put(0x10, a);
        cars.put("audi", audi);

        CarSpec honda = new CarSpec();
        honda.protocol = 3;
        honda.voltage = "13.9V";
        Ecu h = new Ecu();
        h.pids = engine(new int[]{0x00, 0x07, 0x65, 0x04}, 88, 1.6, -2.3, 720, null, 31, 0, 85, 4);
        h.pending = list("P1259");
        h.pids.put(0x13, new int[]{0x03});
        h.pids.put(0x14, new int[]{90, 140});
        h.pids.put(0x15, new int[]{120, 255});
        h.o2Tests.add(new int[]{5, 0x01, 20, 0, 25});
        h.o2Tests.add(new int[]{8, 0x01, 170, 0, 0});
        h.o2Tests.add(new int[]{7, 0x02, 60, 0, 40});   // outside its limits on purpose
        h.legacyTests.add(new int[]{0x01, 0x11, 300, 1000});
        h.info.put(0x02, list("SIMHONDA000000001"));
        h.info.put(0x04, list("SIM-HONDA-D16"));
        honda.ecus.put(0x10, h);
        cars.put("honda", honda);

        CarSpec toyota = new CarSpec();
        toyota.protocol = 6;
        toyota.voltage = "14.3V";
        Ecu t = new Ecu();
        t.pids = engine(new int[]{0x00, 0x07, 0x65, 0x00}, 91, 0.8, 1.6, 680, 2.3, null, 0, 18400, 255);
        t.pids.put(0x42, u16(14250));
        t.pids.put(0x33, new int[]{100});
        t.pids.put(0x2F, new int[]{140});
        t.permanent = new ArrayList<>();
        t.usage = new int[]{812, 1043};
        t.info.put(0x02, list("SIMTOYOTA00000001"));
        t.info.put(0x04, list("SIM-3ZR-CAL-001"));
        t.info.put(0x0A, list("ECM-EngineControl"));
        t.tests.add(new int[]{0x01, 0x01, 0x0B, 450, 0, 1000});
        t.tests.add(new int[]{0x21, 0x80, 0x01, 120, 0, 600});
        t.tests.add(new int[]{0xA2, 0x0B, 0x24, 0, 0, 65});
        t.tests.add(new int[]{0x81, 0x80, 0x01, 20, 0, 400});
        toyota.ecus.put(0x7E8, t);
        Ecu cvt = new Ecu();
        cvt.pids.put(0x01, new int[]{0x00, 0x04, 0x00, 0x00});
        cvt.pids.put(0x05, new int[]{115});
        cvt.pids.put(0x0D, new int[]{0});
        cvt.permanent = new ArrayList<>();
        toyota.ecus.put(0x7E9, cvt);
        cars.put("toyota", toyota);
        return cars;
    }

    /** One simulated vehicle. */
    public static final class Car {
        final CarSpec spec;
        final boolean can;
        final boolean jitter;

        Car(CarSpec spec, boolean jitter) {
            this.spec = spec;
            this.can = spec.protocol >= 6;
            this.jitter = jitter;
        }

        private int[] live(int pid, int[] data) {
            if (!jitter) {
                return data;
            }
            double t = System.currentTimeMillis() / 1000.0;
            double wave = Math.sin(t / 2.0);
            switch (pid) {
                case 0x0C: {
                    double rpm = (data[0] * 256 + data[1]) / 4.0;
                    return u16((int) Math.round(rpm * (1 + 0.08 * wave + 0.02 * Math.sin(t * 7)) * 4));
                }
                case 0x04:
                case 0x11:
                    return new int[]{Math.max(0, Math.min(255, (int) Math.round(data[0] * (1 + 0.15 * wave))))};
                case 0x05:
                    return new int[]{data[0] + (int) Math.round(1.5 * Math.sin(t / 30))};
                case 0x10:
                    return u16((int) Math.round((data[0] * 256 + data[1]) * (1 + 0.12 * wave)));
                case 0x06:
                case 0x07:
                    return new int[]{Math.max(0, Math.min(255, data[0] + (int) Math.round(3 * Math.sin(t / 3 + pid))))};
                default:
                    return data;
            }
        }

        /** Payloads (each starting with the service byte) the module would answer with. */
        List<int[]> answer(Ecu ecu, int[] request) {
            List<int[]> out = new ArrayList<>();
            int mode = request[0];
            int arg = request.length > 1 ? request[1] : -1;
            if (mode == 0x01 && arg >= 0) {
                if (arg % 0x20 == 0) {
                    int[] bits = support(new TreeSet<>(ecu.pids.keySet()), arg);
                    if (bits[0] != 0 || bits[1] != 0 || bits[2] != 0 || bits[3] != 0) {
                        out.add(cat(new int[]{0x41, arg}, bits));
                    }
                } else if (ecu.pids.containsKey(arg)) {
                    out.add(cat(new int[]{0x41, arg}, live(arg, ecu.pids.get(arg))));
                }
            } else if (mode == 0x02 && arg >= 0 && ecu.freeze != null) {
                int[] frozen = {0x04, 0x05, 0x06, 0x07, 0x0C, 0x0D};
                if (arg == 0x00) {
                    TreeSet<Integer> all = new TreeSet<>();
                    all.add(0x02);
                    for (int f : frozen) {
                        all.add(f);
                    }
                    out.add(cat(new int[]{0x42, 0, 0}, support(all, 0)));
                } else if (arg == 0x02) {
                    out.add(cat(new int[]{0x42, 2, 0}, Dtc.encode(ecu.freeze)));
                } else if (Arrays.stream(frozen).anyMatch(f -> f == arg) && ecu.pids.containsKey(arg)) {
                    out.add(cat(new int[]{0x42, arg, 0}, ecu.pids.get(arg)));
                }
            } else if (mode == 0x03 || mode == 0x07 || mode == 0x0A) {
                List<String> codes = mode == 0x03 ? ecu.stored : mode == 0x07 ? ecu.pending : ecu.permanent;
                if (codes != null) {
                    List<Integer> raw = new ArrayList<>();
                    for (String code : codes) {
                        for (int b : Dtc.encode(code)) {
                            raw.add(b);
                        }
                    }
                    if (can) {
                        int[] payload = new int[2 + raw.size()];
                        payload[0] = mode + 0x40;
                        payload[1] = codes.size();
                        for (int i = 0; i < raw.size(); i++) {
                            payload[2 + i] = raw.get(i);
                        }
                        out.add(payload);
                    } else {
                        if (raw.isEmpty()) {
                            raw.add(0);
                            raw.add(0);
                        }
                        for (int i = 0; i < raw.size(); i += 6) {
                            int[] payload = new int[7];
                            payload[0] = mode + 0x40;
                            for (int j = 0; j < 6 && i + j < raw.size(); j++) {
                                payload[1 + j] = raw.get(i + j);
                            }
                            out.add(payload);
                        }
                    }
                }
            } else if (mode == 0x04) {
                ecu.stored = new ArrayList<>();
                ecu.pending = new ArrayList<>();
                ecu.freeze = null;
                out.add(new int[]{0x44});
            } else if (mode == 0x06 && arg >= 0 && can && !ecu.tests.isEmpty()) {
                if (arg % 0x20 == 0) {
                    TreeSet<Integer> mids = new TreeSet<>();
                    for (int[] test : ecu.tests) {
                        mids.add(test[0]);
                    }
                    int[] bits = support(mids, arg);
                    if (bits[0] != 0 || bits[1] != 0 || bits[2] != 0 || bits[3] != 0) {
                        out.add(cat(new int[]{0x46, arg}, bits));
                    }
                } else {
                    List<Integer> records = new ArrayList<>();
                    for (int[] test : ecu.tests) {
                        if (test[0] == arg) {
                            records.add(test[0]);
                            records.add(test[1]);
                            records.add(test[2]);
                            for (int v : new int[]{test[3], test[4], test[5]}) {
                                for (int b : u16(v)) {
                                    records.add(b);
                                }
                            }
                        }
                    }
                    if (!records.isEmpty()) {
                        int[] payload = new int[1 + records.size()];
                        payload[0] = 0x46;
                        for (int i = 0; i < records.size(); i++) {
                            payload[1 + i] = records.get(i);
                        }
                        out.add(payload);
                    }
                }
            } else if (mode == 0x09 && arg >= 0 && ecu.info.containsKey(arg)) {
                out.addAll(info(arg, ecu.info.get(arg)));
            } else if (mode == 0x09 && arg == 0x08 && can && ecu.usage != null) {
                out.add(cat(new int[]{0x49, 0x08, 2}, cat(u16(ecu.usage[0]), u16(ecu.usage[1]))));
            } else if (mode == 0x05 && !can && request.length == 3) {
                int sensor = request[2];
                TreeSet<Integer> ids = new TreeSet<>();
                for (int[] test : ecu.o2Tests) {
                    if (test[1] == sensor) {
                        ids.add(test[0]);
                    }
                }
                if (arg == 0 && !ids.isEmpty()) {
                    out.add(cat(new int[]{0x45, 0, sensor}, support(ids, 0)));
                }
                for (int[] test : ecu.o2Tests) {
                    if (test[0] == arg && test[1] == sensor) {
                        out.add(new int[]{0x45, arg, sensor, test[2], test[3], test[4]});
                    }
                }
            } else if (mode == 0x06 && !can && arg >= 0 && !ecu.legacyTests.isEmpty()) {
                TreeSet<Integer> ids = new TreeSet<>();
                for (int[] test : ecu.legacyTests) {
                    ids.add(test[0]);
                }
                if (arg == 0) {
                    out.add(cat(new int[]{0x46, 0, 0xFF}, support(ids, 0)));
                }
                for (int[] test : ecu.legacyTests) {
                    if (test[0] == arg) {
                        out.add(cat(new int[]{0x46, arg, test[1]}, cat(u16(test[2]), u16(test[3]))));
                    }
                }
            }
            return out;
        }

        private List<int[]> info(int item, List<String> values) {
            int width = item == 0x02 ? 17 : item == 0x04 ? 16 : 20;
            List<Integer> data = new ArrayList<>();
            for (String v : values) {
                byte[] bytes = v.getBytes(StandardCharsets.US_ASCII);
                for (int i = 0; i < width; i++) {
                    data.add(i < bytes.length ? bytes[i] & 0xFF : 0);
                }
            }
            List<int[]> out = new ArrayList<>();
            if (can) {
                int[] payload = new int[3 + data.size()];
                payload[0] = 0x49;
                payload[1] = item;
                payload[2] = values.size();
                for (int i = 0; i < data.size(); i++) {
                    payload[3 + i] = data.get(i);
                }
                out.add(payload);
                return out;
            }
            if (item == 0x02) {
                data.addAll(0, Arrays.asList(0, 0, 0));   // K-line VIN is padded to five full messages
            }
            for (int i = 0; i < data.size(); i += 4) {
                int[] payload = new int[7];
                payload[0] = 0x49;
                payload[1] = item;
                payload[2] = i / 4 + 1;
                for (int j = 0; j < 4 && i + j < data.size(); j++) {
                    payload[3 + j] = data.get(i + j);
                }
                out.add(payload);
            }
            return out;
        }

        private static int[] cat(int[] a, int[] b) {
            int[] r = Arrays.copyOf(a, a.length + b.length);
            System.arraycopy(b, 0, r, a.length, b.length);
            return r;
        }

        /** Format one payload the way an ELM327 prints it with headers on. */
        List<String> frames(int address, int[] payload) {
            List<String> out = new ArrayList<>();
            if (!can) {
                int[] head = spec.protocol == 3 ? new int[]{0x48, 0x6B, address}
                        : new int[]{0x80 | payload.length, 0xF1, address};
                int[] body = cat(head, payload);
                int sum = 0;
                for (int b : body) {
                    sum += b;
                }
                out.add(hex(cat(body, new int[]{sum & 0xFF})));
                return out;
            }
            String prefix = String.format(Locale.ROOT, "%03X ", address);
            if (payload.length <= 7) {
                int[] f = new int[8];
                f[0] = payload.length;
                System.arraycopy(payload, 0, f, 1, payload.length);
                out.add(prefix + hex(f));
                return out;
            }
            int[] first = new int[8];
            first[0] = 0x10 | (payload.length >> 8);
            first[1] = payload.length & 0xFF;
            System.arraycopy(payload, 0, first, 2, 6);
            out.add(prefix + hex(first));
            int n = 1;
            for (int i = 6; i < payload.length; i += 7, n++) {
                int[] f = new int[8];
                f[0] = 0x20 | (n & 0x0F);
                for (int j = 0; j < 7 && i + j < payload.length; j++) {
                    f[1 + j] = payload[i + j];
                }
                out.add(prefix + hex(f));
            }
            return out;
        }

        private static String hex(int[] values) {
            StringBuilder sb = new StringBuilder();
            for (int v : values) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(String.format(Locale.ROOT, "%02X", v));
            }
            return sb.toString();
        }
    }

    /** Speaks the ELM327 text protocol, including echo until ATE0. */
    public static final class SimTransport implements Transport {
        private final Car car;
        private final String name;
        private boolean echo = true;
        private int protocol = 0;
        private StringBuilder input = new StringBuilder();
        private StringBuilder output = new StringBuilder();
        public String lastCommand = "";
        public final List<String> history = new ArrayList<>();

        public SimTransport(String carKey, boolean jitter) {
            // the generic "other" profile has no car of its own; demonstrate it with the CAN one
            CarSpec spec = buildCars().get("other".equals(carKey) ? "toyota" : carKey);
            if (spec == null) {
                throw new IllegalArgumentException("No simulated car '" + carKey + "'");
            }
            this.car = new Car(spec, jitter);
            this.name = carKey;
        }

        public Ecu ecu(int address) {
            return car.spec.ecus.get(address);
        }

        @Override
        public String description() {
            return "SIMULATOR (" + name + ")";
        }

        @Override
        public boolean isSimulated() {
            return true;
        }

        @Override
        public synchronized void write(byte[] data) {
            input.append(new String(data, StandardCharsets.US_ASCII));
            int cr;
            while ((cr = input.indexOf("\r")) >= 0) {
                String line = input.substring(0, cr);
                input.delete(0, cr + 1);
                String command = line.replace(" ", "").toUpperCase(Locale.ROOT);
                if (command.isEmpty()) {
                    command = lastCommand;   // like a real ELM327
                }
                lastCommand = command;
                history.add(command);
                List<String> reply = handle(command);
                if (echo && !command.isEmpty()) {
                    reply.add(0, command);
                }
                output.append(String.join("\r", reply)).append("\r\r>");
            }
        }

        @Override
        public synchronized byte[] read(int timeoutMs) {
            byte[] out = output.toString().getBytes(StandardCharsets.US_ASCII);
            output = new StringBuilder();
            return out;
        }

        @Override
        public void close() {
        }

        private List<String> handle(String command) {
            List<String> reply = new ArrayList<>();
            if (command.isEmpty()) {
                return reply;
            }
            if (command.startsWith("AT")) {
                return at(command.substring(2));
            }
            if (command.startsWith("ST")) {
                reply.add("?");
                return reply;
            }
            if (!command.matches("([0-9A-F]{2})+")) {
                reply.add("?");
                return reply;
            }
            int[] request = new int[command.length() / 2];
            for (int i = 0; i < request.length; i++) {
                request[i] = Integer.parseInt(command.substring(2 * i, 2 * i + 2), 16);
            }
            if (protocol != 0 && protocol != car.spec.protocol) {
                reply.add(protocol < 6 ? "BUS INIT: ...ERROR" : "UNABLE TO CONNECT");
                return reply;
            }
            for (Map.Entry<Integer, Ecu> e : car.spec.ecus.entrySet()) {
                for (int[] payload : car.answer(e.getValue(), request)) {
                    reply.addAll(car.frames(e.getKey(), payload));
                }
            }
            if (reply.isEmpty()) {
                reply.add("NO DATA");
            }
            return reply;
        }

        private List<String> at(String arg) {
            List<String> reply = new ArrayList<>();
            if (arg.equals("Z") || arg.equals("I")) {
                if (arg.equals("Z")) {
                    echo = true;
                    protocol = 0;
                }
                reply.add("ELM327 v2.3");
                return reply;
            }
            if (arg.equals("E0")) {
                echo = false;
            } else if (arg.equals("RV")) {
                reply.add(car.spec.voltage);
                return reply;
            } else if (arg.equals("@1")) {
                reply.add("OBDII to RS232 Interpreter");
                return reply;
            } else if (arg.equals("DPN")) {
                int number = protocol != 0 ? protocol : car.spec.protocol;
                reply.add((protocol == 0 ? "A" : "") + Integer.toHexString(number).toUpperCase(Locale.ROOT));
                return reply;
            } else if (arg.equals("DP")) {
                reply.add(Elm327.PROTOCOL_NAMES.get(car.spec.protocol));
                return reply;
            } else if (arg.equals("KW")) {
                reply.add("1:08 2:08");
                return reply;
            } else if (arg.startsWith("SP")) {
                protocol = Integer.parseInt(arg.substring(2), 16);
            }
            reply.add("OK");
            return reply;
        }
    }
}
