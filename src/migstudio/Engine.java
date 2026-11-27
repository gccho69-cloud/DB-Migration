package migstudio;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static migstudio.Svc.b;
import static migstudio.Svc.l;
import static migstudio.Svc.s;

/** 실행 엔진: 전체 적재, 증분 동기화, 검증, 후처리. 모든 장시간 작업은 실행(run) 단위로 기록된다. */
public final class Engine {
    private Engine() {}

    private static final Map<Long, Ctx> LIVE = new ConcurrentHashMap<>();
    private static final ExecutorService RUNNER = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "run");
        t.setDaemon(true);
        return t;
    });

    static final class Pool {
        final long connId;
        final ConcurrentLinkedDeque<Connection> idle = new ConcurrentLinkedDeque<>();
        final List<Connection> all = Collections.synchronizedList(new ArrayList<>());

        Pool(long connId) { this.connId = connId; }

        Connection take() throws SQLException {
            Connection c;
            while ((c = idle.poll()) != null) {
                try { if (c.isValid(3)) return c; } catch (SQLException ignore) { }
                discard(c);
            }
            c = Dialect.connect(connId);
            all.add(c);
            return c;
        }

        void give(Connection c) { if (c != null) idle.offer(c); }

        void discard(Connection c) {
            if (c == null) return;
            all.remove(c);
            try { c.close(); } catch (SQLException ignore) { }
        }

        void closeAll() {
            synchronized (all) {
                for (Connection c : all) try { c.close(); } catch (SQLException ignore) { }
                all.clear();
            }
        }
    }

    static final class Ctx implements Svc.Log {
        final long runId, projectId;
        final String kind;
        volatile boolean cancel;
        final Map<Long, AtomicLong> inflight = new ConcurrentHashMap<>();
        final Map<Long, AtomicLong> rejects = new ConcurrentHashMap<>();
        final AtomicLong errors = new AtomicLong();
        final AtomicLong fallbacks = new AtomicLong();
        volatile boolean copy;
        Pool src, tgt;

        Ctx(long runId, long projectId, String kind) {
            this.runId = runId;
            this.projectId = projectId;
            this.kind = kind;
        }

        @Override public void log(String lvl, String msg) {
            if ("ERROR".equals(lvl)) errors.incrementAndGet();
            Repo.ins("INSERT INTO m_log(run_id, lvl, msg) VALUES (?,?,?)", runId, lvl, Values.clip(msg, 3900));
        }

        @Override public boolean cancelled() { return cancel; }
    }

    // ================= 실행 제어 =================
    public static synchronized long start(long projectId, String kind) {
        for (Ctx c : LIVE.values())
            if (c.projectId == projectId) throw new IllegalStateException("이 프로젝트에서 이미 실행 중인 작업이 있습니다. 끝난 뒤 다시 시도하십시오.");
        long runId = Repo.ins("INSERT INTO m_run(project_id, kind, status, started) VALUES (?,?,?,CURRENT_TIMESTAMP)", projectId, kind, "RUNNING");
        launch(new Ctx(runId, projectId, kind), false);
        return runId;
    }

    public static synchronized void retry(long runId) {
        Map<String, Object> r = Repo.one("SELECT * FROM m_run WHERE id=?", runId);
        if (r == null) throw new IllegalArgumentException("실행 이력을 찾을 수 없습니다");
        if (!"FULL".equals(r.get("kind"))) throw new IllegalStateException("실패 구간 재실행은 전체 적재에서만 쓸 수 있습니다");
        long pid = l(r.get("project_id"));
        for (Ctx c : LIVE.values())
            if (c.projectId == pid) throw new IllegalStateException("이 프로젝트에서 이미 실행 중인 작업이 있습니다");
        Repo.u("UPDATE m_run SET status='RUNNING', ended=NULL WHERE id=?", runId);
        launch(new Ctx(runId, pid, "FULL"), true);
    }

    public static void cancel(long runId) {
        Ctx c = LIVE.get(runId);
        if (c != null) {
            c.cancel = true;
            c.log("WARN", "중단 요청을 받았습니다. 진행 중인 구간을 되돌린 뒤 멈춥니다.");
        }
    }

    public static boolean busy(long projectId) {
        for (Ctx c : LIVE.values()) if (c.projectId == projectId) return true;
        return false;
    }

    private static void launch(Ctx ctx, boolean resume) {
        LIVE.put(ctx.runId, ctx);
        RUNNER.submit(() -> {
            String status = "DONE";
            try {
                switch (ctx.kind) {
                    case "SCAN" -> Svc.scan(ctx.projectId, ctx);
                    case "PROFILE" -> Svc.profile(ctx.projectId, ctx);
                    case "FULL" -> status = full(ctx, resume);
                    case "INCR" -> status = incr(ctx);
                    case "VERIFY" -> status = verify(ctx);
                    case "POST" -> post(ctx);
                    default -> throw new IllegalArgumentException("알 수 없는 실행 종류: " + ctx.kind);
                }
                if (ctx.cancel) status = "CANCELLED";
                else if (status.equals("DONE") && ctx.errors.get() > 0) status = "FAILED";
            } catch (Throwable e) {
                status = "FAILED";
                ctx.log("ERROR", e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (ctx.src != null) ctx.src.closeAll();
                if (ctx.tgt != null) ctx.tgt.closeAll();
                Repo.u("UPDATE m_run SET status=?, ended=CURRENT_TIMESTAMP WHERE id=?", status, ctx.runId);
                LIVE.remove(ctx.runId);
            }
        });
    }

    // ================= 테이블 계획 =================
    static final class TP {
        long tid;
        String src, tgt, srcQn, tgtQn, where, keySrc, keyTgt, selectSql, insertSql, copySql, preInsert;
        String[] srcCols, tgtCols, transforms;
        int[] srcTypes, tgtTypes, pkIdx;
        Map<String, Object> row;
    }

    private static int[] types(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int[] t = new int[md.getColumnCount()];
            for (int i = 0; i < t.length; i++) t[i] = md.getColumnType(i + 1);
            return t;
        } finally {
            if (!c.getAutoCommit()) c.rollback();
        }
    }

    static TP plan(Svc.Proj p, Map<String, Object> t, Connection sc, Connection tc) throws SQLException {
        TP tp = new TP();
        tp.row = t;
        tp.tid = l(t.get("id"));
        tp.src = s(t.get("src_table"));
        tp.tgt = s(t.get("tgt_table"));
        tp.srcQn = p.srcQn(tp.src);
        tp.tgtQn = p.tgtQn(tp.tgt);
        tp.where = s(t.get("where_clause")).trim();
        List<Map<String, Object>> cols = Repo.q("SELECT * FROM m_cmap WHERE tmap_id=? AND included=TRUE ORDER BY ord", tp.tid);
        if (cols.isEmpty()) throw new SQLException("이관할 컬럼이 없습니다");
        int n = cols.size();
        tp.srcCols = new String[n];
        tp.tgtCols = new String[n];
        tp.transforms = new String[n];
        boolean hasAuto = false;
        List<String> sq = new ArrayList<>(), tq = new ArrayList<>(), marks = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Map<String, Object> c = cols.get(i);
            tp.srcCols[i] = s(c.get("src_col"));
            tp.tgtCols[i] = s(c.get("tgt_col"));
            tp.transforms[i] = s(c.get("transform")).isBlank() ? "NONE" : s(c.get("transform")).toUpperCase();
            hasAuto |= b(c.get("autoinc"));
            sq.add(p.sd.q(tp.srcCols[i]));
            tq.add(p.td.q(tp.tgtCols[i]));
            marks.add("?");
        }
        tp.selectSql = "SELECT " + String.join(", ", sq) + " FROM " + tp.srcQn;
        tp.insertSql = "INSERT INTO " + tp.tgtQn + " (" + String.join(", ", tq) + ") VALUES (" + String.join(", ", marks) + ")";
        tp.copySql = "COPY " + tp.tgtQn + " (" + String.join(", ", tq) + ") FROM STDIN WITH (FORMAT csv)";
        tp.srcTypes = types(sc, tp.selectSql + " WHERE 1=0");
        try {
            tp.tgtTypes = types(tc, "SELECT " + String.join(", ", tq) + " FROM " + tp.tgtQn + " WHERE 1=0");
        } catch (SQLException e) {
            throw new SQLException("타깃 테이블 " + tp.tgt + "을(를) 읽을 수 없습니다. DDL 단계에서 테이블을 먼저 만드십시오. (" + e.getMessage() + ")");
        }
        if (hasAuto) tp.preInsert = p.td.preInsert(tp.tgtQn);
        List<String> pk = Svc.csv(t.get("pk_cols"));
        List<Integer> pi = new ArrayList<>();
        for (String k : pk) for (int i = 0; i < n; i++) if (tp.srcCols[i].equals(k)) pi.add(i);
        tp.pkIdx = pi.size() == pk.size() ? pi.stream().mapToInt(Integer::intValue).toArray() : new int[0];
        String key = s(t.get("key_col"));
        if (!key.isEmpty())
            for (int i = 0; i < n; i++)
                if (tp.srcCols[i].equals(key) && tp.transforms[i].equals("NONE")) { tp.keySrc = p.sd.q(key); tp.keyTgt = p.td.q(tp.tgtCols[i]); }
        return tp;
    }

    private static String cond(String where, String key, boolean lo, boolean hi) {
        List<String> parts = new ArrayList<>();
        if (where != null && !where.isEmpty()) parts.add("(" + where + ")");
        if (lo) parts.add(key + " > ?");
        if (hi) parts.add(key + " <= ?");
        return parts.isEmpty() ? "" : " WHERE " + String.join(" AND ", parts);
    }

    private static void bindRange(PreparedStatement ps, String lo, String hi) throws SQLException {
        int i = 1;
        if (lo != null) ps.setBigDecimal(i++, new BigDecimal(lo));
        if (hi != null) ps.setBigDecimal(i, new BigDecimal(hi));
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } finally {
            if (!c.getAutoCommit()) c.rollback();
        }
    }

    /** 키 순서로 chunkRows건마다 경계값을 뽑는다. OFFSET 페이징과 달리 구간마다 비용이 같다. */
    private static List<String> boundaries(Svc.Proj p, TP tp, Connection c, int chunkRows) throws SQLException {
        String w = tp.where.isEmpty() ? "" : " WHERE (" + tp.where + ")";
        String sql = "SELECT k FROM (SELECT " + tp.keySrc + " AS k, ROW_NUMBER() OVER (ORDER BY " + tp.keySrc + ") AS rn FROM " + tp.srcQn + w
            + ") x WHERE " + p.sd.mod("rn", String.valueOf(chunkRows)) + " = 0 ORDER BY k";
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getBigDecimal(1).toPlainString());
        } finally {
            if (!c.getAutoCommit()) c.rollback();
        }
        return out;
    }

    private static List<Map<String, Object>> selectedTables(long projectId) {
        return Repo.q("SELECT * FROM m_tmap WHERE project_id=? AND selected=TRUE ORDER BY src_table", projectId);
    }

    // ================= 전체 적재 =================
    private static String full(Ctx ctx, boolean resume) throws Exception {
        Svc.Proj p = Svc.proj(ctx.projectId);
        int par = Math.max(1, p.i("par_n", 4)), chunkRows = Math.max(1000, p.i("chunk_rows", 50000));
        ctx.src = new Pool(p.srcConn);
        ctx.tgt = new Pool(p.tgtConn);
        Map<Long, TP> plans = new LinkedHashMap<>();
        Connection sc = ctx.src.take(), tc = ctx.tgt.take();
        sc.setAutoCommit(false);
        tc.setAutoCommit(false);
        Repo.u("UPDATE m_run SET status='PLANNING' WHERE id=?", ctx.runId);
        if (resume) {
            Repo.u("DELETE FROM m_chunk WHERE run_id=? AND chunk_no=0", ctx.runId);
            Repo.u("UPDATE m_chunk SET status='READY', err=NULL WHERE run_id=? AND status<>'DONE'", ctx.runId);
            ctx.log("INFO", "완료되지 않은 구간만 다시 실행합니다.");
        } else {
            ctx.log("INFO", p.sd.label + " → " + p.td.label + " 전체 적재를 시작합니다. 병렬 " + par + ", 구간 크기 " + chunkRows + "건");
        }
        ctx.copy = p.td.id.equals("postgres") && !Boolean.FALSE.equals(p.row.get("use_copy"));
        ctx.log("INFO", ctx.copy ? "적재 방식: COPY. 거부된 구간만 배치 INSERT로 다시 넣어 불량 행을 가려냅니다." : "적재 방식: 배치 INSERT");
        for (Map<String, Object> t : selectedTables(ctx.projectId)) {
            if (ctx.cancel) break;
            long tid = l(t.get("id"));
            boolean planned = Repo.num("SELECT COUNT(*) FROM m_chunk WHERE run_id=? AND tmap_id=?", ctx.runId, tid) > 0;
            try {
                TP tp = plan(p, t, sc, tc);
                plans.put(tid, tp);
                if (planned) continue;
                String w = tp.where.isEmpty() ? "" : " WHERE (" + tp.where + ")";
                long cnt = count(sc, "SELECT COUNT(*) FROM " + tp.srcQn + w);
                String incr = s(t.get("incr_col"));
                String pending = null;
                if (!incr.isEmpty()) pending = watermark(sc, "SELECT MAX(" + p.sd.q(incr) + ") FROM " + tp.srcQn + w);
                Repo.u("UPDATE m_tmap SET src_rows=?, incr_pending=? WHERE id=?", cnt, pending, tid);
                List<String> bounds = (tp.keySrc != null && cnt > chunkRows) ? boundaries(p, tp, sc, chunkRows) : List.of();
                String lo = null;
                int no = 1;
                for (String bd : bounds) {
                    Repo.ins("INSERT INTO m_chunk(run_id, tmap_id, chunk_no, lo, hi, status, src_rows, tgt_rows, rejects) VALUES (?,?,?,?,?,'READY',0,0,0)", ctx.runId, tid, no++, lo, bd);
                    lo = bd;
                }
                Repo.ins("INSERT INTO m_chunk(run_id, tmap_id, chunk_no, lo, hi, status, src_rows, tgt_rows, rejects) VALUES (?,?,?,?,?,'READY',0,0,0)", ctx.runId, tid, no, lo, null);
                if (tp.keySrc == null && cnt > chunkRows)
                    ctx.log("WARN", tp.src + ": 숫자형 단일 PK가 없어 한 구간으로 적재합니다 (" + cnt + "건). 병렬 분할과 구간 단위 재시작이 되지 않습니다.");
            } catch (SQLException e) {
                Repo.ins("INSERT INTO m_chunk(run_id, tmap_id, chunk_no, status, src_rows, tgt_rows, rejects, err) VALUES (?,?,0,'FAILED',0,0,0,?)",
                    ctx.runId, tid, Values.clip(e.getMessage(), 3900));
                ctx.log("ERROR", s(t.get("src_table")) + " 계획 실패: " + e.getMessage());
            }
        }
        ctx.src.give(sc);
        ctx.tgt.give(tc);
        Repo.u("UPDATE m_run SET status='RUNNING' WHERE id=?", ctx.runId);

        ExecutorService ex = Executors.newFixedThreadPool(par);
        for (Map<String, Object> ch : Repo.q("SELECT c.* FROM m_chunk c JOIN m_tmap t ON t.id=c.tmap_id WHERE c.run_id=? AND c.status='READY' ORDER BY t.src_table, c.chunk_no", ctx.runId)) {
            TP tp = plans.get(l(ch.get("tmap_id")));
            if (tp != null) ex.submit(() -> loadChunk(ctx, p, tp, ch));
        }
        ex.shutdown();
        while (!ex.awaitTermination(1, TimeUnit.SECONDS)) { /* 대기 */ }

        long failed = 0, rej = 0, rows = 0;
        for (TP tp : plans.values()) {
            long bad = Repo.num("SELECT COUNT(*) FROM m_chunk WHERE run_id=? AND tmap_id=? AND status<>'DONE'", ctx.runId, tp.tid);
            long loaded = Repo.num("SELECT COALESCE(SUM(tgt_rows),0) FROM m_chunk WHERE run_id=? AND tmap_id=?", ctx.runId, tp.tid);
            rej += Repo.num("SELECT COALESCE(SUM(rejects),0) FROM m_chunk WHERE run_id=? AND tmap_id=?", ctx.runId, tp.tid);
            rows += loaded;
            failed += bad;
            if (bad == 0) Repo.u("UPDATE m_tmap SET loaded_rows=?, incr_last=COALESCE(incr_pending, incr_last) WHERE id=?", loaded, tp.tid);
        }
        failed += Repo.num("SELECT COUNT(*) FROM m_chunk WHERE run_id=? AND chunk_no=0", ctx.runId);
        ctx.log(failed == 0 ? "OK" : "WARN", "적재 " + rows + "건, 격리 " + rej + "건, 미완료 구간 " + failed + "개"
            + (ctx.copy ? ", 배치 INSERT로 전환한 구간 " + ctx.fallbacks.get() + "개" : ""));
        ctx.errors.set(0);
        Repo.u("UPDATE m_run SET note=? WHERE id=?", String.format("적재 %,d건, 격리 %,d건", rows, rej), ctx.runId);
        return failed == 0 ? "DONE" : "FAILED";
    }

    private static String watermark(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            Object v = Values.read(rs, 1, rs.getMetaData().getColumnType(1));
            return v == null ? null : Values.str(v);
        } finally {
            if (!c.getAutoCommit()) c.rollback();
        }
    }

    private static void loadChunk(Ctx ctx, Svc.Proj p, TP tp, Map<String, Object> ch) {
        long cid = l(ch.get("id"));
        int no = (int) l(ch.get("chunk_no"));
        if (ctx.cancel) return;
        Repo.u("UPDATE m_chunk SET status='RUNNING', started=CURRENT_TIMESTAMP, ended=NULL, err=NULL, src_rows=0, tgt_rows=0, rejects=0 WHERE id=?", cid);
        Repo.u("DELETE FROM m_reject WHERE run_id=? AND tmap_id=? AND chunk_no=?", ctx.runId, tp.tid, no);
        AtomicLong live = new AtomicLong();
        ctx.inflight.put(cid, live);
        Connection sc = null, tc = null;
        boolean ok = false;
        long read = 0, ins = 0;
        long[] rej = {0};
        try {
            sc = ctx.src.take();
            tc = ctx.tgt.take();
            sc.setAutoCommit(false);
            tc.setAutoCommit(false);
            String lo = (String) ch.get("lo"), hi = (String) ch.get("hi");
            boolean keyed = tp.keySrc != null && (lo != null || hi != null);
            // 같은 구간을 몇 번 다시 돌려도 결과가 같도록 타깃의 해당 범위를 먼저 비운다
            try (PreparedStatement del = tc.prepareStatement("DELETE FROM " + tp.tgtQn + (keyed ? cond(null, tp.keyTgt, lo != null, hi != null) : ""))) {
                if (keyed) bindRange(del, lo, hi);
                del.executeUpdate();
            }
            if (tp.preInsert != null) try (Statement st = tc.createStatement()) { st.execute(tp.preInsert); }
            int batch = Math.max(1, p.i("batch_rows", 2000)), n = tp.srcCols.length;
            String selSql = tp.selectSql + cond(tp.where, tp.keySrc, keyed && lo != null, keyed && hi != null);
            boolean copied = false;
            if (ctx.copy) {
                Savepoint sp = tc.setSavepoint();
                try {
                    long[] r = copyPass(ctx, p, tp, sc, tc, selSql, keyed ? lo : null, keyed ? hi : null, keyed, no, rej, live);
                    read = r[0];
                    ins = r[1];
                    copied = true;
                    try { tc.releaseSavepoint(sp); } catch (SQLException ignore) { }
                } catch (SQLException | RuntimeException e) {
                    if (ctx.cancel) throw e;
                    try {
                        tc.rollback(sp);
                    } catch (SQLException re) {
                        throw new SQLException("타깃 연결이 끊겼습니다: " + re.getMessage(), re);
                    }
                    if (!tc.isValid(5)) throw e;
                    // COPY는 한 행만 걸려도 전체가 실패한다. 이 구간에서 남긴 기록을 되돌리고 배치 방식으로 다시 넣는다.
                    Repo.u("DELETE FROM m_reject WHERE run_id=? AND tmap_id=? AND chunk_no=?", ctx.runId, tp.tid, no);
                    AtomicLong tr = ctx.rejects.get(tp.tid);
                    if (tr != null) tr.addAndGet(-rej[0]);
                    rej[0] = 0;
                    read = 0;
                    ins = 0;
                    live.set(0);
                    sc.rollback();
                    ctx.fallbacks.incrementAndGet();
                    ctx.log("WARN", tp.src + " 구간 " + no + ": COPY가 거부됨 (" + Values.clip(String.valueOf(e.getMessage()).replace('\n', ' '), 200) + "). 배치 INSERT로 다시 넣어 불량 행을 가려냅니다.");
                }
            }
            if (!copied)
            try (PreparedStatement sel = sc.prepareStatement(selSql);
                 PreparedStatement insPs = tc.prepareStatement(tp.insertSql)) {
                sel.setFetchSize(Math.max(10, p.i("fetch_rows", 5000)));
                if (keyed) bindRange(sel, lo, hi);
                List<Object[]> buf = new ArrayList<>(batch);
                try (ResultSet rs = sel.executeQuery()) {
                    while (rs.next()) {
                        if (ctx.cancel) throw new SQLException("사용자 요청으로 중단");
                        read++;
                        Object[] raw = new Object[n];
                        for (int i = 0; i < n; i++) raw[i] = Values.read(rs, i + 1, tp.srcTypes[i]);
                        Object[] row = new Object[n];
                        try {
                            for (int i = 0; i < n; i++) row[i] = Values.transform(tp.transforms[i], raw[i]);
                        } catch (RuntimeException e) {
                            reject(ctx, tp, no, raw, "변환 오류: " + e.getMessage(), rej);
                            continue;
                        }
                        buf.add(row);
                        if (buf.size() >= batch) {
                            ins += insertRows(ctx, tp, tc, insPs, buf, no, rej);
                            live.set(ins);
                            buf.clear();
                        }
                    }
                }
                ins += insertRows(ctx, tp, tc, insPs, buf, no, rej);
            }
            tc.commit();
            sc.rollback();
            ok = true;
            Repo.u("UPDATE m_chunk SET status='DONE', ended=CURRENT_TIMESTAMP, src_rows=?, tgt_rows=?, rejects=? WHERE id=?", read, ins, rej[0], cid);
        } catch (Throwable e) {
            if (tc != null) try { tc.rollback(); } catch (SQLException ignore) { }
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            Repo.u("UPDATE m_chunk SET status='FAILED', ended=CURRENT_TIMESTAMP, src_rows=?, tgt_rows=0, rejects=?, err=? WHERE id=?", read, rej[0], Values.clip(msg, 3900), cid);
            if (!ctx.cancel) ctx.log("ERROR", tp.src + " 구간 " + no + " 실패: " + msg);
        } finally {
            ctx.inflight.remove(cid);
            if (ok) { ctx.src.give(sc); ctx.tgt.give(tc); }
            else { ctx.src.discard(sc); ctx.tgt.discard(tc); }
        }
    }

    /** PostgreSQL 드라이버의 COPY API. 드라이버를 실행 시점에 읽으므로 리플렉션으로 부른다. */
    static final class PgCopy {
        private final Object op;
        private final java.lang.reflect.Method write, end, cancel, active;

        PgCopy(Connection c, String sql) throws SQLException {
            try {
                ClassLoader cl = c.getClass().getClassLoader();
                Class<?> pgc = Class.forName("org.postgresql.PGConnection", true, cl);
                Object api = pgc.getMethod("getCopyAPI").invoke(c.unwrap(pgc));
                op = api.getClass().getMethod("copyIn", String.class).invoke(api, sql);
                Class<?> ci = Class.forName("org.postgresql.copy.CopyIn", true, cl);
                write = ci.getMethod("writeToCopy", byte[].class, int.class, int.class);
                end = ci.getMethod("endCopy");
                cancel = ci.getMethod("cancelCopy");
                active = ci.getMethod("isActive");
            } catch (ReflectiveOperationException e) {
                throw unwrap(e);
            }
        }

        private static SQLException unwrap(Exception e) {
            Throwable t = e instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null ? ite.getCause() : e;
            return t instanceof SQLException se ? se : new SQLException("COPY 호출 실패: " + t, t);
        }

        void write(StringBuilder sb) throws SQLException {
            byte[] b = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try { write.invoke(op, b, 0, b.length); } catch (ReflectiveOperationException e) { throw unwrap(e); }
        }

        long end() throws SQLException {
            try { return (Long) end.invoke(op); } catch (ReflectiveOperationException e) { throw unwrap(e); }
        }

        void abort() {
            try { if ((Boolean) active.invoke(op)) cancel.invoke(op); } catch (Exception ignore) { }
        }
    }

    /** 구간 전체를 COPY 한 번으로 넣는다. 반환: {읽은 행, 넣은 행}. 변환 규칙에서 걸린 행은 여기서 바로 격리한다. */
    private static long[] copyPass(Ctx ctx, Svc.Proj p, TP tp, Connection sc, Connection tc, String selSql, String lo, String hi, boolean keyed,
                                   int no, long[] rej, AtomicLong live) throws SQLException {
        int n = tp.srcCols.length;
        long read = 0, sent = 0;
        PgCopy cp = null;
        try (PreparedStatement sel = sc.prepareStatement(selSql)) {
            sel.setFetchSize(Math.max(10, p.i("fetch_rows", 5000)));
            if (keyed) bindRange(sel, lo, hi);
            try (ResultSet rs = sel.executeQuery()) {
                cp = new PgCopy(tc, tp.copySql);
                StringBuilder sb = new StringBuilder(1 << 17);
                Object[] row = new Object[n];
                while (rs.next()) {
                    if (ctx.cancel) throw new SQLException("사용자 요청으로 중단");
                    read++;
                    Object[] raw = new Object[n];
                    for (int i = 0; i < n; i++) raw[i] = Values.read(rs, i + 1, tp.srcTypes[i]);
                    try {
                        for (int i = 0; i < n; i++) row[i] = Values.transform(tp.transforms[i], raw[i]);
                    } catch (RuntimeException e) {
                        reject(ctx, tp, no, raw, "변환 오류: " + e.getMessage(), rej);
                        continue;
                    }
                    for (int i = 0; i < n; i++) {
                        if (i > 0) sb.append(',');
                        Values.csv(sb, row[i], tp.tgtTypes[i]);
                    }
                    sb.append('\n');
                    sent++;
                    if (sb.length() >= (1 << 16)) {
                        cp.write(sb);
                        sb.setLength(0);
                        live.set(sent);
                    }
                }
                if (sb.length() > 0) cp.write(sb);
                long done = cp.end();
                cp = null;
                return new long[] {read, done};
            }
        } finally {
            if (cp != null) cp.abort();
        }
    }

    /**
     * 배치 적재. 실패하면 세이브포인트로 되돌리고 배치를 반으로 나눠 다시 시도해 불량 행만 골라낸다.
     * PostgreSQL은 오류가 나면 트랜잭션 전체가 중단 상태가 되므로 세이브포인트가 반드시 필요하다.
     */
    private static long insertRows(Ctx ctx, TP tp, Connection tc, PreparedStatement ps, List<Object[]> rows, int chunkNo, long[] rej) throws SQLException {
        if (rows.isEmpty()) return 0;
        Savepoint sp = tc.setSavepoint();
        try {
            for (Object[] r : rows) {
                for (int i = 0; i < r.length; i++) Values.bind(ps, i + 1, r[i], tp.tgtTypes[i]);
                ps.addBatch();
            }
            ps.executeBatch();
            try { tc.releaseSavepoint(sp); } catch (SQLException ignore) { }
            return rows.size();
        } catch (SQLException | RuntimeException e) {
            try { ps.clearBatch(); } catch (SQLException ignore) { }
            try {
                tc.rollback(sp);
            } catch (SQLException re) {
                throw new SQLException("타깃 연결이 끊겼습니다: " + re.getMessage(), re);
            }
            if (e instanceof SQLException && !tc.isValid(5)) throw new SQLException("타깃 연결이 끊겼습니다: " + e.getMessage(), e);
            if (rows.size() == 1) {
                String msg = e.getMessage();
                if (e instanceof java.sql.BatchUpdateException bue && bue.getNextException() != null) msg = bue.getNextException().getMessage();
                reject(ctx, tp, chunkNo, rows.get(0), msg, rej);
                return 0;
            }
            int mid = rows.size() / 2;
            return insertRows(ctx, tp, tc, ps, rows.subList(0, mid), chunkNo, rej)
                + insertRows(ctx, tp, tc, ps, rows.subList(mid, rows.size()), chunkNo, rej);
        }
    }

    private static void reject(Ctx ctx, TP tp, int chunkNo, Object[] row, String err, long[] rej) throws SQLException {
        rej[0]++;
        long total = ctx.rejects.computeIfAbsent(tp.tid, k -> new AtomicLong()).incrementAndGet();
        Svc.Proj p = Svc.proj(ctx.projectId);
        int limit = p.i("reject_limit", 1000);
        if (total > limit) throw new SQLException("격리 행이 한도(" + limit + "건)를 넘었습니다. 개별 불량이 아니라 규칙 문제일 가능성이 높으니 매핑을 확인하십시오.");
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < row.length; i++) m.put(tp.tgtCols[i], row[i] == null ? null : Values.clip(Values.str(row[i]), 200));
        StringBuilder key = new StringBuilder();
        for (int i : tp.pkIdx) key.append(key.length() > 0 ? ", " : "").append(row[i] == null ? "NULL" : Values.str(row[i]));
        Repo.ins("INSERT INTO m_reject(run_id, tmap_id, chunk_no, key_val, row_json, err) VALUES (?,?,?,?,?,?)",
            ctx.runId, tp.tid, chunkNo, Values.clip(key.toString(), 900), Json.str(m), Values.clip(err, 3900));
    }

    // ================= 증분 동기화 =================
    private static Object parseMark(String v, int type) {
        return switch (type) {
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE, -101, -102 -> Values.ts(v);
            case Types.DATE -> Values.date(v);
            case Types.CHAR, Types.VARCHAR, Types.NCHAR, Types.NVARCHAR -> v;
            default -> new BigDecimal(v);
        };
    }

    private static void bindMark(PreparedStatement ps, int i, Object v) throws SQLException {
        if (v instanceof Timestamp t) ps.setTimestamp(i, t);
        else if (v instanceof java.sql.Date d) ps.setDate(i, d);
        else if (v instanceof BigDecimal bd) ps.setBigDecimal(i, bd);
        else ps.setString(i, String.valueOf(v));
    }

    /** 변경 기준 컬럼 값이 마지막 동기화 지점보다 큰 행을 읽어 PK 기준으로 지우고 다시 넣는다. 소스에서 삭제된 행은 잡지 못한다. */
    private static String incr(Ctx ctx) throws Exception {
        Svc.Proj p = Svc.proj(ctx.projectId);
        ctx.src = new Pool(p.srcConn);
        ctx.tgt = new Pool(p.tgtConn);
        Connection sc = ctx.src.take(), tc = ctx.tgt.take();
        sc.setAutoCommit(false);
        tc.setAutoCommit(false);
        int batch = Math.max(1, p.i("batch_rows", 2000));
        long totalRows = 0, failed = 0, tables = 0;
        for (Map<String, Object> t : selectedTables(ctx.projectId)) {
            if (ctx.cancel) break;
            String incr = s(t.get("incr_col")), src = s(t.get("src_table"));
            if (incr.isEmpty()) continue;
            long tid = l(t.get("id"));
            String last = (String) t.get("incr_last");
            if (last == null) { ctx.log("WARN", src + ": 기준 지점이 없습니다. 전체 적재를 먼저 실행하십시오."); continue; }
            tables++;
            long cid = Repo.ins("INSERT INTO m_chunk(run_id, tmap_id, chunk_no, lo, status, src_rows, tgt_rows, rejects, started) VALUES (?,?,1,?,'RUNNING',0,0,0,CURRENT_TIMESTAMP)", ctx.runId, tid, last);
            AtomicLong live = new AtomicLong();
            ctx.inflight.put(cid, live);
            long read = 0, done = 0;
            long[] rej = {0};
            try {
                TP tp = plan(p, t, sc, tc);
                if (tp.pkIdx.length == 0) throw new SQLException("PK가 없어 증분 동기화를 할 수 없습니다");
                String qi = p.sd.q(incr);
                int mtype = types(sc, "SELECT " + qi + " FROM " + tp.srcQn + " WHERE 1=0")[0];
                String w = tp.where.isEmpty() ? "" : " WHERE (" + tp.where + ")";
                String hi = watermark(sc, "SELECT MAX(" + qi + ") FROM " + tp.srcQn + w);
                if (hi != null && !hi.equals(last)) {
                    List<String> pkc = new ArrayList<>();
                    for (int i : tp.pkIdx) pkc.add(p.td.q(tp.tgtCols[i]) + " = ?");
                    String delSql = "DELETE FROM " + tp.tgtQn + " WHERE " + String.join(" AND ", pkc);
                    String selSql = tp.selectSql + " WHERE " + (tp.where.isEmpty() ? "" : "(" + tp.where + ") AND ") + qi + " > ? AND " + qi + " <= ?";
                    if (tp.preInsert != null) try (Statement st = tc.createStatement()) { st.execute(tp.preInsert); }
                    try (PreparedStatement sel = sc.prepareStatement(selSql); PreparedStatement del = tc.prepareStatement(delSql);
                         PreparedStatement insPs = tc.prepareStatement(tp.insertSql)) {
                        sel.setFetchSize(Math.max(10, p.i("fetch_rows", 5000)));
                        bindMark(sel, 1, parseMark(last, mtype));
                        bindMark(sel, 2, parseMark(hi, mtype));
                        int n = tp.srcCols.length;
                        List<Object[]> buf = new ArrayList<>(batch);
                        try (ResultSet rs = sel.executeQuery()) {
                            while (rs.next()) {
                                if (ctx.cancel) throw new SQLException("사용자 요청으로 중단");
                                read++;
                                Object[] raw = new Object[n], row = new Object[n];
                                for (int i = 0; i < n; i++) raw[i] = Values.read(rs, i + 1, tp.srcTypes[i]);
                                try {
                                    for (int i = 0; i < n; i++) row[i] = Values.transform(tp.transforms[i], raw[i]);
                                } catch (RuntimeException e) {
                                    reject(ctx, tp, 1, raw, "변환 오류: " + e.getMessage(), rej);
                                    continue;
                                }
                                buf.add(row);
                                if (buf.size() >= batch) { done += upsert(ctx, tp, tc, del, insPs, buf, rej); live.set(done); buf.clear(); }
                            }
                        }
                        done += upsert(ctx, tp, tc, del, insPs, buf, rej);
                    }
                    tc.commit();
                    sc.rollback();
                    Repo.u("UPDATE m_tmap SET incr_last=? WHERE id=?", hi, tid);
                }
                Repo.u("UPDATE m_chunk SET status='DONE', ended=CURRENT_TIMESTAMP, hi=?, src_rows=?, tgt_rows=?, rejects=? WHERE id=?", hi, read, done, rej[0], cid);
                ctx.log("INFO", src + ": 변경 " + done + "건 반영" + (rej[0] > 0 ? ", 격리 " + rej[0] + "건" : ""));
                totalRows += done;
            } catch (Throwable e) {
                failed++;
                try { tc.rollback(); } catch (SQLException ignore) { }
                try { sc.rollback(); } catch (SQLException ignore) { }
                Repo.u("UPDATE m_chunk SET status='FAILED', ended=CURRENT_TIMESTAMP, err=? WHERE id=?", Values.clip(String.valueOf(e.getMessage()), 3900), cid);
                ctx.log("ERROR", src + " 증분 실패: " + e.getMessage());
            } finally {
                ctx.inflight.remove(cid);
            }
        }
        if (tables == 0) ctx.log("WARN", "증분 대상 테이블이 없습니다. 매핑 화면에서 변경 기준 컬럼을 지정하십시오.");
        ctx.errors.set(0);
        Repo.u("UPDATE m_run SET note=? WHERE id=?", String.format("테이블 %,d개, 변경 %,d건", tables, totalRows), ctx.runId);
        return failed == 0 ? "DONE" : "FAILED";
    }

    private static long upsert(Ctx ctx, TP tp, Connection tc, PreparedStatement del, PreparedStatement ins, List<Object[]> rows, long[] rej) throws SQLException {
        if (rows.isEmpty()) return 0;
        Savepoint sp = tc.setSavepoint();
        try {
            for (Object[] r : rows) {
                int k = 1;
                for (int i : tp.pkIdx) Values.bind(del, k++, r[i], tp.tgtTypes[i]);
                del.addBatch();
            }
            del.executeBatch();
            for (Object[] r : rows) {
                for (int i = 0; i < r.length; i++) Values.bind(ins, i + 1, r[i], tp.tgtTypes[i]);
                ins.addBatch();
            }
            ins.executeBatch();
            try { tc.releaseSavepoint(sp); } catch (SQLException ignore) { }
            return rows.size();
        } catch (SQLException | RuntimeException e) {
            try { del.clearBatch(); ins.clearBatch(); } catch (SQLException ignore) { }
            tc.rollback(sp);
            if (e instanceof SQLException && !tc.isValid(5)) throw new SQLException("타깃 연결이 끊겼습니다: " + e.getMessage(), e);
            if (rows.size() == 1) {
                String msg = e.getMessage();
                if (e instanceof java.sql.BatchUpdateException bue && bue.getNextException() != null) msg = bue.getNextException().getMessage();
                reject(ctx, tp, 1, rows.get(0), msg, rej);
                return 0;
            }
            int mid = rows.size() / 2;
            return upsert(ctx, tp, tc, del, ins, rows.subList(0, mid), rej) + upsert(ctx, tp, tc, del, ins, rows.subList(mid, rows.size()), rej);
        }
    }

    // ================= 검증 =================
    private static final int HASH_UNKEYED_LIMIT = 1_000_000;

    private static String verify(Ctx ctx) throws Exception {
        Svc.Proj p = Svc.proj(ctx.projectId);
        ctx.src = new Pool(p.srcConn);
        ctx.tgt = new Pool(p.tgtConn);
        int par = Math.max(1, p.i("par_n", 4));
        ExecutorService ex = Executors.newFixedThreadPool(par);
        for (Map<String, Object> t : selectedTables(ctx.projectId)) {
            long cid = Repo.ins("INSERT INTO m_chunk(run_id, tmap_id, chunk_no, status, src_rows, tgt_rows, rejects) VALUES (?,?,1,'READY',0,0,0)", ctx.runId, l(t.get("id")));
            ex.submit(() -> verifyTable(ctx, p, t, cid));
        }
        ex.shutdown();
        while (!ex.awaitTermination(1, TimeUnit.SECONDS)) { /* 대기 */ }
        long fail = Repo.num("SELECT COUNT(*) FROM m_verify WHERE run_id=? AND status='FAIL'", ctx.runId);
        long pass = Repo.num("SELECT COUNT(*) FROM m_verify WHERE run_id=? AND status='PASS'", ctx.runId);
        ctx.errors.set(0);
        Repo.u("UPDATE m_run SET note=? WHERE id=?", "일치 " + pass + "항목, 불일치 " + fail + "항목", ctx.runId);
        ctx.log(fail == 0 ? "OK" : "WARN", "검증 완료: 일치 " + pass + "항목, 불일치 " + fail + "항목");
        return fail == 0 ? "DONE" : "FAILED";
    }

    private static void ver(Ctx ctx, long tid, String lvl, String status, String sv, String tv, String detail) {
        Repo.ins("INSERT INTO m_verify(run_id, tmap_id, lvl, status, src_val, tgt_val, detail) VALUES (?,?,?,?,?,?,?)",
            ctx.runId, tid, lvl, status, Values.clip(sv, 3900), Values.clip(tv, 3900), detail);
    }

    private static void verifyTable(Ctx ctx, Svc.Proj p, Map<String, Object> t, long cid) {
        long tid = l(t.get("id"));
        if (ctx.cancel) return;
        Repo.u("UPDATE m_chunk SET status='RUNNING', started=CURRENT_TIMESTAMP WHERE id=?", cid);
        AtomicLong live = new AtomicLong();
        ctx.inflight.put(cid, live);
        Connection sc = null, tc = null;
        boolean ok = false;
        try {
            sc = ctx.src.take();
            tc = ctx.tgt.take();
            sc.setAutoCommit(false);
            tc.setAutoCommit(false);
            TP tp = plan(p, t, sc, tc);
            String w = tp.where.isEmpty() ? "" : " WHERE (" + tp.where + ")";

            // 1단계: 건수
            long sCnt = count(sc, "SELECT COUNT(*) FROM " + tp.srcQn + w), tCnt = count(tc, "SELECT COUNT(*) FROM " + tp.tgtQn);
            Repo.u("UPDATE m_tmap SET src_rows=? WHERE id=?", sCnt, tid);
            long lastFull = Repo.num("SELECT COALESCE(MAX(id),0) FROM m_run WHERE project_id=? AND kind='FULL'", ctx.projectId);
            long rejected = Repo.num("SELECT COUNT(*) FROM m_reject WHERE run_id=? AND tmap_id=?", lastFull, tid);
            if (sCnt == tCnt) ver(ctx, tid, "COUNT", "PASS", String.valueOf(sCnt), String.valueOf(tCnt), null);
            else if (sCnt - tCnt == rejected && rejected > 0)
                ver(ctx, tid, "COUNT", "REJECT", String.valueOf(sCnt), String.valueOf(tCnt), "차이 " + rejected + "건은 적재 때 격리된 행과 같습니다. 격리 목록을 처리하면 해소됩니다.");
            else ver(ctx, tid, "COUNT", "FAIL", String.valueOf(sCnt), String.valueOf(tCnt), "차이 " + (sCnt - tCnt) + "건 (격리 " + rejected + "건)");

            // 2단계: 숫자 컬럼 합계
            List<Integer> numIdx = new ArrayList<>();
            for (int i = 0; i < tp.srcCols.length; i++)
                if (tp.transforms[i].equals("NONE") && isNum(tp.srcTypes[i]) && isNum(tp.tgtTypes[i])) numIdx.add(i);
            if (numIdx.isEmpty()) ver(ctx, tid, "AGG", "SKIP", null, null, "비교할 숫자 컬럼이 없습니다");
            else {
                List<String> ss = new ArrayList<>(), ts = new ArrayList<>();
                for (int i : numIdx) { ss.add("SUM(" + p.sd.q(tp.srcCols[i]) + ")"); ts.add("SUM(" + p.td.q(tp.tgtCols[i]) + ")"); }
                BigDecimal[] sv = sums(sc, "SELECT " + String.join(", ", ss) + " FROM " + tp.srcQn + w, numIdx.size());
                BigDecimal[] tv = sums(tc, "SELECT " + String.join(", ", ts) + " FROM " + tp.tgtQn, numIdx.size());
                List<String> diff = new ArrayList<>();
                for (int k = 0; k < numIdx.size(); k++) {
                    BigDecimal a = sv[k] == null ? BigDecimal.ZERO : sv[k], bb = tv[k] == null ? BigDecimal.ZERO : tv[k];
                    BigDecimal tol = a.abs().max(BigDecimal.ONE).multiply(new BigDecimal(isFloat(tp.srcTypes[numIdx.get(k)]) || isFloat(tp.tgtTypes[numIdx.get(k)]) ? "1e-6" : "0"));
                    if (a.subtract(bb).abs().compareTo(tol) > 0)
                        diff.add(tp.srcCols[numIdx.get(k)] + ": 소스 " + a.toPlainString() + " / 타깃 " + bb.toPlainString());
                }
                boolean byReject = !diff.isEmpty() && rejected > 0 && sCnt - tCnt == rejected;
                ver(ctx, tid, "AGG", diff.isEmpty() ? "PASS" : byReject ? "REJECT" : "FAIL", numIdx.size() + "개 컬럼", (numIdx.size() - diff.size()) + "개 일치",
                    diff.isEmpty() ? null : (byReject ? "격리된 " + rejected + "건만큼 합계가 다릅니다.\n" : "") + String.join("\n", diff));
            }

            // 3단계: 행 해시
            List<String[]> ranges = new ArrayList<>();
            if (tp.keySrc != null) {
                for (Map<String, Object> ch : Repo.q("SELECT lo, hi FROM m_chunk WHERE run_id=? AND tmap_id=? AND chunk_no>0 ORDER BY chunk_no", lastFull, tid))
                    ranges.add(new String[] {(String) ch.get("lo"), (String) ch.get("hi")});
                if (ranges.isEmpty() && sCnt > p.i("chunk_rows", 50000)) {
                    String lo = null;
                    for (String bd : boundaries(p, tp, sc, Math.max(1000, p.i("chunk_rows", 50000)))) { ranges.add(new String[] {lo, bd}); lo = bd; }
                    ranges.add(new String[] {lo, null});
                }
            }
            if (ranges.isEmpty()) ranges.add(new String[] {null, null});
            if (ranges.size() == 1 && Math.max(sCnt, tCnt) > HASH_UNKEYED_LIMIT) {
                ver(ctx, tid, "HASH", "SKIP", null, null, "숫자형 단일 PK가 없고 " + HASH_UNKEYED_LIMIT + "건을 넘어 행 단위 비교를 생략했습니다");
            } else {
                long missing = 0, extra = 0, changed = 0, compared = 0;
                List<String> samples = new ArrayList<>();
                java.util.Set<String> diffCols = new java.util.LinkedHashSet<>();
                int nc = tp.srcCols.length;
                for (String[] r : ranges) {
                    if (ctx.cancel) throw new SQLException("사용자 요청으로 중단");
                    boolean keyed = r[0] != null || r[1] != null;
                    long[] sa = new long[nc], ta = new long[nc];
                    long before = missing + extra;
                    Map<String, long[]> sm = hashes(sc, tp.selectSql + cond(tp.where, tp.keySrc, r[0] != null, r[1] != null), keyed ? r : null, tp, true, sa);
                    Map<String, long[]> tm = hashes(tc, "SELECT " + tgtList(p, tp) + " FROM " + tp.tgtQn + (keyed ? cond(null, tp.keyTgt, r[0] != null, r[1] != null) : ""), keyed ? r : null, tp, false, ta);
                    for (Map.Entry<String, long[]> e : sm.entrySet()) {
                        long[] o = tm.remove(e.getKey());
                        compared += e.getValue()[1];
                        if (o == null) { missing += e.getValue()[1]; sample(samples, "타깃에 없음", e.getKey()); }
                        else if (o[0] != e.getValue()[0] || o[1] != e.getValue()[1]) { changed++; sample(samples, "값 다름", e.getKey()); }
                    }
                    for (Map.Entry<String, long[]> e : tm.entrySet()) { extra += e.getValue()[1]; sample(samples, "소스에 없음", e.getKey()); }
                    // 양쪽 행 구성이 같은 구간에서는 컬럼별 누적 해시로 어느 컬럼이 다른지 짚을 수 있다
                    if (missing + extra == before && tp.pkIdx.length > 0)
                        for (int i = 0; i < nc; i++) if (sa[i] != ta[i]) diffCols.add(tp.srcCols[i]);
                    live.set(compared);
                }
                boolean pass = missing == 0 && extra == 0 && changed == 0;
                ver(ctx, tid, "HASH", pass ? "PASS" : (changed == 0 && extra == 0 && missing <= rejected ? "REJECT" : "FAIL"), compared + "행 비교",
                    pass ? "전부 일치" : "타깃에 없음 " + missing + ", 값 다름 " + changed + ", 소스에 없음 " + extra,
                    samples.isEmpty() ? null : (diffCols.isEmpty() ? "" : "값이 다른 컬럼: " + String.join(", ", diffCols) + "\n") + String.join("\n", samples));
            }
            sc.rollback();
            tc.rollback();
            ok = true;
            Repo.u("UPDATE m_chunk SET status='DONE', ended=CURRENT_TIMESTAMP, src_rows=?, tgt_rows=? WHERE id=?", sCnt, tCnt, cid);
        } catch (Throwable e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            Repo.u("UPDATE m_chunk SET status='FAILED', ended=CURRENT_TIMESTAMP, err=? WHERE id=?", Values.clip(msg, 3900), cid);
            ver(ctx, tid, "COUNT", "FAIL", null, null, "검증을 수행하지 못했습니다: " + msg);
        } finally {
            ctx.inflight.remove(cid);
            if (ok) { ctx.src.give(sc); ctx.tgt.give(tc); }
            else { ctx.src.discard(sc); ctx.tgt.discard(tc); }
        }
    }

    private static String tgtList(Svc.Proj p, TP tp) {
        List<String> l = new ArrayList<>();
        for (String c : tp.tgtCols) l.add(p.td.q(c));
        return String.join(", ", l);
    }

    private static void sample(List<String> samples, String kind, String key) {
        if (samples.size() < 20) samples.add(kind + ": " + Values.clip(key.replace('\u0001', ','), 120));
    }

    private static boolean isNum(int t) {
        return t == Types.NUMERIC || t == Types.DECIMAL || t == Types.INTEGER || t == Types.BIGINT || t == Types.SMALLINT || t == Types.TINYINT || isFloat(t);
    }

    private static boolean isFloat(int t) { return t == Types.REAL || t == Types.FLOAT || t == Types.DOUBLE || t == 100 || t == 101; }

    private static BigDecimal[] sums(Connection c, String sql, int n) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            BigDecimal[] out = new BigDecimal[n];
            for (int i = 0; i < n; i++) {
                try {
                    Object v = rs.getObject(i + 1);
                    out[i] = v == null ? null : Values.dec(v);
                } catch (SQLException | RuntimeException e) {
                    out[i] = null;   // NaN, 무한대가 섞인 합계는 비교하지 않는다
                }
            }
            return out;
        } finally {
            if (!c.getAutoCommit()) c.rollback();
        }
    }

    /**
     * 키 → {행 해시, 건수}. 해시는 DB 함수가 아니라 프로그램 안에서 같은 정규화 규칙으로 계산한다.
     * 소스 쪽은 적재 때와 같은 변환 규칙을 적용한 뒤 타깃 타입으로 맞춰 비교한다.
     */
    private static Map<String, long[]> hashes(Connection c, String sql, String[] range, TP tp, boolean source, long[] colAgg) throws SQLException {
        Map<String, long[]> out = new HashMap<>();
        int n = tp.srcCols.length;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setFetchSize(5000);
            if (range != null) bindRange(ps, range[0], range[1]);
            try (ResultSet rs = ps.executeQuery()) {
                String[] row = new String[n];
                while (rs.next()) {
                    try {
                        for (int i = 0; i < n; i++) {
                            Object v = Values.read(rs, i + 1, source ? tp.srcTypes[i] : tp.tgtTypes[i]);
                            row[i] = Values.norm(Values.coerce(source ? Values.transform(tp.transforms[i], v) : v, tp.tgtTypes[i]));
                        }
                    } catch (RuntimeException e) {
                        continue;   // 변환할 수 없는 소스 행은 적재 때 격리된 행이다
                    }
                    long h = Values.rowHash(row);
                    String key;
                    if (tp.pkIdx.length == 0) key = Long.toHexString(h);
                    else {
                        StringBuilder sb = new StringBuilder();
                        for (int i : tp.pkIdx) sb.append(row[i]).append('\u0001');
                        key = sb.toString();
                    }
                    for (int i = 0; i < n; i++) colAgg[i] ^= Values.fnv(key, row[i]);
                    long[] cur = out.get(key);
                    if (cur == null) out.put(key, new long[] {h, 1});
                    else { cur[0] ^= h; cur[1]++; }
                }
            }
        } finally {
            if (!c.getAutoCommit()) c.rollback();
        }
        return out;
    }

    // ================= 후처리 =================
    private static void exec(Ctx ctx, Statement st, String sql) {
        try {
            st.execute(sql);
            ctx.log("OK", sql);
        } catch (SQLException e) {
            String m = String.valueOf(e.getMessage());
            boolean exists = m.toLowerCase().contains("already") || m.contains("ORA-00955") || m.contains("ORA-02260") || m.contains("이미");
            ctx.log(exists ? "WARN" : "ERROR", (exists ? "이미 있어 건너뜀: " : "실패: ") + sql + "  →  " + m);
        }
    }

    private static void post(Ctx ctx) throws Exception {
        Svc.Proj p = Svc.proj(ctx.projectId);
        List<Map<String, Object>> ddl = Svc.ddl(ctx.projectId);
        try (Connection tc = Dialect.connect(p.tgtConn); Statement st = tc.createStatement()) {
            tc.setAutoCommit(true);
            ctx.log("INFO", "PK와 인덱스를 만듭니다.");
            for (Map<String, Object> d : ddl) {
                if (ctx.cancel) return;
                for (Object sql : (List<?>) d.get("post")) exec(ctx, st, (String) sql);
            }
            ctx.log("INFO", "체크 제약을 만듭니다.");
            for (Map<String, Object> d : ddl) {
                if (ctx.cancel) return;
                for (Object sql : (List<?>) d.get("chk")) exec(ctx, st, (String) sql);
            }
            ctx.log("INFO", "FK를 만듭니다.");
            for (Map<String, Object> d : ddl) {
                if (ctx.cancel) return;
                for (Object sql : (List<?>) d.get("fk")) exec(ctx, st, (String) sql);
            }
            ctx.log("INFO", "identity 값을 실제 최대값에 맞춥니다.");
            for (Map<String, Object> c : Repo.q("SELECT t.tgt_table, c.tgt_col FROM m_cmap c JOIN m_tmap t ON t.id=c.tmap_id WHERE t.project_id=? AND t.selected=TRUE AND c.autoinc=TRUE AND c.included=TRUE", ctx.projectId)) {
                String tbl = s(c.get("tgt_table")), col = s(c.get("tgt_col"));
                try (ResultSet rs = st.executeQuery("SELECT MAX(" + p.td.q(col) + ") FROM " + p.tgtQn(tbl))) {
                    rs.next();
                    long max = rs.getLong(1);
                    String sql = p.td.identityReset(p.tgtSchema, tbl, col, max);
                    if (sql != null) exec(ctx, st, sql);
                } catch (SQLException e) {
                    ctx.log("ERROR", tbl + "." + col + " identity 재설정 실패: " + e.getMessage());
                }
            }
            try (Connection sc = Dialect.connect(p.srcConn)) {
                List<String[]> seqs = p.sd.sequences(sc, p.srcSchema);
                if (!seqs.isEmpty()) ctx.log("INFO", "시퀀스 " + seqs.size() + "개를 현재 값으로 옮깁니다.");
                for (String[] sq : seqs) {
                    List<String> stmts = p.td.createSequence(p.tgtQn(p.conv(sq[0])), sq[1], sq[2]);
                    if (stmts.isEmpty()) { ctx.log("WARN", "이 타깃 DB는 시퀀스 이관을 지원하지 않습니다: " + sq[0]); continue; }
                    for (String sql : stmts) exec(ctx, st, sql);
                }
            } catch (SQLException e) {
                ctx.log("ERROR", "시퀀스 목록을 읽지 못했습니다: " + e.getMessage());
            }
            ctx.log("INFO", "통계를 수집합니다.");
            for (Map<String, Object> d : ddl) {
                if (ctx.cancel) return;
                String sql = p.td.analyze(p.tgtQn(s(d.get("tgt_table"))));
                if (sql != null) exec(ctx, st, sql);
            }
        }
        long err = ctx.errors.get();
        Repo.u("UPDATE m_run SET note=? WHERE id=?", err == 0 ? "모든 후처리 완료" : "실패 " + err + "건", ctx.runId);
    }

    // ================= 상태 조회 =================
    public static Map<String, Object> status(long runId, long afterLogId) {
        Map<String, Object> run = Repo.one("SELECT * FROM m_run WHERE id=?", runId);
        if (run == null) throw new IllegalArgumentException("실행 이력을 찾을 수 없습니다");
        Ctx ctx = LIVE.get(runId);
        Map<Long, Map<String, Object>> tables = new LinkedHashMap<>();
        Map<Long, StringBuilder> grids = new HashMap<>();
        long rows = 0, rejects = 0, total = 0;
        for (Map<String, Object> ch : Repo.q(
            "SELECT c.id, c.tmap_id, c.chunk_no, c.status, c.src_rows, c.tgt_rows, c.rejects, c.err, t.src_table, t.tgt_table, t.src_rows AS total "
                + "FROM m_chunk c JOIN m_tmap t ON t.id=c.tmap_id WHERE c.run_id=? ORDER BY t.src_table, c.chunk_no", runId)) {
            long tid = l(ch.get("tmap_id"));
            Map<String, Object> t = tables.get(tid);
            if (t == null) {
                t = new LinkedHashMap<>();
                t.put("tmap_id", tid);
                t.put("src_table", ch.get("src_table"));
                t.put("tgt_table", ch.get("tgt_table"));
                t.put("total", l(ch.get("total")));
                t.put("rows", 0L);
                t.put("rejects", 0L);
                t.put("chunks", 0L);
                t.put("done", 0L);
                t.put("failed", 0L);
                t.put("running", 0L);
                tables.put(tid, t);
                grids.put(tid, new StringBuilder());
                total += l(ch.get("total"));
            }
            String st = s(ch.get("status"));
            long r = l(ch.get("tgt_rows"));
            if (st.equals("RUNNING") && ctx != null) {
                AtomicLong a = ctx.inflight.get(l(ch.get("id")));
                if (a != null) r = a.get();
            }
            t.put("rows", l(t.get("rows")) + r);
            t.put("rejects", l(t.get("rejects")) + l(ch.get("rejects")));
            t.put("chunks", l(t.get("chunks")) + 1);
            if (st.equals("DONE")) t.put("done", l(t.get("done")) + 1);
            if (st.equals("FAILED")) { t.put("failed", l(t.get("failed")) + 1); if (ch.get("err") != null) t.put("err", ch.get("err")); }
            if (st.equals("RUNNING")) t.put("running", l(t.get("running")) + 1);
            grids.get(tid).append(st.isEmpty() ? '?' : st.charAt(0) == 'R' && st.equals("READY") ? 'W' : st.charAt(0));
            rows += r;
            rejects += l(ch.get("rejects"));
        }
        for (Map.Entry<Long, Map<String, Object>> e : tables.entrySet()) e.getValue().put("grid", grids.get(e.getKey()).toString());
        Map<String, Object> out = new LinkedHashMap<>(run);
        out.put("live", ctx != null);
        out.put("rows", rows);
        out.put("rejects", rejects);
        out.put("total", total);
        out.put("tables", new ArrayList<>(tables.values()));
        out.put("logs", Repo.q("SELECT id, ts, lvl, msg FROM m_log WHERE run_id=? AND id>? ORDER BY id", runId, afterLogId));
        out.put("now", System.currentTimeMillis());
        return out;
    }
}
