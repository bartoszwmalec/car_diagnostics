package dev.obdgarage.engine;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The fault-code headline and the raw traffic log. */
final class TrafficTests {
    private TrafficTests() {
    }

    private static Map<String, List<String>> codes(String... c) {
        Map<String, List<String>> m = new TreeMap<>();
        m.put("10", new ArrayList<>(Arrays.asList(c)));
        return m;
    }

    private static Map<String, Map<String, List<String>>> dtcs(Map<String, List<String>> stored,
            Map<String, List<String>> pending, Map<String, List<String>> permanent) {
        Map<String, Map<String, List<String>>> m = new LinkedHashMap<>();
        m.put("stored", stored);
        m.put("pending", pending);
        m.put("permanent", permanent);
        return m;
    }

    private static File tempFolder() throws IOException {
        File dir = Files.createTempDirectory("obd-traffic").toFile();
        dir.deleteOnExit();
        return dir;
    }

    private static String latest(TrafficLog log) throws IOException {
        List<File> files = log.sessions();
        return new String(Files.readAllBytes(files.get(files.size() - 1).toPath()), StandardCharsets.UTF_8);
    }

    static void register() {
        EngineTests.test("headline: nothing answered is never an all-clear", () -> {
            // exactly what the 2005 Civic did on its first real test
            String headline = Scan.codesHeadline(dtcs(null, null, null));
            EngineTests.check(headline.contains("NOT"), headline);
            EngineTests.check(!headline.contains("No codes"), headline);
            EngineTests.check(Scan.codesHeadline(dtcs(codes(), null, null)).contains("NOT"), "pending missing");
            EngineTests.check(Scan.codesHeadline(dtcs(null, codes(), null)).contains("NOT"), "stored missing");
        });
        EngineTests.test("headline: normal cases", () -> {
            EngineTests.equal("No codes reported", Scan.codesHeadline(dtcs(codes(), codes(), null)),
                    "older car without a permanent list");
            EngineTests.equal("2 code(s) found",
                    Scan.codesHeadline(dtcs(codes("P0171", "P1297"), codes(), null)), "codes");
            EngineTests.check(Scan.codesHeadline(dtcs(codes("P0171"), null, null)).contains("may be more"),
                    "partial read");
        });
        EngineTests.test("traffic log records code requests and hides the VIN", () -> {
            TrafficLog log = new TrafficLog(tempFolder());
            log.startSession("test via Bluetooth KONN (AA:BB:CC:DD:EE:FF)");
            Elm327 elm = new Elm327(new Simulator.SimTransport("honda", false), false, null);
            elm.setTrace(log::line);
            Scan.run(elm, Cars.ALL.get("honda"), null);
            elm.close();
            String text = latest(log);
            EngineTests.check(text.contains(">> 03"), "stored codes request");
            EngineTests.check(text.contains(">> 07"), "pending codes request");
            EngineTests.check(text.contains("<< 48 6B 10 47 12 59"), "raw pending reply");
            EngineTests.check(text.contains("[VIN reply hidden]"), "VIN marker");
            EngineTests.check(!text.contains("48 6B 10 49 02"), "VIN bytes must not be stored");
            EngineTests.check(!text.contains("AA:BB:CC:DD:EE:FF"), "address must not be stored");
            EngineTests.check(text.contains("48 6B 10 49 04"), "other vehicle data stays");
        });
        EngineTests.test("traffic log hides a CAN multi-frame VIN too", () -> {
            TrafficLog log = new TrafficLog(tempFolder());
            log.startSession("test");
            log.line(">> 0902");
            log.line("<< 7E8 10 14 49 02 01 4A 54 4D");
            log.line("<< 7E8 21 44 45 46 47 48 49 4A");
            log.line("!! no complete answer within 12000 ms; received: 7E8 22 4B 4C 4D 4E\\r");
            log.line(">> 0904");
            log.line("<< 7E8 10 13 49 04 01 53 49 4D");
            String text = latest(log);
            EngineTests.check(!text.contains("4A 54 4D") && !text.contains("4B 4C 4D"), "VIN leaked: " + text);
            EngineTests.check(text.contains("49 04 01"), "calibration kept");
        });
        EngineTests.test("traffic log: quiet polling is kept only when something fails", () -> {
            TrafficLog log = new TrafficLog(tempFolder());
            log.startSession("test");
            log.setQuiet(true);
            for (int i = 0; i < 200; i++) {
                log.line(">> poll" + i);
            }
            EngineTests.check(!latest(log).contains("poll"), "quiet lines must not be written");
            log.problem("poll: Broken pipe");
            String text = latest(log);
            EngineTests.check(text.contains("poll199") && text.contains("poll160"), "recent context");
            EngineTests.check(!text.contains("poll159\n"), "only the last 40 lines");
            EngineTests.check(text.contains("!! poll: Broken pipe"), "reason");
        });
        EngineTests.test("traffic log: old sessions pruned, size capped, share fits, delete works", () -> {
            File folder = tempFolder();
            TrafficLog log = new TrafficLog(folder, 3, 2000);
            EngineTests.check(log.shareText(1000) == null, "empty");
            for (int i = 0; i < 5; i++) {
                log.startSession("session" + i);
            }
            EngineTests.equal(3, log.sessions().size(), "kept");
            for (int i = 0; i < 500; i++) {
                log.line("<< line " + i);
            }
            EngineTests.check(latest(log).contains("log is full"), "cap noted");
            EngineTests.check(latest(log).length() < 2600, "capped");
            String shared = log.shareText(600);
            EngineTests.check(shared.length() < 700 && shared.contains("session4") && shared.contains("full"),
                    "head and tail: " + shared);
            log.deleteAll();
            EngineTests.equal(0, log.sessions().size(), "deleted");
            log.line("<< after delete");
            EngineTests.equal(0, log.sessions().size(), "nothing recorded after delete");
        });
        EngineTests.test("controller records connect, polling start, code read and a lost link", () -> {
            TrafficLog log = new TrafficLog(tempFolder());
            ControllerTests.Harness h = new ControllerTests.Harness();
            h.controller.setTrafficLog(log);
            try {
                final boolean[] broken = {false};
                final Simulator.SimTransport car = new Simulator.SimTransport("audi", false);
                h.controller.connect(() -> new Transport() {
                    public String description() {
                        return "flaky";
                    }

                    public void write(byte[] data) throws TransportException {
                        if (broken[0]) {
                            throw new TransportException("Lost the connection to the adapter: Broken pipe");
                        }
                        car.write(data);
                    }

                    public byte[] read(int timeout) {
                        return car.read(timeout);
                    }

                    public void close() {
                    }
                }, "audi");
                h.next("connected");
                for (int i = 0; i < 8; i++) {
                    h.next("sample");
                }
                String before = latest(log);
                for (int i = 0; i < 4; i++) {
                    h.next("sample");
                }
                EngineTests.equal(before.length(), latest(log).length(), "polling is quiet after 3 rounds");
                h.controller.readDtcs();
                h.next("dtcs");
                EngineTests.check(latest(log).contains("-- read fault codes"), "code read marked");
                EngineTests.check(latest(log).contains(">> 03"), "request recorded");
                h.next("sample");
                broken[0] = true;
                h.next("disconnected");
                String after = latest(log);
                EngineTests.check(after.contains("connect to audi via flaky"), "header");
                EngineTests.check(after.contains("Broken pipe"), "lost link recorded");
                EngineTests.check(after.contains("before the problem"), "context kept");
            } finally {
                h.done();
            }
        });
    }
}
