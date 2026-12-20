package io.github.gijzelaerr.s7;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The client's emulator tests against this library's {@link Server}, with the areas integration/emulator.py registers. */
class JavaServerTest extends EmulatorTests {

    private static Server server;
    private static int port;

    @BeforeAll
    static void startServer() {
        server = new Server();
        byte[] db1 = new byte[2048];
        for (int i = 0; i < db1.length; i++) {
            db1[i] = (byte) i;
        }
        server.registerArea(Area.DB, 1, db1);
        server.registerArea(Area.DB, 2, new byte[65536]);
        server.registerArea(Area.DB, 3, new byte[100]);
        for (Area area : new Area[] {Area.PE, Area.PA, Area.MK, Area.TM, Area.CT}) {
            server.registerArea(area, 0, new byte[100]);
        }
        port = server.start("127.0.0.1", 0);
    }

    @AfterAll
    static void stopServer() {
        server.stop();
    }

    @Override
    String address() {
        return "127.0.0.1:" + port;
    }

    @Test
    void serverSideAreaAccess() {
        server.registerReadOnlyArea(Area.DB, 9, new byte[] {1, 2, 3});
        try (Client client = new Client()) {
            client.connect("127.0.0.1", 0, 1, port);
            assertArrayEquals(new byte[] {2, 3}, client.dbRead(9, 1, 2));
            org.junit.jupiter.api.Assertions.assertThrows(S7Exception.class, () -> client.dbWrite(9, 0, new byte[] {7}));
            server.setArea(Area.DB, 9, 0, new byte[] {9});
            assertArrayEquals(new byte[] {9, 2, 3}, client.dbRead(9, 0, 3));
        } finally {
            server.unregisterArea(Area.DB, 9);
        }
        assertEquals(null, server.getArea(Area.DB, 9));
    }
}
