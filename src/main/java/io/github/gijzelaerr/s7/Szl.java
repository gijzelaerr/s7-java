package io.github.gijzelaerr.s7;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A System Status List (SZL) answer and the typed records decoded from it (python-snap7's {@code S7SZL} and
 * {@code snap7.szl}).
 *
 * @param lengthDr the payload length the client accumulated
 * @param nDr the number of data records (python-snap7 reports 1)
 * @param data the payload: the partial-list header (LENTHDR, N_DR) and the records, at most {@link #MAX_DATA}
 *     bytes
 */
public record Szl(int lengthDr, int nDr, byte[] data) {
    /** The capacity of {@code S7SZL.Data}. */
    public static final int MAX_DATA = 0x4000 - 4;

    public Szl {
        data = data.clone();
    }

    @Override
    public byte[] data() {
        return data.clone();
    }

    /** The bytes the typed getters read: {@code Data[:LengthDR]}. */
    public byte[] payload() {
        return Arrays.copyOf(data, Math.min(data.length, lengthDr));
    }

    /** CPU component identification (SZL 0x001C). */
    public record CpuInfo(byte[] moduleTypeName, byte[] serialNumber, byte[] asName, byte[] copyright,
            byte[] moduleName) {
        public String moduleTypeNameText() {
            return Hex.latin1(moduleTypeName);
        }

        public String serialNumberText() {
            return Hex.latin1(serialNumber);
        }

        public String asNameText() {
            return Hex.latin1(asName);
        }

        public String copyrightText() {
            return Hex.latin1(copyright);
        }

        public String moduleNameText() {
            return Hex.latin1(moduleName);
        }

        @Override
        public String toString() {
            return "<S7CpuInfo ModuleTypeName: " + moduleTypeNameText() + " SerialNumber: " + serialNumberText()
                    + " ASName: " + asNameText() + " Copyright: " + copyrightText() + " ModuleName: "
                    + moduleNameText() + ">";
        }
    }

    /** Communication capabilities (SZL 0x0131 index 1). */
    public record CpInfo(int maxPduLength, int maxConnections, long maxMpiRate, long maxBusRate) {}

    /** Order code and firmware version (SZL 0x0011). */
    public record OrderCode(byte[] orderCode, int v1, int v2, int v3) {
        public String orderCodeText() {
            return Hex.latin1(orderCode);
        }

        @Override
        public String toString() {
            return "<S7OrderCode " + orderCodeText() + " V" + v1 + "." + v2 + "." + v3 + ">";
        }
    }

    /** Protection settings (SZL 0x0232 index 4). */
    public record Protection(int schSchal, int schPar, int schRel, int bartSch, int anlSch) {}

    // ----- decoding (snap7.szl) ---------------------------------------------------------------------------------

    static byte[] rstrip(byte[] d, int... strip) {
        int end = d.length;
        outer:
        while (end > 0) {
            for (int s : strip) {
                if ((d[end - 1] & 0xFF) == s) {
                    end--;
                    continue outer;
                }
            }
            break;
        }
        return Arrays.copyOf(d, end);
    }

    /** What a {@code c_char} array field gives back: its bytes up to the first zero. */
    static byte[] visible(byte[] d) {
        for (int i = 0; i < d.length; i++) {
            if (d[i] == 0) {
                return Arrays.copyOf(d, i);
            }
        }
        return d;
    }

    private static byte[] textField(byte[] d, int a, int b) {
        return b <= d.length ? visible(rstrip(Arrays.copyOfRange(d, a, b), 0)) : new byte[0];
    }

    /** {@code parse_cpu_info_szl} on a payload. */
    public static CpuInfo cpuInfo(byte[] d) {
        return new CpuInfo(textField(d, 176, 208), textField(d, 142, 166), textField(d, 6, 30),
                textField(d, 108, 134), textField(d, 40, 64));
    }

    /** CPU state strings. */
    public static final String RUN = "S7CpuStatusRun";
    public static final String STOP = "S7CpuStatusStop";
    public static final String UNKNOWN = "S7CpuStatusUnknown";

    /** {@code parse_cpu_state_szl}: the CPU state of an SZL 0x0424 payload. */
    public static String cpuState(byte[] d) {
        if (d.length < 8) {
            throw new S7ProtocolException("SZL 0x0424 reply too short for an operating mode: " + d.length + " bytes");
        }
        int mode = d[7] & 0xFF;
        if (mode == 0) {
            return UNKNOWN;
        }
        return (mode & 0x0F) == 0x08 ? RUN : STOP;
    }

    /** {@code parse_cp_info_szl}. */
    public static CpInfo cpInfo(byte[] d) {
        return new CpInfo(d.length >= 8 ? Protocol.u16(d, 6) : 0, d.length >= 10 ? Protocol.u16(d, 8) : 0,
                d.length >= 14 ? Protocol.u32(d, 10) : 0, d.length >= 18 ? Protocol.u32(d, 14) : 0);
    }

    /** {@code parse_protection_szl}. */
    public static Protection protection(byte[] d) {
        return new Protection(d.length >= 8 ? Protocol.u16(d, 6) : 0, d.length >= 10 ? Protocol.u16(d, 8) : 0,
                d.length >= 12 ? Protocol.u16(d, 10) : 0, d.length >= 14 ? Protocol.u16(d, 12) : 0,
                d.length >= 16 ? Protocol.u16(d, 14) : 0);
    }

    /** {@code parse_order_code_szl}: structured S7-1200/1500 records, else the S7-300 text form. */
    public static OrderCode orderCode(byte[] d) {
        byte[] code = new byte[0];
        int[] v = new int[3];
        if (d.length >= 4) {
            int len = Protocol.u16(d, 0);
            int ndr = Protocol.u16(d, 2);
            if (len >= 22 && ndr >= 1 && 4L + (long) len * ndr <= d.length) {
                boolean found = false;
                boolean has7 = false;
                int offset = 4;
                for (int i = 0; i < ndr; i++) {
                    byte[] r = Arrays.copyOfRange(d, offset, offset + len);
                    int id = Protocol.u16(r, 0);
                    if (id == 1 && len >= 22) {
                        found = true;
                        code = rstrip(Arrays.copyOfRange(r, 2, 22), 0, 0x20);
                        if (len >= 26 && !has7 && (r[23] != 0 || r[24] != 0)) {
                            v = new int[] {r[23] & 0xFF, r[24] & 0xFF, r[25] & 0xFF};
                        }
                    } else if (id == 2 && len >= 26 && v[0] == 0 && !has7) {
                        found = true;
                        v = new int[] {r[23] & 0xFF, r[24] & 0xFF, r[25] & 0xFF};
                    } else if (id == 7 && len >= 28) {
                        found = true;
                        v = new int[] {r[len - 3] & 0xFF, r[len - 2] & 0xFF, r[len - 1] & 0xFF};
                        has7 = true;
                    } else if (id == 0x81) {
                        found = true;
                    }
                    offset += len;
                }
                if (!found) {
                    byte[] p = Arrays.copyOfRange(d, 4, d.length);
                    int m = indexOf(p, new byte[] {'6', 'E', 'S', '7'});
                    if (m >= 0) {
                        if (p.length >= m + 20) {
                            code = rstrip(Arrays.copyOfRange(p, m, m + 20), 0, 0x20);
                        }
                        if (p.length >= m + 24) {
                            v = new int[] {p[m + 21] & 0xFF, p[m + 22] & 0xFF, p[m + 23] & 0xFF};
                        }
                    }
                }
            }
        }
        return new OrderCode(visible(code), v[0], v[1], v[2]);
    }

    static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /** Size of one diagnostic buffer record. */
    public static final int DIAGNOSTIC_RECORD_SIZE = 20;

    /** {@code diagnostic_buffer_records}: the records of an SZL 0x00A0 payload. */
    public static byte[] diagnosticBufferRecords(byte[] d) {
        if (d.length < 4) {
            throw new S7ProtocolException("SZL 0x00A0 reply too short for its header: " + d.length + " bytes");
        }
        int recordLength = Protocol.u16(d, 0);
        int count = Protocol.u16(d, 2);
        if (recordLength != DIAGNOSTIC_RECORD_SIZE) {
            throw new S7ProtocolException(
                    "SZL 0x00A0 record length is " + recordLength + ", expected " + DIAGNOSTIC_RECORD_SIZE);
        }
        int end = 4 + count * DIAGNOSTIC_RECORD_SIZE;
        if (d.length < end) {
            throw new S7ProtocolException("SZL 0x00A0 announces " + count + " records but holds "
                    + (d.length - 4) / DIAGNOSTIC_RECORD_SIZE);
        }
        return Arrays.copyOfRange(d, 4, end);
    }

    /**
     * The records of an SZL 0x0025, 0x0125 or 0x0225 payload: the LENTHDR/N_DR header (LENTHDR 4), then N_DR
     * four-byte records (partition, usage, OB, reserved), as python-snap7's {@code parse_process_image_partitions_szl}
     * reads them. The reserved byte and bytes after the records are not read.
     */
    public static List<Client.ProcessImagePartition> processImagePartitions(byte[] d) {
        if (d.length < 4) {
            throw new S7ProtocolException("SZL 0x0025 reply too short for its header: " + d.length + " bytes");
        }
        int recordLength = Protocol.u16(d, 0);
        int count = Protocol.u16(d, 2);
        if (recordLength != 4) {
            throw new S7ProtocolException("SZL 0x0025 record length is " + recordLength + ", expected 4");
        }
        if (d.length < 4 + 4 * count) {
            throw new S7ProtocolException("SZL 0x0025 announces " + count + " records but holds " + (d.length - 4) / 4);
        }
        List<Client.ProcessImagePartition> records = new ArrayList<>(count);
        for (int offset = 4; offset < 4 + 4 * count; offset += 4) {
            records.add(new Client.ProcessImagePartition(d[offset] & 0xFF, d[offset + 1] & 0xFF, d[offset + 2] & 0xFF));
        }
        return records;
    }
}
