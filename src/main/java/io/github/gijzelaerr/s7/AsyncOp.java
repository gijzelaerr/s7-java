package io.github.gijzelaerr.s7;

/**
 * An asynchronous job's operation, with native Snap7's operation code ({@code s7opReadArea} and the others in
 * {@code s7_micro_client.h}), as {@link Client#setAsCallback} receives it.
 */
public enum AsyncOp {
    READ_AREA(1),
    WRITE_AREA(2),
    DB_GET(5),
    UPLOAD(6),
    DOWNLOAD(7),
    LIST_BLOCKS_OF_TYPE(11),
    READ_SZL_LIST(12),
    READ_SZL(13),
    COPY_RAM_TO_ROM(22),
    COMPRESS(23),
    DB_FILL(28);

    private final int code;

    AsyncOp(int code) {
        this.code = code;
    }

    /** Snap7's operation code. */
    public int code() {
        return code;
    }
}
