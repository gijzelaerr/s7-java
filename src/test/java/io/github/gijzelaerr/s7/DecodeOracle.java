package io.github.gijzelaerr.s7;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Decoder oracle for the s7-lean conformance corpus ({@code conformance/v1/decode.json}).
 *
 * <p>Reads one request per line from standard input and prints one verdict per line:
 * {@code accept FIELD...} or {@code reject}, following s7-lean's {@code DecodeMain.lean}. The
 * checks here are the Lean model's, which are stricter than python-snap7's in places (exact
 * section sizes, PDU reference checks); the library itself stays as lenient as python-snap7.
 */
public final class DecodeOracle {

    private DecodeOracle() {
    }

    /** Thrown by the strict decoders below; turns into {@code reject}. */
    private static final class Reject extends Exception {
        private static final long serialVersionUID = 1L;

        Reject() {
            super(null, null, false, false);
        }
    }

    public static void main(String[] args) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintStream out = new PrintStream(System.out, false, StandardCharsets.UTF_8);
        String line;
        while ((line = in.readLine()) != null) {
            out.println(answer(line));
            out.flush();
        }
    }

    /** The verdict for one request line. */
    public static String answer(String line) {
        List<String> parts = new ArrayList<>();
        for (String p : line.split(" ")) {
            if (!p.isEmpty()) {
                parts.add(p);
            }
        }
        try {
            return run(parts);
        } catch (Reject | RuntimeException e) {
            return "reject";
        }
    }

    // ------------------------------------------------------------------ helpers

    private static String verdict(List<String> fields) {
        StringBuilder sb = new StringBuilder("accept");
        for (String f : fields) {
            sb.append(' ').append(f);
        }
        return sb.toString();
    }

    private static String verdict(String... fields) {
        return verdict(Arrays.asList(fields));
    }

    private static byte[] hex(String text) throws Reject {
        String t = text.equals("-") ? "" : text;
        if (t.length() % 2 != 0) {
            throw new Reject();
        }
        byte[] out = new byte[t.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int h = Character.digit(t.charAt(2 * i), 16);
            int l = Character.digit(t.charAt(2 * i + 1), 16);
            if (h < 0 || l < 0 || t.charAt(2 * i) > 0x7f || t.charAt(2 * i + 1) > 0x7f) {
                throw new Reject();
            }
            out[i] = (byte) (h * 16 + l);
        }
        return out;
    }

    private static String toHex(byte[] data) {
        return Hex.encode(data);
    }

    /** Lean's {@code String.toNat?}: decimal digits, optionally separated by single underscores. */
    private static BigInteger nat(String text) throws Reject {
        if (text.isEmpty() || text.charAt(0) == '_' || text.charAt(text.length() - 1) == '_') {
            throw new Reject();
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (c == '_' && text.charAt(i - 1) != '_') {
                continue;
            } else {
                throw new Reject();
            }
        }
        return new BigInteger(digits.toString());
    }

    private static int u16(String text) throws Reject {
        return nat(text).mod(BigInteger.valueOf(65536)).intValue();
    }

    private static int u8(String text) throws Reject {
        return nat(text).mod(BigInteger.valueOf(256)).intValue();
    }

    /** A natural number that must fit an int to be useful; larger values are passed as {@link Long#MAX_VALUE}. */
    private static long bounded(String text) throws Reject {
        BigInteger n = nat(text);
        return n.bitLength() < 63 ? n.longValue() : Long.MAX_VALUE;
    }

    private static int b(byte[] d, int i) {
        return d[i] & 0xff;
    }

    private static int word(byte[] d, int i) {
        return (b(d, i) << 8) | b(d, i + 1);
    }

    private static byte[] cat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }

    private static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }

    private static boolean validBlockType(int code) {
        return code == 0x38 || (code >= 0x41 && code <= 0x46);
    }

    private static int blockType(String text) throws Reject {
        int code = u8(text);
        if (!validBlockType(code)) {
            throw new Reject();
        }
        return code;
    }

    private static byte[] decimal(long value, int digits) throws Reject {
        long limit = 1;
        for (int i = 0; i < digits; i++) {
            limit *= 10;
        }
        if (value >= limit) {
            throw new Reject();
        }
        byte[] out = new byte[digits];
        for (int i = digits - 1; i >= 0; i--) {
            out[i] = (byte) ('0' + value % 10);
            value /= 10;
        }
        return out;
    }

    // ------------------------------------------------------------------ encoders

    private static byte[] header(int type, int reference, byte[] parameters, byte[] data) throws Reject {
        if (parameters.length > 65535 || data.length > 65535) {
            throw new Reject();
        }
        return cat(bytes(0x32, type, 0, 0, reference >> 8, reference, parameters.length >> 8, parameters.length,
                data.length >> 8, data.length), parameters, data);
    }

    private static byte[] job(int reference, byte[] parameters) throws Reject {
        return header(0x01, reference, parameters, new byte[0]);
    }

    private static byte[] userData(int reference, int group, int sub, int sequence, boolean continuation,
            byte[] data) throws Reject {
        byte[] params = continuation
                ? bytes(0, 1, 0x12, 8, 0x12, 0x40 | group, sub, sequence, 0, 0, 0, 0)
                : bytes(0, 1, 0x12, 4, 0x11, 0x40 | group, sub, sequence);
        return header(0x07, reference, params, data);
    }

    private static byte[] ackData(int reference, byte[] parameters, byte[] data) throws Reject {
        if (parameters.length > 65535 || data.length > 65535) {
            throw new Reject();
        }
        return cat(bytes(0x32, 0x03, 0, 0, reference >> 8, reference, parameters.length >> 8, parameters.length,
                data.length >> 8, data.length, 0, 0), parameters, data);
    }

    private static final byte[] P_PROGRAM = "P_PROGRAM".getBytes(StandardCharsets.US_ASCII);

    private static String encode(List<String> p) throws Reject {
        if (p.isEmpty()) {
            throw new Reject();
        }
        String verb = p.get(0);
        int n = p.size();
        byte[] pdu;
        switch (verb) {
            case "readclock" -> {
                need(n, 2);
                pdu = userData(u16(p.get(1)), 7, 1, 0, false, bytes(0x0a, 0, 0, 0));
            }
            case "listblocks" -> {
                need(n, 2);
                pdu = userData(u16(p.get(1)), 3, 1, 0, false, bytes(0x0a, 0, 0, 0));
            }
            case "listblocksoftype" -> {
                need(n, 3);
                int r = u16(p.get(1));
                int t = blockType(p.get(2));
                pdu = userData(r, 3, 2, 0, false, bytes(0xff, 0x09, 0, 2, 0x30, t));
            }
            case "blockinfo" -> {
                need(n, 4);
                int r = u16(p.get(1));
                int t = blockType(p.get(2));
                byte[] number = decimal(bounded(p.get(3)), 5);
                pdu = userData(r, 3, 3, 0, false, cat(bytes(0xff, 0x09, 0, 8, 0x30, t), number, bytes(0x41)));
            }
            case "szl" -> {
                need(n, 4);
                int r = u16(p.get(1));
                int id = u16(p.get(2));
                int index = u16(p.get(3));
                pdu = userData(r, 4, 1, 0, false, bytes(0xff, 0x09, 0, 4, id >> 8, id, index >> 8, index));
            }
            case "szlnext" -> {
                need(n, 3);
                int r = u16(p.get(1));
                int seq = u8(p.get(2));
                pdu = userData(r, 4, 1, seq, true, bytes(0x0a, 0, 0, 0));
            }
            case "download" -> {
                need(n, 6);
                int r = u16(p.get(1));
                BigInteger tn = nat(p.get(2));
                long number = bounded(p.get(3));
                long load = bounded(p.get(4));
                long mc7 = bounded(p.get(5));
                int t = tn.mod(BigInteger.valueOf(256)).intValue();
                if (!validBlockType(t)) {
                    throw new Reject();
                }
                pdu = job(r, cat(bytes(0x1a, 0, 1, 0, 0, 0, 0, 0, 9, 0x5f, 0x30, t), decimal(number, 5),
                        bytes(0x50, 0x0d, 0x31), decimal(load, 6), decimal(mc7, 6)));
            }
            case "dlfrag" -> {
                need(n, 4);
                int r = u16(p.get(1));
                boolean last = nat(p.get(2)).signum() != 0;
                byte[] payload = hex(p.get(3));
                int size = payload.length & 0xffff;
                pdu = ackData(r, bytes(0x1b, last ? 0 : 1), cat(bytes(size >> 8, size, 0, 0xfb), payload));
            }
            case "dlended" -> {
                need(n, 2);
                pdu = ackData(u16(p.get(1)), bytes(0x1c), new byte[0]);
            }
            case "startupload" -> {
                need(n, 4);
                int r = u16(p.get(1));
                int t = blockType(p.get(2));
                byte[] number = decimal(bounded(p.get(3)), 5);
                pdu = job(r, cat(bytes(0x1d, 0, 0, 0, 0, 0, 0, 0, 9, 0x5f, 0x30, t), number, bytes(0x41)));
            }
            case "upload", "endupload" -> {
                need(n, 3);
                int r = u16(p.get(1));
                int id = u8(p.get(2));
                pdu = job(r, bytes(verb.equals("upload") ? 0x1e : 0x1f, 0, 0, 0, 0, 0, 0, id));
            }
            case "compress" -> {
                need(n, 2);
                pdu = job(u16(p.get(1)), cat(bytes(0x28, 0, 0, 0, 0, 0, 0, 0xfd, 0, 0, 5),
                        "_GARB".getBytes(StandardCharsets.US_ASCII)));
            }
            case "copyramrom" -> {
                need(n, 2);
                pdu = job(u16(p.get(1)), cat(bytes(0x28, 0, 0, 0, 0, 0, 0, 0xfd, 0, 2, 0x45, 0x50, 5),
                        "_MODU".getBytes(StandardCharsets.US_ASCII)));
            }
            case "plcstop" -> {
                need(n, 2);
                pdu = job(u16(p.get(1)), cat(bytes(0x29, 0, 0, 0, 0, 0, 9), P_PROGRAM));
            }
            case "plchot" -> {
                need(n, 2);
                pdu = job(u16(p.get(1)), cat(bytes(0x28, 0, 0, 0, 0, 0, 0, 0xfd, 0, 0, 9), P_PROGRAM));
            }
            case "plccold" -> {
                need(n, 2);
                pdu = job(u16(p.get(1)), cat(bytes(0x28, 0, 0, 0, 0, 0, 0, 0xfd, 0, 2, 0x43, 0x20, 9), P_PROGRAM));
            }
            case "insert" -> {
                need(n, 4);
                int r = u16(p.get(1));
                int t = blockType(p.get(2));
                byte[] number = decimal(bounded(p.get(3)), 5);
                pdu = job(r, cat(bytes(0x28, 0, 0, 0, 0, 0, 0, 0xfd, 0, 10, 1, 0, 0x30, t), number, bytes(0x50, 5),
                        "_INSE".getBytes(StandardCharsets.US_ASCII)));
            }
            case "dbread" -> {
                need(n, 5);
                int r = u16(p.get(1));
                int db = u16(p.get(2));
                long start = bounded(p.get(3));
                long count = bounded(p.get(4));
                if (count == 0 || count > 65535) {
                    throw new Reject();
                }
                if (start > 0xffffffL || start * 8 > 0xffffffL || (start + count - 1) * 8 > 0xffffffL) {
                    throw new Reject();
                }
                long wire = start * 8;
                pdu = job(r, bytes(0x04, 1, 0x12, 0x0a, 0x10, 0x02, (int) (count >> 8), (int) count, db >> 8, db,
                        0x84, (int) (wire >> 16), (int) (wire >> 8), (int) wire));
            }
            default -> throw new Reject();
        }
        return verdict(toHex(pdu));
    }

    private static void need(int actual, int expected) throws Reject {
        if (actual != expected) {
            throw new Reject();
        }
    }

    private static String routedConnectionRequest(List<String> p) throws Reject {
        long reference = nat(p.get(2)).mod(BigInteger.valueOf(65536)).longValue();
        int localTsap = nat(p.get(3)).mod(BigInteger.valueOf(65536)).intValue();
        BigInteger first = nat(p.get(4));
        BigInteger second = nat(p.get(5));
        byte[] address = hex(p.get(6));
        BigInteger tsap = nat(p.get(7));
        int exponent = u8(p.get(8));
        BigInteger limit = BigInteger.valueOf(65536);
        if (first.compareTo(limit) >= 0 || second.compareTo(limit) >= 0 || tsap.compareTo(limit) >= 0
                || address.length < 1 || address.length > 16) {
            throw new Reject();
        }
        int s1 = first.intValue();
        int s2 = second.intValue();
        int t = tsap.intValue();
        byte[] calling = new byte[28];
        calling[0] = 1;
        calling[3] = 2;
        calling[26] = (byte) (localTsap >> 8);
        calling[27] = (byte) localTsap;
        byte[] called = new byte[28];
        System.arraycopy(bytes(1, 6, address.length, 2, s1 >> 8, s1, 0, 0, s2 >> 8, s2), 0, called, 0, 10);
        System.arraycopy(address, 0, called, 10, address.length);
        called[26] = (byte) (t >> 8);
        called[27] = (byte) t;
        byte[] cr = cat(bytes(69, 0xe0, 0, 0, (int) (reference >> 8), (int) reference, 0, 0xc1, 28), calling,
                bytes(0xc2, 28), called, bytes(0xc0, 1, exponent));
        return verdict(toHex(cr));
    }

    private static String routedTsap(byte[] d) throws Reject {
        if (d.length != 28 || b(d, 0) != 1 || b(d, 1) != 6 || b(d, 3) != 2 || b(d, 6) != 0 || b(d, 7) != 0) {
            throw new Reject();
        }
        int n = b(d, 2);
        if (n < 1 || n > 16) {
            throw new Reject();
        }
        for (int i = 10 + n; i < 26; i++) {
            if (d[i] != 0) {
                throw new Reject();
            }
        }
        return verdict(Integer.toString(word(d, 4)), Integer.toString(word(d, 8)),
                toHex(Arrays.copyOfRange(d, 10, 10 + n)), Integer.toString(word(d, 26)));
    }

    // ------------------------------------------------------------------ strict decoders

    /** A decoded ACK or ACK_DATA response, as s7-lean's {@code S7.decodeResponse}. */
    private record Ack(int type, int reference, int errorClass, int errorCode, byte[] parameters, byte[] data) {
    }

    private static Ack decodeResponse(byte[] pdu) throws Reject {
        if (pdu.length < 12 || b(pdu, 0) != 0x32) {
            throw new Reject();
        }
        int type = b(pdu, 1);
        if (type != 0x02 && type != 0x03) {
            throw new Reject();
        }
        int paramLength = word(pdu, 6);
        int dataLength = word(pdu, 8);
        if (12 + paramLength + dataLength != pdu.length) {
            throw new Reject();
        }
        return new Ack(type, word(pdu, 4), b(pdu, 10), b(pdu, 11), Arrays.copyOfRange(pdu, 12, 12 + paramLength),
                Arrays.copyOfRange(pdu, 12 + paramLength, pdu.length));
    }

    private static void validateResponse(Ack r, int reference, int function, boolean anyType) throws Reject {
        if (r.reference != reference || r.errorClass != 0 || r.errorCode != 0) {
            throw new Reject();
        }
        if (!anyType && r.type != 0x03) {
            throw new Reject();
        }
        if (r.parameters.length < 1 || b(r.parameters, 0) != function) {
            throw new Reject();
        }
    }

    private static String read(int reference, long size, byte[] pdu) throws Reject {
        Ack r = decodeResponse(pdu);
        validateResponse(r, reference, 0x04, false);
        if (r.parameters.length != 2 || b(r.parameters, 1) != 1 || r.data.length < 4) {
            throw new Reject();
        }
        byte[] d = r.data;
        if (b(d, 0) != 0xff) {
            throw new Reject();
        }
        int transport = b(d, 1);
        if (transport != 0x04) {
            throw new Reject();
        }
        int length = word(d, 2);
        if (length % 8 != 0) {
            throw new Reject();
        }
        int payloadSize = length / 8;
        if (payloadSize != size || d.length != 4 + payloadSize) {
            throw new Reject();
        }
        return verdict(toHex(Arrays.copyOfRange(d, 4, d.length)));
    }

    private static String userDataResponse(int reference, int group, int sub, byte[] pdu) throws Reject {
        if (pdu.length < 10 || b(pdu, 0) != 0x32 || b(pdu, 1) != 0x07 || word(pdu, 4) != reference) {
            throw new Reject();
        }
        int paramLength = word(pdu, 6);
        int dataLength = word(pdu, 8);
        if (pdu.length != 10 + paramLength + dataLength || paramLength != 12) {
            throw new Reject();
        }
        byte[] p = Arrays.copyOfRange(pdu, 10, 22);
        byte[] d = Arrays.copyOfRange(pdu, 22, pdu.length);
        if (b(p, 0) != 0 || b(p, 1) != 1 || b(p, 2) != 0x12 || b(p, 3) != 8 || b(p, 4) != 0x12) {
            throw new Reject();
        }
        int typeGroup = b(p, 5);
        if ((typeGroup & 0xf0) != 0x80 || (typeGroup & 0x0f) != group || b(p, 6) != sub) {
            throw new Reject();
        }
        int sequence = b(p, 7);
        int lastDataUnit = b(p, 9);
        if (lastDataUnit != 0 && lastDataUnit != 1) {
            throw new Reject();
        }
        if (word(p, 10) != 0 || d.length < 4) {
            throw new Reject();
        }
        int returnCode = b(d, 0);
        int transport = b(d, 1);
        int payloadLength = word(d, 2);
        boolean nullAck = returnCode == 0x0a
                && ((group == 7 && sub == 2) || (group == 5 && (sub == 1 || sub == 2)));
        if (returnCode != 0xff && !nullAck) {
            throw new Reject();
        }
        if (nullAck) {
            if (transport != 0 || payloadLength != 0 || lastDataUnit != 0) {
                throw new Reject();
            }
        } else if (transport != 0x09) {
            throw new Reject();
        }
        if (d.length != 4 + payloadLength) {
            throw new Reject();
        }
        return verdict(Integer.toString(sequence), lastDataUnit != 0 ? "1" : "0",
                toHex(Arrays.copyOfRange(d, 4, d.length)));
    }

    private static String upload(int reference, byte[] pdu) throws Reject {
        Ack r = decodeResponse(pdu);
        validateResponse(r, reference, 0x1e, false);
        if (r.parameters.length != 2) {
            throw new Reject();
        }
        int flag = b(r.parameters, 1);
        if (flag != 0 && flag != 1) {
            throw new Reject();
        }
        byte[] d = r.data;
        if (d.length < 4 || word(d, 2) != 0x00fb || word(d, 0) + 4 != d.length) {
            throw new Reject();
        }
        return verdict(flag == 0 ? "1" : "0", toHex(Arrays.copyOfRange(d, 4, d.length)));
    }

    private static String startUpload(int reference, byte[] pdu) throws Reject {
        Ack r = decodeResponse(pdu);
        validateResponse(r, reference, 0x1d, false);
        int size = r.parameters.length;
        if ((size != 8 && size != 16) || r.data.length != 0) {
            throw new Reject();
        }
        String loadSize = "-";
        if (size == 16) {
            long value = 0;
            for (int i = 11; i < 16; i++) {
                int c = b(r.parameters, i);
                if (c < 0x30 || c > 0x39) {
                    throw new Reject();
                }
                value = value * 10 + (c - 0x30);
            }
            loadSize = Long.toString(value);
        }
        return verdict(Integer.toString(b(r.parameters, 7)), loadSize);
    }

    private static String endUpload(int reference, byte[] pdu) throws Reject {
        Ack r = decodeResponse(pdu);
        validateResponse(r, reference, 0x1f, false);
        if (r.parameters.length != 1 || r.data.length != 0) {
            throw new Reject();
        }
        return verdict();
    }

    private static String plcControl(int reference, int function, byte[] pdu) throws Reject {
        Ack r = decodeResponse(pdu);
        validateResponse(r, reference, function, true);
        if ((r.parameters.length != 1 && r.parameters.length != 2) || r.data.length != 0) {
            throw new Reject();
        }
        return verdict();
    }

    private static String downloadRequest(int function, String typeText, String numberText, byte[] pdu)
            throws Reject {
        int t = blockType(typeText);
        long number = bounded(numberText);
        if (pdu.length < 10 || b(pdu, 0) != 0x32 || b(pdu, 1) != 0x01) {
            throw new Reject();
        }
        int paramLength = word(pdu, 6);
        int dataLength = word(pdu, 8);
        if (10 + paramLength + dataLength != pdu.length) {
            throw new Reject();
        }
        if (number > 99999) {
            throw new Reject();
        }
        byte[] expected = cat(bytes(function, 0, 0, 0, 0, 0, 0, 0, 9, 0x5f, 0x30, t), decimal(number, 5), bytes(0x50));
        if (!Arrays.equals(Arrays.copyOfRange(pdu, 10, 10 + paramLength), expected) || dataLength != 0) {
            throw new Reject();
        }
        return verdict();
    }

    private static String blockCounts(byte[] d) throws Reject {
        if (d.length != 28) {
            throw new Reject();
        }
        int[] counts = new int[7];
        boolean[] seen = new boolean[7];
        for (int i = 0; i < 7; i++) {
            if (b(d, 4 * i) != 0x30) {
                throw new Reject();
            }
            int slot = switch (b(d, 4 * i + 1)) {
                case 0x38 -> 0;
                case 0x45 -> 1;
                case 0x43 -> 2;
                case 0x46 -> 3;
                case 0x44 -> 4;
                case 0x41 -> 5;
                case 0x42 -> 6;
                default -> throw new Reject();
            };
            if (seen[slot]) {
                throw new Reject();
            }
            seen[slot] = true;
            counts[slot] = word(d, 4 * i + 2);
        }
        List<String> fields = new ArrayList<>();
        for (int c : counts) {
            fields.add(Integer.toString(c));
        }
        return verdict(fields);
    }

    private static String blockList(byte[] d) throws Reject {
        if (d.length % 4 != 0) {
            throw new Reject();
        }
        List<String> fields = new ArrayList<>();
        for (int i = 0; i < d.length; i += 4) {
            fields.add(Integer.toString(word(d, i)));
        }
        return verdict(fields);
    }

    private static String blockInfo(byte[] d) throws Reject {
        if (d.length != 78) {
            throw new Reject();
        }
        long load = ((long) word(d, 14) << 16) | word(d, 16);
        return verdict(Integer.toString(word(d, 12)), Integer.toString(word(d, 40)), Long.toString(load),
                Integer.toString(word(d, 38)), Integer.toString(word(d, 34)), Integer.toString(word(d, 68)),
                Integer.toString(b(d, 66)), Integer.toString(b(d, 9)), Integer.toString(b(d, 10)));
    }

    private static int bcd(int value) throws Reject {
        int high = value >> 4;
        int low = value & 0x0f;
        if (high > 9 || low > 9) {
            throw new Reject();
        }
        return high * 10 + low;
    }

    private static String clock(byte[] d) throws Reject {
        if (d.length != 10) {
            throw new Reject();
        }
        int last = b(d, 9);
        if (last >> 4 > 9) {
            throw new Reject();
        }
        int yearLow = bcd(b(d, 2));
        int year = yearLow < 90 ? 2000 + yearLow : 1900 + yearLow;
        int month = bcd(b(d, 3));
        int day = bcd(b(d, 4));
        int hour = bcd(b(d, 5));
        int minute = bcd(b(d, 6));
        int second = bcd(b(d, 7));
        int millisecond = bcd(b(d, 8)) * 10 + (last >> 4);
        int weekday = last & 0x0f;
        if (year < 1990 || year > 2089 || month < 1 || month > 12) {
            throw new Reject();
        }
        boolean leap = year % 400 == 0 || (year % 4 == 0 && year % 100 != 0);
        int days = switch (month) {
            case 2 -> leap ? 29 : 28;
            case 4, 6, 9, 11 -> 30;
            default -> 31;
        };
        if (day < 1 || day > days || hour > 23 || minute > 59 || second > 59 || millisecond > 999
                || weekday < 1 || weekday > 7) {
            throw new Reject();
        }
        return verdict(Integer.toString(year), Integer.toString(month), Integer.toString(day), Integer.toString(hour),
                Integer.toString(minute), Integer.toString(second), Integer.toString(millisecond),
                Integer.toString(weekday));
    }

    // ------------------------------------------------------------------ SZL records (python-snap7's typed getters)

    private static byte[] slice(byte[] d, int a, int end) {
        int from = Math.min(a, d.length);
        int to = Math.max(from, Math.min(end, d.length));
        return Arrays.copyOfRange(d, from, to);
    }

    private static byte[] rstrip(byte[] d, boolean spaces) {
        int end = d.length;
        while (end > 0 && (d[end - 1] == 0 || (spaces && d[end - 1] == 0x20))) {
            end--;
        }
        return Arrays.copyOf(d, end);
    }

    private static byte[] visible(byte[] d) {
        int end = 0;
        while (end < d.length && d[end] != 0) {
            end++;
        }
        return Arrays.copyOf(d, end);
    }

    private static int getD(byte[] d, int i) {
        return i >= 0 && i < d.length ? d[i] & 0xff : 0;
    }

    private static long u16At(byte[] d, int o) {
        return getD(d, o) * 256L + getD(d, o + 1);
    }

    private static long u32At(byte[] d, int o) {
        return u16At(d, o) * 65536L + u16At(d, o + 2);
    }

    private static String bytesHex(byte[] d) {
        return d.length == 0 ? "-" : toHex(d);
    }

    private static byte[] textField(byte[] d, int a, int end) {
        return end <= d.length ? visible(rstrip(slice(d, a, end), false)) : new byte[0];
    }

    private static final class Scan {
        byte[] code = new byte[0];
        int v1;
        int v2;
        int v3;
        boolean has7;
        boolean found;

        void version(int a, int b2, int c) {
            v1 = a;
            v2 = b2;
            v3 = c;
        }
    }

    private static Scan orderCode(byte[] d) {
        Scan empty = new Scan();
        if (d.length < 4) {
            return empty;
        }
        int len = (int) u16At(d, 0);
        int ndr = (int) u16At(d, 2);
        if (len < 22 || ndr < 1 || 4L + (long) len * ndr > d.length) {
            return empty;
        }
        Scan s = new Scan();
        for (int i = 0; i < ndr; i++) {
            byte[] r = slice(d, 4 + i * len, 4 + i * len + len);
            long id = u16At(r, 0);
            if (id == 1) {
                s.found = true;
                s.code = rstrip(slice(r, 2, 22), true);
                if (len >= 26 && !s.has7 && (getD(r, 23) != 0 || getD(r, 24) != 0)) {
                    s.version(getD(r, 23), getD(r, 24), getD(r, 25));
                }
            } else if (id == 2 && len >= 26 && s.v1 == 0 && !s.has7) {
                s.version(getD(r, 23), getD(r, 24), getD(r, 25));
                s.found = true;
            } else if (id == 7 && len >= 28) {
                s.version(getD(r, len - 3), getD(r, len - 2), getD(r, len - 1));
                s.found = true;
                s.has7 = true;
            } else if (id == 0x81) {
                s.found = true;
            }
        }
        if (s.found) {
            return s;
        }
        byte[] p = slice(d, 4, d.length);
        byte[] prefix = "6ES7".getBytes(StandardCharsets.US_ASCII);
        int m = -1;
        for (int i = 0; i + prefix.length <= p.length; i++) {
            if (Arrays.equals(Arrays.copyOfRange(p, i, i + prefix.length), prefix)) {
                m = i;
                break;
            }
        }
        Scan f = new Scan();
        if (m < 0) {
            return f;
        }
        f.code = m + 20 <= p.length ? rstrip(slice(p, m, m + 20), true) : new byte[0];
        if (m + 24 <= p.length) {
            f.version(getD(p, m + 21), getD(p, m + 22), getD(p, m + 23));
        }
        return f;
    }

    private static String szlRecord(byte[] d) {
        String cpu = String.join(":", bytesHex(textField(d, 176, 208)), bytesHex(textField(d, 142, 166)),
                bytesHex(textField(d, 6, 30)), bytesHex(textField(d, 108, 134)), bytesHex(textField(d, 40, 64)));
        String state;
        if (d.length < 8) {
            state = "raise";
        } else {
            int mode = getD(d, 7);
            state = mode == 0 ? "unknown" : (mode % 16 == 8 ? "run" : "stop");
        }
        String cp = (d.length >= 8 ? u16At(d, 6) : 0) + ":" + (d.length >= 10 ? u16At(d, 8) : 0) + ":"
                + (d.length >= 14 ? u32At(d, 10) : 0) + ":" + (d.length >= 18 ? u32At(d, 14) : 0);
        Scan o = orderCode(d);
        String order = bytesHex(visible(o.code)) + ":" + o.v1 + ":" + o.v2 + ":" + o.v3;
        String protection = (d.length >= 8 ? u16At(d, 6) : 0) + ":" + (d.length >= 10 ? u16At(d, 8) : 0) + ":"
                + (d.length >= 12 ? u16At(d, 10) : 0) + ":" + (d.length >= 14 ? u16At(d, 12) : 0) + ":"
                + (d.length >= 16 ? u16At(d, 14) : 0);
        return verdict(cpu, state, cp, order, protection);
    }

    private static String diagnosticBuffer(byte[] d) throws Reject {
        if (d.length < 4) {
            throw new Reject();
        }
        int recordLength = word(d, 0);
        int count = word(d, 2);
        if (d.length - 4 != (long) recordLength * count || recordLength != 20) {
            throw new Reject();
        }
        List<String> fields = new ArrayList<>();
        for (int o = 4; o < d.length; o += 20) {
            fields.add(word(d, o) + ":" + toHex(Arrays.copyOfRange(d, o + 2, o + 12)) + ":"
                    + toHex(Arrays.copyOfRange(d, o + 12, o + 20)));
        }
        return verdict(fields);
    }

    // ------------------------------------------------------------------ dispatch

    private static String run(List<String> p) throws Reject {
        if (p.isEmpty()) {
            throw new Reject();
        }
        int n = p.size();
        String kind = p.get(0);
        switch (kind) {
            case "enc" -> {
                if (n == 9 && p.get(1).equals("routedcr")) {
                    return routedConnectionRequest(p);
                }
                return encode(p.subList(1, n));
            }
            case "userdata" -> {
                need(n, 5);
                int r = u16(p.get(1));
                int g = u8(p.get(2));
                int s = u8(p.get(3));
                return userDataResponse(r, g, s, hex(p.get(4)));
            }
            case "dlreq" -> {
                need(n, 5);
                int f = u8(p.get(1));
                nat(p.get(2));
                nat(p.get(3));
                return downloadRequest(f, p.get(2), p.get(3), hex(p.get(4)));
            }
            case "startupresp" -> {
                need(n, 3);
                return startUpload(u16(p.get(1)), hex(p.get(2)));
            }
            case "endupresp" -> {
                need(n, 3);
                return endUpload(u16(p.get(1)), hex(p.get(2)));
            }
            case "ctrlresp" -> {
                need(n, 4);
                int r = u16(p.get(1));
                int f = u8(p.get(2));
                return plcControl(r, f, hex(p.get(3)));
            }
            case "upload" -> {
                need(n, 3);
                return upload(u16(p.get(1)), hex(p.get(2)));
            }
            case "read" -> {
                need(n, 4);
                int r = u16(p.get(1));
                long size = bounded(p.get(2));
                return read(r, size, hex(p.get(3)));
            }
            case "blockcounts" -> {
                need(n, 2);
                return blockCounts(hex(p.get(1)));
            }
            case "blocklist" -> {
                need(n, 2);
                return blockList(hex(p.get(1)));
            }
            case "blockinfo" -> {
                need(n, 2);
                return blockInfo(hex(p.get(1)));
            }
            case "clock" -> {
                need(n, 2);
                return clock(hex(p.get(1)));
            }
            case "szlrecord" -> {
                need(n, 2);
                return szlRecord(hex(p.get(1)));
            }
            case "logo", "logowrite", "partner", "partnerack", "usend", "bsendrecv", "ppiframe", "ppiread", "ppiencode",
                    "ppiexchange", "ppireq", "dcpidentify", "dcpresponse", "serverjob", "serversession" -> {
                try {
                    return PeerKinds.answer(p);
                } catch (OracleModels.Refused | RuntimeException e) {
                    throw new Reject();
                }
            }
            case "value", "tagvalue", "tagencode", "tag", "noderender", "dbspec", "optimize" -> {
                try {
                    return modelKind(p);
                } catch (OracleModels.Refused e) {
                    throw new Reject();
                }
            }
            case "diagbuf" -> {
                need(n, 2);
                return diagnosticBuffer(hex(p.get(1)));
            }
            case "routedtsap" -> {
                need(n, 2);
                return routedTsap(hex(p.get(1)));
            }
            default -> throw new Reject();
        }
    }

    private static String text(String s) {
        return Hex.encode(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String modelKind(List<String> p) throws OracleModels.Refused {
        int n = p.size();
        switch (p.get(0)) {
            case "value" -> {
                if (n != 3) {
                    throw new OracleModels.Refused();
                }
                return verdict(OracleModels.value(p.get(1), OracleModels.hexOrRefuse(p.get(2))));
            }
            case "tagvalue" -> {
                if (n != 5) {
                    throw new OracleModels.Refused();
                }
                List<String> out = new ArrayList<>();
                for (OracleModels.Scalar s : OracleModels.decodeTag(p.get(1), OracleModels.toNat(p.get(2)),
                        OracleModels.toNat(p.get(3)), OracleModels.hexOrRefuse(p.get(4)))) {
                    out.add(OracleModels.text(s));
                }
                return verdict(out);
            }
            case "tagencode" -> {
                if (n != 6) {
                    throw new OracleModels.Refused();
                }
                BigInteger count = OracleModels.toNat(p.get(2));
                BigInteger bit = OracleModels.toNat(p.get(3));
                byte[] current = OracleModels.hexOrRefuse(p.get(4));
                List<OracleModels.Scalar> values = new ArrayList<>();
                for (String v : p.get(5).split(",", -1)) {
                    values.add(OracleModels.parseScalar(p.get(1), v));
                }
                return verdict(Hex.encode(OracleModels.encodeTag(p.get(1), count, bit, current, values)));
            }
            case "tag", "noderender" -> {
                if (n != 3) {
                    throw new OracleModels.Refused();
                }
                String address = OracleModels.utf8(OracleModels.hexOrRefuse(p.get(2)));
                Object[] r = OracleModels.parseTag(address, p.get(1).equals("1"));
                OracleModels.LTag t = (OracleModels.LTag) r[1];
                if (p.get(0).equals("noderender")) {
                    String rendered = OracleModels.renderNodeS7(t);
                    if (rendered == null) {
                        throw new OracleModels.Refused();
                    }
                    return verdict(text(rendered));
                }
                return verdict((String) r[0], t.area(), t.db().toString(), t.offset().toString(), t.bit().toString(),
                        text(t.datatype()), t.count().toString(), text(OracleModels.renderPlc4x(t)));
            }
            case "dbspec" -> {
                if (n != 2) {
                    throw new OracleModels.Refused();
                }
                String spec = OracleModels.utf8(OracleModels.hexOrRefuse(p.get(1)));
                List<String> out = new ArrayList<>();
                for (OracleModels.Entry e : OracleModels.parseSpecification(spec)) {
                    out.add(dash(e.name()) + ":" + dash(e.index()) + ":" + dash(e.type()) + ":" + OracleModels.rowOffset(e));
                }
                return verdict(out);
            }
            default -> {
                if (n != 6) {
                    throw new OracleModels.Refused();
                }
                long g = clamp(OracleModels.toNat(p.get(1)));
                long m = clamp(OracleModels.toNat(p.get(2)));
                long pdu = clamp(OracleModels.toNat(p.get(3)));
                long k = clamp(OracleModels.toNat(p.get(4)));
                List<OracleModels.Item> items = new ArrayList<>();
                if (!p.get(5).equals("-")) {
                    String[] specs = p.get(5).split(",", -1);
                    for (int i = 0; i < specs.length; i++) {
                        String[] f = specs[i].split("\\.", -1);
                        if (f.length != 5) {
                            throw new OracleModels.Refused();
                        }
                        items.add(new OracleModels.Item(clamp(OracleModels.toNat(f[0])), clamp(OracleModels.toNat(f[1])),
                                clamp(OracleModels.toNat(f[2])), clamp(OracleModels.toNat(f[3])),
                                clamp(OracleModels.toNat(f[4])), i));
                    }
                }
                List<String> out = new ArrayList<>();
                for (List<OracleModels.Block> packet : OracleModels.plan(g, m, pdu, k, items)) {
                    List<String> blocks = new ArrayList<>();
                    for (OracleModels.Block b : packet) {
                        List<String> idx = new ArrayList<>();
                        for (OracleModels.Item it : b.items()) {
                            idx.add(Integer.toString(it.index()));
                        }
                        blocks.add(b.area() + "." + b.db() + "." + b.start() + "." + b.length() + "." + String.join("+", idx));
                    }
                    out.add(String.join("/", blocks));
                }
                return verdict(out);
            }
        }
    }

    private static String dash(String s) {
        return s.isEmpty() ? "-" : text(s);
    }

    private static long clamp(BigInteger n) {
        return n.bitLength() < 50 ? n.longValue() : 1L << 50;
    }
}
