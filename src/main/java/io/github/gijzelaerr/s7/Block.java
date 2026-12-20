package io.github.gijzelaerr.s7;

/** S7 block types and their codes. */
public enum Block {
    OB(0x38),
    DB(0x41),
    SDB(0x42),
    FC(0x43),
    SFC(0x44),
    FB(0x45),
    SFB(0x46);

    private final int code;

    Block(int code) {
        this.code = code;
    }

    /** The block type code on the wire. */
    public int code() {
        return code;
    }

    /** The block type with this code, or {@code null}. */
    public static Block fromCode(int code) {
        for (Block b : values()) {
            if (b.code == code) {
                return b;
            }
        }
        return null;
    }
}
