package dev.obdgarage.engine;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Values calculated from or taken out of readings, and the trip totals. */
final class DerivedTests {
    private DerivedTests() {
    }

    static void register() {
        EngineTests.test("derived: lambda and rear O2 come out of the sensor text", () -> {
            Object wide = Pids.decode(0x34, new int[]{0x80, 0x00, 0x80, 0x00});
            EngineTests.equal(1.0, Derived.convert(Derived.LAMBDA, wide), "lambda");
            Object rear = Pids.decode(0x15, new int[]{90, 255});
            EngineTests.equal(0.45, Derived.convert(Derived.O2_REAR, rear), "volts");
        });
        EngineTests.test("derived: fuel flow from air flow", () -> {
            double idle = Derived.litresPerHour(2.5, 1.0);     // the Audi at warm idle
            EngineTests.check(idle > 0.75 && idle < 0.9, "idle litres per hour " + idle);
            EngineTests.check(Derived.litresPerHour(2.5, 2.0) < idle, "lean mixture uses less");
            EngineTests.equal(idle, Derived.litresPerHour(2.5, null), "no lambda: assume 1");
        });
        EngineTests.test("trip: totals ignore gaps", () -> {
            Trip trip = new Trip();
            Map<String, Double> latest = new HashMap<>();
            latest.put("speed", 72.0);
            latest.put(Derived.FUEL_LH, 5.4);
            for (int second = 0; second <= 100; second++) {
                trip.add(second * 1000L, latest);
            }
            EngineTests.check(Math.abs(trip.km() - 2.0) < 0.01, "km " + trip.km());
            EngineTests.check(Math.abs(trip.litres() - 0.15) < 0.001, "litres " + trip.litres());
            trip.add(3_600_000L, latest);                      // the app was away for an hour
            EngineTests.check(Math.abs(trip.km() - 2.0) < 0.01, "gap not counted " + trip.km());
            EngineTests.check(trip.summary().contains("7.5 L/100 km"), trip.summary());
        });
        EngineTests.test("controller: the new tiles appear and the graphed one is read more often", () -> {
            ControllerTests.Harness h = new ControllerTests.Harness();
            try {
                Controller.Connected info = h.connect("audi");
                for (String key : new String[]{Derived.LAMBDA, Derived.O2_REAR, Derived.FUEL_LH,
                        Derived.FUEL_L100}) {
                    EngineTests.check(info.keys.contains(key), key + " in " + info.keys);
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> sample = (Map<String, Object>) h.next("sample");
                EngineTests.equal(1.0, sample.get(Derived.LAMBDA), "lambda");
                EngineTests.check((Double) sample.get(Derived.FUEL_LH) > 0, "fuel flow");
                h.controller.setFocus(Derived.O2_REAR);
                for (int i = 0; i < 5; i++) {
                    h.next("sample");
                }
                List<String> sent = h.lastLink.history;
                int from = sent.lastIndexOf("010C");
                List<String> round = sent.subList(from, sent.size());
                int rear = java.util.Collections.frequency(round, "0115");
                int other = java.util.Collections.frequency(round, "010D");
                EngineTests.check(rear > other, "rear " + rear + " vs speed " + other + " " + round);
            } finally {
                h.done();
            }
        });
        EngineTests.test("a simulator session neither records nor pushes out real car logs", () -> {
            java.io.File folder = java.nio.file.Files.createTempDirectory("obd-keep").toFile();
            TrafficLog log = new TrafficLog(folder, 2, 10000);
            log.startSession("real car one");
            log.line(">> 03");
            log.startSession("real car two");
            long size = log.sessions().get(1).length();
            ControllerTests.Harness h = new ControllerTests.Harness();
            h.controller.setTrafficLog(log);
            try {
                h.connect("audi");
                h.next("sample");
                h.controller.readDtcs();
                h.next("dtcs");
                h.controller.disconnect();
                h.next("disconnected");
            } finally {
                h.done();
            }
            EngineTests.equal(2, log.sessions().size(), "both real logs still there");
            EngineTests.equal(size, log.sessions().get(1).length(), "nothing appended to the last one");
        });
        EngineTests.test("report names what it cannot decode", () -> {
            Scan.Result r = new Scan.Result();
            r.title = "t";
            r.link = "x";
            r.time = "2026-12-11T08:00:00";
            r.supported.put("10", new java.util.TreeSet<>(java.util.Arrays.asList(0x0C, 0x20, 0x7F)));
            r.dtcs.put("stored", null);
            EngineTests.check(Scan.toMarkdown(r).contains("cannot decode yet: 0x7F"), "listed");
        });
    }
}
