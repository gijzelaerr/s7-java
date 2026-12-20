package io.github.gijzelaerr.s7;

/** The peer sent something the protocol does not allow, or refused the request. */
public class S7ProtocolException extends S7Exception {
    private static final long serialVersionUID = 1L;

    public S7ProtocolException(String message) {
        super(message);
    }

    public S7ProtocolException(String message, Integer errorCode) {
        super(message, errorCode);
    }

    public S7ProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
