# PennaTicket - 공연 좌석 예매 시스템

레거시 Spring(3~4) 경험을 바탕으로 최신 자바/스프링 스택을 익히기 위한 프로젝트.

## 기술 스택
- Java 21 (Gradle toolchain이 자동으로 내려받음)
- Spring Boot 4.1 / Spring Framework 7 / Spring Security 7
- Spring Data JPA (Hibernate 7) + PostgreSQL 17, Flyway
- PostgreSQL (운영 `ticketing`, 테스트 `ticketing_test`)
- Redis 8 (분산 락)
- Kafka 4.3 (Docker, KRaft 단일 노드). 예매 이벤트 → 알림
- Gradle 9 (Kotlin DSL)

## Docker Compose로 실행

앱, PostgreSQL 17, Redis 8, Kafka 4.3.1을 한 PC에서 실행한다. 브라우저만 쓰는 PC에는 Docker나 JDK를 설치할 필요가 없다.
Docker 호스트에서 Linux 컨테이너를 지원하는 Docker Engine과 Compose v2를 준비한다.

1. 저장소 루트에서 `.env.example`을 `.env`로 복사한다. Windows PowerShell에서는 `Copy-Item .env.example .env`를 사용한다.
2. `DB_PASSWORD`에 이 환경 전용 비밀번호를 넣는다. 로그인 유지가 필요하면 `JWT_SECRET`에도 별도의 임의 문자열(32바이트 이상)을 넣는다.
   `.env`는 Git과 이미지 빌드에서 제외한다. 기존 PC의 `config/`나 DB 파일은 자동으로 옮겨지지 않는다.
3. 같은 PC에서만 사용할 때는 `BIND_IP=127.0.0.1`을 유지한다.
   다른 PC에서 접속하려면 Docker 호스트의 사설 IPv4 주소를 넣는다. 예를 들어 호스트가 `192.168.0.55`라면
   `BIND_IP=192.168.0.55`로 설정하고 같은 네트워크의 브라우저에서 `http://192.168.0.55:8090`으로 접속한다.
   호스트 방화벽은 필요한 클라이언트에만 TCP `APP_PORT`를 허용한다. HTTP 개발 환경이므로 인터넷에 직접 공개하지 않는다.
4. Docker 호스트에서 아래 명령을 실행한다. 최초 빌드는 Gradle과 의존성을 내려받는다.

```sh
docker compose config --quiet
docker compose up -d --build --wait
docker compose ps
```

앱만 호스트에 포트를 공개한다. 기본 주소는 http://127.0.0.1:8090 이고 상태 확인 경로는 `/actuator/health`다.
DB와 Redis, Kafka가 준비된 후 앱이 시작되며 Flyway가 스키마와 샘플 공연을 생성한다.
기본값은 대기열 끔, 모의 결제다. `.env`에서 `QUEUE_ENABLED`, `QUEUE_CAPACITY`, 토스 테스트 설정을 바꾼 뒤
`docker compose up -d --wait`로 반영한다. DB 비밀번호는 볼륨 최초 생성 시 적용되므로 이후에는 DB 사용자 비밀번호도 함께 변경해야 한다.

- 로그 확인은 `docker compose logs --tail 100 app`을 사용한다.
- 중지는 `docker compose down`을 사용한다. PostgreSQL, Redis AOF, Kafka 데이터는 이름 있는 볼륨에 남는다.
- 소스 변경 후에는 `docker compose up -d --build --wait`로 다시 빌드한다.

### 기존 서버에 앱만 연결

PostgreSQL, Redis, Kafka가 이미 실행 중이면 `compose.external.yaml`을 사용한다.
별도 컨테이너나 데이터 볼륨을 생성하는 서비스는 앱 외에 없다. 호스트의 `.env`에서
`BIND_IP`, `DB_HOST`, `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD`, `REDIS_HOST`, `REDIS_PASSWORD`,
`KAFKA_BOOTSTRAP`(브로커 주소와 포트)을 지정한다. Docker Desktop 호스트에서 포트를 공개한 Redis는
`host.docker.internal`로 접근할 수 있다. Kafka가 광고하는 브로커 주소도 컨테이너에서 접근 가능해야 한다.

앱 기동 시 Flyway가 지정한 DB에 미적용 마이그레이션을 실행하고 Kafka 토픽을 준비한다.
DB 대상과 백업을 먼저 확인한다. 기존 앱이 같은 DB를 쓰고 있다면 중복 실행에 주의한다.

```sh
docker compose -f compose.external.yaml config --quiet
docker compose -f compose.external.yaml up -d --build --wait
docker compose -f compose.external.yaml ps
```

종료할 때는 `docker compose -f compose.external.yaml down`을 사용한다.
통합 테스트에는 아래 별도 프로젝트를 사용해 기존 서버의 데이터와 분리한다.

### Docker 통합 테스트

테스트는 별도 프로젝트 이름으로 실행한다. 동일한 소스에서 테스트용 이미지를 빌드하고
독립된 볼륨과 네트워크의 PostgreSQL `ticketing_test`, Redis, Kafka를 사용한다. 앱 포트를 열지 않고 모의 PG로 실행한다.
테스트가 실패해도 마지막 종료 명령을 실행한다. 보고서는 호스트의 `build/compose-reports/tests/test/index.html`에 남는다.

```sh
docker compose -p pennaticket-it --profile test run --build --rm tests
docker compose -p pennaticket-it --profile test down
```

## Docker 없이 실행
### 1. 필요한 서버
PostgreSQL, Redis, Kafka. 같은 PC(localhost)에 있으면 설정 없이 바로 뜬다. 다른 서버에 있으면 2번에서 주소를 지정한다.

DB는 최초 1회 `postgres` 슈퍼유저로 만든다. 테이블은 앱이 뜰 때 Flyway가 만든다.
```sql
CREATE ROLE ticketing LOGIN PASSWORD '비밀번호';
CREATE DATABASE ticketing OWNER ticketing;
CREATE DATABASE ticketing_test OWNER ticketing;
```

### 2. 서버 주소와 비밀번호 (저장소에 넣지 않음)
`config-example` 폴더를 `config`로 복사해서 값을 채운다. `config/`는 `.gitignore`에 있고, Spring Boot가 실행 위치의 `./config/`를 자동으로 읽는다.
```bash
cp -r config-example config
```
- `config/application.properties`: DB/Redis/Kafka 주소, Redis 비밀번호, JWT 키
- `config/application-test.properties`: **테스트 DB 주소 (필수)**. `config/application.properties`가 테스트 설정보다 우선하기 때문에, 이 파일이 없으면 테스트가 운영 DB를 쓰게 된다. 그래서 `TestDatabaseGuard`가 DB 이름에 `test`가 없으면 테스트를 멈춘다.

DB 비밀번호는 `pgpass.conf`(Windows: `%APPDATA%\postgresql\pgpass.conf`)에 넣으면 JDBC 드라이버와 psql이 모두 읽는다.
```
DB서버주소:5432:*:ticketing:비밀번호
```
환경 변수(`DB_URL`, `REDIS_HOST`, `KAFKA_BOOTSTRAP`, `SPRING_DATASOURCE_PASSWORD` 등)로 줘도 된다.

### 3. 실행
Windows에서는 `run.bat`을 더블클릭하면 된다 (종료: 창에서 Ctrl+C). 명령으로 띄우려면:
```bash
./gradlew bootRun
```
이 프로젝트는 상시 운영하지 않고 **개발할 때만 띄운다.** 그래서 `TicketingDown`(앱 다운) 경보는 꺼 두었다.
JWT 키를 `config/application.properties`의 `ticketing.jwt.secret`에 고정해 두면 재시작해도 로그인이 유지된다.

```bash
curl http://localhost:8090/api/performances
curl http://localhost:8090/api/performances/1/seats
curl -X POST http://localhost:8090/api/reservations -H "Authorization: Bearer {accessToken}" -H "Content-Type: application/json" -d '{"seatId":1}'
```

테스트: `./gradlew test` (`ticketing_test` DB 사용)

### 브라우저에서 예매하기

앱을 시작한 뒤 [Penna Ticket](http://localhost:8090/)을 연다. Spring Boot가 HTML, CSS, JavaScript와
무대 일러스트를 직접 제공한다. 실행에 Node.js나 별도 프론트엔드 빌드는 필요 없다.

1. **공연 목록**에서 공연을 고르고 등급별 잔여석과 가격을 확인한다. 좌석은 한 번에 하나씩 선택한다.
2. **로그인**에서 가입하거나 로그인한 뒤 **예매하기**를 누른다. 대기열이 켜져 있으면 5초마다 순번을 확인한다.
   대기 중에는 좌석이 확보되지 않는다. 입장 알림이 표시되면 좌석을 다시 확인하고 **예매하기**를 누른다.
3. **내 예매**에서 **모의 결제**를 선택하면 기본 모의 PG의 `tok_success`로 결제를 요청한다.
   **예매 취소**는 확인 후 진행된다. 환불 확인 중이거나 결제 응답이 늦으면 **새로고침**으로 상태를 확인한다.
4. **알림**에서 최근 20건을 확인한다. 비동기로 처리되므로 예매 직후에는 표시가 늦을 수 있다.

브라우저 탭의 `sessionStorage`에 토큰을 저장하고 인증이 만료되면 재발급한다. 공용 PC에서는 로그아웃한다.
공연과 좌석 현황은 공개되며 내 예매와 알림에는 인증이 필요하다. 기본 모의 PG와 토스페이먼츠 테스트 결제창을 지원한다.

#### 브라우저 통합 테스트

전용 DB `ticketing_load_test`와 로컬 Redis, Kafka, Microsoft Edge, Node.js 22를 준비한다.
Flyway 기본 공연 1번에 빈 좌석이 있어야 한다. 테스트 계정과 취소 이력은 DB에 남는다.

```bash
./gradlew bootRun --args="--server.address=127.0.0.1 --server.port=28090 --spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/ticketing_load_test --spring.http.serviceclient.payment.base-url=http://127.0.0.1:28090/mock-pg --ticketing.kafka.reservation-topic=reservation-ui --spring.kafka.consumer.group-id=ui-test --ticketing.reservation.queue.enabled=true --ticketing.reservation.queue.capacity=1"
```

다른 터미널에서 아래 명령을 실행한다. 위 설정에서 `queue.enabled=false`로 바꾸면 대기 없는 흐름도 검증한다.

```bash
npm install --prefix e2e --no-save --package-lock=false playwright-core@1.56.1
node e2e/booking.cjs
```

### 4. 회원가입, 로그인, 토큰
1. `POST /api/auth/signup` `{ "email", "password"(8~64자), "name" }`
2. `POST /api/auth/login` → `{ "accessToken": "eyJ...", "tokenType": "Bearer", "expiresIn": 1800, "refreshToken": "...", "refreshExpiresIn": 1209600 }`
3. 이후 요청 헤더에 `Authorization: Bearer {accessToken}`
4. 액세스 토큰이 만료되면(30분) `POST /api/auth/refresh` `{ "refreshToken" }` → 두 토큰을 모두 새로 받는다
5. 로그아웃: `POST /api/auth/logout` `{ "refreshToken" }`

4, 5번을 부를 때는 `Authorization` 헤더를 빼야 한다 (만료된 토큰이 들어 있으면 그것 때문에 401이 난다).

| 경로 | 권한 |
|---|---|
| `POST /api/auth/signup`, `login`, `refresh`, `logout`, `GET /api/performances/**`, Swagger | 누구나 |
| `/api/reservations/**`, `/api/members/me` | 로그인 |
| `/api/admin/**` | `ADMIN` |

- **JWT 서명 키**: 환경 변수 `JWT_SECRET`(32바이트 이상)으로 준다. 없으면 기동할 때마다 임의 키가 생겨 재시작 시 기존 토큰이 무효가 된다.
- **관리자 만들기**: 가입한 뒤 DB에서 권한을 올리고 **다시 로그인하거나 토큰을 재발급**받는다 (권한은 토큰 안에 들어 있어서 새 토큰부터 반영됨).
  ```sql
  UPDATE member SET role = 'ADMIN' WHERE email = '관리자이메일';
  ```

리프레시 토큰과 로그아웃 (`LoginSessionStore`, Redis):
- **회전(rotation)**: 재발급할 때마다 리프레시 토큰을 바꾼다. 비교와 교체는 Lua 스크립트로 한 번에 해서, 동시에 보내도 하나만 성공한다.
- **재사용 감지**: 이미 쓴 토큰이 다시 오면 도난으로 보고 그 로그인을 통째로 끊는다. 클라이언트는 재발급 요청을 동시에 여러 번 보내면 안 된다.
- **토큰 형식**: 리프레시 토큰은 `{세션 키}.{임의 값}`이고, 액세스 토큰에는 세션 키의 해시(`sid`)만 넣는다. 액세스 토큰이나 로그에서 `sid`를 본 사람이 아무 값이나 붙여 보내도 남의 로그인을 끊을 수 없다.
- **재발급 순서**: DB에서 회원을 먼저 읽고 토큰은 마지막에 바꾼다. DB가 잠깐 실패해도 같은 토큰으로 다시 시도할 수 있다.
- **로그아웃**: JWT는 취소할 수 없으므로, 로그아웃한 세션 id(`sid`)를 Redis에 적어 두고 매 요청에서 확인한다. JWT 검증이 만료 후 60초까지 받아 주므로, 기록은 액세스 토큰 유효 기간보다 2분 더 남긴다.
- Redis에는 토큰 원문 대신 SHA-256 해시만 저장한다. 만료된 세션은 TTL로 저절로 지워진다.
- **Redis가 꺼지면**: 이미 로그인한 사용자는 계속 쓸 수 있고, 로그인/재발급/로그아웃은 503이 난다. 그동안은 로그아웃한 액세스 토큰도 만료(최대 30분)까지 통과한다.

### 5. Swagger UI와 관리자 API
- Swagger UI: http://localhost:8090/swagger-ui.html
- 로그인 API로 받은 `accessToken`을 우측 상단 **Authorize**에 넣으면 보호된 API를 바로 호출할 수 있다.

```json
POST /api/admin/performances
{
  "title": "오페라의 유령",
  "venue": "샤롯데씨어터",
  "startAt": "2026-12-24T19:00:00",
  "sections": [
    { "section": "A", "grade": "VIP", "price": 190000, "seatCount": 10 },
    { "section": "B", "grade": "R",   "price": 160000, "seatCount": 20 }
  ]
}
```
Windows Git Bash의 curl로 한글 JSON을 보내면 인코딩이 깨져 400이 날 수 있다. UTF-8 파일로 저장해서 `--data-binary @파일`로 보내거나 Swagger UI를 쓴다.

### 6. 예매 → 결제 흐름
```
POST /api/reservations {seatId}                  → PENDING (좌석만 잡음)
POST /api/reservations/{id}/payment {paymentToken} → PG 승인 → CONFIRMED
DELETE /api/reservations/{id}                    → 204 취소 완료 / 202 환불 확인 대기
10분 안에 결제하지 않으면                           → 자동으로 CANCELLED, 좌석 반환, 알림
```
기본값은 이 앱 안의 **모의 PG**(`/mock-pg/**`)다. `PAYMENT_BASE_URL`은 모의 PG 주소 전용이다.

#### 토스페이먼츠 테스트 결제창

1. [개발자센터](https://developers.tosspayments.com/)에서 같은 상점의 **API 개별 연동** 테스트 키 한 쌍을 준비한다.
   결제위젯 키나 라이브 키는 사용할 수 없다. 시크릿 키는 서버에서만 관리한다.
2. 서버 환경 변수 `TOSS_ENABLED=true`, `TOSS_CLIENT_KEY`, `TOSS_SECRET_KEY`를 지정하거나 Git에서 제외된
   `config/application.properties`에 아래 항목을 설정하고 재시작한다. 모의 PG로 돌아가려면 활성화를 해제한다.

```properties
ticketing.toss.enabled=true
ticketing.toss.client-key=<test_ck_로 시작하는 클라이언트 키>
ticketing.toss.secret-key=<test_sk_로 시작하는 시크릿 키>
```

3. 좌석을 예매한 뒤 **내 예매 → 토스 테스트 결제 → 결제하기**를 누른다. 같은 탭에서 카드 인증을 마치고
   예매 확정 상태와 개발자센터 테스트 결제 내역을 확인한다. 예매 취소 후 양쪽에서 전액 취소 여부를 확인한다.
   테스트 전용 DB와 상점을 사용한다. 미처리 거래가 있으면 해당 상점 키와 설정을 유지한다.

로그인한 사용자의 `GET /api/reservations/payment-config`는 활성 여부와 공개 클라이언트 키만 반환한다.
`POST /api/reservations/{id}/toss/checkout`은 좌석 가격과 V13에서 추가한 주문 번호를 반환한다.
결제창 인증 후 `POST /api/reservations/{id}/toss/confirm`에 `paymentKey`, `orderId`, `amount`를 보낸다.
서버는 소유자와 결제 기한, 주문과 금액을 검증한다. 토스 활성 시 기존 모의 승인 경로를 차단한다.
인증만 마치고 브라우저를 닫으면 서버 승인이 진행되지 않는다.

승인 결과가 불명확하면 기존 대사 작업이 같은 주문을 조회한다. 처리 중이거나 부분 취소된 응답은 자동 확정하지 않는다.
전액 취소는 기존 DELETE 경로를 사용하며 환불 확인이 늦어지면 202로 응답한다.
지원 범위는 원화 카드 결제와 전액 환불이다. 실결제, 웹훅, 부분 취소, 가상계좌는 포함하지 않는다.

일반 Gradle 테스트는 외부 결제 없이 HTTP 요청과 응답을 검증한다. 브라우저 테스트 의존성을 설치한 뒤
`node e2e/toss.cjs`로 SDK와 API를 대체한 리다이렉트 테스트를 실행한다. 외부 상점 시험은 3번 절차로 별도 확인한다.
[결제창 연동 가이드](https://docs.tosspayments.com/guides/v2/payment-window/integration)와
[결제 API 명세](https://docs.tosspayments.com/reference)를 참고한다.

#### 모의 PG 테스트 토큰

| paymentToken | 모의 PG 동작 | 결과 |
|---|---|---|
| `tok_success` | 승인 | 200, CONFIRMED |
| `tok_flaky` | 첫 요청만 503 | 재시도 1번 후 200 |
| `tok_declined` | 400 카드 거절 | 재시도 없이 402 `PAYMENT_DECLINED` |
| `tok_timeout` | 응답 지연 | read-timeout(2s) × 3번 후 503 `PAYMENT_UNAVAILABLE` |
| `tok_lost_response` | 승인됐지만 응답이 늦음 | 503 `PAYMENT_UNAVAILABLE` → 대사로 CONFIRMED |

설계 포인트:
- **PG 호출은 DB 트랜잭션 밖에서** 한다 (`ReservationPaymentService`). 느린 외부 API가 DB 커넥션/락을 붙잡지 않게.
- **일시적 장애만 재시도** (타임아웃, 5xx). 4xx는 다시 보내도 같으니 재시도하지 않는다.
- **멱등성 키**(`Idempotency-Key: R-{예매id}`)를 보내서 재시도해도 중복 결제가 안 된다.
- 결제 승인 후 예매 확정에 실패하면 **PG 결제를 취소**한다 (보상 처리).

결제 시간 초과 자동 취소 (`ReservationExpirer`):
- 실행 시작 시점에서 `ticketing.reservation.payment-timeout`(기본 10분)을 뺀 기준 시각을 전체 배치에 사용한다.
- 한 번에 최대 100건씩 10배치를 확인한다. 20초가 지나면 새 조회나 취소를 시작하지 않고 진행 중인 DB 작업은 끝낸다.
  기본값에서 한 주기에 확인하는 상한은 1,000건이다. 잠금, 실패, DB 속도에 따라 실제 취소 건수는 줄어든다.
- 예매 시각과 ID 순으로 읽고, 다음 배치는 직전 배치의 마지막 (시각, ID) 이후부터 조회한다.
  취소로 대상이 줄어도 같은 시각의 예매를 빠뜨리지 않는다. 잠겨 있거나 실패한 건은 다음 주기에 처음부터 다시 확인한다.
- 조회와 취소를 분리해 **한 건씩 별도 트랜잭션**으로 취소한다. 한 건이 실패해도 다음 건을 처리한다.
- `FOR UPDATE SKIP LOCKED`로 잠근 뒤 아직 PENDING인지 다시 확인한다. 앱이 여러 대여도 두 번 취소되지 않는다.
- 결제 확정과 사용자 취소도 예매 행을 잠근다(`findByIdForUpdate`). 확정과 자동 취소가 겹치면 먼저 잠근 쪽만 성공하고,
  결제 승인 뒤 확정에 실패하면 PG 결제를 되돌린다.
- 앱이 꺼져 있던 동안 시간이 지난 예매도 재시작 후 오래된 순으로 처리한다.
- 결제 결과를 모르는 예매(아래 대사 대상)는 건드리지 않는다. 결제 시간이 지난 예매는 새 결제도 받지 않는다.

| `ticketing.reservation.expiry` 하위 설정 | 기본값 | 의미 |
|---|---:|---|
| `interval` | 30s | 이전 실행이 끝난 뒤 다음 실행까지의 대기 시간 |
| `batch-size` | 100 | 한 번에 조회할 최대 예매 수 |
| `max-batches` | 10 | 한 실행에서 조회할 최대 배치 수 |
| `max-run-time` | 20s | 새 작업을 시작할 수 있는 시간 |

결제 결과 대사 (`PaymentReconciler`, 30초마다 확인):
- 타임아웃은 "실패"가 아니라 **"모름"** 이다. PG를 부르기 직전에 `payment_requested_at`을 남기고, 결과가 확실해지면 지운다.
- 30초 넘게 남아 있으면 PG 조회 API(`GET /v1/payments/orders/{주문번호}`)로 확인한다.
- 최초 조회는 결제 요청 시각, 재시도는 다음 조회 시각 순으로 섞어 한 주기에 최대 100건을 읽는다. 같은 시각이면 예매 ID 순으로 처리한다.
- PG 호출 직전에 한 건씩 `FOR UPDATE SKIP LOCKED`로 선점하고 대사 시도 횟수(`payment_retry_count`)와 다음 조회 시각(`payment_retry_at`)을 커밋한다.
  조회나 보상 환불이 실패하거나 서버가 중단되면 1분, 2분, 4분, 8분, 16분, 32분, 이후 최대 1시간 간격으로 다시 확인한다.
  결과가 확인되거나 사용자가 새로 결제를 요청하면 횟수와 예약 시각을 초기화한다.
- PG 통신이 3건 연속 실패하면 해당 주기를 멈춘다. 아직 시도하지 않은 주문은 다음 주기에 바로 조회할 수 있다.
- PG가 느리면 대사 한 번이 몇 분 걸릴 수 있다. 그래서 주기 작업(대사, 자동 취소, Outbox 릴레이)마다 스레드를 따로 준다 (`SchedulingConfig`).

| PG 결과 | 예매 상태 | 처리 |
|---|---|---|
| 승인 | 결제 대기 | 예매 확정, 알림 |
| 승인 | 취소됨 | PG 환불 |
| 결제 없음 / 환불됨 | 무관 | 표시만 지움 (결제 대기면 이후 자동 취소 대상) |

- 결제와 취소가 겹치면: 취소가 행을 잠근 뒤 "환불한 결제"와 "실제 결제"가 같은지 다시 보고, 다르면 환불부터 다시 한다.
- 같은 예매를 동시에 두 번 결제하면: 멱등성 키 덕분에 결제 키가 같으므로 둘 다 성공으로 응답한다 (환불하지 않는다).

### 결제 확정 후 환불과 장애 복구

결제된 예매는 `CONFIRMED → REFUND_PENDING → CANCELLED` 순서로 바뀐다.
환불 요청과 다음 확인 시각을 먼저 커밋한 후 트랜잭션 밖에서 PG를 호출한다.
환불 확인 전까지 좌석을 유지하고 매출에도 포함한다. 취소 확정, 좌석 반환, 취소 Outbox 기록은 한 트랜잭션에서 처리한다.

- 취소 완료 시 `204`, 환불 결과가 불확실하거나 이미 처리 중이면 `202`를 반환한다.
  `GET /api/reservations/me`에서 상태를 확인할 수 있다. 이미 취소된 건을 다시 취소하면 기존처럼 `409`다.
- `RefundReconciler`는 매 주기 최대 100건을 조회한다. 각 건을 `FOR UPDATE SKIP LOCKED`로 선점하고
  다음 확인 시각을 갱신한 뒤 잠금을 해제한다. 선점 직후 서버가 멈춰도 기한이 지나면 다시 처리한다.
- 설정은 `ticketing.reservation.refund-reconciliation` 아래의 `enabled`(기본 true),
  `interval`(30초), `retry-delay`(1분)이다. 환불 요청 직후에는 재시도 대기 시간만큼 기다린다.

| PG 주문 조회 결과 | 복구 동작 |
|---|---|
| 승인됨 | 같은 키로 전액 환불을 재요청하고 취소 응답 확인 후 DB 반영 |
| 환불됨 | 추가 환불 없이 DB만 반영 |
| 내역 없음, 주문 번호·결제 키 불일치, 통신 오류, 알 수 없는 상태 | 환불 대기 유지, 오류 기록 후 재시도. 반복되면 PG 원장 확인 필요 |

V10부터 모의 PG는 PostgreSQL의 `mock_pg_payment`에 승인과 환불 결과를 저장한다.
이전 버전에서 메모리에만 있던 결제는 복원되지 않는다. 실제 PG 연동 시에는 주문별 상태 조회와
동일한 `Idempotency-Key`로 전액 환불 재시도 시 중복 환불 방지가 지원되어야 한다.

## 패키지 구조
```
com.example.ticketing
├── auth          # 회원가입/로그인, JWT 발급, @CurrentMemberId
├── member        # 회원 엔티티
├── common        # ErrorCode, BusinessException, ProblemDetail 예외 처리, BaseTimeEntity, PageResponse
├── config        # SecurityConfig, JwtConfig(인코더/디코더/권한 변환), JpaConfig, OpenApiConfig(Swagger)
├── performance   # 공연, 좌석 (조회 API, 관리자 등록/수정 API)
├── reservation   # 예매/결제/취소, 내 예매 목록, 관리자 매출 집계
│   └── lock      # 좌석 동시 예매 제어 5가지 (SeatReserver 구현체)
├── payment       # PG 연동: PaymentClient(@HttpExchange), PaymentGateway(@Retryable)
├── outbox        # Transactional Outbox: 이벤트 기록(Recorder), Kafka 발행(Relay)
├── notification  # Kafka 소비자 → 알림 (중복 무시), 내 알림 API
└── mockpg        # 개발용 가짜 결제사 서버 (/mock-pg/**)

monitoring/       # Prometheus + Grafana (docker compose), 경보 규칙, 대시보드
config-example/   # 로컬 설정 템플릿 → config/로 복사 (git 제외)
```

## Repository 쿼리 작성 방식 (예전 DAO + mapper.xml 대신)
[ReservationRepository](src/main/java/com/example/ticketing/reservation/ReservationRepository.java)에 방식별 예제가 모여 있다.

| 방식 | 메서드 | 사용처 |
|---|---|---|
| 메서드 이름 쿼리 | `findByMemberIdOrderByIdDesc` | N+1 비교 실습 |
| JPQL + `join fetch` + `Pageable` | `findMyReservations` | `GET /api/reservations/me` |
| native SQL + 인터페이스 프로젝션 | `salesByGrade` | `GET /api/admin/performances/{id}/sales` |

N+1 확인: `ReservationQueryCountTest`가 Hibernate Statistics로 실제 SQL 수를 센다
(지연 로딩 7번 vs `join fetch` 1번). 실행된 SQL은 로그(`org.hibernate.SQL`)에서 볼 수 있다.

## 이벤트로 알림 분리 (Transactional Outbox + Kafka)
```
[예매 트랜잭션]
ReservationService.confirmPayment() ── publishEvent(Confirmed)
  └ ReservationOutboxRecorder (BEFORE_COMMIT) → outbox_event 행 저장     ← 예매 변경과 함께 커밋/롤백
                                   │
OutboxRelay (@Scheduled 300ms)     │  published_at이 빈 행을 FOR UPDATE SKIP LOCKED로 가져와
  └ Kafka "reservation-events" 토픽으로 전송 (key=예매id, 헤더 eventId/eventType) → ack 받으면 published_at 표시
                                   │
ReservationEventConsumer (@KafkaListener, 파티션 3개 / 소비자 3개)
  └ NotificationSender.send(eventId, ...) → 이미 처리한 eventId면 무시 → notification 저장
```
| 상황 | 결과 |
|---|---|
| 결제 확정이 롤백됨 | outbox 행도 롤백 → 알림 없음 |
| 커밋 직후 앱이 죽음 | 이벤트는 DB에 남아 있음 → 재시작 후 릴레이가 보냄 |
| Kafka가 잠시 죽음 | 보내기 실패 → outbox에 남아 다음 주기에 재시도 |
| 릴레이가 보내고 표시 전에 죽음 | 같은 이벤트가 한 번 더 감 → 소비자가 eventId로 중복 무시 |
| 알림 소비자가 잠시 죽음 | Kafka에 남아 있음 → 살아나면 마지막 offset부터 이어서 처리 |

- 결제 응답은 알림을 기다리지 않는다: 결제 0.28초, 알림은 약 1.5초 뒤 저장(알림 API 지연 1초 흉내 포함).
- 같은 예매의 이벤트는 같은 키 → 같은 파티션 → 순서대로 처리된다 (확정 → 취소).
- 전달 보장은 **최소 한 번(at-least-once)**. "정확히 한 번"은 받는 쪽 멱등 처리로 만든다.
- 확인: `GET /api/notifications/me`, `OutboxTest`

이 단계에 오기 전 6-1에서는 `@TransactionalEventListener(AFTER_COMMIT)` + `@Async`로 알림을 보냈다.
간단하지만 이벤트가 메모리에만 있어서, 커밋 직후 서버가 죽으면 알림이 사라지는 한계가 있었다.

### Kafka 서버 (Docker)
`apache/kafka:4.3.1` 단일 노드 KRaft 모드 (ZooKeeper 없음). 토픽은 앱이 뜰 때 `KafkaConfig`가 만든다.
테스트는 `reservation-events-test` 토픽과 별도 소비자 그룹을 쓰고, 자동 릴레이를 끈 채 `publishPending()`을 직접 부른다.

## 모니터링 (Prometheus + Alertmanager + Grafana)
```
앱 /actuator/prometheus  ◀── 15초마다 수집 ── Prometheus (경보 규칙) ◀── 조회 ── Grafana (대시보드)
                                                    └── 울린 경보 ──▶ Alertmanager ──▶ Gmail
                                               [monitoring/docker-compose.yml, 별도 서버]
```
**지표**
- 자동: HTTP 요청 수/응답 시간(p95), JVM 메모리/스레드, DB 커넥션 풀(Hikari), 외부 API 호출(결제사), Kafka 소비자
- 직접 만든 업무 지표 ([TicketingMetrics](src/main/java/com/example/ticketing/common/TicketingMetrics.java)):

| 지표 | 의미 |
|---|---|
| `ticketing_reservations_total{strategy,result}` | 예매 시도 (동시성 방식별 성공/거절) |
| `ticketing_reservation_duration_seconds` | 예매 처리 시간 (히스토그램 → p95) |
| `ticketing_payments_total{result}` | 결제 approved / declined / unavailable |
| `ticketing_notifications_total{result}` | 알림 sent / duplicate |
| `ticketing_outbox_pending` | Kafka로 아직 못 보낸 이벤트 수 (계속 0이 아니면 장애) |

**보안**: `/actuator/prometheus`는 로그인 대신 IP로 막는다 (`ticketing.monitoring.allowed-ips`, 기본 localhost만).

**경보 규칙** ([alerts.yml](monitoring/prometheus/alerts.yml)): Outbox 적체 2분, PG 장애, 5xx 5% 초과, DB 커넥션 대기.
앱 다운 경보는 앱을 필요할 때만 띄우는 운영 방식이라 주석 처리해 두었다 (상시 운영 시 다시 켠다).
- **첫 오류를 놓치지 않기**: 5xx 지표는 오류가 처음 난 순간에야 생긴다. 이전 값이 없으면 `rate()`/`increase()`가 0이 되어 첫 오류를 놓치므로, "없으면 0"으로 미리 기록해 둔 값(recording rule)으로 계산한다.
- **규칙 테스트** ([alerts.test.yml](monitoring/prometheus/alerts.test.yml)): 가짜 지표를 넣어 언제 울리는지 확인한다. 앱이나 실제 장애가 필요 없다.
  ```bash
  sudo docker exec prometheus promtool test rules /etc/prometheus/alerts.test.yml
  ```

**경보 메일** ([alertmanager.example.yml](monitoring/alertmanager/alertmanager.example.yml)): 규칙 검사는 Prometheus가, 묶기/반복/발송은 Alertmanager가 맡는다.
- 같은 종류는 한 통으로 묶고, 계속 울리면 4시간마다 다시, 해결되면 해제 메일을 보낸다.
- 받을 주소와 Gmail **앱 비밀번호**(구글 계정 > 2단계 인증 > 앱 비밀번호)는 `setup.sh`가 git 제외 파일에 저장한다.
- 화면(9093)은 로그인이 없어서 서버 안에서만 열린다.

**띄우기** (모니터링 서버에서)
```bash
cd monitoring
sed -i 's/APP_HOST/앱서버주소/' prometheus/prometheus.yml
bash alertmanager/setup.sh
GRAFANA_ADMIN_PASSWORD=원하는비밀번호 docker compose up -d
```
- Prometheus `http://모니터링서버:9090` → Status > Targets에서 `ticketing`이 UP인지 확인
- Grafana `http://모니터링서버:3000` → Dashboards > Ticketing > **PennaTicket 개요**
- 경보 메일 시험 (5분 뒤 해제 메일도 온다):
  ```bash
  sudo docker exec alertmanager amtool --alertmanager.url=http://localhost:9093 alert add TestAlert severity=warning --annotation=summary="경보 메일 시험"
  ```
- 앱 서버 방화벽에서 8090 포트를 모니터링 서버에 열어야 한다.

## 실시간 좌석 현황 (SSE)

`GET /api/performances/{performanceId}/seats/stream`은 로그인 없이 구독할 수 있다.
없는 공연은 404로 응답한다. 좌석 번호, 구역, 가격은 기존 `GET /api/performances/{performanceId}/seats`에서
가져오고, 상태는 좌석 ID를 기준으로 아래 이벤트에서 갱신한다.

```bash
curl -N -H "Accept: text/event-stream" http://localhost:8090/api/performances/1/seats/stream
```

- `snapshot`은 최초 연결과 재연결 때마다 전체 좌석 상태를 보낸다. 이전 상태를 교체한다.
- `changes`는 직전 전송 이후 바뀐 좌석만 보낸다. 두 이벤트 모두
  `[{"performanceId":1,"id":12,"status":"RESERVED"}]` 형식이다. 회원과 결제 정보는 보내지 않는다.
- 상태는 `AVAILABLE` 또는 `RESERVED`다. 결제 대기와 결제 확정 모두 좌석을 점유한다.
  화면 갱신과 예매 사이에 상태가 바뀔 수 있으므로 예매 API의 409 응답도 처리해야 한다.

```js
const stream = new EventSource('/api/performances/1/seats/stream');
const seats = new Map();
for (const type of ['snapshot', 'changes']) {
  stream.addEventListener(type, event => {
    if (type === 'snapshot') seats.clear();
    for (const seat of JSON.parse(event.data)) seats.set(seat.id, seat.status);
    console.log(seats);
  });
}
// 화면을 떠날 때 stream.close() 호출
```

앱 인스턴스마다 구독자가 있는 공연의 좌석을 모아 한 쿼리로 조회한다.
기본 조회 간격은 1초(`ticketing.seats.stream.interval`)다. 구독자가 없으면 조회하지 않는다.
커밋된 최신 상태를 표시하므로 조회 사이의 일시적인 변경은 생략될 수 있다.
느린 연결에는 전송 대기 중인 최신 상태 한 건만 유지한다.
약 15초간 전송이 없으면 연결 유지 주석을 보낸다. 연결은 30분 후 만료되며
브라우저의 EventSource는 3초 후 자동 재접속한다. 프록시에서는 응답 버퍼링을 끄고 읽기 제한 시간을 15초보다 길게 설정한다.

## Redis 예매 대기열

기본값은 비활성이다. 모든 앱 인스턴스에서 `ticketing.reservation.queue.enabled=true`로 켜면
로그인한 회원은 공연별로 입장한 뒤 좌석 예매를 한 번 시도할 수 있다. 결제와 취소에는 대기열을 적용하지 않는다.
기존 k6의 hot, flow는 대기열을 끈 환경에서 실행한다.

| 요청 | 동작 |
|---|---|
| `POST /api/reservations/queue/{performanceId}` | 참가. 재호출해도 기존 순번과 입장 기한 유지 |
| `GET /api/reservations/queue/{performanceId}` | 내 상태 조회 및 대기 중 생존 시간 갱신 |
| `DELETE /api/reservations/queue/{performanceId}` | 대기 또는 입장 포기, 204 |

모든 요청에 로그인 때 받은 Bearer 토큰을 보낸다. 참가와 조회는 다음 형식으로 응답한다.

```json
{"status":"WAITING","position":3,"remainingMs":0}
```

- `WAITING`이면 5초마다 조회한다. position은 1부터 시작한다. 기본 1분(`heartbeat`) 동안 조회하지 않으면 순번이 사라진다.
- `ADMITTED`이면 remainingMs 이내에 `POST /api/reservations`로 해당 공연의 좌석을 예매한다.
  입장 기한은 기본 2분(`admission`)이다. 좌석 경합으로 409를 받아도 입장권을 사용했으므로 다시 참가한다.
- `ABSENT`이면 유효한 대기나 입장이 없다. 예매 요청이 429 `QUEUE_REQUIRED`이면 상태를 조회하고 필요하면 다시 참가한다.
  `DISABLED`이면 바로 예매할 수 있다. Redis 오류로 입장을 확인할 수 없으면 503을 반환한다.

공연별 정원(`capacity`, 기본 100)은 입장한 회원과 처리 중인 예매를 합산한다. Redis Lua 스크립트가
순번 발급, 만료 회수, 입장 및 사용을 원자적으로 처리한다. 예매 종료 시 자리를 반환하며 작업자가 중단되면
점유 기한(`admission`) 후 회수한다. 이 값은 예매 처리 시간보다 길게 설정한다.
참가, 상태 조회, 이탈, 선점 및 반환 시 만료된 대기자 정리와 입장을 각각 최대 256건 처리한다.
Redis 데이터가 초기화되면 재참가해야 한다.

### 동시 예매 처리

웹 화면은 `POST /api/reservations`에 `{"performanceId":1,"seatId":42}` 형식으로 요청한다.
공연 번호가 있으면 입장하지 않은 회원의 요청을 좌석 조회 전에 Redis에서 429로 반환한다.
기존 클라이언트가 좌석 번호만 보내면 DB에서 먼저 공연 번호를 찾는다. 같은 키에 대한 동시 조회는
진행 중인 결과만 공유하고, 완료 및 실패 시 제거한다.

입장권 소비와 공연별 좌석 선점은 하나의 Lua 스크립트로 처리한다. 다른 요청이 이미 선점했다면
409를 반환하고 다음 대기자를 입장시킨다. 선점한 요청은 DB에서 좌석의 실제 공연을 검증한 뒤
기존 트랜잭션과 활성 예매 유일성 제약을 적용한다. 처리가 끝나면 요청 식별자가 일치하는 선점만
해제한다. 앱이 중단되면 입장 기한이 지나면서 자동 해제된다. 이 선점은 결제 대기 시간과 별개다.

대기열을 켜면 시작 시 DB 조회와 Redis 스크립트를 미리 실행한다. 외부 인프라용 Compose는
준비 상태와 전체 상태가 모두 정상일 때 앱을 정상으로 표시한다. 같은 Docker 호스트에서 기존
Redis를 직접 연결하는 경우 앱과 Redis가 같은 사용자 정의 네트워크에 있어야 한다.
Redis 컨테이너를 새로 만들 때도 이 네트워크 연결과 REDIS_HOST 이름을 유지한다.

## k6 HTTP 부하 테스트

전용 로컬 환경에서 실행한다. PostgreSQL에 `CREATE DATABASE ticketing_load_test OWNER ticketing;`으로 빈 DB를 만들고
개발용 Redis와 Kafka를 준비한다. 아래 명령은 프로젝트 루트에서 실행한다. Flyway V2가 공연 1번에 30석을 만든다.
실제 결제사나 운영 DB를 연결하지 않는다.

```bash
./gradlew bootRun --args="--server.address=127.0.0.1 --server.port=28090 --spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/ticketing_load_test --spring.http.serviceclient.payment.base-url=http://127.0.0.1:28090/mock-pg --ticketing.kafka.reservation-topic=reservation-load --spring.kafka.consumer.group-id=load-test"
```

앱이 준비되면 다른 터미널에서 k6로 한 시나리오씩 실행한다.

```bash
k6 run -e MODE=read -e USERS=10 -e ROUNDS=10 load/k6.js
k6 run -e MODE=hot -e USERS=50 load/k6.js
k6 run -e MODE=flow -e USERS=10 -e ROUNDS=3 load/k6.js
```

| 모드 | VU(가상 사용자)별 작업 | 통과 기준 |
|---|---|---|
| read | 좌석 조회 | 매번 비어 있지 않은 목록 반환 |
| hot | 같은 좌석 예매 | 전체 201 한 건, 나머지 409, 내 예매 한 건 확인 후 취소 |
| flow | VU별 다른 좌석 예매 → 모의 결제 → 취소 | 매번 확정과 즉시 취소(204) 성공, 종료 시 좌석 반환 확인 |

- 기본값은 `MODE=hot`, `PORT=28090`, `USERS=20`(2~300), `ROUNDS=1`(hot) 또는 5(나머지, 1~100)다. flow는 빈 좌석 수 이내로 지정한다.
- 총 완료 횟수가 USERS × ROUNDS와 일치해야 한다. HTTP 오류와 검사 실패는 허용하지 않으며 hot 예매에만 409를 허용한다.
  준비와 정리를 제외한 개별 요청의 p95 기준은 기본 1,500ms 미만이다. `-e P95_MS=1000`으로 변경할 수 있다. 기준 미달은 종료 코드로 확인한다.
- 쓰기 모드는 실행마다 테스트 계정 하나를 만들고 모든 VU가 해당 세션을 공유한다. 인증 부하는 측정하지 않는다.
  종료 시 로그아웃하며 계정과 예매·결제 이력은 DB에 남는다. 강제 종료 시 미취소 예매가 남을 수 있다.

## 좌석 동시 예매 제어 5가지 비교
Flyway V11의 PostgreSQL 부분 유니크 인덱스 `uk_active_reservation_seat`는 좌석마다 취소되지 않은 예매를 한 건만 허용한다.
`PENDING`, `CONFIRMED`, `REFUND_PENDING` 모두 좌석을 점유한다. `CANCELLED` 이력은 보존한 채 재예매할 수 있다.
다섯 전략 모두 이 인덱스의 중복 오류만 좌석 선점 실패(HTTP 409)로 처리한다. 다른 무결성 오류는 그대로 전달한다.

기존 DB에서 다음 쿼리가 행을 반환하면 V11 적용이 실패한다. 예매·결제 내역을 확인해 중복을 먼저 해소해야 한다.
마이그레이션은 기존 예매를 자동으로 취소하거나 삭제하지 않는다.

```sql
select seat_id, count(*) from reservation
where status <> 'CANCELLED'
group by seat_id having count(*) > 1;
```

`ticketing.reservation.lock-strategy`로 고른다 (기본 `PESSIMISTIC`). 구현은 [reservation/lock](src/main/java/com/example/ticketing/reservation/lock) 패키지.

| 방식 | 원리 | 기다리는 곳 |
|---|---|---|
| `PESSIMISTIC` | `SELECT ... FOR UPDATE` | DB 행 락 (커넥션 점유) |
| `OPTIMISTIC` | `@Version`, 커밋 때 충돌하면 실패 | 안 기다림 (늦으면 실패) |
| `CONDITIONAL_UPDATE` | `UPDATE ... WHERE status='AVAILABLE'` 영향 행 수로 판단 | DB 행 락 (아주 짧게) |
| `ADVISORY_LOCK` | PostgreSQL `pg_advisory_xact_lock(1, 좌석id)` | DB 락 (커넥션 점유) |
| `REDIS_LOCK` | Redis `SET NX PX` + Lua 해제, 못 잡으면 즉시 거절 | 안 기다림 (DB 커넥션 안 씀) |

V11 적용 전 `LockStrategyBenchmarkTest` 결과 (동시 300명, 커넥션 풀 10, 실행마다 수치는 조금씩 다름):

| 방식 | A: 300명 → 좌석 1개 | B: 300명 → 각자 다른 좌석 |
|---|---|---|
| PESSIMISTIC | 1045ms | 631ms |
| OPTIMISTIC | 341ms | 470ms |
| CONDITIONAL_UPDATE | 810ms | 622ms |
| ADVISORY_LOCK | 1390ms | 488ms |
| REDIS_LOCK (대기 스핀 락) | **8437ms** | 536ms |
| REDIS_LOCK (try-lock, 현재) | 1437ms | 797ms |

모든 방식에서 A는 성공 1 / 거절 299, B는 성공 300, 예외 0 (`ReservationConcurrencyTest`가 5가지 모두 검증).

배운 점:
- **"기다린다"가 비용이다.** 좌석은 한 명만 가질 수 있으니, 기다렸다 들어가 봐야 "이미 팔림". 스핀 락은 300명이 줄 서서 한 명씩 DB를 확인해 8초가 걸렸다 → 못 잡으면 즉시 거절로 바꿔 1.4초.
- **사전 확인(락 전에 좌석 조회)은 동시에 몰리는 순간엔 소용없었다.** 모두가 확인하는 시점엔 아직 빈 좌석이기 때문.
- 이 규모(단일 DB, 서버 1대)에서는 DB만으로 충분히 빠르다. Redis 락은 DB가 병목이 되거나 서버가 여러 대일 때, 혹은 대기열·좌석 선점(TTL) 같은 Redis 고유 기능과 함께 쓸 때 의미가 커진다.

## GraalVM 네이티브 이미지
JVM 없이 바로 실행되는 Windows용 exe로 만든다. 빌드에 메모리가 8~11GB 필요해서 GitHub Actions([native.yml](.github/workflows/native.yml))가 대신 만든다.
`native-v*` 태그를 올리면 빌드하고, 실제로 뜨는지 확인한 것만 [Releases](https://github.com/ruberpenna/PennaTicket/releases)에 올린다 (약 15분).
```bash
git tag native-v3 && git push origin native-v3   # 번호는 매번 새로
```
zip을 풀어 `ticketing.exe`를 `config/` 폴더가 있는 위치에서 실행한다.

| (개발 PC, 번갈아 3번씩 띄운 중앙값) | JVM 21 | 네이티브 |
|---|---|---|
| 실행부터 첫 응답까지 | 35.0초 | **2.2초** |
| 메모리(Working Set), 기동 직후 | 443MB | **159MB** |
| 메모리, 조회 300번 뒤 | 480MB | **160MB** |
| 조회 1번 (순서대로 300번 평균) | **35ms** | 42ms |

기동과 메모리는 네이티브가, 오래 떠 있을 때의 처리 속도는 실행하면서 최적화하는 JVM이 유리하다. 조회 시간은 가볍게 잰 값이라 참고만 한다.

- **리플렉션 힌트**: 네이티브는 빌드할 때 쓰이는 코드만 남긴다. `ResponseEntity<?>` 본문처럼 선언만 봐서는 알 수 없는 타입은 [NativeImageConfig](src/main/java/com/example/ticketing/config/NativeImageConfig.java)에 적는다.
- **지연 로딩**: 실행 중에 프록시 클래스를 만들 수 없어서 Hibernate Gradle 플러그인이 빌드할 때 엔티티에 넣어 둔다.
- **빌드할 때 굳는 설정**: `@ConditionalOn...`은 빌드 시점에 정해진다. 그래서 `ticketing.*.enabled`는 실행할 때 바꿔도 소용없다. 주소, 시간 같은 값은 바꿀 수 있다.
- **GraalVM 버전**: 25.0.2로 만든 앱은 뜨는 도중 GC에서 매번 죽었고, 25.0.5.1에서는 정상이라 버전을 고정했다. `native-v1`이 25.0.2로 만든 것이라 실행되지 않는다.

## 예전 vs 지금 (이 프로젝트에서 쓰인 곳)
| 예전 (Spring 3~4) | 지금 | 위치 |
|---|---|---|
| XML/JavaConfig 수동 설정 | Boot auto-config + `application.yml` | `application.yml` |
| `javax.persistence` | `jakarta.persistence` | 모든 엔티티 |
| `WebSecurityConfigurerAdapter` 상속 | `SecurityFilterChain` 빈 + 람다 DSL | `SecurityConfig` |
| getter/setter DTO 클래스 | `record` | `PerformanceDtos`, `ReservationResult` |
| `instanceof` + 캐스팅, if-else | `sealed` + switch 패턴 매칭, record 분해 | `ReservationController#reserve` |
| 직접 만든 에러 JSON | `ProblemDetail` (RFC 9457) | `GlobalExceptionHandler` |
| `hbm2ddl=update` | Flyway 마이그레이션 + `ddl-auto: validate` | `db/migration` |
| 톰캣 스레드 풀 튜닝 | 가상 스레드 `spring.threads.virtual.enabled` | `application.yml` |
| H2 인메모리 테스트 | 실제 PostgreSQL(테스트 전용 DB) | `application-test.yml` |
| `mockMvc.perform().andExpect()` 체인 | `MockMvcTester` (AssertJ 스타일) | `AdminPerformanceControllerTest` |
| 문자열 이어붙인 JSON (`"{\"a\":..."`) | text block (`"""`) | `AdminPerformanceControllerTest` |
| Swagger 2 / springfox | springdoc-openapi 3 (OpenAPI 3) | `OpenApiConfig` |
| 세션 로그인 + `HttpSession`에서 회원 꺼내기 | JWT(무상태) + OAuth2 Resource Server | `SecurityConfig`, `JwtConfig` |
| JWT 직접 파싱하는 커스텀 필터 (jjwt 등) | Spring Security 내장 `JwtEncoder`/`JwtDecoder` | `JwtConfig`, `AuthService` |
| `session.getAttribute("loginUser")` | `@CurrentMemberId Long memberId` (`@AuthenticationPrincipal` 메타 어노테이션) | `CurrentMemberId` |
| `@Value("${...}")` 여러 개 | `@ConfigurationProperties` record | `JwtProperties` |
| 비밀번호 MD5/SHA 직접 해시 | `DelegatingPasswordEncoder` (`{bcrypt}...`) | `JwtConfig#passwordEncoder` |
| 로그인 테스트하려면 실제 로그인 | `jwt()` 요청 후처리기로 로그인 상태 흉내 | `ReservationControllerTest` |
| DAO 구현 클래스 + mapper.xml | Repository 인터페이스 (구현은 자동 생성) | `ReservationRepository` |
| `LIMIT/OFFSET` + count 쿼리 직접 작성 | `Pageable` → `Page` | `findMyReservations` |
| `@RequestParam` 검증 하려면 `@Validated` 필요 | 컨트롤러 메서드 검증 기본 지원 (Spring 6.1+) | `ReservationController#myReservations` |
| `RestTemplate` + URL 문자열 조립 + 응답 파싱 | HTTP Interface `@HttpExchange` (선언만 하면 구현 자동) | `PaymentClient` |
| RestTemplate 빈 직접 만들고 타임아웃 코드로 설정 | `@ImportHttpServices` + `spring.http.serviceclient.*` 설정 | `PaymentConfig`, `application.yml` |
| 서비스에서 알림/포인트 서비스를 직접 호출 | `ApplicationEventPublisher` + `@TransactionalEventListener` | `ReservationService`, `ReservationOutboxRecorder` |
| JMS(ActiveMQ) 큐 | Kafka 토픽 + `@KafkaListener` (읽어도 남음, 재처리 가능) | `OutboxRelay`, `ReservationEventConsumer` |
| DB 저장 후 메시지 발송 (둘 중 하나만 성공할 수 있음) | Transactional Outbox (같은 트랜잭션에 이벤트 저장) | `outbox` 패키지 |
| Jackson 2 (`com.fasterxml.jackson`) | Jackson 3 (`tools.jackson`, Boot 4 기본) | `ReservationOutboxRecorder` |
| `@Async`용 스레드 풀 크기 튜닝 | 가상 스레드 실행기 (Boot가 자동 구성) | `AsyncConfig` |
| `instanceof` 분기로 이벤트 종류 구분 | sealed interface + switch 패턴 매칭 | `ReservationEvent`, `ReservationNotificationListener` |
| 로그 파일 뒤지기, JMX | Micrometer 지표 → Prometheus 수집 → Grafana 대시보드/경보 | `TicketingMetrics`, `monitoring/` |
| 관리 화면 IP 제한은 웹서버(Apache/Nginx) 설정 | Spring Security `AuthorizationManager` + `IpAddressMatcher` | `SecurityConfig` |
| spring-retry / Resilience4j 추가 | Spring Framework 7 내장 `@Retryable` (`@EnableResilientMethods`) | `PaymentGateway` |
| `List` 요소 검증 직접 구현 | 타입 인자 검증 `List<@Valid SectionRequest>` | `PerformanceDtos` |

## 로드맵
- [x] 1. 프로젝트 뼈대, 공연/좌석 조회, 예매/취소 (DB 비관적 락)
- [x] 2. 공연 등록/수정 관리자 API, springdoc-openapi로 Swagger UI
- [x] 3. 회원가입/로그인 + JWT (`spring-boot-starter-security-oauth2-resource-server`), memberId를 토큰에서 꺼내기
- [x] 4. 결제 모의 서버 연동: HTTP Interface(`@HttpExchange`) + `RestClient`, Spring 7 `@Retryable` 재시도, 멱등성 키
- [x] 5. 동시성 비교: 비관적 / 낙관적 / 조건부 UPDATE / PostgreSQL Advisory Lock / Redis 분산 락, 가상 스레드 부하 테스트
- [x] 6-1. 예매 완료/취소 이벤트 → Spring 이벤트(`@TransactionalEventListener` + `@Async`)로 알림 분리
- [x] 6-2. 이벤트 유실 방지: Transactional Outbox → Kafka → 알림 소비자 (eventId로 중복 무시)
- [x] 7. Actuator + Micrometer 업무 지표 + Prometheus(경보 규칙) + Grafana 대시보드
- [x] 8. 결제하지 않은 예매 자동 취소 (`@Scheduled`)
- [x] 9. 결제 결과 대사 (PG 조회 API), 취소/이중 결제 시 환불 오류 수정
- [x] 10. 리프레시 토큰(회전, 재사용 감지)과 로그아웃 (Redis)
- [x] 11. (보너스) GraalVM 네이티브 이미지 빌드, JVM과 기동 시간·메모리 비교
