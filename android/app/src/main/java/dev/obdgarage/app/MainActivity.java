package dev.obdgarage.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import dev.obdgarage.engine.Cars;
import dev.obdgarage.engine.Controller;
import dev.obdgarage.engine.Derived;
import dev.obdgarage.engine.Discovery;
import dev.obdgarage.engine.Dtc;
import dev.obdgarage.engine.Elm327;
import dev.obdgarage.engine.LinkState;
import dev.obdgarage.engine.Pids;
import dev.obdgarage.engine.Scan;
import dev.obdgarage.engine.Simulator;
import dev.obdgarage.engine.TrafficLog;

/**
 * The single screen of OBD Garage. Private by design: no ads, no analytics, no accounts.
 * The only network socket is the optional connection to a Wi-Fi OBD adapter.
 */
public final class MainActivity extends Activity {
    private static final int REQUEST_BLUETOOTH = 1;
    private static final String SIM = "sim";
    private static final String WIFI = "wifi";
    private static final String FIND_BLE = "findble";
    private static final String OTHER_BT = "otherbt";
    private static final String PREF_ADAPTER = "adapter";
    private static final String PREF_CAR = "car";
    private static final String PREF_KNOWN = "known:";   // fingerprint -> car, as confirmed by you
    private static final Pattern ADAPTER_NAME = Pattern.compile("(?i)v-?link|vgate|icar|obd|elm|konnwei");
    private static final int BLUE = Color.parseColor("#1565c0");
    private static final int BORDER = Color.parseColor("#c8ccd2");
    private static final int GREEN = Color.parseColor("#2e7d32");
    private static final int RED = Color.parseColor("#c62828");
    private static final int ORANGE = Color.parseColor("#e65100");
    private static final int INK = Color.parseColor("#1b1b1b");

    private static final class Tile {
        LinearLayout frame;
        TextView value;
        TextView detail;
        String title;
        String unit;
        Double lo;
        Double hi;
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<String> carKeys = new ArrayList<>(Cars.ALL.keySet());
    private final List<String> adapterLabels = new ArrayList<>();
    private final List<String> adapterSpecs = new ArrayList<>();
    private final Map<String, String> foundBle = new LinkedHashMap<>();
    private final Map<String, String> extraBt = new LinkedHashMap<>();
    private final List<String[]> otherPaired = new ArrayList<>();
    private android.content.SharedPreferences prefs;
    private final Map<String, Tile> tiles = new LinkedHashMap<>();
    private final Map<String, ArrayDeque<Double>> history = new LinkedHashMap<>();

    private Controller controller;
    private TrafficLog traffic;
    private ArrayAdapter<String> adapterChoices;
    private Spinner carSpinner;
    private Spinner adapterSpinner;
    private Button connectButton;
    private Button testButton;
    private Button detectButton;
    private View led;
    private TextView ledLabel;
    private LinkState linkState = LinkState.NOT_CONNECTED;
    private boolean hadSession;
    private File shownReport;
    private String codeStatus;
    private ScrollView dashboardScroll;
    private TextView tripText;
    private Button pauseButton;
    private Button scanButton;
    private TextView status;
    private TextView carInfo;
    private TextView hint;
    private TextView codesNote;
    private TextView codesText;
    private TextView scanNote;
    private TextView findings;
    private TextView logText;
    private GraphView graph;
    private GridLayout tileGrid;
    private View[] pages;
    private Button[] tabs;
    private Cars.Car car;
    private String selected = "rpm";
    private String lastReport;
    private boolean connected;
    private boolean connecting;
    private boolean paused;
    private int lastAdapterSelection;
    private Runnable afterPermission;
    private final StringBuilder log = new StringBuilder();

    // -- lifecycle -------------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);   // private to this app and phone
        controller = new Controller((name, payload) -> ui.post(() -> onEvent(name, payload)));
        traffic = new TrafficLog(new File(getFilesDir(), "traffic"));
        controller.setTrafficLog(traffic);
        setContentView(buildUi());
        int lastCar = carKeys.indexOf(prefs.getString(PREF_CAR, ""));
        if (lastCar >= 0) {
            carSpinner.setSelection(lastCar, false);
        }
        showCarInfo();
        refreshAdapters();
        withBluetoothPermission(false, this::refreshAdapters);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (connected && !paused) {
            controller.setPolling(false);   // do not poll the car while the app is in the background
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (connected && !paused) {
            controller.setPolling(true);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        controller.shutdown();
    }

    // -- layout ---------------------------------------------------------------------------------

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView text(String value, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(listener);
        return b;
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(Color.parseColor("#f4f5f7"));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(12), dp(8), dp(12), dp(4));
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(text("OBD Garage", 20, INK, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        led = new View(this);
        LinearLayout.LayoutParams dot = new LinearLayout.LayoutParams(dp(14), dp(14));
        dot.rightMargin = dp(6);
        titleRow.addView(led, dot);
        ledLabel = text("", 13, INK, true);
        titleRow.addView(ledLabel);
        top.addView(titleRow);
        showLinkState(LinkState.NOT_CONNECTED);

        List<String> titles = new ArrayList<>();
        for (String key : carKeys) {
            titles.add(Cars.ALL.get(key).title);
        }
        carSpinner = new Spinner(this);
        carSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, titles));
        carSpinner.setOnItemSelectedListener(new SimpleSelection(this::carChosen));
        top.addView(carSpinner);

        adapterChoices = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, adapterLabels);
        adapterSpinner = new Spinner(this);
        adapterSpinner.setAdapter(adapterChoices);
        adapterSpinner.setOnItemSelectedListener(new SimpleSelection(this::adapterChosen));
        top.addView(adapterSpinner);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        connectButton = button("Connect", v -> connectClicked());
        row.addView(connectButton, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        detectButton = button("Detect car", v -> detectCar());
        row.addView(detectButton, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        testButton = button("Test adapter", v -> testAdapter());
        row.addView(testButton, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(row);

        status = text("Not connected", 14, Color.parseColor("#555555"), true);
        top.addView(status);
        root.addView(top);

        FrameLayout content = new FrameLayout(this);
        pages = new View[]{buildDashboard(), buildCodes(), buildScan(), buildLog()};
        for (View page : pages) {
            content.addView(page, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"Live", "Codes", "Scan", "Log"};
        tabs = new Button[names.length];
        for (int i = 0; i < names.length; i++) {
            final int index = i;
            tabs[i] = button(names[i], v -> showPage(index));
            bar.addView(tabs[i], new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(bar);

        TextView footer = text("Private: no ads, no analytics, no accounts. Data stays on this phone.",
                11, GREEN, false);
        footer.setPadding(dp(12), dp(2), dp(12), dp(4));
        root.addView(footer);
        showPage(0);
        return root;
    }

    private ScrollView scroll(LinearLayout inner) {
        ScrollView s = new ScrollView(this);
        s.addView(inner);
        return s;
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(10), dp(6), dp(10), dp(6));
        return l;
    }

    private View buildDashboard() {
        LinearLayout page = column();
        carInfo = text("", 13, Color.parseColor("#444444"), false);
        page.addView(carInfo);
        // The graph and the pause button come first, so the picture stays in view above the tiles.
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        pauseButton = button("Pause", v -> togglePause());
        pauseButton.setVisibility(View.GONE);
        controls.addView(pauseButton);
        hint = text("", 12, Color.parseColor("#555555"), false);
        hint.setPadding(dp(8), 0, 0, 0);
        controls.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(controls);
        tripText = text("", 12, Color.parseColor("#333333"), false);
        page.addView(tripText);
        graph = new GraphView(this);
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(150));
        gp.bottomMargin = dp(6);
        graph.setVisibility(View.GONE);   // shown once connected
        page.addView(graph, gp);
        tileGrid = new GridLayout(this);
        tileGrid.setColumnCount(2);
        page.addView(tileGrid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dashboardScroll = scroll(page);
        return dashboardScroll;
    }

    private View buildCodes() {
        LinearLayout page = column();
        LinearLayout row = new LinearLayout(this);
        row.addView(button("Read codes", v -> readCodes()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(button("Clear codes...", v -> confirmClear()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(row);
        codesNote = text("", 13, Color.parseColor("#444444"), false);
        page.addView(codesNote);
        codesText = text("Connect to a car, then tap Read codes.", 14, INK, false);
        codesText.setTextIsSelectable(true);
        page.addView(codesText);
        return scroll(page);
    }

    private View buildScan() {
        LinearLayout page = column();
        LinearLayout row = new LinearLayout(this);
        scanButton = button("Run full scan", v -> runScan());
        row.addView(scanButton, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(button("Share report", v -> shareReport()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(row);
        LinearLayout history = new LinearLayout(this);
        history.addView(button("Past reports", v -> showPastReports()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        history.addView(button("Delete shown", v -> deleteShownReport()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(history);
        scanNote = text("", 13, Color.parseColor("#444444"), false);
        page.addView(scanNote);
        findings = text("A full scan reads everything the car reports: codes, readiness, freeze frame, "
                + "live values and more. It takes under a minute on CAN cars, longer on K-line cars.",
                14, INK, false);
        findings.setTextIsSelectable(true);
        page.addView(findings);
        return scroll(page);
    }

    private View buildLog() {
        LinearLayout page = column();
        LinearLayout row = new LinearLayout(this);
        row.addView(button("Share raw log", v -> shareRawLog()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(button("Delete raw logs", v -> confirmDeleteLogs()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(row);
        page.addView(text("What the app and adapter say to each other is recorded on this phone only, for "
                + "troubleshooting. The VIN and adapter address are left out.", 12,
                Color.parseColor("#555555"), false));
        logText = text("Adapter messages appear here.", 12, Color.parseColor("#333333"), false);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextIsSelectable(true);
        page.addView(logText);
        return scroll(page);
    }

    private void showPage(int index) {
        for (int i = 0; i < pages.length; i++) {
            pages[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
            tabs[i].setTypeface(i == index ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    /** Calls a Runnable whenever the selection changes. */
    private static final class SimpleSelection implements AdapterView.OnItemSelectedListener {
        private final Runnable action;
        private boolean first = true;

        SimpleSelection(Runnable action) {
            this.action = action;
        }

        @Override
        public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
            if (first) {
                first = false;
                return;
            }
            action.run();
        }

        @Override
        public void onNothingSelected(AdapterView<?> parent) {
        }
    }

    // -- adapters and permissions ----------------------------------------------------------------

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void withBluetoothPermission(boolean scanning, Runnable action) {
        List<String> missing = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
                missing.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (scanning && !granted(Manifest.permission.BLUETOOTH_SCAN)) {
                missing.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        } else if (scanning && !granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION);   // old Android needs it to scan
        }
        if (missing.isEmpty()) {
            action.run();
            return;
        }
        afterPermission = action;
        requestPermissions(missing.toArray(new String[0]), REQUEST_BLUETOOTH);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        boolean all = results.length > 0;
        for (int r : results) {
            all = all && r == PackageManager.PERMISSION_GRANTED;
        }
        Runnable action = afterPermission;
        afterPermission = null;
        if (all && action != null) {
            action.run();
        } else if (!all) {
            setStatus("Bluetooth permission denied. Allow 'Nearby devices' in the app's settings "
                    + "to use a Bluetooth adapter.", ORANGE);
        }
    }

    private BluetoothAdapter bluetooth() {
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        return manager == null ? null : manager.getAdapter();
    }

    private void refreshAdapters() {
        String keep = currentSpec();
        adapterLabels.clear();
        adapterSpecs.clear();
        adapterLabels.add("Simulator (demo, no hardware)");
        adapterSpecs.add(SIM);
        adapterLabels.add("Wi-Fi adapter (" + WifiTransport.DEFAULT_HOST + ")");
        adapterSpecs.add(WIFI);
        BluetoothAdapter adapter = bluetooth();
        if (adapter != null && (Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT))) {
            List<String[]> paired = new ArrayList<>();
            otherPaired.clear();
            String remembered = prefs.getString(PREF_ADAPTER, null);
            try {
                for (BluetoothDevice d : adapter.getBondedDevices()) {
                    String name = d.getName() == null ? d.getAddress() : d.getName();
                    String spec = "bt:" + d.getAddress();
                    boolean likely = ADAPTER_NAME.matcher(name).find();
                    // Show adapter-looking devices, plus the one chosen before; every other paired
                    // device (speakers, PCs, ...) stays behind "Other Bluetooth devices...".
                    boolean chosen = spec.equals(keep) || spec.equals(remembered) || extraBt.containsValue(spec);
                    if (likely || chosen) {
                        paired.add(new String[]{(likely ? "* " : "") + name + " (Bluetooth)", spec,
                                likely ? "0" : "1"});
                    } else {
                        otherPaired.add(new String[]{name, spec});
                    }
                }
            } catch (SecurityException ignored) {
                // permission missing: show only the built-in entries
            }
            paired.sort((a, b) -> a[2].equals(b[2]) ? a[0].compareToIgnoreCase(b[0]) : a[2].compareTo(b[2]));
            otherPaired.sort((a, b) -> a[0].compareToIgnoreCase(b[0]));
            for (String[] p : paired) {
                adapterLabels.add(p[0]);
                adapterSpecs.add(p[1]);
            }
        }
        for (Map.Entry<String, String> e : foundBle.entrySet()) {
            adapterLabels.add(e.getKey());
            adapterSpecs.add(e.getValue());
        }
        if (!otherPaired.isEmpty()) {
            adapterLabels.add("Other Bluetooth devices (" + otherPaired.size() + ")...");
            adapterSpecs.add(OTHER_BT);
        }
        adapterLabels.add("Find a Bluetooth LE adapter...");
        adapterSpecs.add(FIND_BLE);
        adapterChoices.notifyDataSetChanged();
        int index = keep == null ? -1 : adapterSpecs.indexOf(keep);
        if (index < 0 && prefs.getString(PREF_ADAPTER, null) != null) {
            index = adapterSpecs.indexOf(prefs.getString(PREF_ADAPTER, null));   // last time's choice
        }
        if (index < 0) {
            index = 0;
            for (int i = 0; i < adapterLabels.size(); i++) {
                if (adapterLabels.get(i).startsWith("* ")) {
                    index = i;   // an adapter-looking paired device is the likely choice
                    break;
                }
            }
        }
        lastAdapterSelection = index;
        adapterSpinner.setSelection(index, false);
    }

    private String currentSpec() {
        int i = adapterSpinner == null ? -1 : adapterSpinner.getSelectedItemPosition();
        return i >= 0 && i < adapterSpecs.size() ? adapterSpecs.get(i) : null;
    }

    private void adapterChosen() {
        String spec = currentSpec();
        if (FIND_BLE.equals(spec)) {
            adapterSpinner.setSelection(lastAdapterSelection, false);
            findBleAdapter();
        } else if (OTHER_BT.equals(spec)) {
            adapterSpinner.setSelection(lastAdapterSelection, false);
            showOtherPaired();
        } else {
            lastAdapterSelection = adapterSpinner.getSelectedItemPosition();
            prefs.edit().putString(PREF_ADAPTER, spec).apply();   // remembered on this phone only
        }
    }

    /** Lets you pick any other paired device, in case your adapter has an unusual name. */
    private void showOtherPaired() {
        final String[] labels = new String[otherPaired.size()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = otherPaired.get(i)[0];
        }
        new AlertDialog.Builder(this).setTitle("Other paired Bluetooth devices")
                .setItems(labels, (dialog, which) -> {
                    String[] picked = otherPaired.get(which);
                    extraBt.put(picked[0] + " (Bluetooth)", picked[1]);
                    prefs.edit().putString(PREF_ADAPTER, picked[1]).apply();
                    refreshAdapters();
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void findBleAdapter() {
        withBluetoothPermission(true, () -> {
            BluetoothAdapter adapter = bluetooth();
            BluetoothLeScanner scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
            if (scanner == null) {
                setStatus("Turn Bluetooth on to scan for a Bluetooth LE adapter.", ORANGE);
                return;
            }
            final Map<String, String> found = new LinkedHashMap<>();
            final ScanCallback callback = new ScanCallback() {
                @Override
                public void onScanResult(int type, ScanResult result) {
                    String name = null;
                    try {
                        name = result.getDevice().getName();
                    } catch (SecurityException ignored) {
                        // fall through to the advertised name
                    }
                    if (name == null && result.getScanRecord() != null) {
                        name = result.getScanRecord().getDeviceName();
                    }
                    found.put(result.getDevice().getAddress(), name == null ? "" : name);
                }
            };
            setStatus("Scanning for Bluetooth LE devices (8 seconds)...", Color.parseColor("#555555"));
            try {
                scanner.startScan(callback);
            } catch (SecurityException e) {
                setStatus("Bluetooth scan permission was not granted.", RED);
                return;
            }
            ui.postDelayed(() -> {
                try {
                    scanner.stopScan(callback);
                } catch (SecurityException ignored) {
                    // scan ends on its own
                }
                showBleChoices(found);
            }, 8000);
        });
    }

    private void showBleChoices(Map<String, String> found) {
        final List<String> addresses = new ArrayList<>(found.keySet());
        addresses.sort((a, b) -> {
            boolean la = ADAPTER_NAME.matcher(found.get(a)).find();
            boolean lb = ADAPTER_NAME.matcher(found.get(b)).find();
            return la == lb ? found.get(a).compareToIgnoreCase(found.get(b)) : la ? -1 : 1;
        });
        if (addresses.isEmpty()) {
            setStatus("No Bluetooth LE devices found. Is the adapter plugged in with the ignition on?", ORANGE);
            return;
        }
        final String[] labels = new String[addresses.size()];
        for (int i = 0; i < labels.length; i++) {
            String name = found.get(addresses.get(i));
            labels[i] = (ADAPTER_NAME.matcher(name).find() ? "* " : "")
                    + (name.isEmpty() ? "(unnamed)" : name) + "  " + addresses.get(i);
        }
        setStatus("Found " + labels.length + " Bluetooth LE device(s).", Color.parseColor("#555555"));
        new AlertDialog.Builder(this).setTitle("Choose your adapter (* = looks like one)")
                .setItems(labels, (dialog, which) -> {
                    String address = addresses.get(which);
                    String name = found.get(address);
                    foundBle.put((name.isEmpty() ? address : name) + " (Bluetooth LE)", "ble:" + address);
                    refreshAdapters();
                    adapterSpinner.setSelection(adapterSpecs.indexOf("ble:" + address), false);
                    lastAdapterSelection = adapterSpinner.getSelectedItemPosition();
                })
                .setNegativeButton("Cancel", null).show();
    }

    /** Builds the way to open the chosen adapter; the work happens later on the worker thread. */
    private Controller.TransportFactory factoryFor(String spec, String carKey) {
        if (SIM.equals(spec)) {
            return () -> new Simulator.SimTransport(carKey, true);
        }
        if (WIFI.equals(spec)) {
            return () -> WifiTransport.open(getApplicationContext(), WifiTransport.DEFAULT_HOST,
                    WifiTransport.DEFAULT_PORT);
        }
        final BluetoothAdapter adapter = bluetooth();
        if (spec.startsWith("bt:")) {
            final String mac = spec.substring(3);
            return () -> BluetoothClassicTransport.open(adapter.getRemoteDevice(mac));
        }
        final String mac = spec.substring(4);
        return () -> BleTransport.open(getApplicationContext(), adapter.getRemoteDevice(mac));
    }

    // -- actions ---------------------------------------------------------------------------------

    private void connectClicked() {
        if (connected) {
            setStatus("Disconnecting...", Color.parseColor("#555555"));
            controller.disconnect();
            return;
        }
        String spec = currentSpec();
        if (spec == null || FIND_BLE.equals(spec)) {
            setStatus("Choose an adapter first.", RED);
            return;
        }
        final String carKey = carKeys.get(carSpinner.getSelectedItemPosition());
        final Runnable start = () -> {
            if ((spec.startsWith("bt:") || spec.startsWith("ble:")) && bluetooth() == null) {
                setStatus("This phone has no Bluetooth.", RED);
                return;
            }
            setBusy(true);
            setStatus("Connecting... (K-line cars can take over 10 seconds)", Color.parseColor("#555555"));
            controller.connect(factoryFor(spec, carKey), carKey);
        };
        if (spec.startsWith("bt:") || spec.startsWith("ble:")) {
            withBluetoothPermission(false, start);
        } else {
            start.run();
        }
    }

    private void testAdapter() {
        String spec = currentSpec();
        if (spec == null || FIND_BLE.equals(spec) || connected) {
            setStatus(connected ? "Disconnect first to test the adapter." : "Choose an adapter first.", ORANGE);
            return;
        }
        final String carKey = carKeys.get(carSpinner.getSelectedItemPosition());
        final Runnable start = () -> {
            setBusy(true);
            setStatus("Testing the adapter...", Color.parseColor("#555555"));
            controller.probeAdapter(factoryFor(spec, carKey));
        };
        if (spec.startsWith("bt:") || spec.startsWith("ble:")) {
            withBluetoothPermission(false, start);
        } else {
            start.run();
        }
    }

    // -- detecting the car -------------------------------------------------------------------------

    private Map<String, String> rememberedCars() {
        Map<String, String> remembered = new LinkedHashMap<>();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            if (e.getKey().startsWith(PREF_KNOWN)) {
                remembered.put(e.getKey().substring(PREF_KNOWN.length()), String.valueOf(e.getValue()));
            }
        }
        return remembered;
    }

    private void detectCar() {
        String spec = currentSpec();
        if (spec == null || FIND_BLE.equals(spec) || OTHER_BT.equals(spec) || connected) {
            setStatus(connected ? "Disconnect first to detect the car." : "Choose an adapter first.", ORANGE);
            return;
        }
        final String simulated = carKeys.get(carSpinner.getSelectedItemPosition());
        final Runnable start = () -> {
            setBusy(true);
            setStatus("Detecting the car... (can take up to a minute)", Color.parseColor("#555555"));
            controller.identify(factoryFor(spec, simulated), rememberedCars());
        };
        if (spec.startsWith("bt:") || spec.startsWith("ble:")) {
            withBluetoothPermission(false, start);
        } else {
            start.run();
        }
    }

    private void setBusy(boolean busy) {
        connecting = busy;
        if (busy) {
            showLinkState(LinkState.CONNECTING);
        }
        connectButton.setEnabled(!busy);
        detectButton.setEnabled(!busy);
        testButton.setEnabled(!busy);
    }

    private void onIdentity(Discovery.Identity id) {
        setBusy(false);
        String title = Cars.ALL.get(id.match).title;
        String heading = id.confidence.equals("VIN") ? "From the VIN"
                : id.confidence.equals("remembered") ? "Recognised"
                : id.confidence.equals("likely") ? "Probably (please confirm)" : "Not recognised";
        setStatus(heading + ": " + title, id.confidence.equals("unknown") ? ORANGE : GREEN);
        appendLog("Detected: " + title + " (" + id.confidence + ")\n" + id.toText());

        TextView message = text(title + "\n" + id.reason + "\n\n" + id.toText(), 14, INK, false);
        message.setTextIsSelectable(true);
        message.setPadding(dp(20), dp(8), dp(20), dp(8));
        ScrollView scrolling = new ScrollView(this);
        scrolling.addView(message);
        new AlertDialog.Builder(this).setTitle(heading).setView(scrolling)
                .setPositiveButton("Use and connect", (d, w) -> useCar(id, id.match))
                .setNeutralButton("Other car...", (d, w) -> chooseCarFor(id))
                .setNegativeButton("Close", null).show();
    }

    private void chooseCarFor(Discovery.Identity id) {
        String[] titles = new String[carKeys.size()];
        for (int i = 0; i < titles.length; i++) {
            titles[i] = Cars.ALL.get(carKeys.get(i)).title;
        }
        new AlertDialog.Builder(this).setTitle("Which car is it?")
                .setItems(titles, (d, which) -> useCar(id, carKeys.get(which)))
                .setNegativeButton("Cancel", null).show();
    }

    /** Your answer is remembered for these electronics, on this phone only. */
    private void useCar(Discovery.Identity id, String key) {
        if (!SIM.equals(currentSpec())) {
            prefs.edit().putString(PREF_KNOWN + id.fingerprint(), key).apply();
        }
        prefs.edit().putString(PREF_CAR, key).apply();
        carSpinner.setSelection(carKeys.indexOf(key), false);
        connectClicked();
    }

    // -- saved reports -----------------------------------------------------------------------------

    private void showPastReports() {
        File[] files = new File(getFilesDir(), "reports").listFiles();
        if (files == null || files.length == 0) {
            Toast.makeText(this, "No saved reports yet.", Toast.LENGTH_SHORT).show();
            return;
        }
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        String[] labels = new String[files.length];
        for (int i = 0; i < files.length; i++) {
            labels[i] = files[i].getName().replace(".md", "");
        }
        new AlertDialog.Builder(this).setTitle("Past reports (newest first)")
                .setItems(labels, (d, which) -> openReport(files[which]))
                .setNegativeButton("Cancel", null).show();
    }

    private void openReport(File file) {
        try {
            // older reports may still name the adapter's address: remove it before showing or sharing
            lastReport = Scan.scrub(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            shownReport = file;
            scanNote.setText("Saved report " + file.getName().replace(".md", ""));
            findings.setText(lastReport);
        } catch (IOException e) {
            Toast.makeText(this, "Could not open that report.", Toast.LENGTH_SHORT).show();
        }
    }

    private void deleteShownReport() {
        if (shownReport == null || !shownReport.exists()) {
            Toast.makeText(this, "Open a past report first.", Toast.LENGTH_SHORT).show();
            return;
        }
        final File file = shownReport;
        new AlertDialog.Builder(this).setTitle("Delete report")
                .setMessage("Delete " + file.getName().replace(".md", "") + " from this phone?")
                .setPositiveButton("Delete", (d, w) -> {
                    if (file.delete()) {
                        shownReport = null;
                        lastReport = null;
                        findings.setText("");
                        scanNote.setText("Report deleted.");
                    }
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void togglePause() {
        paused = !paused;
        pauseButton.setText(paused ? "Resume" : "Pause");
        controller.setPolling(!paused);
    }

    private void readCodes() {
        codesNote.setText("Reading...");
        controller.readDtcs();
    }

    private void confirmClear() {
        if (!connected) {
            setStatus("Connect to a car first.", RED);
            return;
        }
        new AlertDialog.Builder(this).setTitle("Clear fault codes")
                .setMessage("Clearing erases fault codes, the freeze frame and readiness status. It does not "
                        + "repair anything, and the engine must be OFF.\n\nRun a full scan first if you want "
                        + "a record.\n\nClear the codes now?")
                .setPositiveButton("Clear", (d, w) -> controller.clearCodes())
                .setNegativeButton("Cancel", null).show();
    }

    private void runScan() {
        if (!connected) {
            setStatus("Connect to a car first.", RED);
            return;
        }
        scanButton.setEnabled(false);
        scanNote.setText("Scanning... (this can take a minute on K-line cars)");
        findings.setText("");
        controller.scan();
    }

    private void shareReport() {
        if (lastReport == null) {
            Toast.makeText(this, "Run a full scan first.", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "OBD Garage scan report");
        send.putExtra(Intent.EXTRA_TEXT, lastReport);
        startActivity(Intent.createChooser(send, "Share report"));   // you choose where it goes
    }

    private void shareRawLog() {
        String body = traffic.shareText(100_000);   // larger texts cannot be handed to other apps
        if (body == null) {
            Toast.makeText(this, "Nothing recorded yet. Connect first.", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "OBD Garage raw adapter log");
        send.putExtra(Intent.EXTRA_TEXT, body);
        startActivity(Intent.createChooser(send, "Share raw log"));   // you choose where it goes
    }

    private void confirmDeleteLogs() {
        new AlertDialog.Builder(this).setTitle("Delete raw logs")
                .setMessage("Delete all recorded adapter traffic from this phone? Scan reports are kept.")
                .setPositiveButton("Delete", (d, w) -> {
                    traffic.deleteAll();
                    Toast.makeText(this, "Raw logs deleted.", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null).show();
    }

    // -- events from the worker ------------------------------------------------------------------

    /** The light and word in the top right corner. */
    private void showLinkState(LinkState state) {
        linkState = state;
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(state.color);
        circle.setStroke(dp(1), Color.parseColor("#33000000"));
        led.setBackground(circle);
        ledLabel.setText(state.label);
        ledLabel.setTextColor(state.color);
        ledLabel.setContentDescription("Adapter status: " + state.label);
    }

    @SuppressWarnings("unchecked")
    private void onEvent(String name, Object payload) {
        boolean simulated = payload instanceof Controller.Connected && ((Controller.Connected) payload).simulated;
        hadSession = hadSession || name.equals("connected");
        LinkState next = linkState.after(name, simulated, hadSession);
        if (next != linkState) {
            showLinkState(next);
        }
        switch (name) {
            case "connected":
                onConnected((Controller.Connected) payload);
                break;
            case "disconnected":
                onDisconnected();
                break;
            case "sample":
                if (!paused) {
                    onSample((Map<String, Object>) payload);
                }
                break;
            case "dtcs":
                onDtcs((Map<String, Map<String, List<String>>>) payload);
                break;
            case "cleared":
                codesNote.setText(Boolean.TRUE.equals(payload)
                        ? "The car accepted the clear request. Turn the ignition off for 30 s."
                        : "No confirmation from the car; read the codes again.");
                controller.readDtcs();
                break;
            case "scan":
                onScan((Scan.Result) payload);
                break;
            case "adapter":
                onAdapter((Elm327.AdapterInfo) payload);
                break;
            case "identity":
                onIdentity((Discovery.Identity) payload);
                break;
            case "codestatus":
                codeStatus = (String) payload;
                break;
            case "trip":
                tripText.setText((String) payload);
                break;
            case "reconnecting":
                setBusy(true);
                setStatus("Link lost. Trying once to reconnect...", ORANGE);
                break;
            case "log":
                appendLog((String) payload);
                break;
            case "notice":
                setStatus((String) payload, ORANGE);
                Toast.makeText(this, (String) payload, Toast.LENGTH_LONG).show();
                break;
            case "error":
                onError((Controller.ErrorInfo) payload);
                break;
            default:
                break;
        }
    }

    private void onConnected(Controller.Connected info) {
        setBusy(false);
        connected = true;
        paused = false;
        car = Cars.ALL.get(info.car);
        connectButton.setText("Disconnect");
        pauseButton.setText("Pause");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String volts = info.voltage == null ? "" : "  |  " + Pids.format(info.voltage) + " V";
        setStatus((info.simulated ? "SIMULATED  " : "") + "Connected: " + info.protocol + "  |  modules "
                + String.join(", ", info.ecus) + volts, GREEN);
        setPickersVisible(false);   // free the screen for the live values
        hint.setText("Tap a tile to graph it." + (info.simulated ? "  (demo data, not a real car)" : ""));
        graph.setVisibility(View.VISIBLE);
        pauseButton.setVisibility(View.VISIBLE);
        makeTiles(info.keys);
        dashboardScroll.post(() -> dashboardScroll.scrollTo(0, 0));
    }

    /** While connected the car and adapter pickers are hidden, leaving room for the live data. */
    private void setPickersVisible(boolean visible) {
        int state = visible ? View.VISIBLE : View.GONE;
        carSpinner.setVisibility(state);
        adapterSpinner.setVisibility(state);
        testButton.setVisibility(state);
        detectButton.setVisibility(state);
        carInfo.setVisibility(state);
    }

    private void onDisconnected() {
        connecting = false;
        connected = false;
        connectButton.setText("Connect");
        connectButton.setEnabled(true);
        scanButton.setEnabled(true);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (status.getCurrentTextColor() != RED) {   // keep an error message visible
            setStatus(linkState.label, Color.parseColor("#555555"));   // same words as the light
        }
        tileGrid.removeAllViews();
        tiles.clear();
        history.clear();
        hint.setText("");
        graph.setVisibility(View.GONE);
        pauseButton.setVisibility(View.GONE);
        setPickersVisible(true);
        showCarInfo();
    }

    private void onError(Controller.ErrorInfo info) {
        setBusy(false);
        scanButton.setEnabled(true);
        scanNote.setText("");
        appendLog("ERROR (" + info.job + "): " + info.message);
        String first = info.message == null ? "Error" : info.message.split("\n")[0];
        if ("poll".equals(info.job)) {
            first = "Lost the link to the adapter. Check the ignition is on and the adapter is plugged in.";
        }
        setStatus(first, RED);
        if (!"poll".equals(info.job)) {
            new AlertDialog.Builder(this).setTitle("OBD Garage").setMessage(info.message)
                    .setPositiveButton("OK", null).show();
        }
    }

    private void onAdapter(Elm327.AdapterInfo info) {
        setBusy(false);
        StringBuilder sb = new StringBuilder();
        sb.append("Reports itself as: ").append(info.version).append('\n');
        sb.append("Description: ").append(info.description == null ? "not reported" : info.description).append('\n');
        sb.append("STN chip: ").append(info.stn == null ? "no (ELM327-compatible)" : info.stn).append('\n');
        sb.append("Voltage at port: ").append(info.voltage == null ? "?" : Pids.format(info.voltage)).append(" V\n");
        sb.append("\nFirmware command check:\n");
        for (String[] p : info.probes) {
            sb.append("  ").append(p[2].equals("ok") ? "ok      " : "MISSING ").append(p[0]).append("  ")
                    .append(p[1]).append('\n');
        }
        sb.append("\nAccepting a command does not prove it works; a real scan of each car does.");
        appendLog(sb.toString());
        setStatus("Adapter: " + info.version, GREEN);
        new AlertDialog.Builder(this).setTitle("Adapter test").setMessage(sb.toString())
                .setPositiveButton("OK", null).show();
    }

    private void onSample(Map<String, Object> values) {
        for (Map.Entry<String, Object> e : values.entrySet()) {
            Tile tile = tiles.get(e.getKey());
            if (tile == null || !(e.getValue() instanceof Double)) {
                continue;
            }
            double v = (Double) e.getValue();
            tile.lo = tile.lo == null ? v : Math.min(tile.lo, v);
            tile.hi = tile.hi == null ? v : Math.max(tile.hi, v);
            ArrayDeque<Double> h = history.get(e.getKey());
            h.addLast(v);
            while (h.size() > GraphView.CAPACITY) {
                h.removeFirst();
            }
            tile.value.setText(Pids.format(v));
            tile.value.setTextColor(colorFor(e.getKey(), v));
            tile.detail.setText(tile.unit + "   min " + Pids.format(tile.lo) + "  max " + Pids.format(tile.hi));
        }
        drawGraph();
    }

    private int colorFor(String key, double v) {
        if (key.equals("coolant") && car != null) {
            return v > car.coolantHigh ? RED : v < car.coolantLow ? BLUE : INK;
        }
        if (key.equals("stft1") || key.equals("ltft1")) {
            return Math.abs(v) > 20 ? RED : Math.abs(v) > 10 ? ORANGE : INK;
        }
        return INK;
    }

    private void onDtcs(Map<String, Map<String, List<String>>> result) {
        StringBuilder sb = new StringBuilder();
        String make = car == null ? null : car.key;
        for (Map.Entry<String, Map<String, List<String>>> kind : result.entrySet()) {
            String title = kind.getKey().substring(0, 1).toUpperCase(Locale.ROOT) + kind.getKey().substring(1);
            sb.append(title).append(" codes:\n");
            if (kind.getValue() == null) {
                sb.append("  no answer (not supported or read failed)\n\n");
                continue;
            }
            boolean any = false;
            for (Map.Entry<String, List<String>> e : kind.getValue().entrySet()) {
                for (String code : e.getValue()) {
                    any = true;
                    sb.append("  ").append(code).append("  [module ").append(e.getKey()).append("]\n    ")
                            .append(Dtc.describe(code, make)).append('\n');
                }
            }
            sb.append(any ? "\n" : "  none\n\n");
        }
        codesText.setText(sb.toString().trim());
        codesNote.setText(Scan.codesHeadline(result)
                + (Scan.codesUnanswered(result) && codeStatus != null ? "\n" + codeStatus : ""));
        codesNote.setTextColor(Scan.codesUnanswered(result) ? RED : INK);
    }

    private void onScan(Scan.Result result) {
        scanButton.setEnabled(true);
        Map<String, String> marks = new LinkedHashMap<>();
        marks.put("bad", "FAULT");
        marks.put("warn", "CHECK");
        marks.put("ok", "OK");
        marks.put("info", "NOTE");
        StringBuilder sb = new StringBuilder();
        for (Scan.Finding f : result.findings) {
            sb.append('[').append(marks.get(f.severity)).append("] ").append(f.text).append("\n\n");
        }
        lastReport = Scan.toMarkdown(result);
        String saved = saveReport(Scan.fileName(result), lastReport);
        shownReport = saved == null ? null : new File(saved);
        findings.setText(sb.toString().trim());
        scanNote.setText(saved == null ? "Done. (Could not save a copy.)"
                : "Done. A copy is saved in the app's private storage; tap Share report to send it.");
    }

    private String saveReport(String fileName, String content) {
        File folder = new File(getFilesDir(), "reports");
        if (!folder.exists() && !folder.mkdirs()) {
            return null;
        }
        File file = new File(folder, fileName);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            return file.getPath();
        } catch (IOException e) {
            return null;
        }
    }

    // -- helpers -----------------------------------------------------------------------------------

    private void setStatus(String message, int color) {
        status.setText(message);
        status.setTextColor(color);
    }

    private void appendLog(String line) {
        log.append(line).append('\n');
        if (log.length() > 20000) {
            log.delete(0, log.length() - 15000);
        }
        logText.setText(log.toString());
    }

    private void carChosen() {
        prefs.edit().putString(PREF_CAR, carKeys.get(carSpinner.getSelectedItemPosition())).apply();
        showCarInfo();
    }

    private void showCarInfo() {
        if (connected) {
            return;
        }
        Cars.Car chosen = Cars.ALL.get(carKeys.get(carSpinner.getSelectedItemPosition()));
        StringBuilder sb = new StringBuilder("OBD port: ").append(chosen.portLocation).append("\n");
        for (String note : chosen.notes) {
            sb.append("• ").append(note).append('\n');
        }
        sb.append("(General expectations, not verified on your car.)");
        carInfo.setText(sb.toString());
        carInfo.setVisibility(View.VISIBLE);
    }

    private GradientDrawable border(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.WHITE);
        d.setStroke(dp(2), color);
        return d;
    }

    private void makeTiles(List<String> keys) {
        tileGrid.removeAllViews();
        tiles.clear();
        history.clear();
        for (String key : keys) {
            final Tile tile = new Tile();
            tile.title = Derived.title(key);
            tile.unit = Derived.unit(key);
            tile.frame = new LinearLayout(this);
            tile.frame.setOrientation(LinearLayout.VERTICAL);
            tile.frame.setPadding(dp(10), dp(6), dp(10), dp(6));
            tile.frame.setBackground(border(BORDER));
            tile.frame.addView(text(tile.title, 12, Color.parseColor("#555555"), false));
            tile.value = text("--", 24, INK, true);
            tile.frame.addView(tile.value);
            tile.detail = text(tile.unit, 11, Color.parseColor("#888888"), false);
            tile.frame.addView(tile.detail);
            final String tileKey = key;
            tile.frame.setOnClickListener(v -> select(tileKey));
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f));
            lp.width = 0;
            lp.setMargins(dp(4), dp(4), dp(4), dp(4));
            lp.setGravity(Gravity.FILL_HORIZONTAL);
            tileGrid.addView(tile.frame, lp);
            tiles.put(key, tile);
            history.put(key, new ArrayDeque<>());
        }
        select(tiles.containsKey(selected) ? selected : keys.get(0));
    }

    private void select(String key) {
        selected = key;
        controller.setFocus(key);   // on K-line cars the graphed value is then read more often
        for (Map.Entry<String, Tile> e : tiles.entrySet()) {
            e.getValue().frame.setBackground(border(e.getKey().equals(key) ? BLUE : BORDER));
        }
        drawGraph();
    }

    private void drawGraph() {
        Tile tile = tiles.get(selected);
        if (tile == null) {
            return;
        }
        graph.setSeries(tile.title + " (" + tile.unit + ")", history.get(selected));
    }
}
