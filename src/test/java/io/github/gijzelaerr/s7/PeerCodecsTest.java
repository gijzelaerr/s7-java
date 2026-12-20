package io.github.gijzelaerr.s7;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** LOGO! addresses, Partner frames, PPI frames and DCP frames. */
class PeerCodecsTest {

    @Test
    void logoAddresses() {
        assertEquals(new Logo.VmAddress(Logo.Kind.BIT, 83), Logo.VmAddress.parse("V10.3"));
        assertEquals(new Logo.VmAddress(Logo.Kind.BYTE, 10), Logo.VmAddress.parse("V10"));
        assertEquals(new Logo.VmAddress(Logo.Kind.WORD, 20), Logo.VmAddress.parse("VW20"));
        assertEquals("VD30", Logo.VmAddress.parse("VD30").toString());
        for (String bad : new String[] {"", "V", "V10.8", "V12345.1", "VW", "M10", "V1.2.3", "VW-1"}) {
            assertThrows(IllegalArgumentException.class, () -> Logo.VmAddress.parse(bad), bad);
        }
        Logo.VmAddress w = Logo.VmAddress.parse("VW0");
        assertArrayEquals(new byte[] {(byte) 0xFF, (byte) 0xFE}, w.encode(-2, 0));
        assertEquals(-2, w.decode(new byte[] {(byte) 0xFF, (byte) 0xFE}));
        assertThrows(IllegalArgumentException.class, () -> w.encode(40000, 0));
        assertArrayEquals(new byte[] {(byte) 0x80}, Logo.VmAddress.parse("V0.3").encode(0, 0x88));
    }

    @Test
    void partnerFrames() {
        byte[] data = new byte[1000];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) i;
        }
        List<byte[]> units = PartnerFrames.bsendChunks(480 - 36, 480 - 34, data);
        assertEquals(3, units.size());
        assertEquals(110, units.get(2).length);
        List<byte[]> frames = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            PartnerFrames.BsendUnit u = new PartnerFrames.BsendUnit(10 + i, i == 0 ? 0 : 1, 2, i == 2, 0x01020304L,
                    i == 0 ? data.length : -1, units.get(i));
            byte[] frame = PartnerFrames.encodeBsend(u);
            PartnerFrames.BsendUnit back = PartnerFrames.decodeBsend(frame);
            assertEquals(u.pduRef(), back.pduRef());
            assertEquals(u.blockLength(), back.blockLength());
            assertArrayEquals(u.payload(), back.payload());
            frames.add(frame);
        }
        PartnerFrames.Trace t = PartnerFrames.receiveTrace(255, frames);
        assertEquals(0x01020304L, t.received().rid());
        assertArrayEquals(data, t.received().items().get(0));
        assertEquals(1, t.counter());
        assertEquals(List.of(new PartnerFrames.Ack(10, 1, 0), new PartnerFrames.Ack(11, 1, 0),
                new PartnerFrames.Ack(12, 1, 0)), t.acks());
        assertNull(PartnerFrames.receiveTrace(1, frames.subList(0, 2)).received());

        PartnerFrames.Ack ack = new PartnerFrames.Ack(0x1234, 9, 0);
        assertEquals(ack, PartnerFrames.decodeAck(PartnerFrames.encodeAck(ack)));

        byte[] usend = PartnerFrames.encodeUsend(new PartnerFrames.UsendFrame(3, 5,
                List.of(new byte[] {1}, new byte[] {2, 3}, new byte[0])));
        PartnerFrames.UsendFrame back = PartnerFrames.decodeUsend(usend);
        assertEquals(3, back.items().size());
        assertArrayEquals(new byte[] {2, 3}, back.items().get(1));
        byte[] longer = java.util.Arrays.copyOf(usend, usend.length + 1);
        assertThrows(S7ProtocolException.class, () -> PartnerFrames.decodeUsend(longer));
    }

    @Test
    void ppiFrames() {
        byte[] sd2 = Ppi.encodeSd2(2, 0, 0x6C, new byte[] {0x32, 0x01});
        assertEquals("6805056802006c3201", Hex.encode(sd2).substring(0, 18));
        Ppi.Frame f = Ppi.decodeFrame(sd2);
        assertEquals(Ppi.SD2, f.type());
        assertArrayEquals(new byte[] {0x32, 0x01}, f.payload());
        assertThrows(S7ProtocolException.class, () -> Ppi.decodeFrame(new byte[] {0x10, 2, 0, 0x5C, 0, 0x16}));
        assertThrows(IllegalArgumentException.class, () -> Ppi.encodeSd1(127, 0, 0));

        // a station that acknowledges, makes the master poll once more, then answers
        byte[] reply = Ppi.encodeSd2(0, 2, 0x08, new byte[] {0x32, 0x03});
        byte[] stream = new byte[2 + reply.length];
        stream[0] = (byte) Ppi.SC;
        stream[1] = (byte) Ppi.SC;
        System.arraycopy(reply, 0, stream, 2, reply.length);
        ByteArrayOutputStream written = new ByteArrayOutputStream();
        byte[] got = new Ppi.Transport(new ByteArrayInputStream(stream), written).exchange(new byte[] {0x32, 0x01});
        assertArrayEquals(new byte[] {0x32, 0x03}, got);
        assertEquals(Hex.encode(sd2) + Hex.encode(Ppi.encodeSd1(2, 0, 0x5C)) + Hex.encode(Ppi.encodeSd1(2, 0, 0x7C)),
                Hex.encode(written.toByteArray()));

        byte[] read = Ppi.encodeReadRequest(1, Ppi.Area.V, 100, 4, 240);
        assertEquals("320100000001000e00000401120a10020004000184000320", Hex.encode(read));
        assertThrows(IllegalArgumentException.class, () -> Ppi.encodeWriteRequest(1, Ppi.Area.AI, 0, new byte[3], 240));
    }

    @Test
    void dcpFrames() {
        byte[] src = {2, 0, 0, 0, 0, 1};
        byte[] req = Discovery.encodeIdentifyRequest(Discovery.MULTICAST, src, 0x01020304L);
        assertEquals("010ecf0000000200000000018892fefe0500010203040080" + "0004ffff0000", Hex.encode(req));
        Discovery.Frame f = Discovery.decodeFrame(req);
        assertEquals(0xFEFE, f.frameId());
        assertEquals(0x01020304L, f.xid());

        byte[] plc = {0, 0x1B, 0x1B, 1, 2, 3};
        byte[] name = "plc1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] nameValue = new byte[2 + name.length];
        System.arraycopy(name, 0, nameValue, 2, name.length);
        byte[] ip = {0, 0, (byte) 192, (byte) 168, 0, 10, (byte) 255, (byte) 255, (byte) 255, 0, (byte) 192,
            (byte) 168, 0, 1};
        byte[] resp = Discovery.encodeFrame(new Discovery.Frame(src, plc, 0xFEFF, 5, 1, 0x01020304L, 0,
                List.of(new Discovery.Block(2, 2, nameValue), new Discovery.Block(1, 2, ip)), new byte[0]));
        Discovery.Device d = Discovery.deviceOf(Discovery.decodeIdentifyResponse(resp));
        assertEquals("plc1", d.name());
        assertArrayEquals(new byte[] {(byte) 192, (byte) 168, 0, 10}, d.ip());
        assertArrayEquals(plc, d.mac());
        assertThrows(S7ProtocolException.class, () -> Discovery.decodeIdentifyResponse(req));
    }
}
