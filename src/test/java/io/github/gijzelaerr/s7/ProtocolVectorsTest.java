package io.github.gijzelaerr.s7;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** Request bytes against python-snap7's, recorded by {@code integration/request_vectors.py}. */
class ProtocolVectorsTest {

    private static Map<String, String> recorded() throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        try (InputStream in = ProtocolVectorsTest.class.getResourceAsStream("/requests.txt")) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank()) {
                    String[] parts = line.split(" ");
                    out.put(parts[0], parts[1]);
                }
            }
        }
        return out;
    }

    private static Map<String, Function<Protocol, byte[]>> builders() {
        byte[] block = new byte[56];
        for (int i = 0; i < 36; i++) {
            block[i] = (byte) i;
        }
        for (int i = 36; i < 56; i++) {
            block[i] = 7;
        }
        Map<String, Function<Protocol, byte[]>> b = new LinkedHashMap<>();
        b.put("read_db", p -> p.buildReadRequest(Area.DB, 7, 100, WordLen.BYTE, 16));
        b.put("read_mk_bit", p -> p.buildReadRequest(Area.MK, 0, 13, WordLen.BIT, 1));
        b.put("read_ct", p -> p.buildReadRequest(Area.CT, 0, 5, WordLen.COUNTER, 3));
        b.put("read_tm", p -> p.buildReadRequest(Area.TM, 0, 9, WordLen.TIMER, 2));
        b.put("multi_read", p -> p.buildMultiReadRequest(
                List.of(new int[] {0x84, 1, 0, 4}, new int[] {0x83, 0, 10, 2}, new int[] {0x81, 0, 3, 1})));
        b.put("write_db", p -> p.buildWriteRequest(Area.DB, 3, 4, WordLen.BYTE, new byte[] {1, 2, 3}));
        b.put("write_bit", p -> p.buildWriteRequest(Area.MK, 0, 17, WordLen.BIT, new byte[] {1}));
        b.put("write_ct", p -> p.buildWriteRequest(Area.CT, 0, 2, WordLen.COUNTER, new byte[] {0, 0x12, 0, 0x34}));
        b.put("setup", p -> p.buildSetupCommunicationRequest(1, 1, 480));
        b.put("stop", p -> p.buildPlcControlRequest("stop"));
        b.put("hot_start", p -> p.buildPlcControlRequest("hot_start"));
        b.put("cold_start", p -> p.buildPlcControlRequest("cold_start"));
        b.put("compress", Protocol::buildCompressRequest);
        b.put("copy_ram_to_rom", Protocol::buildCopyRamToRomRequest);
        b.put("start_upload", p -> p.buildStartUploadRequest(0x41, 12));
        b.put("upload", p -> p.buildUploadRequest(7));
        b.put("end_upload", p -> p.buildEndUploadRequest(7));
        b.put("download", p -> p.buildDownloadRequest(0x41, 3, block));
        b.put("download_fragment", p -> Protocol.buildDownloadFragmentResponse(5, false, new byte[] {(byte) 0xaa,
            (byte) 0xbb}));
        b.put("download_fragment_last", p -> Protocol.buildDownloadFragmentResponse(5, true, new byte[] {(byte) 0xcc}));
        b.put("download_ended", p -> Protocol.buildDownloadEndedResponse(5));
        b.put("delete", p -> p.buildDeleteBlockRequest(0x41, 42));
        b.put("list_blocks", Protocol::buildListBlocksRequest);
        b.put("list_blocks_of_type", p -> p.buildListBlocksOfTypeRequest(0x41));
        b.put("block_info", p -> p.buildGetBlockInfoRequest(0x45, 1234));
        b.put("read_szl", p -> p.buildReadSzlRequest(0x0424, 0));
        b.put("szl_followup", p -> p.buildUserDataFollowupRequest(4, 1, 9));
        b.put("get_clock", Protocol::buildGetClockRequest);
        b.put("set_clock", p -> p.buildSetClockRequest(LocalDateTime.of(2024, 2, 29, 13, 14, 15, 160_000_000)));
        b.put("set_password", p -> p.buildSetSessionPasswordRequest(new byte[] {0, 1, 2, 3, 4, 5, 6, 7}));
        b.put("clear_password", Protocol::buildClearSessionPasswordRequest);
        return b;
    }

    @TestFactory
    List<DynamicTest> requestsMatchPythonSnap7() throws IOException {
        Map<String, String> recorded = recorded();
        Map<String, Function<Protocol, byte[]>> builders = builders();
        assertEquals(recorded.keySet(), builders.keySet());
        return builders.entrySet().stream()
                .map(e -> DynamicTest.dynamicTest(e.getKey(),
                        () -> assertEquals(recorded.get(e.getKey()), Hex.encode(e.getValue().apply(new Protocol())))))
                .toList();
    }
}
