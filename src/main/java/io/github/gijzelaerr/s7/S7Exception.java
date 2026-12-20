package io.github.gijzelaerr.s7;

/** Base class of every error this library raises for an S7 failure (python-snap7's {@code S7Error}). */
public class S7Exception extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final Integer errorCode;

    public S7Exception(String message) {
        this(message, null, null);
    }

    public S7Exception(String message, Integer errorCode) {
        this(message, errorCode, null);
    }

    public S7Exception(String message, Throwable cause) {
        this(message, null, cause);
    }

    public S7Exception(String message, Integer errorCode, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    /** The S7 error code that came with the failure, or {@code null}. */
    public Integer errorCode() {
        return errorCode;
    }
}
