package dev.obdgarage.engine;

/** The adapter or car did not behave as expected. */
public class ElmException extends Exception {
    private static final long serialVersionUID = 1L;

    public ElmException(String message) {
        super(message);
    }
}
