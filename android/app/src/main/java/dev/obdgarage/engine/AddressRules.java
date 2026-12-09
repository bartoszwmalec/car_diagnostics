package dev.obdgarage.engine;

import java.util.regex.Pattern;

/**
 * Privacy rule: the app may only open network connections to a private
 * address (an OBD Wi-Fi adapter is on its own local network), never to the
 * internet. IP literals only, so no DNS lookup can ever leave the phone.
 */
public final class AddressRules {
    private static final Pattern IPV4 = Pattern.compile(
            "(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}");

    private AddressRules() {
    }

    public static boolean isPrivateIPv4(String host) {
        if (host == null || !IPV4.matcher(host).matches()) {
            return false;
        }
        String[] p = host.split("\\.");
        int a = Integer.parseInt(p[0]);
        int b = Integer.parseInt(p[1]);
        return a == 10
                || (a == 172 && b >= 16 && b <= 31)
                || (a == 192 && b == 168)
                || (a == 169 && b == 254)
                || a == 127;
    }

    public static void requirePrivate(String host) throws TransportException {
        if (!isPrivateIPv4(host)) {
            throw new TransportException("Refusing to connect to '" + host
                    + "': only private network addresses (like 192.168.0.10) are allowed.");
        }
    }
}
