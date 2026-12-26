package io.github.gijzelaerr.s7;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * The stress client {@code integration/stress.py} runs: {@code StressClient HOST PORT SECONDS SEED}. It writes and
 * reads back data, reads several items at once and asks for CPU information until SECONDS have passed, connects
 * again when the connection is gone, and prints what happened as one line of JSON.
 */
public final class StressClient {
    private static final int DB = 2;
    private static final int DB_SIZE = 65536;
    private static final int LONGEST = 1200;

    private final Random random;
    private int start;
    /** What the last successful write left at {@link #start}. */
    private byte[] written = {};
    private int mismatches;
    private int wrongSize;

    private StressClient(long seed) {
        random = new Random(seed);
    }

    private void compare(byte[] got, byte[] want) {
        if (got.length != want.length) {
            wrongSize++;
        } else if (!Arrays.equals(got, want)) {
            mismatches++;
        }
    }

    private void writeAndRead(Client client) {
        written = new byte[0];
        byte[] data = new byte[1 + random.nextInt(LONGEST)];
        random.nextBytes(data);
        start = random.nextInt(DB_SIZE - data.length);
        client.dbWrite(DB, start, data);
        written = data;
        compare(client.dbRead(DB, start, data.length), data);
    }

    private void readItems(Client client) {
        if (written.length < 8) {
            writeAndRead(client);
            return;
        }
        List<Client.Item> items = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            int size = 1 + random.nextInt(Math.min(200, written.length));
            items.add(new Client.Item(Area.DB, DB, start + random.nextInt(written.length - size + 1), size, null));
        }
        List<byte[]> got = client.readMultiVars(items);
        if (got.size() != items.size()) {
            wrongSize++;
            return;
        }
        for (int i = 0; i < got.size(); i++) {
            int at = items.get(i).start() - start;
            compare(got.get(i), Arrays.copyOfRange(written, at, at + items.get(i).size()));
        }
    }

    private void information(Client client) {
        switch (random.nextInt(8)) {
            case 0 -> client.getCpuInfo();
            case 1 -> client.getCpuState();
            case 2 -> client.listBlocks();
            case 3 -> client.listBlocksOfType(Block.DB, 100);
            case 4 -> client.getBlockInfo(Block.DB, 1);
            case 5 -> client.getPlcDateTime();
            case 6 -> client.fullUpload(Block.DB, 1);
            default -> client.readSzl(0x001C, 0);
        }
    }

    public static void main(String[] args) throws InterruptedException {
        if (args.length != 4) {
            System.err.println("usage: StressClient HOST PORT SECONDS SEED");
            System.exit(2);
        }
        java.util.logging.LogManager.getLogManager().reset();
        long end = System.nanoTime() + (long) (Double.parseDouble(args[2]) * 1e9);
        StressClient stress = new StressClient(Long.parseLong(args[3]));
        int ok = 0;
        int errors = 0;
        int connects = 0;
        long slowest = 0;
        boolean recovered = false;
        List<String> unexpected = new ArrayList<>();
        Client client = new Client();
        client.setReceiveTimeout(Duration.ofMillis(500));
        while (System.nanoTime() < end) {
            long began = System.nanoTime();
            try {
                if (!client.isConnected()) {
                    connects++;
                    client.connect(args[0], 0, 1, Integer.parseInt(args[1]));
                } else {
                    int choice = stress.random.nextInt(500);
                    if (choice == 0) {
                        client.disconnect();
                    } else if (choice < 250) {
                        stress.writeAndRead(client);
                    } else if (choice < 400) {
                        stress.readItems(client);
                    } else {
                        stress.information(client);
                    }
                }
                ok++;
                recovered = true;
            } catch (RuntimeException e) {
                errors++;
                recovered = false;
                System.err.println(e);
                if (!(e instanceof S7Exception)) {
                    StackTraceElement[] trace = e.getStackTrace(); // empty when the JVM leaves it out
                    unexpected.add(e + (trace.length == 0 ? "" : " at " + trace[0]));
                }
                Thread.sleep(10);
            }
            slowest = Math.max(slowest, (System.nanoTime() - began) / 1_000_000);
        }
        client.disconnect();
        StringBuilder list = new StringBuilder();
        for (String text : unexpected) {
            list.append(list.isEmpty() ? "" : ", ").append('"').append(text.replaceAll("[\"\\\\\\p{Cntrl}]", "'")).append('"');
        }
        System.out.println("{\"ok\": " + ok + ", \"errors\": " + errors + ", \"connects\": " + connects + ", \"mismatches\": "
                + stress.mismatches + ", \"wrong_size\": " + stress.wrongSize + ", \"unexpected\": [" + list
                + "], \"slowest_ms\": " + slowest + ", \"recovered\": " + recovered + "}");
    }
}
