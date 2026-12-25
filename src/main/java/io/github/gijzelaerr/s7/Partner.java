package io.github.gijzelaerr.s7;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.List;

/**
 * One end of a peer-to-peer (BSEND/BRCV, USEND/URCV) connection, as python-snap7's {@code snap7.partner.Partner}.
 * The active end connects ({@link #connect}); the passive end accepts ({@link #accept}). Either end can send and
 * receive. A partner's methods take turns: a send waits for its acknowledgements.
 *
 * <pre>{@code
 * try (Partner p = Partner.connect("192.168.0.20", 102, 0x0100, 0x0102, 480, Duration.ofSeconds(3))) {
 *     p.bSend(7, data);
 *     Partner.Received r = p.receive(Duration.ofSeconds(5));
 * }
 * }</pre>
 */
public final class Partner implements AutoCloseable {

    /**
     * What a partner received: a BSEND block (one item) or a USEND frame.
     *
     * @param rid   the R-ID
     * @param usend whether it came in a USEND frame
     * @param items the block, or the USEND data blocks
     */
    public record Received(long rid, boolean usend, List<byte[]> items) {
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final int timeoutMs;
    private final PartnerFrames.Receiver receiver = new PartnerFrames.Receiver(1);
    private int pdu;
    private int ref;
    private int duRef = 1;

    private Partner(Socket socket, int pdu, int timeoutMs) throws IOException {
        this.socket = socket;
        this.pdu = pdu;
        this.timeoutMs = timeoutMs;
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        socket.setSoTimeout(timeoutMs);
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    /**
     * Connects to a passive partner as the active end: a COTP connection with the given TSAPs, then a
     * communication setup that negotiates the PDU length.
     *
     * @param host       the partner's address
     * @param port       its TCP port (102)
     * @param localTsap  this end's TSAP
     * @param remoteTsap the partner's TSAP
     * @param pduLength  the PDU length to ask for (480)
     * @param timeout    the connect and receive timeout
     * @return the connected partner
     */
    public static Partner connect(String host, int port, int localTsap, int remoteTsap, int pduLength,
            Duration timeout) {
        int timeoutMs = Timeouts.millis(timeout);
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            Partner p = new Partner(s, pduLength, timeoutMs);
            p.writeTpkt(new byte[] {17, (byte) IsoTcpConnection.COTP_CR, 0, 0, 0, 1, 0, (byte) 0xC0, 1, 0x0A,
                (byte) 0xC1, 2, (byte) (localTsap >> 8), (byte) localTsap, (byte) 0xC2, 2, (byte) (remoteTsap >> 8),
                (byte) remoteTsap});
            byte[] cc = p.readTpkt();
            if (cc.length < 2 || (cc[1] & 0xFF) != IsoTcpConnection.COTP_CC) {
                throw new S7ConnectionException("expected a COTP connection confirm");
            }
            Protocol protocol = new Protocol();
            p.send(protocol.buildSetupCommunicationRequest(1, 1, pduLength));
            Response r = protocol.parseResponse(p.receive());
            if (r.parameters == null || r.parameters.pduLength == null) {
                throw new S7ConnectionException("expected a communication setup reply");
            }
            p.pdu = r.parameters.pduLength;
            p.ref = protocol.sequence();
            return p;
        } catch (IOException e) {
            closeQuietly(s);
            throw new S7ConnectionException("Partner connect failed: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            closeQuietly(s);
            throw e;
        }
    }

    /**
     * Accepts one active partner on {@code server} as the passive end: it confirms the partner's COTP connection
     * request and answers its communication setup, offering at most {@code pduLength}.
     */
    public static Partner accept(ServerSocket server, int pduLength, Duration timeout) {
        int timeoutMs = Timeouts.millis(timeout);
        Socket s;
        try {
            server.setSoTimeout(timeoutMs);
            s = server.accept();
        } catch (SocketTimeoutException e) {
            throw new S7TimeoutException("no partner connected", e);
        } catch (IOException e) {
            throw new S7ConnectionException("accept: " + e.getMessage(), e);
        }
        try {
            Partner p = new Partner(s, pduLength, timeoutMs);
            p.answerConnection();
            return p;
        } catch (IOException e) {
            closeQuietly(s);
            throw new S7ConnectionException("Partner accept failed: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            closeQuietly(s);
            throw e;
        }
    }

    private void answerConnection() throws IOException {
        byte[] cr = readTpkt();
        if (cr.length < 7 || (cr[1] & 0xFF) != IsoTcpConnection.COTP_CR) {
            throw new S7ConnectionException("expected a COTP connection request");
        }
        writeTpkt(new byte[] {9, (byte) IsoTcpConnection.COTP_CC, cr[4], cr[5], 0, 1, 0, (byte) 0xC0, 1, 0x0A});
        byte[] req = receive();
        if (req.length < 10 || req[0] != 0x32 || req[1] != 0x01) {
            throw new S7ConnectionException("expected a communication setup request");
        }
        int reference = Protocol.u16(req, 4);
        int paramLen = Protocol.u16(req, 6);
        int requested = paramLen >= 8 && req.length >= 18 ? Protocol.u16(req, 16) : pdu;
        pdu = Math.min(requested, pdu);
        send(new byte[] {0x32, 0x03, 0, 0, (byte) (reference >> 8), (byte) reference, 0, 8, 0, 0, 0, 0, (byte) 0xF0, 0,
            0, 1, 0, 1, (byte) (pdu >> 8), (byte) pdu});
    }

    /** The negotiated PDU length. */
    public int getPduLength() {
        return pdu;
    }

    private int nextRef() {
        ref = (ref + 1) & 0xFFFF;
        return ref;
    }

    /** Sends a block of up to 65534 bytes to the partner's BRCV, in data units that each wait for their acknowledgement. */
    public synchronized void bSend(long rid, byte[] data) {
        if (data.length > 65534) {
            throw new IllegalArgumentException("B_send data too long (>65534 bytes)");
        }
        duRef = PartnerFrames.nextSequence(duRef);
        List<byte[]> chunks = PartnerFrames.bsendChunks(Math.max(pdu - 36, 1), Math.max(pdu - 34, 1), data);
        int seq = 0;
        for (int i = 0; i < chunks.size(); i++) {
            boolean first = i == 0;
            PartnerFrames.BsendUnit u = new PartnerFrames.BsendUnit(nextRef(), first ? 0 : seq, duRef,
                    i == chunks.size() - 1, rid, first ? data.length : -1, chunks.get(i));
            send(PartnerFrames.encodeBsend(u));
            byte[] reply;
            try {
                reply = receive();
            } catch (S7TimeoutException e) {
                close(); // a late acknowledgement would answer a later block
                throw e;
            }
            PartnerFrames.Ack ack = PartnerFrames.decodeAck(reply);
            if (ack.pduRef() != u.pduRef()) {
                throw new S7ProtocolException("Send failed: received wrong pdu-referenze-number");
            }
            if (ack.errorCode() != 0) {
                throw new S7ProtocolException(String.format("bsend failed: error 0x%04x", ack.errorCode()),
                        ack.errorCode());
            }
            seq = ack.sequence();
        }
    }

    /** Sends one to four data blocks to the partner in one unacknowledged USEND frame. */
    public synchronized void uSend(long rid, byte[]... items) {
        int size = 0;
        for (int i = 0; i < items.length; i++) {
            int n = items[i].length + (i > 0 ? 4 : 0);
            size += n + n % 2;
        }
        if (size > pdu - 28) {
            throw new IllegalArgumentException("U_send data too long, does not fit into one PDU");
        }
        send(PartnerFrames.encodeUsend(new PartnerFrames.UsendFrame(nextRef(), rid, List.of(items))));
    }

    /**
     * Waits up to {@code timeout} for the next BSEND block or USEND frame, acknowledging every BSEND data unit. A
     * timeout before anything arrived leaves the connection usable.
     */
    public synchronized Received receive(Duration timeout) {
        int timeoutMs = Timeouts.millis(timeout);
        receiver.reset();
        try {
            socket.setSoTimeout(timeoutMs);
            while (true) {
                byte[] frame;
                try {
                    frame = receive();
                } catch (S7TimeoutException e) {
                    if (receiver.acc.length == 0 && !receiver.fragmented) {
                        throw e;
                    }
                    close();
                    throw e;
                }
                PartnerFrames.Receiver.Step s = receiver.step(frame);
                if (s.ackSequence() >= 0) {
                    send(PartnerFrames.encodeAck(new PartnerFrames.Ack(Protocol.u16(frame, 4), s.ackSequence(), 0)));
                }
                if (s.done() != null) {
                    return s.done();
                }
            }
        } catch (IOException e) {
            close();
            throw new S7ConnectionException(e.getMessage(), e);
        } finally {
            try {
                socket.setSoTimeout(this.timeoutMs);
            } catch (IOException e) {
                // the socket is closed
            }
        }
    }

    @Override
    public void close() {
        closeQuietly(socket);
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            // closing anyway
        }
    }

    // ----- framing ----------------------------------------------------------------------------------------------

    private void send(byte[] pduBytes) {
        byte[] dt = new byte[3 + pduBytes.length];
        dt[0] = 2;
        dt[1] = (byte) IsoTcpConnection.COTP_DT;
        dt[2] = (byte) 0x80;
        System.arraycopy(pduBytes, 0, dt, 3, pduBytes.length);
        try {
            writeTpkt(dt);
        } catch (IOException e) {
            close();
            throw new S7ConnectionException("Send failed: " + e.getMessage(), e);
        }
    }

    /** Receives one S7 PDU, reassembling COTP data TPDUs until the one marked last. */
    private byte[] receive() {
        ByteArrayOutputStream pduBytes = new ByteArrayOutputStream();
        boolean first = true;
        while (true) {
            byte[] cotp;
            try {
                cotp = readTpkt(first);
            } catch (SocketTimeoutException e) {
                throw new S7TimeoutException("Timeout waiting for partner data", e);
            } catch (IOException e) {
                close();
                throw new S7ConnectionException("Receive failed: " + e.getMessage(), e);
            }
            first = false;
            if (cotp.length < 3 || (cotp[1] & 0xFF) != IsoTcpConnection.COTP_DT) {
                close();
                throw new S7ConnectionException("expected a COTP data TPDU");
            }
            int header = (cotp[0] & 0xFF) + 1;
            if (header > cotp.length) {
                close();
                throw new S7ConnectionException("Invalid COTP header length");
            }
            pduBytes.write(cotp, header, cotp.length - header);
            if ((cotp[2] & 0x80) != 0) {
                return pduBytes.toByteArray();
            }
        }
    }

    private void writeTpkt(byte[] payload) throws IOException {
        out.write(IsoTcpConnection.buildTpkt(payload));
        out.flush();
    }

    private byte[] readTpkt() throws IOException {
        return readTpkt(false);
    }

    /** Reads one TPKT frame; with {@code idle} a timeout before the first byte is a {@link SocketTimeoutException}. */
    private byte[] readTpkt(boolean idle) throws IOException {
        byte[] head = new byte[4];
        readFully(head, idle);
        if (head[0] != 3) {
            throw new IOException("Invalid TPKT version: " + (head[0] & 0xFF));
        }
        int length = (head[2] & 0xFF) << 8 | head[3] & 0xFF;
        if (length < 7) {
            throw new IOException("Invalid TPKT length");
        }
        byte[] payload = new byte[length - 4];
        readFully(payload, false);
        return payload;
    }

    private void readFully(byte[] buf, boolean idle) throws IOException {
        int got = 0;
        while (got < buf.length) {
            int n;
            try {
                n = in.read(buf, got, buf.length - got);
            } catch (SocketTimeoutException e) {
                if (idle && got == 0) {
                    throw e;
                }
                throw new IOException("Timeout in the middle of a frame", e);
            }
            if (n < 0) {
                throw new IOException("Connection closed by the partner");
            }
            got += n;
        }
    }
}
