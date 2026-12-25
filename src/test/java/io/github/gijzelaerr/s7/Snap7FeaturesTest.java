package io.github.gijzelaerr.s7;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * What native Snap7 offers beyond python-snap7's synchronous calls: asynchronous jobs, the execution time, offline
 * block info, and the server's events, masks, area locks and read/write callback.
 */
class Snap7FeaturesTest {

    static byte[] pgBlock(int mc7) {
        int n = 36 + mc7 + 56;
        byte[] b = new byte[n];
        System.arraycopy(new byte[] {0x70, 0x70, 0x01, 0x01, 0x05, 0x0A, 0x00, 0x07}, 0, b, 0, 8);
        b[8] = (byte) (n >> 24);
        b[9] = (byte) (n >> 16);
        b[10] = (byte) (n >> 8);
        b[11] = (byte) n;
        System.arraycopy(new byte[] {1, 2, 3, 4, 0x22, 0x2D}, 0, b, 16, 6);
        b[26] = 0x22;
        b[27] = 0x2E;
        b[29] = 20;
        b[33] = 8;
        b[35] = (byte) mc7;
        int f = n - 56;
        System.arraycopy("AUTHOR  ".getBytes(StandardCharsets.US_ASCII), 0, b, f + 20, 8);
        System.arraycopy("FAM".getBytes(StandardCharsets.US_ASCII), 0, b, f + 28, 3);
        System.arraycopy("MYDB    ".getBytes(StandardCharsets.US_ASCII), 0, b, f + 36, 8);
        return b;
    }

    @Test
    void pgBlockInfo() {
        byte[] b = pgBlock(4);
        BlockInfo want = new BlockInfo(0x0A, 7, 5, 1, 4, 96, 8, 20, 0, 0, new byte[] {1, 2, 3, 4, 0x22, 0x2D},
                new byte[] {0, 0, 0, 0, 0x22, 0x2E}, "AUTHOR  ".getBytes(StandardCharsets.US_ASCII),
                new byte[] {'F', 'A', 'M', 0, 0, 0, 0, 0}, "MYDB    ".getBytes(StandardCharsets.US_ASCII), 0x0A);
        assertEquals(want, Client.pgBlockInfo(b));
        assertEquals(want, new Client().getPgBlockInfo(b));
        byte[] longer = java.util.Arrays.copyOf(b, b.length + 1);
        byte[] codeIntoFooter = b.clone();
        codeIntoFooter[35] = 40;
        for (byte[] bad : new byte[][] {java.util.Arrays.copyOf(b, 35), longer, codeIntoFooter}) {
            assertThrows(S7ProtocolException.class, () -> Client.pgBlockInfo(bad));
        }
    }

    static final class Recorder {
        private final List<Server.Event> events = new ArrayList<>();

        synchronized void add(Server.Event e) {
            events.add(e);
        }

        synchronized List<Server.Event> take() {
            List<Server.Event> out = new ArrayList<>(events);
            events.clear();
            return out;
        }

        synchronized boolean has(int code) {
            return events.stream().anyMatch(e -> e.code() == code);
        }
    }

    static Client connect(int port) {
        Client c = new Client();
        c.connect("127.0.0.1", 0, 2, port);
        return c;
    }

    @Test
    void serverEventsMasksAndRwCallback() throws Exception {
        Server srv = new Server();
        Recorder events = new Recorder();
        AtomicInteger reads = new AtomicInteger();
        srv.setEventsCallback(events::add);
        srv.setReadEventsCallback(e -> reads.incrementAndGet());
        srv.registerArea(Area.DB, 1, new byte[64]);
        srv.registerArea(Area.MK, 0, new byte[16]);
        int port = srv.start("127.0.0.1", 0);
        assertTrue(events.has(Server.EVC_SERVER_STARTED));
        Client c = connect(port);
        events.take();

        c.dbWrite(1, 10, new byte[] {9, 8, 7, 6});
        c.mbRead(2, 3);
        List<Server.Event> got = events.take();
        assertEquals(2, got.size(), got::toString);
        assertEquals(1, reads.get());
        Server.Event w = got.get(0);
        Server.Event r = got.get(1);
        assertEquals(List.of(Server.EVC_DATA_WRITE, Server.SRV_AREA_DB, 1, 10, 4),
                List.of(w.code(), w.param1(), w.param2(), w.param3(), w.param4()));
        assertEquals(0x7F000001L, w.sender());
        assertEquals(List.of(Server.EVC_DATA_READ, Server.SRV_AREA_MK, 2, 3),
                List.of(r.code(), r.param1(), r.param3(), r.param4()));
        assertEquals("Read operation completed", r.text());
        assertEquals("Event code: 0x001234", Server.eventText(0x1234));
        assertThrows(S7Exception.class, () -> c.dbRead(99, 0, 1));
        assertTrue(events.take().isEmpty(), "a refused item makes no event");

        // the queue keeps what passes the log mask, the callback what passes the event mask
        srv.clearEvents();
        srv.setMask(Server.MaskKind.LOG, Server.EVC_DATA_WRITE);
        srv.setMask(Server.MaskKind.EVENT, Server.EVC_DATA_READ);
        c.dbWrite(1, 0, new byte[] {1});
        c.dbRead(1, 0, 1);
        got = events.take();
        assertTrue(got.size() == 1 && got.get(0).code() == Server.EVC_DATA_READ, got::toString);
        assertEquals(Server.EVC_DATA_WRITE, srv.pickEvent().orElseThrow().code());
        assertTrue(srv.pickEvent().isEmpty());
        assertEquals(Server.EVC_DATA_WRITE, srv.getMask(Server.MaskKind.LOG));
        srv.setMask(Server.MaskKind.LOG, 0xFFFFFFFF);
        srv.setMask(Server.MaskKind.EVENT, 0xFFFFFFFF);

        // the rw callback serves areas that are not registered
        AtomicReference<byte[]> written = new AtomicReference<>();
        srv.setRwAreaCallback((sender, a, data) -> {
            if (a.area() != 0x84 || a.index() != 9) {
                return false;
            }
            if (a.write()) {
                written.set(data.clone());
            } else {
                for (int i = 0; i < data.length; i++) {
                    data[i] = (byte) (a.start() + i);
                }
            }
            return true;
        });
        assertArrayEquals(new byte[] {100, 101, 102}, c.dbRead(9, 100, 3));
        c.dbWrite(9, 0, new byte[] {5, 6});
        assertArrayEquals(new byte[] {5, 6}, written.get());
        assertThrows(S7Exception.class, () -> c.dbRead(1, 0, 1), "refused by the callback");
        srv.setRwAreaCallback(null);
        assertArrayEquals(new byte[] {9}, c.dbRead(1, 10, 1));

        // a client beyond the limit is refused
        assertThrows(IllegalArgumentException.class, () -> srv.setMaxClients(0));
        srv.setMaxClients(1);
        assertThrows(S7Exception.class, () -> {
            try (Client second = new Client()) {
                second.setReceiveTimeout(Duration.ofMillis(1000));
                second.connect("127.0.0.1", 0, 2, port);
            }
        });
        assertTrue(events.has(Server.EVC_CLIENT_NO_ROOM));
        c.close();
        srv.stop();
        assertTrue(events.has(Server.EVC_CLIENT_DISCONNECTED));
        assertTrue(events.has(Server.EVC_SERVER_STOPPED));

        // a port in use cannot be listened on
        try (ServerSocket busy = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
                Server other = new Server()) {
            other.setEventsCallback(events::add);
            busy.setReuseAddress(false);
            assertThrows(S7ConnectionException.class, () -> other.start("127.0.0.1", busy.getLocalPort()));
            assertTrue(events.has(Server.EVC_LISTENER_CANNOT_START));
        }
    }

    @Test
    void asyncJobsExecTimeAndAreaLocks() throws Exception {
        try (Server srv = new Server()) {
            srv.registerArea(Area.DB, 1, new byte[64]);
            srv.registerArea(Area.MK, 0, new byte[16]);
            int port = srv.start("127.0.0.1", 0);
            try (Client c = connect(port)) {
                List<String> ops = new ArrayList<>();
                c.setAsCallback((op, err) -> {
                    synchronized (ops) {
                        ops.add(op + (err == null ? "" : "!"));
                    }
                });
                assertTrue(c.checkAsCompletion());
                c.asDbWrite(1, 10, new byte[] {1, 2, 3, 4}).get(5, TimeUnit.SECONDS);
                CompletableFuture<byte[]> job = c.asDbRead(1, 10, 4);
                c.waitAsCompletion(Duration.ofSeconds(5));
                assertTrue(c.checkAsCompletion());
                assertArrayEquals(new byte[] {1, 2, 3, 4}, job.get());
                ExecutionException failed = assertThrows(ExecutionException.class,
                        () -> c.asDbRead(99, 0, 1).get(5, TimeUnit.SECONDS));
                assertTrue(failed.getCause() instanceof S7Exception, failed::toString);
                synchronized (ops) {
                    assertEquals(List.of("WRITE_AREA", "READ_AREA", "READ_AREA!"), ops);
                }
                assertEquals(28, AsyncOp.DB_FILL.code());

                // a locked area holds off the job until it is unlocked; one job at a time
                assertFalse(srv.lockArea(Area.DB, 7));
                assertTrue(srv.lockArea(Area.DB, 1));
                job = c.asDbRead(1, 10, 4);
                assertThrows(S7TimeoutException.class, () -> c.waitAsCompletion(Duration.ofMillis(150)));
                assertFalse(c.checkAsCompletion());
                assertThrows(IllegalStateException.class, () -> c.asDbRead(1, 0, 1));
                CompletableFuture<byte[]> pending = job;
                assertThrows(TimeoutException.class, () -> pending.get(10, TimeUnit.MILLISECONDS));
                assertTrue(srv.setArea(Area.DB, 1, 10, new byte[] {7, 7, 7, 7}));
                assertTrue(srv.unlockArea(Area.DB, 1));
                assertFalse(srv.unlockArea(Area.DB, 1));
                assertArrayEquals(new byte[] {7, 7, 7, 7}, job.get(5, TimeUnit.SECONDS));
                assertTrue(c.getExecTime().toMillis() >= 100, "exec time " + c.getExecTime());

                // the other jobs
                assertEquals(64, c.asDbGet(1, 0).get(5, TimeUnit.SECONDS).length);
                c.asDbFill(1, 0x5A, 0).get(5, TimeUnit.SECONDS);
                BlockInfo info = Client.pgBlockInfo(c.asFullUpload(Block.DB, 1).get(5, TimeUnit.SECONDS));
                assertEquals(List.of(1, 64), List.of(info.blkNumber(), info.mc7Size()));
                assertTrue(c.asReadSzlList().get(5, TimeUnit.SECONDS).length > 0);
                c.asMbWrite(4, new byte[] {9, 8}).get(5, TimeUnit.SECONDS);
                assertArrayEquals(new byte[] {9, 8}, c.asMbRead(4, 2).get(5, TimeUnit.SECONDS));
                c.asCompress(Duration.ofSeconds(1)).get(5, TimeUnit.SECONDS);
                c.asCopyRamToRom(Duration.ofSeconds(1)).get(5, TimeUnit.SECONDS);
            }
        }
    }
}
