package io.github.gijzelaerr.s7;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The client against a server emulator: python-snap7's ({@link EmulatorTest}) or this library's
 * ({@link JavaServerTest}), each with the areas {@code integration/emulator.py} registers.
 */
abstract class EmulatorTests {

    /** The emulator's address, {@code host:port}. */
    abstract String address();

    private Client client;

    @BeforeEach
    void connect() {
        String address = address();
        int colon = address.lastIndexOf(':');
        client = new Client();
        client.connect(address.substring(0, colon), 0, 1, Integer.parseInt(address.substring(colon + 1)));
    }

    @AfterEach
    void disconnect() {
        client.close();
    }

    @Test
    void negotiatesAPdu() {
        assertTrue(client.isConnected());
        assertTrue(client.getPduLength() >= 240, "PDU length " + client.getPduLength());
    }

    @Test
    void readsAndWritesADataBlock() {
        assertArrayEquals(new byte[] {10, 11, 12, 13, 14, 15}, client.dbRead(1, 10, 6));
        client.dbWrite(2, 40004, new byte[] {1, 2, 3});
        assertArrayEquals(new byte[] {0, 1, 2, 3, 0}, client.dbRead(2, 40003, 5));
    }

    @Test
    void readsAndWritesTypedTags() {
        client.writeTag("DB2:30000:INT", -1234);
        assertEquals(-1234, client.readTag("DB2:30000:INT", Integer.class));
        client.writeTag("DB2.DBX30002.5:BOOL", true);
        assertEquals(true, client.readTag("DB2.DBX30002.5:BOOL", Boolean.class));
        assertEquals(32, client.dbRead(2, 30002, 1)[0]);
        assertThrows(IllegalArgumentException.class, () -> client.readTag("DB2:30000:INT", String.class));
        assertEquals((Object) (-1234), client.readTag("DB2:30000:INT", Object.class));
        client.dbWriteArray(2, 30010, List.of(1, -2, 3), ">h");
        assertEquals(List.of(1, -2, 3), client.dbReadArray(2, 30010, 3, ">h", Integer.class));
        assertEquals(List.of(1, -2, 3), client.readTagArray("DB2:30010:INT[3]", Integer.class));
        assertThrows(IllegalArgumentException.class, () -> client.readTagArray("DB2:30010:INT", Integer.class));
        client.dbWriteReal(2, 30004, 1.5f);
        assertEquals(1.5f, client.dbReadReal(2, 30004));
        java.util.List<Object> values = client.readTags(java.util.List.of(
                Tags.parseTag("DB2:30000:INT"), Tags.parseTag("DB2:30004:REAL")));
        assertEquals(java.util.List.of(-1234, 1.5f), values);
    }

    @Test
    void readsAndWritesLogoVariableMemory() {
        String address = address();
        int colon = address.lastIndexOf(':');
        try (Logo logo = new Logo()) {
            logo.connect(address.substring(0, colon), 0x1000, 0x2000, Integer.parseInt(address.substring(colon + 1)));
            String[] addresses = {"V1200", "VW1202", "VD1204", "V1209.6"};
            long[] values = {171, -1234, -123456789, 1};
            for (int i = 0; i < addresses.length; i++) {
                logo.write(addresses[i], values[i]);
                assertEquals(values[i], logo.read(addresses[i]), addresses[i]);
            }
            assertEquals((byte) (1209 % 256 | 0x40), logo.dbRead(1, 1209, 1)[0], "setting bit 6 changed other bits");
        }
    }

    @Test
    void splitsTransfersLargerThanAPdu() {
        byte[] data = new byte[5000];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i * 7);
        }
        client.dbWrite(2, 1000, data);
        assertArrayEquals(data, client.dbRead(2, 1000, data.length));
        byte[] whole = client.dbRead(1, 0, 1024);
        for (int i = 0; i < whole.length; i++) {
            assertEquals((byte) i, whole[i], "DB1[" + i + "]");
        }
    }

    @Test
    void readsAndWritesEveryArea() {
        client.mbWrite(4, new byte[] {9, 8, 7});
        assertArrayEquals(new byte[] {9, 8, 7}, client.mbRead(4, 3));
        client.ebWrite(4, new byte[] {1, 2});
        assertArrayEquals(new byte[] {1, 2}, client.ebRead(4, 2));
        client.abWrite(4, new byte[] {3, 4});
        assertArrayEquals(new byte[] {3, 4}, client.abRead(4, 2));
        client.tmWrite(4, new byte[] {0, 5, 0, 6});
        assertArrayEquals(new byte[] {0, 5, 0, 6}, client.tmRead(4, 2));
        client.ctWrite(4, new byte[] {0x12, 0x34});
        assertArrayEquals(new byte[] {0x12, 0x34}, client.ctRead(4, 1));
    }

    @Test
    void readsAndWritesSeveralVariables() {
        client.writeMultiVars(List.of(
                new Client.Item(Area.DB, 3, 20, 1, new byte[] {(byte) 0xaa}),
                new Client.Item(Area.MK, 0, 50, 2, new byte[] {(byte) 0xbb, (byte) 0xcc})));
        List<byte[]> reads = client.readMultiVars(List.of(
                new Client.Item(Area.DB, 3, 20, 1, null),
                new Client.Item(Area.MK, 0, 50, 2, null),
                new Client.Item(Area.DB, 1, 100, 3, null)));
        assertArrayEquals(new byte[] {(byte) 0xaa}, reads.get(0));
        assertArrayEquals(new byte[] {(byte) 0xbb, (byte) 0xcc}, reads.get(1));
        assertArrayEquals(new byte[] {100, 101, 102}, reads.get(2));
    }

    @Test
    void optimizedReadsMatchPlainReads() {
        client.setUseOptimizer(true);
        List<Client.Item> items = new ArrayList<>();
        for (int i = 0; i < 45; i++) {
            items.add(new Client.Item(Area.DB, 1, i * 3, 2, null));
        }
        List<byte[]> reads = client.readMultiVars(items);
        for (int i = 0; i < items.size(); i++) {
            assertArrayEquals(new byte[] {(byte) (i * 3), (byte) (i * 3 + 1)}, reads.get(i), "item " + i);
        }
    }

    @Test
    void refusesAnUnknownDataBlockAndKeepsTheConnection() {
        S7Exception refused = assertThrows(S7Exception.class, () -> client.dbRead(999, 0, 4));
        assertEquals(0x0A, refused.getErrorCode().orElseThrow());
        refused = assertThrows(S7Exception.class, () -> client.dbWrite(999, 0, new byte[4]));
        assertTrue(refused.getErrorCode().isPresent(), refused::toString);
        assertTrue(new S7Exception("no reply").getErrorCode().isEmpty());
        assertArrayEquals(new byte[] {0}, client.dbRead(1, 0, 1));
    }

    @Test
    void readsSzlAndCpuInformation() {
        byte[] ids = client.readSzlList();
        assertEquals(14, ids.length);
        assertEquals(0x00A0, Protocol.u16(ids, 6));
        assertEquals(1, client.readDiagnosticBuffer().size());
        assertEquals(0x4302, client.readDiagnosticBuffer().get(0).eventId());
        Szl state = client.readSzl(0x0424, 0);
        assertTrue(state.nDr() >= 1);
        assertNotNull(client.getCpuState());
        assertNotNull(client.getCpuInfo());
        assertNotNull(client.getCpInfo());
        assertNotNull(client.getOrderCode());
        // Like an S7-1200/1500, the emulator refuses SZL 0x0025 (process image partitions); the connection stays usable.
        assertThrows(S7ProtocolException.class, client::readProcessImagePartitions);
        assertTrue(client.isConnected());
    }

    @Test
    void readsAndSetsTheClock() {
        assertNotNull(client.getPlcDateTime());
        client.setPlcDateTime(LocalDateTime.of(2024, 2, 29, 13, 14, 15, 160_000_000));
    }

    @Test
    void listsBlocksAndReadsBlockInformation() {
        BlocksList counts = client.listBlocks();
        assertTrue(counts.dbCount() >= 3, counts.toString());
        assertTrue(client.listBlocksOfType(Block.DB, 1024).contains(1));
        assertEquals(1, client.getBlockInfo(Block.DB, 1).blkNumber());
    }

    @Test
    void uploadsAndDownloadsABlock() {
        // Snap7's block layout: 36-byte header, the MC7 code (DB1, 2048 bytes), a 56-byte footer.
        byte[] full = client.fullUpload(Block.DB, 1);
        assertEquals(36 + 2048 + 56, full.length);
        byte[] code = client.upload(1);
        assertEquals(2048, code.length);
        assertArrayEquals(java.util.Arrays.copyOfRange(full, 36, 36 + 2048), code);
        // The uploaded block downloads back into a DB of its MC7 size: only the MC7 code is stored.
        byte[] before = client.dbRead(2, 2048, 8);
        client.download(full, 2);
        assertArrayEquals(java.util.Arrays.copyOf(code, 16), client.dbRead(2, 0, 16));
        assertArrayEquals(before, client.dbRead(2, 2048, 8));
        byte[] block = new byte[100];
        for (int i = 0; i < block.length; i++) {
            block[i] = (byte) (200 - i);
        }
        client.download(block, 3);
        assertArrayEquals(java.util.Arrays.copyOf(block, 10), client.dbRead(3, 0, 10));
    }

    @Test
    void controlsTheCpu() {
        client.plcStop();
        assertEquals(CpuState.STOP, client.getCpuState());
        client.plcHotStart();
        assertEquals(CpuState.RUN, client.getCpuState());
    }
}
