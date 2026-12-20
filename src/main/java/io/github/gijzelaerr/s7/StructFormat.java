package io.github.gijzelaerr.s7;

import java.math.BigInteger;

/** One value of a Python {@code struct} format such as {@code ">f"}, for {@code dbReadArray}/{@code dbWriteArray}. */
record StructFormat(boolean bigEndian, char code, int size) {

    static StructFormat of(String fmt) {
        if (fmt == null || fmt.isEmpty()) {
            throw new IllegalArgumentException("empty struct format");
        }
        boolean big = false;
        String rest = fmt;
        char order = fmt.charAt(0);
        if ("<>!=@".indexOf(order) >= 0) {
            big = order == '>' || order == '!';
            rest = fmt.substring(1);
        }
        if (rest.length() != 1) {
            throw new IllegalArgumentException("only single-value struct formats are supported, got '" + fmt + "'");
        }
        char c = rest.charAt(0);
        int size = switch (c) {
            case 'b', 'B', '?', 'c' -> 1;
            case 'h', 'H', 'e' -> 2;
            case 'i', 'I', 'l', 'L', 'f' -> 4;
            case 'q', 'Q', 'd' -> 8;
            default -> throw new IllegalArgumentException("bad char in struct format: " + c);
        };
        if (c == 'e') {
            throw new IllegalArgumentException("half floats are not supported");
        }
        return new StructFormat(big, c, size);
    }

    private long raw(byte[] data, int offset) {
        long v = 0;
        for (int i = 0; i < size; i++) {
            int b = data[offset + (bigEndian ? i : size - 1 - i)] & 0xFF;
            v = v << 8 | b;
        }
        return v;
    }

    Object unpack(byte[] data, int offset) {
        long v = raw(data, offset);
        return switch (code) {
            case 'b' -> (int) (byte) v;
            case 'B' -> (int) v;
            case '?' -> v != 0;
            case 'c' -> new byte[] {(byte) v};
            case 'h' -> (int) (short) v;
            case 'H' -> (int) v;
            case 'i', 'l' -> (int) v;
            case 'I', 'L' -> v;
            case 'q' -> v;
            case 'Q' -> new BigInteger(Long.toUnsignedString(v));
            case 'f' -> Float.intBitsToFloat((int) v);
            default -> Double.longBitsToDouble(v);
        };
    }

    void pack(byte[] data, int offset, Object value) {
        long v;
        if (code == 'f') {
            v = Float.floatToRawIntBits(((Number) value).floatValue()) & 0xFFFFFFFFL;
        } else if (code == 'd') {
            v = Double.doubleToRawLongBits(((Number) value).doubleValue());
        } else if (code == '?') {
            v = Boolean.TRUE.equals(value) || value instanceof Number n && n.longValue() != 0 ? 1 : 0;
        } else {
            BigInteger n = value instanceof BigInteger b ? b : BigInteger.valueOf(((Number) value).longValue());
            boolean signed = Character.isLowerCase(code);
            BigInteger low = signed ? BigInteger.ONE.shiftLeft(size * 8 - 1).negate() : BigInteger.ZERO;
            BigInteger high = signed ? BigInteger.ONE.shiftLeft(size * 8 - 1).subtract(BigInteger.ONE)
                    : BigInteger.ONE.shiftLeft(size * 8).subtract(BigInteger.ONE);
            if (n.compareTo(low) < 0 || n.compareTo(high) > 0) {
                throw new IllegalArgumentException("'" + code + "' format requires " + low + " <= number <= " + high);
            }
            v = n.longValue();
        }
        for (int i = 0; i < size; i++) {
            int shift = 8 * (bigEndian ? size - 1 - i : i);
            data[offset + i] = (byte) (v >>> shift);
        }
    }
}
