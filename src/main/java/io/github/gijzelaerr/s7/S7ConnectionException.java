package io.github.gijzelaerr.s7;

/** A connection could not be made, was lost or is not open. */
public class S7ConnectionException extends S7Exception {
    private static final long serialVersionUID = 1L;

    public S7ConnectionException(String message) {
        super(message);
    }

    public S7ConnectionException(String message, Integer errorCode) {
        super(message, errorCode);
    }

    public S7ConnectionException(String message, Throwable cause) {
        super(message, cause);
    }
}
