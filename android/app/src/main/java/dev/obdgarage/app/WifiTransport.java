package dev.obdgarage.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;

import dev.obdgarage.engine.AddressRules;
import dev.obdgarage.engine.Transport;
import dev.obdgarage.engine.TransportException;

/**
 * The Wi-Fi version of the adapter, which hosts its own network. This is the only
 * place in the app that opens a network socket, and it refuses any address that
 * is not on a private network.
 */
final class WifiTransport implements Transport {
    static final String DEFAULT_HOST = "192.168.0.10";
    static final int DEFAULT_PORT = 35000;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final String name;

    private WifiTransport(Socket socket, String name) throws IOException {
        this.socket = socket;
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
        this.name = name;
    }

    static WifiTransport open(Context context, String host, int port) throws TransportException {
        AddressRules.requirePrivate(host);
        Socket socket = null;
        try {
            // Use the Wi-Fi network itself, even though it has no internet access.
            Network wifi = findWifi(context);
            socket = wifi != null ? wifi.getSocketFactory().createSocket() : new Socket();
            socket.connect(new InetSocketAddress(host, port), 6000);
            socket.setTcpNoDelay(true);
            return new WifiTransport(socket, host + ":" + port);
        } catch (IOException e) {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // already failed
                }
            }
            throw new TransportException("Cannot reach the Wi-Fi adapter at " + host + ":" + port + " ("
                    + e.getMessage() + "). Is the phone connected to the adapter's Wi-Fi network? "
                    + "If Android offers to switch because it has no internet, stay connected.", e);
        }
    }

    private static Network findWifi(Context context) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return null;
        }
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return network;
            }
        }
        return null;
    }

    @Override
    public String description() {
        return "Wi-Fi " + name;
    }

    @Override
    public void write(byte[] data) throws TransportException {
        try {
            out.write(data);
            out.flush();
        } catch (IOException e) {
            throw new TransportException("Lost the connection to the adapter: " + e.getMessage(), e);
        }
    }

    @Override
    public byte[] read(int timeoutMs) throws TransportException {
        try {
            socket.setSoTimeout(Math.max(timeoutMs, 1));
            byte[] buffer = new byte[1024];
            int n = in.read(buffer);
            if (n < 0) {
                throw new TransportException("The adapter closed the connection.");
            }
            byte[] out = new byte[n];
            System.arraycopy(buffer, 0, out, 0, n);
            return out;
        } catch (SocketTimeoutException e) {
            return new byte[0];
        } catch (IOException e) {
            throw new TransportException("Lost the connection to the adapter: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing anyway
        }
    }
}
