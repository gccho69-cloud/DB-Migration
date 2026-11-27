package migstudio;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 값 읽기, 변환 규칙 적용, 타깃 타입에 맞춘 바인딩, COPY용 직렬화, 검증용 정규화. */
public final class Values {
    private Values() {}

    public static final List<String> TRANSFORMS = List.of("TRIM", "RTRIM", "TRIM_TO_NULL", "EMPTY_TO_NULL", "STRIP_NUL",
        "UPPER", "LOWER", "NUM8_TO_DATE", "NUM8_TO_DATE_NULL", "YN_TO_BOOL", "MASK", "HASH");

    private static final int ORA_TSTZ = -101, ORA_TSLTZ = -102, ORA_BFLOAT = 100, ORA_BDOUBLE = 101;
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");

    /**
     * 날짜와 일시는 java.time으로 주고받는다. java.sql.Date/Timestamp는 1582년 이전 날짜를 율리우스력으로 바꿔
     * 0001-01-01 같은 값이 며칠씩 어긋난다. 드라이버가 java.time을 지원하지 않으면 기존 방식으로 돌아간다.
     */
    private static final Map<Class<?>, Boolean> JAVA_TIME = new ConcurrentHashMap<>();

    public static Object read(ResultSet rs, int i, int t) throws SQLException {
        switch (t) {
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR,
                 Types.CLOB, Types.NCLOB, Types.SQLXML, Types.ROWID, -103, -104:
                return rs.getString(i);
            case Types.NUMERIC, Types.DECIMAL:
                return rs.getBigDecimal(i);
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT: {
                long v = rs.getLong(i);
                return rs.wasNull() ? null : (Object) v;
            }
            case Types.REAL, ORA_BFLOAT: {
                float v = rs.getFloat(i);
                return rs.wasNull() ? null : (Object) v;
            }
            case Types.FLOAT, Types.DOUBLE, ORA_BDOUBLE: {
                double v = rs.getDouble(i);
                return rs.wasNull() ? null : (Object) v;
            }
            case Types.BIT, Types.BOOLEAN: {
                boolean v = rs.getBoolean(i);
                return rs.wasNull() ? null : (Object) v;
            }
            case Types.DATE:
                if (JAVA_TIME.getOrDefault(rs.getClass(), true)) {
                    try {
                        return rs.getObject(i, LocalDate.class);
                    } catch (SQLException | RuntimeException | AbstractMethodError e) {
                        JAVA_TIME.put(rs.getClass(), false);
                    }
                }
                return rs.getDate(i);
            case Types.TIME, Types.TIME_WITH_TIMEZONE:
                return rs.getTime(i);
            case Types.TIMESTAMP:
                if (JAVA_TIME.getOrDefault(rs.getClass(), true)) {
                    try {
                        return rs.getObject(i, LocalDateTime.class);
                    } catch (SQLException | RuntimeException | AbstractMethodError e) {
                        JAVA_TIME.put(rs.getClass(), false);
                    }
                }
                return rs.getTimestamp(i);
            case Types.TIMESTAMP_WITH_TIMEZONE, ORA_TSTZ, ORA_TSLTZ:
                try {
                    return rs.getObject(i, OffsetDateTime.class);
                } catch (SQLException | RuntimeException | AbstractMethodError e) {
                    return rs.getTimestamp(i);
                }
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB:
                return rs.getBytes(i);
            default: {
                Object o = rs.getObject(i);
                if (o == null || o instanceof Number || o instanceof Boolean || o instanceof String) return o;
                return o.toString();
            }
        }
    }

    // ---------- 변환 규칙 ----------
    public static Object transform(String spec, Object v) {
        if (spec == null || spec.isBlank() || spec.equals("NONE")) return v;
        for (String t : spec.split("[,+]")) v = one(t.trim().toUpperCase(), v);
        return v;
    }

    private static Object one(String t, Object v) {
        if (t.isEmpty() || t.equals("NONE")) return v;
        if (v == null) return null;
        switch (t) {
            case "TRIM": return v instanceof String s ? s.strip() : v;
            case "RTRIM": return v instanceof String s ? s.stripTrailing() : v;
            case "TRIM_TO_NULL": {
                if (!(v instanceof String s)) return v;
                String x = s.strip();
                return x.isEmpty() ? null : x;
            }
            case "EMPTY_TO_NULL": return v instanceof String s && s.isEmpty() ? null : v;
            case "STRIP_NUL": return v instanceof String s && s.indexOf('\u0000') >= 0 ? s.replace("\u0000", "") : v;
            case "UPPER": return v instanceof String s ? s.toUpperCase() : v;
            case "LOWER": return v instanceof String s ? s.toLowerCase() : v;
            case "NUM8_TO_DATE": return num8(v, true);
            case "NUM8_TO_DATE_NULL": return num8(v, false);
            case "YN_TO_BOOL": return toBool(v);
            case "MASK": {
                String s = str(v);
                return s.length() <= 2 ? "**" : s.substring(0, 2) + "*".repeat(Math.min(s.length() - 2, 20));
            }
            case "HASH":
                return HexFormat.of().formatHex(digest("SHA-256", str(v).getBytes(StandardCharsets.UTF_8)));
            default:
                throw new IllegalArgumentException("알 수 없는 변환 규칙: " + t);
        }
    }

    private static Object num8(Object v, boolean strict) {
        String s = (v instanceof BigDecimal bd ? bd.toBigInteger().toString() : str(v)).trim();
        try {
            if (s.length() != 8) throw new IllegalArgumentException();
            return LocalDate.of(Integer.parseInt(s.substring(0, 4)), Integer.parseInt(s.substring(4, 6)), Integer.parseInt(s.substring(6, 8)));
        } catch (RuntimeException e) {
            if (strict) throw new IllegalArgumentException("날짜로 바꿀 수 없는 값: " + s);
            return null;
        }
    }

    // ---------- 바인딩 ----------
    public static void bind(PreparedStatement ps, int i, Object v, int t) throws SQLException {
        if (v == null) {
            switch (t) {
                case Types.OTHER, Types.SQLXML, Types.ARRAY, Types.STRUCT, Types.JAVA_OBJECT -> ps.setObject(i, null);
                case ORA_TSTZ, ORA_TSLTZ -> ps.setNull(i, Types.TIMESTAMP);
                case ORA_BFLOAT -> ps.setNull(i, Types.REAL);
                case ORA_BDOUBLE -> ps.setNull(i, Types.DOUBLE);
                default -> ps.setNull(i, t);
            }
            return;
        }
        switch (t) {
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB ->
                ps.setString(i, str(v));
            case Types.NUMERIC, Types.DECIMAL -> ps.setBigDecimal(i, dec(v));
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER -> ps.setInt(i, dec(v).intValueExact());
            case Types.BIGINT -> ps.setLong(i, dec(v).longValueExact());
            case Types.REAL, ORA_BFLOAT -> ps.setFloat(i, v instanceof Number n ? n.floatValue() : Float.parseFloat(str(v).trim()));
            case Types.FLOAT, Types.DOUBLE, ORA_BDOUBLE -> ps.setDouble(i, v instanceof Number n ? n.doubleValue() : Double.parseDouble(str(v).trim()));
            case Types.BIT, Types.BOOLEAN -> {
                Boolean b = toBool(v);
                if (b == null) ps.setNull(i, Types.BOOLEAN); else ps.setBoolean(i, b);
            }
            case Types.DATE -> {
                LocalDate d = ld(v);
                if (!setTime(ps, i, d)) ps.setDate(i, java.sql.Date.valueOf(d));
            }
            case Types.TIME, Types.TIME_WITH_TIMEZONE -> ps.setTime(i, v instanceof java.sql.Time tm ? tm : java.sql.Time.valueOf(str(v).trim()));
            case Types.TIMESTAMP -> {
                LocalDateTime d = ldt(v);
                if (!setTime(ps, i, d)) ps.setTimestamp(i, Timestamp.valueOf(d));
            }
            case Types.TIMESTAMP_WITH_TIMEZONE, ORA_TSTZ, ORA_TSLTZ -> {
                if (v instanceof OffsetDateTime o) ps.setObject(i, o);
                else {
                    LocalDateTime d = ldt(v);
                    if (!setTime(ps, i, d)) ps.setTimestamp(i, Timestamp.valueOf(d));
                }
            }
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> {
                if (v instanceof byte[] b) ps.setBytes(i, b); else ps.setBytes(i, str(v).getBytes(StandardCharsets.UTF_8));
            }
            default -> {
                if (v instanceof byte[] b && b.length == 16) {
                    ByteBuffer bb = ByteBuffer.wrap(b);
                    ps.setObject(i, new UUID(bb.getLong(), bb.getLong()));
                } else ps.setObject(i, v instanceof Number || v instanceof Boolean ? v : str(v), Types.OTHER);
            }
        }
    }

    private static boolean setTime(PreparedStatement ps, int i, Object javaTime) {
        if (!JAVA_TIME.getOrDefault(ps.getClass(), true)) return false;
        try {
            ps.setObject(i, javaTime);
            return true;
        } catch (SQLException | RuntimeException | AbstractMethodError e) {
            JAVA_TIME.put(ps.getClass(), false);
            return false;
        }
    }

    /** 검증과 COPY에서 값을 타깃 타입 기준으로 맞춘다. bind와 같은 변환을 거쳐야 결과가 같다. */
    public static Object coerce(Object v, int t) {
        if (v == null) return null;
        switch (t) {
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB:
                return str(v);
            case Types.NUMERIC, Types.DECIMAL:
                return dec(v);
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER:
                return BigDecimal.valueOf(dec(v).intValueExact());
            case Types.BIGINT:
                return BigDecimal.valueOf(dec(v).longValueExact());
            case Types.REAL, ORA_BFLOAT:
                return v instanceof Number n ? (Object) n.floatValue() : (Object) Float.parseFloat(str(v).trim());
            case Types.FLOAT, Types.DOUBLE, ORA_BDOUBLE:
                return v instanceof Number n ? (Object) n.doubleValue() : (Object) Double.parseDouble(str(v).trim());
            case Types.BIT, Types.BOOLEAN:
                return toBool(v);
            case Types.DATE:
                return ld(v);
            case Types.TIMESTAMP:
                return ldt(v);
            case Types.OTHER:
                if (v instanceof byte[] b && b.length == 16) {   // RAW(16) 등을 uuid 컬럼에 넣는 경우
                    ByteBuffer bb = ByteBuffer.wrap(b);
                    return new UUID(bb.getLong(), bb.getLong()).toString();
                }
                return v;
            default:
                return v;
        }
    }

    /** PostgreSQL COPY(CSV)용 필드 하나를 쓴다. NULL은 빈 필드, 문자열은 항상 따옴표로 감싸 빈 문자열과 구분한다. */
    public static void csv(StringBuilder sb, Object v, int t) {
        Object x = coerce(v, t);
        if (x == null) return;
        boolean binary = t == Types.BINARY || t == Types.VARBINARY || t == Types.LONGVARBINARY || t == Types.BLOB;
        if (binary) {
            byte[] b = x instanceof byte[] bb ? bb : str(x).getBytes(StandardCharsets.UTF_8);
            sb.append("\\x").append(HexFormat.of().formatHex(b));
        } else if (x instanceof byte[] b) {
            if (b.length == 16) {
                ByteBuffer bb = ByteBuffer.wrap(b);
                sb.append(new UUID(bb.getLong(), bb.getLong()));
            } else sb.append("\\x").append(HexFormat.of().formatHex(b));
        } else if (x instanceof Boolean b) sb.append(b ? 't' : 'f');
        else if (x instanceof BigDecimal bd) sb.append(bd.toPlainString());
        else if (x instanceof Number || x instanceof OffsetDateTime || x instanceof java.sql.Time) sb.append(x);
        else if (x instanceof LocalDate || x instanceof LocalDateTime || x instanceof java.util.Date) sb.append(str(x));
        else {
            String s = x.toString();
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"') sb.append('"');
                sb.append(c);
            }
            sb.append('"');
        }
    }

    // ---------- 값 변환 ----------
    private static String fmt(LocalDateTime d) {
        String s = TS_FMT.format(d);
        if (d.getNano() == 0) return s;
        String f = String.format("%09d", d.getNano()).replaceAll("0+$", "");
        return s + "." + f;
    }

    public static String str(Object v) {
        if (v instanceof String s) return s;
        if (v instanceof BigDecimal bd) return bd.toPlainString();
        if (v instanceof byte[] b) return HexFormat.of().formatHex(b);
        if (v instanceof LocalDateTime d) return fmt(d);
        if (v instanceof Timestamp t) return fmt(t.toLocalDateTime());
        return String.valueOf(v);
    }

    public static BigDecimal dec(Object v) {
        if (v instanceof BigDecimal bd) return bd;
        if (v instanceof Boolean b) return b ? BigDecimal.ONE : BigDecimal.ZERO;
        if (v instanceof Float f) return new BigDecimal(f.toString());
        if (v instanceof Double d) return BigDecimal.valueOf(d);
        if (v instanceof Number n) return new BigDecimal(n.toString());
        try {
            return new BigDecimal(str(v).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("숫자로 바꿀 수 없는 값: " + clip(str(v), 40));
        }
    }

    public static Boolean toBool(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return new BigDecimal(n.toString()).signum() != 0;
        String s = str(v).trim().toUpperCase();
        if (s.isEmpty()) return null;
        switch (s) {
            case "Y", "T", "1", "TRUE", "YES" -> { return true; }
            case "N", "F", "0", "FALSE", "NO" -> { return false; }
            default -> throw new IllegalArgumentException("참/거짓으로 바꿀 수 없는 값: " + clip(s, 20));
        }
    }

    public static LocalDateTime ldt(Object v) {
        if (v instanceof LocalDateTime d) return d;
        if (v instanceof LocalDate d) return d.atStartOfDay();
        if (v instanceof Timestamp t) return t.toLocalDateTime();
        if (v instanceof java.sql.Date d) return d.toLocalDate().atStartOfDay();
        if (v instanceof OffsetDateTime o) return o.atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        String s = str(v).trim();
        try {
            return s.length() <= 10 ? LocalDate.parse(s).atStartOfDay() : LocalDateTime.parse(s.replace(' ', 'T'));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("일시로 바꿀 수 없는 값: " + clip(s, 40));
        }
    }

    public static LocalDate ld(Object v) {
        if (v instanceof LocalDate d) return d;
        if (v instanceof LocalDateTime d) return d.toLocalDate();
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        if (v instanceof Timestamp t) return t.toLocalDateTime().toLocalDate();
        if (v instanceof OffsetDateTime o) return o.toLocalDate();
        String s = str(v).trim();
        try {
            return LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("날짜로 바꿀 수 없는 값: " + clip(s, 40));
        }
    }

    public static Timestamp ts(Object v) { return Timestamp.valueOf(ldt(v)); }

    public static java.sql.Date date(Object v) { return java.sql.Date.valueOf(ld(v)); }

    public static String clip(String s, int n) { return s == null ? null : (s.length() <= n ? s : s.substring(0, n) + "…"); }

    // ---------- 검증용 정규화 ----------
    /** 제품마다 다른 표현(후행 공백, 소수 자릿수, 빈 문자열과 NULL)을 같은 문자열로 맞춘다. */
    public static String norm(Object v) {
        if (v == null) return "\u0000";
        if (v instanceof String s) {
            String t = s.stripTrailing();
            return t.isEmpty() ? "\u0000" : t;
        }
        if (v instanceof BigDecimal bd) return bd.signum() == 0 ? "0" : bd.stripTrailingZeros().toPlainString();
        if (v instanceof Float || v instanceof Double) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return String.valueOf(d);
            BigDecimal bd = dec(v);
            return bd.signum() == 0 ? "0" : bd.stripTrailingZeros().toPlainString();
        }
        if (v instanceof Number n) return n.toString();
        if (v instanceof Boolean b) return b ? "1" : "0";
        if (v instanceof Timestamp t) v = t.toLocalDateTime();
        if (v instanceof java.sql.Date d) v = d.toLocalDate();
        if (v instanceof LocalDateTime l) return l.toLocalTime().toNanoOfDay() == 0 ? l.toLocalDate().toString() : fmt(l);
        if (v instanceof LocalDate d) return d.toString();
        if (v instanceof OffsetDateTime o) return o.toInstant().toString();
        if (v instanceof byte[] b) return "x" + HexFormat.of().formatHex(digest("MD5", b));
        return v.toString();
    }

    public static long rowHash(String[] norms) {
        StringBuilder sb = new StringBuilder(128);
        for (String v : norms) sb.append(v).append('\u0001');
        return ByteBuffer.wrap(digest("MD5", sb.toString().getBytes(StandardCharsets.UTF_8))).getLong();
    }

    /** 컬럼 단위 비교에 쓰는 가벼운 64비트 해시(FNV-1a). */
    public static long fnv(String key, String value) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < key.length(); i++) { h ^= key.charAt(i); h *= 0x100000001b3L; }
        h ^= 0x1f;
        h *= 0x100000001b3L;
        for (int i = 0; i < value.length(); i++) { h ^= value.charAt(i); h *= 0x100000001b3L; }
        return h;
    }

    private static byte[] digest(String alg, byte[] in) {
        try {
            return MessageDigest.getInstance(alg).digest(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
