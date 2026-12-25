package io.github.gijzelaerr.s7;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The partner against a python-snap7 Partner ({@code integration/partner_peer.py}), run with the interpreter that
 * {@code integration/run.py} names in {@code S7_PYTHON}; skipped without it.
 */
@EnabledIfEnvironmentVariable(named = "S7_PYTHON", matches = ".+")
class PartnerPeerTest {

    private static Process peer(String... args) throws Exception {
        String[] cmd = new String[args.length + 2];
        cmd[0] = System.getenv("S7_PYTHON");
        cmd[1] = "integration/partner_peer.py";
        System.arraycopy(args, 0, cmd, 2, args.length);
        return new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    @Test
    void activeEndTalksToAPythonPassivePartner() throws Exception {
        Process p = peer("passive");
        try {
            BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line = out.readLine();
            assertTrue(line != null && line.startsWith("PORT "), "peer said " + line);
            int port = Integer.parseInt(line.substring(5).trim());
            try (Partner partner = Partner.connect("127.0.0.1", port, 0x0102, 0x0100, 480, Duration.ofSeconds(10))) {
                for (int size : new int[] {10, 440, 445, 2000, 65534}) {
                    byte[] block = new byte[size];
                    for (int i = 0; i < size; i++) {
                        block[i] = (byte) (i * 13);
                    }
                    partner.bSend(41, block);
                    Partner.Received got = partner.receive(Duration.ofSeconds(10));
                    byte[] want = new byte[size];
                    for (int i = 0; i < size; i++) {
                        want[size - 1 - i] = block[i];
                    }
                    assertFalse(got.usend());
                    assertEquals(42, got.rid());
                    assertArrayEquals(want, got.items().get(0), "echo of " + size + " bytes");
                }
                partner.uSend(5, new byte[] {1, 2, 3}, new byte[] {4}, new byte[] {5, 6});
                Partner.Received got = partner.receive(Duration.ofSeconds(10));
                assertTrue(got.usend());
                assertEquals(6, got.rid());
                assertEquals(3, got.items().size());
                assertArrayEquals(new byte[] {5, 6}, got.items().get(0));
                assertArrayEquals(new byte[] {4}, got.items().get(1));
                assertArrayEquals(new byte[] {1, 2, 3}, got.items().get(2));
            }
        } finally {
            p.getOutputStream().close();
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        }
    }

    @Test
    void passiveEndAcceptsAPythonActivePartner() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Process p = peer("active", Integer.toString(server.getLocalPort()));
            try (Partner partner = Partner.accept(server, 480, Duration.ofSeconds(10))) {
                Partner.Received got = partner.receive(Duration.ofSeconds(10));
                assertFalse(got.usend());
                assertEquals(7, got.rid());
                byte[] block = got.items().get(0);
                assertEquals(3000, block.length);
                for (int i = 0; i < block.length; i++) {
                    assertEquals((byte) (i * 7), block[i], "byte " + i);
                }
                byte[] reversed = new byte[block.length];
                for (int i = 0; i < block.length; i++) {
                    reversed[block.length - 1 - i] = block[i];
                }
                partner.bSend(8, reversed);
                assertTrue(p.waitFor(30, TimeUnit.SECONDS));
            }
            String said = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            assertEquals("OK", said);
            assertEquals(0, p.exitValue());
        }
    }
}
