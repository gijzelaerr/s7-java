package io.github.gijzelaerr.s7;

/** S7 memory areas and their wire codes (python-snap7's {@code Area} and {@code S7Area}). */
public enum Area {
    /** Process inputs (I, E). */
    PE(0x81),
    /** Process outputs (Q, A). */
    PA(0x82),
    /** Markers (M, flags). */
    MK(0x83),
    /** Data blocks. */
    DB(0x84),
    /** S7-300/400 counters. */
    CT(0x1C),
    /** S7-300/400 timers. */
    TM(0x1D);

    private final int code;

    Area(int code) {
        this.code = code;
    }

    /** The area code on the wire. */
    public int code() {
        return code;
    }

    /** The area with this wire code. */
    public static Area fromCode(int code) {
        for (Area area : values()) {
            if (area.code == code) {
                return area;
            }
        }
        throw new IllegalArgumentException(String.format("Unknown S7 area 0x%02x", code));
    }

    /** The word length {@code read_area} uses for this area by default. */
    public WordLen defaultWordLen() {
        return switch (this) {
            case TM -> WordLen.TIMER;
            case CT -> WordLen.COUNTER;
            default -> WordLen.BYTE;
        };
    }
}
