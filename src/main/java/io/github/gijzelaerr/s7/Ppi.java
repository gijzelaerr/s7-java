package io.github.gijzelaerr.s7;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * PPI, the S7-200 serial bus. python-snap7's {@code snap7.ppi} frames S7 PDUs in the PROFIBUS FDL telegrams SD1,
 * SD2, SD3 and the short acknowledgement SC; this follows it and s7-lean's Ppi and PpiExchange models. The serial
 * port is the caller's: an input stream whose reads return -1 or throw a timeout once no byte arrives within the
 * port's read timeout, and an output stream (8E1, 9600 baud by default).
 */
public final class Ppi {

    /** SC, the short acknowledgement. */
    public static final int SC = 0xE5;
    /** SD1, a frame without payload. */
    public static final int SD1 = 0x10;
    /** SD2, a frame with a variable payload. */
    public static final int SD2 = 0x68;
    /** SD3, a frame with exactly eight payload bytes. */
    public static final int SD3 = 0xA2;

    private Ppi() {
    }

    /**
     * A decoded PPI frame.
     *
     * @param type        SC, SD1, SD2 or SD3
     * @param destination the destination station
     * @param source      the source station
     * @param control     the control byte
     * @param payload     the payload (empty for SC and SD1)
     */
    public record Frame(int type, int destination, int source, int control, byte[] payload) {
    }

    private static int checksum(byte[] body) {
        int s = 0;
        for (byte b : body) {
            s += b & 0xFF;
        }
        return s & 0xFF;
    }

    private static void stations(int destination, int source) {
        if (destination < 0 || destination > 126 || source < 0 || source > 126) {
            throw new IllegalArgumentException("PPI station address must be between 0 and 126");
        }
    }

    private static void control(int control) {
        if (control < 0 || control > 255) {
            throw new IllegalArgumentException("bytes must be in range(0, 256)");
        }
    }

    private static byte[] frame(int start, byte[] lengthPrefix, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(start);
        out.writeBytes(lengthPrefix);
        out.writeBytes(body);
        out.write(checksum(body));
        out.write(0x16);
        return out.toByteArray();
    }

    private static byte[] body(int destination, int source, int control, byte[] payload) {
        byte[] body = new byte[3 + payload.length];
        body[0] = (byte) destination;
        body[1] = (byte) source;
        body[2] = (byte) control;
        System.arraycopy(payload, 0, body, 3, payload.length);
        return body;
    }

    /** Writes an SD1 frame (python-snap7's {@code encode_sd1}). */
    public static byte[] encodeSd1(int destination, int source, int control) {
        stations(destination, source);
        control(control);
        return frame(SD1, new byte[0], body(destination, source, control, new byte[0]));
    }

    /** Writes an SD2 frame with a payload of at most 246 bytes (python-snap7's {@code encode_sd2}). */
    public static byte[] encodeSd2(int destination, int source, int control, byte[] payload) {
        stations(destination, source);
        control(control);
        if (payload.length + 3 > 249) {
            throw new IllegalArgumentException("SD2 body exceeds the 249-byte limit");
        }
        byte le = (byte) (payload.length + 3);
        return frame(SD2, new byte[] {le, le, (byte) SD2}, body(destination, source, control, payload));
    }

    /** Writes an SD3 frame with exactly 8 payload bytes (python-snap7's {@code encode_sd3}). */
    public static byte[] encodeSd3(int destination, int source, int control, byte[] payload) {
        stations(destination, source);
        if (payload.length != 8) {
            throw new IllegalArgumentException("SD3 payload must contain exactly 8 bytes");
        }
        control(control);
        return frame(SD3, new byte[0], body(destination, source, control, payload));
    }

    private static Frame finish(int type, byte[] b, int bodyFrom, int bodyTo) {
        byte[] body = Arrays.copyOfRange(b, bodyFrom, bodyTo);
        if ((b[bodyTo + 1] & 0xFF) != 0x16) {
            throw new S7ProtocolException("Invalid PPI end delimiter");
        }
        if ((b[bodyTo] & 0xFF) != checksum(body)) {
            throw new S7ProtocolException("Invalid PPI frame checksum");
        }
        if (body.length < 3) {
            throw new S7ProtocolException("PPI frame body is too short");
        }
        byte[] payload = type == SD1 ? new byte[0] : Arrays.copyOfRange(body, 3, body.length);
        return new Frame(type, body[0] & 0xFF, body[1] & 0xFF, body[2] & 0xFF, payload);
    }

    /**
     * Reads exactly one frame, as python-snap7's {@code decode_frame}: delimiters, lengths and the checksum are
     * checked, station addresses are not.
     */
    public static Frame decodeFrame(byte[] b) {
        if (b.length == 0) {
            throw new S7ProtocolException("Empty PPI frame");
        }
        int t = b[0] & 0xFF;
        switch (t) {
            case SC -> {
                if (b.length != 1) {
                    throw new S7ProtocolException("SC acknowledgement must be exactly one byte");
                }
                return new Frame(SC, 0, 0, 0, new byte[0]);
            }
            case SD1, SD3 -> {
                int want = t == SD3 ? 11 : 3;
                if (b.length - 1 < 2 || b.length - 3 != want) {
                    throw new S7ProtocolException("SD1 frame must be 6 bytes and SD3 frame 14 bytes");
                }
                return finish(t, b, 1, b.length - 2);
            }
            case SD2 -> {
                if (b.length - 1 < 3) {
                    throw new S7ProtocolException("SD2 frame is too short");
                }
                if (b[1] != b[2] || (b[3] & 0xFF) != SD2) {
                    throw new S7ProtocolException("Invalid SD2 repeated length or delimiter");
                }
                if (b.length - 4 < 2 || b.length - 6 != (b[1] & 0xFF)) {
                    throw new S7ProtocolException("SD2 length mismatch");
                }
                return finish(SD2, b, 4, b.length - 2);
            }
            default -> throw new S7ProtocolException("Unknown PPI start delimiter");
        }
    }

    /** A read that ran out of bytes. */
    static final class OutOfBytes extends S7ConnectionException {
        private static final long serialVersionUID = 1L;

        OutOfBytes() {
            super("timeout while reading PPI frame");
        }
    }

    private static byte[] readExact(InputStream in, int n) {
        byte[] buf = new byte[n];
        int got = 0;
        while (got < n) {
            int k;
            try {
                k = in.read(buf, got, n - got);
            } catch (java.io.InterruptedIOException e) {
                throw new OutOfBytes();
            } catch (IOException e) {
                throw new S7ConnectionException("PPI serial read: " + e.getMessage(), e);
            }
            if (k <= 0) {
                throw new OutOfBytes();
            }
            got += k;
        }
        return buf;
    }

    /**
     * Reads one frame from a serial port, as {@code PPITransport._read_frame}: a timeout (the port ran out of
     * bytes) is an {@link S7ConnectionException}, anything else an {@link S7ProtocolException}.
     */
    public static Frame readFrame(InputStream in) {
        byte[] start = readExact(in, 1);
        int t = start[0] & 0xFF;
        byte[] more;
        switch (t) {
            case SC -> {
                return new Frame(SC, 0, 0, 0, new byte[0]);
            }
            case SD1 -> more = readExact(in, 5);
            case SD3 -> more = readExact(in, 13);
            case SD2 -> {
                byte[] prefix = readExact(in, 3);
                if (prefix[0] != prefix[1] || (prefix[2] & 0xFF) != SD2) {
                    throw new S7ProtocolException("Invalid SD2 repeated length or delimiter");
                }
                byte[] rest = readExact(in, (prefix[0] & 0xFF) + 2);
                more = new byte[3 + rest.length];
                System.arraycopy(prefix, 0, more, 0, 3);
                System.arraycopy(rest, 0, more, 3, rest.length);
            }
            default -> throw new S7ProtocolException(String.format("Unknown PPI start delimiter: 0x%02x", t));
        }
        byte[] all = new byte[1 + more.length];
        all[0] = start[0];
        System.arraycopy(more, 0, all, 1, more.length);
        return decodeFrame(all);
    }

    /** Exchanges S7 PDUs with one S7-200 station over a serial port, as python-snap7's {@code PPITransport}. */
    public static final class Transport {
        private final InputStream in;
        private final OutputStream out;
        private final int station;
        private final int localStation;
        private final int retries;

        /** A transport with python-snap7's defaults: station 2, master 0, three retries. */
        public Transport(InputStream in, OutputStream out) {
            this(in, out, 2, 0, 3);
        }

        /**
         * @param in           the serial port's input
         * @param out          the serial port's output
         * @param station      the S7-200's address
         * @param localStation this master's address
         * @param retries      how often a request is sent before giving up (at least 1)
         */
        public Transport(InputStream in, OutputStream out, int station, int localStation, int retries) {
            this.in = in;
            this.out = out;
            this.station = station;
            this.localStation = localStation;
            this.retries = retries;
        }

        private void write(byte[] frame) {
            try {
                out.write(frame);
                out.flush();
            } catch (IOException e) {
                throw new S7ConnectionException("PPI serial write: " + e.getMessage(), e);
            }
        }

        /**
         * Sends one S7 PDU to the station and returns its reply: the request in an SD2 frame (sent again after a
         * read error, up to the retries), the station's E5 acknowledgement, then SD1 polls until the station
         * answers with an SD2 frame.
         */
        public synchronized byte[] exchange(byte[] pdu) {
            byte[] request = encodeSd2(station, localStation, 0x6C, pdu);
            if (retries < 1) {
                throw new IllegalArgumentException("retries must be at least 1");
            }
            for (int attempt = 0; attempt < retries; attempt++) {
                write(request);
                Frame ack;
                try {
                    ack = readFrame(in);
                } catch (S7ConnectionException | S7ProtocolException e) {
                    if (attempt + 1 == retries) {
                        throw e;
                    }
                    continue;
                }
                if (ack.type() != SC) {
                    throw new S7ProtocolException("Expected E5 acknowledgement after PPI request");
                }
                break;
            }
            int control = 0x5C;
            write(encodeSd1(station, localStation, control));
            for (int i = 0; i < 2 * retries; i++) {
                Frame f;
                try {
                    f = readFrame(in);
                } catch (S7ProtocolException e) {
                    continue; // a corrupt frame can precede a good one already buffered
                }
                if (f.type() == SC) {
                    control = control == 0x5C ? 0x7C : 0x5C;
                    write(encodeSd1(station, localStation, control));
                    continue;
                }
                if (f.type() != SD2) {
                    throw new S7ProtocolException("Expected SD2 PPI response");
                }
                if (f.destination() != localStation || f.source() != station) {
                    throw new S7ProtocolException(
                            "Unexpected PPI response addresses: " + f.source() + " -> " + f.destination());
                }
                return f.payload();
            }
            throw new S7ConnectionException("PPI response was not available after polling");
        }
    }

    /** An S7-200 memory area. */
    public enum Area {
        S(0x03, 0, 0x02), SM(0x05, 0, 0x02), AI(0x06, 0, 0x04), AQ(0x07, 0, 0x04), I(0x81, 0, 0x02),
        Q(0x82, 0, 0x02), M(0x83, 0, 0x02), V(0x84, 1, 0x02), C(0x1E, 0, 0x1E), T(0x1F, 0, 0x1F);

        final int code;
        final int db;
        final int wordLen;

        Area(int code, int db, int wordLen) {
            this.code = code;
            this.db = db;
            this.wordLen = wordLen;
        }

        /** Bytes per item: 1, or 2 for AI, AQ, C and T. */
        public int itemSize() {
            return wordLen == 0x02 ? 1 : 2;
        }

        WordLen wordLen() {
            return switch (wordLen) {
                case 0x04 -> WordLen.WORD;
                case 0x1E -> WordLen.COUNTER_200;
                case 0x1F -> WordLen.TIMER_200;
                default -> WordLen.BYTE;
            };
        }

        boolean startFits(int start, int count) {
            if (wordLen == 0x1E || wordLen == 0x1F) {
                return start >= 0 && (long) start + count - 1 <= 0xFFFFFF;
            }
            return start >= 0 && start <= 0x1FFFFF && (long) start + (long) count * itemSize() - 1 <= 0x1FFFFF;
        }

        byte[] addressSpec(int start, int count) {
            int address = wordLen == 0x1E || wordLen == 0x1F ? start : start * 8;
            return new byte[] {0x0A, 0x10, (byte) wordLen, (byte) (count >> 8), (byte) count, (byte) (db >> 8),
                (byte) db, (byte) code, (byte) (address >> 16), (byte) (address >> 8), (byte) address};
        }
    }

    /** The S7 PDU {@code PPIClient.read_area} sends for {@code count} items from {@code start}. */
    public static byte[] encodeReadRequest(int reference, Area area, int start, int count, int pdu) {
        if (count < 1) {
            throw new IllegalArgumentException("count must be at least 1");
        }
        if (count > pdu || (long) count * area.itemSize() + 18 > pdu) {
            throw new IllegalArgumentException("PPI read exceeds the negotiated PDU size");
        }
        if (!area.startFits(start, count)) {
            throw new IllegalArgumentException("start out of range");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {0x32, 0x01, 0, 0, (byte) (reference >> 8), (byte) reference, 0x00, 0x0E, 0x00, 0x00,
            0x04, 0x01, 0x12});
        out.writeBytes(area.addressSpec(start, count));
        return out.toByteArray();
    }

    /** The S7 PDU {@code PPIClient.write_area} sends. */
    public static byte[] encodeWriteRequest(int reference, Area area, int start, byte[] data, int pdu) {
        int size = area.itemSize();
        if (data.length == 0 || data.length % size != 0) {
            throw new IllegalArgumentException("data length must be a non-zero multiple of " + size);
        }
        if (data.length + 35 > pdu) {
            throw new IllegalArgumentException("PPI write exceeds the negotiated PDU size");
        }
        if (!area.startFits(start, data.length / size)) {
            throw new IllegalArgumentException("start out of range");
        }
        int dataLen = 4 + data.length;
        int bits = data.length * 8;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {0x32, 0x01, 0, 0, (byte) (reference >> 8), (byte) reference, 0x00, 0x0E,
            (byte) (dataLen >> 8), (byte) dataLen, 0x05, 0x01, 0x12});
        out.writeBytes(area.addressSpec(start, data.length / size));
        out.writeBytes(new byte[] {0x00, 0x04, (byte) (bits >> 8), (byte) bits});
        out.writeBytes(data);
        return out.toByteArray();
    }

    /** Reads and writes an S7-200 over a {@link Transport}, as python-snap7's {@code PPIClient}. */
    public static final class Client {
        private final Transport transport;
        private final Protocol protocol = new Protocol();
        private int ref;
        private int pdu = 240;

        /** A client on {@code transport}; call {@link #connect()} first. */
        public Client(Transport transport) {
            this.transport = transport;
        }

        /** Negotiates the PDU length with the station (at most 246, what an SD2 frame carries). */
        public synchronized Client connect() {
            ref = (ref + 1) & 0xFFFF;
            byte[] req = {0x32, 0x01, 0, 0, (byte) (ref >> 8), (byte) ref, 0x00, 0x08, 0x00, 0x00, (byte) 0xF0, 0x00,
                0x00, 0x01, 0x00, 0x01, (byte) (pdu >> 8), (byte) pdu};
            Response r = exchange(req);
            if (r.parameters != null && r.parameters.pduLength != null) {
                pdu = Math.min(r.parameters.pduLength, 246);
            } else {
                pdu = Math.min(pdu, 246);
            }
            return this;
        }

        private Response exchange(byte[] request) {
            Response r = protocol.parseResponse(transport.exchange(request));
            if (r.sequence != ref) {
                throw new S7ProtocolException("PPI reply reference " + r.sequence + " does not match " + ref);
            }
            return r;
        }

        /** The negotiated PDU length. */
        public int getPduLength() {
            return pdu;
        }

        /** Reads {@code count} items from {@code start}: bytes for S, SM, I, Q, M and V, 16-bit words for AI, AQ, C and T. */
        public synchronized byte[] readArea(Area area, int start, int count) {
            ref = (ref + 1) & 0xFFFF;
            Response r = exchange(encodeReadRequest(ref, area, start, count, pdu));
            return protocol.extractReadData(r, area.wordLen(), count);
        }

        /** Writes {@code data} from {@code start}: a whole number of items, see {@link #readArea}. */
        public synchronized void writeArea(Area area, int start, byte[] data) {
            ref = (ref + 1) & 0xFFFF;
            protocol.checkWriteResponse(exchange(encodeWriteRequest(ref, area, start, data, pdu)));
        }

        /** Reads bytes of V memory (DB 1 on the wire). */
        public byte[] vRead(int start, int size) {
            return readArea(Area.V, start, size);
        }

        /** Writes bytes of V memory. */
        public void vWrite(int start, byte[] data) {
            writeArea(Area.V, start, data);
        }
    }
}
