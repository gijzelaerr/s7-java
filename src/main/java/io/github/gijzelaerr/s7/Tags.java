package io.github.gijzelaerr.s7;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * Tag addresses and values, as python-snap7's {@code snap7.tags}: PLC4X ({@code DB1:10:INT},
 * {@code DB1.DBX0.3:BOOL}, {@code M7:WORD}) and nodeS7 ({@code DB1,I10}, {@code MW7}) syntax, the
 * values in a tag's bytes, and tag lists from CSV, JSON and TIA Portal XML.
 *
 * <p>Decoded values: BOOL {@link Boolean}; BYTE, SINT, USINT, INT, UINT, WORD and DINT {@link Integer};
 * UDINT, DWORD and LINT {@link Long}; ULINT and LWORD {@link BigInteger}; REAL {@link Float}; LREAL
 * {@link Double}; CHAR, WCHAR and the strings {@link String}; DATE {@link LocalDate}; TOD, LTIME and LTOD
 * {@link Duration}; LDT and DTL {@link LocalDateTime}; S5TIME, TIME and DT their python-snap7 text; an
 * array a {@link List}.
 */
public final class Tags {

    private Tags() {
    }

    private static final Map<Area, String> AREA_PREFIX = Map.of(Area.DB, "DB", Area.MK, "M", Area.PE, "I", Area.PA, "Q");

    // ----- parsing ----------------------------------------------------------------------------------------------

    /** {@code parse_tag(address, strict=True)}. */
    public static Tag parseTag(String address) {
        return parseTag(address, true, "");
    }

    /**
     * Parses a PLC4X or nodeS7 address. A comma means nodeS7 and a colon PLC4X; with {@code strict} false a
     * bare short form ({@code MW7}, {@code M7.1}) is read as nodeS7. With {@code strict} the type must have
     * a known size.
     */
    public static Tag parseTag(String address, boolean strict, String name) {
        String s = address.strip();
        Tag tag;
        if (s.contains(",")) {
            tag = parseNodeS7(s, name);
        } else if (s.contains(":")) {
            tag = parsePlc4x(s, name);
        } else if (strict) {
            throw new IllegalArgumentException("Ambiguous tag syntax '" + address + "': must contain ',' (nodeS7) "
                    + "or ':TYPE' (PLC4X). Pass strict=False to accept bare short forms.");
        } else {
            tag = parseNodeS7(s, name);
        }
        if (strict) {
            try {
                tag.size();
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Tag address '" + address + "' has a type with no known size: "
                        + tag.datatype(), e);
            }
        }
        return tag;
    }

    private static Tag make(Area area, int db, int offset, int bit, String datatype, int count, String name,
            Tag.Dialect dialect) {
        return new Tag(area, db, offset, datatype, bit, count, name, List.of(), 0, dialect);
    }

    private static String upper(String s) {
        return s.toUpperCase(Locale.ROOT);
    }

    /** {@code PLC4XTag.parse}. */
    public static Tag parsePlc4x(String address, String name) {
        String s = upper(address.strip());
        if (!s.contains(":")) {
            throw new IllegalArgumentException(
                    "PLC4X tag address must include type (e.g. 'DB1.DBX0.0:BOOL'): " + address);
        }
        String[] parts = s.split(":", -1);
        if (parts.length == 3 && parts[0].startsWith("DB")) {
            int db = parseNumber(parts[0].substring(2), address);
            int[] offset = parseOffset(parts[1], address);
            Object[] type = parseType(parts[2], address);
            checkBit((String) type[0], parts[1], address);
            return make(Area.DB, db, offset[0], offset[1], (String) type[0], (Integer) type[1], name, Tag.Dialect.PLC4X);
        }
        if (parts.length != 2) {
            throw new IllegalArgumentException("Invalid PLC4X tag address: " + address);
        }
        String addr = parts[0];
        Object[] type = parseType(parts[1], address);
        String datatype = (String) type[0];
        int count = (Integer) type[1];
        if (addr.startsWith("%")) {
            addr = addr.substring(1);
        }
        if (addr.startsWith("DB") && addr.contains(".")) {
            int dot = addr.indexOf('.');
            int db = parseNumber(addr.substring(2, dot), address);
            String addrPart = addr.substring(dot + 1);
            int[] offset = parseDbAddress(addrPart, address);
            checkBit(datatype, addrPart, address);
            return make(Area.DB, db, offset[0], offset[1], datatype, count, name, Tag.Dialect.PLC4X);
        }
        for (String prefix : new String[] {"M", "I", "Q"}) {
            if (addr.startsWith(prefix)) {
                int[] offset = parseSimpleAddress(addr.substring(1), address);
                checkBit(datatype, addr, address);
                Area area = prefix.equals("M") ? Area.MK : prefix.equals("I") ? Area.PE : Area.PA;
                return make(area, 0, offset[0], offset[1], datatype, count, name, Tag.Dialect.PLC4X);
            }
        }
        throw new IllegalArgumentException("Unsupported PLC4X tag address: " + address);
    }

    private static final Pattern NODES7_DB = Pattern.compile("^DB([0-9]+),([A-Z]+)([0-9]+)(?:\\.([0-9]+))?\\z");
    private static final Pattern NODES7_AREA = Pattern.compile("^([MIQEA])([A-Z]*)([0-9]+)(?:\\.([0-9]+))?\\z");
    private static final String[][] NODES7_TYPECODES = {
        {"USINT", "USINT"}, {"SINT", "SINT"}, {"ULI", "ULINT"}, {"LI", "LINT"}, {"LW", "LWORD"}, {"LR", "LREAL"},
        {"WS", "WSTRING"}, {"DI", "DINT"}, {"DW", "DWORD"}, {"X", "BOOL"}, {"B", "BYTE"}, {"C", "CHAR"},
        {"I", "INT"}, {"W", "WORD"}, {"D", "DWORD"}, {"R", "REAL"}, {"S", "STRING"},
    };
    private static final Map<String, String> TYPE_TO_NODES7 = Map.ofEntries(Map.entry("BOOL", "X"),
            Map.entry("BYTE", "B"), Map.entry("CHAR", "C"), Map.entry("SINT", "SINT"), Map.entry("USINT", "USINT"),
            Map.entry("INT", "I"), Map.entry("WORD", "W"), Map.entry("DINT", "DI"), Map.entry("DWORD", "DW"),
            Map.entry("REAL", "R"), Map.entry("LREAL", "LR"), Map.entry("LINT", "LI"), Map.entry("ULINT", "ULI"),
            Map.entry("LWORD", "LW"));

    private static int decimal(String digits) {
        return new BigInteger(digits).intValueExact();
    }

    /** {@code NodeS7Tag.parse}. */
    public static Tag parseNodeS7(String address, String name) {
        String s = upper(address.strip());
        if (s.startsWith("%")) {
            s = s.substring(1);
        }
        if (s.startsWith("DB") && s.contains(",")) {
            Matcher m = NODES7_DB.matcher(s);
            if (!m.matches()) {
                throw new IllegalArgumentException("Invalid nodeS7 DB address: " + address);
            }
            Object[] t = nodeS7Type(m.group(2), m.group(4));
            return make(Area.DB, decimal(m.group(1)), decimal(m.group(3)), (Integer) t[1], (String) t[0],
                    (Integer) t[2], name, Tag.Dialect.NODES7);
        }
        Matcher m = NODES7_AREA.matcher(s);
        if (m.matches()) {
            Area area = switch (m.group(1)) {
                case "M" -> Area.MK;
                case "I", "E" -> Area.PE;
                default -> Area.PA;
            };
            String typecode = m.group(2);
            int offset = decimal(m.group(3));
            String trailing = m.group(4);
            if (typecode.isEmpty()) {
                if (trailing == null) {
                    throw new IllegalArgumentException("Ambiguous nodeS7 address '" + address
                            + "': bare area+offset needs a bit suffix (M7.1) or typecode (MW7).");
                }
                return make(area, 0, offset, decimal(trailing), "BOOL", 1, name, Tag.Dialect.NODES7);
            }
            Object[] t = nodeS7Type(typecode, trailing);
            return make(area, 0, offset, (Integer) t[1], (String) t[0], (Integer) t[2], name, Tag.Dialect.NODES7);
        }
        throw new IllegalArgumentException("Invalid nodeS7 tag address: " + address);
    }

    private static Object[] nodeS7Type(String typecode, String trailing) {
        for (String[] entry : NODES7_TYPECODES) {
            if (typecode.equals(entry[0])) {
                String dtype = entry[1];
                if (dtype.equals("BOOL")) {
                    if (trailing == null) {
                        throw new IllegalArgumentException("nodeS7 BOOL address needs a bit suffix (X0.0)");
                    }
                    return new Object[] {"BOOL", decimal(trailing), 1};
                }
                if (dtype.equals("STRING") || dtype.equals("WSTRING")) {
                    if (trailing == null) {
                        throw new IllegalArgumentException("nodeS7 " + dtype + " address needs a length suffix (S0.20)");
                    }
                    return new Object[] {dtype + "[" + new BigInteger(trailing) + "]", 0, 1};
                }
                if (trailing != null) {
                    throw new IllegalArgumentException("nodeS7 " + dtype + " address does not take a trailing .N suffix");
                }
                return new Object[] {dtype, 0, 1};
            }
        }
        throw new IllegalArgumentException("Unknown nodeS7 typecode: '" + typecode + "'");
    }

    /** {@code Tag.from_access_string}: a symbolic tag from an S7CommPlus access string such as {@code 8A0E0001.A}. */
    public static Tag fromAccessString(String accessString, String datatype, String name, long symbolCrc, int count) {
        String[] parts = accessString.strip().split("\\.", -1);
        long[] ids = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            ids[i] = Long.parseLong(parts[i].strip(), 16);
        }
        long accessArea = ids[0];
        List<Integer> lids = new ArrayList<>();
        for (int i = 1; i < ids.length; i++) {
            lids.add((int) ids[i]);
        }
        Area area = Area.DB;
        int db = 0;
        if (accessArea >= 0x8A0E0000L) {
            db = (int) (accessArea - 0x8A0E0000L);
        } else if (accessArea == 82) {
            area = Area.MK;
        } else if (accessArea == 80) {
            area = Area.PE;
        } else if (accessArea == 81) {
            area = Area.PA;
        }
        Object[] type = parseType(datatype, "");
        int parsedCount = (Integer) type[1];
        return new Tag(area, db, 0, (String) type[0], 0, parsedCount > 1 ? parsedCount : count, name, lids, symbolCrc,
                Tag.Dialect.PLAIN);
    }

    static int parseNumber(String s, String address) {
        if (s.isEmpty() || !s.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException("Invalid number '" + s + "' in tag address '"
                    + (address.isEmpty() ? s : address) + "'");
        }
        return decimal(s);
    }

    /** {@code _parse_type}: the type and the array count. */
    static Object[] parseType(String typePart, String address) {
        String t = typePart.strip();
        if (t.contains("[") && t.endsWith("]")) {
            int open = t.indexOf('[');
            String base = t.substring(0, open);
            String inner = t.substring(open + 1, t.length() - 1);
            String where = address.isEmpty() ? t : address;
            String baseUpper = upper(base);
            if (baseUpper.equals("STRING") || baseUpper.equals("WSTRING") || baseUpper.equals("FSTRING")) {
                parseNumber(inner, where);
                return new Object[] {t, 1};
            }
            int count = parseNumber(inner, where);
            if (count < 1) {
                throw new IllegalArgumentException("Array count must be at least 1 in '" + where + "'");
            }
            return new Object[] {base, count};
        }
        return new Object[] {t, 1};
    }

    static int[] parseOffset(String s, String address) {
        if (s.contains(".")) {
            String[] parts = s.split("\\.", -1);
            if (parts.length != 2) {
                throw new IllegalArgumentException("too many values to unpack (expected 2)");
            }
            return new int[] {parseNumber(parts[0], address), parseNumber(parts[1], address)};
        }
        return new int[] {parseNumber(s, address), 0};
    }

    private static void checkBit(String datatype, String addrPart, String address) {
        if (addrPart.contains(".") && !upper(datatype).equals("BOOL")) {
            throw new IllegalArgumentException("Only a BOOL tag takes a bit index: " + address);
        }
    }

    private static int[] parseDbAddress(String s, String address) {
        if (s.startsWith("DBX")) {
            return parseOffset(s.substring(3), address);
        }
        if (s.startsWith("DBB") || s.startsWith("DBW") || s.startsWith("DBD")) {
            return new int[] {parseNumber(s.substring(3), address), 0};
        }
        throw new IllegalArgumentException("Invalid DB address: " + s);
    }

    private static int[] parseSimpleAddress(String s, String address) {
        if (s.startsWith("B") || s.startsWith("W") || s.startsWith("D")) {
            return new int[] {parseNumber(s.substring(1), address), 0};
        }
        return parseOffset(s, address);
    }

    // ----- rendering --------------------------------------------------------------------------------------------

    /** The PLC4X text of a tag ({@code _render_plc4x}). */
    public static String renderPlc4x(Tag tag) {
        String dtUpper = upper(tag.datatype());
        String dtPart;
        if (Tag.STRING_RE.matcher(dtUpper).matches()) {
            dtPart = tag.datatype();
        } else if (tag.count() > 1) {
            dtPart = tag.datatype() + "[" + tag.count() + "]";
        } else {
            dtPart = tag.datatype();
        }
        if (tag.area() == Area.DB) {
            if (dtUpper.equals("BOOL")) {
                return "DB" + tag.dbNumber() + ".DBX" + tag.byteOffset() + "." + tag.bit() + ":" + upper(dtPart);
            }
            return "DB" + tag.dbNumber() + ":" + tag.byteOffset() + ":" + dtPart;
        }
        String prefix = AREA_PREFIX.getOrDefault(tag.area(), "?");
        if (dtUpper.equals("BOOL")) {
            return prefix + tag.byteOffset() + "." + tag.bit() + ":" + upper(dtPart);
        }
        return prefix + tag.byteOffset() + ":" + dtPart;
    }

    /** Why nodeS7 syntax cannot name the tag, or {@code null} when it can ({@code _nodes7_name_error}). */
    public static String nodeS7NameError(Tag tag) {
        String dtUpper = upper(tag.datatype());
        Matcher m = Tag.STRING_RE.matcher(dtUpper);
        boolean isString = m.matches();
        if (!AREA_PREFIX.containsKey(tag.area())) {
            return "area " + tag.area();
        }
        if (tag.area() != Area.DB && tag.dbNumber() != 0) {
            return "DB number " + tag.dbNumber() + " outside a DB";
        }
        if (tag.isSymbolic()) {
            return "symbolic access";
        }
        if (tag.count() != 1) {
            return "array of " + tag.count();
        }
        if (dtUpper.equals("BOOL")) {
            return null;
        }
        if (tag.bit() != 0) {
            return "bit " + tag.bit() + " of a " + tag.datatype();
        }
        if (isString) {
            if (m.group(1).equals("FSTRING")) {
                return "FSTRING";
            }
            if (!new BigInteger(m.group(2)).toString().equals(m.group(2))) {
                return "string length written '" + m.group(2) + "'";
            }
            return null;
        }
        if (!TYPE_TO_NODES7.containsKey(dtUpper)) {
            return "type " + tag.datatype() + " has no nodeS7 typecode";
        }
        return null;
    }

    /** The nodeS7 text of a tag ({@code _render_nodes7}); fails for a tag nodeS7 cannot name. */
    public static String renderNodeS7(Tag tag) {
        String error = nodeS7NameError(tag);
        if (error != null) {
            throw new IllegalArgumentException("nodeS7 syntax cannot name this tag (" + error + "); use PLC4X syntax: "
                    + renderPlc4x(tag));
        }
        String dtUpper = upper(tag.datatype());
        Matcher m = Tag.STRING_RE.matcher(dtUpper);
        boolean isString = m.matches();
        String prefix = AREA_PREFIX.get(tag.area());
        String code = isString ? (m.group(1).equals("STRING") ? "S" : "WS") : TYPE_TO_NODES7.get(dtUpper);
        if (tag.area() == Area.DB) {
            if (dtUpper.equals("BOOL")) {
                return "DB" + tag.dbNumber() + ",X" + tag.byteOffset() + "." + tag.bit();
            }
            if (isString) {
                return "DB" + tag.dbNumber() + "," + code + tag.byteOffset() + "." + m.group(2);
            }
            return "DB" + tag.dbNumber() + "," + code + tag.byteOffset();
        }
        if (dtUpper.equals("BOOL")) {
            return prefix + tag.byteOffset() + "." + tag.bit();
        }
        if (isString) {
            return prefix + code + tag.byteOffset() + "." + m.group(2);
        }
        return prefix + code + tag.byteOffset();
    }

    // ----- values -----------------------------------------------------------------------------------------------

    /** {@code decode_tag} with latin-1 strings. */
    public static Object decodeTag(Tag tag, byte[] data) {
        return decodeTag(tag, data, StandardCharsets.ISO_8859_1);
    }

    /** The value in a tag's bytes ({@code decode_tag}). */
    public static Object decodeTag(Tag tag, byte[] data, Charset encoding) {
        String upper = upper(tag.datatype());
        Matcher m = Tag.STRING_RE.matcher(upper);
        if (m.matches()) {
            int length = Integer.parseInt(m.group(2));
            return switch (m.group(1)) {
                case "FSTRING" -> Util.getFstring(data, 0, length, true, encoding);
                case "STRING" -> Util.getString(data, 0, encoding);
                default -> Util.getWstring(data, 0);
            };
        }
        if (upper.equals("BOOL") && tag.count() > 1) {
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < tag.count(); i++) {
                out.add(Util.getBool(data, (tag.bit() + i) / 8, (tag.bit() + i) % 8));
            }
            return out;
        }
        if (tag.count() > 1) {
            int per = tag.size() / tag.count();
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < tag.count(); i++) {
                int from = Math.min(i * per, data.length);
                int to = Math.min((i + 1) * per, data.length);
                out.add(decodeScalar(upper, Arrays.copyOfRange(data, from, to), tag.bit()));
            }
            return out;
        }
        return decodeScalar(upper, data, tag.bit());
    }

    private static BigInteger unsigned64(long v) {
        return new BigInteger(Long.toUnsignedString(v));
    }

    static Object decodeScalar(String datatype, byte[] d, int bit) {
        return switch (datatype) {
            case "BOOL" -> Util.getBool(d, 0, bit);
            case "BYTE" -> Util.getByte(d, 0);
            case "SINT" -> Util.getSint(d, 0);
            case "USINT" -> Util.getUsint(d, 0);
            case "CHAR" -> Util.getChar(d, 0);
            case "INT" -> Util.getInt(d, 0);
            case "UINT" -> Util.getUint(d, 0);
            case "WORD" -> Util.getWord(d, 0);
            case "WCHAR" -> Util.getWchar(d, 0);
            case "DATE" -> Util.getDate(d, 0);
            case "S5TIME" -> Util.getS5time(d, 0);
            case "DINT" -> Util.getDint(d, 0);
            case "UDINT" -> Util.getUdint(d, 0);
            case "DWORD" -> Util.getDword(d, 0);
            case "REAL" -> Util.getReal(d, 0);
            case "TIME" -> Util.getTime(d, 0);
            case "TOD" -> Util.getTod(d, 0);
            case "LINT" -> Util.getLint(d, 0);
            case "ULINT" -> unsigned64(Util.getUlint(d, 0));
            case "LWORD" -> unsigned64(Util.getLword(d, 0));
            case "LREAL" -> Util.getLreal(d, 0);
            case "LTIME" -> Util.getLtime(d, 0);
            case "LTOD" -> Util.getLtod(d, 0);
            case "LDT" -> Util.getLdt(d, 0);
            case "DT" -> Util.getDt(d, 0);
            case "DTL" -> Util.getDtl(d, 0);
            default -> throw new IllegalArgumentException("Unsupported tag datatype: " + datatype);
        };
    }

    /** {@code encode_tag} with latin-1 strings. */
    public static void encodeTag(Tag tag, byte[] buf, Object value) {
        encodeTag(tag, buf, value, StandardCharsets.ISO_8859_1);
    }

    /** Writes {@code value} into the tag's bytes {@code buf} ({@code encode_tag}). */
    public static void encodeTag(Tag tag, byte[] buf, Object value, Charset encoding) {
        String upper = upper(tag.datatype());
        Matcher m = Tag.STRING_RE.matcher(upper);
        if (m.matches()) {
            int length = Integer.parseInt(m.group(2));
            String text = requireString(value);
            switch (m.group(1)) {
                case "FSTRING" -> Util.setFstring(buf, 0, text, length, encoding);
                case "STRING" -> Util.setString(buf, 0, text, length, encoding);
                default -> Util.setWstring(buf, 0, text, length);
            }
            return;
        }
        if (upper.equals("BOOL") && tag.count() > 1) {
            List<?> values = asList(value);
            if (values.size() != tag.count()) {
                throw new IllegalArgumentException("expected " + tag.count() + " BOOL values, got " + values.size());
            }
            for (int i = 0; i < values.size(); i++) {
                Util.setBool(buf, (tag.bit() + i) / 8, (tag.bit() + i) % 8, bool(values.get(i)));
            }
            return;
        }
        if (tag.count() > 1) {
            int per = tag.size() / tag.count();
            List<?> values = asList(value);
            for (int i = 0; i < values.size(); i++) {
                encodeScalar(upper, buf, i * per, values.get(i), tag.bit());
            }
            return;
        }
        encodeScalar(upper, buf, 0, value, tag.bit());
    }

    private static List<?> asList(Object value) {
        if (value instanceof List<?> list) {
            return list;
        }
        if (value instanceof Object[] array) {
            return Arrays.asList(array);
        }
        if (value instanceof boolean[] array) {
            List<Boolean> out = new ArrayList<>();
            for (boolean b : array) {
                out.add(b);
            }
            return out;
        }
        throw new IllegalArgumentException("an array tag needs a list of values, got " + value);
    }

    private static String requireString(Object value) {
        if (value instanceof String s) {
            return s;
        }
        throw new IllegalArgumentException("Value value:" + value + " is not from Type string");
    }

    private static boolean bool(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n && (n.doubleValue() == 0 || n.doubleValue() == 1)) {
            return n.doubleValue() == 1;
        }
        throw new IllegalArgumentException("Value value:" + value + " is not a boolean expression.");
    }

    private static long integer(Object value) {
        if (value instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (value instanceof BigInteger big) {
            return big.longValueExact();
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        throw new IllegalArgumentException("an integer value is needed, got " + value);
    }

    private static long unsigned64(Object value) {
        BigInteger big = value instanceof BigInteger b ? b : BigInteger.valueOf(integer(value));
        if (big.signum() < 0 || big.bitLength() > 64) {
            throw new IllegalArgumentException("argument out of range");
        }
        return big.longValue();
    }

    private static double real(Object value) {
        if (value instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof String s) {
            return Double.parseDouble(s.strip());
        }
        throw new IllegalArgumentException("a number is needed, got " + value);
    }

    private static <T> T typed(Object value, Class<T> type) {
        if (type.isInstance(value)) {
            return type.cast(value);
        }
        throw new IllegalArgumentException("a " + type.getSimpleName() + " is needed, got " + value);
    }

    static void encodeScalar(String datatype, byte[] buf, int offset, Object value, int bit) {
        switch (datatype) {
            case "BOOL" -> Util.setBool(buf, offset, bit, bool(value));
            case "BYTE", "USINT" -> Util.setByte(buf, offset, integer(value));
            case "SINT" -> Util.setSint(buf, offset, integer(value));
            case "CHAR" -> Util.setChar(buf, offset, requireString(value));
            case "INT" -> Util.setInt(buf, offset, integer(value));
            case "UINT", "WORD" -> Util.setWord(buf, offset, integer(value));
            case "WCHAR" -> Util.setWchar(buf, offset, requireString(value));
            case "DATE" -> Util.setDate(buf, offset, typed(value, LocalDate.class));
            case "S5TIME" -> {
                if (value instanceof String s) {
                    Util.setS5time(buf, offset, s);
                } else {
                    Util.setS5time(buf, offset, typed(value, Duration.class));
                }
            }
            case "DINT" -> Util.setDint(buf, offset, integer(value));
            case "UDINT", "DWORD" -> Util.setDword(buf, offset, integer(value));
            case "REAL" -> Util.setReal(buf, offset, real(value));
            case "TIME" -> Util.setTime(buf, offset, requireString(value));
            case "TOD" -> Util.setTod(buf, offset, typed(value, Duration.class));
            case "LINT" -> Util.setLint(buf, offset, integer(value));
            case "ULINT", "LWORD" -> Util.setLword(buf, offset, unsigned64(value));
            case "LREAL" -> Util.setLreal(buf, offset, real(value));
            case "LTIME" -> Util.setLtime(buf, offset, typed(value, Duration.class));
            case "LTOD" -> Util.setLtod(buf, offset, typed(value, Duration.class));
            case "LDT" -> Util.setLdt(buf, offset, typed(value, LocalDateTime.class));
            case "DT" -> Util.setDt(buf, offset, typed(value, LocalDateTime.class));
            case "DTL" -> Util.setDtl(buf, offset, typed(value, LocalDateTime.class));
            default -> throw new IllegalArgumentException("Unsupported tag datatype: " + datatype);
        }
    }

    // ----- tag lists --------------------------------------------------------------------------------------------

    private static String readSource(String source) {
        if (source.contains("\n")) {
            return source;
        }
        try {
            Path path = Path.of(source);
            if (Files.exists(path)) {
                return Files.readString(path);
            }
        } catch (IOException | RuntimeException e) {
            // not a readable path: the text itself
        }
        return source;
    }

    private static Tag makeTag(String name, int db, String offset, String datatype, int bit) {
        int[] parsed = parseOffset(offset.strip(), "");
        return new Tag(Area.DB, db, parsed[0], datatype, bit != 0 ? bit : parsed[1], 1, name, List.of(), 0,
                Tag.Dialect.PLAIN);
    }

    /** {@code load_csv}: columns {@code tag,db,offset,type[,bit]}; {@code source} is CSV text or a file path. */
    public static Map<String, Tag> loadCsv(String source) {
        List<List<String>> rows = Csv.parse(readSource(source));
        Map<String, Tag> tags = new LinkedHashMap<>();
        if (rows.isEmpty()) {
            return tags;
        }
        List<String> header = rows.get(0);
        for (List<String> row : rows.subList(1, rows.size())) {
            if (row.isEmpty() || row.size() == 1 && row.get(0).isEmpty()) {
                continue;
            }
            Map<String, String> r = new LinkedHashMap<>();
            for (int i = 0; i < header.size(); i++) {
                r.put(header.get(i), i < row.size() ? row.get(i) : null);
            }
            String name = r.get("tag").strip();
            String bitText = r.get("bit") == null ? "" : r.get("bit").strip();
            int bit = bitText.isEmpty() ? 0 : Integer.parseInt(bitText);
            tags.put(name, makeTag(name, Integer.parseInt(r.get("db").strip()), r.get("offset"), r.get("type"), bit));
        }
        return tags;
    }

    /** {@code load_json}: {@code {"name": {"db": 1, "offset": 0, "type": "INT", "bit": 0}}}. */
    public static Map<String, Tag> loadJson(String source) {
        Object parsed = Json.parse(readSource(source));
        Map<String, Tag> tags = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) parsed).entrySet()) {
            String name = (String) e.getKey();
            Map<?, ?> info = (Map<?, ?>) e.getValue();
            Object bit = info.containsKey("bit") ? info.get("bit") : 0;
            tags.put(name, makeTag(name, (int) Json.toLong(info.get("db")), String.valueOf(Json.plain(info.get("offset"))),
                    (String) info.get("type"), (int) Json.toLong(bit)));
        }
        return tags;
    }

    /** {@code from_browse}: tags from S7CommPlus browse results (name, db_number, byte_offset, data_type, ...). */
    public static Map<String, Tag> fromBrowse(List<Map<String, Object>> variables) {
        Map<String, Tag> tags = new LinkedHashMap<>();
        for (Map<String, Object> var : variables) {
            String name = String.valueOf(var.getOrDefault("name", ""));
            if (name.isEmpty()) {
                continue;
            }
            long lid = ((Number) var.getOrDefault("lid", 0)).longValue();
            tags.put(name, new Tag(Area.DB, ((Number) var.getOrDefault("db_number", 0)).intValue(),
                    ((Number) var.getOrDefault("byte_offset", 0)).intValue(),
                    String.valueOf(var.getOrDefault("data_type", "BYTE")),
                    0, ((Number) var.getOrDefault("count", 1)).intValue(), name,
                    lid != 0 ? List.of((int) lid) : List.of(), ((Number) var.getOrDefault("symbol_crc", 0)).longValue(),
                    Tag.Dialect.PLAIN));
        }
        return tags;
    }

    private static final Map<String, String> TIA_TYPES = Map.ofEntries(Map.entry("Bool", "BOOL"),
            Map.entry("Byte", "BYTE"), Map.entry("Char", "CHAR"), Map.entry("Int", "INT"), Map.entry("Word", "WORD"),
            Map.entry("DInt", "DINT"), Map.entry("DWord", "DWORD"), Map.entry("Real", "REAL"),
            Map.entry("LReal", "LREAL"), Map.entry("SInt", "SINT"), Map.entry("USInt", "USINT"),
            Map.entry("UInt", "UINT"), Map.entry("UDInt", "UDINT"), Map.entry("String", "STRING"),
            Map.entry("WString", "WSTRING"), Map.entry("Date", "DATE"), Map.entry("Time", "TIME"),
            Map.entry("Time_Of_Day", "TOD"), Map.entry("Date_And_Time", "DT"), Map.entry("DTL", "DTL"),
            Map.entry("LWord", "LWORD"), Map.entry("LInt", "LINT"), Map.entry("ULInt", "ULINT"),
            Map.entry("LTime", "LTIME"));

    private static String localName(Node n) {
        String tag = n.getNodeName();
        return tag.contains(":") ? tag.substring(tag.indexOf(':') + 1) : tag;
    }

    private static List<Element> elements(Document doc) {
        List<Element> out = new ArrayList<>();
        NodeList all = doc.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            out.add((Element) all.item(i));
        }
        return out;
    }

    /** {@code load_tia_xml}: the members of a TIA Portal DB export (Openness XML). */
    public static Map<String, Tag> loadTiaXml(String source) {
        Document doc;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setExpandEntityReferences(false);
            doc = f.newDocumentBuilder().parse(new InputSource(new StringReader(readSource(source))));
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid XML: " + e.getMessage(), e);
        }
        List<Element> all = elements(doc);
        int db = 0;
        for (Element e : all) {
            if (localName(e).endsWith("AttributeList")) {
                for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling()) {
                    if (c.getNodeType() == Node.ELEMENT_NODE && localName(c).endsWith("Number")) {
                        try {
                            db = Integer.parseInt(c.getTextContent().strip());
                        } catch (NumberFormatException ignored) {
                            // python-snap7 keeps the previous number
                        }
                        break;
                    }
                }
            }
        }
        Map<String, Tag> tags = new LinkedHashMap<>();
        for (Element e : all) {
            if (!localName(e).equals("Member")) {
                continue;
            }
            String name = e.getAttribute("Name");
            String datatype = e.getAttribute("Datatype");
            String offset = e.hasAttribute("Offset") ? e.getAttribute("Offset") : "0";
            if (name.isEmpty() || datatype.isEmpty()) {
                continue;
            }
            tags.put(name, makeTag(name, db, offset, TIA_TYPES.getOrDefault(datatype, upper(datatype)), 0));
        }
        return tags;
    }

    /** A small RFC 4180 reader, as python's {@code csv} module reads the excel dialect. */
    static final class Csv {
        private Csv() {
        }

        static List<List<String>> parse(String text) {
            List<List<String>> rows = new ArrayList<>();
            List<String> row = new ArrayList<>();
            StringBuilder field = new StringBuilder();
            boolean quoted = false;
            boolean any = false;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (quoted) {
                    if (c == '"') {
                        if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                            field.append('"');
                            i++;
                        } else {
                            quoted = false;
                        }
                    } else {
                        field.append(c);
                    }
                } else if (c == '"') {
                    quoted = true;
                    any = true;
                } else if (c == ',') {
                    row.add(field.toString());
                    field.setLength(0);
                    any = true;
                } else if (c == '\n' || c == '\r') {
                    if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                        i++;
                    }
                    row.add(field.toString());
                    field.setLength(0);
                    if (any || row.size() > 1 || !row.get(0).isEmpty()) {
                        rows.add(row);
                    }
                    row = new ArrayList<>();
                    any = false;
                } else {
                    field.append(c);
                    any = true;
                }
            }
            if (any || field.length() > 0) {
                row.add(field.toString());
                rows.add(row);
            }
            return rows;
        }
    }

    /** {@code value} as a {@code type}. */
    static <T> T typed(String what, Object value, Class<T> type) {
        if (!type.isInstance(value)) {
            throw new IllegalArgumentException(what + " is a " + value.getClass().getSimpleName() + ", not a "
                    + type.getSimpleName());
        }
        return type.cast(value);
    }
}
