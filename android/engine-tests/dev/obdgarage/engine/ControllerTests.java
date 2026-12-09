package dev.obdgarage.engine;

import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Tests of the background worker, using the simulator. */
final class ControllerTests {
    private ControllerTests() {
    }

    static final class Harness {
        final LinkedBlockingQueue<Object[]> events = new LinkedBlockingQueue<>();
        final Controller controller = new Controller((n, p) -> events.add(new Object[]{n, p}));
        Simulator.SimTransport lastLink;

        Controller.TransportFactory sim(String car) {
            return () -> {
                lastLink = new Simulator.SimTransport(car, true);
                return lastLink;
            };
        }

        Object next(String name) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 30000;
            while (System.currentTimeMillis() < deadline) {
                Object[] e = events.poll(200, TimeUnit.MILLISECONDS);
                if (e != null && name.equals(e[0])) {
                    return e[1];
                }
            }
            throw new AssertionError("no '" + name + "' event within 30 s");
        }

        Controller.Connected connect(String car) throws InterruptedException {
            controller.connect(sim(car), car);
            return (Controller.Connected) next("connected");
        }

        void drain() {
            events.clear();
        }

        void done() {
            controller.shutdown();
        }
    }

    static void register() {
        EngineTests.test("connect and live samples", () -> {
            Harness h = new Harness();
            try {
                Controller.Connected info = h.connect("toyota");
                EngineTests.equal("ISO 15765 CAN 11-bit 500k", info.protocol, "protocol");
                EngineTests.equal("[7E8, 7E9]", info.ecus.toString(), "modules");
                EngineTests.check(info.simulated, "simulated flag");
                EngineTests.check(info.keys.contains("rpm"), "rpm tile");
                EngineTests.equal(Controller.BATTERY, info.keys.get(info.keys.size() - 1), "battery last");
                for (int i = 0; i < 3; i++) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> sample = (Map<String, Object>) h.next("sample");
                    double rpm = (Double) sample.get("rpm");
                    EngineTests.check(rpm > 400 && rpm < 900, "rpm " + rpm);
                }
            } finally {
                h.done();
            }
        });
        EngineTests.test("K-line car exposes only what it supports", () -> {
            Harness h = new Harness();
            try {
                Controller.Connected info = h.connect("honda");
                EngineTests.check(info.keys.contains("map"), "map");
                EngineTests.check(!info.keys.contains("maf"), "no maf on the Civic");
            } finally {
                h.done();
            }
        });
        EngineTests.test("failed connection reports an error and the worker survives", () -> {
            Harness h = new Harness();
            try {
                h.controller.connect(() -> {
                    throw new TransportException("nothing there");
                }, "audi");
                Controller.ErrorInfo error = (Controller.ErrorInfo) h.next("error");
                EngineTests.equal("connected", error.job, "job");
                h.next("disconnected");
                h.connect("audi");
            } finally {
                h.done();
            }
        });
        EngineTests.test("commands before connecting are refused politely", () -> {
            Harness h = new Harness();
            try {
                h.controller.readDtcs();
                EngineTests.check(((String) h.next("notice")).contains("Connect"), "notice");
            } finally {
                h.done();
            }
        });
        EngineTests.test("disconnect stops the samples", () -> {
            Harness h = new Harness();
            try {
                h.connect("audi");
                h.next("sample");
                h.controller.disconnect();
                h.next("disconnected");
                h.drain();
                Thread.sleep(700);
                for (Object[] e : h.events) {
                    EngineTests.check(!"sample".equals(e[0]), "sample after disconnect");
                }
            } finally {
                h.done();
            }
        });
        EngineTests.test("read codes while polling", () -> {
            Harness h = new Harness();
            try {
                h.connect("audi");
                h.controller.readDtcs();
                @SuppressWarnings("unchecked")
                Map<String, Map<String, java.util.List<String>>> codes =
                        (Map<String, Map<String, java.util.List<String>>>) h.next("dtcs");
                EngineTests.equal("[P0171, P1297]", codes.get("stored").get("10").toString(), "stored");
                h.next("sample");   // polling resumed afterwards
            } finally {
                h.done();
            }
        });
        EngineTests.test("clear is refused while the engine runs and the connection survives", () -> {
            Harness h = new Harness();
            try {
                h.connect("audi");
                h.controller.clearCodes();
                EngineTests.check(((String) h.next("notice")).contains("Stop the engine"), "notice");
                h.next("sample");
            } finally {
                h.done();
            }
        });
        EngineTests.test("clear works when the engine is stopped", () -> {
            Harness h = new Harness();
            try {
                h.connect("audi");
                h.lastLink.ecu(0x10).pids.put(0x0C, new int[]{0, 0});
                h.controller.clearCodes();
                EngineTests.equal(Boolean.TRUE, h.next("cleared"), "accepted");
                EngineTests.equal(1, java.util.Collections.frequency(h.lastLink.history, "04"), "04 sent once");
                EngineTests.equal("ATI", h.lastLink.lastCommand, "buffer not left repeatable");
            } finally {
                h.done();
            }
        });
        EngineTests.test("scan through the worker, live data carries on", () -> {
            Harness h = new Harness();
            try {
                h.connect("honda");
                h.controller.scan();
                Scan.Result result = (Scan.Result) h.next("scan");
                EngineTests.equal("[P1259]", result.dtcs.get("pending").get("10").toString(), "pending");
                h.next("sample");
            } finally {
                h.done();
            }
        });
        EngineTests.test("pause and resume", () -> {
            Harness h = new Harness();
            try {
                h.connect("audi");
                h.next("sample");
                h.controller.setPolling(false);
                EngineTests.equal(Boolean.FALSE, h.next("polling"), "paused");
                h.drain();
                Thread.sleep(700);
                for (Object[] e : h.events) {
                    EngineTests.check(!"sample".equals(e[0]), "sample while paused");
                }
                h.controller.setPolling(true);
                EngineTests.equal(Boolean.TRUE, h.next("polling"), "resumed");
                h.next("sample");
            } finally {
                h.done();
            }
        });
        EngineTests.test("adapter test works without a car", () -> {
            Harness h = new Harness();
            try {
                h.controller.probeAdapter(h.sim("toyota"));
                Elm327.AdapterInfo info = (Elm327.AdapterInfo) h.next("adapter");
                EngineTests.equal("ELM327 v2.3", info.version, "version");
            } finally {
                h.done();
            }
        });
    }
}
