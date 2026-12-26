package io.github.gijzelaerr.s7;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Typed values, tag addresses and DB specifications, with the answers python-snap7 gives. */
class TypedValuesTest {

    @Test
    void timeValues() {
        byte[] b = new byte[4];
        Util.setTime(b, 0, "-1:2:3:4.5");
        assertEquals("fa68f64c", Hex.encode(b));
        assertEquals("-1:2:3:4.500", Util.getTime(b, 0));

        byte[] s5 = new byte[2];
        Util.setS5time(s5, 0, Duration.ofMillis(12300));
        assertEquals("1123", Hex.encode(s5));
        assertEquals("0:00:12.300000", Util.getS5time(s5, 0));

        byte[] dt = Hex.decode("2403051234567893");
        assertEquals("2024-03-05T12:34:56.789000", Util.getDt(dt, 0));
    }

    @Test
    void strings() {
        byte[] b = new byte[10];
        Util.setString(b, 0, "hi", 8);
        assertEquals("08026869202020202020", Hex.encode(b));
        assertEquals("hi", Util.getString(b, 0));
    }

    @Test
    void integersAndBits() {
        byte[] b = new byte[8];
        Util.setInt(b, 0, -2);
        Util.setBool(b, 2, 3, true);
        Util.setDint(b, 4, 70000);
        assertEquals(-2, Util.getInt(b, 0));
        assertTrue(Util.getBool(b, 2, 3));
        assertEquals(8, Util.getByte(b, 2));
        assertEquals(70000, Util.getDint(b, 4));
        assertThrows(IndexOutOfBoundsException.class, () -> Util.getDint(b, 6));
    }

    @Test
    void tagAddresses() {
        Tag real = Tags.parseTag("DB5,R12", false, "");
        assertEquals(Area.DB, real.area());
        assertEquals(5, real.dbNumber());
        assertEquals(12, real.byteOffset());
        assertEquals("REAL", real.datatype());
        assertEquals("DB5,R12", real.toString());

        Tag marker = Tags.parseTag("M10.2", false, "");
        assertEquals(Area.MK, marker.area());
        assertEquals(2, marker.bit());
        assertEquals("BOOL", marker.datatype());

        Tag text = Tags.parseTag("DB1,S20.10", false, "");
        assertEquals("STRING[10]", text.datatype());
        assertEquals("DB1,S20.10", text.toString());

        Tag word = Tags.parseTag("%DB1.DBW4:INT", false, "");
        assertEquals(4, word.byteOffset());
        assertEquals("DB1:4:INT", word.toString());

        Tag array = Tags.parseTag("DB1:10:INT[3]");
        assertEquals(3, array.count());
        assertEquals(6, array.size());
        assertEquals("DB2.DBX4.3:BOOL", Tags.parseTag("DB2.DBX4.3:BOOL").toString());
        for (String address : new String[] {"DB1.DBX9.4:BOOL[6]", "M9.4:BOOL[6]", "I0.0:BOOL[16]"}) {
            assertEquals(address, Tags.parseTag(address).toString());
        }

        assertThrows(IllegalArgumentException.class, () -> Tags.parseTag("M10.2"));
    }

    @Test
    void dbSpecification() {
        String spec = "0 a INT\n2.1 flag BOOL\n# c\n4 s STRING[4]\n";
        Map<String, Db.Entry> parsed = Db.parseSpecification(spec);
        assertEquals(new Db.Entry("2.1", "BOOL"), parsed.get("flag"));
        assertEquals(3, parsed.size());

        Db.Row row = new Db.Row(Hex.decode("0007020004026869" + "0000"), spec);
        assertEquals(7, row.get("a"));
        assertEquals(true, row.get("flag", Boolean.class));
        assertThrows(IllegalArgumentException.class, () -> row.get("a", String.class));
        assertEquals("hi", row.get("s"));
        row.set("a", 9);
        assertArrayEquals(Hex.decode("0009"), java.util.Arrays.copyOf(row.getData(), 2));
    }

    @Test
    void processImagePartitionRecords() {
        // LENTHDR 4, N_DR 2; the reserved byte (0xAA) and the trailing 0xFF are not read.
        byte[] raw = {0, 4, 0, 2, 0, 3, 1, 0, 3, 0x0C, 61, (byte) 0xAA, (byte) 0xFF};
        assertEquals(java.util.List.of(new Client.ProcessImagePartition(0, 3, 1),
                new Client.ProcessImagePartition(3, 0x0C, 61)), Szl.processImagePartitions(raw));
        assertTrue(Szl.processImagePartitions(new byte[] {0, 4, 0, 0}).isEmpty());
        for (byte[] bad : new byte[][] {{}, {0, 4, 0}, {0, 8, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0}, {0, 4, 0, 2, 0, 0, 0, 0},
                {0, 4, 0, 1, 0, 0, 0}}) {
            assertThrows(S7ProtocolException.class, () -> Szl.processImagePartitions(bad));
        }
    }
}
