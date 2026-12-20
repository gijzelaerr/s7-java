package io.github.gijzelaerr.s7;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Getters and setters for S7 values in a byte buffer, as python-snap7's {@code snap7.util} reads and
 * writes them: big-endian, with the same range checks and messages.
 *
 * <p>Durations map to {@link Duration}, dates to {@link LocalDate} and date-times to {@link LocalDateTime}.
 * The setters change the buffer in place and return it.
 */
public final class Util {

    private static final Logger LOG = Logger.getLogger(Util.class.getName());
    private static final LocalDate DATE_EPOCH = LocalDate.of(1990, 1, 1);
    private static final LocalDate DATE_MAX = LocalDate.of(2168, 12, 31);
    private static final LocalDateTime DTL_MAX = LocalDateTime.of(2554, 12, 31, 23, 59, 59);
    private static final LocalDateTime UNIX_EPOCH = LocalDateTime.of(1970, 1, 1, 0, 0);

    /** A value that does not fit the buffer ({@code BufferTooShortError}). */
    public static final class BufferTooShortException extends IndexOutOfBoundsException {
        private static final long serialVersionUID = 1L;

        public BufferTooShortException(String message) {
            super(message);
        }
    }

    private Util() {
    }

    static void checkSpace(byte[] buffer, int byteIndex, int size) {
        if (byteIndex < 0) {
            throw new BufferTooShortException("negative index " + byteIndex);
        }
        if ((long) byteIndex + size > buffer.length) {
            throw new BufferTooShortException(size + " bytes at index " + byteIndex + " do not fit in a buffer of "
                    + buffer.length + " bytes");
        }
    }

    static void checkBitIndex(int boolIndex) {
        if (boolIndex < 0 || boolIndex > 7) {
            throw new IllegalArgumentException("Bit index must be 0-7, got " + boolIndex);
        }
    }

    private static long unsigned(byte[] b, int index, int size) {
        long v = 0;
        for (int i = 0; i < size; i++) {
            v = v << 8 | (b[index + i] & 0xff);
        }
        return v;
    }

    private static void put(byte[] b, int index, int size, long value) {
        for (int i = size - 1; i >= 0; i--) {
            b[index + i] = (byte) value;
            value >>= 8;
        }
    }

    private static void requireRange(long value, long low, long high, String format) {
        if (value < low || value > high) {
            throw new IllegalArgumentException("'" + format + "' format requires " + low + " <= number <= " + high);
        }
    }

    // ----- getters ----------------------------------------------------------------------------------------------

    public static boolean getBool(byte[] b, int byteIndex, int boolIndex) {
        checkSpace(b, byteIndex, 1);
        checkBitIndex(boolIndex);
        return (b[byteIndex] >> boolIndex & 1) != 0;
    }

    public static int getByte(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 1);
        return b[byteIndex] & 0xff;
    }

    public static int getWord(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 2);
        return (int) unsigned(b, byteIndex, 2);
    }

    public static int getInt(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 2);
        return (short) unsigned(b, byteIndex, 2);
    }

    public static int getUint(byte[] b, int byteIndex) {
        return getWord(b, byteIndex);
    }

    public static float getReal(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 4);
        return Float.intBitsToFloat((int) unsigned(b, byteIndex, 4));
    }

    public static String getFstring(byte[] b, int byteIndex, int maxLength) {
        return getFstring(b, byteIndex, maxLength, true, StandardCharsets.ISO_8859_1);
    }

    public static String getFstring(byte[] b, int byteIndex, int maxLength, boolean removePadding, Charset encoding) {
        checkSpace(b, byteIndex, maxLength);
        String s = new String(b, byteIndex, maxLength, encoding);
        if (!removePadding) {
            return s;
        }
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == ' ') {
            end--;
        }
        return s.substring(0, end);
    }

    public static String getString(byte[] b, int byteIndex) {
        return getString(b, byteIndex, StandardCharsets.ISO_8859_1);
    }

    public static String getString(byte[] b, int byteIndex, Charset encoding) {
        checkSpace(b, byteIndex, 2);
        int length = b[byteIndex + 1] & 0xff;
        int max = b[byteIndex] & 0xff;
        if (length > max || max > 254) {
            LOG.severe("The string is too big for the size encountered in specification");
            throw new IllegalArgumentException("String contains " + length + " chars, but max. " + max
                    + " chars are expected or is larger than 254. Bytearray doesn't seem to be a valid string.");
        }
        if (byteIndex + 2 + length > b.length) {
            throw new BufferTooShortException("String contains " + length + " chars, but only "
                    + (b.length - byteIndex - 2) + " bytes are in the buffer");
        }
        return new String(b, byteIndex + 2, length, encoding);
    }

    public static long getDword(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 4);
        return unsigned(b, byteIndex, 4);
    }

    public static int getDint(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 4);
        return (int) unsigned(b, byteIndex, 4);
    }

    public static long getUdint(byte[] b, int byteIndex) {
        return getDword(b, byteIndex);
    }

    /** An S5TIME as python's {@code str(timedelta)}, for example {@code 0:00:01.500000}. */
    public static String getS5time(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 2);
        int word = (int) unsigned(b, byteIndex, 2);
        int base = new int[] {10, 100, 1000, 10000}[word >> 12 & 3];
        int h = word >> 8 & 0xf;
        int t = word >> 4 & 0xf;
        int o = word & 0xf;
        if (h > 9 || t > 9 || o > 9) {
            throw new IllegalArgumentException(String.format("S5TIME count %03x is not BCD", word & 0xfff));
        }
        return timedeltaString(Duration.ofMillis((long) (h * 100 + t * 10 + o) * base));
    }

    /** A DATE_AND_TIME as ISO text with microseconds, for example {@code 2024-02-29T13:14:15.160000}. */
    public static String getDt(byte[] b, int byteIndex) {
        LocalDateTime dt = getDateTimeObject(b, byteIndex);
        return String.format("%04d-%02d-%02dT%02d:%02d:%02d.%06d", dt.getYear(), dt.getMonthValue(), dt.getDayOfMonth(),
                dt.getHour(), dt.getMinute(), dt.getSecond(), dt.getNano() / 1000);
    }

    private static int bcdToByte(int v) {
        return (v >> 4) * 10 + (v & 0xf);
    }

    public static LocalDateTime getDateTimeObject(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 8);
        int year = bcdToByte(b[byteIndex] & 0xff);
        year = year < 90 ? 2000 + year : 1900 + year;
        int micro = (bcdToByte(b[byteIndex + 6] & 0xff) * 10 + bcdToByte((b[byteIndex + 7] & 0xff) >> 4)) * 1000;
        return LocalDateTime.of(year, bcdToByte(b[byteIndex + 1] & 0xff), bcdToByte(b[byteIndex + 2] & 0xff),
                bcdToByte(b[byteIndex + 3] & 0xff), bcdToByte(b[byteIndex + 4] & 0xff), bcdToByte(b[byteIndex + 5] & 0xff),
                micro * 1000);
    }

    /** A TIME as python-snap7 formats it: {@code [-]D:H:M:S.mmm}. */
    public static String getTime(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 4);
        long val = (int) unsigned(b, byteIndex, 4);
        int sign = 1;
        if (val < 0) {
            sign = -1;
            val = -val;
        }
        long ms = Math.floorMod(val, 1000);
        long seconds = Math.floorDiv(val, 1000);
        long minutes = seconds / 60;
        long hours = minutes / 60;
        long days = hours / 24;
        return (sign < 0 ? "-" : "") + days + ":" + hours % 24 + ":" + minutes % 60 + ":" + seconds % 60 + "."
                + String.format("%03d", ms);
    }

    public static int getUsint(byte[] b, int byteIndex) {
        return getByte(b, byteIndex);
    }

    public static int getSint(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 1);
        return b[byteIndex];
    }

    public static long getLint(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 8);
        return unsigned(b, byteIndex, 8);
    }

    public static double getLreal(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 8);
        return Double.longBitsToDouble(unsigned(b, byteIndex, 8));
    }

    /** An LWORD; read it with {@link Long#toUnsignedString(long)}. */
    public static long getLword(byte[] b, int byteIndex) {
        return getLint(b, byteIndex);
    }

    /** A ULINT; read it with {@link Long#toUnsignedString(long)}. */
    public static long getUlint(byte[] b, int byteIndex) {
        return getLint(b, byteIndex);
    }

    public static Duration getTod(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 4);
        Duration d = Duration.ofMillis(unsigned(b, byteIndex, 4));
        if (d.toDays() >= 1) {
            throw new IllegalArgumentException(
                    "Time_Of_Date can't be extracted from bytearray. Bytearray contains unexpected values.");
        }
        return d;
    }

    public static LocalDate getDate(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 2);
        LocalDate d = DATE_EPOCH.plusDays(unsigned(b, byteIndex, 2));
        if (d.isAfter(DATE_MAX)) {
            throw new IllegalArgumentException("date_val is higher than specification allows.");
        }
        return d;
    }

    /** An LTIME, truncated toward zero to microseconds as python's {@code timedelta} holds it. */
    public static Duration getLtime(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 8);
        long ns = unsigned(b, byteIndex, 8);
        long micros = ns / 1000;
        return Duration.of(micros, ChronoUnit.MICROS);
    }

    public static Duration getLtod(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 8);
        long ns = unsigned(b, byteIndex, 8);
        Duration d = Duration.of(Long.divideUnsigned(ns, 1000), ChronoUnit.MICROS);
        if (d.toDays() >= 1) {
            throw new IllegalArgumentException("LTOD value exceeds 24 hours");
        }
        return d;
    }

    public static LocalDateTime getLdt(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 8);
        long ns = unsigned(b, byteIndex, 8);
        return UNIX_EPOCH.plus(Long.divideUnsigned(ns, 1000), ChronoUnit.MICROS);
    }

    public static LocalDateTime getDtl(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 12);
        long ns = unsigned(b, byteIndex + 8, 4);
        LocalDateTime dt = LocalDateTime.of((int) unsigned(b, byteIndex, 2), b[byteIndex + 2] & 0xff,
                b[byteIndex + 3] & 0xff, b[byteIndex + 5] & 0xff, b[byteIndex + 6] & 0xff, b[byteIndex + 7] & 0xff,
                (int) (ns / 1000 * 1000));
        if (dt.isAfter(DTL_MAX)) {
            throw new IllegalArgumentException("date_val is higher than specification allows.");
        }
        return dt;
    }

    public static String getChar(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 1);
        return String.valueOf((char) (b[byteIndex] & 0xff));
    }

    public static String getWchar(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 2);
        if (b[byteIndex] == 0) {
            return String.valueOf((char) (b[byteIndex + 1] & 0xff));
        }
        return utf16(b, byteIndex, 2);
    }

    private static String utf16(byte[] b, int index, int length) {
        java.nio.charset.CharsetDecoder decoder = StandardCharsets.UTF_16BE.newDecoder();
        try {
            return decoder.decode(java.nio.ByteBuffer.wrap(b, index, length)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IllegalArgumentException("'utf-16-be' codec can't decode bytes", e);
        }
    }

    public static String getWstring(byte[] b, int byteIndex) {
        checkSpace(b, byteIndex, 4);
        int max = (int) unsigned(b, byteIndex, 2);
        int chars = (int) unsigned(b, byteIndex + 2, 2);
        if (chars > max || max > 16382) {
            LOG.severe("The wstring is too big for the size encountered in specification");
            throw new IllegalArgumentException("WString contains " + chars + " chars, but max " + max
                    + " chars are expected or is larger than 16382. Bytearray doesn't seem to be a valid string.");
        }
        int start = byteIndex + 4;
        if (start + chars * 2 > b.length) {
            throw new BufferTooShortException("WString contains " + chars + " chars, but only " + (b.length - start)
                    + " bytes are in the buffer");
        }
        return utf16(b, start, chars * 2);
    }

    /** Python's {@code str(timedelta)}: {@code [D day[s], ]H:MM:SS[.ffffff]}. */
    public static String timedeltaString(Duration d) {
        long micros = d.getSeconds() * 1_000_000 + d.getNano() / 1000;
        long days = Math.floorDiv(micros, 86_400_000_000L);
        long rest = Math.floorMod(micros, 86_400_000_000L);
        long seconds = rest / 1_000_000;
        long us = rest % 1_000_000;
        String hms = String.format("%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        if (us != 0) {
            hms += String.format(".%06d", us);
        }
        if (days != 0) {
            return days + (Math.abs(days) == 1 ? " day, " : " days, ") + hms;
        }
        return hms;
    }

    // ----- setters ----------------------------------------------------------------------------------------------

    public static byte[] setBool(byte[] b, int byteIndex, int boolIndex, boolean value) {
        checkSpace(b, byteIndex, 1);
        checkBitIndex(boolIndex);
        if (value) {
            b[byteIndex] |= (byte) (1 << boolIndex);
        } else {
            b[byteIndex] &= (byte) ~(1 << boolIndex);
        }
        return b;
    }

    public static byte[] setByte(byte[] b, int byteIndex, long value) {
        checkSpace(b, byteIndex, 1);
        requireRange(value, 0, 255, "B");
        b[byteIndex] = (byte) value;
        return b;
    }

    public static byte[] setWord(byte[] b, int byteIndex, long value) {
        checkSpace(b, byteIndex, 2);
        requireRange(value, 0, 65535, "H");
        put(b, byteIndex, 2, value);
        return b;
    }

    public static byte[] setInt(byte[] b, int byteIndex, long value) {
        checkSpace(b, byteIndex, 2);
        requireRange(value, -32768, 32767, "h");
        put(b, byteIndex, 2, value);
        return b;
    }

    public static byte[] setUint(byte[] b, int byteIndex, long value) {
        return setWord(b, byteIndex, value);
    }

    public static byte[] setReal(byte[] b, int byteIndex, double value) {
        checkSpace(b, byteIndex, 4);
        float f = (float) value;
        if (Float.isInfinite(f) && !Double.isInfinite(value)) {
            throw new IllegalArgumentException("float too large to pack with f format");
        }
        put(b, byteIndex, 4, Float.floatToRawIntBits(f));
        return b;
    }

    public static byte[] setFstring(byte[] b, int byteIndex, String value, int maxLength) {
        return setFstring(b, byteIndex, value, maxLength, StandardCharsets.ISO_8859_1);
    }

    public static byte[] setFstring(byte[] b, int byteIndex, String value, int maxLength, Charset encoding) {
        checkSpace(b, byteIndex, maxLength);
        byte[] encoded = encode(value, encoding);
        if (encoded.length > maxLength) {
            throw new IllegalArgumentException("encoded byte size " + encoded.length + " > max_length " + maxLength + " "
                    + value);
        }
        System.arraycopy(encoded, 0, b, byteIndex, encoded.length);
        for (int r = encoded.length; r < maxLength; r++) {
            b[byteIndex + r] = ' ';
        }
        return b;
    }

    private static byte[] encode(String value, Charset encoding) {
        java.nio.charset.CharsetEncoder encoder = encoding.newEncoder();
        try {
            java.nio.ByteBuffer buf = encoder.encode(java.nio.CharBuffer.wrap(value));
            byte[] out = new byte[buf.remaining()];
            buf.get(out);
            return out;
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IllegalArgumentException("'" + encoding.name() + "' codec can't encode " + value, e);
        }
    }

    public static byte[] setString(byte[] b, int byteIndex, String value) {
        return setString(b, byteIndex, value, 254, StandardCharsets.ISO_8859_1);
    }

    public static byte[] setString(byte[] b, int byteIndex, String value, int maxSize) {
        return setString(b, byteIndex, value, maxSize, StandardCharsets.ISO_8859_1);
    }

    public static byte[] setString(byte[] b, int byteIndex, String value, int maxSize, Charset encoding) {
        checkSpace(b, byteIndex, 2 + maxSize);
        if (maxSize > 254) {
            throw new IllegalArgumentException("max_size: " + maxSize + " > max. allowed 254 chars");
        }
        byte[] encoded = encode(value, encoding);
        if (encoded.length > maxSize) {
            throw new IllegalArgumentException("encoded byte size " + encoded.length + " > max_size " + maxSize + " "
                    + value);
        }
        b[byteIndex] = (byte) maxSize;
        b[byteIndex + 1] = (byte) encoded.length;
        System.arraycopy(encoded, 0, b, byteIndex + 2, encoded.length);
        for (int r = encoded.length; r < maxSize; r++) {
            b[byteIndex + 2 + r] = ' ';
        }
        return b;
    }

    public static byte[] setDword(byte[] b, int byteIndex, long value) {
        checkSpace(b, byteIndex, 4);
        requireRange(value, 0, 0xffffffffL, "I");
        put(b, byteIndex, 4, value);
        return b;
    }

    public static byte[] setDint(byte[] b, int byteIndex, long value) {
        checkSpace(b, byteIndex, 4);
        requireRange(value, Integer.MIN_VALUE, Integer.MAX_VALUE, "i");
        put(b, byteIndex, 4, value);
        return b;
    }

    public static byte[] setUdint(byte[] b, int byteIndex, long value) {
        return setDword(b, byteIndex, value);
    }

    private static final Pattern S5TIME = Pattern.compile("(\\d+):([0-5]\\d):([0-5]\\d)(?:\\.(\\d{1,6}))?");

    /** An S5TIME from python's {@code H:MM:SS[.ffffff]} text. */
    public static byte[] setS5time(byte[] b, int byteIndex, String text) {
        checkSpace(b, byteIndex, 2);
        Matcher m = S5TIME.matcher(text.strip());
        if (!m.matches()) {
            throw new IllegalArgumentException("S5TIME string must look like 'H:MM:SS[.ffffff]', got '" + text + "'");
        }
        String fraction = m.group(4) == null ? "0" : m.group(4);
        long micros = Long.parseLong((fraction + "000000").substring(0, 6));
        Duration d = Duration.ofHours(Long.parseLong(m.group(1))).plusMinutes(Long.parseLong(m.group(2)))
                .plusSeconds(Long.parseLong(m.group(3))).plus(micros, ChronoUnit.MICROS);
        return setS5time(b, byteIndex, d);
    }

    public static byte[] setS5time(byte[] b, int byteIndex, Duration d) {
        checkSpace(b, byteIndex, 2);
        long ms = Math.floorDiv(d.getSeconds() * 1_000_000 + d.getNano() / 1000, 1000);
        if (ms < 0 || ms > 9_990_000) {
            throw new IllegalArgumentException("S5TIME must be between 0:00:00 and 2:46:30");
        }
        int[] bases = {10, 100, 1000, 10000};
        int code = 0;
        long count = 0;
        for (code = 0; code < 4; code++) {
            count = ms / bases[code];
            if (count <= 999) {
                break;
            }
        }
        long bcd = count / 100 << 8 | count / 10 % 10 << 4 | count % 10;
        put(b, byteIndex, 2, (long) code << 12 | bcd);
        return b;
    }

    private static final Pattern TIME = Pattern.compile("(-?)(\\d{1,2}):(2[0-3]|1?\\d):([1-5]?\\d):([1-5]?\\d).(\\d{1,3})");

    /** A TIME from python-snap7's {@code [-]D:H:M:S.mmm} text. */
    public static byte[] setTime(byte[] b, int byteIndex, String text) {
        checkSpace(b, byteIndex, 4);
        Matcher m = TIME.matcher(text);
        if (m.matches()) {
            long sign = m.group(1).isEmpty() ? 1 : -1;
            long ms = Long.parseLong((m.group(6) + "000").substring(0, 3));
            long value = sign * ((((Long.parseLong(m.group(2)) * 24 + Long.parseLong(m.group(3))) * 60
                    + Long.parseLong(m.group(4))) * 60 + Long.parseLong(m.group(5))) * 1000 + ms);
            if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
                put(b, byteIndex, 4, value);
                return b;
            }
        }
        throw new IllegalArgumentException("time value out of range, please check the value interval");
    }

    public static byte[] setUsint(byte[] b, int byteIndex, long value) {
        return setByte(b, byteIndex, value);
    }

    public static byte[] setSint(byte[] b, int byteIndex, long value) {
        checkSpace(b, byteIndex, 1);
        requireRange(value, -128, 127, "b");
        b[byteIndex] = (byte) value;
        return b;
    }

    public static byte[] setLreal(byte[] b, int byteIndex, double value) {
        checkSpace(b, byteIndex, 8);
        put(b, byteIndex, 8, Double.doubleToRawLongBits(value));
        return b;
    }

    /** An LWORD: the 64 bits of {@code value} (unsigned). */
    public static byte[] setLword(byte[] b, int byteIndex, long value) {
        checkSpace(b, byteIndex, 8);
        put(b, byteIndex, 8, value);
        return b;
    }

    public static byte[] setChar(byte[] b, int byteIndex, String value) {
        checkSpace(b, byteIndex, 1);
        int n = value.codePointCount(0, value.length());
        if (n > 1) {
            throw new IllegalArgumentException("size chr_ : " + value + " > 1");
        } else if (n < 1) {
            throw new IllegalArgumentException("size chr_ : " + value + " < 1");
        }
        int c = value.codePointAt(0);
        if (c > 255) {
            throw new IllegalArgumentException("chr_ : " + value
                    + " contains ascii value > 255, which is not compatible with PLC Type CHAR.");
        }
        b[byteIndex] = (byte) c;
        return b;
    }

    public static byte[] setDate(byte[] b, int byteIndex, LocalDate date) {
        checkSpace(b, byteIndex, 2);
        if (date.isBefore(DATE_EPOCH)) {
            throw new IllegalArgumentException("date is lower than specification allows.");
        } else if (date.isAfter(DATE_MAX)) {
            throw new IllegalArgumentException("date is higher than specification allows.");
        }
        put(b, byteIndex, 2, ChronoUnit.DAYS.between(DATE_EPOCH, date));
        return b;
    }

    public static byte[] setWchar(byte[] b, int byteIndex, String value) {
        checkSpace(b, byteIndex, 2);
        int n = value.codePointCount(0, value.length());
        if (n != 1) {
            throw new IllegalArgumentException("Expected single character, got length " + n);
        }
        int c = value.codePointAt(0);
        if (c > 0xffff) {
            throw new IllegalArgumentException(String.format(
                    "Character U+%X is outside the Basic Multilingual Plane and does not fit in a wchar", c));
        }
        put(b, byteIndex, 2, c);
        return b;
    }

    public static byte[] setWstring(byte[] b, int byteIndex, String value) {
        return setWstring(b, byteIndex, value, 16382);
    }

    public static byte[] setWstring(byte[] b, int byteIndex, String value, int maxSize) {
        if (maxSize > 16382) {
            throw new IllegalArgumentException("max_size: " + maxSize + " > max. allowed 16382 chars");
        }
        if (value.codePoints().anyMatch(c -> c > 0xffff)) {
            throw new IllegalArgumentException("Value contains characters outside the Basic Multilingual Plane "
                    + "(codepoint > U+FFFF), which are not supported by the PLC WSTRING type.");
        }
        int size = value.length();
        if (size > maxSize) {
            throw new IllegalArgumentException("size " + size + " > max_size " + maxSize);
        }
        byte[] encoded = encode(value, StandardCharsets.UTF_16BE);
        checkSpace(b, byteIndex, 4 + encoded.length);
        put(b, byteIndex, 2, maxSize);
        put(b, byteIndex + 2, 2, size);
        System.arraycopy(encoded, 0, b, byteIndex + 4, encoded.length);
        return b;
    }

    public static byte[] setTod(byte[] b, int byteIndex, Duration tod) {
        checkSpace(b, byteIndex, 4);
        if (tod.isNegative() || tod.toDays() >= 1) {
            throw new IllegalArgumentException("TIME_OF_DAY must be between 00:00:00.000 and 23:59:59.999");
        }
        put(b, byteIndex, 4, Math.floorDiv(tod.getSeconds() * 1_000_000 + tod.getNano() / 1000, 1000));
        return b;
    }

    private static int s7Weekday(LocalDateTime dt) {
        return dt.getDayOfWeek().getValue() % 7 + 1;
    }

    public static byte[] setDtl(byte[] b, int byteIndex, LocalDateTime dt) {
        checkSpace(b, byteIndex, 12);
        if (dt.isAfter(DTL_MAX)) {
            throw new IllegalArgumentException("date_val is higher than specification allows.");
        }
        requireRange(dt.getYear(), 0, 65535, "H");
        put(b, byteIndex, 2, dt.getYear());
        b[byteIndex + 2] = (byte) dt.getMonthValue();
        b[byteIndex + 3] = (byte) dt.getDayOfMonth();
        b[byteIndex + 4] = (byte) s7Weekday(dt);
        b[byteIndex + 5] = (byte) dt.getHour();
        b[byteIndex + 6] = (byte) dt.getMinute();
        b[byteIndex + 7] = (byte) dt.getSecond();
        put(b, byteIndex + 8, 4, dt.getNano() / 1000 * 1000L);
        return b;
    }

    private static int toBcd(int v) {
        return v / 10 << 4 | v % 10;
    }

    public static byte[] setDt(byte[] b, int byteIndex, LocalDateTime dt) {
        checkSpace(b, byteIndex, 8);
        int year = dt.getYear();
        if (year < 1990 || year > 2089) {
            throw new IllegalArgumentException("DATE_AND_TIME year must be between 1990 and 2089");
        }
        b[byteIndex] = (byte) toBcd(year >= 2000 ? year - 2000 : year - 1900);
        b[byteIndex + 1] = (byte) toBcd(dt.getMonthValue());
        b[byteIndex + 2] = (byte) toBcd(dt.getDayOfMonth());
        b[byteIndex + 3] = (byte) toBcd(dt.getHour());
        b[byteIndex + 4] = (byte) toBcd(dt.getMinute());
        b[byteIndex + 5] = (byte) toBcd(dt.getSecond());
        int ms = dt.getNano() / 1_000_000;
        b[byteIndex + 6] = (byte) toBcd(ms / 100 * 10 + ms % 100 / 10);
        b[byteIndex + 7] = (byte) ((ms % 10) << 4 | s7Weekday(dt));
        return b;
    }

    public static byte[] setLint(byte[] b, int byteIndex, long value) {
        checkSpace(b, byteIndex, 8);
        put(b, byteIndex, 8, value);
        return b;
    }

    /** A ULINT: the 64 bits of {@code value} (unsigned). */
    public static byte[] setUlint(byte[] b, int byteIndex, long value) {
        return setLword(b, byteIndex, value);
    }

    private static long nanos(Duration d) {
        long micros = Math.floorDiv(d.getSeconds() * 1_000_000_000L + d.getNano(), 1000);
        return Math.multiplyExact(micros, 1000L);
    }

    public static byte[] setLtime(byte[] b, int byteIndex, Duration value) {
        checkSpace(b, byteIndex, 8);
        put(b, byteIndex, 8, nanos(value));
        return b;
    }

    public static byte[] setLtod(byte[] b, int byteIndex, Duration value) {
        checkSpace(b, byteIndex, 8);
        if (value.toDays() >= 1) {
            throw new IllegalArgumentException("LTOD value must be less than 24 hours");
        }
        long ns = nanos(value);
        if (ns < 0) {
            throw new IllegalArgumentException("argument out of range");
        }
        put(b, byteIndex, 8, ns);
        return b;
    }

    public static byte[] setLdt(byte[] b, int byteIndex, LocalDateTime value) {
        checkSpace(b, byteIndex, 8);
        long ns = nanos(Duration.between(UNIX_EPOCH, value));
        if (ns < 0) {
            throw new IllegalArgumentException("argument out of range");
        }
        put(b, byteIndex, 8, ns);
        return b;
    }
}
