package io.github.gijzelaerr.s7;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Synchronous client for classic S7 communication (python-snap7's {@code Client}): S7-300/400, and S7-1200/1500 with
 * PUT/GET enabled.
 *
 * <pre>{@code
 * try (Client client = new Client()) {
 *     client.connect("192.168.1.10", 0, 1);
 *     byte[] data = client.dbRead(1, 0, 4);
 * }
 * }</pre>
 *
 * <p>A client is meant to be used by one thread at a time; the heartbeat thread, when enabled, takes the same lock.
 */
public class Client implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(Client.class.getName());

    /** At most this many items go in one multi-variable request. */
    public static final int MAX_VARS = 20;

    /** A listener told about each PLC operation: its name, how long it took and whether it failed. */
    @FunctionalInterface
    public interface OperationListener {
        void onOperation(String operation, Duration duration, boolean error);
    }

    /** One area access of {@link #readMultiVars} or {@link #writeMultiVars}. */
    public record Item(Area area, int dbNumber, int start, int size, byte[] data) {
        /** A read item of {@code size} elements. */
        public static Item read(Area area, int dbNumber, int start, int size) {
            return new Item(area, dbNumber, start, size, null);
        }

        /** A write item. */
        public static Item write(Area area, int dbNumber, int start, byte[] data) {
            return new Item(area, dbNumber, start, data.length, data.clone());
        }
    }

    /**
     * One record of SZL 0x0025, "assignment of process image partitions to OBs" (Siemens, S7-300/S7-400 system status
     * list): the partition number, its usage bits ({@code PPI_use}: bit 0 inputs and bit 1 outputs updated by the
     * system for the OB, bit 2 inputs and bit 3 outputs by SYNC_PI/SYNC_PO in a clock-synchronous interrupt OB) and
     * the OB number. SZL 0x0025 is not a force table: no S7 CPU reports forced bits through an SZL.
     */
    public record ProcessImagePartition(int partition, int usage, int ob) {}

    /** One diagnostic buffer entry; {@code timestamp} is null when its BCD time stamp does not decode. */
    public record DiagnosticEntry(int eventId, LocalDateTime timestamp, String info) {}

    protected IsoTcpConnection connection;
    protected Protocol protocol = new Protocol();
    protected volatile boolean connected;
    protected String host = "";
    protected int port = 102;
    protected int rack;
    protected int slot;
    protected int pduLength = 960;
    protected int localTsap = 0x0100;
    protected int remoteTsap = 0x0102;
    protected byte[] remoteTsapBytes;
    protected int connectionType = 1;
    /** The route of a routed connection, which a reconnect needs too; null for a direct one. */
    private Route route;
    private volatile long execTime;
    private int connectTimeoutMs = 5000;
    private final Object asLock = new Object();
    private java.util.function.BiConsumer<AsyncOp, Throwable> asCallback;
    private CompletableFuture<?> asJob;
    private final Map<Parameter, Integer> params = new HashMap<>();

    private int multiReadMaxGap = 5;
    private boolean useOptimizer = true;
    private int maxParallel = 8;
    /** The parallel jobs the PLC granted on connect. */
    private int grantedParallel = 1;
    private OptimizationPlan optPlan;

    private boolean autoReconnect;
    private int maxRetries = 3;
    private double retryDelay = 1.0;
    private double backoffFactor = 2.0;
    private double maxDelay = 30.0;
    private Runnable onDisconnect;
    private Runnable onReconnect;
    private OperationListener onOperation;
    private RateLimiter rateLimiter = new RateLimiter();
    private final ThreadLocal<Integer> operationDepth = ThreadLocal.withInitial(() -> 0);

    private double heartbeatInterval;
    private Thread heartbeatThread;
    private volatile boolean heartbeatStop;
    private volatile boolean alive;

    protected final ReentrantLock lock = new ReentrantLock();

    private record Route(int[] subnet, int rack, int slot, byte[] address, int timeoutMs) {}

    private record OptimizationPlan(List<Integer> key, List<Optimizer.ReadPacket> packets) {}

    public Client() {
        params.put(Parameter.LOCAL_PORT, 0);
        params.put(Parameter.REMOTE_PORT, 102);
        params.put(Parameter.PING_TIMEOUT, 750);
        params.put(Parameter.SEND_TIMEOUT, 10);
        params.put(Parameter.RECV_TIMEOUT, 5000);
        params.put(Parameter.SRC_REF, 256);
        params.put(Parameter.DST_REF, 0);
        params.put(Parameter.SRC_TSAP, 256);
        params.put(Parameter.PDU_REQUEST, pduLength);
    }

    // ----- configuration ----------------------------------------------------------------------------------------

    /**
     * Reconnects automatically when the connection is lost during an operation: at most {@code maxRetries} times,
     * waiting {@code retryDelay} after the first failure and {@code backoffFactor} times longer after each next one,
     * up to {@code maxDelay}.
     */
    public Client setAutoReconnect(boolean enabled, int maxRetries, Duration retryDelay, double backoffFactor,
            Duration maxDelay) {
        this.autoReconnect = enabled;
        this.maxRetries = maxRetries;
        this.retryDelay = Timeouts.seconds(retryDelay);
        this.backoffFactor = backoffFactor;
        this.maxDelay = Timeouts.seconds(maxDelay);
        return this;
    }

    public Client setAutoReconnect(boolean enabled) {
        this.autoReconnect = enabled;
        return this;
    }

    /** Probes the connection at this interval ({@link Duration#ZERO} disables) from a background thread. */
    public Client setHeartbeatInterval(Duration interval) {
        this.heartbeatInterval = Timeouts.seconds(interval);
        return this;
    }

    /** How long {@link #connect} waits for the TCP connection and its COTP confirmation (5 seconds). */
    public Client setConnectTimeout(Duration timeout) {
        this.connectTimeoutMs = Timeouts.millis(timeout);
        return this;
    }

    /** How long a request waits for its reply (5 seconds), as {@link Parameter#RECV_TIMEOUT}. */
    public Client setReceiveTimeout(Duration timeout) {
        setParam(Parameter.RECV_TIMEOUT, Timeouts.millis(timeout));
        return this;
    }

    /** Limits the outbound request rate. */
    public Client setRateLimiter(RateLimiter limiter) {
        this.rateLimiter = limiter;
        return this;
    }

    public Client setOnDisconnect(Runnable callback) {
        this.onDisconnect = callback;
        return this;
    }

    public Client setOnReconnect(Runnable callback) {
        this.onReconnect = callback;
        return this;
    }

    public Client setOnOperation(OperationListener listener) {
        this.onOperation = listener;
        return this;
    }

    /** Whether {@link #readMultiVars} merges and packs items (experimental, on by default). */
    public Client setUseOptimizer(boolean enabled) {
        this.useOptimizer = enabled;
        return this;
    }

    public boolean isUseOptimizer() {
        return useOptimizer;
    }

    /** The largest gap, in bytes, the optimizer bridges between two items. */
    public Client setMultiReadMaxGap(int bytes) {
        this.multiReadMaxGap = bytes;
        return this;
    }

    /**
     * How many read requests may be in flight at once: 8 unless set. The client asks for it on connect, and never sends
     * more than the PLC grants (an S7-1215C and an S7-1512SP: 3). 1 sends one request at a time, as writes always
     * go.
     */
    public Client setMaxParallel(int requests) {
        if (requests < 1 || requests > 0xFFFF) {
            throw new IllegalArgumentException("1 to 65535 requests can be in flight, got " + requests);
        }
        this.maxParallel = requests;
        return this;
    }

    public int getMaxParallel() {
        return maxParallel;
    }

    /** Sets the address and TSAPs used by the next {@link #connect()}. */
    public void setConnectionParams(String address, int localTsap, int remoteTsap) {
        this.host = address;
        this.localTsap = localTsap;
        this.remoteTsap = remoteTsap;
        this.remoteTsapBytes = null;
    }

    /** Connection type: 1 = PG, 2 = OP, 3 = S7 basic. */
    public void setConnectionType(int connectionType) {
        this.connectionType = connectionType;
    }

    public int getParam(Parameter param) {
        if (!param.clientParameter()) {
            throw new S7Exception("Parameter " + param + " not valid for client");
        }
        if (param == Parameter.SRC_TSAP) {
            return localTsap;
        }
        return params.getOrDefault(param, 0);
    }

    public void setParam(Parameter param, int value) {
        if (param == Parameter.REMOTE_PORT && connected) {
            throw new S7Exception("Cannot change RemotePort while connected");
        }
        if (param == Parameter.PDU_REQUEST) {
            pduLength = value;
        }
        if (param == Parameter.RECV_TIMEOUT) {
            if (value <= 0) {
                throw new IllegalArgumentException(
                        "RecvTimeout must be a positive number of milliseconds, got " + value);
            }
            if (connection != null) {
                connection.setReceiveTimeout(value);
            }
        }
        params.put(param, value);
    }

    private int receiveTimeout() {
        return params.get(Parameter.RECV_TIMEOUT);
    }

    public int getPduLength() {
        return pduLength;
    }

    /** How long the last operation (or the whole last asynchronous job) took ({@code Cli_GetExecTime}). */
    public Duration getExecTime() {
        return Duration.ofNanos(execTime);
    }

    public String getHost() {
        return host;
    }

    /** Whether the client believes it is connected and the socket still looks open. */
    public boolean isConnected() {
        return connected && connection != null && connection.checkConnection();
    }

    /** Whether the last heartbeat succeeded (or, without heartbeat, whether the client is connected). */
    public boolean isAlive() {
        return heartbeatInterval <= 0 ? connected : alive;
    }

    // ----- connection -------------------------------------------------------------------------------------------

    /** Connects to the CPU at {@code rack} and {@code slot} on port 102. */
    public Client connect(String address, int rack, int slot) {
        return connect(address, rack, slot, 102);
    }

    /** Connects to the CPU at {@code rack} and {@code slot}. */
    public Client connect(String address, int rack, int slot, int tcpPort) {
        checkRackSlot(rack, slot);
        this.remoteTsap = connectionType << 8 | rack << 5 | slot;
        this.remoteTsapBytes = null;
        return doConnect(address, rack, slot, tcpPort);
    }

    /** Connects with the TSAPs set by {@link #setConnectionParams}. */
    public Client connect() {
        return doConnect(host, 0, 0, params.get(Parameter.REMOTE_PORT));
    }

    private static void checkRackSlot(int rack, int slot) {
        if (rack < 0 || rack > 7 || slot < 0 || slot > 31) {
            throw new IllegalArgumentException("Rack must be 0-7 and slot 0-31, got " + rack + " and " + slot);
        }
    }

    private IsoTcpConnection openConnection() {
        IsoTcpConnection conn = newConnection(host, port);
        if (route != null) {
            conn.setRouting(route.subnet(), route.rack(), route.slot(), route.address(), connectionType);
            conn.connect(route.timeoutMs());
        } else {
            conn.connect(connectTimeoutMs);
            conn.setReceiveTimeout(receiveTimeout());
        }
        return conn;
    }

    protected IsoTcpConnection newConnection(String address, int tcpPort) {
        return remoteTsapBytes != null
                ? new IsoTcpConnection(address, tcpPort, localTsap, remoteTsapBytes)
                : new IsoTcpConnection(address, tcpPort, localTsap, remoteTsap);
    }

    protected Client doConnect(String address, int rack, int slot, int tcpPort) {
        disconnect();
        this.route = null;
        this.host = address;
        this.port = tcpPort;
        this.rack = rack;
        this.slot = slot;
        params.put(Parameter.REMOTE_PORT, tcpPort);
        try {
            long start = System.nanoTime();
            connection = openConnection();
            protocol = new Protocol();
            setupCommunication();
            connected = true;
            alive = true;
            execTime = System.nanoTime() - start;
            LOG.info("Connected to " + address + ":" + tcpPort + " rack " + rack + " slot " + slot);
            startHeartbeat();
        } catch (RuntimeException e) {
            disconnect();
            if (e instanceof S7Exception) {
                throw e;
            }
            throw new S7ConnectionException("Connection failed: " + e.getMessage(), e);
        }
        return this;
    }

    /**
     * Connects through a gateway CPU to a CPU on another subnet (experimental).
     *
     * @param subnet the S7 subnet ID of the target network, from {@link IsoTcpConnection#parseSubnetId}
     * @param destAddress the target's address on its subnet, from {@link IsoTcpConnection#routingAddress}
     * @param timeout how long connecting and each reply may take
     */
    public Client connectRouted(String address, int routerRack, int routerSlot, int[] subnet, int destRack,
            int destSlot, byte[] destAddress, int tcpPort, Duration timeout) {
        checkRackSlot(routerRack, routerSlot);
        checkRackSlot(destRack, destSlot);
        int timeoutMs = Timeouts.millis(timeout);
        disconnect();
        this.route = new Route(subnet.clone(), destRack, destSlot, destAddress.clone(), timeoutMs);
        this.host = address;
        this.port = tcpPort;
        this.rack = routerRack;
        this.slot = routerSlot;
        params.put(Parameter.REMOTE_PORT, tcpPort);
        this.remoteTsap = connectionType << 8 | routerRack << 5 | routerSlot;
        this.remoteTsapBytes = null;
        try {
            long start = System.nanoTime();
            connection = openConnection();
            protocol = new Protocol();
            setupCommunication();
            connected = true;
            alive = true;
            startHeartbeat();
            execTime = System.nanoTime() - start;
        } catch (RuntimeException e) {
            disconnect();
            if (e instanceof S7Exception) {
                throw e;
            }
            throw new S7ConnectionException("Routed connection failed: " + e.getMessage(), e);
        }
        return this;
    }

    /** Disconnects; safe to call when not connected. */
    public void disconnect() {
        stopHeartbeat();
        if (connection != null) {
            connection.disconnect();
            connection = null;
        }
        connected = false;
        alive = false;
        optPlan = null;
    }

    @Override
    public void close() {
        disconnect();
    }

    private void setupCommunication() {
        byte[] request = protocol.buildSetupCommunicationRequest(maxParallel, maxParallel, pduLength);
        Response response = sendReceive(request, 3, null);
        grantedParallel = 1;
        if (response.parameters != null && response.parameters.pduLength != null) {
            int negotiated = response.parameters.pduLength;
            if (negotiated < 64) {
                LOG.warning("Server negotiated implausible PDU length " + negotiated + ", using minimum 240");
                negotiated = 240;
            }
            pduLength = negotiated;
            params.put(Parameter.PDU_REQUEST, pduLength);
            grantedParallel = Math.max(1,
                    Math.min(response.parameters.maxAmqCaller, response.parameters.maxAmqCallee));
        }
    }

    protected IsoTcpConnection getConnection() {
        if (connection == null) {
            throw new S7ConnectionException("Not connected to PLC");
        }
        return connection;
    }

    private void requireConnected() {
        if (!isConnected()) {
            throw new S7ConnectionException("Not connected to PLC");
        }
    }

    protected void sendData(IsoTcpConnection conn, byte[] request) {
        rateLimiter.acquire();
        conn.sendData(request);
    }

    private void sendData(IsoTcpConnection conn, List<byte[]> requests) {
        if (requests.size() == 1 || rateLimiter.isEnabled()) {
            for (byte[] request : requests) {
                sendData(conn, request);
            }
        } else {
            conn.sendAll(requests);
        }
    }

    /** Receives one PDU; a timeout ends the connection, since a late reply would answer a later request. */
    protected static byte[] receive(IsoTcpConnection conn) {
        try {
            return conn.receiveData();
        } catch (S7TimeoutException e) {
            conn.fail();
            throw e;
        }
    }

    /** Sends a request and returns its parsed reply, skipping up to {@code maxStaleRetries} stale replies. */
    protected Response sendReceive(byte[] request, int maxStaleRetries, boolean[] sent) {
        lock.lock();
        try {
            IsoTcpConnection conn = getConnection();
            sendData(conn, request);
            if (sent != null) {
                sent[0] = true;
            }
            for (int attempt = 0; attempt <= maxStaleRetries; attempt++) {
                byte[] data = receive(conn);
                Response response = protocol.parseResponse(data);
                try {
                    Protocol.validatePduReference(Protocol.u16(request, 4), response.sequence);
                    return response;
                } catch (S7StalePacketException e) {
                    if (attempt < maxStaleRetries) {
                        LOG.warning("Stale packet (attempt " + (attempt + 1) + "/" + maxStaleRetries
                                + "), retrying receive");
                        continue;
                    }
                    throw new S7ProtocolException("Max stale packet retries (" + maxStaleRetries + ") exceeded");
                }
            }
            throw new S7ProtocolException("Failed to receive valid response");
        } finally {
            lock.unlock();
        }
    }

    protected Response sendReceive(byte[] request) {
        return sendReceive(request, 3, null);
    }

    /**
     * Sends a request, reconnecting and sending it again when the connection is lost and auto-reconnect is on. A
     * request that is not {@code replaySafe} (a write) is sent again only when it never left.
     */
    protected Response sendReceiveWithReconnect(Supplier<byte[]> builder, boolean replaySafe) {
        boolean[] sent = {false};
        try {
            return sendReceive(builder.get(), 3, sent);
        } catch (S7ConnectionException e) {
            if (!autoReconnect) {
                throw e;
            }
            LOG.warning("Connection lost during operation: " + e.getMessage());
            doReconnect();
            if (sent[0] && !replaySafe) {
                throw new S7ConnectionException("Connection lost after the request was sent; it may have been "
                        + "carried out, so it was not sent again. The connection has been restored.", e);
            }
            return sendReceive(builder.get(), 3, null);
        }
    }

    private void doReconnect() {
        lock.lock();
        try {
            if (connected && connection != null && connection.checkConnection()) {
                return;
            }
            alive = false;
            runCallback(onDisconnect, "on_disconnect");
            double delay = retryDelay;
            Exception last = null;
            for (int attempt = 1; attempt <= maxRetries; attempt++) {
                if (connection != null) {
                    try {
                        connection.disconnect();
                    } catch (RuntimeException e) {
                        // ignored
                    }
                    connection = null;
                }
                connected = false;
                try {
                    connection = openConnection();
                    protocol = new Protocol();
                    setupCommunication();
                    connected = true;
                    alive = true;
                    LOG.info("Reconnected to " + host + ":" + port);
                    runCallback(onReconnect, "on_reconnect");
                    return;
                } catch (RuntimeException e) {
                    last = e;
                    LOG.warning("Reconnection attempt " + attempt + " failed: " + e.getMessage());
                    if (attempt < maxRetries) {
                        double jitter = ThreadLocalRandom.current().nextDouble(0, delay * 0.1 + Double.MIN_VALUE);
                        sleepSeconds(Math.min(delay + jitter, maxDelay));
                        delay = Math.min(delay * backoffFactor, maxDelay);
                    }
                }
            }
            throw new S7ConnectionException("Reconnection failed after " + maxRetries + " attempts: "
                    + (last == null ? null : last.getMessage()), last);
        } finally {
            lock.unlock();
        }
    }

    private static void runCallback(Runnable callback, String name) {
        if (callback == null) {
            return;
        }
        try {
            callback.run();
        } catch (RuntimeException e) {
            LOG.log(Level.FINE, name + " callback raised an exception", e);
        }
    }

    private static void sleepSeconds(double seconds) {
        try {
            Thread.sleep((long) (seconds * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new S7ConnectionException("Interrupted while reconnecting", e);
        }
    }

    private void startHeartbeat() {
        if (heartbeatInterval <= 0) {
            return;
        }
        heartbeatStop = false;
        alive = true;
        heartbeatThread = new Thread(this::heartbeatLoop, "s7-heartbeat");
        heartbeatThread.setDaemon(true);
        heartbeatThread.start();
    }

    private void stopHeartbeat() {
        heartbeatStop = true;
        Thread thread = heartbeatThread;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
            try {
                thread.join((long) ((heartbeatInterval + 2) * 1000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        heartbeatThread = null;
    }

    private void heartbeatLoop() {
        while (!heartbeatStop) {
            try {
                Thread.sleep((long) (heartbeatInterval * 1000));
            } catch (InterruptedException e) {
                return;
            }
            if (heartbeatStop) {
                return;
            }
            if (!connected) {
                alive = false;
                if (autoReconnect) {
                    try {
                        doReconnect();
                    } catch (S7ConnectionException e) {
                        LOG.warning("Heartbeat reconnection failed");
                    }
                }
                continue;
            }
            lock.lock();
            try {
                if (connected && connection != null) {
                    heartbeatProbe();
                    alive = true;
                }
            } catch (RuntimeException e) {
                LOG.warning("Heartbeat probe failed: " + e.getMessage());
                alive = false;
                connected = false;
                if (autoReconnect) {
                    try {
                        doReconnect();
                    } catch (S7ConnectionException e2) {
                        LOG.warning("Heartbeat reconnection failed");
                    }
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private void heartbeatProbe() {
        try {
            getCpuState();
        } catch (S7PacketLostException | S7StalePacketException e) {
            throw e;
        } catch (S7ProtocolException e) {
            LOG.fine("Heartbeat probe was refused, connection is alive: " + e.getMessage());
        }
    }

    private void instrumented(String operation, Runnable body) {
        this.<Void>instrumented(operation, () -> {
            body.run();
            return null;
        });
    }

    private <T> T instrumented(String operation, Supplier<T> body) {
        int depth = operationDepth.get();
        operationDepth.set(depth + 1);
        long start = System.nanoTime();
        boolean error = true;
        try {
            T result = body.get();
            error = false;
            return result;
        } finally {
            operationDepth.set(depth);
            if (depth == 0 && onOperation != null) {
                try {
                    onOperation.onOperation(operation, Duration.ofNanos(System.nanoTime() - start), error);
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "on_operation callback failed", e);
                }
            }
        }
    }

    // ----- area access ------------------------------------------------------------------------------------------

    int readChunkCount(WordLen wordLen) {
        int count = Math.min(pduLength - 18, 8191) / wordLen.width();
        if (pduLength < 24 || count < 1) {
            throw new S7ProtocolException("Negotiated PDU cannot hold one read element");
        }
        return wordLen == WordLen.BIT ? 1 : count;
    }

    int writeChunkBytes(WordLen wordLen, int size) {
        int width = wordLen.width();
        if (size % width != 0) {
            throw new IllegalArgumentException("Write data length must be a multiple of the element width");
        }
        int chunk = Math.min(pduLength - 35, 8191) / width * width;
        if (chunk < width) {
            throw new S7ProtocolException("Negotiated PDU cannot hold one write element");
        }
        return wordLen == WordLen.BIT ? 1 : chunk;
    }

    static int elementAddressStep(WordLen wordLen) {
        if (wordLen == WordLen.BIT || wordLen == WordLen.TIMER || wordLen == WordLen.COUNTER) {
            return 1;
        }
        return wordLen.width();
    }

    /** Reads {@code size} elements of the area's default word length (bytes; timers and counters for TM, CT). */
    public byte[] readArea(Area area, int dbNumber, int start, int size) {
        return readArea(area, dbNumber, start, size, null);
    }

    /**
     * Reads {@code size} elements, split into as many requests as the PDU needs. BIT values come back one byte
     * each.
     */
    public byte[] readArea(Area area, int dbNumber, int start, int size, WordLen wordLen) {
        return instrumented("read_area", () -> {
            long t0 = System.nanoTime();
            WordLen w = wordLen != null ? wordLen : area.defaultWordLen();
            int maxChunk = readChunkCount(w);
            DataTypes.checkAddressRange(start, w, size);
            int step = elementAddressStep(w);
            List<Supplier<byte[]>> requests = new ArrayList<>();
            for (int offset = 0; offset < size || offset == 0; offset += maxChunk) {
                int chunkStart = start + offset * step;
                int chunk = Math.min(size - offset, maxChunk);
                requests.add(() -> protocol.buildReadRequest(area, dbNumber, chunkStart, w, chunk));
            }
            List<Response> responses = readAll(requests);
            java.io.ByteArrayOutputStream result = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < responses.size(); i++) {
                int chunk = Math.min(size - i * maxChunk, maxChunk);
                byte[] values = protocol.extractReadData(responses.get(i), w, chunk);
                if (responses.size() == 1) {
                    execTime = System.nanoTime() - t0;
                    return values;
                }
                result.writeBytes(values);
            }
            execTime = System.nanoTime() - t0;
            return result.toByteArray();
        });
    }

    /** Writes bytes with the area's default word length. */
    public void writeArea(Area area, int dbNumber, int start, byte[] data) {
        writeArea(area, dbNumber, start, data, null);
    }

    /** Writes data, split into as many requests as the PDU needs. */
    public void writeArea(Area area, int dbNumber, int start, byte[] data, WordLen wordLen) {
        instrumented("write_area", () -> {
            long t0 = System.nanoTime();
            WordLen w = wordLen != null ? wordLen : area.defaultWordLen();
            int maxChunk = writeChunkBytes(w, data.length);
            DataTypes.checkAddressRange(start, w, data.length / w.width());
            if (data.length <= maxChunk) {
                byte[] copy = data.clone();
                Response response = sendReceiveWithReconnect(
                        () -> protocol.buildWriteRequest(area, dbNumber, start, w, copy), false);
                protocol.checkWriteResponse(response);
                execTime = System.nanoTime() - t0;
                return;
            }
            int offset = 0;
            int remaining = data.length;
            while (remaining > 0) {
                int chunk = Math.min(remaining, maxChunk);
                byte[] chunkData = Arrays.copyOfRange(data, offset, offset + chunk);
                int chunkStart = start + offset / w.width() * elementAddressStep(w);
                Response response = sendReceiveWithReconnect(
                        () -> protocol.buildWriteRequest(area, dbNumber, chunkStart, w, chunkData), false);
                protocol.checkWriteResponse(response);
                offset += chunk;
                remaining -= chunk;
            }
            execTime = System.nanoTime() - t0;
        });
    }

    public byte[] dbRead(int dbNumber, int start, int size) {
        return readArea(Area.DB, dbNumber, start, size);
    }

    public void dbWrite(int dbNumber, int start, byte[] data) {
        writeArea(Area.DB, dbNumber, start, data);
    }

    // ----- typed access -----------------------------------------------------------------------------------------

    /**
     * Reads {@code count} values of a single-value {@code struct} format as {@code type}: {@code ">f"} gives
     * {@link Float}s and {@code ">h"} {@link Integer}s, for example. {@code Object.class} takes any value.
     *
     * @throws IllegalArgumentException when the format's values are of another Java type
     */
    public <T> List<T> dbReadArray(int dbNumber, int start, int count, String fmt, Class<T> type) {
        StructFormat f = StructFormat.of(fmt);
        byte[] data = dbRead(dbNumber, start, f.size() * count);
        List<T> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            out.add(Tags.typed("struct format " + fmt, f.unpack(data, i * f.size()), type));
        }
        return out;
    }

    /** Writes values packed with a single-value {@code struct} format such as {@code ">f"}. */
    public <T> void dbWriteArray(int dbNumber, int start, List<T> values, String fmt) {
        StructFormat f = StructFormat.of(fmt);
        byte[] data = new byte[f.size() * values.size()];
        for (int i = 0; i < values.size(); i++) {
            f.pack(data, i * f.size(), values.get(i));
        }
        dbWrite(dbNumber, start, data);
    }

    private static Tag resolve(Tag tag) {
        if (tag.isSymbolic()) {
            throw new UnsupportedOperationException(
                    "Symbolic (LID-based) tag access is not supported by the classic S7 client.");
        }
        return tag;
    }

    /**
     * Reads the value at a PLC4X address such as {@code DB1:10:INT}, as {@link #readTag(Tag, Class)}:
     * {@code int speed = client.readTag("DB1:10:INT", Integer.class)}.
     */
    public <T> T readTag(String address, Class<T> type) {
        return readTag(Tags.parsePlc4x(address, ""), type);
    }

    /**
     * Reads a tag's value as a {@code type}; see {@link Tags} for the Java type of each S7 type. {@code Object.class}
     * takes any value, for a tag whose type is only known when the program runs.
     *
     * @throws IllegalArgumentException when the tag's values are of another Java type
     */
    public <T> T readTag(Tag tag, Class<T> type) {
        return readTag(tag, type, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Reads a tag's value, with STRING and CHAR bytes in {@code encoding}. */
    public <T> T readTag(Tag tag, Class<T> type, java.nio.charset.Charset encoding) {
        return Tags.typed(tag.toString(), readTagValue(tag, encoding), type);
    }

    /**
     * Reads the values of an array tag such as {@code DB1:10:INT[4]}.
     *
     * @throws IllegalArgumentException when the tag is not an array or its values are of another Java type
     */
    public <T> List<T> readTagArray(Tag tag, Class<T> type) {
        List<?> values = Tags.typed(tag.toString(), readTagValue(tag, java.nio.charset.StandardCharsets.ISO_8859_1),
                List.class);
        List<T> out = new ArrayList<>();
        for (Object value : values) {
            out.add(Tags.typed(tag.toString(), value, type));
        }
        return out;
    }

    /** {@link #readTagArray(Tag, Class)} at a PLC4X address. */
    public <T> List<T> readTagArray(String address, Class<T> type) {
        return readTagArray(Tags.parsePlc4x(address, ""), type);
    }

    private Object readTagValue(Tag tag, java.nio.charset.Charset encoding) {
        Tag t = resolve(tag);
        byte[] data = readArea(t.area(), t.dbNumber(), t.byteOffset(), t.size());
        return Tags.decodeTag(t, data, encoding);
    }

    public void writeTag(String address, Object value) {
        writeTag(Tags.parsePlc4x(address, ""), value);
    }

    public void writeTag(Tag tag, Object value) {
        writeTag(tag, value, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Writes a typed value; a BOOL write reads the byte first to keep its other bits. */
    public void writeTag(Tag tag, Object value, java.nio.charset.Charset encoding) {
        Tag t = resolve(tag);
        int size = t.size();
        byte[] buf = new byte[size];
        if (t.datatype().equalsIgnoreCase("BOOL")) {
            byte[] current = readArea(t.area(), t.dbNumber(), t.byteOffset(), size);
            System.arraycopy(current, 0, buf, 0, Math.min(size, current.length));
        }
        Tags.encodeTag(t, buf, value, encoding);
        writeArea(t.area(), t.dbNumber(), t.byteOffset(), buf);
    }

    /** Reads several tags in as few requests as possible; {@link Tags#parseTag} makes a tag of an address. */
    public List<Object> readTags(List<Tag> tags) {
        return readTags(tags, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    public List<Object> readTags(List<Tag> tags, java.nio.charset.Charset encoding) {
        List<Tag> resolved = List.copyOf(tags);
        resolved.forEach(Client::resolve);
        List<Item> items = new ArrayList<>();
        for (Tag t : resolved) {
            items.add(new Item(t.area(), t.dbNumber(), t.byteOffset(), t.size(), null));
        }
        List<byte[]> data = readMultiVars(items);
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < resolved.size(); i++) {
            out.add(Tags.decodeTag(resolved.get(i), data.get(i), encoding));
        }
        return out;
    }

    public boolean dbReadBool(int dbNumber, int byteOffset, int bitOffset) {
        Util.checkBitIndex(bitOffset);
        return Util.getBool(dbRead(dbNumber, byteOffset, 1), 0, bitOffset);
    }

    /** Writes one bit, keeping the other bits of its byte (read, modify, write). */
    public void dbWriteBool(int dbNumber, int byteOffset, int bitOffset, boolean value) {
        Util.checkBitIndex(bitOffset);
        byte[] data = dbRead(dbNumber, byteOffset, 1);
        Util.setBool(data, 0, bitOffset, value);
        dbWrite(dbNumber, byteOffset, data);
    }

    public int dbReadByte(int dbNumber, int offset) {
        return dbRead(dbNumber, offset, 1)[0] & 0xFF;
    }

    public void dbWriteByte(int dbNumber, int offset, int value) {
        dbWrite(dbNumber, offset, Util.setByte(new byte[1], 0, value));
    }

    public int dbReadInt(int dbNumber, int offset) {
        return Util.getInt(dbRead(dbNumber, offset, 2), 0);
    }

    public void dbWriteInt(int dbNumber, int offset, int value) {
        dbWrite(dbNumber, offset, Util.setInt(new byte[2], 0, value));
    }

    public int dbReadUint(int dbNumber, int offset) {
        return Util.getUint(dbRead(dbNumber, offset, 2), 0);
    }

    public void dbWriteUint(int dbNumber, int offset, int value) {
        dbWrite(dbNumber, offset, Util.setUint(new byte[2], 0, value));
    }

    public int dbReadWord(int dbNumber, int offset) {
        return Util.getWord(dbRead(dbNumber, offset, 2), 0);
    }

    public void dbWriteWord(int dbNumber, int offset, int value) {
        dbWrite(dbNumber, offset, Util.setWord(new byte[2], 0, value));
    }

    public int dbReadDint(int dbNumber, int offset) {
        return Util.getDint(dbRead(dbNumber, offset, 4), 0);
    }

    public void dbWriteDint(int dbNumber, int offset, long value) {
        dbWrite(dbNumber, offset, Util.setDint(new byte[4], 0, value));
    }

    public long dbReadUdint(int dbNumber, int offset) {
        return Util.getUdint(dbRead(dbNumber, offset, 4), 0);
    }

    public void dbWriteUdint(int dbNumber, int offset, long value) {
        dbWrite(dbNumber, offset, Util.setUdint(new byte[4], 0, value));
    }

    public long dbReadDword(int dbNumber, int offset) {
        return Util.getDword(dbRead(dbNumber, offset, 4), 0);
    }

    public void dbWriteDword(int dbNumber, int offset, long value) {
        dbWrite(dbNumber, offset, Util.setDword(new byte[4], 0, value));
    }

    public float dbReadReal(int dbNumber, int offset) {
        return Util.getReal(dbRead(dbNumber, offset, 4), 0);
    }

    public void dbWriteReal(int dbNumber, int offset, double value) {
        dbWrite(dbNumber, offset, Util.setReal(new byte[4], 0, value));
    }

    public double dbReadLreal(int dbNumber, int offset) {
        return Util.getLreal(dbRead(dbNumber, offset, 8), 0);
    }

    public void dbWriteLreal(int dbNumber, int offset, double value) {
        dbWrite(dbNumber, offset, Util.setLreal(new byte[8], 0, value));
    }

    /** Reads an S7 STRING: its 2-byte header first, then the whole string. */
    public String dbReadString(int dbNumber, int offset) {
        int maxLength = dbRead(dbNumber, offset, 2)[0] & 0xFF;
        return Util.getString(dbRead(dbNumber, offset, 2 + maxLength), 0);
    }

    public void dbWriteString(int dbNumber, int offset, String value) {
        dbWriteString(dbNumber, offset, value, 254);
    }

    public void dbWriteString(int dbNumber, int offset, String value, int maxLength) {
        byte[] data = new byte[2 + maxLength];
        Util.setString(data, 0, value, maxLength);
        dbWrite(dbNumber, offset, data);
    }

    /** Reads an S7 WSTRING: its 4-byte header first, then the whole string. */
    public String dbReadWstring(int dbNumber, int offset) {
        byte[] header = dbRead(dbNumber, offset, 4);
        int maxLength = (header[0] & 0xFF) << 8 | header[1] & 0xFF;
        return Util.getWstring(dbRead(dbNumber, offset, 4 + maxLength * 2), 0);
    }

    public void dbWriteWstring(int dbNumber, int offset, String value) {
        dbWriteWstring(dbNumber, offset, value, 254);
    }

    public void dbWriteWstring(int dbNumber, int offset, String value, int maxLength) {
        byte[] data = new byte[4 + maxLength * 2];
        Util.setWstring(data, 0, value, maxLength);
        dbWrite(dbNumber, offset, data);
    }

    /** The whole DB; with {@code size} 0 the size comes from the block info (MC7 size, or 65536). */
    public byte[] dbGet(int dbNumber, int size) {
        if (size <= 0) {
            BlockInfo info = getBlockInfo(Block.DB, dbNumber);
            size = info.mc7Size() > 0 ? info.mc7Size() : 65536;
        }
        try {
            return dbRead(dbNumber, 0, size);
        } catch (S7Exception e) {
            throw new S7Exception("db_get failed for DB" + dbNumber + " with auto-detected size " + size
                    + ". Some PLCs (e.g. S7-1200) report incorrect MC7Size in block info. Try passing the actual DB "
                    + "size explicitly", e.errorCodeOrNull(), e);
        }
    }

    /** Fills a DB with one byte value; with {@code size} 0 the size comes from the block info. */
    public void dbFill(int dbNumber, int filler, int size) {
        if (size <= 0) {
            BlockInfo info = getBlockInfo(Block.DB, dbNumber);
            size = info.mc7Size() > 0 ? info.mc7Size() : 65536;
        }
        byte[] data = new byte[size];
        Arrays.fill(data, (byte) filler);
        try {
            dbWrite(dbNumber, 0, data);
        } catch (S7Exception e) {
            throw new S7Exception("db_fill failed for DB" + dbNumber + " with auto-detected size " + size
                    + ". Some PLCs (e.g. S7-1200) report incorrect MC7Size in block info. Try passing the actual DB "
                    + "size explicitly", e.errorCodeOrNull(), e);
        }
    }

    public byte[] abRead(int start, int size) {
        return readArea(Area.PA, 0, start, size);
    }

    public void abWrite(int start, byte[] data) {
        writeArea(Area.PA, 0, start, data);
    }

    public byte[] ebRead(int start, int size) {
        return readArea(Area.PE, 0, start, size);
    }

    public void ebWrite(int start, byte[] data) {
        writeArea(Area.PE, 0, start, data);
    }

    public byte[] mbRead(int start, int size) {
        return readArea(Area.MK, 0, start, size);
    }

    public void mbWrite(int start, byte[] data) {
        writeArea(Area.MK, 0, start, data);
    }

    /** Reads {@code size} timers (two bytes each). */
    public byte[] tmRead(int start, int size) {
        return readArea(Area.TM, 0, start, size);
    }

    /** Writes timers from number {@code start}, two bytes each. */
    public void tmWrite(int start, byte[] data) {
        writeArea(Area.TM, 0, start, data);
    }

    /** Reads {@code size} counters (two bytes each). */
    public byte[] ctRead(int start, int size) {
        return readArea(Area.CT, 0, start, size);
    }

    /** Writes counters from number {@code start}, two bytes each. */
    public void ctWrite(int start, byte[] data) {
        writeArea(Area.CT, 0, start, data);
    }

    // ----- multi-variable access --------------------------------------------------------------------------------

    private static void checkItemRange(Area area, int start, int count, WordLen wordLen) {
        DataTypes.checkAddressRange(start, wordLen != null ? wordLen : area.defaultWordLen(), count);
    }

    /**
     * Reads several ranges in as few requests as possible; byte-area items go through the optimizer when there are
     * two or more and it is enabled, counter and timer items are read on their own. Results come back in item
     * order.
     */
    public List<byte[]> readMultiVars(List<Item> items) {
        return instrumented("read_multi_vars", () -> {
            List<byte[]> results = new ArrayList<>();
            if (items.isEmpty()) {
                return results;
            }
            List<Integer> byteIndices = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                Area a = items.get(i).area();
                if (a != Area.CT && a != Area.TM) {
                    byteIndices.add(i);
                }
            }
            boolean optimized = byteIndices.size() > 1 && useOptimizer;
            Set<Integer> byteSet = optimized ? new HashSet<>(byteIndices) : Set.of();
            for (int i = 0; i < items.size(); i++) {
                Item it = items.get(i);
                checkItemRange(it.area(), it.start(), it.size(), byteSet.contains(i) ? WordLen.BYTE : null);
            }
            if (!optimized) {
                for (Item it : items) {
                    results.add(readArea(it.area(), it.dbNumber(), it.start(), it.size()));
                }
                return results;
            }
            List<Item> byteItems = new ArrayList<>();
            for (int i : byteIndices) {
                byteItems.add(items.get(i));
            }
            List<byte[]> byteResults = readMultiVarsOptimized(byteItems);
            int next = 0;
            for (int i = 0; i < items.size(); i++) {
                Item it = items.get(i);
                if (byteSet.contains(i)) {
                    results.add(byteResults.get(next++));
                } else {
                    results.add(readArea(it.area(), it.dbNumber(), it.start(), it.size()));
                }
            }
            return results;
        });
    }

    private List<byte[]> readMultiVarsOptimized(List<Item> items) {
        List<Optimizer.ReadItem> readItems = new ArrayList<>();
        List<Integer> key = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            readItems.add(new Optimizer.ReadItem(it.area().code(), it.dbNumber(), it.start(), 0, it.size(), i));
            key.addAll(List.of(it.area().code(), it.dbNumber(), it.start(), it.size()));
        }
        List<Optimizer.ReadPacket> packets;
        if (optPlan != null && optPlan.key().equals(key)) {
            packets = optPlan.packets();
        } else {
            List<Optimizer.ReadItem> sorted = Optimizer.sortItems(readItems);
            List<Optimizer.ReadBlock> blocks = Optimizer.mergeItems(sorted, multiReadMaxGap,
                    Math.max(1, pduLength - 18));
            packets = Optimizer.packetize(blocks, pduLength, MAX_VARS);
            optPlan = new OptimizationPlan(key, packets);
        }
        List<Optimizer.ReadPacket> working = Optimizer.deepCopy(packets);
        // Build every request before reading anything, so an address that does not fit is rejected
        // before the first request is sent.
        List<Optimizer.ReadPacket> multi = new ArrayList<>();
        List<Optimizer.ReadPacket> single = new ArrayList<>();
        for (Optimizer.ReadPacket packet : working) {
            int first = packet.blocks.get(0).byteLength;
            if (packet.blocks.size() == 1 && (first == 0 || first > readChunkCount(WordLen.BYTE))) {
                single.add(packet); // nothing to read, or more than one reply holds
            } else {
                protocol.buildMultiReadRequest(specs(packet));
                multi.add(packet);
            }
        }
        for (Optimizer.ReadPacket packet : single) {
            Optimizer.ReadBlock b = packet.blocks.get(0);
            Area area = b.area == 0x81 || b.area == 0x82 || b.area == 0x83 || b.area == 0x84 || b.area == 0x1C
                    || b.area == 0x1D ? Area.fromCode(b.area) : Area.DB;
            b.buffer = readArea(area, b.dbNumber, b.startOffset, b.byteLength);
        }
        if (!multi.isEmpty()) {
            List<Supplier<byte[]>> requests = new ArrayList<>();
            for (Optimizer.ReadPacket packet : multi) {
                List<int[]> specs = specs(packet);
                requests.add(() -> protocol.buildMultiReadRequest(specs));
            }
            List<Response> responses = readAll(requests);
            for (int i = 0; i < multi.size(); i++) {
                List<Optimizer.ReadBlock> blocks = multi.get(i).blocks;
                List<byte[]> data = protocol.extractMultiReadData(responses.get(i), blocks.size());
                for (int j = 0; j < blocks.size(); j++) {
                    blocks.get(j).buffer = data.get(j);
                }
            }
        }
        return Optimizer.extractResults(working, items.size());
    }

    private static List<int[]> specs(Optimizer.ReadPacket packet) {
        List<int[]> specs = new ArrayList<>();
        for (Optimizer.ReadBlock b : packet.blocks) {
            specs.add(new int[] {b.area, b.dbNumber, b.startOffset, b.byteLength});
        }
        return specs;
    }

    /**
     * The responses to read requests, in the order of the requests. As many are in flight at once as the PLC granted;
     * when the connection is lost and auto-reconnect is on, they are read again one at a time.
     */
    private List<Response> readAll(List<Supplier<byte[]>> requests) {
        int window = Math.min(maxParallel, grantedParallel);
        if (window > 1 && requests.size() > 1) {
            try {
                return readParallel(requests, window);
            } catch (S7ConnectionException e) {
                if (!autoReconnect) {
                    throw e;
                }
                LOG.warning("Connection lost during parallel read: " + e.getMessage());
                doReconnect();
            }
        }
        List<Response> responses = new ArrayList<>();
        for (Supplier<byte[]> request : requests) {
            responses.add(sendReceiveWithReconnect(request, true));
        }
        return responses;
    }

    /** Keeps up to {@code window} requests in flight and collects their replies by PDU reference. */
    private List<Response> readParallel(List<Supplier<byte[]>> requests, int window) {
        lock.lock();
        try {
            IsoTcpConnection conn = getConnection();
            Map<Integer, Integer> pending = new HashMap<>();
            Response[] results = new Response[requests.size()];
            int next = 0;
            int unexpected = 0;
            int refusedAt = 0;
            S7ProtocolException refused = null;
            while (true) {
                List<byte[]> burst = new ArrayList<>();
                while (refused == null && next < results.length && pending.size() < window) {
                    byte[] request = requests.get(next).get();
                    pending.put(Protocol.u16(request, 4), next++);
                    burst.add(request);
                }
                if (!burst.isEmpty()) {
                    sendData(conn, burst);
                }
                if (pending.isEmpty()) {
                    break;
                }
                byte[] pdu = receive(conn);
                Integer index = pdu.length < 6 ? null : pending.remove(Protocol.u16(pdu, 4));
                if (index == null) {
                    if (++unexpected > 3) {
                        conn.fail();
                        throw new S7ConnectionException("The PLC keeps answering requests that were not sent");
                    }
                    LOG.warning("Discarding an unexpected response");
                    continue;
                }
                unexpected = 0;
                try {
                    results[index] = protocol.parseResponse(pdu);
                } catch (S7ProtocolException e) {
                    // receive the other replies first, or they would answer later requests
                    if (refused == null || index < refusedAt) {
                        refused = e;
                        refusedAt = index;
                    }
                }
            }
            if (refused != null) {
                throw refused;
            }
            return Arrays.asList(results);
        } finally {
            lock.unlock();
        }
    }

    /** Writes several items, each with its own request (at most {@link #MAX_VARS}). */
    public void writeMultiVars(List<Item> items) {
        instrumented("write_multi_vars", () -> {
            if (items.size() > MAX_VARS) {
                throw new IllegalArgumentException(
                        "Too many items: " + items.size() + " exceeds MAX_VARS (" + MAX_VARS + ")");
            }
            for (Item it : items) {
                WordLen w = it.area().defaultWordLen();
                DataTypes.checkAddressRange(it.start(), w, (it.data().length + w.width() - 1) / w.width());
            }
            for (Item it : items) {
                writeArea(it.area(), it.dbNumber(), it.start(), it.data());
            }
        });
    }

    // ----- blocks -----------------------------------------------------------------------------------------------

    private void checkDataReturnCode(Response response, String what) {
        int code = response.data != null ? response.data.returnCodeOr(0xFF) : 0xFF;
        if (code != 0xFF) {
            throw new S7ProtocolException(String.format("%s failed: %s (0x%02x)", what,
                    ErrorCodes.returnCodeDescription(code), code), code);
        }
    }

    /** The block counts by type. */
    public BlocksList listBlocks() {
        requireConnected();
        Response response = sendReceive(protocol.buildListBlocksRequest());
        protocol.checkUserDataResponse(response, Protocol.GROUP_BLOCK_INFO, Protocol.SUB_LIST_ALL, false);
        checkDataReturnCode(response, "List blocks");
        return protocol.parseListBlocks(response);
    }

    /** The numbers of the blocks of one type (at most {@code maxCount}), following fragmented replies. */
    public List<Integer> listBlocksOfType(Block blockType, int maxCount) {
        requireConnected();
        Response response = sendReceive(protocol.buildListBlocksOfTypeRequest(blockType.code()));
        protocol.checkUserDataResponse(response, Protocol.GROUP_BLOCK_INFO, Protocol.SUB_LIST_BLOCKS_OF_TYPE, false);
        checkDataReturnCode(response, "List blocks of type");
        byte[] accumulated = collectFragments(response, Protocol.GROUP_BLOCK_INFO, Protocol.SUB_LIST_BLOCKS_OF_TYPE,
                false);
        List<Integer> numbers = Protocol.blockNumbers(accumulated);
        return new ArrayList<>(numbers.subList(0, Math.min(Math.max(maxCount, 0), numbers.size())));
    }

    /** The data of the first reply and every follow-up fragment (at most 100). */
    private byte[] collectFragments(Response first, int group, int subfunction, boolean szl) {
        java.io.ByteArrayOutputStream accumulated = new java.io.ByteArrayOutputStream();
        byte[] firstData = first.payload();
        if (szl) {
            if (firstData.length >= 4) {
                accumulated.write(firstData, 4, firstData.length - 4);
            }
        } else {
            accumulated.writeBytes(firstData);
        }
        Response.Parameters p = first.parameters;
        int lastDataUnit = p != null && p.userData ? p.lastDataUnit : 0;
        int sequenceNumber = p != null && p.userData ? p.sequenceNumber : 0;
        Integer dataUnitReference = p != null && p.userData ? p.dataUnitReference : null;
        int g = p != null && p.userData ? p.group : group;
        int s = p != null && p.userData ? p.subfunction : subfunction;
        for (int i = 0; i < 100 && lastDataUnit != 0; i++) {
            Response response = sendReceive(protocol.buildUserDataFollowupRequest(g, s, sequenceNumber));
            protocol.checkUserDataResponse(response, group, subfunction, false);
            checkDataReturnCode(response, "Read of a further fragment");
            accumulated.writeBytes(response.payload());
            Protocol.checkDataUnitReference(response.parameters, dataUnitReference);
            Response.Parameters q = response.parameters;
            lastDataUnit = q != null && q.userData ? q.lastDataUnit : 0;
            sequenceNumber = q != null && q.userData ? q.sequenceNumber : 0;
        }
        if (lastDataUnit != 0) {
            throw new S7ProtocolException("The reply has more than 100 fragments");
        }
        return accumulated.toByteArray();
    }

    /** A block's metadata. */
    public BlockInfo getBlockInfo(Block blockType, int number) {
        requireConnected();
        Response response = sendReceive(protocol.buildGetBlockInfoRequest(blockType.code(), number));
        protocol.checkUserDataResponse(response, Protocol.GROUP_BLOCK_INFO, Protocol.SUB_BLOCK_INFO, false);
        checkDataReturnCode(response, "Get block info");
        return protocol.parseGetBlockInfo(response);
    }

    /**
     * The block info of a whole block as {@link #fullUpload} returns it, without a PLC (native Snap7's
     * {@code Cli_GetPgBlockInfo}): the 36-byte compact header, whose load size must equal the block's length, the MC7
     * code and the 56-byte footer with the author, family and name (8 bytes each). The block type and sub block type
     * are both the header's sub-block type (0x0A for a DB), as Snap7 reports it; the checksum and version are 0, as
     * Snap7 leaves them; the dates are the header's raw six bytes.
     *
     * @throws S7ProtocolException when the bytes are not a whole block
     */
    public BlockInfo getPgBlockInfo(byte[] data) {
        return pgBlockInfo(data);
    }

    /** {@link #getPgBlockInfo}, without a client. */
    public static BlockInfo pgBlockInfo(byte[] data) {
        if (data.length < 36) {
            throw new S7ProtocolException("A block has a 36-byte header: " + data.length + " bytes");
        }
        long load = Protocol.u32(data, 8);
        if (load != data.length) {
            throw new S7ProtocolException("Block header gives a load size of " + load + " for " + data.length + " bytes");
        }
        int mc7 = Protocol.u16(data, 34);
        if (36 + mc7 + 56 > data.length) {
            throw new S7ProtocolException("MC7 code of " + mc7 + " bytes leaves no room for the footer");
        }
        int footer = data.length - 56;
        int subType = data[5] & 0xFF;
        return new BlockInfo(subType, Protocol.u16(data, 6), data[4] & 0xFF, data[3] & 0xFF, mc7, data.length,
                Protocol.u16(data, 32), Protocol.u16(data, 28), 0, 0, Arrays.copyOfRange(data, 16, 22),
                Arrays.copyOfRange(data, 22, 28), Arrays.copyOfRange(data, footer + 20, footer + 28),
                Arrays.copyOfRange(data, footer + 28, footer + 36), Arrays.copyOfRange(data, footer + 36, footer + 44),
                subType);
    }

    /**
     * Uploads DB {@code blockNum}'s MC7 code: as many bytes after the 36-byte block header as the header declares (a
     * footer follows them), as python-snap7's {@code upload} returns it.
     */
    public byte[] upload(int blockNum) {
        return instrumented("upload", () -> {
            requireConnected();
            return mc7Code(doUpload(0x41, blockNum, true));
        });
    }

    /** The MC7 code of an uploaded block: the bytes after its 36-byte header, as many as the header declares. */
    static byte[] mc7Code(byte[] block) {
        if (block.length < 36) {
            throw new S7ProtocolException("Uploaded block is shorter than its 36-byte header: " + block.length + " bytes");
        }
        int size = Protocol.u16(block, 34);
        if (36 + size > block.length) {
            throw new S7ProtocolException(
                    "Uploaded block declares " + size + " bytes of MC7 code but holds " + (block.length - 36));
        }
        return Arrays.copyOfRange(block, 36, 36 + size);
    }

    /** Uploads a whole block, header included. */
    public byte[] fullUpload(Block blockType, int blockNum) {
        requireConnected();
        return doUpload(blockType.code(), blockNum, true);
    }

    private byte[] doUpload(int blockType, int blockNum, boolean includeHeader) {
        Response response = sendReceive(protocol.buildStartUploadRequest(blockType, blockNum));
        int uploadId = protocol.parseStartUploadResponse(response)[0];
        java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
        boolean done = false;
        for (int i = 0; i < 1000; i++) {
            Response fragment = sendReceive(protocol.buildUploadRequest(uploadId));
            Protocol.UploadFragment f = protocol.parseUploadFragment(fragment, i == 0, includeHeader);
            data.writeBytes(f.payload());
            if (f.last()) {
                done = true;
                break;
            }
        }
        if (!done) {
            throw new S7ProtocolException("Upload response exceeded fragment limit");
        }
        protocol.checkEndUploadResponse(sendReceive(protocol.buildEndUploadRequest(uploadId)));
        return data.toByteArray();
    }

    /**
     * Downloads a block as a DB; {@code blockNum} -1 takes the number from the block's bytes 6-7. The PLC drives the
     * transfer; a failure after it started closes the connection.
     */
    public void download(byte[] data, int blockNum) {
        instrumented("download", () -> {
            requireConnected();
            int number = blockNum;
            if (number == -1) {
                number = data.length >= 8 ? Protocol.u16(data, 6) : 1;
            }
            lock.lock();
            try {
                IsoTcpConnection conn = getConnection();
                Response response = sendReceive(protocol.buildDownloadRequest(0x41, number, data));
                if (response.rawParameters == null || response.rawParameters.length != 1
                        || response.rawParameters[0] != Protocol.REQUEST_DOWNLOAD) {
                    throw new S7ProtocolException("Invalid request-download acknowledgement");
                }
                try {
                    int offset = 0;
                    int maxSlice = pduLength - 18;
                    if (maxSlice <= 0) {
                        throw new S7ProtocolException("Negotiated PDU is too small for download");
                    }
                    boolean done = false;
                    for (int i = 0; i < 1000; i++) {
                        int sequence = Protocol.parseDownloadServiceRequest(receive(conn), Protocol.DOWNLOAD_BLOCK,
                                number);
                        int end = Math.min(data.length, offset + maxSlice);
                        byte[] fragment = Arrays.copyOfRange(data, Math.min(offset, data.length), end);
                        offset += fragment.length;
                        boolean last = offset == data.length;
                        sendData(conn, Protocol.buildDownloadFragmentResponse(sequence, last, fragment));
                        if (last) {
                            done = true;
                            break;
                        }
                    }
                    if (!done) {
                        throw new S7ProtocolException("Download exceeded fragment limit");
                    }
                    int sequence = Protocol.parseDownloadServiceRequest(receive(conn), Protocol.DOWNLOAD_ENDED, number);
                    sendData(conn, Protocol.buildDownloadEndedResponse(sequence));
                } catch (RuntimeException e) {
                    LOG.warning("Download failed after the PLC started it; closing the connection");
                    conn.disconnect();
                    connected = false;
                    throw e;
                }
            } finally {
                lock.unlock();
            }
        });
    }

    /** Deletes a block (PI service {@code _DELE}). */
    public void delete(Block blockType, int blockNum) {
        requireConnected();
        Response response = sendReceive(protocol.buildDeleteBlockRequest(blockType.code(), blockNum));
        protocol.checkControlResponse(response);
    }

    // ----- CPU control ------------------------------------------------------------------------------------------

    private void control(String operation) {
        Response response = sendReceive(protocol.buildPlcControlRequest(operation));
        protocol.checkControlResponse(response);
    }

    /** {@link #control} for an operation that may take longer than another request. */
    private void control(String operation, Duration timeout) {
        int timeoutMs = Timeouts.millis(timeout);
        lock.lock();
        try {
            IsoTcpConnection conn = getConnection();
            int before = conn.timeoutMs();
            conn.setReceiveTimeout(timeoutMs);
            try {
                control(operation);
            } finally {
                conn.setReceiveTimeout(before);
            }
        } finally {
            lock.unlock();
        }
    }

    public void plcStop() {
        control("stop");
    }

    public void plcHotStart() {
        control("hot_start");
    }

    public void plcColdStart() {
        control("cold_start");
    }

    /** Compresses the PLC memory, waiting at most {@code timeout} for the PLC to finish. */
    public void compress(Duration timeout) {
        requireConnected();
        control("compress", timeout);
    }

    /** Copies RAM to ROM, waiting at most {@code timeout} for the PLC to finish. */
    public void copyRamToRom(Duration timeout) {
        requireConnected();
        control("copy_ram_to_rom", timeout);
    }

    /** The CPU state (SZL 0x0424). */
    public CpuState getCpuState() {
        return Szl.cpuState(readSzl(0x0424, 0).payload());
    }

    public LocalDateTime getPlcDateTime() {
        requireConnected();
        Response response = sendReceive(protocol.buildGetClockRequest());
        protocol.checkUserDataResponse(response, Protocol.GROUP_TIME, Protocol.SUB_GET_CLOCK, false);
        return protocol.parseGetClockResponse(response);
    }

    public void setPlcDateTime(LocalDateTime dt) {
        requireConnected();
        Response response = sendReceive(protocol.buildSetClockRequest(dt));
        protocol.checkUserDataResponse(response, Protocol.GROUP_TIME, Protocol.SUB_SET_CLOCK, true);
    }

    public void setPlcSystemDateTime() {
        requireConnected();
        setPlcDateTime(LocalDateTime.now());
    }

    // ----- SZL and identification -------------------------------------------------------------------------------

    /** Reads an SZL partial list, following fragmented replies. */
    public Szl readSzl(int szlId, int index) {
        requireConnected();
        Response response = sendReceive(protocol.buildReadSzlRequest(szlId, index));
        protocol.checkUserDataResponse(response, Protocol.GROUP_SZL, Protocol.SUB_READ_SZL, false);
        checkDataReturnCode(response, "Read SZL");
        byte[] data = collectFragments(response, Protocol.GROUP_SZL, Protocol.SUB_READ_SZL, true);
        return new Szl(data.length, 1, Arrays.copyOf(data, Math.min(data.length, Szl.MAX_DATA)));
    }

    /**
     * The SZL IDs the CPU offers (SZL 0x0000), two big-endian bytes each, without the SZL header, as python-snap7's
     * {@code read_szl_list} returns them.
     */
    public byte[] readSzlList() {
        return szlListIds(readSzl(0x0000, 0).payload());
    }

    /** The IDs of an SZL 0x0000 reply: after the header (record length 2, record count), as many as it announces. */
    static byte[] szlListIds(byte[] data) {
        if (data.length < 4) {
            throw new S7ProtocolException("SZL 0x0000 reply too short for its header: " + data.length + " bytes");
        }
        int recordLength = Protocol.u16(data, 0);
        int count = Protocol.u16(data, 2);
        if (recordLength != 2) {
            throw new S7ProtocolException("SZL 0x0000 record length is " + recordLength + ", expected 2");
        }
        if (data.length < 4 + 2 * count) {
            throw new S7ProtocolException("SZL 0x0000 announces " + count + " IDs but holds " + (data.length - 4) / 2);
        }
        return Arrays.copyOfRange(data, 4, 4 + 2 * count);
    }

    public Szl.CpuInfo getCpuInfo() {
        requireConnected();
        return Szl.cpuInfo(readSzl(0x001C, 0).payload());
    }

    public Szl.CpInfo getCpInfo() {
        requireConnected();
        return Szl.cpInfo(readSzl(0x0131, 0x0001).payload());
    }

    public Szl.OrderCode getOrderCode() {
        requireConnected();
        return Szl.orderCode(readSzl(0x0011, 0).payload());
    }

    public Szl.Protection getProtection() {
        requireConnected();
        return Szl.protection(readSzl(0x0232, 0x0004).payload());
    }

    /** The diagnostic buffer, newest first (experimental). */
    public List<DiagnosticEntry> readDiagnosticBuffer() {
        return parseDiagnosticBuffer(Szl.diagnosticBufferRecords(readSzl(0x00A0, 0).payload()));
    }

    static List<DiagnosticEntry> parseDiagnosticBuffer(byte[] raw) {
        List<DiagnosticEntry> entries = new ArrayList<>();
        for (int offset = 0; offset + 20 <= raw.length; offset += 20) {
            LocalDateTime ts;
            try {
                ts = bcdTimestamp(raw, offset + 12);
            } catch (RuntimeException e) {
                ts = null;
            }
            entries.add(new DiagnosticEntry(Protocol.u16(raw, offset), ts, Hex.encode(raw, offset + 2, 10)));
        }
        return entries;
    }

    private static LocalDateTime bcdTimestamp(byte[] d, int o) {
        int year = bcd(d[o]);
        year += year < 90 ? 2000 : 1900;
        return LocalDateTime.of(year, bcd(d[o + 1]), bcd(d[o + 2]), bcd(d[o + 3]), bcd(d[o + 4]), bcd(d[o + 5]));
    }

    private static int bcd(byte b) {
        return ((b & 0xFF) >> 4) * 10 + (b & 0x0F);
    }

    // ----- force ------------------------------------------------------------------------------------------------

    private static void checkForce(Area area, int bit, String what) {
        if (area != Area.PE && area != Area.PA) {
            throw new IllegalArgumentException(what + " is only supported for PE (inputs) and PA (outputs), got "
                    + area);
        }
        if (bit < 0 || bit > 7) {
            throw new IllegalArgumentException("Bit must be 0-7, got " + bit);
        }
    }

    /** Sets or clears one process-image bit by read-modify-write (not the CPU force table). */
    public void forceBit(Area area, int byteOffset, int bit, boolean value) {
        checkForce(area, bit, "Force");
        byte[] current = readArea(area, 0, byteOffset, 1);
        current[0] = (byte) (value ? current[0] | 1 << bit : current[0] & ~(1 << bit));
        writeArea(area, 0, byteOffset, current);
    }

    /** Clears one process-image bit. */
    public void cancelForce(Area area, int byteOffset, int bit) {
        checkForce(area, bit, "Cancel force");
        byte[] current = readArea(area, 0, byteOffset, 1);
        current[0] = (byte) (current[0] & ~(1 << bit));
        writeArea(area, 0, byteOffset, current);
    }

    /**
     * Which process image partitions are assigned to which OBs (SZL 0x0025), as python-snap7's
     * {@code read_process_image_partitions} reads them. S7-300/S7-400 CPUs answer it; S7-1200/S7-1500 CPUs refuse it
     * ({@link S7ProtocolException}).
     */
    public List<ProcessImagePartition> readProcessImagePartitions() {
        return Szl.processImagePartitions(readSzl(0x0025, 0).payload());
    }

    /** The process image partitions assigned to one OB (SZL 0x0225). */
    public List<ProcessImagePartition> readProcessImagePartitions(int ob) {
        if (ob < 0 || ob > 0xFFFF) {
            throw new IllegalArgumentException("OB number " + ob + " is out of range");
        }
        return Szl.processImagePartitions(readSzl(0x0225, ob).payload());
    }

    // ----- passwords and raw exchange ---------------------------------------------------------------------------

    /** Unlocks a password-protected CPU for this session (at most eight ASCII characters). */
    public void setSessionPassword(String password) {
        requireConnected();
        byte[] encoded = Protocol.encodePassword(password);
        Response response = sendReceiveWithReconnect(() -> protocol.buildSetSessionPasswordRequest(encoded), true);
        protocol.checkUserDataResponse(response, Protocol.GROUP_SECURITY, Protocol.SUB_SET_SESSION_PASSWORD, true);
    }

    public void clearSessionPassword() {
        requireConnected();
        Response response = sendReceiveWithReconnect(protocol::buildClearSessionPasswordRequest, true);
        protocol.checkUserDataResponse(response, Protocol.GROUP_SECURITY, Protocol.SUB_CLEAR_SESSION_PASSWORD, true);
    }

    /** Sends a raw S7 PDU and returns the raw reply PDU. */
    public byte[] isoExchangeBuffer(byte[] data) {
        lock.lock();
        try {
            IsoTcpConnection conn = getConnection();
            sendData(conn, data);
            return receive(conn);
        } finally {
            lock.unlock();
        }
    }

    /** Human-readable text of a client error code. */
    public String errorText(int errorCode) {
        return ErrorCodes.clientErrorText(errorCode);
    }

    // ----- asynchronous jobs (native Snap7's Cli_As* calls) -------------------------------------------------------

    /**
     * Sets the function called on the job's thread when an asynchronous job completes, with its operation and its
     * exception ({@code null} on success), as {@code Cli_SetAsCallback}; {@code null} removes it.
     */
    public void setAsCallback(java.util.function.BiConsumer<AsyncOp, Throwable> callback) {
        synchronized (asLock) {
            asCallback = callback;
        }
    }

    /**
     * Runs {@code body} as an asynchronous job of operation {@code op} on a thread of its own: the building block of
     * the {@code as*} methods. As in Snap7, a client runs one job at a time, and other threads should not use it
     * while the job runs.
     *
     * @throws IllegalStateException while another job is pending
     */
    public <T> CompletableFuture<T> asJob(AsyncOp op, Supplier<T> body) {
        CompletableFuture<T> future = new CompletableFuture<>();
        synchronized (asLock) {
            if (asJob != null && !asJob.isDone()) {
                throw new IllegalStateException("an asynchronous job is pending");
            }
            asJob = future;
        }
        Thread t = new Thread(() -> {
            long began = System.nanoTime();
            T value = null;
            Throwable error = null;
            try {
                value = body.get();
            } catch (Throwable e) {
                error = e;
            }
            execTime = System.nanoTime() - began;
            java.util.function.BiConsumer<AsyncOp, Throwable> callback;
            synchronized (asLock) {
                callback = asCallback;
            }
            if (callback != null) {
                try {
                    callback.accept(op, error);
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "asynchronous job callback failed", e);
                }
            }
            if (error != null) {
                future.completeExceptionally(error);
            } else {
                future.complete(value);
            }
        }, "s7-client-job");
        t.setDaemon(true);
        t.start();
        return future;
    }

    /** {@link #asJob(AsyncOp, Supplier)} for an operation without a result. */
    public CompletableFuture<Void> asJob(AsyncOp op, Runnable body) {
        return this.<Void>asJob(op, () -> {
            body.run();
            return null;
        });
    }

    /** Whether the last asynchronous job has completed, or none was started ({@code Cli_CheckAsCompletion}). */
    public boolean checkAsCompletion() {
        synchronized (asLock) {
            return asJob == null || asJob.isDone();
        }
    }

    /**
     * Waits at most {@code timeout} for the last asynchronous job ({@code Cli_WaitAsCompletion}).
     *
     * @throws S7TimeoutException when it is still running
     * @throws S7Exception the job's failure
     */
    public void waitAsCompletion(Duration timeout) {
        CompletableFuture<?> job;
        synchronized (asLock) {
            job = asJob;
        }
        if (job == null) {
            return;
        }
        try {
            job.get(Timeouts.millis(timeout), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new S7TimeoutException("Asynchronous job still running after " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new S7Exception("Interrupted while waiting for an asynchronous job", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) {
                throw r;
            }
            throw new S7Exception("Asynchronous job failed", e.getCause());
        }
    }

    /** {@link #readArea} as an asynchronous job ({@code Cli_AsReadArea}). */
    public CompletableFuture<byte[]> asReadArea(Area area, int dbNumber, int start, int size) {
        return asJob(AsyncOp.READ_AREA, () -> readArea(area, dbNumber, start, size));
    }

    /** {@link #writeArea} as an asynchronous job ({@code Cli_AsWriteArea}). */
    public CompletableFuture<Void> asWriteArea(Area area, int dbNumber, int start, byte[] data) {
        byte[] copy = data.clone();
        return asJob(AsyncOp.WRITE_AREA, () -> writeArea(area, dbNumber, start, copy));
    }

    /** {@code Cli_AsDBRead}. */
    public CompletableFuture<byte[]> asDbRead(int dbNumber, int start, int size) {
        return asReadArea(Area.DB, dbNumber, start, size);
    }

    /** {@code Cli_AsDBWrite}. */
    public CompletableFuture<Void> asDbWrite(int dbNumber, int start, byte[] data) {
        return asWriteArea(Area.DB, dbNumber, start, data);
    }

    /** {@code Cli_AsEBRead} (process inputs). */
    public CompletableFuture<byte[]> asEbRead(int start, int size) {
        return asJob(AsyncOp.READ_AREA, () -> ebRead(start, size));
    }

    /** {@code Cli_AsEBWrite}. */
    public CompletableFuture<Void> asEbWrite(int start, byte[] data) {
        byte[] copy = data.clone();
        return asJob(AsyncOp.WRITE_AREA, () -> ebWrite(start, copy));
    }

    /** {@code Cli_AsABRead} (process outputs). */
    public CompletableFuture<byte[]> asAbRead(int start, int size) {
        return asJob(AsyncOp.READ_AREA, () -> abRead(start, size));
    }

    /** {@code Cli_AsABWrite}. */
    public CompletableFuture<Void> asAbWrite(int start, byte[] data) {
        byte[] copy = data.clone();
        return asJob(AsyncOp.WRITE_AREA, () -> abWrite(start, copy));
    }

    /** {@code Cli_AsMBRead} (merkers). */
    public CompletableFuture<byte[]> asMbRead(int start, int size) {
        return asJob(AsyncOp.READ_AREA, () -> mbRead(start, size));
    }

    /** {@code Cli_AsMBWrite}. */
    public CompletableFuture<Void> asMbWrite(int start, byte[] data) {
        byte[] copy = data.clone();
        return asJob(AsyncOp.WRITE_AREA, () -> mbWrite(start, copy));
    }

    /** {@code Cli_AsTMRead}. */
    public CompletableFuture<byte[]> asTmRead(int start, int size) {
        return asJob(AsyncOp.READ_AREA, () -> tmRead(start, size));
    }

    /** {@code Cli_AsTMWrite}. */
    public CompletableFuture<Void> asTmWrite(int start, byte[] data) {
        byte[] copy = data.clone();
        return asJob(AsyncOp.WRITE_AREA, () -> tmWrite(start, copy));
    }

    /** {@code Cli_AsCTRead}. */
    public CompletableFuture<byte[]> asCtRead(int start, int size) {
        return asJob(AsyncOp.READ_AREA, () -> ctRead(start, size));
    }

    /** {@code Cli_AsCTWrite}. */
    public CompletableFuture<Void> asCtWrite(int start, byte[] data) {
        byte[] copy = data.clone();
        return asJob(AsyncOp.WRITE_AREA, () -> ctWrite(start, copy));
    }

    /** {@link #dbGet} as an asynchronous job ({@code Cli_AsDBGet}). */
    public CompletableFuture<byte[]> asDbGet(int dbNumber, int size) {
        return asJob(AsyncOp.DB_GET, () -> dbGet(dbNumber, size));
    }

    /** {@link #dbFill} as an asynchronous job ({@code Cli_AsDBFill}). */
    public CompletableFuture<Void> asDbFill(int dbNumber, int filler, int size) {
        return asJob(AsyncOp.DB_FILL, () -> dbFill(dbNumber, filler, size));
    }

    /** {@link #readSzl} as an asynchronous job ({@code Cli_AsReadSZL}). */
    public CompletableFuture<Szl> asReadSzl(int szlId, int index) {
        return asJob(AsyncOp.READ_SZL, () -> readSzl(szlId, index));
    }

    /** {@link #readSzlList} as an asynchronous job ({@code Cli_AsReadSZLList}). */
    public CompletableFuture<byte[]> asReadSzlList() {
        return asJob(AsyncOp.READ_SZL_LIST, this::readSzlList);
    }

    /** {@link #listBlocksOfType} as an asynchronous job ({@code Cli_AsListBlocksOfType}). */
    public CompletableFuture<List<Integer>> asListBlocksOfType(Block blockType, int maxCount) {
        return asJob(AsyncOp.LIST_BLOCKS_OF_TYPE, () -> listBlocksOfType(blockType, maxCount));
    }

    /** {@link #fullUpload} as an asynchronous job ({@code Cli_AsFullUpload}). */
    public CompletableFuture<byte[]> asFullUpload(Block blockType, int blockNum) {
        return asJob(AsyncOp.UPLOAD, () -> fullUpload(blockType, blockNum));
    }

    /** {@link #upload} as an asynchronous job ({@code Cli_AsUpload}). */
    public CompletableFuture<byte[]> asUpload(int blockNum) {
        return asJob(AsyncOp.UPLOAD, () -> upload(blockNum));
    }

    /** {@link #download} as an asynchronous job ({@code Cli_AsDownload}). */
    public CompletableFuture<Void> asDownload(byte[] data, int blockNum) {
        byte[] copy = data.clone();
        return asJob(AsyncOp.DOWNLOAD, () -> download(copy, blockNum));
    }

    /** {@link #copyRamToRom} as an asynchronous job ({@code Cli_AsCopyRamToRom}). */
    public CompletableFuture<Void> asCopyRamToRom(Duration timeout) {
        return asJob(AsyncOp.COPY_RAM_TO_ROM, () -> copyRamToRom(timeout));
    }

    /** {@link #compress} as an asynchronous job ({@code Cli_AsCompress}). */
    public CompletableFuture<Void> asCompress(Duration timeout) {
        return asJob(AsyncOp.COMPRESS, () -> compress(timeout));
    }

}
