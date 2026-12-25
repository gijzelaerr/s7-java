package io.github.gijzelaerr.s7;

import java.util.OptionalInt;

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

    /**
     * The code the PLC refused the request with, or empty when the failure is not a refusal: the error class and code
     * of a reply such as {@code 0xD401}, or the return code of an item such as {@code 0x0A} (object does not exist).
     */
    public OptionalInt getErrorCode() {
        return errorCode == null ? OptionalInt.empty() : OptionalInt.of(errorCode);
    }

    Integer errorCodeOrNull() {
        return errorCode;
    }
}
