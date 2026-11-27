package migstudio;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

/** DB 없이 전체 흐름을 확인할 수 있는 견본 데이터(인사·급여)와 프로젝트를 만든다. */
public final class Demo {
    private Demo() {}

    private static String url(String name) {
        return "jdbc:h2:file:" + Repo.dataDir().resolve(name).toString().replace('\\', '/');
    }

    private static final String[] SOURCE_DDL = {
        "DROP ALL OBJECTS",
        "CREATE SCHEMA HR",
        "CREATE TABLE HR.DEPT(DEPT_ID INTEGER PRIMARY KEY, DEPT_NM VARCHAR(60) NOT NULL, USE_YN CHAR(1) DEFAULT 'Y' NOT NULL, UPD_DT TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL)",
        "CREATE TABLE HR.EMP(EMP_ID BIGINT PRIMARY KEY, EMP_NM VARCHAR(40) NOT NULL, DEPT_ID INTEGER NOT NULL, HIRE_YMD NUMERIC(8) NOT NULL, RETIRE_YMD NUMERIC(8), "
            + "EMAIL VARCHAR(80), GRADE_CD CHAR(2), BASE_SALARY NUMERIC(12,2), MEMO VARCHAR(200), UPD_DT TIMESTAMP NOT NULL, "
            + "CONSTRAINT FK_EMP_DEPT FOREIGN KEY (DEPT_ID) REFERENCES HR.DEPT(DEPT_ID))",
        "CREATE INDEX HR.IX_EMP_DEPT ON HR.EMP(DEPT_ID)",
        "CREATE TABLE HR.PAY(PAY_ID BIGINT PRIMARY KEY, EMP_ID BIGINT NOT NULL, PAY_YM CHAR(6) NOT NULL, BASE_AMT NUMERIC(12,0) NOT NULL, ALLOW_AMT NUMERIC(12,0), "
            + "DED_AMT NUMERIC(12,0), NET_AMT NUMERIC(12,0), PAY_YMD NUMERIC(8), UPD_DT TIMESTAMP NOT NULL, "
            + "CONSTRAINT FK_PAY_EMP FOREIGN KEY (EMP_ID) REFERENCES HR.EMP(EMP_ID))",
        "CREATE UNIQUE INDEX HR.UX_PAY_EMP_YM ON HR.PAY(EMP_ID, PAY_YM)",
        "CREATE TABLE HR.COM_CODE(GRP_CD VARCHAR(10) NOT NULL, CD VARCHAR(10) NOT NULL, CD_NM VARCHAR(100), SORT_NO INTEGER, USE_YN CHAR(1), PRIMARY KEY(GRP_CD, CD))",
        "CREATE SEQUENCE HR.SEQ_PAY START WITH 400001",
        "ALTER TABLE HR.DEPT ADD CONSTRAINT CK_DEPT_USE CHECK (USE_YN IN ('Y', 'N'))",
        "ALTER TABLE HR.EMP ADD CONSTRAINT CK_EMP_GRADE CHECK (GRADE_CD IN ('G1', 'G2', 'G3', 'G4'))",
        "ALTER TABLE HR.EMP ADD CHECK (BASE_SALARY > 0)",
        "ALTER TABLE HR.PAY ADD CONSTRAINT CK_PAY_AMT CHECK (BASE_AMT >= 0 AND NET_AMT <= BASE_AMT + ALLOW_AMT)",
        "INSERT INTO HR.DEPT(DEPT_ID, DEPT_NM, USE_YN, UPD_DT) SELECT X, CASE MOD(X,5) WHEN 0 THEN '인사' WHEN 1 THEN '재무' WHEN 2 THEN '영업' WHEN 3 THEN '생산' ELSE '물류' END || X || '팀', "
            + "CASE WHEN MOD(X,9)=0 THEN 'N' ELSE 'Y' END, TIMESTAMP '2026-10-01 09:00:00' FROM SYSTEM_RANGE(1, 40)",
        "INSERT INTO HR.EMP SELECT X, '사원' || X, MOD(X,40)+1, CAST(FORMATDATETIME(DATEADD('DAY', MOD(X*37, 8000), DATE '2000-01-01'), 'yyyyMMdd') AS NUMERIC(8)), "
            + "CASE WHEN MOD(X,11)=0 THEN CAST(FORMATDATETIME(DATEADD('DAY', MOD(X*17, 700), DATE '2024-01-01'), 'yyyyMMdd') AS NUMERIC(8)) END, "
            + "CASE WHEN MOD(X,13)=0 THEN NULL ELSE 'emp' || X || '@example.co.kr' END, CASE MOD(X,4) WHEN 0 THEN 'G1' WHEN 1 THEN 'G2' WHEN 2 THEN 'G3' ELSE 'G4' END, "
            + "2800000 + MOD(X*7919, 4200000) + 0.50, CASE WHEN MOD(X,50)=0 THEN '파견 근무   ' WHEN MOD(X,333)=0 THEN '   ' ELSE NULL END, "
            + "DATEADD('SECOND', -MOD(X*131, 8000000), TIMESTAMP '2026-11-01 00:00:00') FROM SYSTEM_RANGE(1, 20000)",
        // 레거시에서 흔한 불량 날짜: 존재하지 않는 날짜와 0
        "UPDATE HR.EMP SET HIRE_YMD = 20230231 WHERE EMP_ID IN (777, 5678, 12021)",
        "UPDATE HR.EMP SET HIRE_YMD = 20211301 WHERE EMP_ID IN (1234, 18001)",
        "UPDATE HR.EMP SET HIRE_YMD = 0 WHERE EMP_ID IN (9999, 15000)",
        "INSERT INTO HR.PAY SELECT X, MOD(X-1, 20000)+1, FORMATDATETIME(DATEADD('MONTH', CAST((X-1)/20000 AS INT), DATE '2025-01-01'), 'yyyyMM'), "
            + "2500000 + MOD((MOD(X-1,20000)+1)*7919, 3000000), 150000 + MOD(X*31, 400000), 280000 + MOD(X*17, 350000), 0, "
            + "CAST(FORMATDATETIME(DATEADD('MONTH', CAST((X-1)/20000 AS INT), DATE '2025-01-25'), 'yyyyMMdd') AS NUMERIC(8)), "
            + "DATEADD('SECOND', -MOD(X*7, 8000000), TIMESTAMP '2026-11-01 00:00:00') FROM SYSTEM_RANGE(1, 400000)",
        "UPDATE HR.PAY SET NET_AMT = BASE_AMT + ALLOW_AMT - DED_AMT",
        "INSERT INTO HR.COM_CODE SELECT 'GRP' || CAST((X-1)/10 AS INT), 'C' || MOD(X-1,10), '코드명 ' || X, MOD(X-1,10)+1, CASE WHEN MOD(X,7)=0 THEN 'N' ELSE 'Y' END FROM SYSTEM_RANGE(1, 300)"
    };

    public static Map<String, Object> create() throws SQLException {
        Dialect h2 = Dialect.of("h2");
        try (Connection c = Dialect.connect(h2, url("demo_source"), "sa", ""); Statement st = c.createStatement()) {
            for (String sql : SOURCE_DDL) st.execute(sql);
        }
        try (Connection c = Dialect.connect(h2, url("demo_target"), "sa", ""); Statement st = c.createStatement()) {
            st.execute("DROP ALL OBJECTS");
        }
        for (Map<String, Object> old : Repo.q("SELECT id FROM m_project WHERE name LIKE '견본:%'")) Server.deleteProject(Svc.l(old.get("id")));
        Repo.u("DELETE FROM m_conn WHERE name LIKE '견본 %'");
        long src = Repo.ins("INSERT INTO m_conn(name, dialect, url, uname, pwd) VALUES (?,?,?,?,?)", "견본 소스 (인사·급여)", "h2", url("demo_source"), "sa", "");
        long tgt = Repo.ins("INSERT INTO m_conn(name, dialect, url, uname, pwd) VALUES (?,?,?,?,?)", "견본 타깃", "h2", url("demo_target"), "sa", "");
        long pid = Repo.ins("INSERT INTO m_project(name, src_conn, tgt_conn, src_schema, tgt_schema, table_filter, name_case, chunk_rows, par_n, batch_rows, fetch_rows, reject_limit) "
            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)", "견본: 인사·급여 이관", src, tgt, "HR", "HR", "", "UPPER", 20000, 4, 2000, 5000, 1000);
        Repo.ins("INSERT INTO m_rule(project_id, type_pat, col_pat, tgt_type, transform) VALUES (?,?,?,?,?)", pid, "NUMERIC(8)", "*_YMD", "DATE", "NUM8_TO_DATE");
        Repo.ins("INSERT INTO m_rule(project_id, type_pat, col_pat, tgt_type, transform) VALUES (?,?,?,?,?)", pid, "", "*_YN", "BOOLEAN", "YN_TO_BOOL");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project_id", pid);
        return out;
    }

    /** 증분 동기화를 확인할 수 있도록 소스에 변경을 만든다. */
    public static Map<String, Object> touch() throws SQLException {
        Map<String, Object> out = new LinkedHashMap<>();
        try (Connection c = Dialect.connect(Dialect.of("h2"), url("demo_source"), "sa", ""); Statement st = c.createStatement()) {
            int u = st.executeUpdate("UPDATE HR.PAY SET ALLOW_AMT = ALLOW_AMT + 10000, NET_AMT = NET_AMT + 10000, UPD_DT = CURRENT_TIMESTAMP WHERE MOD(PAY_ID, 997) = MOD(SECOND(CURRENT_TIMESTAMP), 997)");
            int i = st.executeUpdate("INSERT INTO HR.PAY SELECT NEXT VALUE FOR HR.SEQ_PAY, X, '202609', 3000000, 200000, 300000, 2900000, 20260925, CURRENT_TIMESTAMP "
                + "FROM SYSTEM_RANGE(1, 150) WHERE NOT EXISTS (SELECT 1 FROM HR.PAY P WHERE P.EMP_ID = X AND P.PAY_YM = '202609')");
            int e = st.executeUpdate("UPDATE HR.EMP SET BASE_SALARY = BASE_SALARY + 100000, UPD_DT = CURRENT_TIMESTAMP WHERE MOD(EMP_ID, 400) = 7");
            out.put("message", "급여 " + u + "건 수정, " + i + "건 추가, 사원 " + e + "건 수정");
        }
        return out;
    }
}
