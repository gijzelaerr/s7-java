package io.github.gijzelaerr.s7;

/** S7 word lengths (transport sizes of an item specification) and their element widths. */
public enum WordLen {
    BIT(0x01, 1),
    BYTE(0x02, 1),
    CHAR(0x03, 1),
    WORD(0x04, 2),
    INT(0x05, 2),
    DWORD(0x06, 4),
    DINT(0x07, 4),
    REAL(0x08, 4),
    COUNTER(0x1C, 2),
    TIMER(0x1D, 2),
    /** S7-200 counter. */
    COUNTER_200(0x1E, 2),
    /** S7-200 timer. */
    TIMER_200(0x1F, 2);

    private final int code;
    private final int width;

    WordLen(int code, int width) {
        this.code = code;
        this.width = width;
    }

    /** The code on the wire. */
    public int code() {
        return code;
    }

    /** Bytes per element (BIT values take one byte each). */
    public int width() {
        return width;
    }

    /** The word length with this code. */
    public static WordLen fromCode(int code) {
        for (WordLen w : values()) {
            if (w.code == code) {
                return w;
            }
        }
        throw new IllegalArgumentException("Invalid word length: " + code);
    }

    /** Whether a start address counts bits or elements rather than bytes. */
    public boolean isElementAddressed() {
        return this == BIT || this == TIMER || this == COUNTER || this == COUNTER_200 || this == TIMER_200;
    }
}
