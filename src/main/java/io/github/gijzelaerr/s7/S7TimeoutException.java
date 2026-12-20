package io.github.gijzelaerr.s7;

/** No reply arrived in time. */
public class S7TimeoutException extends S7Exception {
    private static final long serialVersionUID = 1L;

    public S7TimeoutException(String message) {
        super(message);
    }

    public S7TimeoutException(String message, Integer errorCode) {
        super(message, errorCode);
    }

    public S7TimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
