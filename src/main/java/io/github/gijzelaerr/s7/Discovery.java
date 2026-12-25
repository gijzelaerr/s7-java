package io.github.gijzelaerr.s7;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * PROFINET DCP Identify: the discovery python-snap7's {@code snap7.discovery} does through pnio-dcp, following
 * s7-lean's Discovery model. The codecs are pure; {@link #discover} and {@link #identify} need a {@link FrameConn}
 * that sends and receives raw Ethernet frames, which the JDK cannot do on its own (use a pcap binding).
 */
public final class Discovery {

    private Discovery() {
    }

    /** The address Identify-All requests go to. */
    public static final byte[] MULTICAST = {0x01, 0x0E, (byte) 0xCF, 0x00, 0x00, 0x00};

    /**
     * One DCP data block.
     *
     * @param option    the option
     * @param suboption the suboption
     * @param value     the value
     */
    public record Block(int option, int suboption, byte[] value) {
    }

    /**
     * A DCP frame on Ethernet.
     *
     * @param destination the destination MAC address
     * @param source      the source MAC address
     * @param frameId     the frame ID
     * @param serviceId   the service ID
     * @param serviceType the service type
     * @param xid         the transaction ID
     * @param delay       the response delay; reserved (0) in responses
     * @param blocks      the data blocks
     * @param padding     the Ethernet padding after the data
     */
    public record Frame(byte[] destination, byte[] source, int frameId, int serviceId, int serviceType, long xid,
            int delay, List<Block> blocks, byte[] padding) {
    }

    /**
     * A device as python-snap7's discovery reports it.
     *
     * @param name    the name of station
     * @param ip      the IPv4 address (4 bytes, or empty)
     * @param netmask the netmask
     * @param gateway the gateway
     * @param family  the device family
     * @param mac     the MAC address
     */
    public record Device(String name, byte[] ip, byte[] netmask, byte[] gateway, String family, byte[] mac) {
    }

    /** Sends and receives raw Ethernet frames of EtherType 0x8892. */
    public interface FrameConn {
        /** Sends one frame. */
        void writeFrame(byte[] frame);

        /** The next frame, or {@code null} once {@code deadlineNanos} ({@link System#nanoTime()}) has passed. */
        byte[] readFrame(long deadlineNanos);

        /** The MAC address frames are sent from. */
        byte[] hardwareAddress();
    }

    private static int u16(byte[] b, int i) {
        return (b[i] & 0xFF) << 8 | b[i + 1] & 0xFF;
    }

    /** Writes a DCP frame. */
    public static byte[] encodeFrame(Frame f) {
        if (f.destination().length != 6 || f.source().length != 6) {
            throw new IllegalArgumentException("MAC addresses must be 6 bytes");
        }
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (Block b : f.blocks()) {
            if (b.value().length > 0xFFFF) {
                throw new IllegalArgumentException("DCP block too long");
            }
            data.write(b.option());
            data.write(b.suboption());
            data.write(b.value().length >> 8);
            data.write(b.value().length);
            data.writeBytes(b.value());
            if (b.value().length % 2 == 1) {
                data.write(0);
            }
        }
        if (data.size() > 0xFFFF) {
            throw new IllegalArgumentException("DCP data too long");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(f.destination());
        out.writeBytes(f.source());
        long x = f.xid();
        out.writeBytes(new byte[] {(byte) 0x88, (byte) 0x92, (byte) (f.frameId() >> 8), (byte) f.frameId(),
            (byte) f.serviceId(), (byte) f.serviceType(), (byte) (x >> 24), (byte) (x >> 16), (byte) (x >> 8), (byte) x,
            (byte) (f.delay() >> 8), (byte) f.delay(), (byte) (data.size() >> 8), (byte) data.size()});
        out.writeBytes(data.toByteArray());
        out.writeBytes(f.padding());
        return out.toByteArray();
    }

    /** Reads a DCP frame strictly: every length must match and block padding must be zero. */
    public static Frame decodeFrame(byte[] b) {
        if (b.length < 26) {
            throw new S7ProtocolException("truncated DCP header");
        }
        if ((b[12] & 0xFF) != 0x88 || (b[13] & 0xFF) != 0x92) {
            throw new S7ProtocolException("not a PROFINET frame");
        }
        int n = u16(b, 24);
        if (b.length - 26 < n) {
            throw new S7ProtocolException("DCP data longer than the frame");
        }
        int at = 26;
        int end = 26 + n;
        List<Block> blocks = new ArrayList<>();
        while (at < end) {
            if (end - at < 4) {
                throw new S7ProtocolException("truncated DCP block header");
            }
            int l = u16(b, at + 2);
            if (end - at - 4 < l) {
                throw new S7ProtocolException("DCP block longer than the data");
            }
            blocks.add(new Block(b[at] & 0xFF, b[at + 1] & 0xFF, Arrays.copyOfRange(b, at + 4, at + 4 + l)));
            at += 4 + l;
            if (l % 2 == 1) {
                if (at == end) {
                    throw new S7ProtocolException("DCP block padding missing");
                }
                if (b[at] != 0) {
                    throw new S7ProtocolException("DCP block padding is not zero");
                }
                at++;
            }
        }
        long xid = (long) u16(b, 18) << 16 | u16(b, 20);
        return new Frame(Arrays.copyOf(b, 6), Arrays.copyOfRange(b, 6, 12), u16(b, 14), b[16] & 0xFF, b[17] & 0xFF,
                xid, u16(b, 22), blocks, Arrays.copyOfRange(b, end, b.length));
    }

    /** The Identify request pnio-dcp sends: to {@link #MULTICAST} for Identify-All, or to one device. */
    public static byte[] encodeIdentifyRequest(byte[] destination, byte[] source, long xid) {
        return encodeFrame(new Frame(destination, source, 0xFEFE, 5, 0, xid, 0x80,
                List.of(new Block(0xFF, 0xFF, new byte[0])), new byte[0]));
    }

    /**
     * Reads an Identify response: frame ID 0xFEFF, service 5, type response, reserved 0, and every block at least
     * its two-byte BlockInfo long.
     */
    public static Frame decodeIdentifyResponse(byte[] b) {
        Frame f = decodeFrame(b);
        if (f.frameId() != 0xFEFF || f.serviceId() != 5 || f.serviceType() != 1 || f.delay() != 0) {
            throw new S7ProtocolException("not a DCP Identify response");
        }
        for (Block blk : f.blocks()) {
            if (blk.value().length < 2) {
                throw new S7ProtocolException("not a DCP Identify response");
            }
        }
        return f;
    }

    private static String utf8(byte[] v) {
        int end = v.length;
        while (end > 0 && v[end - 1] == 0) {
            end--;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(v, 0, end)).toString();
        } catch (CharacterCodingException e) {
            throw new S7ProtocolException("name of station or device family is not UTF-8");
        }
    }

    /**
     * The device an Identify response describes: the name of station (2, 2), device family (2, 1) and IP
     * parameters (1, 2); a later block replaces an earlier one.
     */
    public static Device deviceOf(Frame f) {
        String name = "";
        String family = "";
        byte[] ip = new byte[0];
        byte[] netmask = new byte[0];
        byte[] gateway = new byte[0];
        for (Block blk : f.blocks()) {
            byte[] v = Arrays.copyOfRange(blk.value(), Math.min(2, blk.value().length), blk.value().length);
            if (blk.option() == 2 && blk.suboption() == 2) {
                name = utf8(v);
            } else if (blk.option() == 2 && blk.suboption() == 1) {
                family = utf8(v);
            } else if (blk.option() == 1 && blk.suboption() == 2) {
                if (v.length != 12) {
                    throw new S7ProtocolException("IP block is not 12 bytes");
                }
                ip = Arrays.copyOf(v, 4);
                netmask = Arrays.copyOfRange(v, 4, 8);
                gateway = Arrays.copyOfRange(v, 8, 12);
            }
        }
        return new Device(name, ip, netmask, gateway, family, f.source());
    }

    /** Sends an Identify-All request and collects the devices that answer within {@code timeout}, one per MAC address. */
    public static List<Device> discover(FrameConn conn, Duration timeout) {
        return identify(conn, MULTICAST, timeout, false);
    }

    /** Asks the device at {@code mac} to identify itself; raises {@link S7TimeoutException} without an answer. */
    public static Device identify(FrameConn conn, byte[] mac, Duration timeout) {
        List<Device> ds = identify(conn, mac, timeout, true);
        if (ds.isEmpty()) {
            throw new S7TimeoutException("no DCP answer from " + Hex.encode(mac));
        }
        return ds.get(0);
    }

    private static List<Device> identify(FrameConn conn, byte[] dst, Duration timeout, boolean one) {
        long xid = new SecureRandom().nextInt() & 0xFFFFFFFFL;
        byte[] src = conn.hardwareAddress();
        conn.writeFrame(encodeIdentifyRequest(dst, src, xid));
        long deadline = System.nanoTime() + Timeouts.millis(timeout) * 1_000_000L;
        List<Device> devices = new ArrayList<>();
        while (System.nanoTime() - deadline < 0) {
            byte[] frame = conn.readFrame(deadline);
            if (frame == null) {
                break;
            }
            Device d;
            try {
                Frame f = decodeIdentifyResponse(frame);
                if (f.xid() != xid || !Arrays.equals(f.destination(), src)) {
                    continue;
                }
                d = deviceOf(f);
            } catch (S7ProtocolException e) {
                continue;
            }
            boolean replaced = false;
            for (int i = 0; i < devices.size(); i++) {
                if (Arrays.equals(devices.get(i).mac(), d.mac())) {
                    devices.set(i, d);
                    replaced = true;
                }
            }
            if (!replaced) {
                devices.add(d);
            }
            if (one) {
                break;
            }
        }
        return devices;
    }
}
