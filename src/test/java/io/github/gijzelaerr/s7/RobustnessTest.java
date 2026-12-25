package io.github.gijzelaerr.s7;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Behaviour on slow, split and dropped connections, against a scripted PLC. */
@Timeout(60)
class RobustnessTest {

    private interface Script {
        void run(ServerSocket server) throws Exception;
    }

    private static ServerSocket listen() throws IOException {
        return new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
    }

    private static CompletableFuture<Void> plc(ServerSocket server, Script script) {
        return CompletableFuture.runAsync(() -> {
            try {
                script.run(server);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static byte[] readFrame(Socket s) throws IOException {
        DataInputStream in = new DataInputStream(s.getInputStream());
        in.readUnsignedShort();
        return in.readNBytes(in.readUnsignedShort() - 4);
    }

    private static void sendTpdu(Socket s, boolean last, byte[] pdu) throws IOException {
        s.getOutputStream().write(IsoTcpConnection.buildTpkt(
                Protocol.concat(new byte[] {2, (byte) 0xF0, (byte) (last ? 0x80 : 0)}, pdu)));
    }

    /** Answers the connection request and the setup communication; returns the connection request. */
    private static byte[] handshake(Socket s) throws IOException {
        return handshake(s, 1);
    }

    /** As {@link #handshake(Socket)}, by a PLC that takes {@code parallel} requests at once. */
    private static byte[] handshake(Socket s, int parallel) throws IOException {
        byte[] cr = readFrame(s);
        s.getOutputStream().write(IsoTcpConnection.buildTpkt(new byte[] {6, (byte) 0xD0, 0, 1, 0, 1, 0}));
        byte[] setup = readFrame(s);
        sendTpdu(s, true, new byte[] {0x32, 3, 0, 0, setup[7], setup[8], 0, 8, 0, 0, 0, 0, (byte) 0xF0, 0, 0,
            (byte) parallel, 0, (byte) parallel, 0, (byte) 240});
        return cr;
    }

    private static byte[] readReply(byte[] request, int... values) {
        byte[] head = {0x32, 3, 0, 0, request[7], request[8], 0, 2, 0, (byte) (4 + values.length), 0, 0, 4, 1,
            (byte) 0xFF, 4, 0, (byte) (values.length * 8)};
        byte[] data = new byte[values.length];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) values[i];
        }
        return Protocol.concat(head, data);
    }

    @Test
    void reassemblesASplitReply() throws Exception {
        try (ServerSocket server = listen(); Client client = new Client()) {
            plc(server, ss -> {
                try (Socket s = ss.accept()) {
                    handshake(s);
                    byte[] reply = readReply(readFrame(s), 1, 2, 3, 4);
                    sendTpdu(s, false, Protocol.slice(reply, 0, 15));
                    sendTpdu(s, true, Protocol.slice(reply, 15, reply.length - 15));
                    s.getInputStream().read();
                }
            });
            client.connect("127.0.0.1", 0, 1, server.getLocalPort());
            assertArrayEquals(new byte[] {1, 2, 3, 4}, client.dbRead(1, 0, 4));
        }
    }

    @Test
    void reconnectKeepsTheRoute() throws Exception {
        try (ServerSocket server = listen(); Client client = new Client()) {
            CompletableFuture<Void> plc = plc(server, ss -> {
                byte[] first;
                try (Socket s = ss.accept()) {
                    first = handshake(s);
                    readFrame(s);
                }
                try (Socket s = ss.accept()) {
                    assertArrayEquals(first, handshake(s));
                    sendTpdu(s, true, readReply(readFrame(s), 7));
                    s.getInputStream().read();
                }
            });
            client.setAutoReconnect(true, 3, Duration.ofMillis(10), 2, Duration.ofMillis(100));
            client.connectRouted("127.0.0.1", 0, 2, IsoTcpConnection.parseSubnetId("0152-0013"), 0, 2,
                    IsoTcpConnection.routingAddress(5), server.getLocalPort(), Duration.ofSeconds(2));
            assertArrayEquals(new byte[] {7}, client.dbRead(1, 0, 1));
            client.disconnect();
            plc.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void anErrorReplyInAParallelReadLeavesNoRepliesBehind() throws Exception {
        try (ServerSocket server = listen(); Client client = new Client()) {
            plc(server, ss -> {
                try (Socket s = ss.accept()) {
                    handshake(s, 2);
                    byte[][] requests = {readFrame(s), readFrame(s)};
                    for (byte[] r : requests) {
                        sendTpdu(s, true, new byte[] {0x32, 3, 0, 0, r[7], r[8], 0, 0, 0, 0, (byte) 0x81, 4});
                    }
                    sendTpdu(s, true, readReply(readFrame(s), 9));
                    s.getInputStream().read();
                }
            });
            client.connect("127.0.0.1", 0, 1, server.getLocalPort());
            List<Client.Item> items = new java.util.ArrayList<>();
            for (int db = 1; db <= 4; db++) {
                items.add(Client.Item.read(Area.DB, db, 0, 100));
            }
            S7ProtocolException e = assertThrows(S7ProtocolException.class, () -> client.readMultiVars(items));
            assertEquals(0x8104, e.getErrorCode().orElseThrow());
            IsoTcpConnection conn = client.getConnection();
            assertFalse(conn.dataAvailable(100), "a reply is left behind");
            assertArrayEquals(new byte[] {9}, client.dbRead(1, 0, 1));
        }
    }

    /** Four requests at once, as the PLC granted, each batch answered backwards. */
    @Test
    void readsInParallelAndPutsTheRepliesInOrder() throws Exception {
        int chunk = 240 - 18;
        try (ServerSocket server = listen(); Client client = new Client()) {
            CompletableFuture<Void> plc = plc(server, ss -> {
                try (Socket s = ss.accept()) {
                    handshake(s, 4);
                    for (int batch = 0; batch < 2; batch++) {
                        byte[][] requests = {readFrame(s), readFrame(s), readFrame(s), readFrame(s)};
                        assertEquals(0, s.getInputStream().available(), "more than four requests at once");
                        for (int i = 3; i >= 0; i--) {
                            byte[] r = requests[i];
                            int count = Protocol.u16(r, 19);
                            int start = Protocol.u16(r, 25) >> 3 | (r[24] & 0xFF) << 13;
                            byte[] data = new byte[count];
                            java.util.Arrays.fill(data, (byte) (start / chunk + 1));
                            sendTpdu(s, true, Protocol.concat(new byte[] {0x32, 3, 0, 0, r[7], r[8], 0, 2,
                                (byte) (count + 4 >> 8), (byte) (count + 4), 0, 0, 4, 1, (byte) 0xFF, 4,
                                (byte) (count * 8 >> 8), (byte) (count * 8)}, data));
                        }
                    }
                    s.getInputStream().read();
                }
            });
            client.connect("127.0.0.1", 0, 1, server.getLocalPort());
            byte[] data = client.dbRead(1, 0, 8 * chunk);
            for (int i = 0; i < data.length; i++) {
                assertEquals(i / chunk + 1, data[i], "byte " + i);
            }
            client.disconnect();
            plc.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void staleRepliesAreRecognisedAcrossTheWrapAround() {
        assertThrows(S7StalePacketException.class, () -> Protocol.validatePduReference(0, 0xFFFF));
        assertThrows(S7PacketLostException.class, () -> Protocol.validatePduReference(0xFFFF, 0));
        Protocol.validatePduReference(5, 5);
    }

    @Test
    void readsWhileTheHeartbeatProbes() {
        try (Server server = new Server(); Client client = new Client()) {
            server.registerArea(Area.DB, 1, new byte[16]);
            int port = server.start("127.0.0.1", 0);
            client.setHeartbeatInterval(Duration.ofMillis(1));
            client.setReceiveTimeout(Duration.ofMillis(500));
            client.connect("127.0.0.1", 0, 1, port);
            for (int i = 0; i < 5000; i++) {
                client.dbRead(1, 0, 4);
            }
        }
    }

    @Test
    void compressWaitsLongerThanAnotherRequest() throws Exception {
        try (ServerSocket server = listen(); Client client = new Client()) {
            plc(server, ss -> {
                try (Socket s = ss.accept()) {
                    handshake(s);
                    byte[] r = readFrame(s);
                    Thread.sleep(600);
                    sendTpdu(s, true, new byte[] {0x32, 3, 0, 0, r[7], r[8], 0, 1, 0, 0, 0, 0, 0x28});
                    s.getInputStream().read();
                }
            });
            client.setReceiveTimeout(Duration.ofMillis(200));
            client.connect("127.0.0.1", 0, 1, server.getLocalPort());
            client.compress(Duration.ofSeconds(5));
            assertEquals(200, client.getConnection().timeoutMs());
        }
    }

    @Test
    void connectWaitsForTheConnectTimeout() throws Exception {
        try (ServerSocket server = listen(); Client client = new Client()) {
            client.setConnectTimeout(Duration.ofMillis(200)); // nothing answers the connection request
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertThrows(S7Exception.class,
                    () -> client.connect("127.0.0.1", 0, 1, server.getLocalPort())));
            assertThrows(IllegalArgumentException.class, () -> client.setConnectTimeout(Duration.ZERO));
        }
    }

    @Test
    void refusesARackOrSlotOutOfRange() {
        try (Client client = new Client()) {
            assertThrows(IllegalArgumentException.class, () -> client.connect("127.0.0.1", 8, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> client.connect("127.0.0.1", 0, 32, 1));
        }
    }

    @Test
    void stopDoesNotWaitForALockedArea() throws Exception {
        try (Server server = new Server(); Client client = new Client()) {
            server.registerArea(Area.DB, 1, new byte[4]);
            client.connect("127.0.0.1", 0, 1, server.start("127.0.0.1", 0));
            server.lockArea(Area.DB, 1);
            CompletableFuture<Void> write = client.asDbWrite(1, 0, new byte[] {1});
            Thread.sleep(200); // let the request reach the lock
            assertTimeoutPreemptively(Duration.ofSeconds(3), server::stop);
            assertThrows(Exception.class, () -> write.get(5, TimeUnit.SECONDS));
            assertArrayEquals(new byte[4], server.getArea(Area.DB, 1));
        }
    }

    /** Empty data TPDUs that never end the reply, each within the timeout: the timeout bounds the whole reply. */
    @Test
    void aReplyThatTricklesInTimesOutAndClosesTheSocket() throws Exception {
        try (ServerSocket server = listen(); Client client = new Client()) {
            CompletableFuture<Void> plc = plc(server, ss -> {
                try (Socket s = ss.accept()) {
                    handshake(s);
                    readFrame(s);
                    try {
                        while (true) {
                            sendTpdu(s, false, new byte[0]);
                            Thread.sleep(100);
                        }
                    } catch (IOException e) {
                        return; // the client closed its socket
                    }
                }
            });
            client.setReceiveTimeout(Duration.ofMillis(500));
            client.connect("127.0.0.1", 0, 1, server.getLocalPort());
            assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> assertThrows(S7ConnectionException.class, () -> client.dbRead(1, 0, 4)));
            assertFalse(client.isConnected());
            plc.get(5, TimeUnit.SECONDS);
        }
    }
}
