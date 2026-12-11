package dev.obdgarage.engine;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** ELM327 command layer, tolerant of the quirks of clone and iCar2 firmware. */
public final class Elm327 {
    public static final Map<Integer, String> PROTOCOL_NAMES = new HashMap<>();

    static {
        PROTOCOL_NAMES.put(1, "SAE J1850 PWM");
        PROTOCOL_NAMES.put(2, "SAE J1850 VPW");
        PROTOCOL_NAMES.put(3, "ISO 9141-2 (K-line)");
        PROTOCOL_NAMES.put(4, "ISO 14230 KWP2000, 5-baud init (K-line)");
        PROTOCOL_NAMES.put(5, "ISO 14230 KWP2000, fast init (K-line)");
        PROTOCOL_NAMES.put(6, "ISO 15765 CAN 11-bit 500k");
        PROTOCOL_NAMES.put(7, "ISO 15765 CAN 29-bit 500k");
        PROTOCOL_NAMES.put(8, "ISO 15765 CAN 11-bit 250k");
        PROTOCOL_NAMES.put(9, "ISO 15765 CAN 29-bit 250k");
    }

    private static final String[] ERROR_PATTERNS = {
            "UNABLE TO CONNECT", "BUS INIT: ERROR", "BUS INIT: ...ERROR", "BUS ERROR", "BUS BUSY",
            "CAN ERROR", "FB ERROR", "DATA ERROR", "<DATA ERROR", "<RX ERROR", "RX ERROR",
            "BUFFER FULL", "LV RESET", "ACT ALERT", "LP ALERT", "ERR", "STOPPED", "NO DATA"};
    private static final Pattern VOLTAGE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*V", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEX = Pattern.compile("[0-9A-Fa-f]+");

    /** One complete reply from one control unit; data starts at the service byte. */
    public static final class Message {
        public final String ecu;
        public final int[] data;

        public Message(String ecu, int[] data) {
            this.ecu = ecu;
            this.data = data;
        }

        @Override
        public String toString() {
            return "Message(" + ecu + ", " + Arrays.toString(data) + ")";
        }
    }

    public static final class AdapterInfo {
        public String version;
        public Double voltage;
        public String description;
        public String stn;
        public final List<String[]> probes = new ArrayList<>();   // {command, label, "ok"|"missing"}
    }

    private final Transport transport;
    private final Consumer<String> log;
    private final boolean verbose;
    private Consumer<String> trace = s -> { };
    private long restMs = 6000;
    private int protocol = -1;
    private String version = "";
    private final List<String> unsupported = new ArrayList<>();

    public Elm327(Transport transport, boolean verbose, Consumer<String> log) {
        this.transport = transport;
        this.verbose = verbose;
        this.log = log == null ? s -> { } : log;
    }

    public Transport transport() {
        return transport;
    }

    /** Receives every command, reply and communication problem (see TrafficLog). */
    public void setTrace(Consumer<String> trace) {
        this.trace = trace == null ? s -> { } : trace;
    }

    public int protocol() {
        return protocol;
    }

    public boolean isCan() {
        return isCan(protocol);
    }

    public String version() {
        return version;
    }

    public List<String> unsupported() {
        return unsupported;
    }

    public static boolean isCan(int protocol) {
        return protocol >= 6 && protocol <= 9;
    }

    // -- frame parsing -------------------------------------------------------------

    private static int[] hexToInts(String hex) {
        int[] out = new int[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static int[] slice(int[] a, int from, int to) {
        int start = Math.max(0, Math.min(from, a.length));
        int end = Math.max(start, Math.min(to, a.length));
        return Arrays.copyOfRange(a, start, end);
    }

    private static final class Partial {
        final int length;
        final List<Integer> data = new ArrayList<>();

        Partial(int length) {
            this.length = length;
        }
    }

    /** Turn header-on ELM327 output into Messages, reassembling CAN ISO-TP. */
    public static List<Message> parseFrames(List<String> lines, int protocol) {
        List<Message> messages = new ArrayList<>();
        Map<String, Partial> partial = new HashMap<>();
        for (String line : lines) {
            String compact = line.replace(" ", "");
            if (compact.isEmpty() || !HEX.matcher(compact).matches()) {
                continue;
            }
            if (isCan(protocol)) {
                int headerLen = (protocol == 6 || protocol == 8) ? 3 : 8;
                if (compact.length() < headerLen + 2) {
                    continue;
                }
                String ecu = compact.substring(0, headerLen).toUpperCase(Locale.ROOT);
                String body = compact.substring(headerLen);
                if (body.length() % 2 != 0) {
                    continue;
                }
                int[] frame = hexToInts(body);
                int kind = frame[0] >> 4;
                if (kind == 0) {
                    messages.add(new Message(ecu, slice(frame, 1, 1 + (frame[0] & 0x0F))));
                } else if (kind == 1 && frame.length > 1) {
                    Partial p = new Partial(((frame[0] & 0x0F) << 8) | frame[1]);
                    for (int v : slice(frame, 2, frame.length)) {
                        p.data.add(v);
                    }
                    partial.put(ecu, p);
                } else if (kind == 2 && partial.containsKey(ecu)) {
                    for (int v : slice(frame, 1, frame.length)) {
                        partial.get(ecu).data.add(v);
                    }
                }
                Partial p = partial.get(ecu);
                if (p != null && p.data.size() >= p.length) {
                    partial.remove(ecu);
                    int[] data = new int[p.length];
                    for (int i = 0; i < p.length; i++) {
                        data[i] = p.data.get(i);
                    }
                    messages.add(new Message(ecu, data));
                }
            } else {
                if (compact.length() % 2 != 0) {
                    continue;
                }
                int[] frame = hexToInts(compact);
                int header = 3;
                // KWP2000 with the length in a separate byte uses a 4-byte header.
                if ((protocol == 4 || protocol == 5) && (frame[0] & 0xC0) == 0x80 && (frame[0] & 0x3F) == 0) {
                    header = 4;
                }
                if (frame.length <= header + 1) {
                    continue;
                }
                messages.add(new Message(String.format(Locale.ROOT, "%02X", frame[2]),
                        slice(frame, header, frame.length - 1)));   // drop checksum
            }
        }
        return messages;
    }

    // -- low level --------------------------------------------------------------------

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void drain() throws TransportException {
        for (int i = 0; i < 20; i++) {
            byte[] stray = transport.read(10);
            if (stray.length == 0) {
                return;
            }
            trace.accept("!! unexpected bytes before the next command: " + printable(stray));
        }
    }

    private static String printable(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1)
                .replace("\r", "\\r").replace("\n", "\\n").replace("\0", "\\0");
    }

    /** Send one line and return the reply lines up to the '>' prompt. */
    public List<String> command(String text, int timeoutMs) throws ElmException, TransportException {
        try {
            return exchange(text, timeoutMs);
        } catch (TransportException e) {
            trace.accept("!! " + e.getMessage());
            throw e;
        }
    }

    private List<String> exchange(String text, int timeoutMs) throws ElmException, TransportException {
        drain();
        trace.accept(">> " + text);
        if (verbose) {
            log.accept("  >> " + text);
        }
        transport.write((text + "\r").getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + timeoutMs;
        boolean prompt = false;
        while (!prompt) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                trace.accept("!! no complete answer within " + timeoutMs + " ms"
                        + (buffer.size() > 0 ? "; received: " + printable(buffer.toByteArray()) : ""));
                throw new ElmException("No answer to '" + text + "' within " + timeoutMs / 1000 + " s");
            }
            byte[] chunk = transport.read((int) Math.min(remaining, 500));
            buffer.write(chunk, 0, chunk.length);
            for (byte b : chunk) {
                if (b == '>') {
                    prompt = true;
                }
            }
        }
        String all = new String(buffer.toByteArray(), StandardCharsets.ISO_8859_1);
        String reply = all.substring(0, all.indexOf('>')).replace("\0", "");
        List<String> lines = new ArrayList<>();
        for (String raw : reply.split("[\\r\\n]+")) {
            String line = raw.trim();
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        if (!lines.isEmpty() && lines.get(0).replace(" ", "").equalsIgnoreCase(text.replace(" ", ""))) {
            lines.remove(0);   // command echo, before ATE0 takes effect
        }
        for (String line : lines) {
            trace.accept("<< " + line);
        }
        if (lines.isEmpty()) {
            trace.accept("<< (empty)");
        }
        if (verbose) {
            for (String line : lines) {
                log.accept("  << " + line);
            }
        }
        return lines;
    }

    private boolean at(String command, boolean required) throws ElmException, TransportException {
        List<String> reply = command(command, 5000);
        boolean ok = !reply.isEmpty() && !reply.contains("?");
        if (!ok) {
            unsupported.add(command);
            if (required) {
                throw new ElmException("The adapter rejected the essential command " + command);
            }
        }
        return ok;
    }

    // -- setup ---------------------------------------------------------------------------

    /**
     * The iCar2 sleeps after about 30 idle minutes; nudge it awake. Never send
     * a bare carriage return: an ELM327 repeats its previous command on an
     * empty line, which could repeat a "clear codes" request.
     */
    public void wake() throws ElmException, TransportException {
        for (int i = 0; i < 3; i++) {
            try {
                command("ATI", 2000);
                return;
            } catch (ElmException ignored) {
                // try again
            }
        }
        throw new ElmException("The adapter does not answer. Unplug it from the car for 10 seconds, "
                + "plug it back in and try again.");
    }

    public void initialize() throws ElmException, TransportException {
        wake();
        unsupported.clear();
        List<String> reset = command("ATZ", 8000);
        sleep(300);
        at("ATE0", true);
        at("ATL0", false);
        at("ATS1", false);
        at("ATH1", true);
        at("ATAT1", false);
        List<String> identity = command("ATI", 5000);
        version = !identity.isEmpty() ? identity.get(identity.size() - 1)
                : !reset.isEmpty() ? reset.get(reset.size() - 1) : "unknown";
    }

    /** Battery voltage measured by the adapter itself (works with ignition off). */
    public Double voltage() throws ElmException, TransportException {
        Matcher m = VOLTAGE.matcher(String.join(" ", command("ATRV", 5000)));
        return m.find() ? Double.valueOf(m.group(1)) : null;
    }

    /** The adapter's text answer to an AT query, or null if it has none. */
    public String adapterText(String command) throws ElmException, TransportException {
        List<String> reply = command(command, 5000);
        String text = String.join(" ", reply).trim();
        return text.isEmpty() || reply.contains("?") || text.equalsIgnoreCase("OK") ? null : text;
    }

    /**
     * How long a K-line engine computer may keep an abandoned session. Until it expires, a new
     * connection request is ignored (seen on a 2003 Audi A4).
     */
    public void setRestMs(long restMs) {
        this.restMs = restMs;
    }

    /** Try the given protocols, then automatic search. Returns the protocol number. */
    public int connect(int[] protocols, Consumer<String> status) throws ElmException, TransportException {
        List<Integer> order = new ArrayList<>();
        List<Integer> kLine = new ArrayList<>();
        for (int p : protocols) {
            order.add(p);
            if (p >= 3 && p <= 5) {
                kLine.add(p);
            }
        }
        order.add(0);
        List<String> failures = new ArrayList<>();
        int found = attempt(order, status, failures);
        if (found < 0 && !kLine.isEmpty()) {
            if (status != null) {
                status.accept("Waiting for the car's previous session to expire...");
            }
            sleep(restMs);
            found = attempt(kLine, status, failures);
        }
        if (found > 0) {
            return found;
        }
        throw new ElmException("Could not talk to the car. Is the ignition ON (position II)?\n  "
                + String.join("\n  ", new LinkedHashSet<>(failures)));
    }

    /** Drop the current session properly and open it again, the protocol that worked first. */
    public int reconnect(int[] protocols, Consumer<String> status) throws ElmException, TransportException {
        int previous = protocol;
        protocol = -1;
        recover();
        if (previous > 0 && !isCan(previous)) {
            sleep(restMs);
        }
        List<Integer> order = new ArrayList<>();
        if (previous > 0) {
            order.add(previous);
        }
        for (int p : protocols) {
            if (p != previous) {
                order.add(p);
            }
        }
        int[] list = new int[order.size()];
        for (int i = 0; i < list.length; i++) {
            list[i] = order.get(i);
        }
        return connect(list, status);
    }

    /** One pass over the protocols; returns the one that answered, or -1. */
    private int attempt(List<Integer> order, Consumer<String> status, List<String> failures)
            throws ElmException, TransportException {
        for (int number : order) {
            String label = number == 0 ? "automatic search" : PROTOCOL_NAMES.get(number);
            if (status != null) {
                status.accept("Trying " + label + "...");
            }
            if (!at("ATSP" + number, false)) {
                failures.add(label + ": adapter does not support it");
                continue;
            }
            List<String> lines;
            try {
                // K-line slow init and automatic search can take well over 10 s.
                lines = command("0100", number == 0 ? 30000 : 15000);
            } catch (ElmException e) {
                failures.add(label + ": " + e.getMessage());
                recover();
                continue;
            }
            int actual = number != 0 ? number : currentProtocol();
            if (actual > 0) {
                for (Message m : parseFrames(lines, actual)) {
                    if (m.data.length >= 2 && m.data[0] == 0x41 && m.data[1] == 0x00) {
                        protocol = actual;
                        if (!isCan(actual)) {
                            at("ATSTFF", false);   // slow K-line modules need the longest timeout
                        }
                        return actual;
                    }
                }
            }
            String error = errorText(lines);
            failures.add(label + ": " + (error != null ? error : "no valid reply"));
            recover();
        }
        return -1;
    }

    private void recover() throws ElmException, TransportException {
        try {
            command("ATPC", 3000);
        } catch (ElmException e) {
            wake();
        }
    }

    private int currentProtocol() throws ElmException, TransportException {
        String reply = String.join("", command("ATDPN", 5000)).toUpperCase(Locale.ROOT);
        Matcher m = Pattern.compile("A?([0-9A-F])").matcher(reply);
        return m.matches() ? Integer.parseInt(m.group(1), 16) : -1;
    }

    private static String errorText(List<String> lines) {
        for (String line : lines) {
            String upper = line.toUpperCase(Locale.ROOT);
            if (upper.equals("?")) {
                return line;
            }
            for (String p : ERROR_PATTERNS) {
                if (upper.contains(p)) {
                    return line;
                }
            }
        }
        return null;
    }

    // -- requests ---------------------------------------------------------------------------

    /** Send an OBD request; return the Messages that answer it (may be empty). */
    public List<Message> request(String hexRequest, int timeoutMs) throws ElmException, TransportException {
        if (protocol < 0) {
            throw new ElmException("Not connected to the car");
        }
        List<String> lines;
        try {
            lines = command(hexRequest, timeoutMs);
        } finally {
            if (hexRequest.startsWith("04")) {
                forgetLastCommand();
            }
        }
        for (String line : lines) {
            String upper = line.toUpperCase(Locale.ROOT);
            if (upper.contains("UNABLE TO CONNECT") || upper.contains("LV RESET")) {
                throw new ElmException("Connection to the car was lost (" + String.join(" / ", lines) + ")");
            }
        }
        int service = Integer.parseInt(hexRequest.substring(0, 2), 16) + 0x40;
        List<Message> answers = new ArrayList<>();
        for (Message m : parseFrames(lines, protocol)) {
            if (m.data.length > 0 && m.data[0] == service) {
                answers.add(m);
            }
        }
        return answers;
    }

    public List<Message> request(String hexRequest) throws ElmException, TransportException {
        return request(hexRequest, 8000);
    }

    /** Replace the adapter's repeat buffer with something harmless. */
    public void forgetLastCommand() {
        try {
            command("ATI", 3000);
        } catch (ElmException | TransportException ignored) {
            // nothing more to do
        }
    }

    public void close() {
        try {
            if (protocol >= 0) {
                command("ATPC", 2000);   // end the K-line session politely
            }
        } catch (ElmException | TransportException ignored) {
            // closing anyway
        }
        forgetLastCommand();
        transport.close();
    }

    // -- adapter self-check -------------------------------------------------------------------

    private static final String[][] PROBES = {
            {"ATAL", "long messages"}, {"ATAT2", "aggressive adaptive timing"},
            {"ATSTFF", "adjustable timeout"}, {"ATCAF1", "CAN formatting"},
            {"ATSH7DF", "custom CAN header"}, {"ATIB10", "K-line baud selection"},
            {"ATKW0", "K-line key-word check control"}, {"ATSW92", "K-line keep-alive timing"},
            {"ATSP3", "ISO 9141-2 (Honda)"}, {"ATSP5", "KWP2000 (Audi)"}, {"ATSP6", "CAN 500k (Toyota)"}};

    /** Identify the adapter and test which commands its firmware accepts. */
    public AdapterInfo probe() throws ElmException, TransportException {
        initialize();
        AdapterInfo info = new AdapterInfo();
        info.version = version;
        info.voltage = voltage();
        List<String> description = command("AT@1", 5000);
        info.description = !description.isEmpty() && !description.contains("?")
                ? String.join(" ", description) : null;
        List<String> stn = command("STI", 5000);
        info.stn = !stn.isEmpty() && !stn.contains("?") ? String.join(" ", stn) : null;
        for (String[] probe : PROBES) {
            boolean ok = String.join(" ", command(probe[0], 5000)).toUpperCase(Locale.ROOT).contains("OK");
            info.probes.add(new String[]{probe[0], probe[1], ok ? "ok" : "missing"});
        }
        command("ATD", 5000);   // restore defaults after probing
        return info;
    }
}
