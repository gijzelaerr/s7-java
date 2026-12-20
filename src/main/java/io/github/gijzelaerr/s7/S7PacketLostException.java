package io.github.gijzelaerr.s7;

/** A reply carried a newer PDU reference than the request (a lost packet). */
public class S7PacketLostException extends S7ProtocolException {
    private static final long serialVersionUID = 1L;

    public S7PacketLostException(String message) {
        super(message);
    }

    public S7PacketLostException(String message, Integer errorCode) {
        super(message, errorCode);
    }

    public S7PacketLostException(String message, Throwable cause) {
        super(message, cause);
    }
}
