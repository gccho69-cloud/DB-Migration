# MigStudio

이기종 데이터베이스 마이그레이션 도구. 소스와 타깃 DB를 골라 구조 수집부터 프로파일링, DDL 생성, 병렬 적재, 오류 행 격리, 정합성 검증, 증분 동기화, 후처리까지 한 화면 흐름으로 진행한다.

지원 DB: Oracle, PostgreSQL(AWS RDS·Aurora 포함), DB2 for i(AS/400), MySQL/MariaDB, SQL Server. 어느 것이든 소스나 타깃으로 고를 수 있다.

## 실행

JDK 17 이상이 설치돼 있어야 한다. 명령 프롬프트에서 `java -version`으로 확인한다.

저장소에서 소스를 받았다면 먼저 `build.bat`(macOS·Linux는 `./build.sh`)을 한 번 실행해 `migstudio.jar`를 만든다.

- Windows: `run.bat`을 더블클릭
- macOS·Linux: `./run.sh`

검은 창이 뜨고 브라우저가 <http://localhost:8787> 로 자동으로 열린다. 이 프로그램은 PC에서 직접 도는 서버라서 **그 창이 떠 있는 동안에만 주소에 접속된다.** 창을 닫으면 "연결할 수 없음"이 나온다. Java가 없거나 버전이 낮으면 창에 원인이 표시된다. 옵션은 `--port 8787`, `--host 127.0.0.1`, `--data data`, `--no-open`(브라우저 자동 열기 끔)이다.

처음에는 화면 오른쪽 위의 "견본 프로젝트 만들기"를 누르면 DB 없이 전체 흐름을 볼 수 있다. 인사·급여 견본 데이터 42만 건이 만들어지고, 불량 날짜 7건이 섞여 있어 격리와 검증 화면까지 확인된다.

## JDBC 드라이버

`drivers` 폴더에 jar 파일을 넣으면 재시작 없이 인식한다. PostgreSQL 드라이버는 들어 있다.

| DB | 넣을 파일 | 받는 곳 |
|---|---|---|
| Oracle | ojdbc11.jar | Oracle JDBC 다운로드 페이지 또는 Maven Central `com.oracle.database.jdbc:ojdbc11` |
| PostgreSQL | postgresql-42.x.jar | 포함됨 |
| DB2 for i | jt400.jar | JTOpen (Maven Central `net.sf.jt400:jt400`) |
| MySQL / MariaDB | mysql-connector-j-x.x.jar | Maven Central `com.mysql:mysql-connector-j` |
| SQL Server | mssql-jdbc-x.x.jre11.jar | Maven Central `com.microsoft.sqlserver:mssql-jdbc` |

AWS RDS PostgreSQL 접속 URL 예: `jdbc:postgresql://mydb.xxxx.ap-northeast-2.rds.amazonaws.com:5432/hrdb?sslmode=require`

## 진행 순서

1. **구조 수집·매핑** — 소스의 테이블, 컬럼, PK, 인덱스, FK, 체크 제약을 읽고 타깃 타입으로 변환한다. 타깃 이름, 타입, 변환 규칙을 컬럼 단위로 고칠 수 있다.
2. **프로파일링** — 컬럼별 NULL 비율, 고유값 수, 최소·최대, 최대 길이, 공백만 있는 값, 후행 공백, NUL 문자를 조사하고 조치가 필요한 항목을 보여 준다.
3. **타깃 테이블 생성** — 테이블 본체만 먼저 만든다. PK, 인덱스, 체크 제약, FK는 적재 뒤로 미룬다.
4. **전체 적재** — 정수형 키 범위로 구간을 나눠 병렬로 옮긴다. 구간별 상태와 처리 속도가 표시된다.
5. **격리 행** — 적재하지 못한 행을 원인별로 집계한다.
6. **검증** — 건수, 숫자 컬럼 합계, 행 단위 해시의 세 단계로 대조한다.
7. **증분 동기화** — 변경 기준 컬럼(수정 일시나 증가 번호)으로 바뀐 행만 다시 옮긴다.
8. **후처리** — PK, 인덱스, 체크 제약, FK, 자동 증가 값 재설정, 시퀀스, 통계 수집.

## 동작 방식

**타입 변환.** 소스 타입 → 표준 타입 → 타깃 타입의 두 단계로 바꾼다. 제품 조합이 늘어도 규칙이 곱으로 늘지 않는다. Oracle에서 PostgreSQL로 갈 때의 기본 변환은 다음과 같다.

| Oracle | PostgreSQL | 비고 |
|---|---|---|
| NUMBER(p,0), p ≤ 4 / 9 / 18 | smallint / integer / bigint | 그보다 크면 numeric(p,0) |
| NUMBER(p,s) | numeric(p,s) | |
| NUMBER (정밀도 없음) | numeric | 프로파일링에서 실제 범위를 보고 좁힌다 |
| DATE | timestamp(0) | Oracle DATE는 시분초를 가진다 |
| TIMESTAMP(n) / WITH TIME ZONE | timestamp(n) / timestamptz(n) | |
| VARCHAR2(n), NVARCHAR2(n) | varchar(n) | |
| CHAR(n) | char(n) | |
| CLOB, NCLOB, LONG | text | |
| BLOB, RAW, LONG RAW | bytea | |
| FLOAT, BINARY_DOUBLE / BINARY_FLOAT | double precision / real | |
| XMLTYPE | xml | |

기본 변환을 바꾸려면 매핑 화면의 "타입·변환 규칙"에 규칙을 넣는다. 예: 소스 타입 `NUMBER(1)` → `boolean`, 컬럼명 `*_YMD` → `date` + `NUM8_TO_DATE`.

**변환 규칙.** `TRIM`, `RTRIM`, `TRIM_TO_NULL`, `EMPTY_TO_NULL`, `STRIP_NUL`, `UPPER`, `LOWER`, `NUM8_TO_DATE`(불량 날짜는 격리), `NUM8_TO_DATE_NULL`(불량 날짜는 NULL), `YN_TO_BOOL`, `MASK`, `HASH`. 쉼표로 이어 쓰면 순서대로 적용된다.

**구간 적재와 재시작.** 구간 하나가 트랜잭션 하나다. 구간을 시작할 때 타깃의 해당 키 범위를 먼저 지우므로 같은 구간을 몇 번 돌려도 결과가 같다. 실패했을 때는 실행 화면의 "미완료 구간만 다시 실행"을 누른다. 정수형 단일 키가 없는 테이블은 한 구간으로 적재한다.

**PostgreSQL COPY 적재.** 타깃이 PostgreSQL이면 구간 하나를 `COPY ... FROM STDIN (FORMAT csv)` 한 번으로 넣는다. COPY는 한 행만 제약에 걸려도 전체가 실패하므로, 거부된 구간은 세이브포인트로 되돌린 뒤 아래의 배치 INSERT 경로로 다시 넣어 불량 행을 가려낸다. 실행 로그에 전환된 구간이 표시된다. 프로젝트 설정에서 배치 INSERT로 바꿀 수 있다. 증분 동기화는 항상 배치 INSERT를 쓴다.

같은 PC에 소스·타깃 PostgreSQL을 함께 둔 2코어 환경에서 400만 건(10개 컬럼)을 병렬 2로 넣었을 때 배치 INSERT 31초, COPY 25초였다. 드라이버의 다중 VALUES 재작성이 이미 켜져 있어 차이가 크지 않았다. 네트워크 왕복 비용이 큰 원격 RDS에서는 차이가 달라질 수 있으니 실제 환경에서 두 방식을 재 보고 고른다.

**체크 제약.** 소스 카탈로그에서 조건식을 읽어 컬럼 이름만 타깃 이름으로 바꿔 옮긴다. NOT NULL은 컬럼 정의로 이미 옮기므로 제외한다. 제외한 컬럼이나 변환 규칙이 걸린 컬럼을 참조하는 제약은 만들지 않고 DDL 화면에 사유를 표시한다(예: `USE_YN IN ('Y','N')`인데 그 컬럼을 boolean으로 바꾼 경우). 조건식 안의 함수는 번역하지 않는다. `SYSDATE`, `NVL`, `DECODE` 같은 제품 고유 함수가 있으면 참고 항목으로 표시하고, 후처리에서 실패하면 식을 손으로 고쳐야 한다.

**날짜.** 날짜와 일시는 java.time 타입으로 읽고 쓴다. 예전 방식(java.sql.Date)은 1582년 이전 날짜를 율리우스력으로 바꿔 `0001-01-01` 같은 값이 이틀 어긋난다. 드라이버가 java.time을 지원하지 않으면 예전 방식으로 돌아가므로, 그런 값이 있는 테이블은 검증 결과를 확인한다.

**오류 행 격리.** 배치가 실패하면 세이브포인트로 되돌리고 배치를 반씩 나눠 다시 넣어 불량 행만 골라낸다. 테이블당 격리 한도를 넘으면 그 구간을 실패로 처리한다. 개별 불량이 아니라 규칙 문제일 가능성이 높기 때문이다.

**검증.** 행 해시는 DB 함수가 아니라 프로그램 안에서 계산한다. 소스 행에 적재 때와 같은 변환을 적용한 뒤 양쪽 값을 같은 규칙으로 정규화한다(후행 공백 제거, 소수 뒤 0 제거, 빈 문자열과 NULL 동일 취급). 정수형 키가 없는 테이블은 100만 건을 넘으면 행 해시를 생략한다.

**증분 동기화.** 전체 적재를 시작할 때 변경 기준 컬럼의 최대값을 기준 지점으로 기록한다. 이후 실행에서는 그보다 큰 행을 읽어 PK 기준으로 지우고 다시 넣는다. PK가 있어야 하고, 소스에서 삭제된 행은 반영되지 않는다.

## 확인된 범위와 한계

- H2 → H2, H2 → PostgreSQL 16 경로에서 전체 흐름(수집, 프로파일링, DDL, 적재, 격리, 재시작, 검증, 증분, 후처리)을 실행해 확인했다. PostgreSQL → PostgreSQL 경로에서는 400만 건으로 수집, DDL, 적재, 검증, 후처리를 확인했다. COPY 경로는 따옴표, 쉼표, 줄바꿈, 역슬래시, 빈 문자열과 NULL, 이진 데이터, NaN, 0001-01-01을 넣어 행 해시 일치를 확인했다.
- **Oracle, DB2 for i, MySQL, SQL Server 어댑터는 실제 DB에 접속해 시험하지 못했다.** 구조 수집은 JDBC 표준 메타데이터 API를 쓰지만 체크 제약은 제품별 카탈로그(Oracle `ALL_CONSTRAINTS`, DB2 for i `QSYS2.SYSCHKCST`)를 조회하며 이 조회문도 실행해 보지 못했다. 첫 접속 때 구조 수집 결과와 생성된 DDL을 반드시 눈으로 확인해야 한다. 문제가 생기면 `Dialect.java`의 해당 클래스만 고치면 된다.
- 뷰, 프로시저, 함수, 트리거, 파티션 정의, 함수 기반 인덱스는 옮기지 않는다. PL/SQL을 PL/pgSQL로 바꾸는 일은 이 도구의 범위 밖이다.
- 컬럼 기본값은 숫자·문자 상수와 현재 일시만 옮긴다. 나머지는 DDL 화면에 참고 항목으로 표시한다.
- LOB은 한 건을 통째로 메모리에 올린다. 수백 MB짜리 LOB이 있는 테이블은 배치 크기를 줄여야 한다.
- COPY는 PostgreSQL 타깃에서만 쓴다. 다른 타깃은 JDBC 배치 INSERT다.
- 로그·저널 기반 CDC는 없다. 증분은 변경 기준 컬럼 방식뿐이다.

## 보안

- 기본값은 이 PC(127.0.0.1)에서만 접속된다. `--host 0.0.0.0`으로 열면 인증 없이 누구나 접근하므로 신뢰할 수 있는 망에서만 쓴다.
- DB 비밀번호는 AES-GCM으로 암호화해 `data/repo.mv.db`에 저장한다. 키는 `data/secret.key`다. `data` 폴더를 통째로 넘기면 복호화할 수 있으니 폴더 권한을 관리한다.
- 격리 행 목록에는 실제 데이터 값이 들어 있다. 개인정보가 있는 테이블이면 `data` 폴더도 같은 등급으로 다룬다.

## 폴더 구성

```
migstudio.jar      실행 파일
lib/               내장 저장소(H2)
drivers/           JDBC 드라이버를 넣는 곳
web/               화면(HTML, CSS, JS). 고치면 새로 고침만으로 반영된다
src/migstudio/     소스
data/              실행하면 생긴다. 연결, 매핑, 실행 이력, 격리 행
build.bat, build.sh, run.bat, run.sh
```

## 소스 구성

| 파일 | 역할 |
|---|---|
| `Server.java` | 내장 HTTP 서버와 REST API |
| `Dialect.java` | DB별 어댑터: 타입 변환, 식별자 인용, 제품별 SQL, 드라이버 로딩 |
| `Meta.java` | JDBC 메타데이터로 테이블·컬럼·PK·인덱스·FK 수집 |
| `Svc.java` | 구조 수집, 타입 규칙, 프로파일링, DDL 생성 |
| `Engine.java` | 구간 계획, 병렬 적재, 재시작, 격리, 증분, 검증, 후처리 |
| `Values.java` | 값 읽기, 변환 규칙, 타깃 타입 바인딩, 검증용 정규화 |
| `Repo.java` | 제어 정보 저장소(연결, 매핑, 실행·구간·격리·검증 이력) |
| `Demo.java` | 견본 데이터 |

외부 라이브러리는 H2 하나뿐이고 빌드 도구 없이 `build.bat` 또는 `build.sh`로 빌드한다.

새 DB를 추가하려면 `Dialect`를 상속한 클래스를 만들고 `toCanon`(소스 타입 → 표준 타입)과 `render`(표준 타입 → 타깃 타입)를 구현한 뒤 `Dialect.ALL` 목록에 넣는다.
