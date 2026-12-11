package dev.obdgarage.engine;

/** What the status light in the top right corner shows, and when it changes. */
public enum LinkState {
    NOT_CONNECTED("Not connected", 0xFF9E9E9E),   // grey: nothing tried yet
    CONNECTING("Connecting", 0xFFF9A825),         // amber: busy talking to the adapter
    SIMULATION("Simulation", 0xFF6A1B9A),         // purple: demo data, no real car
    CONNECTED("Connected", 0xFF2E7D32),           // green: a real car is answering
    DISCONNECTED("Disconnected", 0xFFE65100),     // orange: a session ended normally
    FAILURE("Failure", 0xFFC62828);               // red: could not connect, or the link was lost

    public final String label;
    /** ARGB */
    public final int color;

    LinkState(String label, int color) {
        this.label = label;
        this.color = color;
    }

    public boolean isLive() {
        return this == SIMULATION || this == CONNECTED;
    }

    /**
     * The state after a Controller event.
     *
     * @param simulated  for "connected": whether the car is the simulator
     * @param hadSession whether a car was connected earlier since the app started
     */
    public LinkState after(String event, boolean simulated, boolean hadSession) {
        switch (event) {
            case "connected":
                return simulated ? SIMULATION : CONNECTED;
            case "reconnecting":
                return CONNECTING;
            case "error":
                return FAILURE;
            case "disconnected":
                return this == FAILURE ? FAILURE : DISCONNECTED;   // keep the failure visible
            case "identity":
            case "adapter":
                // a one-off check that does not stay connected
                return hadSession ? DISCONNECTED : NOT_CONNECTED;
            default:
                return this;
        }
    }
}
