package io.github.gijzelaerr.s7;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ISO on TCP (RFC 1006): TPKT framing and a COTP class 0 connection (python-snap7's {@code ISOTCPConnection}).
 */
public final class IsoTcpConnection implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(IsoTcpConnection.class.getName());

    public static final int COTP_CR = 0xE0;
    public static final int COTP_CC = 0xD0;
    public static final int COTP_DR = 0x80;
    public static final int COTP_DC = 0xC0;
    public static final int COTP_DT = 0xF0;
    public static final int PARAM_PDU_SIZE = 0xC0;
    public static final int PARAM_CALLING_TSAP = 0xC1;
    public static final int PARAM_CALLED_TSAP = 0xC2;

    /** TPDU size exponents (size = 2^value). */
    public static final int TPDU_128 = 0x07;
    public static final int TPDU_256 = 0x08;
    public static final int TPDU_512 = 0x09;
    public static final int TPDU_1024 = 0x0A;
    public static final int TPDU_2048 = 0x0B;
    public static final int TPDU_4096 = 0x0C;
    public static final int TPDU_8192 = 0x0D;

    /** Size of each routed TSAP. */
    public static final int ROUTING_TSAP_LENGTH = 28;
    /** Width of the padded target address in a routed called TSAP. */
    public static final int ROUTING_ADDRESS_FIELD = 16;
    /** How long a disconnect waits for the peer to close, in milliseconds (at most the timeout). */
    static final int DISCONNECT_CLOSE_TIMEOUT_MS = 1000;

    /** Holds the replies of several requests, so that a frame takes one read of the socket or none. */
    private static final int RECEIVE_BUFFER = 8192;
    private static final int MAX_REASSEMBLED = 1 << 20;

    private final String host;
    private final int port;
    private final int localTsap;
    private final byte[] remoteTsapBytes;
    private final int remoteTsap;
    private final int tpduSize;

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean connected;
    private int pduSize = 240;
    private int timeoutMs = 5000;
    private final int srcRef = 0x0001;
    private int dstRef;

    private boolean routing;
    private int[] subnetId = {0, 0};
    private byte[] routingAddress = new byte[0];
    private int routingTsap;

    /** A connection with a two-byte called TSAP. */
    IsoTcpConnection(String host, int port, int localTsap, int remoteTsap) {
        this(host, port, localTsap, remoteTsap, null, TPDU_1024);
    }

    /** A connection with a variable-length called TSAP such as {@code SIMATIC-ROOT-HMI}. */
    IsoTcpConnection(String host, int port, int localTsap, byte[] remoteTsap) {
        this(host, port, localTsap, 0, remoteTsap.clone(), TPDU_1024);
    }

    IsoTcpConnection(String host, int port, int localTsap, int remoteTsap, byte[] remoteTsapBytes,
            int tpduSize) {
        this.host = host;
        this.port = port;
        this.localTsap = localTsap;
        this.remoteTsap = remoteTsap;
        this.remoteTsapBytes = remoteTsapBytes;
        this.tpduSize = tpduSize;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    /** The PDU size the COTP confirmation negotiated (240 when it named none). */
    public int getPduSize() {
        return pduSize;
    }

    /** The peer's reference from its connection confirmation. */
    public int getDstRef() {
        return dstRef;
    }

    public boolean isConnected() {
        return connected;
    }

    /**
     * Gives up on the connection and closes its socket: a reply that came later would answer another request, and
     * an open socket would keep one of the few connections a PLC accepts.
     */
    void fail() {
        connected = false;
        Socket open = socket;
        if (open != null) {
            try {
                open.close();
            } catch (IOException e) {
                // ignored
            }
        }
    }

    int timeoutMs() {
        return timeoutMs;
    }

    /** How long a receive waits for data from now on, in milliseconds. */
    void setReceiveTimeout(int timeoutMs) {
        this.timeoutMs = timeoutMs;
        if (socket != null) {
            try {
                socket.setSoTimeout(timeoutMs);
            } catch (IOException e) {
                LOG.log(Level.FINE, "setSoTimeout failed", e);
            }
        }
    }

    // ----- routing ----------------------------------------------------------------------------------------------

    private static final Pattern SUBNET = Pattern.compile("\\s*([0-9A-Fa-f]{1,4})\\s*-\\s*([0-9A-Fa-f]{1,4})\\s*");

    /** The two parts of an S7 subnet ID written as {@code "0152-0013"}. */
    public static int[] parseSubnetId(String subnet) {
        Matcher m = SUBNET.matcher(subnet);
        if (!m.matches()) {
            throw new IllegalArgumentException("S7 subnet ID must look like '0152-0013', got '" + subnet + "'");
        }
        return new int[] {Integer.parseInt(m.group(1), 16), Integer.parseInt(m.group(2), 16)};
    }

    /** The two parts of an S7 subnet ID held in 32 bits (first part high). */
    public static int[] parseSubnetId(long subnet) {
        if (subnet < 0 || subnet > 0xFFFFFFFFL) {
            throw new IllegalArgumentException(String.format("S7 subnet ID must fit in 32 bits, got 0x%x", subnet));
        }
        return new int[] {(int) (subnet >> 16), (int) (subnet & 0xFFFF)};
    }

    /** The target address of an MPI/PROFIBUS station (0-127). */
    public static byte[] routingAddress(int mpiAddress) {
        if (mpiAddress < 0 || mpiAddress > 127) {
            throw new IllegalArgumentException("MPI/PROFIBUS address must be 0-127, got " + mpiAddress);
        }
        return new byte[] {(byte) mpiAddress};
    }

    /** The target address given as an IPv4 address. */
    public static byte[] routingAddress(String ipv4) {
        if (!ipv4.matches("(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}")) {
            throw new IllegalArgumentException("not an IPv4 address: '" + ipv4 + "'");
        }
        try {
            return InetAddress.getByName(ipv4).getAddress();
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("not an IPv4 address: '" + ipv4 + "'", e);
        }
    }

    /** The target address given as raw bytes (1-16). */
    public static byte[] routingAddress(byte[] address) {
        if (address.length < 1 || address.length > ROUTING_ADDRESS_FIELD) {
            throw new IllegalArgumentException(
                    "routing address must be 1-" + ROUTING_ADDRESS_FIELD + " bytes, got " + address.length);
        }
        return address.clone();
    }

    /** The calling and called TSAP values of a routed connection request (libnodave's layout). */
    public static byte[][] buildRoutingTsaps(int localTsap, int[] subnet, byte[] address, int targetTsap) {
        byte[] calling = new byte[28];
        calling[0] = 1;
        calling[3] = 2;
        calling[26] = (byte) (localTsap >> 8);
        calling[27] = (byte) localTsap;
        byte[] called = new byte[4 + 6 + ROUTING_ADDRESS_FIELD + 2];
        called[0] = 1;
        called[1] = 6;
        called[2] = (byte) address.length;
        called[3] = 2;
        called[4] = (byte) (subnet[0] >> 8);
        called[5] = (byte) subnet[0];
        called[8] = (byte) (subnet[1] >> 8);
        called[9] = (byte) subnet[1];
        System.arraycopy(address, 0, called, 10, address.length);
        called[26] = (byte) (targetTsap >> 8);
        called[27] = (byte) targetTsap;
        return new byte[][] {calling, called};
    }

    /** Routes the connection to a station on another subnet (experimental). */
    public void setRouting(int[] subnetId, int destRack, int destSlot, byte[] destAddress, int connectionType) {
        this.subnetId = subnetId.clone();
        this.routingAddress = routingAddress(destAddress);
        this.routingTsap = connectionType << 8 | destRack << 5 | destSlot;
        this.routing = true;
    }

    // ----- lifecycle --------------------------------------------------------------------------------------------

    /** Opens the TCP connection and runs the COTP handshake. */
    void connect(int timeoutMs) {
        this.timeoutMs = timeoutMs;
        try {
            tcpConnect();
            isoConnect();
            connected = true;
            LOG.info("Connected to " + host + ":" + port + ", PDU size: " + pduSize);
        } catch (S7ConnectionException | S7TimeoutException e) {
            disconnect();
            throw e;
        } catch (RuntimeException | IOException e) {
            disconnect();
            if (e instanceof SocketTimeoutException) {
                throw new S7TimeoutException("Connection failed: " + e.getMessage(), e);
            }
            throw new S7ConnectionException("Connection failed: " + e, e);
        }
    }

    private void tcpConnect() throws IOException {
        socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
        } catch (IOException e) {
            throw new S7ConnectionException("TCP connection failed: " + e.getMessage(), e);
        }
        socket.setSoTimeout(timeoutMs);
        in = new BufferedInputStream(socket.getInputStream(), RECEIVE_BUFFER);
        out = socket.getOutputStream();
    }

    private void isoConnect() throws IOException {
        out.write(buildTpkt(buildCotpCr()));
        out.flush();
        long deadline = deadline();
        byte[] head = recvExact(4, deadline);
        if (head[0] != 3) {
            throw new S7ConnectionException("Invalid TPKT version in response: " + (head[0] & 0xFF));
        }
        int length = (head[2] & 0xFF) << 8 | head[3] & 0xFF;
        if (length < 4) {
            throw new S7ConnectionException("Invalid TPKT length");
        }
        parseCotpCc(recvExact(length - 4, deadline));
    }

    /** Closes the connection: half-close, a short wait for the peer to close, then close the socket. */
    public void disconnect() {
        if (socket == null) {
            return;
        }
        try {
            if (connected) {
                socket.shutdownOutput();
                awaitPeerClose();
            }
        } catch (IOException | RuntimeException e) {
            // ignored
        } finally {
            try {
                socket.close();
            } catch (IOException e) {
                // ignored
            }
            socket = null;
            in = null;
            out = null;
            connected = false;
            LOG.info("Disconnected from " + host + ":" + port);
        }
    }

    @Override
    public void close() {
        disconnect();
    }

    private void awaitPeerClose() {
        long deadline = System.nanoTime() + Math.min(timeoutMs, DISCONNECT_CLOSE_TIMEOUT_MS) * 1_000_000L;
        byte[] sink = new byte[1024];
        while (true) {
            long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            if (remaining <= 0) {
                return;
            }
            try {
                socket.setSoTimeout((int) Math.max(1, remaining));
                if (in.read(sink) < 0) {
                    return;
                }
            } catch (IOException e) {
                return;
            }
        }
    }

    // ----- data -------------------------------------------------------------------------------------------------

    /** Sends one S7 PDU in a COTP data TPDU. */
    public void sendData(byte[] data) {
        send(buildTpkt(buildCotpDt(data)));
    }

    /** Sends several S7 PDUs, each in a COTP data TPDU of its own, with one write. */
    void sendAll(List<byte[]> pdus) {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        for (byte[] pdu : pdus) {
            frames.writeBytes(buildTpkt(buildCotpDt(pdu)));
        }
        send(frames.toByteArray());
    }

    private void send(byte[] frame) {
        if (!connected || socket == null) {
            throw new S7ConnectionException("Not connected");
        }
        try {
            synchronized (this) {
                out.write(frame);
                out.flush();
            }
            if (LOG.isLoggable(Level.FINE)) {
                LOG.fine("Sent " + frame.length + " bytes: " + Hex.encode(frame));
            }
        } catch (IOException e) {
            fail();
            throw new S7ConnectionException("Send failed: " + e.getMessage(), e);
        }
    }

    /**
     * Receives one S7 PDU, reassembling it when the peer split it over several COTP data TPDUs. A timeout before any
     * byte arrived raises {@link S7TimeoutException}. The timeout bounds the whole PDU, however slowly it arrives.
     */
    public byte[] receiveData() {
        long deadline = deadline();
        byte[] tpdu = receiveTpdu(deadline);
        byte[] pdu = parseCotpData(tpdu);
        while ((tpdu[2] & 0x80) == 0) {
            try {
                tpdu = receiveTpdu(deadline);
            } catch (S7TimeoutException e) {
                fail();
                throw new S7ConnectionException("Timeout in the middle of a PDU", e);
            }
            pdu = Protocol.concat(pdu, parseCotpData(tpdu));
            if (pdu.length > MAX_REASSEMBLED) {
                fail();
                throw new S7ConnectionException("A PDU of more than " + MAX_REASSEMBLED + " bytes");
            }
        }
        return pdu;
    }

    private byte[] receiveTpdu(long deadline) {
        if (!connected) {
            throw new S7ConnectionException("Not connected");
        }
        byte[] head = recvExact(4, deadline);
        if (head[0] != 3) {
            fail();
            throw new S7ConnectionException("Invalid TPKT version: " + (head[0] & 0xFF));
        }
        int length = (head[2] & 0xFF) << 8 | head[3] & 0xFF;
        if (length < 7) {
            fail();
            throw new S7ConnectionException("Invalid TPKT length");
        }
        byte[] payload;
        try {
            payload = recvExact(length - 4, deadline);
        } catch (S7TimeoutException e) {
            fail();
            throw new S7ConnectionException("Timeout receiving payload data", e);
        }
        return payload;
    }

    /** Whether data can be read without blocking, waiting at most {@code timeoutMs}. */
    boolean dataAvailable(int timeoutMs) {
        if (!connected || socket == null) {
            return false;
        }
        try {
            if (in.available() > 0 || timeoutMs <= 0) {
                return in.available() > 0;
            }
            socket.setSoTimeout(timeoutMs);
            in.mark(1);
            if (in.read() < 0) {
                return false;
            }
            in.reset();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Whether the TCP connection still looks alive (no orderly close or error seen). */
    public boolean checkConnection() {
        if (!connected || socket == null) {
            return false;
        }
        return !socket.isClosed() && !socket.isInputShutdown() && socket.isConnected();
    }

    private long deadline() {
        return System.nanoTime() + timeoutMs * 1_000_000L;
    }

    /** Reads {@code size} bytes before {@code deadline}, however slowly the peer sends them. */
    private byte[] recvExact(int size, long deadline) {
        if (socket == null) {
            throw new S7ConnectionException("Socket not initialized");
        }
        byte[] data = new byte[size];
        int got = 0;
        while (got < size) {
            int n;
            try {
                long left = (deadline - System.nanoTime()) / 1_000_000L;
                if (left <= 0) {
                    throw new SocketTimeoutException("Read timed out");
                }
                socket.setSoTimeout((int) left);
                n = in.read(data, got, size - got);
            } catch (SocketTimeoutException e) {
                if (got > 0) {
                    fail();
                    throw new S7ConnectionException("Receive error: " + e.getMessage(), e);
                }
                throw new S7TimeoutException("Receive timeout", e);
            } catch (IOException e) {
                fail();
                throw new S7ConnectionException("Receive error: " + e.getMessage(), e);
            }
            if (n < 0) {
                fail();
                throw new S7ConnectionException("Connection closed by peer");
            }
            got += n;
        }
        return data;
    }

    // ----- framing ----------------------------------------------------------------------------------------------

    /** A TPKT frame around {@code payload}. */
    public static byte[] buildTpkt(byte[] payload) {
        int length = payload.length + 4;
        if (length < 7 || length > 65535) {
            throw new S7ConnectionException("Invalid TPKT length: expected 7..65535 bytes");
        }
        byte[] frame = new byte[length];
        frame[0] = 3;
        frame[2] = (byte) (length >> 8);
        frame[3] = (byte) length;
        System.arraycopy(payload, 0, frame, 4, payload.length);
        return frame;
    }

    /** The COTP connection request this connection sends. */
    public byte[] buildCotpCr() {
        byte[] calling = {(byte) PARAM_CALLING_TSAP, 2, (byte) (localTsap >> 8), (byte) localTsap};
        byte[] called;
        if (remoteTsapBytes != null) {
            called = Protocol.concat(new byte[] {(byte) PARAM_CALLED_TSAP, (byte) remoteTsapBytes.length},
                    remoteTsapBytes);
        } else {
            called = new byte[] {(byte) PARAM_CALLED_TSAP, 2, (byte) (remoteTsap >> 8), (byte) remoteTsap};
        }
        byte[] size = {(byte) PARAM_PDU_SIZE, 1, (byte) tpduSize};
        if (routing) {
            byte[][] tsaps = buildRoutingTsaps(localTsap, subnetId, routingAddress, routingTsap);
            calling = Protocol.concat(new byte[] {(byte) PARAM_CALLING_TSAP, (byte) tsaps[0].length}, tsaps[0]);
            called = Protocol.concat(new byte[] {(byte) PARAM_CALLED_TSAP, (byte) tsaps[1].length}, tsaps[1]);
        }
        byte[] params = Protocol.concat(calling, called, size);
        return Protocol.concat(new byte[] {(byte) (6 + params.length), (byte) COTP_CR, 0, 0, (byte) (srcRef >> 8),
            (byte) srcRef, 0}, params);
    }

    void parseCotpCc(byte[] data) {
        if (data.length < 7) {
            throw new S7ConnectionException("Invalid COTP CC: too short");
        }
        int type = data[1] & 0xFF;
        if (type != COTP_CC) {
            throw new S7ConnectionException(String.format("Expected COTP CC, got 0x%x", type));
        }
        dstRef = (data[4] & 0xFF) << 8 | data[5] & 0xFF;
        int offset = 7;
        while (offset < data.length) {
            if (offset + 2 > data.length) {
                break;
            }
            int code = data[offset] & 0xFF;
            int length = data[offset + 1] & 0xFF;
            if (offset + 2 + length > data.length) {
                break;
            }
            if (code == PARAM_PDU_SIZE) {
                if (length == 1) {
                    int exponent = data[offset + 2] & 0xFF;
                    if (exponent >= 7 && exponent <= 13) {
                        pduSize = 1 << exponent;
                    } else {
                        LOG.warning("Invalid COTP PDU size exponent " + exponent + ", using default");
                    }
                } else if (length == 2) {
                    int raw = (data[offset + 2] & 0xFF) << 8 | data[offset + 3] & 0xFF;
                    if (raw >= 128 && raw <= 8192) {
                        pduSize = raw;
                    } else {
                        LOG.warning("Invalid COTP PDU size " + raw + ", using default");
                    }
                }
            }
            offset += 2 + length;
        }
    }

    /** A COTP data TPDU (last unit, number 0) around {@code data}. */
    public static byte[] buildCotpDt(byte[] data) {
        return Protocol.concat(new byte[] {2, (byte) COTP_DT, (byte) 0x80}, data);
    }

    /**
     * The user data of a COTP data TPDU: a whole S7 PDU only when the TPDU is marked last (bit 0x80 of its third
     * byte).
     */
    public static byte[] parseCotpData(byte[] tpdu) {
        if (tpdu.length < 3) {
            throw new S7ConnectionException("Invalid COTP DT: too short");
        }
        if (tpdu[0] != 2) {
            throw new S7ConnectionException("Invalid COTP DT header length");
        }
        if ((tpdu[2] & 0x7F) != 0) {
            throw new S7ConnectionException("Invalid Class 0 COTP TPDU number");
        }
        if ((tpdu[1] & 0xFF) != COTP_DT) {
            throw new S7ConnectionException(String.format("Expected COTP DT, got 0x%x", tpdu[1] & 0xFF));
        }
        return Protocol.slice(tpdu, 3, tpdu.length - 3);
    }
}
