package migstudio;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** 프로그램 자체의 제어 정보(연결, 매핑, 실행 이력)를 보관하는 내장 저장소. */
public final class Repo {
    private Repo() {}

    private static String url;
    private static Path dataDir;
    private static byte[] key;
    private static final ArrayBlockingQueue<Connection> POOL = new ArrayBlockingQueue<>(12);

    public static Path dataDir() { return dataDir; }

    public static void init(Path dir) throws Exception {
        dataDir = dir.toAbsolutePath();
        Files.createDirectories(dataDir);
        Class.forName("org.h2.Driver");
        url = "jdbc:h2:file:" + dataDir.resolve("repo").toString().replace('\\', '/') + ";DB_CLOSE_DELAY=-1";
        Path kf = dataDir.resolve("secret.key");
        if (Files.exists(kf)) key = Base64.getDecoder().decode(Files.readString(kf).trim());
        else {
            key = new byte[32];
            new SecureRandom().nextBytes(key);
            Files.writeString(kf, Base64.getEncoder().encodeToString(key));
        }
        try (Connection c = DriverManager.getConnection(url, "sa", ""); Statement st = c.createStatement()) {
            for (String ddl : SCHEMA.split(";")) if (!ddl.isBlank()) st.execute(ddl);
        }
        // 비정상 종료로 남은 실행 상태 정리
        u("UPDATE m_run SET status='INTERRUPTED', ended=CURRENT_TIMESTAMP WHERE status IN ('RUNNING','PLANNING')");
        u("UPDATE m_chunk SET status='READY' WHERE status='RUNNING'");
    }

    private static Connection borrow() throws SQLException {
        Connection c = POOL.poll();
        if (c == null || c.isClosed()) c = DriverManager.getConnection(url, "sa", "");
        return c;
    }

    private static void giveBack(Connection c) {
        if (c != null && !POOL.offer(c)) try { c.close(); } catch (SQLException ignore) { }
    }

    private static void bind(PreparedStatement ps, Object... p) throws SQLException {
        for (int i = 0; i < p.length; i++) ps.setObject(i + 1, p[i]);
    }

    public static List<Map<String, Object>> q(String sql, Object... p) {
        Connection c = null;
        try {
            c = borrow();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bind(ps, p);
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int n = md.getColumnCount();
                    List<Map<String, Object>> out = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= n; i++) {
                            Object v;
                            int t = md.getColumnType(i);
                            if (t == Types.CLOB) v = rs.getString(i);
                            else if (t == Types.TIMESTAMP || t == Types.TIMESTAMP_WITH_TIMEZONE) {
                                java.sql.Timestamp ts = rs.getTimestamp(i);
                                v = ts == null ? null : ts.toString().substring(0, 19);
                            } else v = rs.getObject(i);
                            row.put(md.getColumnLabel(i).toLowerCase(), v);
                        }
                        out.add(row);
                    }
                    return out;
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("저장소 조회 오류: " + e.getMessage(), e);
        } finally {
            giveBack(c);
        }
    }

    public static Map<String, Object> one(String sql, Object... p) {
        List<Map<String, Object>> l = q(sql, p);
        return l.isEmpty() ? null : l.get(0);
    }

    public static long num(String sql, Object... p) {
        Map<String, Object> m = one(sql, p);
        if (m == null) return 0;
        Object v = m.values().iterator().next();
        return v == null ? 0 : ((Number) v).longValue();
    }

    public static int u(String sql, Object... p) {
        Connection c = null;
        try {
            c = borrow();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bind(ps, p);
                return ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new RuntimeException("저장소 갱신 오류: " + e.getMessage(), e);
        } finally {
            giveBack(c);
        }
    }

    public static long ins(String sql, Object... p) {
        Connection c = null;
        try {
            c = borrow();
            try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                bind(ps, p);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    return rs.next() ? rs.getLong(1) : 0;
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("저장소 등록 오류: " + e.getMessage(), e);
        } finally {
            giveBack(c);
        }
    }

    public static String enc(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(ct, 0, all, iv.length, ct.length);
            return Base64.getEncoder().encodeToString(all);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static String dec(String enc) {
        if (enc == null || enc.isEmpty()) return "";
        try {
            byte[] all = Base64.getDecoder().decode(enc);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, all, 0, 12));
            return new String(c.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException("저장된 비밀번호를 복호화할 수 없습니다. data/secret.key 파일이 바뀌었는지 확인하십시오.");
        }
    }

    private static final String ID = "id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY";

    private static final String SCHEMA = """
        CREATE TABLE IF NOT EXISTS m_conn(%1$s, name VARCHAR(100), dialect VARCHAR(20), url VARCHAR(1000),
          uname VARCHAR(200), pwd VARCHAR(1000), created TIMESTAMP DEFAULT CURRENT_TIMESTAMP);
        CREATE TABLE IF NOT EXISTS m_project(%1$s, name VARCHAR(100), src_conn BIGINT, tgt_conn BIGINT,
          src_schema VARCHAR(200), tgt_schema VARCHAR(200), table_filter VARCHAR(200), name_case VARCHAR(10),
          chunk_rows INT, par_n INT, batch_rows INT, fetch_rows INT, reject_limit INT,
          created TIMESTAMP DEFAULT CURRENT_TIMESTAMP);
        CREATE TABLE IF NOT EXISTS m_tmap(%1$s, project_id BIGINT, src_table VARCHAR(200), tgt_table VARCHAR(200),
          selected BOOLEAN, pk_cols VARCHAR(1000), key_col VARCHAR(200), incr_col VARCHAR(200), incr_last VARCHAR(100),
          where_clause VARCHAR(2000), src_rows BIGINT, loaded_rows BIGINT, ddl_state VARCHAR(2000), profiled TIMESTAMP,
          incr_pending VARCHAR(100));
        CREATE INDEX IF NOT EXISTS ix_tmap_p ON m_tmap(project_id);
        CREATE TABLE IF NOT EXISTS m_cmap(%1$s, tmap_id BIGINT, ord INT, src_col VARCHAR(200), src_type VARCHAR(100),
          src_jdbc INT, src_size INT, src_scale INT, nullable BOOLEAN, def VARCHAR(500), autoinc BOOLEAN,
          canon VARCHAR(60), tgt_col VARCHAR(200), tgt_type VARCHAR(100), transform VARCHAR(200), included BOOLEAN,
          note VARCHAR(500));
        CREATE INDEX IF NOT EXISTS ix_cmap_t ON m_cmap(tmap_id);
        CREATE TABLE IF NOT EXISTS m_idx(%1$s, tmap_id BIGINT, name VARCHAR(200), uniq BOOLEAN, cols VARCHAR(2000));
        CREATE INDEX IF NOT EXISTS ix_idx_t ON m_idx(tmap_id);
        CREATE TABLE IF NOT EXISTS m_fk(%1$s, tmap_id BIGINT, name VARCHAR(200), cols VARCHAR(2000),
          ref_table VARCHAR(200), ref_cols VARCHAR(2000));
        CREATE INDEX IF NOT EXISTS ix_fk_t ON m_fk(tmap_id);
        CREATE TABLE IF NOT EXISTS m_chk(%1$s, tmap_id BIGINT, name VARCHAR(200), expr VARCHAR(4000));
        CREATE INDEX IF NOT EXISTS ix_chk_t ON m_chk(tmap_id);
        ALTER TABLE m_project ADD COLUMN IF NOT EXISTS use_copy BOOLEAN DEFAULT TRUE;
        CREATE TABLE IF NOT EXISTS m_rule(%1$s, project_id BIGINT, type_pat VARCHAR(100), col_pat VARCHAR(200),
          tgt_type VARCHAR(100), transform VARCHAR(200));
        CREATE TABLE IF NOT EXISTS m_profile(%1$s, tmap_id BIGINT, col VARCHAR(200), total BIGINT, nulls BIGINT,
          distincts BIGINT, minv VARCHAR(100), maxv VARCHAR(100), maxlen INT, blanks BIGINT, nulchars BIGINT,
          trail_n BIGINT, warn VARCHAR(2000));
        CREATE INDEX IF NOT EXISTS ix_prof_t ON m_profile(tmap_id);
        CREATE TABLE IF NOT EXISTS m_run(%1$s, project_id BIGINT, kind VARCHAR(10), status VARCHAR(12),
          started TIMESTAMP, ended TIMESTAMP, note VARCHAR(2000));
        CREATE INDEX IF NOT EXISTS ix_run_p ON m_run(project_id);
        CREATE TABLE IF NOT EXISTS m_chunk(%1$s, run_id BIGINT, tmap_id BIGINT, chunk_no INT, lo VARCHAR(60),
          hi VARCHAR(60), status VARCHAR(10), src_rows BIGINT, tgt_rows BIGINT, rejects BIGINT,
          started TIMESTAMP, ended TIMESTAMP, err VARCHAR(4000));
        CREATE INDEX IF NOT EXISTS ix_chunk_r ON m_chunk(run_id);
        CREATE TABLE IF NOT EXISTS m_reject(%1$s, run_id BIGINT, tmap_id BIGINT, chunk_no INT, key_val VARCHAR(1000),
          row_json CLOB, err VARCHAR(4000), ts TIMESTAMP DEFAULT CURRENT_TIMESTAMP);
        CREATE INDEX IF NOT EXISTS ix_rej_r ON m_reject(run_id);
        CREATE TABLE IF NOT EXISTS m_verify(%1$s, run_id BIGINT, tmap_id BIGINT, lvl VARCHAR(10), status VARCHAR(10),
          src_val VARCHAR(4000), tgt_val VARCHAR(4000), detail CLOB);
        CREATE INDEX IF NOT EXISTS ix_ver_r ON m_verify(run_id);
        CREATE TABLE IF NOT EXISTS m_log(%1$s, run_id BIGINT, ts TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
          lvl VARCHAR(8), msg VARCHAR(4000));
        CREATE INDEX IF NOT EXISTS ix_log_r ON m_log(run_id)
        """.formatted(ID);
}
