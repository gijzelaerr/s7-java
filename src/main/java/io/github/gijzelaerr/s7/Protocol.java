package io.github.gijzelaerr.s7;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

/**
 * S7 PDU encoding and decoding (python-snap7's {@code S7Protocol}). One instance holds the PDU reference counter of a
 * connection.
 */
public final class Protocol {
    private static final Logger LOG = Logger.getLogger(Protocol.class.getName());

    /** Function codes. */
    public static final int READ_AREA = 0x04;
    public static final int WRITE_AREA = 0x05;
    public static final int REQUEST_DOWNLOAD = 0x1A;
    public static final int DOWNLOAD_BLOCK = 0x1B;
    public static final int DOWNLOAD_ENDED = 0x1C;
    public static final int START_UPLOAD = 0x1D;
    public static final int UPLOAD = 0x1E;
    public static final int END_UPLOAD = 0x1F;
    public static final int PLC_CONTROL = 0x28;
    public static final int PLC_STOP = 0x29;
    public static final int SETUP_COMMUNICATION = 0xF0;

    /** PDU types. */
    public static final int PDU_REQUEST = 0x01;
    public static final int PDU_ACK = 0x02;
    public static final int PDU_ACK_DATA = 0x03;
    public static final int PDU_USERDATA = 0x07;

    /** USER_DATA groups. */
    public static final int GROUP_PROGRAMMER = 0x01;
    public static final int GROUP_CYCLIC_DATA = 0x02;
    public static final int GROUP_BLOCK_INFO = 0x03;
    public static final int GROUP_SZL = 0x04;
    public static final int GROUP_SECURITY = 0x05;
    public static final int GROUP_TIME = 0x07;

    /** USER_DATA subfunctions. */
    public static final int SUB_LIST_ALL = 0x01;
    public static final int SUB_LIST_BLOCKS_OF_TYPE = 0x02;
    public static final int SUB_BLOCK_INFO = 0x03;
    public static final int SUB_READ_SZL = 0x01;
    public static final int SUB_SYSTEM_STATE = 0x02;
    public static final int SUB_SET_SESSION_PASSWORD = 0x01;
    public static final int SUB_CLEAR_SESSION_PASSWORD = 0x02;
    public static final int SUB_GET_CLOCK = 0x01;
    public static final int SUB_SET_CLOCK = 0x02;

    // USER_DATA services whose reply is never fragmented: block info, session passwords and the clock.
    private static final Set<Integer> SINGLE_RESPONSE_SERVICES = Set.of(
            GROUP_BLOCK_INFO << 8 | SUB_BLOCK_INFO,
            GROUP_SECURITY << 8 | SUB_SET_SESSION_PASSWORD,
            GROUP_SECURITY << 8 | SUB_CLEAR_SESSION_PASSWORD,
            GROUP_TIME << 8 | SUB_GET_CLOCK,
            GROUP_TIME << 8 | SUB_SET_CLOCK);

    /** PLC control PI service parameters, as native Snap7 sends them. */
    static final byte[] STOP_PARAMS = concat(Hex.decode("29000000000009"), ascii("P_PROGRAM"));
    static final byte[] HOT_START_PARAMS = concat(Hex.decode("28000000000000fd000009"), ascii("P_PROGRAM"));
    static final byte[] COLD_START_PARAMS = concat(Hex.decode("28000000000000fd0002432009"), ascii("P_PROGRAM"));
    static final byte[] COMPRESS_PARAMS = concat(Hex.decode("28000000000000fd000005"), ascii("_GARB"));
    static final byte[] COPY_RAM_TO_ROM_PARAMS = concat(Hex.decode("28000000000000fd0002455005"), ascii("_MODU"));

    private int sequence;

    public Protocol() {
        this(0);
    }

    /** A protocol whose next request carries reference {@code next}. */
    public Protocol(int lastSequence) {
        this.sequence = lastSequence & 0xFFFF;
    }

    /** The reference of the request sent last. */
    public synchronized int sequence() {
        return sequence;
    }

    private synchronized int nextSequence() {
        sequence = (sequence + 1) & 0xFFFF;
        return sequence;
    }

    /** Raises when a reply's reference is older (stale) or newer (lost packet) than the request's. */
    public void validatePduReference(int responseSequence) {
        validatePduReference(sequence(), responseSequence);
    }

    /** {@link #validatePduReference(int)} for the request with reference {@code expected}. */
    static void validatePduReference(int expected, int responseSequence) {
        if (responseSequence == expected) {
            return;
        }
        // references wrap from 65535 to 0, so older means at most half the range behind
        if ((expected - responseSequence & 0xFFFF) < 0x8000) {
            throw new S7StalePacketException(
                    "Stale packet: expected sequence " + expected + ", got " + responseSequence);
        }
        throw new S7PacketLostException("Packet lost: expected sequence " + expected + ", got " + responseSequence);
    }

    static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static byte[] header(int pduType, int sequence, int paramLength, int dataLength) {
        return new byte[] {
            0x32, (byte) pduType, 0, 0, (byte) (sequence >> 8), (byte) sequence, (byte) (paramLength >> 8),
            (byte) paramLength, (byte) (dataLength >> 8), (byte) dataLength
        };
    }

    private byte[] request(byte[] parameters, byte[] data) {
        return concat(header(PDU_REQUEST, nextSequence(), parameters.length, data.length), parameters, data);
    }

    private byte[] userData(byte[] parameters, byte[] data) {
        return concat(header(PDU_USERDATA, nextSequence(), parameters.length, data.length), parameters, data);
    }

    private static byte[] userDataParams(int typeGroup, int subfunction) {
        return new byte[] {0x00, 0x01, 0x12, 0x04, 0x11, (byte) typeGroup, (byte) subfunction, 0x00};
    }

    private static final byte[] EMPTY_REQUEST_DATA = {0x0A, 0x00, 0x00, 0x00};

    private static byte[] octetData(byte[] payload) {
        return concat(new byte[] {(byte) 0xFF, 0x09, (byte) (payload.length >> 8), (byte) payload.length}, payload);
    }

    // ----- area access ------------------------------------------------------------------------------------------

    /** A one-item READ_AREA request. */
    public byte[] buildReadRequest(Area area, int dbNumber, int start, WordLen wordLen, int count) {
        byte[] spec = DataTypes.encodeAddress(area, dbNumber, start, wordLen, count);
        return request(concat(new byte[] {READ_AREA, 0x01}, spec), new byte[0]);
    }

    /** One READ_AREA request for several byte ranges. Each item is {area code, db, start, length}. */
    public byte[] buildMultiReadRequest(List<int[]> items) {
        ByteArrayOutputStream params = new ByteArrayOutputStream();
        params.write(READ_AREA);
        params.write(items.size());
        for (int[] item : items) {
            params.writeBytes(DataTypes.encodeAddress(Area.fromCode(item[0]), item[1], item[2], WordLen.BYTE, item[3]));
        }
        return request(params.toByteArray(), new byte[0]);
    }

    /** The payloads of a multi-item READ_AREA reply, in order; raises if an item failed. */
    public List<byte[]> extractMultiReadData(Response response, int blockCount) {
        byte[] raw = response.rawData;
        if (raw == null || raw.length == 0) {
            throw new S7ProtocolException("No raw data in multi-read response");
        }
        validateAreaResponse(response, READ_AREA, blockCount);
        List<byte[]> results = new ArrayList<>();
        int offset = 0;
        for (int i = 0; i < blockCount; i++) {
            if (offset + 4 > raw.length) {
                throw new S7ProtocolException("Multi-read response truncated at item " + i);
            }
            int returnCode = raw[offset] & 0xFF;
            int transportSize = raw[offset + 1] & 0xFF;
            int bitLength = (raw[offset + 2] & 0xFF) << 8 | raw[offset + 3] & 0xFF;
            offset += 4;
            if (returnCode != 0xFF) {
                throw new S7ProtocolException(String.format("Multi-read item %d failed: %s (0x%02x)", i,
                        ErrorCodes.returnCodeDescription(returnCode), returnCode), returnCode);
            }
            int byteLength = transportSize == 0x04 ? bitLength / 8 : bitLength;
            if (offset + byteLength > raw.length) {
                throw new S7ProtocolException("Multi-read data truncated at item " + i);
            }
            byte[] item = new byte[byteLength];
            System.arraycopy(raw, offset, item, 0, byteLength);
            results.add(item);
            offset += byteLength;
            if (i < blockCount - 1 && byteLength % 2 != 0) {
                offset += 1;
            }
        }
        return results;
    }

    /** The data-section transport size a write of this word length uses. */
    static int writeTransportSize(WordLen wordLen) {
        return switch (wordLen) {
            case BIT -> 0x03;
            case CHAR, COUNTER, TIMER -> 0x09;
            case INT, DINT -> 0x05;
            case REAL -> 0x07;
            default -> 0x04;
        };
    }

    /** A one-item WRITE_AREA request. */
    public byte[] buildWriteRequest(Area area, int dbNumber, int start, WordLen wordLen, byte[] data) {
        int itemSize = wordLen.width();
        if (data.length % itemSize != 0) {
            throw new IllegalArgumentException("Write data length must be a multiple of the element width");
        }
        int count = data.length / itemSize;
        byte[] spec = DataTypes.encodeAddress(area, dbNumber, start, wordLen, count);
        int transportSize = writeTransportSize(wordLen);
        int dataLength = transportSize == 0x03 || transportSize == 0x07 || transportSize == 0x09
                ? data.length : data.length * 8;
        if (dataLength > 0xFFFF) {
            throw new IllegalArgumentException("Write data is too long for one item");
        }
        byte[] dataSection = concat(new byte[] {0x00, (byte) transportSize, (byte) (dataLength >> 8),
            (byte) dataLength}, data);
        return request(concat(new byte[] {WRITE_AREA, 0x01}, spec), dataSection);
    }

    /** A SETUP_COMMUNICATION request. */
    public byte[] buildSetupCommunicationRequest(int maxAmqCaller, int maxAmqCallee, int pduLength) {
        byte[] params = {(byte) SETUP_COMMUNICATION, 0x00, (byte) (maxAmqCaller >> 8), (byte) maxAmqCaller,
            (byte) (maxAmqCallee >> 8), (byte) maxAmqCallee, (byte) (pduLength >> 8), (byte) pduLength};
        return request(params, new byte[0]);
    }

    /** A PI-service request: {@code stop}, {@code hot_start}, {@code cold_start}, {@code compress} or
     * {@code copy_ram_to_rom}. */
    public byte[] buildPlcControlRequest(String operation) {
        byte[] params = switch (operation) {
            case "stop" -> STOP_PARAMS;
            case "hot_start" -> HOT_START_PARAMS;
            case "cold_start" -> COLD_START_PARAMS;
            case "compress" -> COMPRESS_PARAMS;
            case "copy_ram_to_rom" -> COPY_RAM_TO_ROM_PARAMS;
            default -> throw new IllegalArgumentException("Unknown PLC control operation: " + operation);
        };
        return request(params, new byte[0]);
    }

    /** Raises when a control reply carries an error. */
    public void checkControlResponse(Response response) {
        if (response.errorCode != 0) {
            throw new S7ProtocolException(String.format("PLC control failed: %s (0x%04x)",
                    ErrorCodes.protocolErrorMessage(response.errorCode), response.errorCode), response.errorCode);
        }
    }

    public byte[] buildCompressRequest() {
        return buildPlcControlRequest("compress");
    }

    public byte[] buildCopyRamToRomRequest() {
        return buildPlcControlRequest("copy_ram_to_rom");
    }

    // ----- block transfer ---------------------------------------------------------------------------------------

    private static byte[] blockAddress(int blockType, int blockNum, char fileSystem) {
        return concat(new byte[] {'_', '0', (byte) blockType}, ascii(String.format("%05d", blockNum)),
                new byte[] {(byte) fileSystem});
    }

    /** START_UPLOAD of block {@code _0TNNNNNA}. */
    public byte[] buildStartUploadRequest(int blockType, int blockNum) {
        if (blockType < 0 || blockType > 0xFF) {
            throw new IllegalArgumentException("block_type must fit in one byte");
        }
        if (blockNum < 0 || blockNum > 99999) {
            throw new IllegalArgumentException("block_num must be between 0 and 99999");
        }
        byte[] address = blockAddress(blockType, blockNum, 'A');
        byte[] params = concat(new byte[] {START_UPLOAD}, new byte[7], new byte[] {(byte) address.length}, address);
        return request(params, new byte[0]);
    }

    public byte[] buildUploadRequest(int uploadId) {
        if (uploadId < 0 || uploadId > 0xFF) {
            throw new IllegalArgumentException("upload_id must fit in one byte");
        }
        return request(concat(new byte[] {UPLOAD}, new byte[6], new byte[] {(byte) uploadId}), new byte[0]);
    }

    public byte[] buildEndUploadRequest(int uploadId) {
        if (uploadId < 0 || uploadId > 0xFF) {
            throw new IllegalArgumentException("upload_id must fit in one byte");
        }
        return request(concat(new byte[] {END_UPLOAD}, new byte[6], new byte[] {(byte) uploadId}), new byte[0]);
    }

    /** The upload id and block length of a START_UPLOAD acknowledgement: {uploadId, blockLength}. */
    public int[] parseStartUploadResponse(Response response) {
        byte[] p = response.rawParameters != null ? response.rawParameters : new byte[0];
        if (p.length != 16 || (p[0] & 0xFF) != START_UPLOAD) {
            throw new S7ProtocolException("Invalid start-upload response parameters");
        }
        int length;
        try {
            length = Integer.parseInt(pythonIntText(new String(p, 11, 5, StandardCharsets.ISO_8859_1)));
        } catch (NumberFormatException e) {
            throw new S7ProtocolException("Invalid start-upload block length", e);
        }
        return new int[] {p[7] & 0xFF, length};
    }

    /** The text Python's {@code int()} accepts from five ASCII bytes, or a text that does not parse. */
    static String pythonIntText(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7F) {
                return "x";
            }
        }
        String stripped = text.strip();
        // int() also allows underscores between digits.
        if (stripped.matches("[+-]?\\d+(_\\d+)*")) {
            return stripped.replace("_", "");
        }
        return "x";
    }

    /** One upload fragment: its payload and whether it is the last. */
    public record UploadFragment(byte[] payload, boolean last) {}

    /** Validates and decodes one UPLOAD reply. */
    public UploadFragment parseUploadFragment(Response response, boolean firstFragment, boolean includeBlockHeader) {
        byte[] p = response.rawParameters != null ? response.rawParameters : new byte[0];
        if (p.length != 2 || (p[0] & 0xFF) != UPLOAD || (p[1] != 0 && p[1] != 1)) {
            throw new S7ProtocolException("Invalid upload response parameters");
        }
        byte[] raw = response.rawData != null ? response.rawData : new byte[0];
        if (raw.length < 4) {
            throw new S7ProtocolException("Upload response data is truncated");
        }
        int declared = (raw[0] & 0xFF) << 8 | raw[1] & 0xFF;
        int marker = (raw[2] & 0xFF) << 8 | raw[3] & 0xFF;
        if (marker != 0x00FB) {
            throw new S7ProtocolException("Invalid upload response data marker");
        }
        if (declared != raw.length - 4) {
            throw new S7ProtocolException("Upload response data length mismatch");
        }
        int from = 4;
        if (firstFragment && !includeBlockHeader) {
            if (raw.length - 4 < 36) {
                throw new S7ProtocolException("First upload response is missing its compact block header");
            }
            from += 36;
        }
        byte[] payload = new byte[raw.length - from];
        System.arraycopy(raw, from, payload, 0, payload.length);
        return new UploadFragment(payload, p[1] == 0);
    }

    /** Requires a canonical END_UPLOAD acknowledgement. */
    public void checkEndUploadResponse(Response response) {
        if (response.rawParameters == null || response.rawParameters.length != 1
                || (response.rawParameters[0] & 0xFF) != END_UPLOAD) {
            throw new S7ProtocolException("Invalid end-upload response");
        }
        if (response.rawData != null && response.rawData.length > 0) {
            throw new S7ProtocolException("End-upload response must not contain data");
        }
    }

    /** REQUEST_DOWNLOAD of a block. */
    public byte[] buildDownloadRequest(int blockType, int blockNum, byte[] blockData) {
        if (blockType < 0 || blockType > 0xFF || blockNum < 0 || blockNum > 99999) {
            throw new IllegalArgumentException("Invalid block type or number");
        }
        if (blockData.length > 999999) {
            throw new IllegalArgumentException("Block is too large for the download request");
        }
        int mc7Size;
        if (blockData.length >= 36 && blockData[2] == 1 && blockData[4] == 5) {
            mc7Size = (blockData[34] & 0xFF) << 8 | blockData[35] & 0xFF;
        } else {
            mc7Size = blockData.length >= 36 ? blockData.length - 36 : blockData.length;
        }
        byte[] address = blockAddress(blockType, blockNum, 'P');
        byte[] sizes = ascii(String.format("1%06d%06d", blockData.length, mc7Size));
        byte[] params = concat(new byte[] {REQUEST_DOWNLOAD, 0, 1}, new byte[5], new byte[] {0x09}, address,
                new byte[] {0x0D}, sizes);
        return request(params, new byte[0]);
    }

    /** Validates a PLC's DOWNLOAD_BLOCK or DOWNLOAD_ENDED request and returns its reference. */
    public static int parseDownloadServiceRequest(byte[] pdu, int function, int blockNum) {
        if (pdu.length != 28 || pdu[0] != 0x32 || pdu[1] != PDU_REQUEST) {
            throw new S7ProtocolException("Invalid PLC download request header");
        }
        int sequence = u16(pdu, 4);
        if (u16(pdu, 6) != 18 || u16(pdu, 8) != 0) {
            throw new S7ProtocolException("Invalid PLC download request lengths");
        }
        byte[] expected = blockAddress(0x41, blockNum, 'P');
        boolean match = (pdu[10] & 0xFF) == function && pdu[18] == 9 && expected.length == 9;
        for (int i = 0; match && i < 9; i++) {
            match = pdu[19 + i] == expected[i];
        }
        if (!match) {
            throw new S7ProtocolException("Unexpected PLC download request");
        }
        return sequence;
    }

    /** The reply to a PLC's DOWNLOAD_BLOCK request with one fragment. */
    public static byte[] buildDownloadFragmentResponse(int sequence, boolean isLast, byte[] data) {
        if (sequence < 0 || sequence > 0xFFFF || data.length > 0xFFFF) {
            throw new IllegalArgumentException("Invalid download response sequence or payload length");
        }
        byte[] payload = concat(new byte[] {(byte) (data.length >> 8), (byte) data.length, 0x00, (byte) 0xFB}, data);
        byte[] head = {0x32, PDU_ACK_DATA, 0, 0, (byte) (sequence >> 8), (byte) sequence, 0, 2,
            (byte) (payload.length >> 8), (byte) payload.length, 0, 0};
        return concat(head, new byte[] {DOWNLOAD_BLOCK, (byte) (isLast ? 0 : 1)}, payload);
    }

    /** The acknowledgement of a PLC's DOWNLOAD_ENDED request. */
    public static byte[] buildDownloadEndedResponse(int sequence) {
        if (sequence < 0 || sequence > 0xFFFF) {
            throw new IllegalArgumentException("Invalid download response sequence");
        }
        return new byte[] {0x32, PDU_ACK_DATA, 0, 0, (byte) (sequence >> 8), (byte) sequence, 0, 1, 0, 0, 0, 0,
            DOWNLOAD_ENDED};
    }

    /** PI service {@code _DELE} for a block. */
    public byte[] buildDeleteBlockRequest(int blockType, int blockNum) {
        byte[] spec = ascii(String.format("%02X%05dP", blockType, blockNum));
        byte[] service = ascii("_DELE");
        byte[] params = concat(new byte[] {PLC_CONTROL, 0, 0, 0, 0, 0, (byte) spec.length, (byte) service.length, 0},
                spec, service);
        return request(params, new byte[0]);
    }

    // ----- USER_DATA --------------------------------------------------------------------------------------------

    public byte[] buildListBlocksRequest() {
        return userData(userDataParams(0x43, SUB_LIST_ALL), EMPTY_REQUEST_DATA);
    }

    public byte[] buildListBlocksOfTypeRequest(int blockType) {
        return userData(userDataParams(0x43, SUB_LIST_BLOCKS_OF_TYPE),
                new byte[] {(byte) 0xFF, 0x09, 0x00, 0x02, 0x30, (byte) blockType});
    }

    /** The seven block counts of a list-blocks reply. */
    public BlocksList parseListBlocks(Response response) {
        return blockCounts(response.payload());
    }

    /** The seven counts of a 28-byte list-blocks payload. */
    public static BlocksList blockCounts(byte[] raw) {
        if (raw.length != 28) {
            throw new S7ProtocolException("Block-count response must contain exactly seven entries (28 bytes)");
        }
        int[] counts = new int[7];
        Set<Integer> seen = new HashSet<>();
        for (int offset = 0; offset < 28; offset += 4) {
            int indicator = raw[offset] & 0xFF;
            int type = raw[offset + 1] & 0xFF;
            int count = u16(raw, offset + 2);
            int slot = switch (type) {
                case 0x38 -> 0;
                case 0x45 -> 1;
                case 0x43 -> 2;
                case 0x46 -> 3;
                case 0x44 -> 4;
                case 0x41 -> 5;
                case 0x42 -> 6;
                default -> -1;
            };
            if (indicator != 0x30 || slot < 0) {
                throw new S7ProtocolException("Invalid block-count response entry");
            }
            if (!seen.add(type)) {
                throw new S7ProtocolException("Duplicate block type in block-count response");
            }
            counts[slot] = count;
        }
        return new BlocksList(counts[0], counts[1], counts[2], counts[3], counts[4], counts[5], counts[6]);
    }

    /** The block numbers of a list-blocks-of-type payload. */
    public static List<Integer> blockNumbers(byte[] raw) {
        List<Integer> result = new ArrayList<>();
        if (raw.length == 0) {
            return result;
        }
        if (raw.length % 4 != 0) {
            throw new S7ProtocolException("Block-list response length is not a multiple of four");
        }
        for (int offset = 0; offset + 4 <= raw.length; offset += 4) {
            result.add(u16(raw, offset));
        }
        return result;
    }

    public byte[] buildGetBlockInfoRequest(int blockType, int blockNum) {
        byte[] payload = concat(new byte[] {0x30, (byte) blockType}, ascii(String.format("%05d", blockNum)),
                new byte[] {'A'});
        return userData(userDataParams(0x43, SUB_BLOCK_INFO), octetData(payload));
    }

    /** The block info of a 78-byte block-info payload. */
    public static BlockInfo blockInfo(byte[] raw) {
        if (raw.length != 78) {
            throw new S7ProtocolException("Block-info response must contain exactly 78 bytes");
        }
        return new BlockInfo(raw[1] & 0xFF, u16(raw, 12), raw[10] & 0xFF, raw[9] & 0xFF, u16(raw, 40),
                (int) u32(raw, 14), u16(raw, 38), u16(raw, 34), u16(raw, 68), raw[66] & 0xFF, slice(raw, 22, 6),
                slice(raw, 28, 6), slice(raw, 42, 8), slice(raw, 50, 8), slice(raw, 58, 8), raw[11] & 0xFF);
    }

    public BlockInfo parseGetBlockInfo(Response response) {
        return blockInfo(response.payload());
    }

    public byte[] buildReadSzlRequest(int szlId, int szlIndex) {
        return userData(userDataParams(0x44, SUB_READ_SZL), new byte[] {(byte) 0xFF, 0x09, 0x00, 0x04,
            (byte) (szlId >> 8), (byte) szlId, (byte) (szlIndex >> 8), (byte) szlIndex});
    }

    /** The follow-up request for the next fragment of a USER_DATA reply. */
    public byte[] buildUserDataFollowupRequest(int group, int subfunction, int sequenceNumber) {
        byte[] params = {0x00, 0x01, 0x12, 0x08, 0x12, (byte) (0x40 | group & 0x0F), (byte) subfunction,
            (byte) sequenceNumber, 0x00, 0x00, 0x00, 0x00};
        return userData(params, EMPTY_REQUEST_DATA);
    }

    public byte[] buildGetClockRequest() {
        return userData(userDataParams(0x47, SUB_GET_CLOCK), EMPTY_REQUEST_DATA);
    }

    private static int toBcd(int value) {
        return (value / 10) << 4 | value % 10;
    }

    /** The ten clock bytes of a date and time. */
    public static byte[] encodeClock(LocalDateTime dt) {
        if (dt.getYear() < 1990 || dt.getYear() > 2089) {
            throw new IllegalArgumentException("S7 clock supports years 1990-2089, got " + dt.getYear());
        }
        int millisecond = dt.getNano() / 1_000_000;
        int weekday = dt.getDayOfWeek().getValue() % 7 + 1;
        return new byte[] {0x00, 0x19, (byte) toBcd(dt.getYear() % 100), (byte) toBcd(dt.getMonthValue()),
            (byte) toBcd(dt.getDayOfMonth()), (byte) toBcd(dt.getHour()), (byte) toBcd(dt.getMinute()),
            (byte) toBcd(dt.getSecond()), (byte) toBcd(millisecond / 10), (byte) ((millisecond % 10) << 4 | weekday)};
    }

    public byte[] buildSetClockRequest(LocalDateTime dt) {
        return userData(userDataParams(0x47, SUB_SET_CLOCK), octetData(encodeClock(dt)));
    }

    /** The date and time of a clock payload (ten bytes, or eight in the legacy form). */
    public static LocalDateTime decodeClock(byte[] raw) {
        int base;
        if (raw.length == 10) {
            base = 2;
        } else if (raw.length == 8) {
            base = 1;
        } else {
            throw new S7ProtocolException("Clock response must contain ten bytes (or eight in the legacy form)");
        }
        int year = fromBcd(raw[base]);
        int month = fromBcd(raw[base + 1]);
        int day = fromBcd(raw[base + 2]);
        int hour = fromBcd(raw[base + 3]);
        int minute = fromBcd(raw[base + 4]);
        int second = fromBcd(raw[base + 5]);
        int nanos = 0;
        if (raw.length == 10) {
            int ones = (raw[base + 7] & 0xFF) >> 4;
            if (ones > 9) {
                throw new S7ProtocolException("Clock response contains an invalid BCD timestamp");
            }
            nanos = (fromBcd(raw[base + 6]) * 10 + ones) * 1_000_000;
        }
        int fullYear = year < 90 ? 2000 + year : 1900 + year;
        try {
            return LocalDateTime.of(fullYear, month, day, hour, minute, second, nanos);
        } catch (DateTimeException e) {
            throw new S7ProtocolException("Clock response contains an invalid BCD timestamp", e);
        }
    }

    private static int fromBcd(byte b) {
        int value = b & 0xFF;
        if (value >> 4 > 9 || (value & 0x0F) > 9) {
            throw new S7ProtocolException("Clock response contains an invalid BCD timestamp");
        }
        return (value >> 4) * 10 + (value & 0x0F);
    }

    public LocalDateTime parseGetClockResponse(Response response) {
        return decodeClock(response.payload());
    }

    /** The eight-byte wire form of a session password (space padded, XOR 0x55, chained). */
    public static byte[] encodePassword(String password) {
        for (int i = 0; i < password.length(); i++) {
            if (password.charAt(i) > 0x7F) {
                throw new IllegalArgumentException(
                        "Session password must contain between one and eight ASCII characters");
            }
        }
        byte[] raw = ascii(password);
        if (raw.length < 1 || raw.length > 8) {
            throw new IllegalArgumentException("Session password must contain between one and eight ASCII characters");
        }
        byte[] padded = new byte[8];
        java.util.Arrays.fill(padded, (byte) ' ');
        System.arraycopy(raw, 0, padded, 0, raw.length);
        byte[] encoded = new byte[8];
        for (int i = 0; i < 8; i++) {
            encoded[i] = (byte) (padded[i] ^ 0x55 ^ (i >= 2 ? encoded[i - 2] : 0));
        }
        return encoded;
    }

    public byte[] buildSetSessionPasswordRequest(byte[] encodedPassword) {
        if (encodedPassword.length != 8) {
            throw new IllegalArgumentException("Encoded session password must contain eight bytes");
        }
        return userData(userDataParams(0x45, SUB_SET_SESSION_PASSWORD), octetData(encodedPassword));
    }

    public byte[] buildClearSessionPasswordRequest() {
        return userData(userDataParams(0x45, SUB_CLEAR_SESSION_PASSWORD), EMPTY_REQUEST_DATA);
    }

    /**
     * Raises when a USER_DATA reply reports an error, names another group or subfunction (when given), announces
     * more data for a service that is never fragmented, or has an unexpected transport size.
     */
    public void checkUserDataResponse(Response response, Integer expectedGroup, Integer expectedSubfunction,
            boolean acceptNullAck) {
        Response.Parameters params = response.parameters;
        if (params == null) {
            throw new S7ProtocolException("Missing USERDATA response parameters");
        }
        int paramError = params.userData ? params.userDataErrorCode : 0;
        if (paramError != 0) {
            throw new S7ProtocolException(String.format("USERDATA request failed: %s (0x%04x)",
                    ErrorCodes.protocolErrorMessage(paramError), paramError), paramError);
        }
        int lastDataUnit = params.userData ? params.lastDataUnit : 0;
        if (lastDataUnit != 0 && lastDataUnit != 1) {
            throw new S7ProtocolException(String.format("Invalid USERDATA last data unit value 0x%02x", lastDataUnit));
        }
        if (expectedGroup != null && (!params.userData || params.group != expectedGroup)) {
            throw new S7ProtocolException("Unexpected USERDATA response function group");
        }
        if (expectedSubfunction != null && (!params.userData || params.subfunction != expectedSubfunction)) {
            throw new S7ProtocolException("Unexpected USERDATA response subfunction");
        }
        if (expectedGroup != null && expectedSubfunction != null
                && SINGLE_RESPONSE_SERVICES.contains(expectedGroup << 8 | expectedSubfunction) && lastDataUnit != 0) {
            throw new S7ProtocolException(
                    "USERDATA response announces more data for a service that is never fragmented");
        }
        Response.DataInfo data = response.data;
        if (data == null) {
            throw new S7ProtocolException("Missing USERDATA response data");
        }
        int returnCode = data.returnCodeOr(0xFF);
        boolean nullAck = acceptNullAck && returnCode == 0x0A
                && (data.transportSize == null || data.transportSize == 0)
                && (data.dataLength == null || data.dataLength == 0);
        if (returnCode != 0xFF && !nullAck) {
            throw new S7ProtocolException(String.format("USERDATA request failed: %s (0x%02x)",
                    ErrorCodes.returnCodeDescription(returnCode), returnCode), returnCode);
        }
        if (returnCode == 0xFF && (data.transportSize == null || data.transportSize != 0x09)) {
            throw new S7ProtocolException(String.format(
                    "Invalid USERDATA response transport size 0x%02x (expected 0x09)",
                    data.transportSize == null ? 0 : data.transportSize));
        }
    }

    /** Requires a follow-up USER_DATA fragment to keep the first fragment's data-unit reference. */
    public static void checkDataUnitReference(Response.Parameters params, Integer first) {
        if (first == null || params == null) {
            return;
        }
        if (!params.userData || params.dataUnitReference != first) {
            throw new S7ProtocolException("USERDATA fragment changes the data-unit reference of the conversation");
        }
    }

    // ----- replies ----------------------------------------------------------------------------------------------

    /** Parses an ACK, ACK_DATA or USER_DATA reply; raises on a header error, a bad layout or trailing bytes. */
    public Response parseResponse(byte[] pdu) {
        if (pdu.length < 10) {
            throw new S7ProtocolException("PDU too short for S7 response header");
        }
        int pduType = pdu[1] & 0xFF;
        int protocolId = pdu[0] & 0xFF;
        int sequence = u16(pdu, 4);
        int paramLength = u16(pdu, 6);
        int dataLength = u16(pdu, 8);
        int errorClass = 0;
        int errorCode = 0;
        int offset;
        if (pduType == PDU_USERDATA) {
            offset = 10;
        } else {
            if (pdu.length < 12) {
                throw new S7ProtocolException("PDU too short for ACK/ACK_DATA header");
            }
            errorClass = pdu[10] & 0xFF;
            errorCode = pdu[11] & 0xFF;
            offset = 12;
        }
        if (protocolId != 0x32) {
            throw new S7ProtocolException(String.format("Invalid protocol ID: 0x%x", protocolId));
        }
        if (pduType != PDU_ACK && pduType != PDU_ACK_DATA && pduType != PDU_USERDATA) {
            throw new S7ProtocolException("Expected response PDU, got " + pduType);
        }
        int combined = errorClass << 8 | errorCode;
        if (combined != 0) {
            throw new S7ProtocolException(String.format("S7 protocol error (class=0x%02x, code=0x%02x): %s",
                    errorClass, errorCode, ErrorCodes.protocolErrorMessage(combined)), combined);
        }
        byte[] rawParameters = null;
        Response.Parameters parameters = null;
        if (paramLength > 0) {
            if (offset + paramLength > pdu.length) {
                throw new S7ProtocolException("Parameter section extends beyond PDU");
            }
            rawParameters = slice(pdu, offset, paramLength);
            parameters = parseParameters(rawParameters);
            offset += paramLength;
        }
        byte[] rawData = null;
        Response.DataInfo data = null;
        if (dataLength > 0) {
            if (offset + dataLength > pdu.length) {
                throw new S7ProtocolException("Data section extends beyond PDU");
            }
            rawData = slice(pdu, offset, dataLength);
            Integer function = parameters != null ? parameters.functionCode : null;
            if (function != null && function == WRITE_AREA) {
                data = new Response.DataInfo(rawData[0] & 0xFF, null, null, null, null);
            } else if (function != null && function == UPLOAD) {
                data = new Response.DataInfo(null, null, null, rawData, null);
            } else {
                boolean validate = function == null || function != READ_AREA
                        || (parameters.itemCount != null && parameters.itemCount == 1);
                data = parseDataSection(rawData, validate);
            }
            offset += dataLength;
        }
        if (offset != pdu.length) {
            throw new S7ProtocolException("S7 response contains trailing bytes");
        }
        Response response = new Response(sequence, paramLength, dataLength, combined, rawParameters, rawData,
                parameters, data);
        if (pduType == PDU_USERDATA) {
            checkUserDataResponse(response, null, null, true);
        }
        return response;
    }

    static Response.Parameters parseParameters(byte[] p) {
        if (p.length < 1) {
            return Response.Parameters.empty();
        }
        if (p[0] == 0x00 && p.length >= 5 && p[2] == 0x12 && p[4] == 0x12) {
            if (p.length != 12) {
                throw new S7ProtocolException("USERDATA response parameters must contain exactly 12 bytes");
            }
            int error = u16(p, 10);
            if (error != 0) {
                LOG.warning(String.format("USERDATA response error 0x%04x: %s", error,
                        ErrorCodes.protocolErrorMessage(error)));
            }
            return Response.Parameters.userData(p[5] & 0x0F, p[6] & 0xFF, p[7] & 0xFF, p[8] & 0xFF, p[9] & 0xFF, error);
        }
        int function = p[0] & 0xFF;
        if (function == READ_AREA || function == WRITE_AREA) {
            if (p.length < 2) {
                throw new S7ProtocolException(
                        (function == READ_AREA ? "Read" : "Write") + " response parameters too short");
            }
            return Response.Parameters.function(function, p[1] & 0xFF);
        }
        if (function == SETUP_COMMUNICATION) {
            if (p.length < 8) {
                throw new S7ProtocolException("Setup communication response parameters too short");
            }
            return Response.Parameters.setup(function, u16(p, 2), u16(p, 4), u16(p, 6));
        }
        return Response.Parameters.function(function, null);
    }

    static Response.DataInfo parseDataSection(byte[] d, boolean validateLength) {
        if (d.length == 1) {
            return new Response.DataInfo(d[0] & 0xFF, 0, 0, new byte[0], null);
        }
        if (d.length >= 4) {
            int returnCode = d[0] & 0xFF;
            int transportSize = d[1] & 0xFF;
            int length = u16(d, 2);
            int byteLength = switch (transportSize) {
                case 0x00, 0x03, 0x06, 0x07, 0x09 -> length;
                default -> length / 8;
            };
            if (validateLength && 4 + byteLength > d.length) {
                throw new S7ProtocolException("Data item is truncated");
            }
            if (validateLength && 4 + byteLength < d.length) {
                throw new S7ProtocolException("Data item contains trailing bytes");
            }
            int end = Math.min(d.length, 4 + byteLength);
            return new Response.DataInfo(returnCode, transportSize, length, slice(d, 4, end - 4), null);
        }
        return new Response.DataInfo(null, null, null, null, d);
    }

    /** The payload of a one-item READ_AREA reply, after checking its return code and declared length. */
    public byte[] extractReadData(Response response, WordLen wordLen, int count) {
        Response.DataInfo data = response.data;
        if (data == null) {
            throw new S7ProtocolException("No data in response");
        }
        int returnCode = data.returnCodeOr(0);
        if (returnCode != 0xFF) {
            throw new S7ProtocolException(String.format("Read operation failed: %s (0x%02x)",
                    ErrorCodes.returnCodeDescription(returnCode), returnCode), returnCode);
        }
        byte[] raw = data.data != null ? data.data : new byte[0];
        validateAreaResponse(response, READ_AREA, 1);
        int expected = wordLen.width() * count;
        if (raw.length != expected) {
            throw new S7ProtocolException(
                    "Read response size mismatch: expected " + expected + " bytes, received " + raw.length);
        }
        Integer transportSize = data.transportSize;
        int expectedLength = wordLen == WordLen.BIT ? count : expected;
        if (transportSize != null && (transportSize == 0x04 || transportSize == 0x05)) {
            expectedLength = expected * 8;
        } else if (transportSize == null || !(transportSize == 0x03 || transportSize == 0x06 || transportSize == 0x07
                || transportSize == 0x09)) {
            throw new S7ProtocolException("Invalid read response transport size");
        }
        if (data.dataLength == null || data.dataLength != expectedLength) {
            throw new S7ProtocolException("Read response declared length does not match requested size");
        }
        return raw;
    }

    static void validateAreaResponse(Response response, int function, int count) {
        Response.Parameters p = response.parameters;
        if (p == null || p.functionCode == null || p.functionCode != function) {
            throw new S7ProtocolException("Unexpected S7 response function");
        }
        if (p.itemCount == null || p.itemCount != count) {
            throw new S7ProtocolException("Unexpected S7 response item count");
        }
    }

    /** Raises unless a WRITE_AREA reply acknowledges its one item with 0xFF. */
    public void checkWriteResponse(Response response) {
        if (response.errorCode != 0) {
            throw new S7ProtocolException(
                    String.format("Write operation failed with S7 error code: 0x%04x", response.errorCode),
                    response.errorCode);
        }
        validateAreaResponse(response, WRITE_AREA, 1);
        if (response.rawData == null || response.rawData.length != 1) {
            throw new S7ProtocolException("Write response must contain one item acknowledgement");
        }
        int returnCode = response.data.returnCodeOr(0);
        if (returnCode != 0xFF) {
            throw new S7ProtocolException(String.format("Write operation failed: %s (0x%02x)",
                    ErrorCodes.returnCodeDescription(returnCode), returnCode), returnCode);
        }
    }

    // ----- helpers ----------------------------------------------------------------------------------------------

    static int u16(byte[] b, int offset) {
        return (b[offset] & 0xFF) << 8 | b[offset + 1] & 0xFF;
    }

    static long u32(byte[] b, int offset) {
        return ((long) u16(b, offset) << 16) | u16(b, offset + 2);
    }

    static byte[] slice(byte[] b, int offset, int length) {
        byte[] out = new byte[length];
        System.arraycopy(b, offset, out, 0, length);
        return out;
    }
}
