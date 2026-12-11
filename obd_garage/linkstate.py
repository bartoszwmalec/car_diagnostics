"""What the status light in the top right corner shows, and when it changes."""

NOT_CONNECTED = "Not connected"   # nothing tried yet
CONNECTING = "Connecting"         # busy talking to the adapter
SIMULATION = "Simulation"         # demo data, no real car
CONNECTED = "Connected"           # a real car is answering
DISCONNECTED = "Disconnected"     # a session ended normally
FAILURE = "Failure"               # could not connect, or the link was lost

COLORS = {
    NOT_CONNECTED: "#9e9e9e",  # grey
    CONNECTING: "#f9a825",     # amber
    SIMULATION: "#6a1b9a",     # purple
    CONNECTED: "#2e7d32",      # green
    DISCONNECTED: "#e65100",   # orange
    FAILURE: "#c62828",        # red
}


def after(state, event, simulated=False, had_session=False):
    """The state following a Controller event."""
    if event == "connected":
        return SIMULATION if simulated else CONNECTED
    if event == "reconnecting":
        return CONNECTING
    if event == "error":
        return FAILURE
    if event == "disconnected":
        return FAILURE if state == FAILURE else DISCONNECTED  # keep the failure visible
    if event == "identity":  # a one-off check that does not stay connected
        return DISCONNECTED if had_session else NOT_CONNECTED
    return state
