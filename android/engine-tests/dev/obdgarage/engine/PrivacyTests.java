package dev.obdgarage.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The app's privacy promise, enforced on the project files. Run from the android folder. */
final class PrivacyTests {
    private PrivacyTests() {
    }

    private static final Path APP = Paths.get("app");
    private static final Set<String> ALLOWED_PERMISSIONS = new HashSet<>(Arrays.asList(
            "android.permission.BLUETOOTH", "android.permission.BLUETOOTH_ADMIN",
            "android.permission.ACCESS_FINE_LOCATION", "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN", "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE"));
    /** Words that would appear in the build files of an app with ad, analytics or tracking SDKs. */
    private static final String[] FORBIDDEN = {"admob", "firebase", "crashlytics", "appsflyer", "adjust",
            "facebook", "sentry", "play-services", "googleads", "doubleclick", "mixpanel", "onesignal",
            "applovin", "unity3d", "ironsource", "flurry", "amplitude", "advertising_id", "ad_id",
            "adservices", "read_phone_state", "read_contacts", "record_audio", "camera"};

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static List<Path> sources() throws IOException {
        try (Stream<Path> walk = Files.walk(APP.resolve("src/main/java"))) {
            return walk.filter(p -> p.toString().endsWith(".java")).collect(Collectors.toList());
        }
    }

    static void register() {
        EngineTests.test("privacy: the app declares no library dependencies", () -> {
            String gradle = read(APP.resolve("build.gradle"));
            Matcher m = Pattern.compile("(?m)^\\s*(implementation|api|compileOnly|runtimeOnly|annotationProcessor|kapt)\\b")
                    .matcher(gradle);
            EngineTests.check(!m.find(), "build.gradle declares a dependency: " + (m.find(0) ? m.group() : ""));
        });
        EngineTests.test("privacy: no ad, analytics or tracking words in build files, manifest or code", () -> {
            List<Path> files = new ArrayList<>(sources());
            files.add(APP.resolve("build.gradle"));
            files.add(Paths.get("build.gradle"));
            files.add(Paths.get("settings.gradle"));
            files.add(APP.resolve("src/main/AndroidManifest.xml"));
            for (Path file : files) {
                String text = read(file).toLowerCase();
                for (String word : FORBIDDEN) {
                    // whole words only: "adjustable timeout" is not the Adjust tracking SDK
                    Pattern whole = Pattern.compile("(?<![a-z0-9])" + Pattern.quote(word) + "(?![a-z])");
                    EngineTests.check(!whole.matcher(text).find(), file + " mentions '" + word + "'");
                }
            }
        });
        EngineTests.test("privacy: manifest asks only for the expected permissions and disables backup", () -> {
            String manifest = read(APP.resolve("src/main/AndroidManifest.xml"));
            Matcher m = Pattern.compile("<uses-permission\\s+android:name=\"([^\"]+)\"").matcher(manifest);
            int count = 0;
            while (m.find()) {
                count++;
                EngineTests.check(ALLOWED_PERMISSIONS.contains(m.group(1)), "unexpected permission " + m.group(1));
            }
            EngineTests.check(count > 0, "no permissions found");
            EngineTests.check(manifest.contains("android:allowBackup=\"false\""), "backup must be disabled");
            EngineTests.check(manifest.contains("android:usesCleartextTraffic=\"false\""), "cleartext traffic");
            EngineTests.check(manifest.contains("neverForLocation"), "Bluetooth scan must not derive location");
        });
        EngineTests.test("privacy: only own, Android and Java classes are imported", () -> {
            Pattern imports = Pattern.compile("(?m)^import\\s+(static\\s+)?([a-zA-Z0-9_.]+)");
            for (Path file : sources()) {
                Matcher m = imports.matcher(read(file));
                while (m.find()) {
                    String name = m.group(2);
                    EngineTests.check(name.startsWith("android.") || name.startsWith("java.")
                                    || name.startsWith("javax.") || name.startsWith("dev.obdgarage."),
                            file + " imports " + name);
                }
            }
        });
        EngineTests.test("privacy: network sockets exist only in the Wi-Fi transport, behind the address rule", () -> {
            for (Path file : sources()) {
                String text = read(file);
                boolean usesNet = text.contains("import java.net.");
                if (file.getFileName().toString().equals("WifiTransport.java")) {
                    EngineTests.check(usesNet, "expected the Wi-Fi transport to use java.net");
                    EngineTests.check(text.contains("AddressRules.requirePrivate(host)"),
                            "Wi-Fi transport must check the address first");
                } else {
                    EngineTests.check(!usesNet, file + " must not use java.net");
                }
                EngineTests.check(!text.contains("http://") && !text.contains("https://"),
                        file + " contains a web address");
                EngineTests.check(!text.contains("HttpURLConnection") && !text.contains("WebView"),
                        file + " uses web components");
            }
        });
    }
}
