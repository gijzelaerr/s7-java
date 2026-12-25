package io.github.gijzelaerr.s7;

import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * {@code s7-cli}: the command-line tool of s7-lean's command-line contract ({@code docs/CLI.md} in
 * gijzelaerr/s7-lean), so one harness can drive every port against the python-snap7 emulator.
 */
final class Cli {

    private static final String USAGE = String.join("\n",
            "usage: s7-cli --host HOST [--port N] [--rack N] [--slot N] [--timeout-ms N]",
            "              [--allow-write] COMMAND",
            "",
            "--slot defaults to 2, the CPU slot of an S7-300/400; S7-1200 and S7-1500 CPUs are in slot 1.",
            "",
            "read-only commands:",
            "  read db DB START (SIZE | --as TYPE)   read bytes or one typed value from a data block",
            "  read (i|q|m) START (SIZE | --as TYPE) read inputs, outputs or markers",
            "  read (c|t) START COUNT                read COUNT counters or timers from number START",
            "  info                                  order code, CPU, CP and protection information",
            "  state                                 CPU operating state",
            "  clock                                 PLC date and time",
            "  blocks list                           block counts by type",
            "  blocks info TYPE NUMBER               block metadata",
            "",
            "commands that need --allow-write (they can change controller state):",
            "  write db DB START (HEXBYTES | --as TYPE VALUE)",
            "  write (i|q|m) START (HEXBYTES | --as TYPE VALUE)",
            "  cpu (stop | hot-start | cold-start)",
            "  blocks delete TYPE NUMBER",
            "",
            "TYPE: u8 i8 u16 i16 u32 i32 u64 i64 real lreal bit:N   (write: integer types only)",
            "BLOCKTYPE: ob db sdb fc sfc fb sfb",
            "",
            "WARNING: s7-java is unofficial and experimental. Do not use it on operating equipment",
            "without independent review.");

    /** A usage or argument error: printed as {@code error: ...}, exit status 1. */
    static final class UsageException extends Exception {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    /** Library progress messages would mix with the contract's error lines on standard error. */
    private static final java.util.logging.Logger LIBRARY_LOG = java.util.logging.Logger.getLogger("io.github.gijzelaerr.s7");

    private Cli() {
    }

    public static void main(String[] args) {
        LIBRARY_LOG.setLevel(java.util.logging.Level.WARNING);
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(System.err, true, StandardCharsets.UTF_8);
        System.exit(run(args, out, err));
    }

    /** Runs one command line; returns the exit status. */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        List<String> list = Arrays.asList(args);
        if (list.isEmpty() || list.contains("--help") || list.contains("-h")) {
            out.println(USAGE);
            return 0;
        }
        Client client = null;
        try {
            String host = null;
            int port = 102;
            int rack = 0;
            int slot = 2;
            int timeoutMs = 5000;
            boolean allowWrite = false;
            int i = 0;
            loop:
            while (i < list.size()) {
                String a = list.get(i);
                switch (a) {
                    case "--host" -> host = value(list, ++i, a);
                    case "--port" -> port = (int) Math.min(number("--port", value(list, ++i, a)), Integer.MAX_VALUE);
                    case "--rack" -> rack = (int) number("--rack", value(list, ++i, a));
                    case "--slot" -> slot = (int) number("--slot", value(list, ++i, a));
                    case "--timeout-ms" -> timeoutMs = (int) Math.max(1,
                            Math.min(number("--timeout-ms", value(list, ++i, a)), Integer.MAX_VALUE));
                    case "--allow-write" -> allowWrite = true;
                    default -> {
                        break loop;
                    }
                }
                i++;
            }
            List<String> command = new ArrayList<>(list.subList(i, list.size()));
            if (host == null) {
                throw new UsageException("--host is required\n\n" + USAGE);
            }
            if (port > 65535) {
                throw new UsageException("--port must be at most 65535");
            }
            if (command.isEmpty()) {
                throw new UsageException(USAGE);
            }
            if (isMutating(command) && !allowWrite) {
                throw new UsageException("this command can change controller state; repeat it with --allow-write");
            }
            client = new Client();
            client.setParam(Parameter.RECV_TIMEOUT, timeoutMs);
            try {
                client.connect(host, rack, slot, port);
            } catch (RuntimeException e) {
                if (slot != 1) {
                    err.println("error: " + message(e));
                    err.println("hint: S7-1200 and S7-1500 CPUs are in slot 1; try --slot 1");
                    return 1;
                }
                throw e;
            }
            return command(client, command, out, err, host, rack, slot, port, timeoutMs);
        } catch (UsageException e) {
            err.println("error: " + e.getMessage());
            return 1;
        } catch (RuntimeException e) {
            err.println("error: " + message(e));
            return 1;
        } finally {
            if (client != null) {
                try {
                    client.disconnect();
                } catch (RuntimeException ignored) {
                    // already reported, or nothing to close
                }
            }
        }
    }

    private static String message(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private static String value(List<String> list, int i, String option) throws UsageException {
        if (i >= list.size()) {
            throw new UsageException(option + " needs a value\n\n" + USAGE);
        }
        return list.get(i);
    }

    /** A nonnegative integer in decimal or with a {@code 0x} prefix; at most {@link Long#MAX_VALUE}. */
    static long number(String label, String text) throws UsageException {
        BigInteger value;
        try {
            if (text.startsWith("0x") || text.startsWith("0X")) {
                String digits = text.substring(2);
                if (digits.isEmpty() || !digits.chars().allMatch(c -> Character.digit(c, 16) >= 0 && c < 0x80)) {
                    throw new NumberFormatException();
                }
                value = new BigInteger(digits, 16);
            } else {
                if (text.isEmpty() || !text.chars().allMatch(c -> c >= '0' && c <= '9')) {
                    throw new NumberFormatException();
                }
                value = new BigInteger(text);
            }
        } catch (NumberFormatException e) {
            throw new UsageException(label + " must be a nonnegative integer, got '" + text + "'");
        }
        return value.bitLength() < 63 ? value.longValue() : Long.MAX_VALUE;
    }

    private static int intArg(String label, String text) throws UsageException {
        long v = number(label, text);
        if (v > Integer.MAX_VALUE) {
            throw new UsageException(label + " is too large: " + text);
        }
        return (int) v;
    }

    private static boolean isMutating(List<String> command) {
        String first = command.get(0);
        return first.equals("write") || first.equals("cpu")
                || (first.equals("blocks") && command.size() > 1 && command.get(1).equals("delete"));
    }

    private static Area area(String text) {
        return switch (text) {
            case "i" -> Area.PE;
            case "q" -> Area.PA;
            case "m" -> Area.MK;
            case "db" -> Area.DB;
            default -> null;
        };
    }

    private static Block blockType(String text) throws UsageException {
        return switch (text) {
            case "ob" -> Block.OB;
            case "db" -> Block.DB;
            case "sdb" -> Block.SDB;
            case "fc" -> Block.FC;
            case "sfc" -> Block.SFC;
            case "fb" -> Block.FB;
            case "sfb" -> Block.SFB;
            default -> throw new UsageException("unknown block type '" + text + "' (use ob db sdb fc sfc fb sfb)");
        };
    }

    static int typeSize(String type) throws UsageException {
        return switch (type) {
            case "u8", "i8" -> 1;
            case "u16", "i16" -> 2;
            case "u32", "i32", "real" -> 4;
            case "u64", "i64", "lreal" -> 8;
            default -> {
                if (type.startsWith("bit:")) {
                    int bit = intArg("bit index", type.substring(4));
                    if (bit > 7) {
                        throw new UsageException("bit index must be 0-7");
                    }
                    yield 1;
                }
                throw new UsageException("unknown type '" + type + "'");
            }
        };
    }

    static String showValue(String type, byte[] data) throws UsageException {
        ByteBuffer b = ByteBuffer.wrap(data);
        return switch (type) {
            case "u8" -> Integer.toString(data[0] & 0xff);
            case "i8" -> Integer.toString(data[0]);
            case "u16" -> Integer.toString(b.getShort() & 0xffff);
            case "i16" -> Integer.toString(b.getShort());
            case "u32" -> Long.toString(b.getInt() & 0xffffffffL);
            case "i32" -> Integer.toString(b.getInt());
            case "u64" -> Long.toUnsignedString(b.getLong());
            case "i64" -> Long.toString(b.getLong());
            case "real" -> Float.toString(b.getFloat());
            case "lreal" -> Double.toString(b.getDouble());
            default -> {
                int bit = intArg("bit index", type.substring(4));
                yield ((data[0] >> bit) & 1) != 0 ? "true" : "false";
            }
        };
    }

    static byte[] encodeValue(String type, String text) throws UsageException {
        BigInteger value;
        try {
            value = new BigInteger(text);
        } catch (NumberFormatException e) {
            throw new UsageException("value must be an integer, got '" + text + "'");
        }
        int size;
        boolean signed;
        switch (type) {
            case "u8" -> { size = 1; signed = false; }
            case "i8" -> { size = 1; signed = true; }
            case "u16" -> { size = 2; signed = false; }
            case "i16" -> { size = 2; signed = true; }
            case "u32" -> { size = 4; signed = false; }
            case "i32" -> { size = 4; signed = true; }
            case "u64" -> { size = 8; signed = false; }
            case "i64" -> { size = 8; signed = true; }
            default -> throw new UsageException("typed writes support integer types only, got '" + type + "'");
        }
        BigInteger low = signed ? BigInteger.ONE.shiftLeft(size * 8 - 1).negate() : BigInteger.ZERO;
        BigInteger high = signed ? BigInteger.ONE.shiftLeft(size * 8 - 1).subtract(BigInteger.ONE)
                : BigInteger.ONE.shiftLeft(size * 8).subtract(BigInteger.ONE);
        if (value.compareTo(low) < 0 || value.compareTo(high) > 0) {
            throw new UsageException(value + " is out of range for " + type);
        }
        byte[] out = new byte[size];
        long v = value.longValue();
        for (int i = size - 1; i >= 0; i--) {
            out[i] = (byte) v;
            v >>= 8;
        }
        return out;
    }

    static byte[] fromHex(String text) throws UsageException {
        StringBuilder digits = new StringBuilder();
        for (char c : text.toCharArray()) {
            if (c != ' ' && c != ':') {
                digits.append(c);
            }
        }
        if (digits.length() % 2 != 0) {
            throw new UsageException("hex data must have an even number of digits");
        }
        byte[] out = new byte[digits.length() / 2];
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            int d = c < 0x80 ? Character.digit(c, 16) : -1;
            if (d < 0) {
                throw new UsageException("invalid hex digit '" + c + "'");
            }
            out[i / 2] = (byte) (out[i / 2] << 4 | d);
        }
        return out;
    }

    private static int bcd3(int word) {
        int ones = word & 0xf;
        int tens = (word >> 4) & 0xf;
        int hundreds = (word >> 8) & 0xf;
        return ones < 10 && tens < 10 && hundreds < 10 ? hundreds * 100 + tens * 10 + ones : -1;
    }

    private static final int[] TIME_BASES = {10, 100, 1000, 10000};

    private static void counterTimer(Client client, Area area, String startText, String countText, PrintStream out)
            throws UsageException {
        int start = intArg("START", startText);
        int count = intArg("COUNT", countText);
        byte[] data = area == Area.CT ? client.ctRead(start, count) : client.tmRead(start, count);
        for (int i = 0; i < data.length / 2; i++) {
            int word = (data[2 * i] & 0xff) << 8 | (data[2 * i + 1] & 0xff);
            int value = bcd3(word);
            String decoded;
            if (value < 0) {
                decoded = "not BCD";
            } else if (area == Area.CT) {
                decoded = Integer.toString(value);
            } else {
                int base = TIME_BASES[(word >> 12) & 3];
                decoded = (value * base) + " ms (" + value + " x " + base + " ms)";
            }
            out.println((area == Area.CT ? "C" : "T") + (start + i) + " " + String.format("%04x", word) + " "
                    + decoded);
        }
    }

    private static String text(byte[] field) {
        int end = field.length;
        while (end > 0 && (field[end - 1] == 0 || field[end - 1] == 0x20)) {
            end--;
        }
        return new String(field, 0, end, StandardCharsets.ISO_8859_1);
    }

    private static int command(Client client, List<String> c, PrintStream out, PrintStream err, String host,
            int rack, int slot, int port, int timeoutMs) throws UsageException {
        int n = c.size();
        String verb = c.get(0);
        if (verb.equals("read") && n == 4 && (c.get(1).equals("c") || c.get(1).equals("t"))) {
            counterTimer(client, c.get(1).equals("c") ? Area.CT : Area.TM, c.get(2), c.get(3), out);
            return 0;
        }
        if ((verb.equals("read") || verb.equals("write")) && n >= 2) {
            Area area = area(c.get(1));
            if (area == null) {
                throw new UsageException("unknown area '" + c.get(1) + "' (use db i q m"
                        + (verb.equals("read") ? ", or c t START COUNT)" : ")"));
            }
            int k = 2;
            int db = 0;
            if (area == Area.DB) {
                if (n <= k) {
                    throw new UsageException(USAGE);
                }
                db = intArg("DB", c.get(k++));
            }
            if (n <= k) {
                throw new UsageException(USAGE);
            }
            int start = intArg("START", c.get(k++));
            List<String> spec = c.subList(k, n);
            if (verb.equals("read")) {
                if (spec.size() == 1) {
                    int size = intArg("SIZE", spec.get(0));
                    byte[] data = size == 0 ? new byte[0] : client.readArea(area, db, start, size);
                    out.println(Hex.encode(data));
                } else if (spec.size() == 2 && spec.get(0).equals("--as")) {
                    int size = typeSize(spec.get(1));
                    out.println(showValue(spec.get(1), client.readArea(area, db, start, size)));
                } else {
                    throw new UsageException(USAGE);
                }
                return 0;
            }
            byte[] payload;
            if (spec.size() == 1) {
                payload = fromHex(spec.get(0));
            } else if (spec.size() == 3 && spec.get(0).equals("--as")) {
                payload = encodeValue(spec.get(1), spec.get(2));
            } else {
                throw new UsageException(USAGE);
            }
            if (payload.length > 0) {
                client.writeArea(area, db, start, payload);
            }
            out.println("wrote " + payload.length + " byte(s); the controller acknowledged the write");
            return 0;
        }
        String joined = String.join(" ", c);
        switch (joined) {
            case "info" -> {
                return info(client, out, err, host, rack, slot, port, timeoutMs);
            }
            case "state" -> {
                CpuState state = client.getCpuState();
                out.println("CpuState." + switch (state) {
                    case RUN -> "running";
                    case STOP -> "stopped";
                    case UNKNOWN -> "unknown";
                });
                return 0;
            }
            case "clock" -> {
                out.println(client.getPlcDateTime());
                return 0;
            }
            case "blocks list" -> {
                BlocksList b = client.listBlocks();
                out.println(String.format(Locale.ROOT, "OB %d FB %d FC %d SFB %d SFC %d DB %d SDB %d", b.obCount(),
                        b.fbCount(), b.fcCount(), b.sfbCount(), b.sfcCount(), b.dbCount(), b.sdbCount()));
                return 0;
            }
            case "cpu stop" -> {
                client.plcStop();
                out.println("stop acknowledged");
                return 0;
            }
            case "cpu hot-start" -> {
                client.plcHotStart();
                out.println("hot start acknowledged");
                return 0;
            }
            case "cpu cold-start" -> {
                client.plcColdStart();
                out.println("cold start acknowledged");
                return 0;
            }
            default -> {
                // handled below
            }
        }
        if (n == 4 && verb.equals("blocks") && c.get(1).equals("info")) {
            BlockInfo info = client.getBlockInfo(blockType(c.get(2)), intArg("NUMBER", c.get(3)));
            out.println("number: " + info.blkNumber());
            out.println("block type (outer byte): " + info.blkType());
            out.println("sub block type: " + info.subBlkType());
            out.println("language: " + info.blkLang());
            out.println("flags: " + info.blkFlags());
            out.println("MC7 size: " + info.mc7Size());
            out.println("load size: " + info.loadSize());
            out.println("local data size: " + info.localData());
            out.println("SBB size: " + info.sbbLength());
            out.println("checksum: " + info.checksum());
            out.println("version: " + info.version());
            out.println("code date (raw): " + Hex.encode(info.codeDate()));
            out.println("interface date (raw): " + Hex.encode(info.intfDate()));
            out.println("author: " + text(info.author()));
            out.println("family: " + text(info.family()));
            out.println("name: " + text(info.header()));
            return 0;
        }
        if (n == 4 && verb.equals("blocks") && c.get(1).equals("delete")) {
            client.delete(blockType(c.get(2)), intArg("NUMBER", c.get(3)));
            out.println("block deleted");
            return 0;
        }
        throw new UsageException(USAGE);
    }

    private interface Part {
        String read(Client client);
    }

    private static int info(Client client, PrintStream out, PrintStream err, String host, int rack, int slot,
            int port, int timeoutMs) {
        String[] labels = {"order code", "CPU information", "CP information", "protection"};
        Part[] parts = {
            cl -> cl.getOrderCode().toString(),
            cl -> cl.getCpuInfo().toString(),
            cl -> cl.getCpInfo().toString(),
            cl -> cl.getProtection().toString(),
        };
        List<String> refused = new ArrayList<>();
        Client current = client;
        for (int i = 0; i < parts.length; i++) {
            try {
                out.println(parts[i].read(current));
            } catch (RuntimeException e) {
                err.println("error: " + labels[i] + ": " + message(e));
                refused.add(labels[i]);
                if (!current.isConnected()) {
                    if (current != client) {
                        current.disconnect();
                    }
                    current = new Client();
                    current.setParam(Parameter.RECV_TIMEOUT, timeoutMs);
                    current.connect(host, rack, slot, port);
                }
            }
        }
        if (current != client) {
            current.disconnect();
        }
        if (!refused.isEmpty()) {
            err.println("error: the controller refused: " + String.join(", ", refused));
            return 1;
        }
        return 0;
    }
}
