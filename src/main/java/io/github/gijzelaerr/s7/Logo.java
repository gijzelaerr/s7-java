package io.github.gijzelaerr.s7;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A client for Siemens LOGO! 0BA7/0BA8 controllers, as python-snap7's {@code snap7.logo.Logo}. The variable
 * memory (VM) is DB 1, named with short addresses: {@code V10.3} (bit 3 of byte 10), {@code V10} (byte),
 * {@code VW20} (signed 16-bit word) and {@code VD30} (signed 32-bit double word).
 *
 * <pre>{@code
 * try (Logo logo = new Logo()) {
 *     logo.connect("192.168.0.10", 0x1000, 0x2000);
 *     long value = logo.read("VW20");
 *     logo.write("V10.3", 1);
 * }
 * }</pre>
 */
public class Logo extends Client {

    /** The width of a VM address. */
    public enum Kind {
        BIT, BYTE, WORD, DWORD;

        /** The kind as s7-lean's model names it: bit, byte, word or dword. */
        public String text() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * A parsed VM address. {@code start} is the byte, or for a bit {@code 8 * byte + bit}.
     *
     * @param kind  the width
     * @param start the start
     */
    public record VmAddress(Kind kind, long start) {

        private static final Pattern BIT = Pattern.compile("V([0-9]{1,4})\\.([0-7])");
        private static final Pattern OTHER = Pattern.compile("V([WD]?)([0-9]+)");

        /** Parses {@code V10.3}, {@code V10}, {@code VW20} or {@code VD30}, as python-snap7's parse_address. */
        public static VmAddress parse(String address) {
            Matcher m = BIT.matcher(address);
            if (m.matches()) {
                return new VmAddress(Kind.BIT, Long.parseLong(m.group(1)) * 8 + Long.parseLong(m.group(2)));
            }
            m = OTHER.matcher(address);
            if (m.matches()) {
                long start;
                try {
                    start = Long.parseLong(m.group(2));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("VM address number too large: " + address, e);
                }
                Kind kind = switch (m.group(1)) {
                    case "W" -> Kind.WORD;
                    case "D" -> Kind.DWORD;
                    default -> Kind.BYTE;
                };
                return new VmAddress(kind, start);
            }
            throw new IllegalArgumentException("Unknown address format: '" + address + "'");
        }

        /** The first DB 1 byte the address reads. */
        public long offset() {
            return kind == Kind.BIT ? start / 8 : start;
        }

        /** The number of DB 1 bytes the address reads. */
        public int size() {
            return switch (kind) {
                case WORD -> 2;
                case DWORD -> 4;
                default -> 1;
            };
        }

        /** The value in the address's bytes: 0 or 1, an unsigned byte, a signed word or a signed double word. */
        public long decode(byte[] data) {
            if (data.length != size()) {
                throw new IllegalArgumentException("expected " + size() + " bytes, got " + data.length);
            }
            return switch (kind) {
                case BIT -> data[0] >> (start % 8) & 1;
                case BYTE -> data[0] & 0xFF;
                case WORD -> (short) ((data[0] & 0xFF) << 8 | data[1] & 0xFF);
                case DWORD -> (data[0] & 0xFF) << 24 | (data[1] & 0xFF) << 16 | (data[2] & 0xFF) << 8 | data[3] & 0xFF;
            };
        }

        /**
         * The bytes written for {@code value}. A bit is set by a positive value and cleared otherwise, keeping the
         * other bits of {@code current}; the other kinds refuse a value they cannot hold.
         */
        public byte[] encode(long value, int current) {
            switch (kind) {
                case BIT -> {
                    int mask = 1 << (start % 8);
                    return new byte[] {(byte) (value > 0 ? current | mask : current & ~mask)};
                }
                case BYTE -> {
                    if (value < 0 || value > 255) {
                        throw new IllegalArgumentException("byte value " + value + " out of range");
                    }
                    return new byte[] {(byte) value};
                }
                case WORD -> {
                    if (value < Short.MIN_VALUE || value > Short.MAX_VALUE) {
                        throw new IllegalArgumentException("word value " + value + " out of range");
                    }
                    return new byte[] {(byte) (value >> 8), (byte) value};
                }
                default -> {
                    if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                        throw new IllegalArgumentException("double word value " + value + " out of range");
                    }
                    return new byte[] {(byte) (value >> 24), (byte) (value >> 16), (byte) (value >> 8), (byte) value};
                }
            }
        }

        @Override
        public String toString() {
            return switch (kind) {
                case BIT -> "V" + start / 8 + "." + start % 8;
                case WORD -> "VW" + start;
                case DWORD -> "VD" + start;
                default -> "V" + start;
            };
        }

        private int dbOffset() {
            if (offset() > 65535) {
                throw new IllegalArgumentException("VM address " + this + " is beyond 65535");
            }
            return (int) offset();
        }
    }

    /**
     * Connects to a LOGO! by its TSAPs on port 102.
     *
     * @param address   the LOGO!'s address
     * @param tsapSnap7 this client's TSAP, for example {@code 0x1000}
     * @param tsapLogo  the LOGO!'s TSAP, for example {@code 0x2000}
     * @return this client
     */
    public Logo connect(String address, int tsapSnap7, int tsapLogo) {
        return connect(address, tsapSnap7, tsapLogo, 102);
    }

    /** Connects to a LOGO! by its TSAPs on {@code tcpPort}. */
    public Logo connect(String address, int tsapSnap7, int tsapLogo, int tcpPort) {
        setConnectionParams(address, tsapSnap7, tsapLogo);
        setParam(Parameter.REMOTE_PORT, tcpPort);
        connect();
        return this;
    }

    /** Reads a VM address ({@code V30.1}, {@code VW32}, {@code V24}, {@code VD40}). */
    public long read(String vmAddress) {
        VmAddress a = VmAddress.parse(vmAddress);
        return a.decode(readArea(Area.DB, 1, a.dbOffset(), a.size()));
    }

    /** Writes a VM address. A bit is read first so that the other bits of its byte keep their values. */
    public int write(String vmAddress, long value) {
        VmAddress a = VmAddress.parse(vmAddress);
        int current = a.kind() == Kind.BIT ? readArea(Area.DB, 1, a.dbOffset(), 1)[0] & 0xFF : 0;
        return writeArea(Area.DB, 1, a.dbOffset(), a.encode(value, current));
    }
}
