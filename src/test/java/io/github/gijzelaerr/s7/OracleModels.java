package io.github.gijzelaerr.s7;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The s7-lean models behind the value, tag and specification kinds of {@link DecodeOracle}: s7-lean's
 * {@code DateTime}, {@code TagValue}, {@code TagAddress}, {@code TagRender}, {@code DbSpec} and
 * {@code Optimizer}, which follow python-snap7 with the Lean model's stricter checks.
 */
final class OracleModels {

    private OracleModels() {
    }

    /** A refused input. */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;

        Refused() {
            super(null, null, false, false);
        }
    }

    /** Hex text as DecodeMain's {@code payload} reads it ({@code -} is empty). */
    static byte[] hexOrRefuse(String text) throws Refused {
        String t = text.equals("-") ? "" : text;
        if (t.length() % 2 != 0) {
            throw new Refused();
        }
        byte[] out = new byte[t.length() / 2];
        for (int i = 0; i < out.length; i++) {
            char a = t.charAt(2 * i);
            char b = t.charAt(2 * i + 1);
            int h = a < 128 ? Character.digit(a, 16) : -1;
            int l = b < 128 ? Character.digit(b, 16) : -1;
            if (h < 0 || l < 0) {
                throw new Refused();
            }
            out[i] = (byte) (h * 16 + l);
        }
        return out;
    }

    // ----- numbers ----------------------------------------------------------------------------------------------

    static BigInteger beVal(byte[] b, int from, int to) {
        BigInteger v = BigInteger.ZERO;
        for (int i = from; i < to; i++) {
            v = v.shiftLeft(8).or(BigInteger.valueOf(b[i] & 0xff));
        }
        return v;
    }

    static byte[] beN(int k, BigInteger n) {
        byte[] out = new byte[k];
        BigInteger v = n;
        for (int i = k - 1; i >= 0; i--) {
            out[i] = (byte) v.and(BigInteger.valueOf(255)).intValue();
            v = v.shiftRight(8);
        }
        return out;
    }

    private static BigInteger pow256(int k) {
        return BigInteger.ONE.shiftLeft(8 * k);
    }

    /** Lean's {@code String.toInt?}: an optional leading {@code -}, then {@code toNat?}. */
    static BigInteger toInt(String text) throws Refused {
        if (text.startsWith("-")) {
            return toNat(text.substring(1)).negate();
        }
        return toNat(text);
    }

    /** Lean's {@code String.toNat?}: ASCII digits, single underscores between them allowed. */
    static BigInteger toNat(String text) throws Refused {
        if (text.isEmpty() || text.charAt(0) == '_' || text.charAt(text.length() - 1) == '_') {
            throw new Refused();
        }
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                d.append(c);
            } else if (c != '_' || text.charAt(i - 1) == '_') {
                throw new Refused();
            }
        }
        return new BigInteger(d.toString());
    }

    // ----- DateTime ---------------------------------------------------------------------------------------------

    static final BigInteger DATE_MAX_DAYS = BigInteger.valueOf(65378);
    static final BigInteger TOD_MAX_MS = BigInteger.valueOf(86399999);
    static final BigInteger LTOD_MAX_NS = new BigInteger("86399999999999");
    static final BigInteger LDT_MAX_NS = new BigInteger("9223372036854775807");

    static boolean notSurrogate(long u) {
        return u < 0xD800 || 0xDFFF < u;
    }

    static int unbcd(int b) throws Refused {
        if (b >> 4 > 9 || (b & 15) > 9) {
            throw new Refused();
        }
        return (b >> 4) * 10 + (b & 15);
    }

    static boolean isLeap(long y) {
        return y % 4 == 0 && (y % 100 != 0 || y % 400 == 0);
    }

    static long daysInMonth(long year, long month) {
        if (month == 2) {
            return isLeap(year) ? 29 : 28;
        }
        return month == 4 || month == 6 || month == 9 || month == 11 ? 30 : 31;
    }

    static boolean validDate(long year, long month, long day) {
        return 1 <= month && month <= 12 && 1 <= day && day <= daysInMonth(year, month);
    }

    /** DATE_AND_TIME: year, month, day, hour, minute, second, millisecond, weekday. */
    static boolean dtValid(long[] v) {
        return 1990 <= v[0] && v[0] <= 2089 && validDate(v[0], v[1], v[2]) && v[3] < 24 && v[4] < 60 && v[5] < 60
                && v[6] < 1000 && v[7] < 16;
    }

    static long[] decodeDt(byte[] b) throws Refused {
        if (b.length != 8) {
            throw new Refused();
        }
        long yy = unbcd(b[0] & 0xff);
        long[] v = {yy < 90 ? 2000 + yy : 1900 + yy, unbcd(b[1] & 0xff), unbcd(b[2] & 0xff), unbcd(b[3] & 0xff),
            unbcd(b[4] & 0xff), unbcd(b[5] & 0xff), unbcd(b[6] & 0xff) * 10L + ((b[7] & 0xff) >> 4), b[7] & 15};
        if (((b[7] & 0xff) >> 4) > 9 || !dtValid(v)) {
            throw new Refused();
        }
        return v;
    }

    private static int bcd(long n) {
        return (int) ((n / 10 * 16 + n % 10) & 0xff);
    }

    static byte[] encodeDt(long[] v) {
        long digits = v[0] >= 2000 ? v[0] - 2000 : v[0] - 1900;
        return new byte[] {(byte) bcd(digits), (byte) bcd(v[1]), (byte) bcd(v[2]), (byte) bcd(v[3]), (byte) bcd(v[4]),
            (byte) bcd(v[5]), (byte) bcd(v[6] / 10), (byte) (v[6] % 10 * 16 + v[7])};
    }

    /** DTL: year, month, day, weekday, hour, minute, second, nanosecond. */
    static boolean dtlValid(long[] v) {
        long key = ((((v[1] * 32 + v[2]) * 24 + v[4]) * 60 + v[5]) * 60 + v[6]) * 1_000_000_000L + v[7];
        long maxKey = ((((4L * 32 + 11) * 24 + 23) * 60 + 47) * 60 + 16) * 1_000_000_000L + 854775807L;
        return 1970 <= v[0] && v[0] <= 2262 && validDate(v[0], v[1], v[2]) && 1 <= v[3] && v[3] <= 7 && v[4] < 24
                && v[5] < 60 && v[6] < 60 && v[7] < 1_000_000_000L && (v[0] < 2262 || key <= maxKey);
    }

    static long[] decodeDtl(byte[] b) throws Refused {
        if (b.length != 12) {
            throw new Refused();
        }
        long[] v = {beVal(b, 0, 2).longValue(), b[2] & 0xff, b[3] & 0xff, b[4] & 0xff, b[5] & 0xff, b[6] & 0xff,
            b[7] & 0xff, beVal(b, 8, 12).longValue()};
        if (!dtlValid(v)) {
            throw new Refused();
        }
        return v;
    }

    static byte[] encodeDtl(long[] v) {
        byte[] out = new byte[12];
        System.arraycopy(beN(2, BigInteger.valueOf(v[0])), 0, out, 0, 2);
        for (int i = 1; i <= 6; i++) {
            out[i + 1] = (byte) v[i];
        }
        System.arraycopy(beN(4, BigInteger.valueOf(v[7])), 0, out, 8, 4);
        return out;
    }

    private static final long[] S5_BASE = {10, 100, 1000, 10000};

    static long decodeS5(byte[] b) throws Refused {
        if (b.length != 2) {
            throw new Refused();
        }
        int hi = b[0] & 0xff;
        int lo = b[1] & 0xff;
        if (hi % 16 > 9 || lo / 16 > 9 || lo % 16 > 9) {
            throw new Refused();
        }
        return (hi % 16 * 100L + lo / 16 * 10 + lo % 16) * S5_BASE[hi / 16 % 4];
    }

    static byte[] encodeS5(BigInteger msValue) throws Refused {
        if (msValue.compareTo(BigInteger.valueOf(9_990_000)) > 0) {
            throw new Refused();
        }
        long ms = msValue.longValue();
        int base = ms / 10 <= 999 ? 0 : ms / 100 <= 999 ? 1 : ms / 1000 <= 999 ? 2 : 3;
        long count = ms / S5_BASE[base];
        byte[] out = {(byte) (base * 16 + count / 100), (byte) (count / 10 % 10 * 16 + count % 10)};
        if (decodeS5(out) != ms) {
            throw new Refused();
        }
        return out;
    }

    static BigInteger decodeUnsigned(byte[] b, int k, BigInteger max) throws Refused {
        if (b.length != k) {
            throw new Refused();
        }
        BigInteger v = beVal(b, 0, k);
        if (max != null && v.compareTo(max) > 0) {
            throw new Refused();
        }
        return v;
    }

    static BigInteger decodeSigned(byte[] b, int k) throws Refused {
        if (b.length != k) {
            throw new Refused();
        }
        BigInteger u = beVal(b, 0, k);
        return u.shiftLeft(1).compareTo(pow256(k)) < 0 ? u : u.subtract(pow256(k));
    }

    /** The {@code value} kind. */
    static List<String> value(String kind, byte[] b) throws Refused {
        return switch (kind) {
            case "date" -> List.of(decodeUnsigned(b, 2, DATE_MAX_DAYS).toString());
            case "tod" -> List.of(decodeUnsigned(b, 4, TOD_MAX_MS).toString());
            case "ltod" -> List.of(decodeUnsigned(b, 8, LTOD_MAX_NS).toString());
            case "ldt" -> List.of(decodeUnsigned(b, 8, LDT_MAX_NS).toString());
            case "char" -> List.of(decodeUnsigned(b, 1, null).toString());
            case "wchar" -> {
                BigInteger c = decodeUnsigned(b, 2, null);
                if (!notSurrogate(c.longValue())) {
                    throw new Refused();
                }
                yield List.of(c.toString());
            }
            case "s5time" -> List.of(Long.toString(decodeS5(b)));
            case "time" -> List.of(decodeSigned(b, 4).toString());
            case "ltime" -> List.of(decodeSigned(b, 8).toString());
            case "dt" -> fields(decodeDt(b));
            case "dtl" -> fields(decodeDtl(b));
            default -> throw new Refused();
        };
    }

    private static List<String> fields(long[] v) {
        List<String> out = new ArrayList<>();
        for (long x : v) {
            out.add(Long.toString(x));
        }
        return out;
    }

    // ----- TagValue ---------------------------------------------------------------------------------------------

    /** A scalar value: Boolean, BigInteger (nat or int), long[] (DT or DTL), byte[] (chars) or int[] (wchars). */
    sealed interface Scalar permits Bool, Nat, Int, Dt, Dtl, Chars, WChars {
    }

    record Bool(boolean value) implements Scalar {
    }

    record Nat(BigInteger value) implements Scalar {
    }

    record Int(BigInteger value) implements Scalar {
    }

    record Dt(long[] value) implements Scalar {
    }

    record Dtl(long[] value) implements Scalar {
    }

    record Chars(byte[] value) implements Scalar {
    }

    record WChars(int[] value) implements Scalar {
    }

    static String text(Scalar s) {
        if (s instanceof Bool b) {
            return b.value() ? "1" : "0";
        } else if (s instanceof Nat n) {
            return n.value().toString();
        } else if (s instanceof Int i) {
            return i.value().toString();
        } else if (s instanceof Dt d) {
            return join(d.value());
        } else if (s instanceof Dtl d) {
            return join(d.value());
        } else if (s instanceof Chars c) {
            return c.value().length == 0 ? "-" : Hex.encode(c.value());
        }
        int[] u = ((WChars) s).value();
        if (u.length == 0) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int w : u) {
            sb.append(String.format("%04x", w));
        }
        return sb.toString();
    }

    private static String join(long[] v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(':');
            }
            sb.append(v[i]);
        }
        return sb.toString();
    }

    /** One element codec of s7-lean's {@code TagValue}. */
    interface Codec {
        long width();

        Scalar decode(byte[] b) throws Refused;

        byte[] encode(Scalar v) throws Refused;
    }

    record NatCodec(int k, BigInteger max, boolean wchar) implements Codec {
        @Override
        public long width() {
            return k;
        }

        @Override
        public Scalar decode(byte[] b) throws Refused {
            BigInteger v = decodeUnsigned(b, k, max);
            if (wchar && !notSurrogate(v.longValue())) {
                throw new Refused();
            }
            return new Nat(v);
        }

        @Override
        public byte[] encode(Scalar v) throws Refused {
            if (!(v instanceof Nat n) || n.value().compareTo(pow256(k)) >= 0
                    || max != null && n.value().compareTo(max) > 0 || wchar && !notSurrogate(n.value().longValue())) {
                throw new Refused();
            }
            return beN(k, n.value());
        }
    }

    record IntCodec(int k) implements Codec {
        @Override
        public long width() {
            return k;
        }

        @Override
        public Scalar decode(byte[] b) throws Refused {
            return new Int(decodeSigned(b, k));
        }

        @Override
        public byte[] encode(Scalar v) throws Refused {
            if (!(v instanceof Int i)) {
                throw new Refused();
            }
            BigInteger twice = i.value().shiftLeft(1);
            if (twice.compareTo(pow256(k).negate()) < 0 || twice.compareTo(pow256(k)) >= 0) {
                throw new Refused();
            }
            return beN(k, i.value().mod(pow256(k)));
        }
    }

    static final Codec DT_CODEC = new Codec() {
        @Override
        public long width() {
            return 8;
        }

        @Override
        public Scalar decode(byte[] b) throws Refused {
            return new Dt(decodeDt(b));
        }

        @Override
        public byte[] encode(Scalar v) throws Refused {
            if (!(v instanceof Dt d) || !dtValid(d.value())) {
                throw new Refused();
            }
            return encodeDt(d.value());
        }
    };

    static final Codec DTL_CODEC = new Codec() {
        @Override
        public long width() {
            return 12;
        }

        @Override
        public Scalar decode(byte[] b) throws Refused {
            return new Dtl(decodeDtl(b));
        }

        @Override
        public byte[] encode(Scalar v) throws Refused {
            if (!(v instanceof Dtl d) || !dtlValid(d.value())) {
                throw new Refused();
            }
            return encodeDtl(d.value());
        }
    };

    static final Codec S5_CODEC = new Codec() {
        @Override
        public long width() {
            return 2;
        }

        @Override
        public Scalar decode(byte[] b) throws Refused {
            return new Nat(BigInteger.valueOf(decodeS5(b)));
        }

        @Override
        public byte[] encode(Scalar v) throws Refused {
            if (!(v instanceof Nat n)) {
                throw new Refused();
            }
            return encodeS5(n.value());
        }
    };

    record StrCodec(long n) implements Codec {
        @Override
        public long width() {
            return 2 + n;
        }

        @Override
        public Scalar decode(byte[] b) throws Refused {
            if (b.length < 2) {
                throw new Refused();
            }
            int m = b[0] & 0xff;
            int l = b[1] & 0xff;
            if (b.length - 2 != n || n > 254 || l > m || m > 254 || l > n) {
                throw new Refused();
            }
            return new Chars(Arrays.copyOfRange(b, 2, 2 + l));
        }

        @Override
        public byte[] encode(Scalar v) throws Refused {
            if (!(v instanceof Chars c) || c.value().length > n || n > 254) {
                throw new Refused();
            }
            byte[] out = new byte[(int) (2 + n)];
            out[0] = (byte) n;
            out[1] = (byte) c.value().length;
            System.arraycopy(c.value(), 0, out, 2, c.value().length);
            Arrays.fill(out, 2 + c.value().length, out.length, (byte) 0x20);
            return out;
        }
    }

    record FStrCodec(long n) implements Codec {
        @Override
        public long width() {
            return n;
        }

        @Override
        public Scalar decode(byte[] b) throws Refused {
            if (b.length != n) {
                throw new Refused();
            }
            int end = b.length;
            while (end > 0 && b[end - 1] == 0x20) {
                end--;
            }
            return new Chars(Arrays.copyOf(b, end));
        }

        @Override
        public byte[] encode(Scalar v) throws Refused {
            if (!(v instanceof Chars c) || c.value().length > n
                    || c.value().length > 0 && c.value()[c.value().length - 1] == 0x20) {
                throw new Refused();
            }
            byte[] out = new byte[(int) n];
            System.arraycopy(c.value(), 0, out, 0, c.value().length);
            Arrays.fill(out, c.value().length, out.length, (byte) 0x20);
            return out;
        }
    }

    record WStrCodec(long n) implements Codec {
        @Override
        public long width() {
            return 4 + 2 * n;
        }

        @Override
        public Scalar decode(byte[] b) throws Refused {
            if (b.length < 4) {
                throw new Refused();
            }
            long m = beVal(b, 0, 2).longValue();
            long l = beVal(b, 2, 4).longValue();
            if (b.length - 4 != 2 * n || n > 16382 || l > m || m > 16382 || l > n) {
                throw new Refused();
            }
            int[] u = new int[(int) l];
            for (int i = 0; i < l; i++) {
                u[i] = beVal(b, 4 + 2 * i, 6 + 2 * i).intValue();
                if (!notSurrogate(u[i])) {
                    throw new Refused();
                }
            }
            return new WChars(u);
        }

        @Override
        public byte[] encode(Scalar v) throws Refused {
            if (!(v instanceof WChars w) || w.value().length > n || n > 16382) {
                throw new Refused();
            }
            byte[] out = new byte[(int) (4 + 2 * n)];
            System.arraycopy(beN(2, BigInteger.valueOf(n)), 0, out, 0, 2);
            System.arraycopy(beN(2, BigInteger.valueOf(w.value().length)), 0, out, 2, 2);
            for (int i = 0; i < w.value().length; i++) {
                int u = w.value()[i];
                if (u >= 65536 || !notSurrogate(u)) {
                    throw new Refused();
                }
                out[4 + 2 * i] = (byte) (u >> 8);
                out[5 + 2 * i] = (byte) u;
            }
            return out;
        }
    }

    static final Map<String, Codec> CODECS = Map.ofEntries(
            Map.entry("BYTE", new NatCodec(1, null, false)), Map.entry("SINT", new IntCodec(1)),
            Map.entry("USINT", new NatCodec(1, null, false)), Map.entry("CHAR", new NatCodec(1, null, false)),
            Map.entry("INT", new IntCodec(2)), Map.entry("UINT", new NatCodec(2, null, false)),
            Map.entry("WORD", new NatCodec(2, null, false)), Map.entry("WCHAR", new NatCodec(2, null, true)),
            Map.entry("DATE", new NatCodec(2, DATE_MAX_DAYS, false)), Map.entry("S5TIME", S5_CODEC),
            Map.entry("DINT", new IntCodec(4)), Map.entry("UDINT", new NatCodec(4, null, false)),
            Map.entry("DWORD", new NatCodec(4, null, false)), Map.entry("REAL", new NatCodec(4, null, false)),
            Map.entry("TIME", new IntCodec(4)), Map.entry("TOD", new NatCodec(4, TOD_MAX_MS, false)),
            Map.entry("LINT", new IntCodec(8)), Map.entry("ULINT", new NatCodec(8, null, false)),
            Map.entry("LWORD", new NatCodec(8, null, false)), Map.entry("LREAL", new NatCodec(8, null, false)),
            Map.entry("LTIME", new IntCodec(8)), Map.entry("LTOD", new NatCodec(8, LTOD_MAX_NS, false)),
            Map.entry("LDT", new NatCodec(8, LDT_MAX_NS, false)), Map.entry("DT", DT_CODEC),
            Map.entry("DTL", DTL_CODEC));

    static final List<String> TEXT_KINDS = List.of("STRING", "WSTRING", "FSTRING");

    /** {@code textType}: the string kind and its length, or {@code null}. */
    static Object[] textType(String datatype) {
        int open = datatype.indexOf('[');
        if (open < 0) {
            return null;
        }
        String kind = datatype.substring(0, open);
        String rest = datatype.substring(open + 1);
        if (!TEXT_KINDS.contains(kind) || !rest.endsWith("]")) {
            return null;
        }
        BigInteger n = parseNumber(rest.substring(0, rest.length() - 1));
        return n == null ? null : new Object[] {kind, n};
    }

    /** {@code layout}: null for unknown, the codec for elements, or {@code BITS}. */
    static final Codec BITS = null;

    static Codec layout(String datatype) throws Refused {
        if (datatype.equals("BOOL")) {
            return BITS;
        }
        Object[] t = textType(datatype);
        if (t != null) {
            BigInteger n = (BigInteger) t[1];
            if (n.bitLength() > 40) {
                throw new Refused();
            }
            return switch ((String) t[0]) {
                case "FSTRING" -> new FStrCodec(n.longValue());
                case "STRING" -> new StrCodec(n.longValue());
                default -> new WStrCodec(n.longValue());
            };
        }
        Codec c = CODECS.get(datatype);
        if (c == null) {
            throw new Refused();
        }
        return c;
    }

    static boolean[] toBits(byte[] bytes) {
        boolean[] bits = new boolean[bytes.length * 8];
        for (int i = 0; i < bits.length; i++) {
            bits[i] = (bytes[i / 8] >> (i % 8) & 1) != 0;
        }
        return bits;
    }

    static List<Scalar> decodeTag(String datatype, BigInteger count, BigInteger bit, byte[] bytes) throws Refused {
        Codec c = layout(datatype);
        List<Scalar> out = new ArrayList<>();
        if (c == BITS) {
            BigInteger needed = bit.add(count).add(BigInteger.valueOf(7)).shiftRight(3);
            if (!needed.equals(BigInteger.valueOf(bytes.length))) {
                throw new Refused();
            }
            boolean[] bits = toBits(bytes);
            int b = bit.intValue();
            int n = count.intValue();
            for (int i = b; i < Math.min(bits.length, b + n); i++) {
                out.add(new Bool(bits[i]));
            }
            return out;
        }
        if (!BigInteger.valueOf(c.width()).multiply(count).equals(BigInteger.valueOf(bytes.length))) {
            if (c.width() == 0 || count.compareTo(BigInteger.valueOf(bytes.length + 1L)) > 0) {
                throw new Refused();
            }
            throw new Refused();
        }
        long n = count.longValue();
        int w = (int) c.width();
        for (long i = 0; i < n; i++) {
            out.add(c.decode(Arrays.copyOfRange(bytes, (int) (i * w), (int) ((i + 1) * w))));
        }
        return out;
    }

    static byte[] encodeTag(String datatype, BigInteger count, BigInteger bit, byte[] current, List<Scalar> values)
            throws Refused {
        Codec c = layout(datatype);
        if (c == BITS) {
            boolean[] vs = new boolean[values.size()];
            for (int i = 0; i < vs.length; i++) {
                if (!(values.get(i) instanceof Bool b)) {
                    throw new Refused();
                }
                vs[i] = b.value();
            }
            BigInteger needed = bit.add(count).add(BigInteger.valueOf(7)).shiftRight(3);
            if (!needed.equals(BigInteger.valueOf(current.length)) || !count.equals(BigInteger.valueOf(vs.length))) {
                throw new Refused();
            }
            boolean[] bits = toBits(current);
            int b = bit.intValue();
            for (int i = 0; i < vs.length; i++) {
                bits[b + i] = vs[i];
            }
            byte[] out = new byte[current.length];
            for (int i = 0; i < bits.length; i++) {
                if (bits[i]) {
                    out[i / 8] |= (byte) (1 << (i % 8));
                }
            }
            return out;
        }
        if (!count.equals(BigInteger.valueOf(values.size()))) {
            throw new Refused();
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (Scalar v : values) {
            out.writeBytes(c.encode(v));
        }
        return out.toByteArray();
    }

    private static final List<String> SIGNED = List.of("SINT", "INT", "DINT", "LINT", "TIME", "LTIME");

    /** {@code parseScalar} of DecodeMain. */
    static Scalar parseScalar(String datatype, String text) throws Refused {
        if (datatype.equals("BOOL")) {
            return switch (text) {
                case "0" -> new Bool(false);
                case "1" -> new Bool(true);
                default -> throw new Refused();
            };
        } else if (datatype.startsWith("STRING[") || datatype.startsWith("FSTRING[")) {
            return new Chars(hexOrRefuse(text));
        } else if (datatype.startsWith("WSTRING[")) {
            byte[] b = hexOrRefuse(text);
            if (b.length % 2 != 0) {
                throw new Refused();
            }
            int[] u = new int[b.length / 2];
            for (int i = 0; i < u.length; i++) {
                u[i] = (b[2 * i] & 0xff) << 8 | b[2 * i + 1] & 0xff;
            }
            return new WChars(u);
        } else if (SIGNED.contains(datatype)) {
            return new Int(toInt(text));
        } else if (datatype.equals("DT") || datatype.equals("DTL")) {
            String[] parts = text.split(":", -1);
            if (parts.length != 8) {
                throw new Refused();
            }
            long[] v = new long[8];
            for (int i = 0; i < 8; i++) {
                BigInteger n = toNat(parts[i]);
                v[i] = n.bitLength() < 40 ? n.longValue() : Long.MAX_VALUE / 4;
            }
            return datatype.equals("DT") ? new Dt(v) : new Dtl(v);
        }
        return new Nat(toNat(text));
    }

    // ----- TagAddress -------------------------------------------------------------------------------------------

    /** A parsed tag of s7-lean's model; area is DB, MK, PE or PA. */
    record LTag(String area, BigInteger db, BigInteger offset, BigInteger bit, String datatype, BigInteger count) {
    }

    static boolean isSpace(int c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == 0x0b || c == 0x0c || (c >= 0x1c && c <= 0x1f);
    }

    static String strip(String s) {
        int a = 0;
        int b = s.length();
        while (a < b && isSpace(s.charAt(a))) {
            a++;
        }
        while (b > a && isSpace(s.charAt(b - 1))) {
            b--;
        }
        return s.substring(a, b);
    }

    static boolean digitsOnly(String s) {
        return !s.isEmpty() && s.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    static BigInteger parseNumber(String s) {
        return digitsOnly(s) ? new BigInteger(s) : null;
    }

    private static BigInteger number(String s) throws Refused {
        BigInteger n = parseNumber(s);
        if (n == null) {
            throw new Refused();
        }
        return n;
    }

    private static String upper(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            sb.append(c >= 'a' && c <= 'z' ? (char) (c - 32) : c);
        }
        return sb.toString();
    }

    private static Object[] parseType(String typePart) throws Refused {
        String t = strip(typePart);
        if (t.contains("[") && t.endsWith("]")) {
            int open = t.indexOf('[');
            String base = t.substring(0, open);
            BigInteger n = number(t.substring(open + 1, t.length() - 1));
            if (TEXT_KINDS.contains(base)) {
                return new Object[] {t, BigInteger.ONE};
            }
            if (n.signum() < 1) {
                throw new Refused();
            }
            return new Object[] {base, n};
        }
        return new Object[] {t, BigInteger.ONE};
    }

    private static BigInteger[] parseOffset(String s) throws Refused {
        if (s.contains(".")) {
            String[] p = s.split("\\.", -1);
            if (p.length != 2) {
                throw new Refused();
            }
            return new BigInteger[] {number(p[0]), number(p[1])};
        }
        return new BigInteger[] {number(s), BigInteger.ZERO};
    }

    private static BigInteger[] parseDbAddress(String s) throws Refused {
        if (s.startsWith("DBX")) {
            return parseOffset(s.substring(3));
        }
        if (s.startsWith("DBB") || s.startsWith("DBW") || s.startsWith("DBD")) {
            return new BigInteger[] {number(s.substring(3)), BigInteger.ZERO};
        }
        throw new Refused();
    }

    private static BigInteger[] parseSimpleAddress(String s) throws Refused {
        if (s.startsWith("B") || s.startsWith("W") || s.startsWith("D")) {
            return new BigInteger[] {number(s.substring(1)), BigInteger.ZERO};
        }
        return parseOffset(s);
    }

    private static void checkBit(String datatype, String part) throws Refused {
        if (part.contains(".") && !datatype.equals("BOOL")) {
            throw new Refused();
        }
    }

    private static LTag checked(LTag t) throws Refused {
        if (t.datatype().equals("BOOL") && t.bit().compareTo(BigInteger.valueOf(7)) > 0) {
            throw new Refused();
        }
        return t;
    }

    private static void ascii(String s) throws Refused {
        if (!s.chars().allMatch(c -> c < 128)) {
            throw new Refused();
        }
    }

    static LTag parsePlc4x(String raw) throws Refused {
        ascii(raw);
        String s = upper(strip(raw));
        if (!s.contains(":")) {
            throw new Refused();
        }
        String[] parts = s.split(":", -1);
        if (parts.length == 3 && parts[0].startsWith("DB")) {
            BigInteger db = number(parts[0].substring(2));
            BigInteger[] off = parseOffset(parts[1]);
            Object[] type = parseType(parts[2]);
            checkBit((String) type[0], parts[1]);
            return checked(new LTag("DB", db, off[0], off[1], (String) type[0], (BigInteger) type[1]));
        }
        if (parts.length != 2) {
            throw new Refused();
        }
        Object[] type = parseType(parts[1]);
        String datatype = (String) type[0];
        BigInteger count = (BigInteger) type[1];
        String addr = parts[0].startsWith("%") ? parts[0].substring(1) : parts[0];
        if (addr.startsWith("DB")) {
            if (!addr.substring(2).contains(".")) {
                throw new Refused();
            }
            int dot = addr.indexOf('.');
            BigInteger db = number(addr.substring(2, dot));
            String addrPart = addr.substring(dot + 1);
            BigInteger[] off = parseDbAddress(addrPart);
            checkBit(datatype, addrPart);
            return checked(new LTag("DB", db, off[0], off[1], datatype, count));
        }
        if (addr.isEmpty()) {
            throw new Refused();
        }
        String area = switch (addr.charAt(0)) {
            case 'M' -> "MK";
            case 'I' -> "PE";
            case 'Q' -> "PA";
            default -> throw new Refused();
        };
        BigInteger[] off = parseSimpleAddress(addr.substring(1));
        checkBit(datatype, addr);
        return checked(new LTag(area, BigInteger.ZERO, off[0], off[1], datatype, count));
    }

    private static final String[][] NODES7_TYPES = {
        {"USINT", "USINT"}, {"SINT", "SINT"}, {"ULI", "ULINT"}, {"LI", "LINT"}, {"LW", "LWORD"}, {"LR", "LREAL"},
        {"WS", "WSTRING"}, {"DI", "DINT"}, {"DW", "DWORD"}, {"X", "BOOL"}, {"B", "BYTE"}, {"C", "CHAR"},
        {"I", "INT"}, {"W", "WORD"}, {"D", "DWORD"}, {"R", "REAL"}, {"S", "STRING"},
    };

    private static Object[] nodeS7Type(String code, String trailing) throws Refused {
        for (String[] e : NODES7_TYPES) {
            if (e[0].equals(code)) {
                String datatype = e[1];
                if (datatype.equals("BOOL")) {
                    if (trailing == null) {
                        throw new Refused();
                    }
                    return new Object[] {"BOOL", number(trailing)};
                }
                if (datatype.equals("STRING") || datatype.equals("WSTRING")) {
                    if (trailing == null) {
                        throw new Refused();
                    }
                    return new Object[] {datatype + "[" + number(trailing) + "]", BigInteger.ZERO};
                }
                if (trailing != null) {
                    throw new Refused();
                }
                return new Object[] {datatype, BigInteger.ZERO};
            }
        }
        throw new Refused();
    }

    /** {@code offsetAndSuffix}: {offset, suffix or null}, or null. */
    private static String[] offsetAndSuffix(String s) {
        String[] p = s.split("\\.", -1);
        if (p.length == 1) {
            return digitsOnly(p[0]) ? new String[] {p[0], null} : null;
        }
        if (p.length == 2) {
            return digitsOnly(p[0]) && digitsOnly(p[1]) ? p : null;
        }
        return null;
    }

    private static int upperRun(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) >= 'A' && s.charAt(i) <= 'Z') {
            i++;
        }
        return i;
    }

    static LTag parseNodeS7(String raw) throws Refused {
        ascii(raw);
        String s = upper(strip(raw));
        if (s.startsWith("%")) {
            s = s.substring(1);
        }
        if (s.startsWith("DB") && s.substring(2).contains(",")) {
            String rest = s.substring(2);
            int comma = rest.indexOf(',');
            String db = rest.substring(0, comma);
            String tail = rest.substring(comma + 1);
            int run = upperRun(tail);
            String code = tail.substring(0, run);
            if (!digitsOnly(db) || code.isEmpty()) {
                throw new Refused();
            }
            String[] os = offsetAndSuffix(tail.substring(run));
            if (os == null) {
                throw new Refused();
            }
            Object[] t = nodeS7Type(code, os[1]);
            return checked(new LTag("DB", new BigInteger(db), new BigInteger(os[0]), (BigInteger) t[1], (String) t[0],
                    BigInteger.ONE));
        }
        if (s.isEmpty()) {
            throw new Refused();
        }
        String area = switch (s.charAt(0)) {
            case 'M' -> "MK";
            case 'I', 'E' -> "PE";
            case 'Q', 'A' -> "PA";
            default -> null;
        };
        String tail = s.substring(1);
        int run = upperRun(tail);
        String[] os = offsetAndSuffix(tail.substring(run));
        if (area == null || os == null) {
            throw new Refused();
        }
        String code = tail.substring(0, run);
        if (code.isEmpty()) {
            if (os[1] == null) {
                throw new Refused();
            }
            return checked(new LTag(area, BigInteger.ZERO, new BigInteger(os[0]), new BigInteger(os[1]), "BOOL",
                    BigInteger.ONE));
        }
        Object[] t = nodeS7Type(code, os[1]);
        return checked(new LTag(area, BigInteger.ZERO, new BigInteger(os[0]), (BigInteger) t[1], (String) t[0],
                BigInteger.ONE));
    }

    private static final Map<String, Integer> FIXED_SIZES = Map.ofEntries(Map.entry("BOOL", 1), Map.entry("BYTE", 1),
            Map.entry("SINT", 1), Map.entry("USINT", 1), Map.entry("CHAR", 1), Map.entry("INT", 2),
            Map.entry("UINT", 2), Map.entry("WORD", 2), Map.entry("WCHAR", 2), Map.entry("DATE", 2),
            Map.entry("S5TIME", 2), Map.entry("DINT", 4), Map.entry("UDINT", 4), Map.entry("DWORD", 4),
            Map.entry("REAL", 4), Map.entry("TIME", 4), Map.entry("TOD", 4), Map.entry("LINT", 8),
            Map.entry("ULINT", 8), Map.entry("LWORD", 8), Map.entry("LREAL", 8), Map.entry("LTIME", 8),
            Map.entry("LTOD", 8), Map.entry("LDT", 8), Map.entry("DT", 8), Map.entry("DTL", 12));

    static boolean hasSize(String datatype) {
        return textType(datatype) != null || FIXED_SIZES.containsKey(datatype);
    }

    /** {@code parseTag}: the dialect ({@code plc4x} or {@code nodes7}) and the tag. */
    static Object[] parseTag(String s, boolean strict) throws Refused {
        String t = strip(s);
        Object[] r;
        if (t.contains(",")) {
            r = new Object[] {"nodes7", parseNodeS7(t)};
        } else if (t.contains(":")) {
            r = new Object[] {"plc4x", parsePlc4x(t)};
        } else if (strict) {
            throw new Refused();
        } else {
            r = new Object[] {"nodes7", parseNodeS7(t)};
        }
        if (strict && !hasSize(((LTag) r[1]).datatype())) {
            throw new Refused();
        }
        return r;
    }

    private static String prefix(String area) {
        return switch (area) {
            case "DB" -> "DB";
            case "MK" -> "M";
            case "PE" -> "I";
            default -> "Q";
        };
    }

    static String renderPlc4x(LTag t) {
        String typePart = textType(t.datatype()) != null ? t.datatype()
                : t.count().compareTo(BigInteger.ONE) > 0 ? t.datatype() + "[" + t.count() + "]" : t.datatype();
        boolean bool = t.datatype().equals("BOOL");
        if (t.area().equals("DB")) {
            return bool ? "DB" + t.db() + ".DBX" + t.offset() + "." + t.bit() + ":" + typePart
                    : "DB" + t.db() + ":" + t.offset() + ":" + typePart;
        }
        return bool ? prefix(t.area()) + t.offset() + "." + t.bit() + ":" + typePart
                : prefix(t.area()) + t.offset() + ":" + typePart;
    }

    private static final Map<String, String> NODES7_CODES = Map.ofEntries(Map.entry("BYTE", "B"),
            Map.entry("CHAR", "C"), Map.entry("SINT", "SINT"), Map.entry("USINT", "USINT"), Map.entry("INT", "I"),
            Map.entry("WORD", "W"), Map.entry("DINT", "DI"), Map.entry("DWORD", "DW"), Map.entry("REAL", "R"),
            Map.entry("LREAL", "LR"), Map.entry("LINT", "LI"), Map.entry("ULINT", "ULI"), Map.entry("LWORD", "LW"));

    /** {@code renderNodeS7?}: the nodeS7 text, or null when nodeS7 cannot name the tag. */
    static String renderNodeS7(LTag t) {
        boolean bool = t.datatype().equals("BOOL");
        boolean nameable = t.count().equals(BigInteger.ONE) && (t.area().equals("DB") || t.db().signum() == 0);
        if (nameable) {
            if (bool) {
                nameable = t.bit().compareTo(BigInteger.valueOf(7)) <= 0;
            } else {
                Object[] tt = textType(t.datatype());
                nameable = t.bit().signum() == 0 && (NODES7_CODES.containsKey(t.datatype()) || tt != null
                        && (tt[0].equals("STRING") || tt[0].equals("WSTRING"))
                        && t.datatype().equals(tt[0] + "[" + tt[1] + "]"));
            }
        }
        if (!nameable) {
            return null;
        }
        String body;
        Object[] tt = textType(t.datatype());
        if (bool) {
            body = (t.area().equals("DB") ? "X" : "") + t.offset() + "." + t.bit();
        } else if (tt != null) {
            String d = t.datatype();
            body = (tt[0].equals("STRING") ? "S" : "WS") + t.offset() + "." + d.substring(d.indexOf('[') + 1, d.length() - 1);
        } else {
            body = NODES7_CODES.getOrDefault(t.datatype(), t.datatype()) + t.offset();
        }
        return t.area().equals("DB") ? "DB" + t.db() + "," + body : prefix(t.area()) + body;
    }

    /** Strict UTF-8, as Lean's {@code String.fromUTF8?}. */
    static String utf8(byte[] b) throws Refused {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            throw new Refused();
        }
    }

    // ----- DbSpec -----------------------------------------------------------------------------------------------

    record Entry(String name, String index, String type) {
    }

    private static boolean asciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static Entry parseLine(String line) {
        if (line.isEmpty()) {
            return null;
        }
        int first = 0;
        while (first < line.length() && isSpace(line.charAt(first))) {
            first++;
        }
        if (first < line.length() && line.charAt(first) == '#') {
            return null;
        }
        String s = strip(line);
        int a = 0;
        while (a < s.length() && asciiDigit(s.charAt(a))) {
            a++;
        }
        if (a == 0) {
            return null;
        }
        String index;
        String r;
        if (a < s.length() && s.charAt(a) == '.') {
            int b = a + 1;
            while (b < s.length() && asciiDigit(s.charAt(b))) {
                b++;
            }
            if (b == a + 1) {
                return null;
            }
            index = s.substring(0, b);
            r = s.substring(b);
        } else {
            index = s.substring(0, a);
            r = s.substring(a);
        }
        if (r.isEmpty() || !isSpace(r.charAt(0))) {
            return null;
        }
        int typeStart = r.length();
        while (typeStart > 0 && !isSpace(r.charAt(typeStart - 1))) {
            typeStart--;
        }
        String type = r.substring(typeStart);
        String before = r.substring(0, typeStart);
        if (type.isEmpty()) {
            return null;
        }
        if (before.chars().allMatch(OracleModels::isSpace)) {
            return before.length() >= 2 ? new Entry("", index, type) : null;
        }
        return new Entry(strip(before), index, type);
    }

    static List<Entry> parseSpecification(String text) {
        List<Entry> out = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            Entry e = parseLine(line);
            if (e == null) {
                continue;
            }
            boolean replaced = false;
            for (int i = 0; i < out.size(); i++) {
                if (out.get(i).name().equals(e.name())) {
                    out.set(i, e);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                out.add(e);
            }
        }
        return out;
    }

    static String rowOffset(Entry e) {
        if (upper(e.type()).equals("BOOL")) {
            String[] p = e.index().split("\\.", -1);
            if (p.length != 2) {
                return "-";
            }
            return digitsValue(p[0]) + "." + digitsValue(p[1]);
        }
        int a = 0;
        while (a < e.index().length() && asciiDigit(e.index().charAt(a))) {
            a++;
        }
        return digitsValue(e.index().substring(0, a)).toString();
    }

    /** {@code digitsValue}: the decimal value of a digit run (0 for an empty run). */
    private static BigInteger digitsValue(String s) {
        BigInteger v = BigInteger.ZERO;
        for (char c : s.toCharArray()) {
            v = v.multiply(BigInteger.TEN).add(BigInteger.valueOf(c - '0'));
        }
        return v;
    }

    // ----- Optimizer --------------------------------------------------------------------------------------------

    record Item(long area, long db, long offset, long bit, long length, int index) {
        long end() {
            return offset + length;
        }
    }

    record Block(long area, long db, long start, long length, List<Item> items) {
        long end() {
            return start + length;
        }
    }

    private static boolean mergeable(long area) {
        return area == 0x81 || area == 0x82 || area == 0x83 || area == 0x84;
    }

    private static int compare(Item a, Item b) {
        if (a.area() != b.area()) {
            return Long.compare(a.area(), b.area());
        }
        if (a.db() != b.db()) {
            return Long.compare(a.db(), b.db());
        }
        if (a.offset() != b.offset()) {
            return Long.compare(a.offset(), b.offset());
        }
        if (a.bit() != b.bit()) {
            return Long.compare(a.bit(), b.bit());
        }
        return Long.compare(b.length(), a.length());
    }

    static List<List<Block>> plan(long maxGap, long maxBlock, long pdu, long maxItems, List<Item> items) {
        List<Item> sorted = new ArrayList<>(items);
        sorted.sort(OracleModels::compare);
        List<Block> blocks = new ArrayList<>();
        Block b = null;
        for (Item i : sorted) {
            if (b == null) {
                b = new Block(i.area(), i.db(), i.offset(), i.length(), List.of(i));
                continue;
            }
            boolean joins = i.area() == b.area() && i.db() == b.db() && mergeable(b.area())
                    && i.offset() <= b.end() + maxGap && Math.max(b.end(), i.end()) - b.start() <= maxBlock;
            if (joins) {
                List<Item> its = new ArrayList<>(b.items());
                its.add(i);
                b = new Block(b.area(), b.db(), b.start(), Math.max(b.end(), i.end()) - b.start(), its);
            } else {
                blocks.add(b);
                b = new Block(i.area(), i.db(), i.offset(), i.length(), List.of(i));
            }
        }
        if (b != null) {
            blocks.add(b);
        }
        long splitLimit = Math.max(0, pdu - 18);
        List<Block> split = new ArrayList<>();
        for (Block blk : blocks) {
            split.addAll(splitBlock(splitLimit, blk));
        }
        List<List<Block>> packets = new ArrayList<>();
        List<Block> current = new ArrayList<>();
        for (Block blk : split) {
            List<Block> with = new ArrayList<>(current);
            with.add(blk);
            long request = 14 + 12L * with.size();
            long reply = 14;
            for (Block x : with) {
                reply += 4 + x.length() + x.length() % 2;
            }
            boolean fits = request <= pdu && reply <= pdu && current.size() < maxItems;
            if (!current.isEmpty() && !fits) {
                packets.add(current);
                current = new ArrayList<>(List.of(blk));
            } else {
                current = with;
            }
        }
        if (!current.isEmpty()) {
            packets.add(current);
        }
        return packets;
    }

    private static List<Block> splitBlock(long maxBlock, Block b) {
        if (b.length() <= maxBlock) {
            return List.of(b);
        }
        List<Block> out = new ArrayList<>();
        if (b.items().isEmpty()) {
            return out;
        }
        long start = b.items().get(0).offset();
        long stop = start;
        List<Item> current = new ArrayList<>();
        for (Item i : b.items()) {
            long newStop = Math.max(stop, i.end());
            if (!current.isEmpty() && newStop - start > maxBlock) {
                out.add(new Block(b.area(), b.db(), start, stop - start, current));
                start = i.offset();
                stop = i.end();
                current = new ArrayList<>(List.of(i));
            } else {
                stop = newStop;
                current.add(i);
            }
        }
        if (!current.isEmpty()) {
            out.add(new Block(b.area(), b.db(), start, Math.max(0, stop - start), current));
        }
        return out;
    }
}
