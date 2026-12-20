package io.github.gijzelaerr.s7;

import java.nio.charset.StandardCharsets;

/** Hex text helpers. */
public final class Hex {
    private Hex() {}

    private static final char[] DIGITS = "0123456789abcdef".toCharArray();

    /** Lower-case hex without separators. */
    public static String encode(byte[] data) {
        return encode(data, 0, data.length);
    }

    /** Lower-case hex of {@code length} bytes from {@code offset}. */
    public static String encode(byte[] data, int offset, int length) {
        char[] out = new char[length * 2];
        for (int i = 0; i < length; i++) {
            int b = data[offset + i] & 0xFF;
            out[2 * i] = DIGITS[b >> 4];
            out[2 * i + 1] = DIGITS[b & 0x0F];
        }
        return new String(out);
    }

    /** Hex text to bytes: upper or lower case, an even number of digits; {@code null} if it is not hex. */
    public static byte[] decodeOrNull(String text) {
        if (text.length() % 2 != 0) {
            return null;
        }
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int high = Character.digit(text.charAt(2 * i), 16);
            int low = Character.digit(text.charAt(2 * i + 1), 16);
            if (high < 0 || low < 0 || text.charAt(2 * i) > 'f' || text.charAt(2 * i + 1) > 'f') {
                return null;
            }
            out[i] = (byte) (high << 4 | low);
        }
        return out;
    }

    /** Hex text to bytes. */
    public static byte[] decode(String text) {
        byte[] out = decodeOrNull(text);
        if (out == null) {
            throw new IllegalArgumentException("not hex: " + text);
        }
        return out;
    }

    static String latin1(byte[] data) {
        return new String(data, StandardCharsets.ISO_8859_1);
    }
}
