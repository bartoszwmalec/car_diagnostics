package dev.obdgarage.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Car detection, the extra data, retries and reconnecting. */
final class DiscoveryTests {
    private DiscoveryTests() {
    }

    private static Discovery.Identity identify(String sim) throws Exception {
        Elm327 elm = new Elm327(new Simulator.SimTransport(sim, false), false, null);
        try {
            return Discovery.identify(elm, new HashMap<>(), null);
        } finally {
            elm.close();
        }
    }

    private static Discovery.Identity with(int protocol, String vin, boolean maf, boolean map) {
        Discovery.Identity id = new Discovery.Identity();
        id.protocol = protocol;
        id.vin = vin;
        id.maker = Discovery.makerOf(vin);
        id.hasMaf = maf;
        id.hasMap = map;
        Discovery.match(id, new HashMap<>());
        return id;
    }

    private static Scan.Result scan(String key) throws Exception {
        Elm327 elm = new Elm327(new Simulator.SimTransport(key, false), false, null);
        try {
            return Scan.run(elm, Cars.ALL.get(key), null);
        } finally {
            elm.close();
        }
    }

    static void register() {
        EngineTests.test("VIN decides the make", () -> {
            EngineTests.equal("audi", with(5, "WAUZZZ8E03A000000", true, false).match, "audi");
            EngineTests.equal("VIN", with(5, "WAUZZZ8E03A000000", true, false).confidence, "confidence");
            EngineTests.equal("toyota", with(6, "JTMBFREV10D000000", true, false).match, "toyota");
            EngineTests.equal("honda", with(3, "SHHEP23600U000000", false, true).match, "honda");
            Discovery.Identity bmw = with(6, "WBA3A5C50CF000000", true, true);
            EngineTests.equal("other", bmw.match, "unknown profile");
            EngineTests.check(bmw.reason.contains("BMW"), bmw.reason);
            EngineTests.equal("Germany", Discovery.regionOf("WAUZZZ8E03A000000"), "region");
            EngineTests.equal("2003", Discovery.modelYearOf("WAUZZZ8E03A000000"), "year");
        });
        EngineTests.test("without a VIN the guess is labelled, and CAN alone proves nothing", () -> {
            Discovery.Identity honda = with(3, null, false, true);
            EngineTests.equal("honda", honda.match, "civic-like");
            EngineTests.equal("likely", honda.confidence, "labelled as a guess");
            EngineTests.equal("audi", with(5, null, true, false).match, "a4-like");
            EngineTests.equal("other", with(6, null, true, false).match, "CAN");
            EngineTests.equal("unknown", with(6, null, true, false).confidence, "CAN confidence");
            EngineTests.equal("other", with(3, null, true, false).match, "odd combination");
        });
        EngineTests.test("detects the three simulated cars and collects their identity", () -> {
            Discovery.Identity honda = identify("honda");
            EngineTests.equal("honda", honda.match, "honda");
            EngineTests.equal("[SIM-HONDA-D16]", honda.calibrationIds.toString(), "software id");
            EngineTests.equal("[bank 1 sensor 1, bank 1 sensor 2]", honda.oxygenSensors.toString(), "sensors");
            EngineTests.equal("1:08 2:08", honda.keyWords, "key words");
            EngineTests.equal("audi", identify("audi").match, "audi");
            Discovery.Identity toyota = identify("toyota");
            EngineTests.equal("other", toyota.match, "the simulated VIN names no maker");
            EngineTests.check(toyota.usage.contains("ignition cycles 1043"), toyota.usage.toString());
            EngineTests.check(toyota.toText().contains("SIMTOYOTA00000001"), "VIN shown to the owner");
            EngineTests.check(honda.supported.size() > 10, "values counted");
        });
        EngineTests.test("a confirmed car is remembered by its electronics", () -> {
            Discovery.Identity first = identify("audi");
            Map<String, String> remembered = new HashMap<>();
            remembered.put(first.fingerprint(), "other");
            Discovery.Identity again = identify("audi");
            Discovery.match(again, remembered);
            EngineTests.equal("other", again.match, "owner's answer wins");
            EngineTests.equal("remembered", again.confidence, "confidence");
        });
        EngineTests.test("K-line scan reads the sensor tests and flags the failing one", () -> {
            Scan.Result r = scan("honda");
            EngineTests.equal(3, r.o2Tests.size(), "mode 05");
            EngineTests.equal(1, r.legacyTests.size(), "mode 06");
            EngineTests.equal("0.080 s", r.o2Tests.get(0).value, "switch time");
            StringBuilder text = new StringBuilder();
            for (Scan.Finding f : r.findings) {
                text.append(f.text);
            }
            EngineTests.check(text.toString().contains("O2 test outside limits"), text.toString());
            EngineTests.check(Scan.toMarkdown(r).contains("O2 sensor tests (mode 05)"), "report section");
            EngineTests.equal("1:08 2:08", r.keyWords, "key words");
        });
        EngineTests.test("new values decode", () -> {
            EngineTests.equal(0.0, Pids.decode(0x62, new int[]{125}), "torque");
            EngineTests.equal(100.0, Pids.decode(0x66, new int[]{1, 0x0C, 0x80}), "maf sensor");
            EngineTests.equal("none", Pids.decode(0x41, new int[]{0, 7, 0x65, 0}), "this drive cycle");
            EngineTests.check(Pids.decode(0x34, new int[]{0x80, 0, 0x80, 0}).toString().startsWith("lambda 1.000"),
                    "wideband");
        });
        EngineTests.test("an O2 voltage above the normal range is flagged", () -> {
            Scan.Result r = new Scan.Result();
            Map<String, Object> live = new java.util.LinkedHashMap<>();
            live.put("rpm", 1192.0);
            live.put("coolant", 32.0);
            live.put("o2_nb_2", "1.170 V, trim +9.4 %");   // seen on the real Civic
            r.live.put("0E", live);
            StringBuilder text = new StringBuilder();
            for (Scan.Finding f : Scan.interpret(r, Cars.ALL.get("honda"))) {
                text.append(f.text);
            }
            EngineTests.check(text.toString().contains("O2 sensor 2 reads 1.17 V"), text.toString());
            EngineTests.check(text.toString().contains("Scan again at about 80"), "warm reminder");
        });
        EngineTests.test("reports carry no Bluetooth address", () -> {
            Scan.Result r = scan("audi");
            r.link = "Bluetooth KONN (AA:BB:CC:DD:EE:FF)";
            String markdown = Scan.toMarkdown(r);
            EngineTests.check(markdown.contains("via Bluetooth KONN\n"), "name kept");
            EngineTests.check(!markdown.contains("AA:BB:CC"), "address removed");
            EngineTests.equal("x (address hidden) y", Scan.scrub("x AA:BB:CC:DD:EE:FF y"), "bare address");
        });
        EngineTests.test("a code request that stays silent once is asked again", () -> {
            final Simulator.SimTransport car = new Simulator.SimTransport("audi", false);
            final int[] asked = {0};
            Transport shy = new Transport() {
                private String swallowed;

                public String description() {
                    return "shy";
                }

                public void write(byte[] data) {
                    if (new String(data).equals("03\r") && ++asked[0] == 1) {
                        swallowed = "NO DATA\r\r>";
                        return;
                    }
                    car.write(data);
                }

                public byte[] read(int timeout) {
                    if (swallowed != null) {
                        byte[] out = swallowed.getBytes();
                        swallowed = null;
                        return out;
                    }
                    return car.read(timeout);
                }

                public void close() {
                }
            };
            Elm327 elm = new Elm327(shy, false, null);
            elm.initialize();
            elm.connect(new int[]{5}, null);
            // drain() would eat the canned reply, so it is only queued once the request is written
            Map<String, Map<String, List<String>>> codes = Scan.readDtcs(elm);
            EngineTests.equal(2, asked[0], "asked twice");
            EngineTests.equal("[P0171, P1297]", codes.get("stored").get("10").toString(), "read on retry");
        });
        EngineTests.test("controller detects the car without staying connected", () -> {
            ControllerTests.Harness h = new ControllerTests.Harness();
            try {
                h.controller.identify(h.sim("honda"), new HashMap<>());
                Discovery.Identity id = (Discovery.Identity) h.next("identity");
                EngineTests.equal("honda", id.match, "match");
                h.controller.readDtcs();
                EngineTests.check(((String) h.next("notice")).contains("Connect"), "not left connected");
            } finally {
                h.done();
            }
        });
        EngineTests.test("controller reconnects once after a lost link, then gives up", () -> {
            ControllerTests.Harness h = new ControllerTests.Harness();
            final List<Boolean> broken = new ArrayList<>();
            final int[] opened = {0};
            try {
                h.controller.connect(() -> {
                    opened[0]++;
                    final Simulator.SimTransport car = new Simulator.SimTransport("audi", false);
                    final int link = opened[0];
                    return new Transport() {
                        public String description() {
                            return "link " + link;
                        }

                        public void write(byte[] data) throws TransportException {
                            if (broken.size() >= link) {
                                throw new TransportException("Broken pipe");
                            }
                            car.write(data);
                        }

                        public byte[] read(int timeout) {
                            return car.read(timeout);
                        }

                        public void close() {
                        }
                    };
                }, "audi");
                h.next("connected");
                h.next("sample");
                broken.add(true);                 // the first link dies
                h.next("reconnecting");
                h.next("connected");
                h.next("sample");
                EngineTests.equal(2, opened[0], "one new link");
                broken.add(true);                 // the second dies before it is stable again
                h.next("disconnected");
                Thread.sleep(800);
                EngineTests.equal(2, opened[0], "no endless retrying");
            } finally {
                h.done();
            }
        });
    }
}
