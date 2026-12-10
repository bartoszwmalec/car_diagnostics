package dev.obdgarage.app;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import dev.obdgarage.engine.Transport;
import dev.obdgarage.engine.TransportException;

/**
 * Bluetooth LE: the Vgate iCar2 "Bluetooth 4.0" version. Not tested with real hardware.
 * Finds a notify characteristic and a write characteristic, preferring layouts known
 * from ELM327 BLE adapters.
 */
@SuppressLint({"MissingPermission", "deprecation"})
final class BleTransport implements Transport {
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    /** {service, notify characteristic, write characteristic} */
    private static final String[][] KNOWN = {
            {"e7810a71-73ae-499d-8c15-faa9aef0c3f2", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
                    "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f"},
            {"0000fff0-0000-1000-8000-00805f9b34fb", "0000fff1-0000-1000-8000-00805f9b34fb",
                    "0000fff2-0000-1000-8000-00805f9b34fb"},
            {"0000ffe0-0000-1000-8000-00805f9b34fb", "0000ffe1-0000-1000-8000-00805f9b34fb",
                    "0000ffe1-0000-1000-8000-00805f9b34fb"}};

    private final LinkedBlockingQueue<byte[]> received = new LinkedBlockingQueue<>();
    private final Semaphore writeDone = new Semaphore(0);
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile boolean connected;
    private volatile String failure;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeCharacteristic;
    private boolean writeWithoutResponse;
    private final String name;

    private BleTransport(String name) {
        this.name = name;
    }

    static BleTransport open(Context context, BluetoothDevice device) throws TransportException {
        String label = "adapter";   // never the address: this text ends up in reports
        try {
            if (device.getName() != null) {
                label = device.getName();
            }
        } catch (SecurityException ignored) {
            // name is only a label
        }
        BleTransport transport = new BleTransport(label);
        try {
            transport.gatt = device.connectGatt(context, false, transport.callback, BluetoothDevice.TRANSPORT_LE);
            if (!transport.ready.await(20, TimeUnit.SECONDS)) {
                transport.close();
                throw new TransportException("Bluetooth LE connection to " + label + " timed out. "
                        + "Is the ignition on, and no other phone connected to the adapter?");
            }
            if (transport.failure != null) {
                String reason = transport.failure;
                transport.close();
                throw new TransportException(reason);
            }
            return transport;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            transport.close();
            throw new TransportException("Interrupted while connecting.");
        } catch (SecurityException e) {
            throw new TransportException("Bluetooth permission was not granted.", e);
        }
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false;
                if (ready.getCount() > 0) {
                    failure = "The Bluetooth LE adapter disconnected (status " + status + ").";
                    ready.countDown();
                }
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattCharacteristic notify = null;
            BluetoothGattCharacteristic write = null;
            for (String[] known : KNOWN) {
                BluetoothGattService service = g.getService(UUID.fromString(known[0]));
                if (service != null) {
                    notify = service.getCharacteristic(UUID.fromString(known[1]));
                    write = service.getCharacteristic(UUID.fromString(known[2]));
                    if (notify != null && write != null) {
                        break;
                    }
                }
            }
            if (notify == null || write == null) {
                for (BluetoothGattService service : g.getServices()) {
                    String id = service.getUuid().toString().toLowerCase(Locale.ROOT);
                    if (id.startsWith("00001800") || id.startsWith("00001801") || id.startsWith("0000180a")) {
                        continue;   // standard info services never carry serial data
                    }
                    BluetoothGattCharacteristic n = null;
                    BluetoothGattCharacteristic w = null;
                    for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                        int p = c.getProperties();
                        if (n == null && (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                                | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) {
                            n = c;
                        }
                        if (w == null && (p & (BluetoothGattCharacteristic.PROPERTY_WRITE
                                | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) {
                            w = c;
                        }
                    }
                    if (n != null && w != null) {
                        notify = n;
                        write = w;
                        break;
                    }
                }
            }
            if (notify == null || write == null) {
                failure = "Connected, but found no serial-like characteristics on this device.";
                ready.countDown();
                return;
            }
            writeCharacteristic = write;
            writeWithoutResponse = (write.getProperties()
                    & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                    && (write.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0;
            g.setCharacteristicNotification(notify, true);
            BluetoothGattDescriptor descriptor = notify.getDescriptor(CCCD);
            if (descriptor == null) {
                connected = true;
                ready.countDown();
                return;
            }
            descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (!g.writeDescriptor(descriptor)) {
                failure = "Could not enable notifications on the adapter.";
                ready.countDown();
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            connected = true;
            ready.countDown();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] value = c.getValue();
            if (value != null) {
                received.add(value.clone());
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            writeDone.release();
        }
    };

    @Override
    public String description() {
        return "Bluetooth LE " + name;
    }

    @Override
    public void write(byte[] data) throws TransportException {
        if (!connected) {
            throw new TransportException("The Bluetooth LE adapter is not connected.");
        }
        try {
            // 20 bytes is the smallest payload every BLE adapter accepts.
            for (int i = 0; i < data.length; i += 20) {
                byte[] chunk = java.util.Arrays.copyOfRange(data, i, Math.min(data.length, i + 20));
                writeCharacteristic.setWriteType(writeWithoutResponse
                        ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                writeCharacteristic.setValue(chunk);
                writeDone.drainPermits();
                if (!gatt.writeCharacteristic(writeCharacteristic)) {
                    throw new TransportException("Bluetooth LE write was rejected.");
                }
                if (!writeDone.tryAcquire(3, TimeUnit.SECONDS)) {
                    throw new TransportException("Bluetooth LE write timed out.");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException("Interrupted while writing.");
        }
    }

    @Override
    public byte[] read(int timeoutMs) throws TransportException {
        try {
            byte[] first = received.poll(Math.max(timeoutMs, 1), TimeUnit.MILLISECONDS);
            if (first == null) {
                if (!connected) {
                    throw new TransportException("The Bluetooth LE adapter disconnected.");
                }
                return new byte[0];
            }
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            all.write(first, 0, first.length);
            byte[] more;
            while ((more = received.poll()) != null) {
                all.write(more, 0, more.length);
            }
            return all.toByteArray();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new byte[0];
        }
    }

    @Override
    public void close() {
        connected = false;
        if (gatt != null) {
            try {
                gatt.disconnect();
                gatt.close();
            } catch (SecurityException ignored) {
                // closing anyway
            }
            gatt = null;
        }
    }
}
