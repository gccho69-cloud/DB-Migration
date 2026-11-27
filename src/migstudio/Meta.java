package migstudio;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** JDBC 표준 메타데이터 API로 소스 구조를 읽는다. 제품별 카탈로그 SQL에 의존하지 않는다. */
public final class Meta {
    private Meta() {}

    public record Col(String name, String typeName, int jdbc, int size, int scale, boolean nullable, String def, boolean autoinc) {}
    public record Idx(String name, boolean unique, List<String> cols) {}
    public record Fk(String name, List<String> cols, String refTable, List<String> refCols) {}
    public record Tbl(String name, List<Col> cols, List<String> pk, List<Idx> idx, List<Fk> fks) {}

    public static List<String> schemas(Dialect d, Connection c) throws SQLException {
        List<String> out = new ArrayList<>();
        DatabaseMetaData md = c.getMetaData();
        try (ResultSet rs = d.catalogAsSchema() ? md.getCatalogs() : md.getSchemas()) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private static String cat(Dialect d, String schema) { return d.catalogAsSchema() ? schema : null; }
    private static String sch(Dialect d, String schema) { return d.catalogAsSchema() ? null : schema; }

    public static List<String> tables(Dialect d, Connection c, String schema, String pattern) throws SQLException {
        List<String> out = new ArrayList<>();
        String pat = (pattern == null || pattern.isBlank()) ? "%" : pattern.trim();
        try (ResultSet rs = c.getMetaData().getTables(cat(d, schema), sch(d, schema), pat, new String[] {"TABLE"})) {
            while (rs.next()) {
                String n = rs.getString("TABLE_NAME");
                if (n.startsWith("BIN$")) continue;   // Oracle 휴지통 객체
                out.add(n);
            }
        }
        out.sort(String::compareTo);
        return out;
    }

    public static Tbl table(Dialect d, Connection c, String schema, String table) throws SQLException {
        DatabaseMetaData md = c.getMetaData();
        String cat = cat(d, schema), sch = sch(d, schema);
        List<Col> cols = new ArrayList<>();
        try (ResultSet rs = md.getColumns(cat, sch, table, "%")) {
            while (rs.next()) {
                // 일부 드라이버는 LONG 컬럼 때문에 열 순서대로 읽어야 한다
                String name = rs.getString(4);
                int jdbc = rs.getInt(5);
                String tn = rs.getString(6);
                int size = rs.getInt(7);
                int scale = rs.getInt(9);
                if (rs.wasNull()) scale = 0;
                boolean nullable = rs.getInt(11) != DatabaseMetaData.columnNoNulls;
                String def = null;
                boolean auto = false;
                try { def = rs.getString(13); } catch (SQLException ignore) { }
                try { auto = "YES".equalsIgnoreCase(rs.getString(23)); } catch (SQLException ignore) { }
                if (def != null) {
                    def = def.trim();
                    if (def.length() > 500) def = def.substring(0, 500);
                }
                cols.add(new Col(name, tn, jdbc, size, scale, nullable, def, auto));
            }
        }
        Map<Integer, String> pkm = new TreeMap<>();
        try (ResultSet rs = md.getPrimaryKeys(cat, sch, table)) {
            while (rs.next()) pkm.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME"));
        }
        List<String> pk = new ArrayList<>(pkm.values());

        Map<String, List<String>> ixCols = new LinkedHashMap<>();
        Map<String, Boolean> ixUniq = new LinkedHashMap<>();
        try (ResultSet rs = md.getIndexInfo(cat, sch, table, false, true)) {
            while (rs.next()) {
                String n = rs.getString("INDEX_NAME");
                String col = rs.getString("COLUMN_NAME");
                if (n == null || col == null) continue;
                if (n.matches(".*_INDEX_[0-9A-F]+$")) continue;   // H2가 FK용으로 자동 생성한 인덱스
                ixCols.computeIfAbsent(n, k -> new ArrayList<>()).add(col);
                ixUniq.put(n, !rs.getBoolean("NON_UNIQUE"));
            }
        } catch (SQLException ignore) {
            // 인덱스 정보를 못 읽어도 테이블 이관은 가능하다
        }
        List<String> colNames = cols.stream().map(Col::name).toList();
        List<Idx> idx = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : ixCols.entrySet()) {
            if (e.getValue().equals(pk)) continue;                 // PK를 받치는 인덱스
            if (!colNames.containsAll(e.getValue())) continue;     // 함수 기반 인덱스 등 식 컬럼
            idx.add(new Idx(e.getKey(), ixUniq.get(e.getKey()), e.getValue()));
        }

        Map<String, Map<Integer, String[]>> fkm = new LinkedHashMap<>();
        Map<String, String> fkRef = new LinkedHashMap<>();
        try (ResultSet rs = md.getImportedKeys(cat, sch, table)) {
            int n = 0;
            while (rs.next()) {
                String name = rs.getString("FK_NAME");
                if (name == null) name = "FK_" + table + "_" + (++n);
                fkm.computeIfAbsent(name, k -> new TreeMap<>()).put(rs.getInt("KEY_SEQ"),
                    new String[] {rs.getString("FKCOLUMN_NAME"), rs.getString("PKCOLUMN_NAME")});
                fkRef.put(name, rs.getString("PKTABLE_NAME"));
            }
        } catch (SQLException ignore) { }
        List<Fk> fks = new ArrayList<>();
        for (Map.Entry<String, Map<Integer, String[]>> e : fkm.entrySet()) {
            List<String> fc = new ArrayList<>(), rc = new ArrayList<>();
            for (String[] p : e.getValue().values()) { fc.add(p[0]); rc.add(p[1]); }
            fks.add(new Fk(e.getKey(), fc, fkRef.get(e.getKey()), rc));
        }
        return new Tbl(table, cols, pk, idx, fks);
    }
}
