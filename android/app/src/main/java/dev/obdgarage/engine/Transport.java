package dev.obdgarage.engine;

/** A byte pipe to the adapter. Implementations: Bluetooth, BLE, Wi-Fi, simulator. */
public interface Transport {
    String description();

    void write(byte[] data) throws TransportException;

    /** Returns whatever has arrived within timeoutMs, or an empty array. */
    byte[] read(int timeoutMs) throws TransportException;

    void close();

    default boolean isSimulated() {
        return false;
    }
}
