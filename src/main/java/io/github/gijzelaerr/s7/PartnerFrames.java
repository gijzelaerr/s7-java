package io.github.gijzelaerr.s7;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Partner (peer-to-peer) frames: BSEND/BRCV data units and their acknowledgements, and USEND frames, as
 * python-snap7's {@code snap7.partner} builds them, read strictly as s7-lean's Partner model reads them.
 */
public final class PartnerFrames {

    private PartnerFrames() {
    }

    /**
     * One BSEND data unit. The first unit of a block has sequence 0 and carries the length of the whole block in
     * {@code blockLength}; the following ones carry the sequence number the receiver acknowledged with and no
     * length ({@code blockLength} -1).
     *
     * @param pduRef      the PDU reference
     * @param sequence    the sequence number
     * @param duRef       the data unit reference
     * @param last        whether this is the block's last unit
     * @param rid         the R-ID
     * @param blockLength the block length, or -1
     * @param payload     the unit's bytes
     */
    public record BsendUnit(int pduRef, int sequence, int duRef, boolean last, long rid, int blockLength,
            byte[] payload) {
    }

    /**
     * The acknowledgement of a BSEND data unit.
     *
     * @param pduRef    the acknowledged unit's PDU reference
     * @param sequence  the sequence number
     * @param errorCode 0, or the receiver's error
     */
    public record Ack(int pduRef, int sequence, int errorCode) {
    }

    /**
     * A USEND frame: one to four data blocks, unacknowledged.
     *
     * @param pduRef the PDU reference
     * @param rid    the R-ID
     * @param items  the data blocks
     */
    public record UsendFrame(int pduRef, long rid, List<byte[]> items) {
    }

    /**
     * What a partner received: a BSEND block (one item) or a USEND frame.
     *
     * @param rid   the R-ID
     * @param usend whether it came in a USEND frame
     * @param items the block, or the USEND data blocks
     */
    public record Received(long rid, boolean usend, List<byte[]> items) {
    }

    private static byte[] be16(int v) {
        return new byte[] {(byte) (v >> 8), (byte) v};
    }

    private static byte[] be32(long v) {
        return new byte[] {(byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }

    private static int val16(byte[] b, int i) {
        return (b[i] & 0xFF) << 8 | b[i + 1] & 0xFF;
    }

    private static boolean hasPrefix(byte[] b, int at, int... p) {
        if (b.length - at < p.length) {
            return false;
        }
        for (int i = 0; i < p.length; i++) {
            if ((b[at + i] & 0xFF) != p[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    private static S7ProtocolException bad(String message) {
        return new S7ProtocolException(message);
    }

    /** Writes a BSEND data unit (python-snap7's {@code Partner._build_partner_data_pdu}). */
    public static byte[] encodeBsend(BsendUnit u) {
        byte[] spec = concat(new byte[] {0x12, 0x06, 0x13, 0x00}, be32(u.rid()));
        if (u.sequence() == 0) {
            if (u.blockLength() < 0 || u.blockLength() > 0xFFFF) {
                throw new IllegalArgumentException("the first data unit needs a block length");
            }
            spec = concat(spec, be16(u.blockLength()));
        } else if (u.blockLength() >= 0) {
            throw new IllegalArgumentException("only the first data unit carries a block length");
        }
        if (spec.length + u.payload().length > 0xFFFF - 4) {
            throw new IllegalArgumentException("data unit of " + u.payload().length + " bytes is too long");
        }
        byte[] data = concat(new byte[] {(byte) 0xFF, 0x09}, be16(spec.length + u.payload().length), spec, u.payload());
        byte[] params = {0x00, 0x01, 0x12, 0x08, 0x12, 0x46, 0x01, (byte) u.sequence(), (byte) u.duRef(),
            (byte) (u.last() ? 0 : 1), 0x00, 0x00};
        return concat(new byte[] {0x32, 0x07, 0, 0}, be16(u.pduRef()), be16(12), be16(data.length), params, data);
    }

    /** Reads a BSEND data unit, checking every constant and length. */
    public static BsendUnit decodeBsend(byte[] b) {
        if (b.length < 10 || !hasPrefix(b, 0, 0x32, 0x07, 0, 0)) {
            throw bad("not a USERDATA frame");
        }
        if (val16(b, 6) != 12) {
            throw bad("parameter length");
        }
        int dataLen = val16(b, 8);
        int r = 10;
        int restLen = b.length - r;
        if (restLen != 12 + dataLen) {
            throw bad("section lengths");
        }
        if (restLen < 24 || !hasPrefix(b, r, 0x00, 0x01, 0x12, 0x08, 0x12, 0x46, 0x01) || b[r + 10] != 0
                || b[r + 11] != 0 || (b[r + 12] & 0xFF) != 0xFF || b[r + 13] != 0x09
                || !hasPrefix(b, r + 16, 0x12, 0x06, 0x13, 0x00)) {
            throw bad("not a BSEND data frame");
        }
        if (val16(b, r + 14) + 4 != dataLen) {
            throw bad("data length");
        }
        if ((b[r + 9] & 0xFF) > 1) {
            throw bad("last-unit flag");
        }
        int sequence = b[r + 7] & 0xFF;
        long rid = (long) val16(b, r + 20) << 16 | val16(b, r + 22);
        int tail = r + 24;
        int blockLength = -1;
        if (sequence == 0) {
            if (b.length - tail < 2) {
                throw bad("first data unit without a block length");
            }
            blockLength = val16(b, tail);
            tail += 2;
        }
        return new BsendUnit(val16(b, 4), sequence, b[r + 8] & 0xFF, b[r + 9] == 0, rid, blockLength,
                Arrays.copyOfRange(b, tail, b.length));
    }

    /** Writes an acknowledgement (python-snap7's {@code Partner._build_partner_ack}). */
    public static byte[] encodeAck(Ack a) {
        return concat(new byte[] {0x32, 0x07, 0, 0}, be16(a.pduRef()), new byte[] {0x00, 0x0C, 0x00, 0x04, 0x00, 0x01,
            0x12, 0x08, 0x12, (byte) 0x86, 0x01, (byte) a.sequence(), 0x00, 0x00}, be16(a.errorCode()),
            new byte[] {0x0A, 0, 0, 0});
    }

    /** Reads an acknowledgement exactly as {@link #encodeAck} writes it. */
    public static Ack decodeAck(byte[] b) {
        if (b.length == 26) {
            Ack a = new Ack(val16(b, 4), b[17] & 0xFF, val16(b, 20));
            if (Arrays.equals(encodeAck(a), b)) {
                return a;
            }
        }
        throw bad("not a BSEND acknowledgement");
    }

    /** Writes a USEND frame (python-snap7's {@code Partner._build_partner_data_pdu_u}). */
    public static byte[] encodeUsend(UsendFrame f) {
        int n = f.items().size();
        if (n < 1 || n > 4) {
            throw new IllegalArgumentException("a USEND frame carries one to four data blocks");
        }
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        data.writeBytes(new byte[] {(byte) 0xFF, 0x02});
        data.writeBytes(be16(n));
        for (int i = 0; i < n; i++) {
            byte[] x = f.items().get(i);
            if (x.length >= 8192) {
                throw new IllegalArgumentException("data block of " + x.length + " bytes is too long");
            }
            data.writeBytes(new byte[] {0x00, 0x04});
            data.writeBytes(be16(x.length * 8));
            data.writeBytes(x);
            if (i < n - 1 && x.length % 2 == 1) {
                data.write(0);
            }
        }
        if (data.size() > 0xFFFF) {
            throw new IllegalArgumentException("USEND data too long");
        }
        return concat(new byte[] {0x32, 0x07, 0, 0}, be16(f.pduRef()), be16(10), be16(data.size()),
                new byte[] {0x00, 0x01, 0x12, 0x06, 0x13, 0x00}, be32(f.rid()), data.toByteArray());
    }

    /** Reads a USEND frame, checking every constant, length and fill byte. */
    public static UsendFrame decodeUsend(byte[] b) {
        if (b.length < 24 || !hasPrefix(b, 0, 0x32, 0x07, 0, 0) || !hasPrefix(b, 10, 0x00, 0x01, 0x12, 0x06, 0x13, 0x00)
                || (b[20] & 0xFF) != 0xFF || b[21] != 0x02) {
            throw bad("not a USEND frame");
        }
        if (val16(b, 6) != 10) {
            throw bad("parameter length");
        }
        int at = 24;
        if (b.length - at + 4 != val16(b, 8)) {
            throw bad("data length");
        }
        int count = val16(b, 22);
        if (count < 1 || count > 4) {
            throw bad("one to four data blocks");
        }
        List<byte[]> items = new ArrayList<>();
        for (int n = count; n > 0; n--) {
            if (b.length - at < 4 || b[at] != 0x00 || b[at + 1] != 0x04) {
                throw bad("not a USEND data block");
            }
            int bits = val16(b, at + 2);
            if (bits % 8 != 0) {
                throw bad("a length that is not whole bytes");
            }
            at += 4;
            if (b.length - at < bits / 8) {
                throw bad("data block too short");
            }
            byte[] x = Arrays.copyOfRange(b, at, at + bits / 8);
            at += bits / 8;
            items.add(x);
            if (n == 1) {
                if (at != b.length) {
                    throw bad("bytes after the last data block");
                }
            } else if (x.length % 2 == 1) {
                if (at >= b.length || b[at] != 0) {
                    throw bad("missing fill byte");
                }
                at++;
            }
        }
        return new UsendFrame(val16(b, 4), (long) val16(b, 16) << 16 | val16(b, 18), items);
    }

    /** Splits a block as {@code Partner.b_send}: the first data unit carries {@code first} bytes, the others {@code rest}. */
    static List<byte[]> bsendChunks(int first, int rest, byte[] data) {
        List<byte[]> out = new ArrayList<>();
        if (data.length <= first) {
            out.add(data);
            return out;
        }
        out.add(Arrays.copyOf(data, first));
        int at = first;
        while (data.length - at > rest && rest > 0) {
            out.add(Arrays.copyOfRange(data, at, at + rest));
            at += rest;
        }
        out.add(Arrays.copyOfRange(data, at, data.length));
        return out;
    }

    static int nextSequence(int c) {
        int n = (c + 1) % 256;
        return n == 0 ? 1 : n;
    }

    /** Reassembles BSEND data units as {@code Partner._b_recv_loop}. */
    static final class Receiver {
        boolean fragmented;
        byte[] acc = new byte[0];
        int total;
        int counter;

        Receiver(int counter) {
            this.counter = counter;
        }

        void reset() {
            fragmented = false;
            acc = new byte[0];
            total = 0;
        }

        /** The outcome of one frame: the sequence to acknowledge with (-1: none) and the finished block or frame. */
        record Step(int ackSequence, Received done) {
        }

        Step step(byte[] frame) {
            BsendUnit u;
            try {
                u = decodeBsend(frame);
            } catch (S7ProtocolException e) {
                UsendFrame f;
                try {
                    f = decodeUsend(frame);
                } catch (S7ProtocolException ue) {
                    throw new S7ProtocolException(e.getMessage() + " (and not a USEND frame: " + ue.getMessage() + ")");
                }
                if (fragmented) {
                    throw new S7ProtocolException("Received u_send data during a fragmented `bsend` reception");
                }
                return new Step(-1, new Received(f.rid(), true, f.items()));
            }
            int seq = u.sequence();
            if (u.sequence() == 0) {
                counter = nextSequence(counter);
                seq = counter;
                total = Math.max(u.blockLength(), 0);
            }
            if (u.last()) {
                byte[] received = u.payload();
                byte[] reassembled = acc;
                if (fragmented) {
                    received = concat(acc, u.payload());
                    reassembled = received;
                }
                if (fragmented && total != received.length) {
                    throw new S7ProtocolException("Incorrect bsend-lenght");
                } else if (reassembled.length > 65534 || received.length > 65534) {
                    throw new S7ProtocolException("Received b_send data too long (>65534 bytes)");
                } else if (total < reassembled.length) {
                    throw new S7ProtocolException("Received b_send data too long (>announced length)");
                }
                acc = reassembled;
                return new Step(seq, new Received(u.rid(), false, List.of(received)));
            }
            acc = concat(acc, u.payload());
            fragmented = true;
            if (acc.length > 65534 || u.payload().length > 65534) {
                throw new S7ProtocolException("Received b_send data too long (>65534 bytes)");
            } else if (total < acc.length) {
                throw new S7ProtocolException("Received b_send data too long (>announced length)");
            }
            return new Step(seq, null);
        }
    }

    /**
     * The trace of {@link #receiveTrace}: what was received ({@code null} if the frames ended first), the
     * acknowledgements sent and the final sequence counter.
     *
     * @param received the block or USEND frame, or null
     * @param acks     the acknowledgements
     * @param counter  the final counter
     */
    public record Trace(Received received, List<Ack> acks, int counter) {
    }

    /**
     * Runs the partner's reassembly over {@code frames} from the sequence counter {@code counter}, without IO. It
     * exists for conformance testing.
     */
    public static Trace receiveTrace(int counter, List<byte[]> frames) {
        Receiver r = new Receiver(counter);
        List<Ack> acks = new ArrayList<>();
        for (byte[] f : frames) {
            Receiver.Step s = r.step(f);
            if (s.ackSequence() >= 0) {
                acks.add(new Ack(val16(f, 4), s.ackSequence(), 0));
            }
            if (s.done() != null) {
                return new Trace(s.done(), acks, r.counter);
            }
        }
        return new Trace(null, acks, r.counter);
    }
}
