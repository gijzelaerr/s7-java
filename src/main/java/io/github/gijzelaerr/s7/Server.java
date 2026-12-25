package io.github.gijzelaerr.s7;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * An S7 server emulator on TCP, a port of python-snap7's {@code snap7.server.Server}: register memory areas, then
 * start it. Every client shares the areas and the CPU state; uploads and downloads are per client. The job
 * handling is {@link ServerJobs}.
 *
 * <pre>{@code
 * try (Server server = new Server()) {
 *     server.registerArea(Area.DB, 1, new byte[100]);
 *     int port = server.start("127.0.0.1", 0);
 *     // connect a Client to 127.0.0.1:port, rack 0, slot 1
 * }
 * }</pre>
 */
public final class Server implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(Server.class.getName());

    private final List<ServerJobs.MemArea> mem = new ArrayList<>();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final Set<Thread> workers = ConcurrentHashMap.newKeySet();
    private int cpu = ServerJobs.CPU_RUN;
    private ServerSocket listener;
    private Thread acceptThread;
    private Supplier<LocalDateTime> clock = LocalDateTime::now;
    private int idleTimeoutMs;
    /** Whether {@link #stop} was called since the last start; guarded by this. */
    private boolean stopping;

    // ----- native Snap7's events, masks, area locks, read/write callback and client limit ----------------------------

    /** Event codes, as python-snap7's server reports them (native Snap7's {@code evc*} values). */
    public static final int EVC_SERVER_STARTED = 0x00000001;
    public static final int EVC_SERVER_STOPPED = 0x00000002;
    public static final int EVC_LISTENER_CANNOT_START = 0x00000004;
    public static final int EVC_CLIENT_ADDED = 0x00000008;
    public static final int EVC_CLIENT_NO_ROOM = 0x00000020;
    public static final int EVC_CLIENT_EXCEPTION = 0x00000040;
    public static final int EVC_CLIENT_DISCONNECTED = 0x00000080;
    public static final int EVC_DATA_READ = 0x00020000;
    public static final int EVC_DATA_WRITE = 0x00040000;

    /** python-snap7's {@code SrvArea} codes, which data events carry in {@code param1} (not the wire area codes). */
    public static final int SRV_AREA_PE = 0;
    public static final int SRV_AREA_PA = 1;
    public static final int SRV_AREA_MK = 2;
    public static final int SRV_AREA_CT = 3;
    public static final int SRV_AREA_TM = 4;
    public static final int SRV_AREA_DB = 5;

    /** The client limit a new server starts with, python-snap7's default. */
    public static final int DEFAULT_MAX_CLIENTS = 64;

    private static final int QUEUE_CAPACITY = 1024;

    /** Which mask: the event mask filters the events callback, the log mask the event queue. */
    public enum MaskKind {
        EVENT,
        LOG
    }

    /**
     * One server event (Snap7's {@code TSrvEvent}). {@code sender} is the client's IPv4 address as a number (0 for
     * the server's own events). A data event ({@link #EVC_DATA_READ}, {@link #EVC_DATA_WRITE}: an item a client read
     * or wrote successfully) has {@code param1} the {@code SrvArea} code, {@code param2} the DB number, {@code param3}
     * the first byte and {@code param4} the size in bytes.
     */
    public record Event(Instant time, long sender, int code, int retCode, int param1, int param2, int param3,
            int param4) {

        /** python-snap7's text for the event ({@code Srv_EventText}). */
        public String text() {
            return eventText(code);
        }
    }

    /** python-snap7's text for an event code ({@code Srv_EventText}). */
    public static String eventText(int code) {
        return switch (code) {
            case EVC_SERVER_STARTED -> "Server started";
            case EVC_SERVER_STOPPED -> "Server stopped";
            case EVC_LISTENER_CANNOT_START -> "Listener cannot start";
            case EVC_CLIENT_ADDED -> "Client connected";
            case EVC_CLIENT_NO_ROOM -> "Client rejected: no room";
            case EVC_CLIENT_EXCEPTION -> "Client exception";
            case EVC_CLIENT_DISCONNECTED -> "Client disconnected";
            case EVC_DATA_READ -> "Read operation completed";
            case EVC_DATA_WRITE -> "Write operation completed";
            default -> String.format("Event code: 0x%06x", code);
        };
    }

    /**
     * One item a client read or wrote, or tried to: the wire area code, the DB number (0 for the other areas), the
     * first byte, the bit of a BIT item, the size in bytes, the word length and the return code (0xFF: success).
     */
    public record Access(boolean write, int area, int index, int start, int bit, int size, int wordLen, int result) {
    }

    /**
     * Serves a client's read or write item instead of the registered areas: a read fills {@code data} (for a BIT item,
     * the whole byte at {@code start}; the server takes the bit), a write gets the bytes (for a BIT item, one byte
     * holding 0 or 1). It returns true when it served the item, false to answer "object does not exist".
     */
    @FunctionalInterface
    public interface RwAreaCallback {
        boolean serve(long sender, Access access, byte[] data);
    }

    private final Object callbackLock = new Object();
    private final Object eventLock = new Object();
    private final Object rwLock = new Object();
    private final ArrayDeque<Event> queue = new ArrayDeque<>();
    private int eventMask = 0xFFFFFFFF;
    private int logMask = 0xFFFFFFFF;
    private Consumer<Event> onEvent;
    private Consumer<Event> onRead;
    private RwAreaCallback onRw;
    private final Set<Long> locked = new HashSet<>();
    private volatile int maxClients = DEFAULT_MAX_CLIENTS;

    private static int srvArea(int code) {
        return switch (code) {
            case 0x81 -> SRV_AREA_PE;
            case 0x82 -> SRV_AREA_PA;
            case 0x83 -> SRV_AREA_MK;
            case 0x1C -> SRV_AREA_CT;
            case 0x1D -> SRV_AREA_TM;
            default -> SRV_AREA_DB;
        };
    }

    private static long areaKey(int code, int index) {
        return (long) code << 32 | (index & 0xFFFFFFFFL);
    }

    private static long senderOf(Socket s) {
        InetAddress a = s.getInetAddress();
        if (!(a instanceof Inet4Address)) {
            return 0;
        }
        byte[] b = a.getAddress();
        return (b[0] & 0xFFL) << 24 | (b[1] & 0xFFL) << 16 | (b[2] & 0xFFL) << 8 | b[3] & 0xFFL;
    }

    /** Queues an event (if it passes the log mask) and gives it to the callbacks, one event at a time. */
    private void emit(Event e) {
        synchronized (callbackLock) {
            Consumer<Event> toEvent;
            Consumer<Event> toRead;
            synchronized (eventLock) {
                if ((e.code & logMask) != 0) {
                    if (queue.size() == QUEUE_CAPACITY) {
                        queue.removeFirst();
                    }
                    queue.addLast(e);
                }
                toEvent = (e.code & eventMask) != 0 ? onEvent : null;
                toRead = e.code == EVC_DATA_READ ? onRead : null;
            }
            try {
                if (toRead != null) {
                    toRead.accept(e);
                }
                if (toEvent != null) {
                    toEvent.accept(e);
                }
            } catch (RuntimeException ex) {
                LOG.log(Level.WARNING, "server event callback failed", ex);
            }
        }
    }

    private void emit(int code, long sender) {
        emit(new Event(Instant.now(), sender, code, 0, 0, 0, 0, 0));
    }

    /**
     * Sets the function every event that passes the event mask is given to ({@code Srv_SetEventsCallback});
     * {@code null} removes it. It runs on a server thread, one event at a time, and may call the server's other
     * methods but not set a callback. Once this returns, the callback it replaced is not running.
     */
    public void setEventsCallback(Consumer<Event> callback) {
        synchronized (callbackLock) {
            synchronized (eventLock) {
                onEvent = callback;
            }
        }
    }

    /** Sets the function every data read event is given to, whatever the masks ({@code Srv_SetReadEventsCallback}). */
    public void setReadEventsCallback(Consumer<Event> callback) {
        synchronized (callbackLock) {
            synchronized (eventLock) {
                onRead = callback;
            }
        }
    }

    /** Takes the oldest event of the queue ({@code Srv_PickEvent}); it keeps the last 1024 that passed the log mask. */
    public Optional<Event> pickEvent() {
        synchronized (eventLock) {
            return Optional.ofNullable(queue.pollFirst());
        }
    }

    /** Empties the event queue ({@code Srv_ClearEvents}). */
    public void clearEvents() {
        synchronized (eventLock) {
            queue.clear();
        }
    }

    /** The event or log mask; both start as 0xFFFFFFFF. An event passes when its code and the mask share a bit. */
    public int getMask(MaskKind kind) {
        synchronized (eventLock) {
            return kind == MaskKind.EVENT ? eventMask : logMask;
        }
    }

    /** Sets the event or log mask ({@code Srv_SetMask}). */
    public void setMask(MaskKind kind, int mask) {
        synchronized (eventLock) {
            if (kind == MaskKind.EVENT) {
                eventMask = mask;
            } else {
                logMask = mask;
            }
        }
    }

    /**
     * Holds off client reads and writes of a registered area until {@link #unlockArea} ({@code Srv_LockArea}), for
     * example to change several values with {@link #setArea} at once. It waits while a client request or another
     * thread holds the area.
     *
     * @return false when the area is not registered
     */
    public synchronized boolean lockArea(Area area, int index) {
        long key = areaKey(area.code(), index);
        while (locked.contains(key)) {
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new S7Exception("Interrupted while waiting for an area lock", e);
            }
        }
        if (ServerJobs.lookup(mem, area.code(), index) == null) {
            return false;
        }
        locked.add(key);
        return true;
    }

    /** Releases an area {@link #lockArea} locked ({@code Srv_UnlockArea}); false when it was not locked. */
    public synchronized boolean unlockArea(Area area, int index) {
        boolean released = locked.remove(areaKey(area.code(), index));
        if (released) {
            notifyAll();
        }
        return released;
    }

    /**
     * Serves every read and write item with {@code callback} instead of the registered areas
     * ({@code Srv_SetRWAreaCallback}); {@code null} goes back to the areas. It runs on a server thread, one call at a
     * time, and may call the server's other methods but not this one. Area locks do not apply while it is set.
     */
    public void setRwAreaCallback(RwAreaCallback callback) {
        synchronized (rwLock) {
            onRw = callback;
        }
    }

    /**
     * Sets the number of clients served at once; one more is refused with an {@link #EVC_CLIENT_NO_ROOM} event.
     * Starts as {@link #DEFAULT_MAX_CLIENTS}.
     *
     * @throws IllegalArgumentException for less than 1
     */
    public void setMaxClients(int n) {
        if (n < 1) {
            throw new IllegalArgumentException("at least one client: " + n);
        }
        maxClients = n;
    }

    /** Registers a memory area; {@code index} is the DB number (0 for the other areas). The server keeps a copy. */
    public synchronized void registerArea(Area area, int index, byte[] data) {
        mem.add(new ServerJobs.MemArea(area.code(), index, data.clone(), false));
    }

    /** Registers an area that clients cannot write. */
    public synchronized void registerReadOnlyArea(Area area, int index, byte[] data) {
        mem.add(new ServerJobs.MemArea(area.code(), index, data.clone(), true));
    }

    /** Removes every area with this code and index. */
    public synchronized void unregisterArea(Area area, int index) {
        mem.removeIf(a -> a.code() == area.code() && a.index() == index);
    }

    /** A copy of an area's bytes, or {@code null} if it is not registered. */
    public synchronized byte[] getArea(Area area, int index) {
        ServerJobs.MemArea a = ServerJobs.lookup(mem, area.code(), index);
        return a == null ? null : a.data().clone();
    }

    /** Writes {@code data} into a registered area from {@code start}, as the PLC program would. */
    public synchronized boolean setArea(Area area, int index, int start, byte[] data) {
        ServerJobs.MemArea a = ServerJobs.lookup(mem, area.code(), index);
        if (a == null || start < 0 || (long) start + data.length > a.data().length) {
            return false;
        }
        byte[] copy = data.clone();
        ServerJobs.update(mem, area.code(), index, d -> {
            byte[] out = d.clone();
            System.arraycopy(copy, 0, out, start, copy.length);
            return out;
        });
        return true;
    }

    /** The CPU state clients read; a client can start and stop the CPU. */
    public synchronized CpuState getCpuState() {
        for (CpuState state : CpuState.values()) {
            if (state.code() == cpu) {
                return state;
            }
        }
        return CpuState.UNKNOWN;
    }

    /** Sets the CPU state clients read. */
    public synchronized void setCpuState(CpuState state) {
        cpu = state.code();
    }

    /** Sets the clock the server reports as the PLC time ({@link LocalDateTime#now()} by default). */
    public synchronized void setClock(Supplier<LocalDateTime> clock) {
        this.clock = clock;
    }

    /** Closes a connection that sends nothing for this long ({@link Duration#ZERO}, the default: never). */
    public synchronized void setIdleTimeout(Duration timeout) {
        this.idleTimeoutMs = timeout.isZero() ? 0 : Timeouts.millis(timeout);
    }

    /** Listens on all interfaces at {@code port} (102 as a PLC) and serves clients until {@link #stop()}. */
    public int start(int port) {
        return start(null, port);
    }

    /**
     * Listens on {@code host} ({@code null}: all interfaces) at {@code port} (0: a free port) and serves clients
     * until {@link #stop()}.
     *
     * @return the port it listens on
     */
    public int start(String host, int port) {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        int bound;
        try {
            bound = listen(host, port, started);
        } catch (S7ConnectionException e) {
            emit(EVC_LISTENER_CANNOT_START, 0);
            throw e;
        }
        try {
            started.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return bound;
    }

    private synchronized int listen(String host, int port, java.util.concurrent.CountDownLatch started) {
        if (listener != null) {
            throw new IllegalStateException("the server is already running");
        }
        try {
            stopping = false;
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(host == null ? null : InetAddress.getByName(host), port));
            listener = ss;
        } catch (IOException e) {
            throw new S7ConnectionException("Server start failed: " + e.getMessage(), e);
        }
        ServerSocket ss = listener;
        acceptThread = new Thread(() -> {
            emit(EVC_SERVER_STARTED, 0);
            started.countDown();
            acceptLoop(ss);
        }, "s7-server-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return ss.getLocalPort();
    }

    /** Closes the listener and every connection. */
    public void stop() {
        ServerSocket ss;
        Thread t;
        synchronized (this) {
            ss = listener;
            t = acceptThread;
            listener = null;
            acceptThread = null;
            stopping = true;
            notifyAll(); // a client waiting for a locked area gives up
        }
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException e) {
                // closing anyway
            }
        }
        for (Socket s : clients) {
            closeQuietly(s);
        }
        if (t != null) {
            try {
                t.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (Thread w : workers) {
            try {
                w.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (ss != null) {
            emit(EVC_SERVER_STOPPED, 0);
        }
    }

    @Override
    public void close() {
        stop();
    }

    private void acceptLoop(ServerSocket ss) {
        while (!ss.isClosed()) {
            Socket s;
            try {
                s = ss.accept();
            } catch (IOException e) {
                if (!ss.isClosed()) { // out of file descriptors, or a client that has gone already: keep serving
                    LOG.log(Level.WARNING, "S7 server accept failed", e);
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
                continue;
            }
            long sender = senderOf(s);
            if (clients.size() >= maxClients) {
                emit(EVC_CLIENT_NO_ROOM, sender);
                closeQuietly(s);
                continue;
            }
            clients.add(s);
            emit(EVC_CLIENT_ADDED, sender);
            Thread t = new Thread(() -> {
                try {
                    if (!handleClient(s, sender)) {
                        emit(EVC_CLIENT_EXCEPTION, sender);
                    }
                } finally {
                    clients.remove(s);
                    closeQuietly(s);
                    emit(EVC_CLIENT_DISCONNECTED, sender);
                    workers.remove(Thread.currentThread());
                }
            }, "s7-server-client");
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            // closing anyway
        }
    }

    private synchronized ServerJobs.Clock now() {
        LocalDateTime t = clock.get();
        return new ServerJobs.Clock(t.getYear(), t.getMonthValue(), t.getDayOfMonth(), t.getHour(), t.getMinute(),
                t.getSecond(), t.getNano() / 1_000_000, t.getDayOfWeek().getValue() % 7 + 1);
    }

    /** Serves a client until it leaves; false when the connection failed. */
    private boolean handleClient(Socket socket, long sender) {
        try {
            socket.setTcpNoDelay(true);
            int timeout;
            synchronized (this) {
                timeout = idleTimeoutMs;
            }
            socket.setSoTimeout(timeout);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            ServerJobs.Source src = n -> {
                try {
                    byte[] b = in.readNBytes(n);
                    return b.length == n ? b : null;
                } catch (IOException e) {
                    return null;
                }
            };
            byte[] payload = ServerJobs.readTpkt(src, false);
            ServerJobs.Iso c = payload == null ? null : ServerJobs.Iso.parseCr(payload);
            byte[] cc = c == null ? null : c.ccBytes();
            if (cc == null) {
                return true;
            }
            out.write(cc);
            out.flush();
            ServerJobs.Session session = new ServerJobs.Session();
            while (true) {
                ServerJobs.Iso.Received r = c.receivePdu(src);
                if (r.pdu() == null) {
                    if (r.dc() != null) {
                        out.write(r.dc());
                        out.flush();
                    }
                    return true;
                }
                List<Event> pending = new ArrayList<>();
                List<byte[]> frames = servePdu(session, r.pdu(), sender, pending);
                for (Event e : pending) {
                    emit(e);
                }
                for (byte[] f : frames) {
                    byte[] b = ServerJobs.sendFrame(f);
                    if (b == null) {
                        return true;
                    }
                    out.write(b);
                }
                out.flush();
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "S7 client connection ended", e);
            return false;
        }
    }

    /**
     * Serves one PDU: with the read/write area callback when one is set and the PDU is a read or write job, else
     * from the areas once no item's area is locked. Data events go to {@code pending}.
     */
    private List<byte[]> servePdu(ServerJobs.Session session, byte[] pdu, long sender, List<Event> pending) {
        ServerJobs.Clock now = now();
        List<int[]> areas = ServerJobs.itemAreas(pdu);
        if (!areas.isEmpty()) {
            synchronized (rwLock) {
                RwAreaCallback rw = onRw;
                if (rw != null) {
                    ServerJobs.State state = new ServerJobs.State(0, new ArrayList<>(), session, hooks(sender, rw, pending));
                    return ServerJobs.serve(now, state, pdu);
                }
            }
        }
        synchronized (this) {
            while (areas.stream().anyMatch(a -> locked.contains(areaKey(a[0], a[1])))) {
                if (stopping) {
                    return List.of();
                }
                try {
                    wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return List.of();
                }
            }
            ServerJobs.State state = new ServerJobs.State(cpu, mem, session, hooks(sender, null, pending));
            List<byte[]> frames = ServerJobs.serve(now, state, pdu);
            cpu = state.cpu;
            return frames;
        }
    }

    private static ServerJobs.Hooks hooks(long sender, RwAreaCallback rw, List<Event> pending) {
        return new ServerJobs.Hooks() {
            @Override
            public boolean servesItems() {
                return rw != null;
            }

            @Override
            public boolean rw(Access access, byte[] data) {
                return rw != null && rw.serve(sender, access, data);
            }

            @Override
            public void after(Access a) {
                if (a.result() == 0xFF) {
                    pending.add(new Event(Instant.now(), sender, a.write() ? EVC_DATA_WRITE : EVC_DATA_READ, 0,
                            srvArea(a.area()), a.index() & 0xFFFF, a.start() & 0xFFFF, a.size() & 0xFFFF));
                }
            }
        };
    }
}
