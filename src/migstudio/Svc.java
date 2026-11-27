package migstudio;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 구조 수집, 타입 규칙, 프로파일링, DDL 생성. */
public final class Svc {
    private Svc() {}

    public interface Log {
        void log(String lvl, String msg);
        boolean cancelled();
    }

    /** 프로젝트와 양쪽 연결 정보를 묶은 값. */
    public static final class Proj {
        public final long id, srcConn, tgtConn;
        public final Map<String, Object> row;
        public final Dialect sd, td;
        public final String srcSchema, tgtSchema, nameCase;

        Proj(Map<String, Object> r) {
            row = r;
            id = l(r.get("id"));
            srcConn = l(r.get("src_conn"));
            tgtConn = l(r.get("tgt_conn"));
            sd = Dialect.ofConn(srcConn);
            td = Dialect.ofConn(tgtConn);
            srcSchema = (String) r.get("src_schema");
            tgtSchema = (String) r.get("tgt_schema");
            nameCase = (String) r.get("name_case");
        }

        public int i(String k, int dflt) {
            Object v = row.get(k);
            return v == null ? dflt : ((Number) v).intValue();
        }

        public String conv(String n) {
            return switch (nameCase == null ? "KEEP" : nameCase) {
                case "LOWER" -> n.toLowerCase();
                case "UPPER" -> n.toUpperCase();
                default -> n;
            };
        }

        public String srcQn(String t) { return sd.qn(srcSchema, t); }
        public String tgtQn(String t) { return td.qn(tgtSchema, t); }
    }

    public static long l(Object o) { return o == null ? 0 : ((Number) o).longValue(); }
    public static boolean b(Object o) { return Boolean.TRUE.equals(o); }
    public static String s(Object o) { return o == null ? "" : o.toString(); }

    public static Proj proj(long id) {
        Map<String, Object> r = Repo.one("SELECT * FROM m_project WHERE id=?", id);
        if (r == null) throw new IllegalArgumentException("프로젝트를 찾을 수 없습니다 (id=" + id + ")");
        return new Proj(r);
    }

    public static List<String> csv(Object o) {
        String v = s(o);
        return v.isEmpty() ? new ArrayList<>() : new ArrayList<>(Arrays.asList(v.split(",")));
    }

    private static final Set<String> INT_KINDS = Set.of("SMALLINT", "INT", "BIGINT");

    static boolean intLike(Dialect.Canon c) {
        return INT_KINDS.contains(c.kind()) || (c.kind().equals("NUMERIC") && c.a() > 0 && c.b() == 0);
    }

    // ================= 구조 수집 =================
    public static void deleteMappings(long projectId) {
        for (String t : List.of("m_cmap", "m_idx", "m_fk", "m_chk", "m_profile"))
            Repo.u("DELETE FROM " + t + " WHERE tmap_id IN (SELECT id FROM m_tmap WHERE project_id=?)", projectId);
        Repo.u("DELETE FROM m_tmap WHERE project_id=?", projectId);
    }

    public static void scan(long projectId, Log log) throws SQLException {
        Proj p = proj(projectId);
        List<Map<String, Object>> rules = Repo.q("SELECT * FROM m_rule WHERE project_id=? ORDER BY id", projectId);
        try (Connection c = Dialect.connect(p.srcConn)) {
            List<String> tables = Meta.tables(p.sd, c, p.srcSchema, s(p.row.get("table_filter")));
            log.log("INFO", "소스 스키마 " + p.srcSchema + "에서 테이블 " + tables.size() + "개를 찾았습니다.");
            deleteMappings(projectId);
            int n = 0, checks = 0;
            boolean checkWarned = false;
            for (String t : tables) {
                if (log.cancelled()) return;
                Meta.Tbl tb = Meta.table(p.sd, c, p.srcSchema, t);
                String keyCol = null;
                if (tb.pk().size() == 1) {
                    for (Meta.Col col : tb.cols())
                        if (col.name().equals(tb.pk().get(0)) && intLike(p.sd.toCanon(col.typeName(), col.jdbc(), col.size(), col.scale()))) keyCol = col.name();
                }
                long tid = Repo.ins("INSERT INTO m_tmap(project_id, src_table, tgt_table, selected, pk_cols, key_col) VALUES (?,?,?,?,?,?)",
                    projectId, t, p.conv(t), true, String.join(",", tb.pk()), keyCol);
                int ord = 0;
                for (Meta.Col col : tb.cols()) {
                    Dialect.Canon cn = p.sd.toCanon(col.typeName(), col.jdbc(), col.size(), col.scale());
                    String disp = Dialect.display(col.typeName(), col.jdbc(), col.size(), col.scale());
                    String[] tt = applyRule(rules, disp, col.name(), p.td.render(cn));
                    Repo.ins("INSERT INTO m_cmap(tmap_id, ord, src_col, src_type, src_jdbc, src_size, src_scale, nullable, def, autoinc, canon, tgt_col, tgt_type, transform, included) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        tid, ++ord, col.name(), disp, col.jdbc(), col.size(), col.scale(), col.nullable(), col.def(), col.autoinc(),
                        cn.encode(), p.conv(col.name()), tt[0], tt[1], true);
                }
                for (Meta.Idx ix : tb.idx())
                    Repo.ins("INSERT INTO m_idx(tmap_id, name, uniq, cols) VALUES (?,?,?,?)", tid, ix.name(), ix.unique(), String.join(",", ix.cols()));
                for (Meta.Fk fk : tb.fks())
                    Repo.ins("INSERT INTO m_fk(tmap_id, name, cols, ref_table, ref_cols) VALUES (?,?,?,?,?)",
                        tid, fk.name(), String.join(",", fk.cols()), fk.refTable(), String.join(",", fk.refCols()));
                try {
                    for (String[] ck : p.sd.checks(c, p.srcSchema, t)) {
                        if (NOT_NULL_CHECK.matcher(ck[1]).matches()) continue;   // NOT NULL은 컬럼 정의로 이미 옮긴다
                        Repo.ins("INSERT INTO m_chk(tmap_id, name, expr) VALUES (?,?,?)", tid, ck[0], Values.clip(ck[1], 3900));
                        checks++;
                    }
                } catch (SQLException e) {
                    if (!checkWarned) log.log("WARN", "체크 제약을 읽지 못했습니다. 카탈로그 조회 권한을 확인하십시오: " + e.getMessage());
                    checkWarned = true;
                }
                if (++n % 20 == 0) log.log("INFO", n + " / " + tables.size() + " 테이블 수집");
            }
            log.log("OK", "구조 수집 완료: 테이블 " + n + "개, 체크 제약 " + checks + "개");
        }
    }

    private static final Pattern NOT_NULL_CHECK = Pattern.compile("^[\\s(]*[\"`\\[]?[\\w$#]+[\"`\\]]?\\s+IS\\s+NOT\\s+NULL[\\s)]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern VENDOR_FUNC = Pattern.compile("\\b(SYSDATE|SYSTIMESTAMP|NVL2?|DECODE|REGEXP_LIKE|INSTR|LENGTHB|ROWNUM|GETDATE|ISNULL|IFNULL)\\b", Pattern.CASE_INSENSITIVE);

    /**
     * 체크 조건식 안의 컬럼 이름을 타깃 이름으로 바꾼다. 문자열 상수는 건드리지 않는다.
     * cols: 대문자 소스 컬럼명 → 타깃 인용 이름. used에는 식이 참조한 소스 컬럼(대문자)이 담긴다.
     */
    static String rewriteCheck(String expr, Map<String, String> cols, Set<String> used) {
        StringBuilder out = new StringBuilder();
        int i = 0, n = expr.length();
        while (i < n) {
            char ch = expr.charAt(i);
            if (ch == '\'') {
                int j = i + 1;
                while (j < n) {
                    if (expr.charAt(j) == '\'') { if (j + 1 < n && expr.charAt(j + 1) == '\'') j += 2; else break; }
                    else j++;
                }
                out.append(expr, i, Math.min(j + 1, n));
                i = j + 1;
            } else if (ch == '"' || ch == '`' || ch == '[') {
                char close = ch == '[' ? ']' : ch;
                int j = expr.indexOf(close, i + 1);
                if (j < 0) { out.append(expr.substring(i)); break; }
                String id = expr.substring(i + 1, j), t = cols.get(id.toUpperCase());
                if (t != null) { used.add(id.toUpperCase()); out.append(t); } else out.append(expr, i, j + 1);
                i = j + 1;
            } else if (Character.isLetter(ch) || ch == '_') {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(expr.charAt(j)) || "_$#".indexOf(expr.charAt(j)) >= 0)) j++;
                String id = expr.substring(i, j), t = cols.get(id.toUpperCase());
                boolean call = j < n && expr.charAt(j) == '(';
                if (t != null && !call) { used.add(id.toUpperCase()); out.append(t); } else out.append(id);
                i = j;
            } else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }

    private static boolean glob(String pat, String v) {
        if (pat == null || pat.isBlank()) return true;
        String rx = Pattern.quote(pat.trim().replace(" ", "")).replace("*", "\\E.*\\Q");
        return Pattern.compile(rx, Pattern.CASE_INSENSITIVE).matcher(v.replace(" ", "")).matches();
    }

    /** 반환: {타깃 타입, 변환 규칙}. 먼저 일치하는 규칙이 이긴다. */
    private static String[] applyRule(List<Map<String, Object>> rules, String srcType, String col, String dflt) {
        for (Map<String, Object> r : rules) {
            if (glob(s(r.get("type_pat")), srcType) && glob(s(r.get("col_pat")), col)) {
                String tt = s(r.get("tgt_type")), tr = s(r.get("transform"));
                return new String[] {tt.isBlank() ? dflt : tt, tr.isBlank() ? "NONE" : tr};
            }
        }
        return new String[] {dflt, "NONE"};
    }

    /** 규칙을 고친 뒤 전체 컬럼의 타깃 타입을 다시 계산한다. 수동으로 고친 타입은 덮어쓴다. */
    public static int reapplyRules(long projectId) {
        Proj p = proj(projectId);
        List<Map<String, Object>> rules = Repo.q("SELECT * FROM m_rule WHERE project_id=? ORDER BY id", projectId);
        int n = 0;
        for (Map<String, Object> c : Repo.q("SELECT c.* FROM m_cmap c JOIN m_tmap t ON t.id=c.tmap_id WHERE t.project_id=?", projectId)) {
            String[] tt = applyRule(rules, s(c.get("src_type")), s(c.get("src_col")), p.td.render(Dialect.Canon.decode(s(c.get("canon")))));
            if (!tt[0].equals(c.get("tgt_type")) || !tt[1].equals(c.get("transform"))) {
                Repo.u("UPDATE m_cmap SET tgt_type=?, transform=? WHERE id=?", tt[0], tt[1], c.get("id"));
                n++;
            }
        }
        return n;
    }

    // ================= 프로파일링 =================
    private static final Set<String> MINMAX = Set.of("CHAR", "VARCHAR", "SMALLINT", "INT", "BIGINT", "NUMERIC", "REAL", "DOUBLE", "DATE", "TIME", "TIMESTAMP", "TIMESTAMPTZ");
    private static final Set<String> STRINGS = Set.of("CHAR", "VARCHAR");

    public static void profile(long projectId, Log log) throws SQLException {
        Proj p = proj(projectId);
        List<Map<String, Object>> tables = Repo.q("SELECT * FROM m_tmap WHERE project_id=? AND selected=TRUE ORDER BY src_table", projectId);
        try (Connection c = Dialect.connect(p.srcConn)) {
            int done = 0;
            for (Map<String, Object> t : tables) {
                if (log.cancelled()) return;
                long tid = l(t.get("id"));
                try {
                    profileTable(p, c, t, log);
                } catch (SQLException e) {
                    log.log("ERROR", t.get("src_table") + " 프로파일링 실패: " + e.getMessage());
                }
                Repo.u("UPDATE m_tmap SET profiled=CURRENT_TIMESTAMP WHERE id=?", tid);
                done++;
                log.log("INFO", done + " / " + tables.size() + "  " + t.get("src_table"));
            }
            log.log("OK", "프로파일링 완료: 테이블 " + done + "개");
        }
    }

    private static void profileTable(Proj p, Connection c, Map<String, Object> t, Log log) throws SQLException {
        long tid = l(t.get("id"));
        Repo.u("DELETE FROM m_profile WHERE tmap_id=?", tid);
        List<Map<String, Object>> cols = Repo.q("SELECT * FROM m_cmap WHERE tmap_id=? AND included=TRUE ORDER BY ord", tid);
        String where = s(t.get("where_clause")).isBlank() ? "" : " WHERE " + t.get("where_clause");
        long total = -1;
        for (int from = 0; from < cols.size(); from += 25) {
            List<Map<String, Object>> grp = cols.subList(from, Math.min(from + 25, cols.size()));
            StringBuilder sql = new StringBuilder("SELECT COUNT(*)");
            List<String[]> slots = new ArrayList<>();   // {컬럼, 지표}
            for (Map<String, Object> col : grp) {
                String name = s(col.get("src_col")), qc = p.sd.q(name);
                String kind = Dialect.Canon.decode(s(col.get("canon"))).kind();
                boolean scalar = MINMAX.contains(kind) || kind.equals("BOOL");
                sql.append(scalar ? ", COUNT(" + qc + ")" : ", SUM(CASE WHEN " + qc + " IS NULL THEN 0 ELSE 1 END)");
                slots.add(new String[] {name, "nn"});
                if (scalar) { sql.append(", COUNT(DISTINCT ").append(qc).append(")"); slots.add(new String[] {name, "dist"}); }
                if (MINMAX.contains(kind)) {
                    sql.append(", MIN(").append(qc).append("), MAX(").append(qc).append(")");
                    slots.add(new String[] {name, "min"});
                    slots.add(new String[] {name, "max"});
                }
                if (STRINGS.contains(kind)) {
                    sql.append(", MAX(").append(p.sd.len(qc)).append(")");
                    slots.add(new String[] {name, "len"});
                    sql.append(", SUM(CASE WHEN ").append(qc).append(" IS NOT NULL AND (RTRIM(").append(qc).append(") IS NULL OR RTRIM(").append(qc).append(") = '') THEN 1 ELSE 0 END)");
                    slots.add(new String[] {name, "blank"});
                    if (kind.equals("VARCHAR")) {
                        sql.append(", SUM(CASE WHEN ").append(qc).append(" <> RTRIM(").append(qc).append(") THEN 1 ELSE 0 END)");
                        slots.add(new String[] {name, "trail"});
                    }
                    String np = p.sd.nulPos(qc);
                    if (np != null) {
                        sql.append(", SUM(CASE WHEN ").append(np).append(" > 0 THEN 1 ELSE 0 END)");
                        slots.add(new String[] {name, "nul"});
                    }
                }
            }
            sql.append(" FROM ").append(p.srcQn(s(t.get("src_table")))).append(where);
            Map<String, Map<String, Object>> res = new LinkedHashMap<>();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql.toString())) {
                rs.next();
                total = rs.getLong(1);
                for (int i = 0; i < slots.size(); i++) {
                    String[] sl = slots.get(i);
                    Object v = (sl[1].equals("min") || sl[1].equals("max")) ? rs.getObject(i + 2) : (Object) rs.getLong(i + 2);
                    res.computeIfAbsent(sl[0], k -> new LinkedHashMap<>()).put(sl[1], v);
                }
            }
            for (Map<String, Object> col : grp) {
                String name = s(col.get("src_col"));
                Map<String, Object> r = res.getOrDefault(name, Map.of());
                long nn = l(r.get("nn")), dist = l(r.get("dist")), blank = l(r.get("blank")), trail = l(r.get("trail")), nul = l(r.get("nul"));
                String min = r.get("min") == null ? null : Values.clip(String.valueOf(r.get("min")), 90);
                String max = r.get("max") == null ? null : Values.clip(String.valueOf(r.get("max")), 90);
                Dialect.Canon cn = Dialect.Canon.decode(s(col.get("canon")));
                List<String> warn = new ArrayList<>();
                if (total > 0 && nn == 0) warn.add("전체 NULL: 사용하지 않는 컬럼인지 확인");
                if (nul > 0) {
                    warn.add("NUL 문자 포함 " + nul + "건: PostgreSQL은 0x00을 저장할 수 없음, STRIP_NUL 자동 적용");
                    if (s(col.get("transform")).equals("NONE") || s(col.get("transform")).isBlank())
                        Repo.u("UPDATE m_cmap SET transform='STRIP_NUL' WHERE id=?", col.get("id"));
                }
                if (blank > 0) warn.add("공백만 있는 값 " + blank + "건: NULL로 볼지 결정 필요 (TRIM_TO_NULL)");
                if (trail > 0) warn.add("후행 공백 " + trail + "건: 비교·조인 결과가 달라질 수 있음 (RTRIM)");
                boolean plain = s(col.get("transform")).isBlank() || s(col.get("transform")).equals("NONE");
                if (plain && STRINGS.contains(cn.kind()) && dist > 0 && dist <= 2 && min != null && max != null
                    && Set.of("Y", "N").contains(min.trim().toUpperCase()) && Set.of("Y", "N").contains(max.trim().toUpperCase()))
                    warn.add("값이 Y/N뿐: boolean 전환 후보 (YN_TO_BOOL)");
                if (plain && intLike(cn) && min != null && max != null && min.matches("\\d{8}(\\.0+)?") && max.matches("\\d{8}(\\.0+)?")
                    && name.toUpperCase().matches(".*(YMD|DATE|DT|DAY|일자)$"))
                    warn.add("8자리 숫자 날짜로 보임: date 전환 후보 (NUM8_TO_DATE)");
                if (cn.kind().equals("NUMERIC") && cn.a() <= 0 && min != null)
                    warn.add("정밀도 미지정 숫자: 실제 범위 " + min + " ~ " + max + ", 타입을 좁힐 수 있음");
                Repo.ins("INSERT INTO m_profile(tmap_id, col, total, nulls, distincts, minv, maxv, maxlen, blanks, nulchars, trail_n, warn) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    tid, name, total, total - nn, r.containsKey("dist") ? dist : null, min, max,
                    r.containsKey("len") ? (int) l(r.get("len")) : null, blank, nul, trail, String.join(" | ", warn));
            }
        }
        if (total >= 0) Repo.u("UPDATE m_tmap SET src_rows=? WHERE id=?", total, tid);
    }

    // ================= DDL =================
    private static String convDefault(String def, String tgtType, List<String> warn, String col) {
        if (def == null || def.isBlank()) return null;
        String d = def.trim();
        while (d.startsWith("(") && d.endsWith(")")) d = d.substring(1, d.length() - 1).trim();
        String up = d.toUpperCase();
        String tt = tgtType.toLowerCase();
        if (up.equals("NULL")) return null;
        if (tt.startsWith("bool")) {
            if (up.matches("'?(1|Y|T|TRUE)'?")) return "TRUE";
            if (up.matches("'?(0|N|F|FALSE)'?")) return "FALSE";
        } else if (d.matches("-?\\d+(\\.\\d+)?")) {
            if (!tt.contains("date") && !tt.contains("time")) return d;
        } else if (d.matches("'[^']*'")) {
            if (!tt.contains("date") && !tt.contains("time")) return d;
        } else if (Set.of("SYSDATE", "SYSTIMESTAMP", "CURRENT_TIMESTAMP", "LOCALTIMESTAMP", "NOW()", "GETDATE()", "CURRENT TIMESTAMP", "CURRENT_TIMESTAMP()").contains(up)) {
            return "CURRENT_TIMESTAMP";
        } else if (up.equals("CURRENT_DATE") || up.equals("CURRENT DATE")) {
            return "CURRENT_DATE";
        }
        warn.add("기본값을 옮기지 않음: " + col + " DEFAULT " + Values.clip(d, 60));
        return null;
    }

    /** 테이블별 생성 DDL과 적재 후 실행할 DDL(PK, 인덱스, FK). */
    public static List<Map<String, Object>> ddl(long projectId) {
        Proj p = proj(projectId);
        List<Map<String, Object>> tables = Repo.q("SELECT * FROM m_tmap WHERE project_id=? AND selected=TRUE ORDER BY src_table", projectId);
        Map<String, String> tgtOf = new LinkedHashMap<>();
        for (Map<String, Object> t : tables) tgtOf.put(s(t.get("src_table")), s(t.get("tgt_table")));
        Map<String, Map<String, String>> colMapOf = new LinkedHashMap<>();
        Map<Long, List<Map<String, Object>>> colsOf = new LinkedHashMap<>();
        for (Map<String, Object> t : tables) {
            List<Map<String, Object>> cols = Repo.q("SELECT * FROM m_cmap WHERE tmap_id=? AND included=TRUE ORDER BY ord", t.get("id"));
            colsOf.put(l(t.get("id")), cols);
            Map<String, String> cm = new LinkedHashMap<>();
            for (Map<String, Object> c : cols) cm.put(s(c.get("src_col")), s(c.get("tgt_col")));
            colMapOf.put(s(t.get("src_table")), cm);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : tables) {
            long tid = l(t.get("id"));
            String src = s(t.get("src_table")), tgt = s(t.get("tgt_table")), qn = p.tgtQn(tgt);
            Map<String, String> cm = colMapOf.get(src);
            List<String> warn = new ArrayList<>(), post = new ArrayList<>(), lines = new ArrayList<>();
            List<String> pk = csv(t.get("pk_cols"));
            boolean pkOk = !pk.isEmpty() && cm.keySet().containsAll(pk);
            boolean hasAuto = false;
            for (Map<String, Object> c : colsOf.get(tid)) {
                String tr = s(c.get("transform")).toUpperCase();
                StringBuilder ln = new StringBuilder("  ").append(p.td.q(s(c.get("tgt_col")))).append(" ").append(c.get("tgt_type"));
                if (b(c.get("autoinc"))) {
                    hasAuto = true;
                    ln.append(" ").append(p.td.identityClause());
                } else if (tr.isEmpty() || tr.equals("NONE")) {
                    String d = convDefault((String) c.get("def"), s(c.get("tgt_type")), warn, s(c.get("src_col")));
                    if (d != null) ln.append(" DEFAULT ").append(d);
                } else if (c.get("def") != null) {
                    warn.add("변환 규칙이 있어 기본값을 옮기지 않음: " + c.get("src_col"));
                }
                if (!b(c.get("nullable")) && !tr.contains("TO_NULL") && !tr.contains("DATE_NULL")) ln.append(" NOT NULL");
                lines.add(ln.toString());
            }
            String pkCols = pkOk ? String.join(", ", pk.stream().map(x -> p.td.q(cm.get(x))).toList()) : null;
            String pkName = p.conv("pk_" + tgt);
            boolean inlinePk = pkOk && hasAuto && p.td.identityNeedsKey();
            if (inlinePk) lines.add("  CONSTRAINT " + p.td.q(pkName) + " PRIMARY KEY (" + pkCols + ")");
            String create = "CREATE TABLE " + qn + " (\n" + String.join(",\n", lines) + "\n)";
            if (pkOk && !inlinePk) post.add("ALTER TABLE " + qn + " ADD CONSTRAINT " + p.td.q(pkName) + " PRIMARY KEY (" + pkCols + ")");
            if (!pk.isEmpty() && !pkOk) warn.add("PK 컬럼 일부가 제외되어 PK를 만들지 않음");
            for (Map<String, Object> ix : Repo.q("SELECT * FROM m_idx WHERE tmap_id=? ORDER BY name", tid)) {
                List<String> ic = csv(ix.get("cols"));
                if (!cm.keySet().containsAll(ic)) { warn.add("제외된 컬럼을 쓰는 인덱스 생략: " + ix.get("name")); continue; }
                post.add("CREATE " + (b(ix.get("uniq")) ? "UNIQUE " : "") + "INDEX " + p.td.indexRef(p.tgtSchema, p.conv(s(ix.get("name"))))
                    + " ON " + qn + " (" + String.join(", ", ic.stream().map(x -> p.td.q(cm.get(x))).toList()) + ")");
            }
            List<String> chk = new ArrayList<>();
            List<Map<String, Object>> cks = Repo.q("SELECT * FROM m_chk WHERE tmap_id=? ORDER BY name", tid);
            if (!cks.isEmpty()) {
                Map<String, String> quoted = new LinkedHashMap<>();
                Set<String> changed = new java.util.HashSet<>();
                for (Map<String, Object> c : Repo.q("SELECT * FROM m_cmap WHERE tmap_id=?", tid)) {
                    String up = s(c.get("src_col")).toUpperCase(), tr = s(c.get("transform"));
                    quoted.put(up, p.td.q(s(c.get("tgt_col"))));
                    if (!b(c.get("included")) || !(tr.isBlank() || tr.equals("NONE"))) changed.add(up);
                }
                int seq = 0;
                for (Map<String, Object> ck : cks) {
                    seq++;
                    Set<String> used = new java.util.HashSet<>();
                    String expr = rewriteCheck(s(ck.get("expr")), quoted, used);
                    String name = s(ck.get("name"));
                    if (name.isBlank() || name.toUpperCase().matches("^(SYS_|CONSTRAINT_).*")) name = "ck_" + tgt + "_" + seq;
                    used.retainAll(changed);
                    if (!used.isEmpty()) { warn.add("제외했거나 변환 규칙이 걸린 컬럼(" + String.join(", ", used) + ")을 참조해 체크 제약 생략: " + Values.clip(s(ck.get("expr")), 80)); continue; }
                    if (!p.sd.id.equals(p.td.id) && VENDOR_FUNC.matcher(expr).find()) warn.add("제품 고유 함수가 든 체크 제약: 타깃에서 실패하면 식을 고쳐야 함 (" + p.conv(name) + ")");
                    chk.add("ALTER TABLE " + qn + " ADD CONSTRAINT " + p.td.q(p.conv(name)) + " CHECK (" + expr.trim().replaceAll("\\s*\\n\\s*", " ") + ")");
                }
            }
            List<String> fkPost = new ArrayList<>();
            for (Map<String, Object> fk : Repo.q("SELECT * FROM m_fk WHERE tmap_id=? ORDER BY name", tid)) {
                String ref = s(fk.get("ref_table"));
                List<String> fc = csv(fk.get("cols")), rc = csv(fk.get("ref_cols"));
                Map<String, String> rm = colMapOf.get(ref);
                if (rm == null || !cm.keySet().containsAll(fc) || !rm.keySet().containsAll(rc)) {
                    warn.add("참조 대상이 이관 범위 밖이라 FK 생략: " + fk.get("name"));
                    continue;
                }
                fkPost.add("ALTER TABLE " + qn + " ADD CONSTRAINT " + p.td.q(p.conv(s(fk.get("name")))) + " FOREIGN KEY ("
                    + String.join(", ", fc.stream().map(x -> p.td.q(cm.get(x))).toList()) + ") REFERENCES " + p.tgtQn(tgtOf.get(ref))
                    + " (" + String.join(", ", rc.stream().map(x -> p.td.q(rm.get(x))).toList()) + ")");
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tmap_id", tid);
            m.put("src_table", src);
            m.put("tgt_table", tgt);
            m.put("create", create);
            m.put("post", post);
            m.put("chk", chk);
            m.put("fk", fkPost);
            m.put("warn", warn);
            m.put("ddl_state", t.get("ddl_state"));
            out.add(m);
        }
        return out;
    }

    public static List<Map<String, Object>> execDdl(long projectId, boolean drop) throws SQLException {
        Proj p = proj(projectId);
        List<Map<String, Object>> out = new ArrayList<>();
        try (Connection c = Dialect.connect(p.tgtConn); Statement st = c.createStatement()) {
            c.setAutoCommit(true);
            String es = p.td.ensureSchema(p.tgtSchema);
            if (es != null && !s(p.tgtSchema).isEmpty()) try { st.execute(es); } catch (SQLException ignore) { }
            for (Map<String, Object> d : ddl(projectId)) {
                String state;
                if (drop) try { st.execute(p.td.dropTable(p.tgtQn(s(d.get("tgt_table"))))); } catch (SQLException ignore) { }
                try {
                    st.execute(s(d.get("create")));
                    state = "CREATED";
                } catch (SQLException e) {
                    state = "ERROR: " + Values.clip(e.getMessage(), 1500);
                    if (!drop) try (ResultSet rs = st.executeQuery("SELECT 1 FROM " + p.tgtQn(s(d.get("tgt_table"))) + " WHERE 1=0")) {
                        state = "EXISTS";   // 이미 있는 테이블은 그대로 둔다
                    } catch (SQLException ignore) { }
                }
                Repo.u("UPDATE m_tmap SET ddl_state=? WHERE id=?", state, d.get("tmap_id"));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("table", d.get("tgt_table"));
                m.put("state", state);
                out.add(m);
            }
        }
        return out;
    }
}
