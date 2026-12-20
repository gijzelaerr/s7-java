package io.github.gijzelaerr.s7;

/** Snap7 parameter numbers for {@code getParam} and {@code setParam}. */
public enum Parameter {
    LOCAL_PORT(1),
    REMOTE_PORT(2),
    PING_TIMEOUT(3),
    SEND_TIMEOUT(4),
    RECV_TIMEOUT(5),
    WORK_INTERVAL(6),
    SRC_REF(7),
    DST_REF(8),
    SRC_TSAP(9),
    PDU_REQUEST(10),
    MAX_CLIENTS(11),
    BSEND_TIMEOUT(12),
    BRECV_TIMEOUT(13),
    RECOVERY_TIME(14),
    KEEP_ALIVE_TIME(15);

    private final int number;

    Parameter(int number) {
        this.number = number;
    }

    /** The Snap7 parameter number. */
    public int number() {
        return number;
    }

    /** Whether a client accepts this parameter. */
    public boolean clientParameter() {
        return switch (this) {
            case LOCAL_PORT, WORK_INTERVAL, MAX_CLIENTS, BSEND_TIMEOUT, BRECV_TIMEOUT, RECOVERY_TIME, KEEP_ALIVE_TIME ->
                false;
            default -> true;
        };
    }
}
