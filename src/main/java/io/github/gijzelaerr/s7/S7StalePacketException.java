package io.github.gijzelaerr.s7;

/** A reply carried an older PDU reference than the request (a stale reply). */
public class S7StalePacketException extends S7ProtocolException {
    private static final long serialVersionUID = 1L;

    public S7StalePacketException(String message) {
        super(message);
    }

    public S7StalePacketException(String message, Integer errorCode) {
        super(message, errorCode);
    }

    public S7StalePacketException(String message, Throwable cause) {
        super(message, cause);
    }
}
