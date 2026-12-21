package io.github.gijzelaerr.s7;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The job handling of python-snap7's server emulator ({@code Server._process_request} and
 * {@code _handle_client}), following s7-lean's Server and ServerSession models, without IO: setup
 * communication, read and write var (one item or several), USER_DATA (block lists, block info, SZL, clock,
 * passwords), PLC control, upload and download. {@link Server} runs it over TCP.
 */
public final class ServerJobs {

    private ServerJobs() {
    }

    /** The CPU state SZL 0x0424 reports for RUN. */
    public static final int CPU_RUN = 8;
    /** The CPU state SZL 0x0424 reports for STOP. */
    public static final int CPU_STOP = 4;

    /** A registered memory area. Several areas may share a code and index: the first is read, a write updates all. */
    public static final class MemArea {
        final int code;
        final int index;
        byte[] data;
        final boolean readOnly;

        /**
         * @param code     the area code on the wire (0x84 DB, 0x83 MK, 0x81 PE, 0x82 PA, 0x1C CT, 0x1D TM)
         * @param index    the DB number, 0 for the other areas
         * @param data     the bytes, kept as they are
         * @param readOnly whether clients may not write it
         */
        public MemArea(int code, int index, byte[] data, boolean readOnly) {
            this.code = code;
            this.index = index;
            this.data = data;
            this.readOnly = readOnly;
        }

        /** The area code. */
        public int code() {
            return code;
        }

        /** The DB number, or 0. */
        public int index() {
            return index;
        }

        /** The current bytes (not a copy). */
        public byte[] data() {
            return data;
        }

        /** Whether clients may not write it. */
        public boolean readOnly() {
            return readOnly;
        }
    }

    /**
     * The time the server reports as the PLC clock.
     *
     * @param year        the year
     * @param month       1 to 12
     * @param day         1 to 31
     * @param hour        0 to 23
     * @param minute      0 to 59
     * @param second      0 to 59
     * @param millisecond 0 to 999
     * @param weekday     1 (Sunday) to 7
     */
    public record Clock(int year, int month, int day, int hour, int minute, int second, int millisecond,
            int weekday) {
    }

    // ----- bytes ------------------------------------------------------------------------------------------------

    private static byte[] be16(int n) {
        return new byte[] {(byte) (n >> 8), (byte) n};
    }

    private static byte[] be32(int n) {
        return new byte[] {(byte) (n >> 24), (byte) (n >> 16), (byte) (n >> 8), (byte) n};
    }

    private static int at(byte[] b, int i) {
        return i >= 0 && i < b.length ? b[i] & 0xFF : 0;
    }

    private static int val16(byte[] b, int i) {
        return at(b, i) << 8 | at(b, i + 1);
    }

    private static byte[] bytes(int... v) {
        byte[] out = new byte[v.length];
        for (int i = 0; i < v.length; i++) {
            out[i] = (byte) v[i];
        }
        return out;
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            if (p != null) {
                out.writeBytes(p);
            }
        }
        return out.toByteArray();
    }

    private static byte[] take(byte[] b, int n) {
        return Arrays.copyOf(b, Math.max(0, Math.min(n, b.length)));
    }

    private static byte[] drop(byte[] b, int n) {
        return Arrays.copyOfRange(b, Math.max(0, Math.min(n, b.length)), b.length);
    }

    private static byte[] slice(byte[] b, int from, int to) {
        return Arrays.copyOfRange(b, from, to);
    }

    private static byte[] replaceAt(byte[] data, int start, byte[] w) {
        return cat(take(data, start), w, drop(data, start + w.length));
    }

    private static boolean contains(byte[] hay, String needle) {
        byte[] n = needle.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int i = 0; i + n.length <= hay.length; i++) {
            for (int j = 0; j < n.length; j++) {
                if (hay[i + j] != n[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    // ----- memory -----------------------------------------------------------------------------------------------

    static MemArea lookup(List<MemArea> m, int code, int index) {
        for (MemArea a : m) {
            if (a.code == code && a.index == index) {
                return a;
            }
        }
        return null;
    }

    static void update(List<MemArea> m, int code, int index, java.util.function.UnaryOperator<byte[]> f) {
        for (MemArea a : m) {
            if (a.code == code && a.index == index) {
                a.data = f.apply(a.data);
            }
        }
    }

    private record Read(int rc, byte[] data) {
    }

    private static Read readArea(List<MemArea> m, int code, int index, int start, long count) {
        MemArea a = lookup(m, code, index);
        if (a == null) {
            return new Read(0x0A, new byte[0]);
        }
        if (start + count > a.data.length) {
            return new Read(0x05, new byte[0]);
        }
        return new Read(0xFF, take(drop(a.data, start), (int) count));
    }

    private static int writeItem(List<MemArea> m, int code, int index, int start, byte[] w) {
        MemArea a = lookup(m, code, index);
        if (a == null) {
            return 0x0A;
        } else if (a.readOnly) {
            return 0x03;
        } else if ((long) start + w.length > a.data.length) {
            return 0x05;
        }
        update(m, code, index, d -> replaceAt(d, start, w));
        return 0xFF;
    }

    private static int writeBit(List<MemArea> m, int code, int index, int start, int bit, byte[] w) {
        MemArea a = lookup(m, code, index);
        if (a == null) {
            return 0x0A;
        } else if (a.readOnly) {
            return 0x03;
        } else if (w.length == 0) {
            return 0x07;
        } else if (start >= a.data.length) {
            return 0x05;
        }
        boolean on = (w[0] & 1) == 1;
        update(m, code, index, d -> {
            if (start < d.length) {
                d = d.clone();
                d[start] = (byte) (on ? d[start] | 1 << bit : d[start] & ~(1 << bit));
            }
            return d;
        });
        return 0xFF;
    }

    // ----- requests ---------------------------------------------------------------------------------------------

    private record Spec(int wordLen, int count, int db, int area, int start, int bit) {
        Server.Access access(boolean write, int size, int result) {
            return new Server.Access(write, area, db, start, bit, size, wordLen, result);
        }
    }

    /** The calls the job handling makes for each read or write item. */
    interface Hooks {
        /** Whether {@link #rw} serves the items instead of the registered areas. */
        default boolean servesItems() {
            return false;
        }

        /** Serves an item instead of the areas (see {@link Server.RwAreaCallback}). */
        default boolean rw(Server.Access access, byte[] data) {
            return false;
        }

        /** Sees each answered item. */
        default void after(Server.Access access) {
        }
    }

    static final Hooks NO_HOOKS = new Hooks() {
    };

    private static Read readItem(List<MemArea> m, Hooks h, Spec s) {
        long count = byteCount(s.wordLen, s.count);
        Read r;
        if (h.servesItems()) {
            if (count > 65535) {
                r = new Read(0x05, new byte[0]);
            } else {
                byte[] data = new byte[(int) count];
                r = h.rw(s.access(false, (int) count, 0xFF), data) ? new Read(0xFF, data) : new Read(0x0A, new byte[0]);
            }
        } else {
            r = readArea(m, s.area, s.db, s.start, count);
        }
        h.after(s.access(false, (int) Math.min(count, Integer.MAX_VALUE), r.rc));
        return r;
    }

    private static int writeOne(List<MemArea> m, Hooks h, Spec s, byte[] w) {
        boolean isBit = s.wordLen == 0x01;
        int rc;
        if (h.servesItems()) {
            if (isBit && w.length == 0) {
                rc = 0x07;
            } else {
                byte[] data = isBit ? bytes(w[0] & 1) : w.clone();
                rc = h.rw(s.access(true, data.length, 0xFF), data) ? 0xFF : 0x0A;
            }
        } else {
            rc = isBit ? writeBit(m, s.area, s.db, s.start, s.bit, w) : writeItem(m, s.area, s.db, s.start, w);
        }
        h.after(s.access(true, isBit ? 1 : w.length, rc));
        return rc;
    }

    /** The areas (wire code, DB number) a read or write job's items address, for the area locks; empty for others. */
    static List<int[]> itemAreas(byte[] pdu) {
        List<int[]> out = new ArrayList<>();
        Request r = parseRequest(pdu);
        if (r == null || r.pduType == 0x07 || r.parameters.length < 14) {
            return out;
        }
        int f = r.parameters[0] & 0xFF;
        if (f != 0x04 && f != 0x05) {
            return out;
        }
        for (byte[] c : specChunks(Math.max(1, r.parameters[1] & 0xFF), r.parameters, 2)) {
            Spec s = parseSpec(c);
            if (s != null) {
                out.add(new int[] {s.area, s.db});
            }
        }
        return out;
    }

    private static final Spec DEFAULT_SPEC = new Spec(0, 0, 0, 0x84, 0, 0);

    private static boolean validArea(int code) {
        return code == 0x81 || code == 0x82 || code == 0x83 || code == 0x84 || code == 0x1C || code == 0x1D;
    }

    private static Spec parseSpec(byte[] b) {
        if (b.length != 12 || !validArea(b[8] & 0xFF)) {
            return null;
        }
        int address = (b[9] & 0xFF) << 16 | (b[10] & 0xFF) << 8 | b[11] & 0xFF;
        int wordLen = b[3] & 0xFF;
        int start = wordLen == 0x1C || wordLen == 0x1D ? address * 2 : address / 8;
        return new Spec(wordLen, val16(b, 4), val16(b, 6), b[8] & 0xFF, start, wordLen == 0x01 ? address % 8 : 0);
    }

    private static long byteCount(int wordLen, int count) {
        return switch (wordLen) {
            case 0x1D, 0x1C, 0x04, 0x05 -> count * 2L;
            case 0x06, 0x08, 0x07 -> count * 4L;
            case 0x01 -> 1;
            default -> count;
        };
    }

    private static List<byte[]> specChunks(int n, byte[] b, int from) {
        List<byte[]> out = new ArrayList<>();
        int at = from;
        for (; n > 0 && b.length - at >= 12; n--) {
            out.add(slice(b, at, at + 12));
            at += 12;
        }
        return out;
    }

    private record Request(int pduType, int sequence, byte[] parameters, byte[] data) {
    }

    private static Request parseRequest(byte[] b) {
        if (b.length < 10 || b[0] != 0x32) {
            return null;
        }
        int pl = val16(b, 6);
        int dl = val16(b, 8);
        if (b.length - 10 != pl + dl) {
            return null;
        }
        return new Request(b[1] & 0xFF, val16(b, 4), slice(b, 10, 10 + pl), slice(b, 10 + pl, b.length));
    }

    private static byte[] sectionData(byte[] d) {
        if (d.length < 4) {
            return new byte[0];
        }
        int n = val16(d, 2);
        int ts = d[1] & 0xFF;
        if (!(ts == 0x00 || ts == 0x03 || ts == 0x06 || ts == 0x07 || ts == 0x09)) {
            n /= 8;
        }
        return take(drop(d, 4), n);
    }

    private static byte[] errorReply(int sequence, int code) {
        return cat(bytes(0x32, 0x02, 0, 0), be16(sequence), bytes(0, 0, 0, 0, code >> 8, code));
    }

    private static byte[] ackData(int sequence, byte[] parameters, byte[] data) {
        return cat(bytes(0x32, 0x03, 0, 0), be16(sequence), be16(parameters.length), be16(data.length), bytes(0, 0),
                parameters, data);
    }

    private static int bitOf(byte b, int bit) {
        return (b & 0xFF) >> bit & 1;
    }

    private static byte[] readItemBytes(List<MemArea> m, Hooks h, Spec s, boolean last) {
        Read r = readItem(m, h, s);
        if (r.rc != 0xFF) {
            return bytes(r.rc, 0, 0, 0);
        }
        if (s.wordLen == 0x01) {
            int v = r.data.length > 0 ? bitOf(r.data[0], s.bit) : 0;
            return last ? bytes(0xFF, 0x03, 0x00, 0x01, v) : bytes(0xFF, 0x03, 0x00, 0x01, v, 0);
        }
        if ((long) r.data.length * 8 > 65535) {
            return null;
        }
        byte[] out = cat(bytes(0xFF, 0x04), be16(r.data.length * 8), r.data);
        return !last && r.data.length % 2 == 1 ? cat(out, bytes(0)) : out;
    }

    private static byte[] handleRead(List<MemArea> m, Hooks h, Request r) {
        byte[] p = r.parameters;
        if (p.length >= 14 && (p[1] & 0xFF) > 1) {
            List<Spec> specs = new ArrayList<>();
            for (byte[] c : specChunks(p[1] & 0xFF, p, 2)) {
                Spec s = parseSpec(c);
                if (s != null) {
                    specs.add(s);
                }
            }
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            for (int i = 0; i < specs.size(); i++) {
                byte[] item = readItemBytes(m, h, specs.get(i), i == specs.size() - 1);
                if (item == null) {
                    return errorReply(r.sequence, 0x8000);
                }
                data.writeBytes(item);
            }
            if (data.size() > 65535) {
                return errorReply(r.sequence, 0x8000);
            }
            return ackData(r.sequence, bytes(0x04, specs.size()), data.toByteArray());
        }
        if (p.length < 14) {
            return errorReply(r.sequence, 0x8001);
        }
        Spec s = parseSpec(slice(p, 2, 14));
        if (s == null) {
            return errorReply(r.sequence, 0x8001);
        }
        Read rd = readItem(m, h, s);
        byte[] data = rd.data;
        boolean isBit = s.wordLen == 0x01;
        if (isBit && rd.rc == 0xFF) {
            data = data.length > 0 ? bytes(bitOf(data[0], s.bit)) : new byte[0];
        }
        int ts = rd.rc != 0xFF ? 0 : isBit ? 0x03 : 0x04;
        long n = isBit ? data.length : data.length * 8L;
        if (n > 65535) {
            return errorReply(r.sequence, 0x8000);
        }
        return ackData(r.sequence, bytes(0x04, 0x01), cat(bytes(rd.rc, ts), be16((int) n), data));
    }

    private static int[] writeItemAt(List<MemArea> m, Hooks h, Spec s, byte[] dataSec, int offset, boolean last) {
        if ((long) offset + 4 > dataSec.length) {
            return new int[] {0x07, offset};
        }
        int ts = at(dataSec, offset + 1);
        int n = val16(dataSec, offset + 2);
        if (!(ts == 0x03 || ts == 0x07 || ts == 0x09)) {
            n /= 8;
        }
        byte[] w = take(drop(dataSec, offset + 4), n);
        int next = offset + 4 + n;
        if (!last && n % 2 == 1) {
            next++;
        }
        if (w.length != n) {
            return new int[] {0x07, next};
        }
        int rc = writeOne(m, h, s, w);
        return new int[] {rc, next};
    }

    private static byte[] handleWrite(List<MemArea> m, Hooks h, Request r) {
        byte[] p = r.parameters;
        if (p.length >= 14 && (p[1] & 0xFF) > 1) {
            List<byte[]> chunks = specChunks(p[1] & 0xFF, p, 2);
            byte[] rcs = new byte[chunks.size()];
            int offset = 0;
            for (int i = 0; i < chunks.size(); i++) {
                Spec s = parseSpec(chunks.get(i));
                int[] res = writeItemAt(m, h, s != null ? s : DEFAULT_SPEC, r.data, offset, i == chunks.size() - 1);
                rcs[i] = (byte) res[0];
                offset = res[1];
            }
            return ackData(r.sequence, bytes(0x05, chunks.size()), rcs);
        }
        if (p.length < 14) {
            return errorReply(r.sequence, 0x8001);
        }
        Spec s = parseSpec(slice(p, 2, 14));
        if (s == null) {
            return errorReply(r.sequence, 0x8001);
        }
        byte[] w = sectionData(r.data);
        if (w.length == 0) {
            return errorReply(r.sequence, 0x8001);
        }
        int rc = writeOne(m, h, s, w);
        return ackData(r.sequence, bytes(0x05, 0x01), bytes(rc));
    }

    private static byte[] handleSetup(Request r) {
        int pdu = r.parameters.length >= 8 ? val16(r.parameters, 6) : 480;
        return ackData(r.sequence, cat(bytes(0xF0, 0, 0, 1, 0, 1), be16(Math.min(pdu, 480))), new byte[0]);
    }

    // ----- USER_DATA --------------------------------------------------------------------------------------------

    private static int toBcd(int n) {
        return n / 10 * 16 + n % 10;
    }

    private static int fromBcd(int b) {
        if (b >> 4 > 9 || (b & 15) > 9) {
            return -1;
        }
        return (b >> 4) * 10 + (b & 15);
    }

    private static byte[] clockBytes(Clock now) {
        return bytes(0, now.year() < 2000 ? 0x19 : 0x20, toBcd(now.year() % 100), toBcd(now.month()), toBcd(now.day()),
                toBcd(now.hour()), toBcd(now.minute()), toBcd(now.second()), toBcd(now.millisecond() / 10),
                now.millisecond() % 10 * 16 + now.weekday());
    }

    private static boolean leapYear(int y) {
        return y % 4 == 0 && (y % 100 != 0 || y % 400 == 0);
    }

    private static int daysInMonth(int y, int m) {
        if (m == 2) {
            return leapYear(y) ? 29 : 28;
        }
        return m == 4 || m == 6 || m == 9 || m == 11 ? 30 : 31;
    }

    private static boolean clockValid(byte[] b) {
        if (b.length != 10 || b[0] != 0 || (b[1] != 0x19 && b[1] != 0x20) || (b[9] & 0xFF) >> 4 > 9 || (b[9] & 15) < 1
                || (b[9] & 15) > 7) {
            return false;
        }
        int[] f = new int[7];
        int[] idx = {8, 2, 3, 4, 5, 6, 7};
        for (int i = 0; i < 7; i++) {
            f[i] = fromBcd(b[idx[i]] & 0xFF);
            if (f[i] < 0) {
                return false;
            }
        }
        int y = f[1];
        int mo = f[2];
        int d = f[3];
        int year = y < 90 ? 2000 + y : 1900 + y;
        return mo >= 1 && mo <= 12 && d >= 1 && d <= daysInMonth(year, mo) && f[4] <= 23 && f[5] <= 59 && f[6] <= 59;
    }

    /** ASCII digits only; -1 for anything else or nothing. */
    private static long asciiInt(byte[] raw) {
        if (raw.length == 0) {
            return -1;
        }
        long n = 0;
        for (byte b : raw) {
            if (b < 0x30 || b > 0x39) {
                return -1;
            }
            n = n * 10 + (b - 0x30);
        }
        return n;
    }

    private static byte[] padTo(int n, int pad, byte[] w) {
        byte[] out = new byte[n];
        Arrays.fill(out, (byte) pad);
        System.arraycopy(w, 0, out, 0, Math.min(n, w.length));
        return out;
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] szlData(int cpu, int id) {
        switch (id) {
            case 0x001C -> {
                byte[] d = new byte[210];
                d = replaceAt(d, 6, padTo(24, 0, ascii("SNAP7-SERVER")));
                d = replaceAt(d, 40, padTo(24, 0, ascii("CPU 315-2 PN/DP")));
                d = replaceAt(d, 108, padTo(26, 0, ascii("Original Siemens Equipment")));
                d = replaceAt(d, 142, padTo(24, 0, ascii("S C-C2UR28922012")));
                return replaceAt(d, 176, padTo(32, 0, ascii("CPU 315-2 PN/DP")));
            }
            case 0x0011 -> {
                byte[] mlfb = padTo(20, 0x20, ascii("6ES7 315-2EH14-0AB0"));
                return cat(be16(28), be16(3), be16(1), mlfb, bytes(0, 0, 0, 1, 0, 0), be16(6), mlfb, bytes(0, 0, 0, 1, 0, 0),
                        be16(7), padTo(20, 0x20, new byte[0]), bytes(0, 0, 0x56, 3, 3, 0));
            }
            case 0x0131 -> {
                byte[] record = padTo(40, 0, cat(be16(1), be16(480), be16(32), be32(12), be32(12)));
                return cat(be16(40), be16(1), record);
            }
            case 0x0232 -> {
                return cat(be16(12), be16(1), be16(4), be16(1), new byte[8]);
            }
            case 0x0424 -> {
                int event = cpu == 8 ? 0x4302 : cpu == 4 ? 0x4304 : 0;
                return cat(be16(20), be16(1), be16(event), bytes(0xFF, cpu), new byte[16]);
            }
            case 0x0000 -> {
                // LENTHDR 2, N_DR 7, the IDs
                return cat(be16(2), be16(7), bytes(0x00, 0x00, 0x00, 0x11, 0x00, 0x1C, 0x00, 0xA0, 0x01, 0x31, 0x02, 0x32, 0x04, 0x24));
            }
            case 0x00A0 -> {
                // the diagnostic buffer: one record, event 0x4302 at 2024-01-01 00:00:00.000 (a Monday)
                return cat(be16(20), be16(1), be16(0x4302), new byte[10], bytes(0x24, 0x01, 0x01, 0, 0, 0, 0, 0x02));
            }
            default -> {
                return null;
            }
        }
    }

    private static byte[] userDataError(int sequence, int group, int sub, int seq, int code) {
        return cat(bytes(0x32, 0x07, 0, 0), be16(sequence), be16(12), be16(4),
                bytes(0x00, 0x01, 0x12, 0x08, 0x12, 0x80 | group, sub, seq, 0x00, 0x00), be16(code), bytes(0x0A, 0, 0, 0));
    }

    private static byte[] userDataReply(int sequence, int group, int sub, int seq, byte[] data) {
        byte[] part = bytes(0x0A, 0, 0, 0);
        if (data != null) {
            if (data.length + 4 > 65535) {
                return userDataError(sequence, group, sub, seq, 0x8000);
            }
            part = cat(bytes(0xFF, 0x09), be16(data.length), data);
        }
        return cat(bytes(0x32, 0x07, 0, 0), be16(sequence), be16(12), be16(part.length),
                bytes(0x00, 0x01, 0x12, 0x08, 0x12, 0x80 | group, sub, seq, 0, 0, 0, 0), part);
    }

    private static List<Integer> dbNumbers(List<MemArea> m) {
        List<Integer> out = new ArrayList<>();
        for (MemArea a : m) {
            if (a.code == 0x84) {
                out.add(a.index);
            }
        }
        return out;
    }

    private static byte[] listAll(List<MemArea> m) {
        int n = dbNumbers(m).size();
        if (n > 65535) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int t : new int[] {0x38, 0x45, 0x43, 0x41, 0x42, 0x44, 0x46}) {
            out.writeBytes(cat(bytes(0x30, t), be16(t == 0x41 ? n : 0)));
        }
        return out.toByteArray();
    }

    private static int listTarget(byte[] raw) {
        if (raw.length >= 2 && raw[0] == 0x30) {
            return raw[1] & 0xFF;
        }
        return raw.length >= 1 ? raw[0] & 0xFF : 0x41;
    }

    private static byte[] listOfType(List<MemArea> m, byte[] raw) {
        if (listTarget(raw) != 0x41) {
            return new byte[0];
        }
        List<Integer> dbs = dbNumbers(m);
        dbs.sort(null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int n : dbs) {
            if (n > 65535) {
                return null;
            }
            out.writeBytes(cat(be16(n), bytes(0, 0)));
        }
        return out.toByteArray();
    }

    private static long[] blockInfoTarget(byte[] raw) {
        if (raw.length >= 8 && raw[0] == 0x30) {
            long n = asciiInt(take(drop(raw, 2), 5));
            return new long[] {raw[1] & 0xFF, n < 0 ? 1 : n};
        }
        if (raw.length >= 3) {
            return new long[] {raw[0] & 0xFF, val16(raw, 1)};
        }
        return new long[] {0x41, 1};
    }

    private record Answer(byte[] data, int code) {
    }

    private static Answer blockInfo(List<MemArea> m, byte[] raw) {
        long[] target = blockInfoTarget(raw);
        if (target[0] != 0x41) {
            return new Answer(null, 0x8104);
        }
        MemArea a = target[1] > Integer.MAX_VALUE ? null : lookup(m, 0x84, (int) target[1]);
        if (a == null) {
            return new Answer(null, 0x8104);
        }
        int num = (int) target[1];
        int size = a.data.length;
        if (num > 65535 || size > 65535) {
            return new Answer(null, 0x8000);
        }
        byte[] d = new byte[78];
        d = replaceAt(d, 0, bytes(0x30, 0x41));
        d = replaceAt(d, 11, cat(bytes(0x41), be16(num), be32(size)));
        d = replaceAt(d, 40, cat(be16(size), ascii("SNAP7EMU"), ascii("EMULATOR"), ascii("DB")));
        return new Answer(replaceAt(d, 66, bytes(1)), 0);
    }

    /** The reply data ({@code null}: an empty data section), or an error code. */
    private static Answer userDataAnswer(Clock now, int cpu, List<MemArea> m, int group, int sub, byte[] data) {
        byte[] raw = sectionData(data);
        boolean hasRaw = data.length > 0;
        switch (group) {
            case 3 -> {
                switch (sub) {
                    case 1 -> {
                        byte[] d = listAll(m);
                        return d != null ? new Answer(d, 0) : new Answer(null, 0x8000);
                    }
                    case 2 -> {
                        if (!hasRaw) {
                            return new Answer(null, 0x8000);
                        }
                        byte[] d = listOfType(m, raw);
                        return d != null ? new Answer(d, 0) : new Answer(null, 0x8000);
                    }
                    case 3 -> {
                        if (!hasRaw) {
                            return new Answer(null, 0x8000);
                        }
                        return blockInfo(m, raw);
                    }
                    default -> {
                        return new Answer(null, 0x8104);
                    }
                }
            }
            case 4 -> {
                if (!hasRaw) {
                    return new Answer(null, 0x8000);
                }
                int id = raw.length >= 4 ? val16(raw, 0) : 0;
                int index = raw.length >= 4 ? val16(raw, 2) : 0;
                byte[] d = szlData(cpu, id);
                if (d == null) {
                    return new Answer(null, 0x8104);
                }
                return new Answer(cat(be16(id), be16(index), d), 0);
            }
            case 7 -> {
                if (sub == 1) {
                    return new Answer(clockBytes(now), 0);
                }
                if (sub == 2) {
                    if (!hasRaw) {
                        return new Answer(null, 0x8000);
                    }
                    return new Answer(null, clockValid(raw) ? 0 : 0x8104);
                }
                return new Answer(null, 0x8104);
            }
            case 5 -> {
                return new Answer(null, 0);
            }
            default -> {
                return new Answer(null, 0x8104);
            }
        }
    }

    private static byte[] handleUserData(Clock now, int cpu, List<MemArea> m, Request r) {
        byte[] p = r.parameters;
        if (p.length < 8) {
            return userDataError(r.sequence, 0, 0, 0, 0x8104);
        }
        int group = p[5] & 0x0F;
        int sub = p[6] & 0xFF;
        int seq = p[7] & 0xFF;
        Answer a = userDataAnswer(now, cpu, m, group, sub, r.data);
        if (a.code != 0) {
            return userDataError(r.sequence, group, sub, seq, a.code);
        }
        return userDataReply(r.sequence, group, sub, seq, a.data);
    }

    // ----- PLC control, upload and download ---------------------------------------------------------------------

    private static boolean controlStarts(byte[] params) {
        return contains(params, "P_PROGRAM")
                || !(contains(params, "_MODU") || contains(params, "_GARB") || contains(params, "_DELE"));
    }

    private static byte[] digits5(long n) {
        return ascii(String.format("%05d", n));
    }

    private static final class UploadState {
        final int blockNum;
        int offset;

        UploadState(int blockNum) {
            this.blockNum = blockNum;
        }
    }

    private enum Phase { START_ACK, FRAGMENT, FINISH }

    private static final class DownloadState {
        final int blockNum;
        byte[] data = new byte[0];
        final int maxSize;
        /** The MC7 size the request declared. */
        final int mc7;
        Phase phase = Phase.START_ACK;
        int sequence;

        DownloadState(int blockNum, int maxSize, int mc7, int sequence) {
            this.blockNum = blockNum;
            this.maxSize = maxSize;
            this.mc7 = mc7;
            this.sequence = sequence;
        }
    }

    /** One client's state: its upload and download. */
    static final class Session {
        UploadState upload;
        DownloadState download;
    }

    /** What one job sees: the shared CPU state and memory, and the client's session. */
    static final class State {
        int cpu;
        final List<MemArea> mem;
        final Session session;
        final Hooks hooks;

        State(int cpu, List<MemArea> mem, Session session) {
            this(cpu, mem, session, NO_HOOKS);
        }

        State(int cpu, List<MemArea> mem, Session session, Hooks hooks) {
            this.cpu = cpu;
            this.mem = mem;
            this.session = session;
            this.hooks = hooks;
        }
    }

    private static byte[] startUpload(State s, int sequence, byte[] p) {
        if (!(p.length == 18 && p[0] == 0x1D && p[8] == 9 && p[9] == 0x5F && p[10] == 0x30 && p[17] == 0x41)) {
            return errorReply(sequence, 0x8104);
        }
        long num = asciiInt(slice(p, 12, 17));
        if (num < 0) {
            return errorReply(sequence, 0x8104);
        }
        if (p[11] != 0x41) {
            return errorReply(sequence, 0xD209);
        }
        MemArea a = lookup(s.mem, 0x84, (int) num);
        if (a == null) {
            return errorReply(sequence, 0xD209);
        }
        s.session.upload = new UploadState((int) num);
        return ackData(sequence, cat(bytes(0x1D, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0), digits5(36L + a.data.length + BLOCK_FOOTER_SIZE)), new byte[0]);
    }

    /**
     * The footer an uploaded block ends with: Snap7's {@code TS7BlockFooter} (src/core/s7_types.h in
     * davenardella/snap7).
     */
    private static final int BLOCK_FOOTER_SIZE = 56;

    /** The 36-byte header of a block with {@code size} bytes of MC7 code and the footer. */
    private static byte[] compactHeader(int blockNum, int size) {
        if (blockNum > 65535 || size > 65535) {
            return null;
        }
        return cat(bytes(0, 0, 1, 0, 5, 0x0A), be16(blockNum), be32(36 + size + BLOCK_FOOTER_SIZE), new byte[22], be16(size));
    }

    private static byte[] upload(State s, int sequence, byte[] p) {
        UploadState u = s.session.upload;
        if (u == null || !(p.length == 8 && p[0] == 0x1E && p[7] == 1)) {
            return errorReply(sequence, 0x8104);
        }
        MemArea a = lookup(s.mem, 0x84, u.blockNum);
        byte[] code = a != null ? a.data : new byte[0];
        byte[] block = cat(code, new byte[BLOCK_FOOTER_SIZE]);
        byte[] h = new byte[0];
        if (u.offset == 0) {
            h = compactHeader(u.blockNum, code.length);
            if (h == null) {
                return errorReply(sequence, 0x8000);
            }
        }
        byte[] chunk = take(drop(block, u.offset), 462 - h.length);
        u.offset += chunk.length;
        byte[] payload = cat(h, chunk);
        int more = u.offset >= block.length ? 0 : 1;
        return ackData(sequence, bytes(0x1E, more), cat(be16(payload.length), bytes(0, 0xFB), payload));
    }

    private static byte[] endUpload(State s, int sequence, byte[] p) {
        UploadState u = s.session.upload;
        if (u == null || !(p.length == 8 && p[0] == 0x1F && p[7] == 1)) {
            return errorReply(sequence, 0x8104);
        }
        MemArea a = lookup(s.mem, 0x84, u.blockNum);
        if (a == null) {
            return errorReply(sequence, 0x8000);
        }
        if (u.offset < a.data.length + BLOCK_FOOTER_SIZE) {
            return errorReply(sequence, 0x8104);
        }
        s.session.upload = null;
        return ackData(sequence, bytes(0x1F), new byte[0]);
    }

    private static boolean startsWith(byte[] p, int from, int... v) {
        for (int i = 0; i < v.length; i++) {
            if ((p[from + i] & 0xFF) != v[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] requestDownload(State s, int sequence, byte[] p, byte[] dataSec) {
        if (!(p.length == 32 && startsWith(p, 0, 0x1A, 0, 1, 0, 0, 0, 0, 0) && startsWith(p, 8, 0x09, 0x5F, 0x30)
                && startsWith(p, 17, 0x50, 0x0D, 0x31) && dataSec.length == 0)) {
            return errorReply(sequence, 0x8104);
        }
        long num = asciiInt(slice(p, 12, 17));
        long declared = asciiInt(slice(p, 20, 26));
        long mc7 = asciiInt(slice(p, 26, 32));
        if (num < 0 || declared < 0 || mc7 < 0 || p[11] != 0x41) {
            return errorReply(sequence, 0x8104);
        }
        MemArea a = lookup(s.mem, 0x84, (int) num);
        // Bytes that fit the DB are stored as they are; a larger download must be a block whose MC7 code fits.
        if (a == null || mc7 > declared
                || !(declared <= a.data.length || (mc7 <= a.data.length && declared >= mc7 + 36))) {
            return errorReply(sequence, 0x8104);
        }
        s.session.download = new DownloadState((int) num, (int) declared, (int) mc7, sequence);
        return ackData(sequence, bytes(0x1A), new byte[0]);
    }

    /**
     * Whether downloaded bytes are a DB block: a compact header (format 1, language DB) declaring {@code mc7} bytes of
     * MC7 code, which the bytes hold after the header.
     */
    private static boolean isBlock(byte[] data, int mc7) {
        return data.length >= 36L + mc7 && data[2] == 1 && data[4] == 5 && val16(data, 34) == mc7;
    }

    /** What a download stores at the start of its DB: a block's MC7 code, other bytes as they are. */
    private static byte[] downloadedBytes(DownloadState d) {
        return isBlock(d.data, d.mc7) ? slice(d.data, 36, 36 + d.mc7) : d.data;
    }

    private static byte[] serviceRequest(DownloadState d, int function) {
        d.sequence = (d.sequence + 1) % 65536;
        byte[] params = cat(bytes(function, 0, 0, 0, 0, 0, 0, 0, 0x09, 0x5F, 0x30, 0x41), digits5(d.blockNum), bytes(0x50));
        return cat(bytes(0x32, 0x01, 0, 0), be16(d.sequence), be16(params.length), be16(0), params);
    }

    private static byte[][] checkAck(DownloadState d, byte[] pdu) {
        if (pdu.length < 12 || pdu[0] != 0x32 || pdu[1] != 0x03 || val16(pdu, 4) != d.sequence || val16(pdu, 10) != 0) {
            return null;
        }
        int pl = val16(pdu, 6);
        int dl = val16(pdu, 8);
        if (pdu.length != 12 + pl + dl) {
            return null;
        }
        return new byte[][] {slice(pdu, 12, 12 + pl), slice(pdu, 12 + pl, pdu.length)};
    }

    private static byte[] downloadResponse(State s, byte[] pdu) {
        int sequence = pdu.length >= 6 ? val16(pdu, 4) : 0;
        DownloadState d = s.session.download;
        if (d == null) {
            return errorReply(sequence, 0x8104);
        }
        byte[][] ack = checkAck(d, pdu);
        if (ack == null) {
            s.session.download = null;
            return errorReply(sequence, 0x8104);
        }
        byte[] params = ack[0];
        byte[] data = ack[1];
        if (d.phase == Phase.FINISH) {
            MemArea a = lookup(s.mem, 0x84, d.blockNum);
            byte[] written = downloadedBytes(d);
            if (!Arrays.equals(params, bytes(0x1C)) || data.length != 0 || a == null || d.data.length != d.maxSize
                    || written.length > a.data.length) {
                s.session.download = null;
                return errorReply(sequence, 0x8104);
            }
            update(s.mem, 0x84, d.blockNum, b -> replaceAt(b, 0, written));
            s.session.download = null;
            return null;
        }
        if (d.phase == Phase.FRAGMENT) {
            if (params.length != 2 || params[0] != 0x1B || data.length < 4) {
                s.session.download = null;
                return errorReply(sequence, 0x8104);
            }
            int more = params[1] & 0xFF;
            byte[] payload = drop(data, 4);
            int size = d.data.length + payload.length;
            if (more > 1 || val16(data, 2) != 0xFB || val16(data, 0) != payload.length || payload.length > 462
                    || size > d.maxSize || (more == 0) != (size == d.maxSize) || (payload.length == 0 && more == 1)) {
                s.session.download = null;
                return errorReply(sequence, 0x8104);
            }
            d.data = cat(d.data, payload);
            int function = 0x1B;
            if (more == 0) {
                d.phase = Phase.FINISH;
                function = 0x1C;
            } else {
                d.phase = Phase.FRAGMENT;
            }
            return serviceRequest(d, function);
        }
        s.session.download = null;
        return errorReply(sequence, 0x8104);
    }

    private static byte[] handle(Clock now, State s, byte[] pdu) {
        if (pdu.length >= 2 && pdu[1] == 0x03) {
            return downloadResponse(s, pdu);
        }
        Request r = parseRequest(pdu);
        if (r == null) {
            return null;
        }
        if (s.session.download != null) {
            return errorReply(r.sequence, 0x8104);
        }
        if (r.pduType == 0x07) {
            return handleUserData(now, s.cpu, s.mem, r);
        }
        if (r.parameters.length == 0) {
            return null;
        }
        return switch (r.parameters[0] & 0xFF) {
            case 0xF0 -> handleSetup(r);
            case 0x04 -> handleRead(s.mem, s.hooks, r);
            case 0x05 -> handleWrite(s.mem, s.hooks, r);
            case 0x28 -> {
                if (controlStarts(r.parameters)) {
                    s.cpu = CPU_RUN;
                }
                yield ackData(r.sequence, bytes(0x28), new byte[0]);
            }
            case 0x29 -> {
                s.cpu = CPU_STOP;
                yield ackData(r.sequence, bytes(0x29), new byte[0]);
            }
            case 0x1D -> startUpload(s, r.sequence, r.parameters);
            case 0x1E -> upload(s, r.sequence, r.parameters);
            case 0x1F -> endUpload(s, r.sequence, r.parameters);
            case 0x1A -> requestDownload(s, r.sequence, r.parameters, r.data);
            case 0x1B, 0x1C -> errorReply(r.sequence, 0x8104);
            default -> errorReply(r.sequence, 0x8001);
        };
    }

    /**
     * Answers one PDU with the frames to send: the reply, and when a download has just been accepted, the server's
     * request for its first fragment.
     */
    static List<byte[]> serve(Clock now, State s, byte[] pdu) {
        List<byte[]> sent = new ArrayList<>();
        byte[] reply = handle(now, s, pdu);
        if (reply != null) {
            sent.add(reply);
        }
        DownloadState d = s.session.download;
        if (d != null && d.phase == Phase.START_ACK) {
            d.phase = Phase.FRAGMENT;
            sent.add(serviceRequest(d, 0x1B));
        }
        return sent;
    }

    /**
     * The result of {@link #serveAll}: the frames sent for each PDU, and the final CPU state.
     *
     * @param sent the frames for each PDU
     * @param cpu  the CPU state
     */
    public record Served(List<List<byte[]>> sent, int cpu) {
    }

    /** Answers a sequence of PDUs on one connection, updating {@code mem}. It is the pure model of the job handling. */
    public static Served serveAll(Clock now, int cpu, List<MemArea> mem, List<byte[]> pdus) {
        State s = new State(cpu, mem, new Session());
        List<List<byte[]>> out = new ArrayList<>();
        for (byte[] pdu : pdus) {
            out.add(serve(now, s, pdu));
        }
        return new Served(out, s.cpu);
    }

    // ----- ISO connection ---------------------------------------------------------------------------------------

    /** A source of bytes: the next {@code n}, or {@code null} at the end of the stream or on an error. */
    interface Source {
        byte[] next(int n);
    }

    /** The parsed COTP connection request. */
    static final class Iso {
        int dstRef;
        int tpduSize = 0x0A;
        byte[] calling;
        byte[] called;

        static Iso parseCr(byte[] payload) {
            if (payload.length < 7 || (payload[1] & 0xFF) != 0xE0) {
                return null;
            }
            Iso c = new Iso();
            c.dstRef = val16(payload, 4);
            int at = 7;
            while (payload.length - at >= 2) {
                int code = payload[at] & 0xFF;
                int n = payload[at + 1] & 0xFF;
                int rest = at + 2;
                if (payload.length - rest < n) {
                    break;
                }
                byte[] value = slice(payload, rest, rest + n);
                if (code == 0xC0) {
                    if (n == 1 && value[0] >= 7 && value[0] <= 13) {
                        c.tpduSize = value[0];
                    }
                } else if (code == 0xC1) {
                    c.calling = value;
                } else if (code == 0xC2) {
                    c.called = value;
                }
                at = rest + n;
            }
            return c;
        }

        private static byte[] tsapParam(int code, byte[] v) {
            return v == null ? new byte[0] : cat(bytes(code, v.length), v);
        }

        byte[] ccBytes() {
            byte[] params = cat(bytes(0xC0, 1, tpduSize), tsapParam(0xC1, calling), tsapParam(0xC2, called));
            if (6 + params.length > 255) {
                return null;
            }
            return tpkt(cat(bytes(6 + params.length, 0xD0), be16(dstRef), be16(1), bytes(0), params));
        }

        byte[] dcBytes() {
            return tpkt(cat(bytes(5, 0xC0), be16(dstRef), be16(1)));
        }

        /** One reassembled PDU; {@code dc} holds the bytes to send when the client disconnected. */
        record Received(byte[] pdu, byte[] dc) {
        }

        Received receivePdu(Source src) {
            ByteArrayOutputStream acc = new ByteArrayOutputStream();
            while (true) {
                byte[] payload = readTpkt(src, true);
                if (payload == null || payload.length < 3) {
                    return new Received(null, null);
                }
                int t = payload[1] & 0xFF;
                if (t == 0x80) {
                    return new Received(null, dcBytes());
                }
                if (t != 0xF0 || acc.size() + payload.length - 3 > MAX_REASSEMBLED) {
                    return new Received(null, null);
                }
                acc.write(payload, 3, payload.length - 3);
                if ((payload[2] & 0x80) != 0) {
                    return new Received(acc.toByteArray(), null);
                }
            }
        }
    }

    private static final int MAX_REASSEMBLED = 1 << 20;

    static byte[] tpkt(byte[] payload) {
        return cat(bytes(3, 0), be16(payload.length + 4), payload);
    }

    static byte[] sendFrame(byte[] pdu) {
        if (pdu.length + 7 > 65535) {
            return null;
        }
        return tpkt(cat(bytes(2, 0xF0, 0x80), pdu));
    }

    /** One TPKT frame: version 3, a length of at least 4 (above 4 with {@code strictLength}). */
    static byte[] readTpkt(Source src, boolean strictLength) {
        byte[] h = src.next(4);
        if (h == null || h[0] != 3) {
            return null;
        }
        int n = val16(h, 2);
        if (n < 4 || (strictLength && n == 4)) {
            return null;
        }
        return src.next(n - 4);
    }

    /**
     * The result of {@link #session}: what the server sends back, and the final CPU state.
     *
     * @param sent the bytes sent
     * @param cpu  the CPU state
     */
    public record Conversation(byte[] sent, int cpu) {
    }

    /**
     * Runs one whole client conversation on the bytes the client sends, updating {@code mem}. It is the pure model
     * of a connection that conformance tests compare with python-snap7's server.
     */
    public static Conversation session(Clock now, int cpu, List<MemArea> mem, byte[] stream) {
        int[] pos = {0};
        Source src = n -> {
            if (stream.length - pos[0] < n) {
                pos[0] = stream.length;
                return null;
            }
            byte[] out = slice(stream, pos[0], pos[0] + n);
            pos[0] += n;
            return out;
        };
        byte[] payload = readTpkt(src, false);
        Iso c = payload == null ? null : Iso.parseCr(payload);
        byte[] cc = c == null ? null : c.ccBytes();
        if (cc == null) {
            return new Conversation(new byte[0], cpu);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(cc);
        State s = new State(cpu, mem, new Session());
        while (true) {
            Iso.Received r = c.receivePdu(src);
            if (r.pdu() == null) {
                if (r.dc() != null) {
                    out.writeBytes(r.dc());
                }
                return new Conversation(out.toByteArray(), s.cpu);
            }
            for (byte[] f : serve(now, s, r.pdu())) {
                byte[] b = sendFrame(f);
                if (b == null) {
                    return new Conversation(out.toByteArray(), s.cpu);
                }
                out.writeBytes(b);
            }
        }
    }
}
