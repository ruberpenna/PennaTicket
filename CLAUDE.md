# PennaTicket - Claude 작업 안내

공연 좌석 예매 시스템. 레거시 Spring(3~4) 경험자가 최신 스택을 익히려는 학습 프로젝트다.
설계와 단계별 상세 내용은 README.md에 있다. 이 파일은 진행 상황, 작업 방법, 지켜야 할 규칙을 담는다.

## 진행 상황 (2026-12 기준)
단계마다 커밋해서 GitHub(origin/main)에 올려 두었다. 테스트 78개 전부 통과 상태.

| 단계 | 내용 | 핵심 위치 |
|---|---|---|
| 1 | 공연/좌석 조회, 예매/취소. record·sealed·패턴 매칭, ProblemDetail, Flyway | `performance`, `reservation` |
| 2 | 관리자 공연 등록/수정, Swagger UI(springdoc), MockMvcTester | `AdminPerformanceController` |
| 3 | 회원가입/로그인, JWT (OAuth2 Resource Server, JwtEncoder/Decoder), `@CurrentMemberId` | `auth`, `config/JwtConfig` |
| 4 | 예매(PENDING) → 결제 → 확정. HTTP Interface `@HttpExchange`, Spring 7 `@Retryable`, 멱등성 키, 모의 PG | `payment`, `mockpg`, `ReservationPaymentService` |
| 5 | 좌석 동시성 제어 5가지 비교 + 300명 부하 벤치마크 (기본값 PESSIMISTIC) | `reservation/lock`, `LockStrategyBenchmarkTest` |
| 6-1 | 예매 이벤트 → `@TransactionalEventListener` + `@Async` 알림 | `ReservationEvent` |
| 6-2 | Transactional Outbox → Kafka → 알림 소비자 (eventId로 중복 무시) | `outbox`, `ReservationEventConsumer` |
| 7 | Micrometer 업무 지표, `/actuator/prometheus`(IP 제한), Prometheus 경보 4개, Grafana 대시보드 | `TicketingMetrics`, `monitoring/` |
| 8 | 10분 안에 결제하지 않은 예매 자동 취소 (`@Scheduled`, SKIP LOCKED, 확정/취소와 겹칠 때 행 잠금) | `ReservationExpirer`, `ReservationExpiryScheduler` |
| 9 | 결제 결과 대사: 결과를 모르는 결제를 PG에 조회해 확정/환불. 취소·이중 결제가 겹칠 때 환불 누락/오환불 수정 | `PaymentReconciler`, `ReservationPaymentService` |
| 10 | 리프레시 토큰(회전, 재사용 감지) + 로그아웃. 액세스 토큰 30분, 리프레시 토큰 14일. 로그인이 Redis에 의존 | `LoginSessionStore`, `RevokedSessionValidator` |
| 11 | Alertmanager로 경보를 Gmail로 받기. 주소와 앱 비밀번호는 서버의 git 제외 파일(`setup.sh`가 생성) | `monitoring/alertmanager/` |
| 리뷰 | 8~11단계 코드리뷰에서 나온 5건 수정: 한 주문의 PG 오류가 대사 전체를 막던 문제, 주기 작업 스레드 분리, 재발급 중 DB 오류 시 로그아웃되던 문제, `sid`만 알면 남의 로그인을 끊을 수 있던 문제, 로그아웃 기록 유지 시간 | `PaymentReconciler`, `SchedulingConfig`, `LoginSessionStore` |
| 보너스 | GraalVM 네이티브 이미지. `native-v*` 태그를 올리면 GitHub Actions가 Windows exe를 만들어 Releases에 올린다. 기동 35초 → 2.2초, 메모리 443MB → 159MB | `.github/workflows/native.yml`, `NativeImageConfig` |
| 정리 | 서버 주소를 `config/`로 분리(공개 대비), `TestDatabaseGuard`, `run.bat`, JWT 키 고정 | `config-example/` |

Flyway 마이그레이션은 V1~V9까지 운영/테스트 DB 모두 적용됨. 운영 DB에는 샘플 공연 1개(레미제라블, 30석)만 있고 회원·예매는 비어 있다.

### 운영 방식에 대한 결정 (바꾸기 전에 사용자에게 확인)
- 앱은 **상시 운영하지 않는다.** 개발 PC에서 필요할 때만 띄운다. 그래서 `TicketingDown` 경보는 주석 처리했다.
- 모니터링 서버에는 앱을 올리지 않는다 (성능이 낮고 상시 운영용이 아님).
- Redis 분산 락은 직접 구현(SET NX PX + Lua 해제, 대기하지 않는 try-lock). 대기 스핀 락은 300명 경합에서 8초 걸려 버렸다.

## 남은 작업
계획했던 단계는 모두 끝났다. 다음에 할 것은 사용자가 정한다.

알려진 한계 (지금은 그대로 둠)
- 첫 커밋(9b2d77e) 기록에는 사설 IP가 남아 있다. 사설망 주소라 지우지 않기로 했다.
- `SecurityConfig` 주석의 `192.168.0.0/24`는 예시 문구일 뿐이다.

## 대화
- **항상 한국어로 답한다.** 사용자는 원격(휴대폰)으로 접속하는 경우가 많으니 결론부터 짧게, 명령은 복사해서 바로 쓸 수 있게 준다.
- 사용자가 서버(리눅스)에서 실행할 명령을 줄 때는 비밀번호가 화면이나 대화에 남지 않는 방식(`read -s` 등)을 쓴다.

## 스택
Java 21 (Gradle toolchain이 자동 설치) · Spring Boot 4.1 / Spring 7 / Security 7 · JPA(Hibernate 7) · PostgreSQL · Flyway ·
Redis 8 · Kafka 4.3 · Micrometer/Prometheus/Grafana · Gradle 9 (Kotlin DSL). Jackson은 3 (`tools.jackson`).

## 서버 구성
- 실제 주소는 **`config/application.properties`** (git 제외)에 있다. 저장소(공개)에는 IP를 넣지 않는다.
- DB 서버: PostgreSQL. 운영 DB `ticketing`, 테스트 DB `ticketing_test`. 비밀번호는 `%APPDATA%\postgresql\pgpass.conf`.
- Redis 서버: 별도 Windows 서버의 Docker(컨테이너 `ticketing-redis`)에서 실행 (2026-12에 모니터링 서버에서 옮김). 재부팅 후 자동으로 켜지는지는 확인하지 않았다.
- 모니터링 서버: Kafka(Docker), Prometheus/Alertmanager/Grafana(`monitoring/` docker compose, 폴더 위치는 `docker inspect prometheus`의 `working_dir`). **매일 새벽 재부팅**되며 자동으로 다시 켜진다.
  이 서버는 성능이 낮고 상시 운영용이 아니라서 **앱을 올리지 않는다** (사용자 결정).
- 비밀값 파일은 열어 보거나 출력하지 않는다: `config/application.yml`(예전 Redis 비밀번호), `config/application.properties`의 `spring.data.redis.password`(현재 Redis 비밀번호, yml보다 우선)와 `ticketing.jwt.secret`, pgpass.conf.

## 앱 실행 / 종료
앱은 상시 운영하지 않고 **필요할 때만 띄운다.** 사용자가 "앱 띄워 줘"라고 하면 아래처럼 한다.
- 실행 (백그라운드): `./gradlew bootRun --no-daemon > "$TEMP/ticketing-bootrun.log" 2>&1` 을 run_in_background로
- 준비 확인: `curl -s http://localhost:8090/actuator/health` 가 `UP` 이 될 때까지 대기 (기동 약 25초)
- 확인할 것: 기동 로그의 `Started TicketingApplication`, DB/Redis/Kafka 연결 경고 여부
- 종료: 백그라운드 작업을 멈춘 뒤, 남은 java 프로세스도 정리한다
  (PowerShell: `Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -match 'pennaTicket' } | Stop-Process`)
- 사용자가 PC 앞에서 직접 띄울 때는 `run.bat` (ASCII만 쓸 것: bat에 한글 + `chcp 65001`이면 cmd가 줄을 잘못 읽는다)
- 포트 8090 (8080은 이 PC의 다른 프로그램이 사용 중)
- Swagger UI: http://localhost:8090/swagger-ui.html

## 테스트
- `./gradlew test --no-daemon` (전체 약 3~5분). 결과 요약은 `build/test-results/test/*.xml`에서 읽는다.
- 테스트는 실제 서버(테스트 DB, Redis, Kafka)를 쓴다. Kafka가 꺼져 있으면 알림 관련 테스트가 실패하니, 실패 시 먼저 서버 연결을 확인한다.
- `config/application-test.properties`가 테스트 DB를 가리킨다. 없으면 `TestDatabaseGuard`가 테스트를 멈춘다 (운영 DB 보호).
- 테스트에서는 Outbox 자동 릴레이가 꺼져 있고 `OutboxRelay.publishPending()`을 직접 부른다. 예매 자동 취소와 결제 대사도 꺼져 있고 `ReservationExpirer`, `PaymentReconciler`를 직접 부른다.
- 경보 규칙(`alerts.yml`)을 고치면 `alerts.test.yml`도 맞추고, 모니터링 서버에서 `docker exec prometheus promtool test rules /etc/prometheus/alerts.test.yml`로 확인한다.
- `@Scheduled` 작업을 추가하면 `SchedulingConfig`의 스레드 수(`JOB_COUNT`)도 늘리고 `ScheduledJobsTest`에 넣는다.
- 앱을 테스트 DB에 붙여 띄울 때는 `--ticketing.reservation.payment-timeout=3650d`를 준다. 예전 시험이 남긴 결제 대기 예매가 1만 8천 건쯤 있어서, 그냥 띄우면 자동 취소와 알림이 끝없이 쌓인다.
- 앱을 끈 뒤 회원을 지우면 처리 완료로 남지 않은 Kafka 이벤트가 다음에 다시 와서 재시도로 알림이 밀린다. 알림이 다 저장된 걸 확인하고 끈다.
- 코드가 안 바뀌면 Gradle이 이전 결과를 재사용한다. 서버 설정만 바꾸고 확인할 때는 `--rerun`을 붙인다.

## 네이티브 이미지
- 이 PC에서는 빌드하지 않는다 (GraalVM과 C++ 도구가 없고 메모리가 모자란다). 태그를 올려 GitHub에서 빌드한다.
- JSON으로 바꾸는 타입을 `ResponseEntity<?>`로 돌려주거나 코드에서 직접 읽으면 `NativeImageConfig`에 추가한다. JVM 테스트로는 빠진 것을 알 수 없다.
- GraalVM 버전을 바꾸면 GitHub의 기동 시험이 통과하는지 확인한다 (25.0.2는 GC에서 죽는다).

## 운영 DB 확인용 데이터
- 앱 동작을 실제로 확인하느라 운영 DB(`ticketing`)에 회원/예매를 만들었으면 **끝난 뒤 반드시 지운다**
  (알림 → outbox_event → 예매 → 회원 순서, 예매된 좌석은 AVAILABLE로 되돌림). 지운 뒤 개수를 확인해서 보고한다.
- 사용자의 실제 비밀번호를 대신 입력하지 않는다. 확인용 계정은 임의 비밀번호로 만들고 저장하지 않는다.
- psql: `"/c/Program Files/PostgreSQL/15/bin/psql.exe" -h <DB서버> -U ticketing -d ticketing -w` (pgpass로 인증)

## Git
- G: 드라이브는 소유자 정보가 없어서 git이 `dubious ownership`을 낸다. 명령마다 `git -c safe.directory=G:/pennaTicket ...`
- 작성자는 저장소 설정(ruberpenna)에 들어 있다. 단계/작업 단위로 커밋하고 GitHub(origin/main)에 push한다.
- 커밋 전 확인: `config/`가 제외되는지, 추적 파일에 내부 IP나 비밀값이 없는지.
- **앱이 떠 있으면 Gradle이 `gradle/wrapper/gradle-wrapper.jar`를 잠근다.** checkout/rebase/merge 전에는 앱을 먼저 끈다
  (잠긴 채 rebase하다 작업 폴더 파일이 사라졌던 적이 있다).

## Windows 환경 주의
- 셸은 Git Bash와 PowerShell 5.1. PowerShell 7 전용 문법(`Read-Host -MaskInput` 등)을 사용자에게 안내하지 않는다.
- Git Bash의 curl로 한글 JSON을 보내면 깨진다 → UTF-8 파일로 저장해 `--data-binary @파일`로 보내거나 Python urllib 사용.
- 방화벽 등 시스템 설정은 직접 바꾸지 않고 사용자가 실행할 명령을 안내한다.
