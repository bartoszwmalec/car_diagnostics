package dev.obdgarage.engine;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Replays what the real 2003 Audi did: a new session is refused while the old one is alive. */
final class AudiSessionTests {
    private AudiSessionTests() {
    }

    /** A K-line car that ignores a new connection request for a while after a session is dropped. */
    static final class StrictKLine implements Transport {
        final Simulator.SimTransport car = new Simulator.SimTransport("audi", false);
        final List<String> sent = new ArrayList<>();
        long holdMs = 800;
        long refuseUntil;
        boolean session;
        private String canned;

        @Override
        public String description() {
            return "strict K-line";
        }

        @Override
        public void write(byte[] data) {
            String command = new String(data, StandardCharsets.US_ASCII).trim();
            sent.add(command);
            if ((command.equals("ATZ") || command.equals("ATPC")) && session) {
                session = false;
                refuseUntil = System.currentTimeMillis() + holdMs;
            }
            boolean request = command.matches("[0-9A-F]+");
            if (request && !session && System.currentTimeMillis() < refuseUntil) {
                canned = "BUS INIT: ...ERROR\r\r>";
                return;
            }
            car.write(data);
            if (command.equals("0100")) {
                byte[] reply = car.read(0);
                String text = new String(reply, StandardCharsets.US_ASCII);
                session = session || text.contains("41 00");
                canned = text;
            }
        }

        @Override
        public byte[] read(int timeoutMs) {
            if (canned != null) {
                byte[] out = canned.getBytes(StandardCharsets.US_ASCII);
                canned = null;
                return out;
            }
            return car.read(timeoutMs);
        }

        @Override
        public void close() {
        }
    }

    private static Elm327 connected(StrictKLine link) throws Exception {
        Elm327 elm = new Elm327(link, false, null);
        elm.setRestMs(1000);
        elm.initialize();
        elm.connect(Cars.ALL.get("audi").protocols, null);
        return elm;
    }

    static void register() {
        EngineTests.test("audi: a full scan runs on the open connection without resetting the adapter", () -> {
            StrictKLine link = new StrictKLine();
            Elm327 elm = connected(link);
            int before = link.sent.size();
            Scan.Result result = Scan.run(elm, Cars.ALL.get("audi"), null);
            List<String> during = link.sent.subList(before, link.sent.size());
            EngineTests.check(!during.contains("ATZ") && !during.contains("ATPC"), "adapter was reset: " + during);
            EngineTests.equal(0, result.errors.size(), "errors " + result.errors);
            EngineTests.equal("[P0171, P1297]", result.dtcs.get("stored").get("10").toString(), "codes");
        });
        EngineTests.test("audi: if the open session is really gone, wait and reconnect", () -> {
            StrictKLine link = new StrictKLine();
            Elm327 elm = connected(link);
            int protocol = elm.protocol();
            link.session = false;                                       // the car dropped it
            link.refuseUntil = System.currentTimeMillis() + 800;
            Scan.Result result = Scan.run(elm, Cars.ALL.get("audi"), null);
            EngineTests.equal(protocol, result.protocolNumber, "same protocol again");
            EngineTests.equal(0, result.errors.size(), "errors " + result.errors);
        });
        EngineTests.test("audi: connecting while the car still holds an old session succeeds", () -> {
            StrictKLine link = new StrictKLine();
            link.refuseUntil = System.currentTimeMillis() + 700;
            Elm327 elm = new Elm327(link, false, null);
            elm.setRestMs(900);
            elm.initialize();
            List<String> said = new ArrayList<>();
            elm.connect(Cars.ALL.get("audi").protocols, said::add);
            EngineTests.check(elm.protocol() > 0, "connected");
        });
        EngineTests.test("audi: the real replies from the car decode", () -> {
            List<Elm327.Message> stored = Elm327.parseFrames(
                    Arrays.asList("87 F1 10 43 04 20 00 00 00 00 EF"), 4);
            EngineTests.equal("[P0420]", Dtc.parsePayload(stored.get(0).data, false).toString(), "stored code");
            Monitors.Status status = Monitors.decode(Elm327.parseFrames(
                    Arrays.asList("86 F1 10 41 01 01 07 6D 00 3E"), 4).get(0).data, 2);
            EngineTests.check(!status.mil, "light off");
            EngineTests.equal(1, status.dtcCount, "one code");
            int[] bitmap = Elm327.parseFrames(Arrays.asList("86 F1 10 41 20 80 00 10 00 78"), 4).get(0).data;
            EngineTests.equal("[33, 52]", Pids.parseSupportBitmap(0x20, bitmap, 2).toString(), "0x21 and 0x34");
            boolean permanentRefused = Elm327.parseFrames(Arrays.asList("83 F1 10 7F 0A 11 1E"), 4)
                    .get(0).data[0] == 0x7F;
            EngineTests.check(permanentRefused, "mode 0A refused by the car");
            Scan.Result result = new Scan.Result();
            Map<String, List<String>> codes = new java.util.TreeMap<>();
            codes.put("10", Arrays.asList("P0420"));
            result.dtcs.put("stored", codes);
            result.dtcs.put("pending", new java.util.TreeMap<>());
            StringBuilder text = new StringBuilder();
            for (Scan.Finding f : Scan.interpret(result, Cars.ALL.get("audi"))) {
                text.append(f.text);
            }
            EngineTests.check(text.toString().contains("exhaust leaks"), "catalyst advice");
        });
        EngineTests.test("audi: scan through the app's worker after connecting", () -> {
            ControllerTests.Harness h = new ControllerTests.Harness();
            try {
                final StrictKLine link = new StrictKLine();
                link.holdMs = 5000;
                h.controller.connect(() -> link, "audi");
                h.next("connected");
                h.next("sample");
                h.controller.scan();
                Scan.Result result = (Scan.Result) h.next("scan");
                EngineTests.equal(0, result.errors.size(), "errors " + result.errors);
                h.next("sample");
            } finally {
                h.done();
            }
        });
    }
}
