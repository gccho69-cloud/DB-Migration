package migstudio;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static migstudio.Svc.l;
import static migstudio.Svc.s;

/** 내장 HTTP 서버와 REST API. */
public final class Server {
    private Server() {}

    public static void main(String[] args) throws Exception {
        int port = 8787;
        String host = "127.0.0.1";
        String data = "data";
        boolean open = true;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--no-open")) open = false;
            if (i == args.length - 1) break;
            if (args[i].equals("--port")) port = Integer.parseInt(args[i + 1]);
            if (args[i].equals("--host")) host = args[i + 1];
            if (args[i].equals("--data")) data = args[i + 1];
        }
        HttpServer srv;
        try {
            srv = HttpServer.create(new InetSocketAddress(host, port), 0);
        } catch (java.net.BindException e) {
            System.out.println("[오류] 포트 " + port + "을(를) 다른 프로그램이 쓰고 있습니다. MigStudio가 이미 떠 있는지 확인하거나 --port 로 다른 포트를 지정하십시오.");
            System.exit(2);
            return;
        }
        Repo.init(Path.of(data));
        srv.setExecutor(Executors.newFixedThreadPool(16));
        srv.createContext("/", Server::handle);
        srv.start();
        String url = "http://" + (host.equals("0.0.0.0") || host.equals("127.0.0.1") ? "localhost" : host) + ":" + port;
        System.out.println("MigStudio 실행 중: " + url);
        System.out.println("이 창을 닫거나 Ctrl+C 를 누르면 종료됩니다.");
        if (open) {
            try {
                java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
            } catch (Throwable e) {
                System.out.println("브라우저를 자동으로 열지 못했습니다. 주소창에 " + url + " 을 직접 입력하십시오.");
            }
        }
    }

    private static void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        try {
            if (!path.startsWith("/api/")) { serveStatic(ex, path); return; }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> query = new LinkedHashMap<>();
            String rq = ex.getRequestURI().getRawQuery();
            if (rq != null) for (String kv : rq.split("&")) {
                int i = kv.indexOf('=');
                if (i > 0) query.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
            }
            Object res = route(ex.getRequestMethod(), path.substring(5).split("/"), Json.obj(body), query);
            send(ex, 200, "application/json; charset=utf-8", Json.str(res == null ? Map.of("ok", true) : res).getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException | IllegalStateException | SQLException e) {
            send(ex, 400, "application/json; charset=utf-8", Json.str(Map.of("error", String.valueOf(e.getMessage()))).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable e) {
            e.printStackTrace();
            send(ex, 500, "application/json; charset=utf-8", Json.str(Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage())).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void send(HttpExchange ex, int code, String type, byte[] b) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static void serveStatic(HttpExchange ex, String path) throws IOException {
        if (path.equals("/")) path = "/index.html";
        if (path.contains("..")) { send(ex, 404, "text/plain", new byte[0]); return; }
        byte[] b = null;
        Path fs = Path.of("web" + path);
        if (Files.isRegularFile(fs)) b = Files.readAllBytes(fs);
        else try (InputStream in = Server.class.getResourceAsStream("/web" + path)) {
            if (in != null) b = in.readAllBytes();
        }
        if (b == null) { send(ex, 404, "text/plain; charset=utf-8", "찾을 수 없습니다".getBytes(StandardCharsets.UTF_8)); return; }
        String type = path.endsWith(".html") ? "text/html; charset=utf-8" : path.endsWith(".css") ? "text/css; charset=utf-8"
            : path.endsWith(".js") ? "application/javascript; charset=utf-8" : path.endsWith(".svg") ? "image/svg+xml" : "application/octet-stream";
        send(ex, 200, type, b);
    }

    private static long id(String[] p, int i) {
        try { return Long.parseLong(p[i]); } catch (RuntimeException e) { throw new IllegalArgumentException("잘못된 요청 경로입니다"); }
    }

    private static String req(Map<String, Object> b, String k, String label) {
        String v = s(b.get(k)).trim();
        if (v.isEmpty()) throw new IllegalArgumentException(label + "을(를) 입력하십시오");
        return v;
    }

    private static int num(Map<String, Object> b, String k, int dflt, int min, int max) {
        Object v = b.get(k);
        if (v == null || s(v).isBlank()) return dflt;
        int n = v instanceof Number x ? x.intValue() : Integer.parseInt(s(v).trim());
        return Math.max(min, Math.min(max, n));
    }

    private static Object route(String m, String[] p, Map<String, Object> body, Map<String, String> q) throws Exception {
        String r = p.length > 0 ? p[0] : "";
        boolean get = m.equals("GET"), post = m.equals("POST"), del = m.equals("DELETE");
        switch (r) {
            case "meta": {
                List<Map<String, Object>> ds = new ArrayList<>();
                for (Dialect d : Dialect.ALL.values()) {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("id", d.id);
                    x.put("label", d.label);
                    x.put("url_hint", d.urlHint);
                    x.put("driver_hint", d.driverHint);
                    x.put("driver_ok", Dialect.driverAvailable(d));
                    x.put("name_case", d.defaultCase());
                    ds.add(x);
                }
                return Map.of("dialects", ds, "transforms", Values.TRANSFORMS);
            }
            case "connections": {
                if (p.length == 1 && get) return Repo.q("SELECT id, name, dialect, url, uname, created FROM m_conn ORDER BY id");
                if (p.length == 2 && p[1].equals("test") && post) return testConn(body);
                if (p.length == 1 && post) {
                    String name = req(body, "name", "연결 이름"), dialect = req(body, "dialect", "DB 종류"), url = req(body, "url", "접속 URL");
                    Dialect.of(dialect);
                    long cid = l(body.get("id"));
                    if (cid > 0) {
                        Repo.u("UPDATE m_conn SET name=?, dialect=?, url=?, uname=? WHERE id=?", name, dialect, url, s(body.get("uname")), cid);
                        if (!s(body.get("pwd")).isEmpty()) Repo.u("UPDATE m_conn SET pwd=? WHERE id=?", Repo.enc(s(body.get("pwd"))), cid);
                    } else cid = Repo.ins("INSERT INTO m_conn(name, dialect, url, uname, pwd) VALUES (?,?,?,?,?)", name, dialect, url, s(body.get("uname")), Repo.enc(s(body.get("pwd"))));
                    return Map.of("id", cid);
                }
                if (p.length == 2 && del) {
                    long cid = id(p, 1);
                    if (Repo.num("SELECT COUNT(*) FROM m_project WHERE src_conn=? OR tgt_conn=?", cid, cid) > 0)
                        throw new IllegalStateException("이 연결을 쓰는 프로젝트가 있어 삭제할 수 없습니다");
                    Repo.u("DELETE FROM m_conn WHERE id=?", cid);
                    return null;
                }
                if (p.length == 3 && p[2].equals("schemas") && get) {
                    long cid = id(p, 1);
                    try (Connection c = Dialect.connect(cid)) { return Meta.schemas(Dialect.ofConn(cid), c); }
                }
                break;
            }
            case "projects": {
                if (p.length == 1 && get)
                    return Repo.q("SELECT p.*, s.name AS src_name, s.dialect AS src_dialect, t.name AS tgt_name, t.dialect AS tgt_dialect FROM m_project p "
                        + "LEFT JOIN m_conn s ON s.id=p.src_conn LEFT JOIN m_conn t ON t.id=p.tgt_conn ORDER BY p.id DESC");
                if (p.length == 1 && post) return saveProject(body);
                long pid = id(p, 1);
                if (p.length == 2 && del) { deleteProject(pid); return null; }
                if (p.length == 2 && get) return overview(pid);
                String sub = p[2];
                switch (sub) {
                    case "tables":
                        if (get) return Repo.q("SELECT t.*, (SELECT COUNT(*) FROM m_cmap c WHERE c.tmap_id=t.id) AS cols, "
                            + "(SELECT COUNT(*) FROM m_profile f WHERE f.tmap_id=t.id AND f.warn<>'') AS warns, "
                            + "(SELECT COUNT(*) FROM m_cmap c WHERE c.tmap_id=t.id AND c.transform<>'NONE') AS transforms "
                            + "FROM m_tmap t WHERE t.project_id=? ORDER BY t.src_table", pid);
                        if (post && p.length == 4 && p[3].equals("select")) {
                            Repo.u("UPDATE m_tmap SET selected=? WHERE project_id=?", Svc.b(body.get("selected")), pid);
                            return null;
                        }
                        break;
                    case "rules":
                        if (get) return Repo.q("SELECT * FROM m_rule WHERE project_id=? ORDER BY id", pid);
                        if (post && p.length == 4 && p[3].equals("apply")) return Map.of("changed", Svc.reapplyRules(pid));
                        if (post) {
                            if (s(body.get("type_pat")).isBlank() && s(body.get("col_pat")).isBlank()) throw new IllegalArgumentException("소스 타입 패턴과 컬럼명 패턴 중 하나는 입력하십시오");
                            if (s(body.get("tgt_type")).isBlank() && s(body.get("transform")).isBlank()) throw new IllegalArgumentException("타깃 타입과 변환 규칙 중 하나는 입력하십시오");
                            return Map.of("id", Repo.ins("INSERT INTO m_rule(project_id, type_pat, col_pat, tgt_type, transform) VALUES (?,?,?,?,?)",
                                pid, s(body.get("type_pat")).trim(), s(body.get("col_pat")).trim(), s(body.get("tgt_type")).trim(), s(body.get("transform")).trim().toUpperCase()));
                        }
                        break;
                    case "profile":
                        if (get) return Repo.q("SELECT t.src_table, f.* FROM m_profile f JOIN m_tmap t ON t.id=f.tmap_id WHERE t.project_id=? AND f.warn<>'' ORDER BY t.src_table, f.id", pid);
                        break;
                    case "ddl":
                        if (get) return Svc.ddl(pid);
                        if (post && p.length == 4 && p[3].equals("execute")) {
                            if (Engine.busy(pid)) throw new IllegalStateException("실행 중인 작업이 끝난 뒤 다시 시도하십시오");
                            return Svc.execDdl(pid, Svc.b(body.get("drop")));
                        }
                        break;
                    case "runs":
                        if (get) return Repo.q("SELECT * FROM m_run WHERE project_id=? ORDER BY id DESC FETCH FIRST 100 ROWS ONLY", pid);
                        if (post) return Map.of("id", Engine.start(pid, req(body, "kind", "실행 종류")));
                        break;
                    case "rejects": {
                        long run = q.containsKey("run") ? Long.parseLong(q.get("run")) : Repo.num("SELECT COALESCE(MAX(run_id),0) FROM m_reject r JOIN m_tmap t ON t.id=r.tmap_id WHERE t.project_id=?", pid);
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("run_id", run);
                        out.put("summary", Repo.q("SELECT t.src_table, SUBSTRING(r.err, 1, 90) AS err, COUNT(*) AS cnt FROM m_reject r JOIN m_tmap t ON t.id=r.tmap_id "
                            + "WHERE r.run_id=? GROUP BY t.src_table, SUBSTRING(r.err, 1, 90) ORDER BY cnt DESC", run));
                        out.put("rows", Repo.q("SELECT r.id, t.src_table, r.chunk_no, r.key_val, r.row_json, r.err, r.ts FROM m_reject r JOIN m_tmap t ON t.id=r.tmap_id "
                            + "WHERE r.run_id=? ORDER BY r.id FETCH FIRST 500 ROWS ONLY", run));
                        out.put("total", Repo.num("SELECT COUNT(*) FROM m_reject WHERE run_id=?", run));
                        return out;
                    }
                    case "verify": {
                        long run = Repo.num("SELECT COALESCE(MAX(id),0) FROM m_run WHERE project_id=? AND kind='VERIFY'", pid);
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("run", Repo.one("SELECT * FROM m_run WHERE id=?", run));
                        out.put("rows", Repo.q("SELECT t.src_table, t.tgt_table, v.* FROM m_verify v JOIN m_tmap t ON t.id=v.tmap_id WHERE v.run_id=? ORDER BY t.src_table, v.id", run));
                        return out;
                    }
                    default:
                }
                break;
            }
            case "tables": {
                long tid = id(p, 1);
                if (get) {
                    Map<String, Object> t = Repo.one("SELECT * FROM m_tmap WHERE id=?", tid);
                    if (t == null) throw new IllegalArgumentException("테이블 매핑을 찾을 수 없습니다");
                    t.put("columns", Repo.q("SELECT c.*, f.total, f.nulls, f.distincts, f.minv, f.maxv, f.maxlen, f.warn FROM m_cmap c "
                        + "LEFT JOIN m_profile f ON f.tmap_id=c.tmap_id AND f.col=c.src_col WHERE c.tmap_id=? ORDER BY c.ord", tid));
                    t.put("indexes", Repo.q("SELECT * FROM m_idx WHERE tmap_id=? ORDER BY name", tid));
                    t.put("fks", Repo.q("SELECT * FROM m_fk WHERE tmap_id=? ORDER BY name", tid));
                    t.put("checks", Repo.q("SELECT * FROM m_chk WHERE tmap_id=? ORDER BY name", tid));
                    return t;
                }
                if (post) {
                    for (String k : List.of("tgt_table", "key_col", "incr_col", "where_clause"))
                        if (body.containsKey(k)) Repo.u("UPDATE m_tmap SET " + k + "=? WHERE id=?", s(body.get(k)).trim().isEmpty() && !k.equals("tgt_table") ? null : s(body.get(k)).trim(), tid);
                    if (body.containsKey("incr_col")) Repo.u("UPDATE m_tmap SET incr_last=NULL, incr_pending=NULL WHERE id=?", tid);
                    if (body.containsKey("selected")) Repo.u("UPDATE m_tmap SET selected=? WHERE id=?", Svc.b(body.get("selected")), tid);
                    return null;
                }
                break;
            }
            case "columns": {
                long cid = id(p, 1);
                if (post) {
                    for (String k : List.of("tgt_col", "tgt_type", "transform"))
                        if (body.containsKey(k)) {
                            String v = s(body.get(k)).trim();
                            if (k.equals("transform")) {
                                v = v.isEmpty() ? "NONE" : v.toUpperCase();
                                Values.transform(v, null);
                                for (String one : v.split("[,+]")) if (!one.isBlank() && !one.trim().equals("NONE") && !Values.TRANSFORMS.contains(one.trim())) throw new IllegalArgumentException("알 수 없는 변환 규칙: " + one.trim());
                            } else if (v.isEmpty()) throw new IllegalArgumentException("값을 비울 수 없습니다");
                            Repo.u("UPDATE m_cmap SET " + k + "=? WHERE id=?", v, cid);
                        }
                    if (body.containsKey("included")) Repo.u("UPDATE m_cmap SET included=? WHERE id=?", Svc.b(body.get("included")), cid);
                    return null;
                }
                break;
            }
            case "rules":
                if (del) { Repo.u("DELETE FROM m_rule WHERE id=?", id(p, 1)); return null; }
                break;
            case "runs": {
                long rid = id(p, 1);
                if (p.length == 2 && get) return Engine.status(rid, q.containsKey("after") ? Long.parseLong(q.get("after")) : 0);
                if (p.length == 3 && post && p[2].equals("cancel")) { Engine.cancel(rid); return null; }
                if (p.length == 3 && post && p[2].equals("retry")) { Engine.retry(rid); return null; }
                break;
            }
            case "demo":
                if (post && p.length == 1) return Demo.create();
                if (post && p.length == 2 && p[1].equals("touch")) return Demo.touch();
                break;
            default:
        }
        throw new IllegalArgumentException("지원하지 않는 요청입니다: " + m + " /api/" + String.join("/", p));
    }

    private static Object testConn(Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.currentTimeMillis();
        try {
            String pwd = s(body.get("pwd"));
            long cid = l(body.get("id"));
            if (pwd.isEmpty() && cid > 0) {
                Map<String, Object> saved = Repo.one("SELECT pwd FROM m_conn WHERE id=?", cid);
                if (saved != null) pwd = Repo.dec((String) saved.get("pwd"));
            }
            try (Connection c = Dialect.connect(Dialect.of(req(body, "dialect", "DB 종류")), req(body, "url", "접속 URL"), s(body.get("uname")), pwd)) {
                out.put("ok", true);
                out.put("product", c.getMetaData().getDatabaseProductName() + " " + c.getMetaData().getDatabaseProductVersion());
                out.put("ms", System.currentTimeMillis() - t0);
            }
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", String.valueOf(e.getMessage()));
        }
        return out;
    }

    private static Object saveProject(Map<String, Object> b) {
        String name = req(b, "name", "프로젝트 이름");
        long src = l(b.get("src_conn")), tgt = l(b.get("tgt_conn"));
        if (src == 0 || tgt == 0) throw new IllegalArgumentException("소스와 타깃 연결을 모두 고르십시오");
        if (src == tgt) throw new IllegalArgumentException("소스와 타깃이 같은 연결입니다");
        Dialect td = Dialect.ofConn(tgt);
        String nc = s(b.get("name_case")).isBlank() ? td.defaultCase() : s(b.get("name_case"));
        Object[] v = {name, src, tgt, req(b, "src_schema", "소스 스키마"), s(b.get("tgt_schema")).trim(), s(b.get("table_filter")).trim(), nc,
            num(b, "chunk_rows", 50000, 1000, 5_000_000), num(b, "par_n", 4, 1, 32), num(b, "batch_rows", 2000, 1, 50000),
            num(b, "fetch_rows", 5000, 10, 100000), num(b, "reject_limit", 1000, 0, 1_000_000), !Boolean.FALSE.equals(b.get("use_copy"))};
        long pid = l(b.get("id"));
        if (pid > 0) {
            Object[] w = java.util.Arrays.copyOf(v, v.length + 1);
            w[v.length] = pid;
            Repo.u("UPDATE m_project SET name=?, src_conn=?, tgt_conn=?, src_schema=?, tgt_schema=?, table_filter=?, name_case=?, chunk_rows=?, par_n=?, batch_rows=?, fetch_rows=?, reject_limit=?, use_copy=? WHERE id=?", w);
        } else {
            pid = Repo.ins("INSERT INTO m_project(name, src_conn, tgt_conn, src_schema, tgt_schema, table_filter, name_case, chunk_rows, par_n, batch_rows, fetch_rows, reject_limit, use_copy) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", v);
        }
        return Map.of("id", pid);
    }

    static void deleteProject(long pid) {
        if (Engine.busy(pid)) throw new IllegalStateException("실행 중인 작업이 있어 삭제할 수 없습니다");
        for (String t : List.of("m_chunk", "m_reject", "m_verify", "m_log"))
            Repo.u("DELETE FROM " + t + " WHERE run_id IN (SELECT id FROM m_run WHERE project_id=?)", pid);
        Repo.u("DELETE FROM m_run WHERE project_id=?", pid);
        Svc.deleteMappings(pid);
        Repo.u("DELETE FROM m_rule WHERE project_id=?", pid);
        Repo.u("DELETE FROM m_project WHERE id=?", pid);
    }

    /** 단계별 현재 상태. 화면 왼쪽 진행 표시와 개요 화면이 쓴다. */
    private static Object overview(long pid) {
        Map<String, Object> pr = Repo.one("SELECT p.*, s.name AS src_name, s.dialect AS src_dialect, s.url AS src_url, t.name AS tgt_name, t.dialect AS tgt_dialect, t.url AS tgt_url "
            + "FROM m_project p LEFT JOIN m_conn s ON s.id=p.src_conn LEFT JOIN m_conn t ON t.id=p.tgt_conn WHERE p.id=?", pid);
        if (pr == null) throw new IllegalArgumentException("프로젝트를 찾을 수 없습니다");
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("project", pr);
        o.put("src_label", Dialect.of(s(pr.get("src_dialect"))).label);
        o.put("tgt_label", Dialect.of(s(pr.get("tgt_dialect"))).label);
        long tables = Repo.num("SELECT COUNT(*) FROM m_tmap WHERE project_id=?", pid);
        long selected = Repo.num("SELECT COUNT(*) FROM m_tmap WHERE project_id=? AND selected=TRUE", pid);
        o.put("tables", tables);
        o.put("selected", selected);
        o.put("columns", Repo.num("SELECT COUNT(*) FROM m_cmap c JOIN m_tmap t ON t.id=c.tmap_id WHERE t.project_id=? AND t.selected=TRUE", pid));
        o.put("src_rows", Repo.num("SELECT COALESCE(SUM(src_rows),0) FROM m_tmap WHERE project_id=? AND selected=TRUE", pid));
        o.put("profiled", Repo.num("SELECT COUNT(*) FROM m_tmap WHERE project_id=? AND selected=TRUE AND profiled IS NOT NULL", pid));
        o.put("warns", Repo.num("SELECT COUNT(*) FROM m_profile f JOIN m_tmap t ON t.id=f.tmap_id WHERE t.project_id=? AND f.warn<>''", pid));
        o.put("ddl_created", Repo.num("SELECT COUNT(*) FROM m_tmap WHERE project_id=? AND selected=TRUE AND ddl_state IN ('CREATED','EXISTS')", pid));
        o.put("ddl_error", Repo.num("SELECT COUNT(*) FROM m_tmap WHERE project_id=? AND selected=TRUE AND ddl_state LIKE 'ERROR%'", pid));
        o.put("incr_tables", Repo.num("SELECT COUNT(*) FROM m_tmap WHERE project_id=? AND selected=TRUE AND incr_col IS NOT NULL AND incr_col<>''", pid));
        Map<String, Object> last = new LinkedHashMap<>();
        for (String k : List.of("SCAN", "PROFILE", "FULL", "INCR", "VERIFY", "POST"))
            last.put(k, Repo.one("SELECT * FROM m_run WHERE project_id=? AND kind=? ORDER BY id DESC FETCH FIRST 1 ROWS ONLY", pid, k));
        o.put("last", last);
        Map<String, Object> full = l2(last.get("FULL"));
        if (full != null) {
            long rid = l(full.get("id"));
            o.put("loaded_rows", Repo.num("SELECT COALESCE(SUM(tgt_rows),0) FROM m_chunk WHERE run_id=? AND status='DONE'", rid));
            o.put("reject_rows", Repo.num("SELECT COUNT(*) FROM m_reject WHERE run_id=?", rid));
            o.put("chunks", Repo.num("SELECT COUNT(*) FROM m_chunk WHERE run_id=?", rid));
            o.put("chunks_done", Repo.num("SELECT COUNT(*) FROM m_chunk WHERE run_id=? AND status='DONE'", rid));
        }
        Map<String, Object> ver = l2(last.get("VERIFY"));
        if (ver != null) {
            long rid = l(ver.get("id"));
            o.put("verify_pass", Repo.num("SELECT COUNT(DISTINCT tmap_id) FROM m_verify v WHERE run_id=? AND NOT EXISTS (SELECT 1 FROM m_verify x WHERE x.run_id=v.run_id AND x.tmap_id=v.tmap_id AND x.status IN ('FAIL','REJECT'))", rid));
            o.put("verify_fail", Repo.num("SELECT COUNT(DISTINCT tmap_id) FROM m_verify WHERE run_id=? AND status='FAIL'", rid));
            o.put("verify_reject", Repo.num("SELECT COUNT(DISTINCT tmap_id) FROM m_verify v WHERE run_id=? AND status='REJECT' AND NOT EXISTS (SELECT 1 FROM m_verify x WHERE x.run_id=v.run_id AND x.tmap_id=v.tmap_id AND x.status='FAIL')", rid));
        }
        o.put("busy", Engine.busy(pid));
        o.put("running", Repo.one("SELECT * FROM m_run WHERE project_id=? AND status IN ('RUNNING','PLANNING') ORDER BY id DESC FETCH FIRST 1 ROWS ONLY", pid));
        return o;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> l2(Object o) { return o instanceof Map ? (Map<String, Object>) o : null; }
}
