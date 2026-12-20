package io.github.gijzelaerr.s7;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A PLC tag: where a value lives and its S7 type, as python-snap7's {@code snap7.tags.Tag}.
 *
 * <p>Parse addresses with {@link Tags#parseTag}. {@link #toString()} gives the PLC4X form, or the nodeS7
 * form for a tag parsed from nodeS7 syntax when nodeS7 can name it.
 *
 * @param area the memory area (DB, MK, PE or PA)
 * @param dbNumber the DB number, 0 outside a DB
 * @param byteOffset the byte offset
 * @param datatype the S7 type name as written ({@code INT}, {@code STRING[20]}, ...)
 * @param bit the bit index of a BOOL (0-7)
 * @param count the number of elements, 1 for a scalar
 * @param name an optional name
 * @param accessSequence the LIDs of a symbolic (S7CommPlus) tag; empty for an absolute tag
 * @param symbolCrc the symbol CRC of a symbolic tag
 * @param dialect the syntax the tag was parsed from, which decides its {@code toString}
 */
public record Tag(Area area, int dbNumber, int byteOffset, String datatype, int bit, int count, String name,
        List<Integer> accessSequence, long symbolCrc, Dialect dialect) {

    /** The address syntax a tag came from. */
    public enum Dialect {
        /** Built in code or loaded from a file. */
        PLAIN,
        /** PLC4X syntax ({@code DB1:10:INT}). */
        PLC4X,
        /** nodeS7 syntax ({@code DB1,I10}). */
        NODES7
    }

    static final Pattern STRING_RE = Pattern.compile("^(STRING|WSTRING|FSTRING)\\[(\\d+)]$", Pattern.CASE_INSENSITIVE);

    static final Map<String, Integer> TYPE_SIZE = Map.ofEntries(Map.entry("BOOL", 1), Map.entry("BYTE", 1),
            Map.entry("SINT", 1), Map.entry("USINT", 1), Map.entry("CHAR", 1), Map.entry("INT", 2),
            Map.entry("UINT", 2), Map.entry("WORD", 2), Map.entry("WCHAR", 2), Map.entry("DATE", 2),
            Map.entry("S5TIME", 2), Map.entry("DINT", 4), Map.entry("UDINT", 4), Map.entry("DWORD", 4),
            Map.entry("REAL", 4), Map.entry("TIME", 4), Map.entry("TOD", 4), Map.entry("LINT", 8),
            Map.entry("ULINT", 8), Map.entry("LWORD", 8), Map.entry("LREAL", 8), Map.entry("LTIME", 8),
            Map.entry("LTOD", 8), Map.entry("LDT", 8), Map.entry("DT", 8), Map.entry("DTL", 12));

    public Tag {
        if (datatype.toUpperCase(Locale.ROOT).equals("BOOL") && (bit < 0 || bit > 7)) {
            throw new IllegalArgumentException("Bit index must be 0-7, got " + bit);
        }
        accessSequence = List.copyOf(accessSequence);
        name = name == null ? "" : name;
    }

    /** An absolute tag. */
    public Tag(Area area, int dbNumber, int byteOffset, String datatype, int bit, int count) {
        this(area, dbNumber, byteOffset, datatype, bit, count, "", List.of(), 0, Dialect.PLAIN);
    }

    /** An absolute scalar tag. */
    public Tag(Area area, int dbNumber, int byteOffset, String datatype) {
        this(area, dbNumber, byteOffset, datatype, 0, 1);
    }

    /** Whether this is a symbolic (S7CommPlus LID) tag. */
    public boolean isSymbolic() {
        return !accessSequence.isEmpty();
    }

    /** The number of bytes the tag covers. */
    public int size() {
        String upper = datatype.toUpperCase(Locale.ROOT);
        Matcher m = STRING_RE.matcher(upper);
        long elem;
        if (m.matches()) {
            long length = Long.parseLong(m.group(2));
            elem = switch (m.group(1)) {
                case "FSTRING" -> length;
                case "STRING" -> 2 + length;
                default -> 4 + length * 2;
            };
        } else if (TYPE_SIZE.containsKey(upper)) {
            elem = TYPE_SIZE.get(upper);
        } else {
            throw new IllegalArgumentException("Unknown S7 type: " + datatype);
        }
        if (upper.equals("BOOL")) {
            return Math.toIntExact(((long) bit + count + 7) / 8);
        }
        return Math.toIntExact(elem * count);
    }

    @Override
    public String toString() {
        if (dialect == Dialect.NODES7 && Tags.nodeS7NameError(this) == null) {
            return Tags.renderNodeS7(this);
        }
        return Tags.renderPlc4x(this);
    }
}
