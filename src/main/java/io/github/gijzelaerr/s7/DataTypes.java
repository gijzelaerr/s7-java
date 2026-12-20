package io.github.gijzelaerr.s7;

/** S7 address encoding and range checks (python-snap7's {@code S7DataTypes}). */
public final class DataTypes {
    private DataTypes() {}

    /** Largest value of the 24-bit address field of an S7 item specification. */
    public static final int MAX_WIRE_ADDRESS = 0xFFFFFF;

    /** Bytes taken by {@code count} elements of {@code wordLen}. */
    public static int sizeBytes(WordLen wordLen, int count) {
        return wordLen.width() * count;
    }

    /**
     * Throws {@link IllegalArgumentException} when a range does not fit the 24-bit address field: byte-addressed word
     * lengths travel as bit addresses ({@code start * 8}), so their last byte must be at most 0x1FFFFF; BIT starts are
     * bit addresses and timer and counter starts element numbers, so their last bit or element must be at most
     * 0xFFFFFF.
     */
    public static void checkAddressRange(long start, WordLen wordLen, long count) {
        if (start < 0) {
            throw new IllegalArgumentException("Start address must be non-negative, got " + start);
        }
        String unit;
        long limit;
        long last;
        if (wordLen.isElementAddressed()) {
            unit = wordLen == WordLen.BIT ? "bit address" : "element number";
            limit = MAX_WIRE_ADDRESS;
            last = start + Math.max(count, 1) - 1;
        } else {
            unit = "byte address";
            limit = MAX_WIRE_ADDRESS / 8;
            last = start + Math.max(count, 1) * wordLen.width() - 1;
        }
        if (last > limit) {
            throw new IllegalArgumentException("Range at start " + start + " ends at " + unit + " " + last
                    + ", beyond the largest " + unit + " " + limit + " that fits the 24-bit S7 address field");
        }
    }

    /** The 12-byte item specification (0x12, 0x0A, 0x10, ...) of an area access. */
    public static byte[] encodeAddress(Area area, int dbNumber, int start, WordLen wordLen, int count) {
        checkAddressRange(start, wordLen, count);
        if (count < 0 || count > 0xFFFF) {
            throw new IllegalArgumentException("Item count must be 0-65535, got " + count);
        }
        int db = area == Area.DB ? dbNumber : 0;
        if (db < 0 || db > 0xFFFF) {
            throw new IllegalArgumentException("DB number must be 0-65535, got " + dbNumber);
        }
        int address = wordLen.isElementAddressed() ? start : start * 8;
        return new byte[] {
            0x12, 0x0A, 0x10, (byte) wordLen.code(), (byte) (count >> 8), (byte) count, (byte) (db >> 8), (byte) db,
            (byte) area.code(), (byte) (address >> 16), (byte) (address >> 8), (byte) address
        };
    }
}
