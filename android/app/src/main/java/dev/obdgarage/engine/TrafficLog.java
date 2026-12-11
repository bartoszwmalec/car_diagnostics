package dev.obdgarage.engine;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Records the raw conversation with the adapter, one file per connection, for finding out why a
 * car did not answer. The VIN and Bluetooth addresses are removed before anything is written.
 *
 * <p>Live polling would bury everything else, so while "quiet" the lines are only held in a short
 * memory and written out if something goes wrong.
 */
public final class TrafficLog {
    private static final int CONTEXT_LINES = 40;
    private static final Pattern ADDRESS = Pattern.compile("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}");
    private static final Pattern HEX_BYTES = Pattern.compile("([0-9A-Fa-f]{2} ?){4,}");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT);
    private static final DateTimeFormatter NAME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT);

    private final File folder;
    private final int keepSessions;
    private final long maxBytes;
    private final ArrayDeque<String> context = new ArrayDeque<>();
    private File current;
    private boolean quiet;
    private boolean full;
    private boolean vinRequest;

    public TrafficLog(File folder) {
        this(folder, 10, 2_000_000);
    }

    TrafficLog(File folder, int keepSessions, long maxBytes) {
        this.folder = folder;
        this.keepSessions = keepSessions;
        this.maxBytes = maxBytes;
    }

    public synchronized void startSession(String header) {
        if (!folder.isDirectory() && !folder.mkdirs()) {
            current = null;
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        File file = new File(folder, "traffic-" + NAME.format(now) + ".log");
        for (int n = 2; file.exists(); n++) {
            file = new File(folder, "traffic-" + NAME.format(now) + "-" + n + ".log");
        }
        current = file;
        quiet = false;
        full = false;
        vinRequest = false;
        context.clear();
        write("== " + now.withNano(0) + "  " + redact(header));
        List<File> files = sessions();
        for (int i = 0; i < files.size() - keepSessions; i++) {
            if (!files.get(i).equals(current)) {
                files.get(i).delete();
            }
        }
    }

    /** Record one line: ">> command", "<< reply", "!! problem" or "-- event". */
    public synchronized void line(String text) {
        if (current == null) {
            return;
        }
        String stamped = TIME.format(LocalDateTime.now()) + " " + redact(text);
        if (quiet) {
            context.addLast(stamped);
            while (context.size() > CONTEXT_LINES) {
                context.removeFirst();
            }
        } else {
            write(stamped);
        }
    }

    public synchronized void setQuiet(boolean quiet) {
        this.quiet = quiet;
    }

    /** Stop adding to the last session's file; nothing is recorded until the next one starts. */
    public synchronized void endSession() {
        current = null;
        context.clear();
    }

    /** Something failed: keep what was on the wire just before, then the reason. */
    public synchronized void problem(String reason) {
        if (current == null) {
            return;
        }
        quiet = false;
        if (!context.isEmpty()) {
            write("-- last lines of live polling before the problem:");
            for (String line : context) {
                write(line);
            }
            context.clear();
        }
        line("!! " + reason);
    }

    private String redact(String text) {
        String safe = ADDRESS.matcher(text).replaceAll("XX:XX:XX:XX:XX:XX");
        if (safe.startsWith(">> ")) {
            vinRequest = safe.replace(" ", "").startsWith(">>0902");
        } else if (vinRequest && HEX_BYTES.matcher(safe).find()) {
            return safe.substring(0, Math.min(2, safe.length())) + " [VIN reply hidden]";
        }
        return safe;
    }

    private void write(String line) {
        if (current == null || full) {
            return;
        }
        if (current.length() > maxBytes) {
            full = true;
            line = "-- log is full; nothing more is recorded for this connection";
        }
        try (FileOutputStream out = new FileOutputStream(current, true)) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // logging must never disturb the diagnostics
        }
    }

    /** Session files, oldest first. */
    public synchronized List<File> sessions() {
        File[] files = folder.listFiles((dir, name) -> name.startsWith("traffic-") && name.endsWith(".log"));
        List<File> out = new ArrayList<>(files == null ? Collections.<File>emptyList() : Arrays.asList(files));
        out.sort((a, b) -> a.getName().compareTo(b.getName()));
        return out;
    }

    /** The newest sessions that fit in maxChars, oldest first; null if nothing was recorded. */
    public synchronized String shareText(int maxChars) {
        List<File> files = sessions();
        StringBuilder out = new StringBuilder();
        for (int i = files.size() - 1; i >= 0; i--) {
            String content;
            try {
                content = new String(Files.readAllBytes(files.get(i).toPath()), StandardCharsets.UTF_8);
            } catch (IOException e) {
                continue;
            }
            if (out.length() == 0 && content.length() > maxChars) {
                // keep the start (connection, first reads) and the end (what went wrong)
                int head = maxChars * 6 / 10;
                return content.substring(0, head) + "\n-- [middle left out to fit] --\n"
                        + content.substring(content.length() - (maxChars - head));
            }
            if (out.length() + content.length() > maxChars) {
                break;
            }
            out.insert(0, content);
        }
        return out.length() == 0 ? null : out.toString();
    }

    public synchronized void deleteAll() {
        for (File file : sessions()) {
            file.delete();
        }
        current = null;
        context.clear();
    }
}
