package dev.obdgarage.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Background worker for the app. All adapter traffic happens on one thread, so
 * a live-data poll, a code read and a scan can never interleave on the wire.
 * Results come back through {@link Listener}, which is called on the worker
 * thread: the UI must hop to its own thread.
 */
public final class Controller {
    public interface Listener {
        void onEvent(String name, Object payload);
    }

    public interface TransportFactory {
        /** Opens the link to the adapter. Runs on the worker thread and may block. */
        Transport open() throws TransportException;
    }

    public static final class Connected {
        public String car;
        public String protocol;
        public String adapter;
        public Double voltage;
        public List<String> ecus;
        public List<String> keys;
        public boolean simulated;
    }

    public static final class ErrorInfo {
        public final String job;
        public final String message;

        ErrorInfo(String job, String message) {
            this.job = job;
            this.message = message;
        }
    }

    /** An action declined for safety; the connection stays open. */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;

        Refused(String message) {
            super(message);
        }
    }

    interface Body {
        Object run() throws Exception;
    }

    private static final class Job {
        final String name;
        final Body body;

        Job(String name, Body body) {
            this.name = name;
            this.body = body;
        }
    }

    public static final String BATTERY = "battery";
    private static final String[] DASHBOARD_KEYS = {"rpm", "speed", "coolant", "load", "stft1", "ltft1",
            Derived.LAMBDA, Derived.O2_REAR, "maf", "map", "throttle", "iat", "timing",
            Derived.FUEL_LH, Derived.FUEL_L100};
    private static final long SAMPLE_PERIOD_MS = 250;
    private static final long VOLTAGE_PERIOD_MS = 5000;
    private static final int RECORDED_SAMPLES = 3;
    private static final Job STOP = new Job("stop", null);

    private final Listener listener;
    private final LinkedBlockingQueue<Job> jobs = new LinkedBlockingQueue<>();
    private final Thread thread;
    private volatile boolean polling;
    private volatile TrafficLog traffic;
    private int samples;
    private TransportFactory lastFactory;
    private String lastCar;
    private boolean reconnected;
    private Elm327 elm;
    private Cars.Car car;
    private List<String> keys = new ArrayList<>();
    private long lastVoltage;
    private Set<Integer> available = new TreeSet<>();
    private final Map<String, Double> latest = new LinkedHashMap<>();
    private Trip trip = new Trip();
    private volatile String focus;

    /** The value being graphed; on slow K-line cars it is then read more often than the rest. */
    public void setFocus(String key) {
        focus = key;
    }

    public Controller(Listener listener) {
        this.listener = listener;
        thread = new Thread(this::run, "obd-worker");
        thread.setDaemon(true);
        thread.start();
    }

    /** Record the raw adapter traffic of later connections in this log. */
    public void setTrafficLog(TrafficLog log) {
        traffic = log;
    }

    private void record(String line) {
        TrafficLog log = traffic;
        if (log != null) {
            log.line(line);
        }
    }

    private void quiet(boolean on) {
        TrafficLog log = traffic;
        if (log != null) {
            log.setQuiet(on);
        }
    }

    /** Open the adapter, starting a new traffic session that also notes a failure to open. */
    private Elm327 openAdapter(TransportFactory factory, String purpose) throws TransportException {
        TrafficLog log = traffic;
        Transport link;
        try {
            link = factory.open();
        } catch (TransportException e) {
            if (log != null) {
                log.startSession(purpose + " (adapter did not open)");
                log.line("!! " + e.getMessage());
            }
            throw e;
        }
        Elm327 opened = new Elm327(link, false, s -> emit("log", s));
        if (log != null && link.isSimulated()) {
            // Demo traffic is not recorded: only a few sessions are kept, and it would push
            // the logs of real cars out.
            log.endSession();
        } else if (log != null) {
            log.startSession(purpose + " via " + link.description());
            opened.setTrace(log::line);
        }
        return opened;
    }

    // -- thread-safe requests ------------------------------------------------------------

    private void submit(String name, Body body) {
        jobs.add(new Job(name, body));
    }

    public void connect(TransportFactory factory, String carKey) {
        submit("connected", () -> doConnect(factory, carKey));
    }

    public void disconnect() {
        submit("disconnected", this::doDisconnect);
    }

    public void readDtcs() {
        submit("dtcs", () -> {
            requireConnection();
            record("-- read fault codes");
            int count = 0;
            boolean light = false;
            boolean answered = false;
            for (Elm327.Message m : elm.request("0101")) {
                if (m.data.length >= 6) {
                    Monitors.Status status = Monitors.decode(m.data, 2);
                    count += status.dtcCount;
                    light = light || status.mil;
                    answered = true;
                }
            }
            // the car's own count, useful when the list itself stays silent
            emit("codestatus", answered ? "The car itself counts " + count + " stored code(s); "
                    + "check-engine light " + (light ? "ON" : "off") + "." : null);
            return Scan.readDtcs(elm);
        });
    }

    public void clearCodes() {
        submit("cleared", this::doClear);
    }

    public void scan() {
        submit("scan", () -> {
            requireConnection();
            record("-- full scan");
            return Scan.run(elm, car, s -> {
                record("-- " + s.trim());
                emit("log", s);
            });
        });
    }

    public void setPolling(boolean on) {
        submit("polling", () -> {
            polling = on && elm != null;
            record(polling ? "-- live polling resumed" : "-- live polling paused");
            return polling;
        });
    }

    /** Find out which car this is; remembered maps fingerprint -> car key. */
    public void identify(TransportFactory factory, Map<String, String> remembered) {
        submit("identity", () -> {
            doDisconnect();
            Elm327 finder = openAdapter(factory, "detect the car");
            try {
                return Discovery.identify(finder, remembered, s -> {
                    record("-- " + s.trim());
                    emit("log", s);
                });
            } finally {
                finder.close();
            }
        });
    }

    public void probeAdapter(TransportFactory factory) {
        submit("adapter", () -> {
            doDisconnect();
            Elm327 probe = openAdapter(factory, "adapter test");
            try {
                return probe.probe();
            } finally {
                probe.close();
            }
        });
    }

    public void shutdown() {
        jobs.add(STOP);
        try {
            thread.join(10000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // -- worker loop ---------------------------------------------------------------------

    private void emit(String name, Object payload) {
        listener.onEvent(name, payload);
    }

    private void run() {
        while (true) {
            Job job;
            try {
                job = jobs.poll(polling ? 10 : 300, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            if (job == STOP) {
                break;
            }
            if (job != null) {
                try {
                    emit(job.name, job.body.run());
                } catch (Refused e) {
                    record("-- refused: " + e.getMessage());
                    emit("notice", e.getMessage());
                } catch (ElmException | TransportException e) {
                    fail(job.name, e);
                } catch (Exception e) {   // keep the worker alive whatever happens
                    emit("error", new ErrorInfo(job.name,
                            "Unexpected " + e.getClass().getSimpleName() + ": " + e.getMessage()));
                }
            } else if (polling) {
                long started = System.currentTimeMillis();
                quiet(samples >= RECORDED_SAMPLES);   // record the first rounds, then only on trouble
                try {
                    sample();
                } catch (ElmException | TransportException e) {
                    fail("poll", e);
                    reconnectOnce();
                    continue;
                }
                quiet(false);
                samples++;
                if (samples > RECORDED_SAMPLES) {
                    reconnected = false;   // the link has been stable again
                }
                long pause = SAMPLE_PERIOD_MS - (System.currentTimeMillis() - started);
                if (pause > 0) {
                    try {
                        Thread.sleep(pause);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }
        doDisconnect();
    }

    /** After a lost link during live data, try one fresh connection before giving up. */
    private void reconnectOnce() {
        if (!reconnected && lastFactory != null) {
            reconnected = true;
            emit("log", "Link lost - trying once to reconnect...");
            emit("reconnecting", null);
            connect(lastFactory, lastCar);
        }
    }

    private void fail(String job, Exception e) {
        TrafficLog log = traffic;
        if (log != null) {
            log.problem(job + ": " + e.getMessage());
        }
        emit("error", new ErrorInfo(job, e.getMessage()));
        doDisconnect();
        emit("disconnected", null);
    }

    // -- jobs (worker thread) ----------------------------------------------------------------

    private Connected doConnect(TransportFactory factory, String carKey)
            throws ElmException, TransportException {
        doDisconnect();
        Cars.Car chosen = Cars.ALL.get(carKey);
        samples = 0;
        Elm327 e = openAdapter(factory, "connect to " + carKey);
        Transport link = e.transport();
        Map<String, Set<Integer>> supported;
        int protocol;
        Double voltage;
        try {
            e.initialize();
            emit("log", "Adapter: " + e.version());
            protocol = e.connect(chosen.protocols, t -> emit("log", t));
            supported = Scan.supportedPids(e);
            voltage = e.voltage();
        } catch (ElmException | TransportException | RuntimeException ex) {
            record("!! connect failed: " + ex.getMessage());
            e.close();
            throw ex;
        }
        elm = e;
        car = chosen;
        lastFactory = factory;
        lastCar = carKey;
        Set<Integer> every = new TreeSet<>();
        for (Set<Integer> s : supported.values()) {
            every.addAll(s);
        }
        keys = new ArrayList<>();
        available = every;
        for (String key : DASHBOARD_KEYS) {
            boolean possible;
            if (key.equals(Derived.FUEL_LH)) {
                possible = every.contains(0x10);                          // needs the air flow sensor
            } else if (key.equals(Derived.FUEL_L100)) {
                possible = every.contains(0x10) && every.contains(0x0D);
            } else {
                possible = every.contains(Derived.sourcePid(key, every));
            }
            if (possible) {
                keys.add(key);
            }
        }
        latest.clear();
        if (!reconnected) {
            trip = new Trip();   // a dropped and restored link continues the same trip
        }
        lastVoltage = System.currentTimeMillis();
        polling = true;
        Connected info = new Connected();
        info.car = chosen.key;
        info.protocol = Elm327.PROTOCOL_NAMES.getOrDefault(protocol, String.valueOf(protocol));
        info.adapter = e.version();
        info.voltage = voltage;
        info.ecus = new ArrayList<>(supported.keySet());
        info.keys = new ArrayList<>(keys);
        info.keys.add(BATTERY);
        info.simulated = link.isSimulated();
        return info;
    }

    private Object doDisconnect() {
        polling = false;
        quiet(false);
        if (elm != null) {
            Elm327 old = elm;
            elm = null;
            record("-- disconnect");
            old.close();
        }
        return null;
    }

    private void requireConnection() throws Refused {
        if (elm == null) {
            throw new Refused("Connect to a car first.");
        }
    }

    private Object doClear() throws Refused, ElmException, TransportException {
        requireConnection();
        Map<String, Object> rpm = Scan.readValue(elm, 0x0C);
        if (rpm.isEmpty()) {
            throw new Refused("Cannot confirm the engine is stopped (no rpm reading); not clearing.");
        }
        for (Object value : rpm.values()) {
            if (value instanceof Double && (Double) value != 0) {
                throw new Refused("Stop the engine (ignition ON, engine OFF) before clearing codes.");
            }
        }
        return !elm.request("04", 15000).isEmpty();
    }

    /** The keys to request this round; a focused one is repeated on slow buses. */
    private List<String> pollOrder() {
        List<String> order = new ArrayList<>();
        String wanted = focus;
        boolean repeat = !elm.isCan() && wanted != null && keys.contains(wanted)
                && !Derived.isCalculated(wanted);
        int others = 0;
        for (String key : keys) {
            if (Derived.isCalculated(key) || (repeat && key.equals(wanted))) {
                continue;
            }
            if (repeat && others++ % 2 == 0) {
                order.add(wanted);
            }
            order.add(key);
        }
        return order;
    }

    private void sample() throws ElmException, TransportException {
        Map<String, Object> values = new LinkedHashMap<>();
        for (String key : pollOrder()) {
            Map<String, Object> found = Scan.readValue(elm, Derived.sourcePid(key, available));
            if (!found.isEmpty()) {
                // lowest address = engine module (found is sorted by module)
                Double value = Derived.convert(key, found.values().iterator().next());
                if (value != null) {
                    values.put(key, value);
                    latest.put(key, value);
                }
            }
            if (!jobs.isEmpty()) {
                break;   // let a waiting command in; the partial sample is still shown
            }
        }
        Double maf = latest.get("maf");
        if (maf != null && keys.contains(Derived.FUEL_LH)) {
            double flow = Derived.litresPerHour(maf, latest.get(Derived.LAMBDA));
            values.put(Derived.FUEL_LH, flow);
            latest.put(Derived.FUEL_LH, flow);
            Double speed = latest.get("speed");
            if (speed != null && speed >= 5 && keys.contains(Derived.FUEL_L100)) {
                values.put(Derived.FUEL_L100, Math.round(flow / speed * 1000) / 10.0);
            }
        }
        trip.add(System.currentTimeMillis(), latest);
        emit("trip", trip.summary());
        if (System.currentTimeMillis() - lastVoltage >= VOLTAGE_PERIOD_MS) {
            lastVoltage = System.currentTimeMillis();
            Double volts = elm.voltage();
            if (volts != null) {
                values.put(BATTERY, volts);
            }
        }
        emit("sample", values);
    }
}
