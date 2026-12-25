package io.github.gijzelaerr.s7;

/** The operating state of a CPU. */
public enum CpuState {
    /** The CPU gave no state. */
    UNKNOWN(0),
    /** The CPU runs its program. */
    RUN(8),
    /** The CPU does not run its program: STOP, STARTUP, HOLD and every other state that is not RUN. */
    STOP(4);

    private final int code;

    CpuState(int code) {
        this.code = code;
    }

    /** The state's number in native Snap7 and in SZL 0x0424. */
    public int code() {
        return code;
    }
}
