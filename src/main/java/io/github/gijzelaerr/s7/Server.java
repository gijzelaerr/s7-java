package io.github.gijzelaerr.s7;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
    private int cpu = ServerJobs.CPU_RUN;
    private ServerSocket listener;
    private Thread acceptThread;
    private Supplier<LocalDateTime> clock = LocalDateTime::now;
    private int idleTimeoutMs;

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

    /** The CPU state: {@link ServerJobs#CPU_RUN} or {@link ServerJobs#CPU_STOP}. */
    public synchronized int cpuState() {
        return cpu;
    }

    /** Sets the CPU state clients read. */
    public synchronized void setCpuState(int state) {
        cpu = state;
    }

    /** Sets the clock the server reports as the PLC time ({@link LocalDateTime#now()} by default). */
    public synchronized void setClock(Supplier<LocalDateTime> clock) {
        this.clock = clock;
    }

    /** Closes a connection that sends nothing for this long (0, the default: never). */
    public synchronized void setIdleTimeout(int timeoutMs) {
        this.idleTimeoutMs = timeoutMs;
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
    public synchronized int start(String host, int port) {
        if (listener != null) {
            throw new IllegalStateException("the server is already running");
        }
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(host == null ? null : InetAddress.getByName(host), port));
            listener = ss;
        } catch (IOException e) {
            throw new S7ConnectionException("Server start failed: " + e.getMessage(), e);
        }
        ServerSocket ss = listener;
        acceptThread = new Thread(() -> acceptLoop(ss), "s7-server-accept");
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
                return;
            }
            clients.add(s);
            Thread t = new Thread(() -> {
                try {
                    handleClient(s);
                } finally {
                    clients.remove(s);
                    closeQuietly(s);
                }
            }, "s7-server-client");
            t.setDaemon(true);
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

    private void handleClient(Socket socket) {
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
                return;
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
                    return;
                }
                ServerJobs.Clock now = now();
                List<byte[]> frames;
                synchronized (this) {
                    ServerJobs.State state = new ServerJobs.State(cpu, mem, session);
                    frames = ServerJobs.serve(now, state, r.pdu());
                    cpu = state.cpu;
                }
                for (byte[] f : frames) {
                    byte[] b = ServerJobs.sendFrame(f);
                    if (b == null) {
                        return;
                    }
                    out.write(b);
                }
                out.flush();
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "S7 client connection ended", e);
        }
    }
}
