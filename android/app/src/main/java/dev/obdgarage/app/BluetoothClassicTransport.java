package dev.obdgarage.app;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

import dev.obdgarage.engine.Transport;
import dev.obdgarage.engine.TransportException;

/** Classic Bluetooth (serial port profile): the Vgate iCar2 "Bluetooth 3.0" version. */
final class BluetoothClassicTransport implements Transport {
    private static final UUID SERIAL_PORT = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private final BluetoothSocket socket;
    private final InputStream in;
    private final OutputStream out;
    private final String name;

    private BluetoothClassicTransport(BluetoothSocket socket, String name) throws IOException {
        this.socket = socket;
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
        this.name = name;
    }

    @SuppressLint("MissingPermission")
    static BluetoothClassicTransport open(BluetoothDevice device) throws TransportException {
        String label = "adapter";   // never the address: this text ends up in reports
        try {
            if (device.getName() != null) {
                label = device.getName();
            }
        } catch (SecurityException ignored) {
            // name is only a label
        }
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            BluetoothSocket socket = null;
            try {
                socket = attempt == 0
                        ? device.createRfcommSocketToServiceRecord(SERIAL_PORT)
                        : device.createInsecureRfcommSocketToServiceRecord(SERIAL_PORT);
                socket.connect();
                return new BluetoothClassicTransport(socket, label);
            } catch (IOException e) {
                last = e;
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                        // already failed
                    }
                }
            } catch (SecurityException e) {
                throw new TransportException("Bluetooth permission was not granted.", e);
            }
        }
        throw new TransportException("Bluetooth connection to " + label + " failed (" + last.getMessage()
                + "). Check that the adapter is plugged in with the ignition on, paired in Android's "
                + "Bluetooth settings, and not connected to another phone or app.", last);
    }

    @Override
    public String description() {
        return "Bluetooth " + name;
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
        long deadline = System.currentTimeMillis() + Math.max(timeoutMs, 1);
        try {
            while (true) {
                int available = in.available();
                if (available > 0) {
                    byte[] buffer = new byte[available];
                    int n = in.read(buffer);
                    ByteArrayOutputStream result = new ByteArrayOutputStream();
                    if (n > 0) {
                        result.write(buffer, 0, n);
                    }
                    return result.toByteArray();
                }
                if (System.currentTimeMillis() >= deadline) {
                    return new byte[0];
                }
                Thread.sleep(5);
            }
        } catch (IOException e) {
            throw new TransportException("Lost the connection to the adapter: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new byte[0];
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
