package io.github.gijzelaerr.s7;

/** The PLC refused a password. */
public class S7AuthenticationException extends S7Exception {
    private static final long serialVersionUID = 1L;

    public S7AuthenticationException(String message) {
        super(message);
    }

    public S7AuthenticationException(String message, Integer errorCode) {
        super(message, errorCode);
    }

    public S7AuthenticationException(String message, Throwable cause) {
        super(message, cause);
    }
}
