package dev.obdgarage.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Tests of the OBD engine with no hardware and no Android. Run with run-engine-tests.cmd. */
public final class EngineTests {
    private static int passed;
    private static final List<String> failures = new ArrayList<>();

    interface Body {
        void run() throws Exception;
    }

    static void test(String name, Body body) {
        try {
            body.run();
            passed++;
            System.out.println("  ok    " + name);
        } catch (Throwable t) {
            failures.add(name);
            System.out.println("  FAIL  " + name + "  ->  " + t);
            t.printStackTrace(System.out);
        }
    }

    static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    static void equal(Object expected, Object actual, String what) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }

    static String allText(Scan.Result r) {
        StringBuilder sb = new StringBuilder();
        for (Scan.Finding f : r.findings) {
            sb.append(f.text).append(' ');
        }
        return sb.toString();
    }

    static Scan.Result scan(String key) throws Exception {
        Elm327 elm = new Elm327(new Simulator.SimTransport(key, false), false, null);
        try {
            return Scan.run(elm, Cars.ALL.get(key), s -> { });
        } finally {
            elm.close();
        }
    }

    static List<String> lines(String... s) {
        return new ArrayList<>(Arrays.asList(s));
    }

    public static void main(String[] args) {
        System.out.println("Decoding");
        test("dtc round trip", () -> {
            for (String code : new String[]{"P0171", "P1297", "C1234", "B0001", "U0100"}) {
                int[] raw = Dtc.encode(code);
                equal(code, Dtc.decodePair(raw[0], raw[1]), code);
            }
        });
        test("same code differs per make", () -> {
            check(Dtc.describe("P1297", "audi").contains("turbocharger"), "audi");
            check(Dtc.describe("P1297", "honda").contains("load detector"), "honda");
        });
        test("pid values", () -> {
            equal(1726.0, Pids.decode(0x0C, new int[]{0x1A, 0xF8}), "rpm");
            equal(90.0, Pids.decode(0x05, new int[]{130}), "coolant");
            check(Pids.decode(0x0C, new int[]{0x1A}) == null, "short data");
            equal("840", Pids.format(840.0), "format");
            equal("14.1", Pids.format(14.1), "format decimal");
        });
        test("readiness", () -> {
            Monitors.Status s = Monitors.decode(new int[]{0x82, 0x07, 0x65, 0x04}, 0);
            check(s.mil, "mil");
            equal(2, s.dtcCount, "count");
            equal(Boolean.FALSE, s.monitors.get("Evaporative system"), "evap");
            equal(Boolean.TRUE, s.monitors.get("Catalyst"), "catalyst");
        });
        test("CAN multi-frame and padding", () -> {
            List<Elm327.Message> m = Elm327.parseFrames(lines("7E8 10 14 49 02 01 41 42 43",
                    "7E8 21 44 45 46 47 48 49 4A", "7E8 22 4B 4C 4D 4E 4F 50 51", "SEARCHING..."), 6);
            equal(1, m.size(), "messages");
            StringBuilder vin = new StringBuilder();
            for (int i = 3; i < m.get(0).data.length; i++) {
                vin.append((char) m.get(0).data[i]);
            }
            equal("ABCDEFGHIJKLMNOPQ", vin.toString(), "vin");
        });
        test("K-line headers", () -> {
            equal(Arrays.toString(new int[]{0x41, 0x0C, 0x1A, 0xF8}),
                    Arrays.toString(Elm327.parseFrames(lines("48 6B 10 41 0C 1A F8 22"), 3).get(0).data), "iso");
            equal(Arrays.toString(new int[]{0x41, 0x0C, 0x1A, 0xF8}),
                    Arrays.toString(Elm327.parseFrames(lines("80 F1 10 04 41 0C 1A F8 22"), 5).get(0).data), "kwp");
        });
        test("mode 06 signed and scaled", () -> {
            List<Mode06.Result> r = Mode06.parse(new int[]{0x46, 0x01, 0x01, 0x0B, 0x01, 0xC2, 0x00, 0x00, 0x03, 0xE8},
                    "7E8");
            equal(1, r.size(), "records");
            equal(0.45, r.get(0).value, "value");
            equal(1.0, r.get(0).max, "max");
            check(r.get(0).passed, "passed");
        });

        System.out.println("Scans (simulator)");
        test("audi", () -> {
            Scan.Result r = scan("audi");
            equal(5, r.protocolNumber, "protocol");
            equal(Arrays.asList("P0171", "P1297"), r.dtcs.get("stored").get("10"), "stored");
            check(r.dtcs.get("permanent") == null, "permanent unanswered");
            equal("P0171", r.freezeFrame.get("10").dtc, "freeze");
            check(allText(r).contains("boost leaks"), "weak spot");
            check(allText(r).contains("lean"), "fuel trim");
            equal(0, r.errors.size(), "errors " + r.errors);
        });
        test("honda", () -> {
            Scan.Result r = scan("honda");
            equal(3, r.protocolNumber, "protocol");
            equal("SIMHONDA000000001", r.vehicle.get("10").get("vin").get(0), "vin");
            equal(Arrays.asList("P1259"), r.dtcs.get("pending").get("10"), "pending");
            check(allText(r).contains("cleared recently"), "cleared recently");
            check(r.mode06 == null, "mode 06 is CAN only");
        });
        test("toyota", () -> {
            Scan.Result r = scan("toyota");
            equal(6, r.protocolNumber, "protocol");
            equal("[7E8, 7E9]", r.supported.keySet().toString(), "modules");
            equal("SIMTOYOTA00000001", r.vehicle.get("7E8").get("vin").get(0), "vin");
            equal("ECM-EngineControl", r.vehicle.get("7E8").get("ecu_name").get(0), "name");
            equal(4, r.mode06.size(), "mode 06");
            for (Mode06.Result t : r.mode06) {
                check(t.passed, "test passed " + t.monitor);
            }
            for (Scan.Finding f : r.findings) {
                check(!f.severity.equals("bad"), "unexpected fault finding: " + f.text);
            }
        });
        test("report text is marked simulated and file name too", () -> {
            Scan.Result r = scan("toyota");
            check(Scan.toMarkdown(r).contains("SIMULATED"), "marker");
            check(Scan.fileName(r).endsWith("-SIM.md"), "file name " + Scan.fileName(r));
        });
        test("wrong protocol list falls back to automatic search", () -> {
            Elm327 elm = new Elm327(new Simulator.SimTransport("honda", false), false, null);
            elm.initialize();
            equal(3, elm.connect(new int[]{6, 5}, null), "protocol");
        });
        test("unreadable codes are never reported as clean", () -> {
            Scan.Result r = new Scan.Result();
            r.dtcs.put("stored", null);
            r.dtcs.put("pending", null);
            Scan.Result copy = r;
            StringBuilder text = new StringBuilder();
            for (Scan.Finding f : Scan.interpret(copy, Cars.ALL.get("audi"))) {
                text.append(f.text);
            }
            check(text.toString().contains("could not be read"), "warning");
            check(!text.toString().contains("No fault codes"), "no false all-clear");
        });

        System.out.println("Adapter");
        test("probe", () -> {
            Elm327.AdapterInfo info = new Elm327(new Simulator.SimTransport("toyota", false), false, null).probe();
            equal("ELM327 v2.3", info.version, "version");
            check(info.stn == null, "not STN");
            for (String[] p : info.probes) {
                equal("ok", p[2], p[0]);
            }
        });
        test("silent adapter gives a helpful error", () -> {
            Transport silent = new Transport() {
                public String description() {
                    return "silent";
                }

                public void write(byte[] d) {
                }

                public byte[] read(int t) {
                    return new byte[0];
                }

                public void close() {
                }
            };
            try {
                new Elm327(silent, false, null).wake();
                throw new AssertionError("should have failed");
            } catch (ElmException e) {
                check(e.getMessage().contains("Unplug"), e.getMessage());
            }
        });
        test("clear request is never left repeatable", () -> {
            Simulator.SimTransport link = new Simulator.SimTransport("audi", false);
            Elm327 elm = new Elm327(link, false, null);
            elm.initialize();
            elm.connect(new int[]{5}, null);
            check(!elm.request("04").isEmpty(), "clear accepted");
            equal("ATI", link.lastCommand, "last command after clear");
            elm.wake();
            elm.close();
            equal(1, java.util.Collections.frequency(link.history, "04"), "04 sent once");
            equal("ATI", link.lastCommand, "last command at the end");
        });
        test("private addresses only", () -> {
            check(AddressRules.isPrivateIPv4("192.168.0.10"), "192.168.0.10");
            check(AddressRules.isPrivateIPv4("10.0.0.5"), "10.0.0.5");
            check(AddressRules.isPrivateIPv4("172.16.4.4"), "172.16.4.4");
            check(!AddressRules.isPrivateIPv4("172.32.0.1"), "172.32.0.1");
            check(!AddressRules.isPrivateIPv4("8.8.8.8"), "8.8.8.8");
            check(!AddressRules.isPrivateIPv4("example.com"), "hostname");
            check(!AddressRules.isPrivateIPv4("192.168.0.256"), "bad octet");
            try {
                AddressRules.requirePrivate("1.1.1.1");
                throw new AssertionError("should refuse");
            } catch (TransportException expected) {
                check(expected.getMessage().contains("Refusing"), "message");
            }
        });

        System.out.println("Controller");
        ControllerTests.register();

        System.out.println("Fault-code headline and raw traffic log");
        TrafficTests.register();

        System.out.println("Car detection and extra data");
        DiscoveryTests.register();

        System.out.println("Status light");
        LinkStateTests.register();

        System.out.println("Audi session (replay of the real car)");
        AudiSessionTests.register();

        System.out.println("Calculated values and trip");
        DerivedTests.register();

        System.out.println("Privacy (project files)");
        PrivacyTests.register();

        System.out.println();
        System.out.println(passed + " passed, " + failures.size() + " failed");
        if (!failures.isEmpty()) {
            System.out.println("FAILED: " + failures);
            System.exit(1);
        }
    }

    static Map<String, Object> unused() {
        return null;
    }
}
