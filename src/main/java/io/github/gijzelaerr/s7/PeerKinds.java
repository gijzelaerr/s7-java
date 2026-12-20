package io.github.gijzelaerr.s7;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The decoder oracle's LOGO!, Partner, PPI and PN-DCP kinds. */
final class PeerKinds {

    private PeerKinds() {
    }

    private static String accept(List<String> fields) {
        return fields.isEmpty() ? "accept" : "accept " + String.join(" ", fields);
    }

    private static String accept(String... fields) {
        return accept(Arrays.asList(fields));
    }

    private static String dashHex(byte[] b) {
        return b.length == 0 ? "-" : Hex.encode(b);
    }

    private static byte[] hex(String s) throws OracleModels.Refused {
        return OracleModels.hexOrRefuse(s);
    }

    /** A natural number, as the oracle reads one, capped at {@link Integer#MAX_VALUE}. */
    private static int nat(String s) throws OracleModels.Refused {
        BigInteger n = OracleModels.toNat(s);
        return n.bitLength() < 31 ? n.intValue() : Integer.MAX_VALUE;
    }

    private static void need(List<String> a, int n) throws OracleModels.Refused {
        if (a.size() != n + 1) {
            throw new OracleModels.Refused();
        }
    }

    static String answer(List<String> a) throws OracleModels.Refused {
        return switch (a.get(0)) {
            case "logo" -> logo(a);
            case "logowrite" -> logoWrite(a);
            case "partner" -> {
                need(a, 1);
                PartnerFrames.BsendUnit u = PartnerFrames.decodeBsend(hex(a.get(1)));
                yield accept(Integer.toString(u.pduRef()), Integer.toString(u.sequence()), Integer.toString(u.duRef()),
                        u.last() ? "1" : "0", Long.toString(u.rid()),
                        u.blockLength() >= 0 ? Integer.toString(u.blockLength()) : "-", Hex.encode(u.payload()));
            }
            case "partnerack" -> {
                need(a, 1);
                PartnerFrames.Ack ack = PartnerFrames.decodeAck(hex(a.get(1)));
                yield accept(Integer.toString(ack.pduRef()), Integer.toString(ack.sequence()),
                        Integer.toString(ack.errorCode()));
            }
            case "usend" -> {
                need(a, 1);
                PartnerFrames.UsendFrame f = PartnerFrames.decodeUsend(hex(a.get(1)));
                List<String> out = new ArrayList<>(List.of(Integer.toString(f.pduRef()), Long.toString(f.rid())));
                for (byte[] x : f.items()) {
                    out.add(dashHex(x));
                }
                yield accept(out);
            }
            case "bsendrecv" -> bsendRecv(a);
            case "ppiframe" -> {
                need(a, 1);
                yield accept(ppiFields(Ppi.decodeFrame(hex(a.get(1)))));
            }
            case "ppiread" -> {
                need(a, 1);
                ByteArrayInputStream in = new ByteArrayInputStream(hex(a.get(1)));
                try {
                    List<String> out = ppiFields(Ppi.readFrame(in));
                    out.add(dashHex(in.readAllBytes()));
                    yield accept(out);
                } catch (S7ConnectionException e) {
                    yield accept("error", "timeout", dashHex(in.readAllBytes()));
                } catch (S7ProtocolException e) {
                    yield accept("error", "protocol", dashHex(in.readAllBytes()));
                }
            }
            case "ppiencode" -> {
                need(a, 5);
                byte[] d = hex(a.get(5));
                int dst = nat(a.get(2));
                int src = nat(a.get(3));
                int ctl = nat(a.get(4));
                yield accept(dashHex(switch (a.get(1)) {
                    case "sd1" -> Ppi.encodeSd1(dst, src, ctl);
                    case "sd2" -> Ppi.encodeSd2(dst, src, ctl, d);
                    case "sd3" -> Ppi.encodeSd3(dst, src, ctl, d);
                    default -> throw new OracleModels.Refused();
                }));
            }
            case "ppiexchange" -> ppiExchange(a);
            case "ppireq" -> ppiRequest(a);
            case "dcpidentify" -> {
                need(a, 3);
                byte[] dst = hex(a.get(1));
                byte[] src = hex(a.get(2));
                BigInteger xid = OracleModels.toNat(a.get(3));
                if (dst.length != 6 || src.length != 6 || xid.bitLength() > 32) {
                    throw new OracleModels.Refused();
                }
                yield accept(dashHex(Discovery.encodeIdentifyRequest(dst, src, xid.longValue())));
            }
            case "dcpresponse" -> {
                need(a, 3);
                byte[] mac = hex(a.get(1));
                BigInteger xid = OracleModels.toNat(a.get(2));
                Discovery.Frame f = Discovery.decodeIdentifyResponse(hex(a.get(3)));
                if (!Arrays.equals(f.destination(), mac) || !BigInteger.valueOf(f.xid()).equals(xid)) {
                    yield "accept ignored";
                }
                Discovery.Device d = Discovery.deviceOf(f);
                yield accept("device", dashHex(d.name().getBytes(StandardCharsets.UTF_8)), dashHex(d.ip()),
                        dashHex(d.netmask()), dashHex(d.gateway()), dashHex(d.family().getBytes(StandardCharsets.UTF_8)),
                        dashHex(d.mac()));
            }
            case "serverjob", "serversession" -> server(a);
            default -> throw new OracleModels.Refused();
        };
    }

    private static String server(List<String> a) throws OracleModels.Refused {
        need(a, 4);
        int cpu = nat(a.get(1)) & 0xFF;
        String[] c = a.get(2).split("\\.", -1);
        if (c.length != 8) {
            throw new OracleModels.Refused();
        }
        int[] f = new int[8];
        for (int i = 0; i < 8; i++) {
            f[i] = nat(c[i]);
        }
        ServerJobs.Clock now = new ServerJobs.Clock(f[0], f[1], f[2], f[3], f[4], f[5], f[6], f[7]);
        List<ServerJobs.MemArea> mem = new ArrayList<>();
        if (!a.get(3).equals("-")) {
            for (String text : a.get(3).split(",", -1)) {
                String[] p = text.split("\\.", -1);
                if (p.length != 4) {
                    throw new OracleModels.Refused();
                }
                mem.add(new ServerJobs.MemArea(nat(p[0]) & 0xFF, nat(p[1]), hex(p[3]), p[2].equals("1")));
            }
        }
        if (a.get(0).equals("serversession")) {
            ServerJobs.Conversation conv = ServerJobs.session(now, cpu, mem, hex(a.get(4)));
            return accept(dashHex(conv.sent()), Integer.toString(conv.cpu()), showAreas(mem));
        }
        List<byte[]> pdus = new ArrayList<>();
        for (String h : a.get(4).split(",", -1)) {
            pdus.add(hex(h));
        }
        ServerJobs.Served served = ServerJobs.serveAll(now, cpu, mem, pdus);
        List<String> texts = new ArrayList<>();
        for (List<byte[]> frames : served.sent()) {
            if (frames.isEmpty()) {
                texts.add("-");
                continue;
            }
            List<String> fs = new ArrayList<>();
            for (byte[] fr : frames) {
                fs.add(dashHex(fr));
            }
            texts.add(String.join("+", fs));
        }
        return accept(String.join(";", texts), Integer.toString(served.cpu()), showAreas(mem));
    }

    private static String showAreas(List<ServerJobs.MemArea> mem) {
        if (mem.isEmpty()) {
            return "-";
        }
        List<String> parts = new ArrayList<>();
        for (ServerJobs.MemArea m : mem) {
            parts.add(m.code() + "." + m.index() + "." + (m.readOnly() ? "1" : "0") + "." + dashHex(m.data()));
        }
        return String.join(",", parts);
    }

    private static String logo(List<String> a) throws OracleModels.Refused {
        need(a, 2);
        String address = OracleModels.utf8(hex(a.get(1)));
        byte[] data = hex(a.get(2));
        Logo.VmAddress v = Logo.VmAddress.parse(address);
        String value = data.length == v.size() ? Long.toString(v.decode(data)) : "-";
        return accept(v.kind().text(), Long.toString(v.start()), Long.toString(v.offset()), Integer.toString(v.size()),
                Hex.encode(v.toString().getBytes(StandardCharsets.UTF_8)), value);
    }

    private static String logoWrite(List<String> a) throws OracleModels.Refused {
        need(a, 3);
        String address = OracleModels.utf8(hex(a.get(1)));
        BigInteger value = OracleModels.toInt(a.get(2));
        byte[] cur = hex(a.get(3));
        if (cur.length != 1 || value.bitLength() > 63) {
            throw new OracleModels.Refused();
        }
        Logo.VmAddress v = Logo.VmAddress.parse(address);
        return accept(Long.toString(v.offset()), Hex.encode(v.encode(value.longValue(), cur[0] & 0xFF)));
    }

    private static String bsendRecv(List<String> a) throws OracleModels.Refused {
        need(a, 2);
        int counter = nat(a.get(1));
        List<byte[]> frames = new ArrayList<>();
        if (!a.get(2).equals("-")) {
            for (String h : a.get(2).split(",", -1)) {
                byte[] d = hex(h);
                try {
                    PartnerFrames.decodeBsend(d);
                } catch (S7ProtocolException e) {
                    PartnerFrames.decodeUsend(d);
                }
                frames.add(d);
            }
        }
        PartnerFrames.Trace t;
        try {
            t = PartnerFrames.receiveTrace(counter, frames);
        } catch (S7ProtocolException e) {
            return "accept error";
        }
        String acks = "-";
        if (!t.acks().isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (PartnerFrames.Ack ack : t.acks()) {
                parts.add(ack.pduRef() + "." + ack.sequence());
            }
            acks = String.join(",", parts);
        }
        String outcome = "incomplete";
        if (t.received() != null) {
            outcome = t.received().usend() ? "usend" : "block:" + dashHex(t.received().items().get(0));
        }
        return accept(outcome, acks, Integer.toString(t.counter()));
    }

    private static List<String> ppiFields(Ppi.Frame f) {
        List<String> out = new ArrayList<>();
        switch (f.type()) {
            case Ppi.SC -> out.addAll(List.of("sc", "-", "-", "-", "-"));
            case Ppi.SD1 -> out.addAll(List.of("sd1", Integer.toString(f.destination()), Integer.toString(f.source()),
                    Integer.toString(f.control()), "-"));
            default -> out.addAll(List.of(f.type() == Ppi.SD3 ? "sd3" : "sd2", Integer.toString(f.destination()),
                    Integer.toString(f.source()), Integer.toString(f.control()), dashHex(f.payload())));
        }
        return out;
    }

    /** A serial port output that records every write. */
    private static final class Recorder extends OutputStream {
        final List<byte[]> writes = new ArrayList<>();

        @Override
        public void write(int b) {
            writes.add(new byte[] {(byte) b});
        }

        @Override
        public void write(byte[] b, int off, int len) {
            writes.add(Arrays.copyOfRange(b, off, off + len));
        }
    }

    private static String ppiExchange(List<String> a) throws OracleModels.Refused {
        need(a, 5);
        int station = nat(a.get(1));
        int local = nat(a.get(2));
        int retries = Math.min(nat(a.get(3)), 1 << 16);
        byte[] pdu = hex(a.get(4));
        ByteArrayInputStream in = new ByteArrayInputStream(hex(a.get(5)));
        Recorder rec = new Recorder();
        String result;
        try {
            result = "ok:" + dashHex(new Ppi.Transport(in, rec, station, local, retries).exchange(pdu));
        } catch (IllegalArgumentException e) {
            result = "value";
        } catch (S7ProtocolException e) {
            result = "protocol";
        } catch (S7Exception e) {
            result = "connection";
        }
        String writes = "-";
        if (!rec.writes.isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (byte[] w : rec.writes) {
                parts.add(dashHex(w));
            }
            writes = String.join(",", parts);
        }
        return accept(writes, result, dashHex(in.readAllBytes()));
    }

    private static String ppiRequest(List<String> a) throws OracleModels.Refused {
        need(a, 6);
        Ppi.Area area;
        try {
            area = Ppi.Area.valueOf(a.get(3).toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new OracleModels.Refused();
        }
        if (!a.get(3).equals(a.get(3).toLowerCase(java.util.Locale.ROOT))) {
            throw new OracleModels.Refused();
        }
        int ref = nat(a.get(2));
        int start = nat(a.get(4));
        int pdu = nat(a.get(6));
        if (ref > 0xFFFF) {
            throw new OracleModels.Refused();
        }
        byte[] b = switch (a.get(1)) {
            case "read" -> Ppi.encodeReadRequest(ref, area, start, nat(a.get(5)), pdu);
            case "write" -> Ppi.encodeWriteRequest(ref, area, start, hex(a.get(5)), pdu);
            default -> throw new OracleModels.Refused();
        };
        return accept(dashHex(b));
    }

}
