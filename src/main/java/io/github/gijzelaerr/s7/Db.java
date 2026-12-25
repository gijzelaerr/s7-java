package io.github.gijzelaerr.s7;

import java.math.BigInteger;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rows of a data block described by a text specification, as python-snap7's {@code snap7.util.db}
 * ({@code DB}, {@code Row} and {@code parse_specification}).
 *
 * <p>A specification has one {@code OFFSET NAME TYPE} line per value, for example:
 *
 * <pre>
 * 0      ID         INT
 * 2.0    Running    BOOL
 * 4      Speed      REAL
 * 8      Label      STRING[16]
 * </pre>
 */
public final class Db implements Iterable<Map.Entry<String, Db.Row>> {

    private static final Logger LOG = Logger.getLogger(Db.class.getName());

    private static final Pattern SPEC_LINE = Pattern.compile("(?<index>\\d+(\\.\\d+)?)\\s+(?<name>.*?)\\s+(?<type>\\S+)$",
            Pattern.UNICODE_CHARACTER_CLASS | Pattern.DOTALL);

    /** One specification entry: its offset text and type, in the order the names first appear. */
    public record Entry(String index, String type) {
    }

    /** {@code parse_specification}: name to (offset text, type); a later line with the same name wins. */
    public static Map<String, Entry> parseSpecification(String specification) {
        Map<String, Entry> out = new LinkedHashMap<>();
        for (String line : specification.split("\n", -1)) {
            if (line.isEmpty() || line.stripLeading().startsWith("#")) {
                continue;
            }
            Matcher m = SPEC_LINE.matcher(line.strip());
            if (m.lookingAt() && m.end() == line.strip().length()) {
                out.put(m.group("name").strip(), new Entry(m.group("index"), m.group("type")));
            }
        }
        return out;
    }

    private final int dbNumber;
    private final int size;
    private final int rowSize;
    private final String idField;
    private final Area area;
    private final int dbOffset;
    private final int layoutOffset;
    private final int rowOffset;
    private byte[] data;
    private final String specification;
    private final Map<String, Row> index = new LinkedHashMap<>();

    /** {@code DB(db_number, bytearray_, specification, row_size, size)} in the DB area. */
    public Db(int dbNumber, byte[] data, String specification, int rowSize, int size) {
        this(dbNumber, data, specification, rowSize, size, null, 0, 0, 0, Area.DB);
    }

    /**
     * @param dbNumber the DB number
     * @param data the buffer the rows read and write (shared, not copied)
     * @param specification the row layout
     * @param rowSize the bytes of one row
     * @param size the number of rows
     * @param idField the field whose value keys each row, or {@code null} to key rows by number
     * @param dbOffset where the first row starts in the DB
     * @param layoutOffset where the row's data starts in the specification
     * @param rowOffset bytes between rows, and the start of the writable part of a row
     * @param area the memory area (DB, or another area with DB number 0)
     */
    public Db(int dbNumber, byte[] data, String specification, int rowSize, int size, String idField, int dbOffset,
            int layoutOffset, int rowOffset, Area area) {
        this.dbNumber = dbNumber;
        this.size = size;
        this.rowSize = rowSize;
        this.idField = idField;
        this.area = area;
        this.dbOffset = dbOffset;
        this.layoutOffset = layoutOffset;
        this.rowOffset = rowOffset;
        this.data = data;
        this.specification = specification;
        makeRows();
    }

    private void makeRows() {
        for (int i = 0; i < size; i++) {
            int offset = i * (rowSize + rowOffset) + dbOffset;
            Row row = new Row(this, specification, rowSize, offset, layoutOffset, rowOffset, area);
            Object key = idField != null ? row.get(idField) : (Object) i;
            if (truthy(key) && index.containsKey(String.valueOf(key))) {
                LOG.severe(key + " not unique!");
            }
            index.put(String.valueOf(key), row);
        }
    }

    private static boolean truthy(Object key) {
        if (key == null || Boolean.FALSE.equals(key) || "".equals(key)) {
            return false;
        }
        return !(key instanceof Number n) || n.doubleValue() != 0;
    }

    public int getDbNumber() {
        return dbNumber;
    }

    /** The row with this key, or {@code null}. */
    public Row get(String key) {
        return index.get(key);
    }

    public boolean contains(String key) {
        return index.containsKey(key);
    }

    public int size() {
        return index.size();
    }

    public Iterable<String> keys() {
        return index.keySet();
    }

    @Override
    public Iterator<Map.Entry<String, Row>> iterator() {
        return index.entrySet().iterator();
    }

    /** Every row's values, by row key. */
    public Map<String, Map<String, Object>> export() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Row> e : index.entrySet()) {
            out.put(e.getKey(), e.getValue().export());
        }
        return out;
    }

    public void setData(byte[] data) {
        this.data = data;
    }

    public byte[] getData() {
        return data;
    }

    /** Reads all rows from the PLC into the buffer and rebuilds the index. */
    public void read(Client client) {
        if (rowSize < 0) {
            throw new IllegalArgumentException("row_size must be greater equal zero.");
        }
        int total = size * (rowSize + rowOffset);
        byte[] read = area == Area.DB ? client.dbRead(dbNumber, dbOffset, total)
                : client.readArea(area, 0, dbOffset, total);
        System.arraycopy(read, 0, data, dbOffset, read.length);
        index.clear();
        makeRows();
    }

    /** Writes all rows (or, with a row offset, each row's writable part). */
    public void write(Client client) {
        if (rowSize < 0) {
            throw new IllegalArgumentException("row_size must be greater equal zero.");
        }
        if (rowOffset != 0) {
            for (Row row : index.values()) {
                row.write(client);
            }
            return;
        }
        int total = size * (rowSize + rowOffset);
        byte[] slice = java.util.Arrays.copyOfRange(data, dbOffset, Math.min(data.length, dbOffset + total));
        if (area == Area.DB) {
            client.dbWrite(dbNumber, dbOffset, slice);
        } else {
            client.writeArea(area, 0, dbOffset, slice);
        }
    }

    /** {@code _byte_offset}: the whole bytes of an offset such as {@code "4"} or {@code "2.3"}. */
    static int byteOffset(String byteIndex) {
        String whole = byteIndex.strip().split("\\.", 2)[0];
        try {
            return Integer.parseInt(whole.strip());
        } catch (NumberFormatException e) {
            return (int) Double.parseDouble(byteIndex.strip());
        }
    }

    /** One row of a {@link Db}, or a standalone view of a buffer. */
    public static final class Row {
        private final Db db;
        private final byte[] buffer;
        private final int dbOffset;
        private final int layoutOffset;
        private final int rowSize;
        private final int rowOffset;
        private final Area area;
        private final Map<String, Entry> spec;

        Row(Db db, String specification, int rowSize, int dbOffset, int layoutOffset, int rowOffset, Area area) {
            this.db = db;
            this.buffer = null;
            this.spec = parseSpecification(specification);
            this.rowSize = rowSize;
            this.dbOffset = dbOffset;
            this.layoutOffset = layoutOffset;
            this.rowOffset = rowOffset;
            this.area = area;
        }

        /** A row over a plain buffer ({@code Row(bytearray_, specification, ...)}). */
        public Row(byte[] buffer, String specification, int rowSize, int dbOffset, int layoutOffset) {
            this.db = null;
            this.buffer = buffer;
            this.spec = parseSpecification(specification);
            this.rowSize = rowSize;
            this.dbOffset = dbOffset;
            this.layoutOffset = layoutOffset;
            this.rowOffset = 0;
            this.area = Area.DB;
        }

        public Row(byte[] buffer, String specification) {
            this(buffer, specification, 0, 0, 0);
        }

        public byte[] getData() {
            return db != null ? db.getData() : buffer;
        }

        /** The value of field {@code key}. */
        public Object get(String key) {
            Entry e = spec.get(key);
            if (e == null) {
                throw new IllegalArgumentException("no field '" + key + "'");
            }
            return getValue(e.index(), e.type());
        }

        /**
         * The value of field {@code key} as a {@code type}: {@code int speed = row.get("speed", Integer.class)}.
         *
         * @throws IllegalArgumentException when the field's value is of another Java type
         */
        public <T> T get(String key, Class<T> type) {
            return Tags.typed("field '" + key + "'", get(key), type);
        }

        /** Sets field {@code key}. */
        public void set(String key, Object value) {
            Entry e = spec.get(key);
            if (e == null) {
                throw new IllegalArgumentException("no field '" + key + "'");
            }
            setValue(e.index(), e.type(), value);
        }

        public Map<String, Object> export() {
            Map<String, Object> out = new LinkedHashMap<>();
            for (String key : spec.keySet()) {
                out.put(key, get(key));
            }
            return out;
        }

        public boolean unchanged(byte[] other) {
            return java.util.Arrays.equals(getData(), other);
        }

        public int getOffset(String byteIndex) {
            return byteOffset(byteIndex) - layoutOffset + dbOffset;
        }

        private static int maxSize(String type) {
            Matcher m = Pattern.compile("\\d+", Pattern.UNICODE_CHARACTER_CLASS).matcher(type);
            if (!m.find()) {
                throw new IllegalArgumentException("Max size could not be determinate. re.search() returned None");
            }
            return Integer.parseInt(m.group());
        }

        private static String[] bit(String byteIndex) {
            String[] parts = byteIndex.split("\\.", -1);
            if (parts.length != 2) {
                throw new IllegalArgumentException("a BOOL offset needs BYTE.BIT, got '" + byteIndex + "'");
            }
            return parts;
        }

        /** The value at {@code byteIndex} of {@code type} ({@code get_value}). */
        public Object getValue(String byteIndex, String type) {
            byte[] b = getData();
            String t = type.toUpperCase(Locale.ROOT);
            if (t.equals("BOOL")) {
                String[] p = bit(byteIndex);
                return Util.getBool(b, getOffset(p[0]), Integer.parseInt(p[1].strip()));
            }
            int i = getOffset(byteIndex);
            if (t.startsWith("FSTRING")) {
                return Util.getFstring(b, i, maxSize(t));
            } else if (t.startsWith("STRING")) {
                maxSize(t);
                return Util.getString(b, i);
            } else if (t.startsWith("WSTRING")) {
                maxSize(t);
                return Util.getWstring(b, i);
            }
            return switch (t) {
                case "REAL" -> Util.getReal(b, i);
                case "DWORD" -> Util.getDword(b, i);
                case "UDINT" -> Util.getUdint(b, i);
                case "DINT" -> Util.getDint(b, i);
                case "UINT" -> Util.getUint(b, i);
                case "INT" -> Util.getInt(b, i);
                case "WORD" -> Util.getWord(b, i);
                case "BYTE" -> Util.getByte(b, i);
                case "S5TIME" -> Util.getS5time(b, i);
                case "DATE_AND_TIME", "DT" -> Util.getDt(b, i);
                case "USINT" -> Util.getUsint(b, i);
                case "SINT" -> Util.getSint(b, i);
                case "TIME" -> Util.getTime(b, i);
                case "DATE" -> Util.getDate(b, i);
                case "TIME_OF_DAY", "TOD" -> Util.getTod(b, i);
                case "LREAL" -> Util.getLreal(b, i);
                case "CHAR" -> Util.getChar(b, i);
                case "WCHAR" -> Util.getWchar(b, i);
                case "DTL" -> Util.getDtl(b, i);
                case "LINT" -> Util.getLint(b, i);
                case "ULINT" -> new BigInteger(Long.toUnsignedString(Util.getUlint(b, i)));
                case "LWORD" -> new BigInteger(Long.toUnsignedString(Util.getLword(b, i)));
                case "LTIME" -> Util.getLtime(b, i);
                case "LTOD" -> Util.getLtod(b, i);
                case "LDT" -> Util.getLdt(b, i);
                default -> throw new IllegalArgumentException("unknown type " + type);
            };
        }

        private static boolean isInt(Object v) {
            return v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte
                    || v instanceof BigInteger || v instanceof Boolean;
        }

        private static long longOf(Object v) {
            if (v instanceof Boolean bool) {
                return bool ? 1 : 0;
            }
            if (v instanceof BigInteger big) {
                return big.bitLength() <= 64 && big.signum() >= 0 ? big.longValue() : big.longValueExact();
            }
            return ((Number) v).longValue();
        }

        /** Sets the value at {@code byteIndex} of {@code type} ({@code set_value}). */
        public void setValue(String byteIndex, String type, Object value) {
            byte[] b = getData();
            String t = type.toUpperCase(Locale.ROOT);
            if (t.equals("BOOL") && value instanceof Boolean bool) {
                String[] p = bit(byteIndex);
                Util.setBool(b, getOffset(p[0]), Integer.parseInt(p[1].strip()), bool);
                return;
            }
            int i = getOffset(byteIndex);
            if (value instanceof String s) {
                if (t.startsWith("FSTRING")) {
                    Util.setFstring(b, i, s, maxSize(t));
                    return;
                }
                if (t.startsWith("STRING")) {
                    Util.setString(b, i, s, maxSize(t));
                    return;
                }
                if (t.startsWith("WSTRING")) {
                    Util.setWstring(b, i, s, maxSize(t));
                    return;
                }
            }
            if (t.equals("REAL") && (value instanceof Number || value instanceof Boolean || value instanceof String)) {
                double d = value instanceof Boolean bool ? (bool ? 1 : 0)
                        : value instanceof String s ? Double.parseDouble(s.strip()) : ((Number) value).doubleValue();
                Util.setReal(b, i, d);
                return;
            }
            if (t.equals("LREAL") && (value instanceof Double || value instanceof Float)) {
                Util.setLreal(b, i, ((Number) value).doubleValue());
                return;
            }
            if (t.equals("CHAR") && value instanceof String s) {
                Util.setChar(b, i, s);
                return;
            }
            if (t.equals("WCHAR") && value instanceof String s) {
                Util.setWchar(b, i, s);
                return;
            }
            if (isInt(value)) {
                switch (t) {
                    case "DWORD", "UDINT" -> {
                        Util.setDword(b, i, longOf(value));
                        return;
                    }
                    case "DINT" -> {
                        Util.setDint(b, i, longOf(value));
                        return;
                    }
                    case "UINT", "WORD" -> {
                        Util.setWord(b, i, longOf(value));
                        return;
                    }
                    case "INT" -> {
                        Util.setInt(b, i, longOf(value));
                        return;
                    }
                    case "BYTE", "USINT" -> {
                        Util.setByte(b, i, longOf(value));
                        return;
                    }
                    case "SINT" -> {
                        Util.setSint(b, i, longOf(value));
                        return;
                    }
                    case "LINT" -> {
                        Util.setLint(b, i, longOf(value));
                        return;
                    }
                    case "ULINT", "LWORD" -> {
                        BigInteger big = value instanceof BigInteger x ? x : BigInteger.valueOf(longOf(value));
                        if (big.signum() < 0 || big.bitLength() > 64) {
                            throw new IllegalArgumentException("argument out of range");
                        }
                        Util.setLword(b, i, big.longValue());
                        return;
                    }
                    default -> {
                        // try the other types
                    }
                }
            }
            if (t.equals("TIME") && value instanceof String s) {
                Util.setTime(b, i, s);
            } else if (t.equals("S5TIME") && value instanceof String s) {
                Util.setS5time(b, i, s);
            } else if (t.equals("S5TIME") && value instanceof Duration d) {
                Util.setS5time(b, i, d);
            } else if (t.equals("DATE") && value instanceof LocalDate d) {
                Util.setDate(b, i, d);
            } else if ((t.equals("TIME_OF_DAY") || t.equals("TOD")) && value instanceof Duration d) {
                Util.setTod(b, i, d);
            } else if (t.equals("DTL") && value instanceof LocalDateTime d) {
                Util.setDtl(b, i, d);
            } else if (t.equals("LTIME") && value instanceof Duration d) {
                Util.setLtime(b, i, d);
            } else if (t.equals("LTOD") && value instanceof Duration d) {
                Util.setLtod(b, i, d);
            } else if (t.equals("LDT") && value instanceof LocalDateTime d) {
                Util.setLdt(b, i, d);
            } else if ((t.equals("DATE_AND_TIME") || t.equals("DT")) && value instanceof LocalDateTime d) {
                Util.setDt(b, i, d);
            } else {
                throw new IllegalArgumentException("cannot set a " + type + " to " + value);
            }
        }

        /** Writes this row (its writable part, from the row offset) to the PLC. */
        public void write(Client client) {
            if (db == null) {
                throw new IllegalStateException("this row is not part of a DB");
            }
            if (rowSize < 0) {
                throw new IllegalArgumentException("row_size must be greater equal zero.");
            }
            byte[] b = getData();
            int from = dbOffset + rowOffset;
            int to = Math.min(b.length, dbOffset + rowSize);
            byte[] slice = java.util.Arrays.copyOfRange(b, Math.min(from, to), to);
            if (area == Area.DB) {
                client.dbWrite(db.getDbNumber(), from, slice);
            } else {
                client.writeArea(area, 0, from, slice);
            }
        }

        /** Reads this row from the PLC into the buffer. */
        public void read(Client client) {
            if (db == null) {
                throw new IllegalStateException("this row is not part of a DB");
            }
            if (rowSize < 0) {
                throw new IllegalArgumentException("row_size must be greater equal zero.");
            }
            byte[] read = area == Area.DB ? client.dbRead(db.getDbNumber(), dbOffset, rowSize)
                    : client.readArea(area, 0, dbOffset, rowSize);
            System.arraycopy(read, 0, getData(), dbOffset, read.length);
        }

        /** The field names, in specification order. */
        public List<String> fields() {
            return List.copyOf(spec.keySet());
        }
    }
}
