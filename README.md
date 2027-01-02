# StablePG

스테이블코인으로 결제를 받고 가맹점에 정산해 주는 PG 시스템입니다. 결제 승인·취소·환불, 복식부기 원장, 일 정산, 내부 원장과 온체인 내역을 맞추는 3자 대사, 운영자용 백오피스를 단일 Spring Boot 애플리케이션으로 구현합니다.

블록체인은 카드사나 매입사 자리에 놓인 외부 원천으로 다루며, 도메인 용어는 승인, 매입, 정산, 대사를 그대로 사용합니다.

> **현재 상태: 설계 완료, 구현 진행 중.** 아래 진행 상황 표가 실제 구현 범위입니다. 표에 완료로 표시되지 않은 기능은 아직 코드에 없습니다.

## 먼저 볼 문서

이 저장소는 코드보다 설계 문서를 먼저 읽도록 구성했습니다.

| 문서 | 내용 | 읽는 시간 |
| --- | --- | --- |
| [요구사항 정의서](docs/01-requirements.md) | 기능 요구사항 76건과 비기능 요구사항 20건, 인수 기준 8건 | 10분 |
| [설계 문서](docs/02-design.md) | 원장 분개 규칙, API 명세, 이벤트 설계, 체인 연동, 배치 Job, 동시성 설계 | 20분 |
| [DB 설계](docs/03-database.md) | 24개 테이블의 ERD와 DDL, 관계 정의, 인덱스 설계 근거 | 15분 |
| [QA 문서](docs/04-qa.md) | 요구사항에 연결된 테스트 케이스 118건과 인수 테스트 | 10분 |
| [성능 측정 결과](docs/performance.md) | API 부하, 정산 100만 건, 결제 1,000만 건 조회의 측정값과 튜닝 기록 | 10분 |
| [Kubernetes 배포](docs/k8s.md) | 매니페스트 구성과 이유, 로컬 클러스터 종단 확인 절차 | 5분 |
| [개발 진행 방식](docs/process/work-packages.md) | 작업 단위 25개와 단위별 완료 조건 | 5분 |

## 아키텍처

```mermaid
flowchart LR
    merchant[가맹점 시스템]
    admin[백오피스 React]

    subgraph app[StablePG - Spring Boot 단일 배포]
        payment[결제·환불 API]
        ledger[원장]
        event[이벤트<br/>Outbox·컨슈머·DLQ]
        chain[체인 연동<br/>스캐너·수집·출금]
        adminapi[백오피스 API]
        batch[배치<br/>정산·대사·집계·만료]
    end

    mysql[(MySQL)]
    kafka[[Kafka]]
    giwa[GIWA Sepolia]

    merchant -->|REST, 웹훅| payment
    admin --> adminapi
    chain --> giwa
    app --> mysql
    event --> kafka
```

## 결제 한 건의 흐름

```mermaid
sequenceDiagram
    participant M as 가맹점
    participant P as 결제 API
    participant C as 체인 스캐너
    participant K as Kafka
    participant L as 원장
    participant B as 배치

    M->>P: 결제 생성 (멱등키)
    P-->>M: 입금 주소, 만료 시각
    Note over C: 구매자가 입금 주소로 토큰 전송
    C->>K: 입금 감지, 컨펌 충족 시 확정
    K->>P: 결제 승인
    P->>L: 승인 분개 (같은 트랜잭션)
    P-->>M: 승인 웹훅
    Note over C: EIP-7702 위임으로 수탁 지갑에 수집
    B->>L: 일 정산 확정, 지급
    B->>L: 원장·온체인·지급 내역 3자 대사
```

## 설계에서 다룬 문제

| 문제 | 설계 | 문서 |
| --- | --- | --- |
| 같은 요청이 여러 번 들어온다 | 멱등키와 유일 제약으로 생성 요청을 한 번만 반영 | [설계 10장](docs/02-design.md) |
| 같은 결제에 환불이 동시에 들어온다 | 조건부 갱신 한 문장으로 환불 한도를 예약 | [설계 10장](docs/02-design.md) |
| 상태는 바뀌었는데 이벤트가 유실된다 | 상태 변경, 분개, Outbox 기록을 한 트랜잭션으로 처리 | [설계 7장](docs/02-design.md) |
| 이벤트가 중복으로 도착한다 | 컨슈머별 처리 완료 기록으로 한 번만 반영 | [설계 7장](docs/02-design.md) |
| 이벤트로 잡히지 않는 입금이 있다 | 입금 주소 잔액을 원장과 대조하는 잔액 기준 대사 | [설계 9.5](docs/02-design.md) |
| 체인이 재구성되어 입금이 사라진다 | 블록 해시 비교로 감지하고 역분개로 복구 | [설계 8.2](docs/02-design.md) |
| 입금 주소마다 가스비를 넣어야 한다 | EIP-7702 위임과 릴레이어로 가스 없이 수집 | [설계 8.4](docs/02-design.md) |
| 출금이 두 번 나간다 | 서명한 트랜잭션을 먼저 저장하고 같은 nonce로 재전송 | [설계 8.5](docs/02-design.md) |
| 배치가 중간에 죽는다 | 기준일 단위 Job 인스턴스와 유일 제약 기반 재시작 | [설계 9장](docs/02-design.md) |
| 정산 금액이 맞는지 확인할 수 없다 | 모든 자금 이동을 복식부기 분개로 기록하고 정산 금액을 원장과 대조 | [설계 5장](docs/02-design.md) |

## 진행 상황

| 단계 | 범위 | 상태 |
| --- | --- | --- |
| 설계 | 요구사항, 설계, DB 설계, QA 문서 | 완료 |
| 1단계 | 결제, 원장, 체인 연동, 이벤트, 정산·대사 배치 | 진행 중 |
| 2단계 | 백오피스, 환불 승인 통제, 웹훅, 집계, 성능 측정, 장애 재현 | 진행 중 |
| 3단계 | DLQ 화면, 대시보드, 출금 재전송, Kubernetes | 진행 중 |

작업 단위별 진행 상황은 [docs/process/progress.md](docs/process/progress.md)에 기록합니다.

## 기술 스택

| 구분 | 사용 기술 |
| --- | --- |
| 서버 | Kotlin, JDK 21, Spring Boot 3, Spring Batch 5, Spring Data JPA |
| 저장소·메시징 | MySQL 8, Apache Kafka |
| 체인 | GIWA Sepolia (체인 ID 91342), EIP-7702, Solidity |
| 백오피스 | React, TypeScript |
| 테스트 | JUnit 5, Testcontainers, 로컬 EVM 노드 |
| 실행 | Docker Compose, Kubernetes(kind) |

## 실행 방법

Docker와 JDK 21이 필요합니다. 현재는 애플리케이션 골격(상태 확인, 추적 ID, 공통 오류 형식), 가맹점 API 인증, 결제 생성·조회·취소 API, 입금 감지와 승인, 수집, 출금 워커, 환불 요청·조회 API, 결제 만료 배치(1분마다), 정산 배치(매일 01:00, 확정과 지급 출금), 대사 배치(매일 02:00, 불일치 등록), 일별 집계(낮에는 이벤트로 갱신, 매일 02:30에 전일을 원장 기준으로 확정)와 불일치 처리 서비스(담당자 지정, 가맹점 귀속, 환불 전송, 역분개), 백오피스 API(로그인과 역할 권한, 결제 검색·상세, 환불 요청, 승인 요청과 승인·반려, 본인 요청 결과 조회, 불일치 조회·조치, 정산 조회·보류·보류 해제·지급 재시도, 배치 이력·수동 실행·재시작·멈춘 실행 정리, 가맹점 관리, 감사 로그, DLQ 조회·재처리, 대시보드 요약, 오래 확정되지 않은 출금 조회·재전송), 환불 승인 통제(금액·반복 건수 기준), 백오피스 화면(로그인, 결제, 승인 대기, 불일치, 정산, 배치, 가맹점, 출금 확인, DLQ, 대시보드), 가맹점 웹훅(결제 승인·만료, 환불 완료·실패, 정산 지급 완료), 운영 지표와 대시보드(Prometheus, Grafana)가 동작합니다. 백오피스 화면은 로컬 개발 서버나 Kubernetes 구성으로 띄우며 Docker Compose에는 들어 있지 않습니다. 백오피스의 감사 로그 화면은 아직 없습니다.

1. 루트에서 `.env.example`을 `.env`로 복사하고 값을 채웁니다. 기본값이 없는 설정이 비어 있으면 애플리케이션이 빠진 이름을 알리고 기동하지 않습니다. DB와 Kafka 접속 정보는 비워 두면 compose 값을 씁니다. `SIGNING_SECRET_KEK`는 32바이트 키를 Base64로 적은 값이어야 합니다(예: `openssl rand -base64 32`). `DEPOSIT_XPUB`는 입금 주소를 파생할 확장 공개키(xpub 또는 tpub)여야 하며, 주소는 `DEPOSIT_XPUB/{파생 번호}` 경로로 계산합니다. `DEPOSIT_SEED`는 같은 지갑의 BIP-32 시드(16~64바이트)를 16진수로 적은 값이고, `DEPOSIT_XPUB`는 그 시드의 `m/44'/60'/0'/0` 확장 공개키여야 합니다. 둘이 짝이 맞지 않으면 기동하지 않습니다. 새 짝은 `deploy/generate-deposit-keys.sh`로 만들 수 있습니다(테스트넷·로컬 전용, 화면에 한 번만 출력). `RELAYER_PRIVATE_KEY`는 32바이트 개인키를 16진수로 적은 값입니다. `SWEEP_DELEGATE_ADDRESS`에는 수탁 지갑과 릴레이어 주소로 배포한 `contracts/src/SweepDelegate.sol` 주소를 적습니다. `VAULT_PRIVATE_KEY`는 수탁 지갑의 32바이트 개인키를 16진수로 적은 값이며, 그 키의 주소가 `VAULT_ADDRESS`와 다르면 기동하지 않습니다. `ADMIN_JWT_SECRET`은 백오피스 로그인 토큰의 서명키로 32바이트 이상이어야 합니다(예: `openssl rand -base64 32`).
2. 전체 구성을 기동합니다.

   ```bash
   docker compose -f deploy/docker-compose.yml --env-file .env up -d --build
   ```

3. 상태를 확인합니다. 상태 확인과 지표는 API(8080)와 다른 관리 포트(8081)에 있고 이 컴퓨터에서만 열립니다. API 응답에는 `X-Trace-Id` 헤더로 추적 ID가 붙습니다.

   ```bash
   curl -i http://localhost:8081/actuator/health
   ```

4. 로컬 개발용 가맹점을 만듭니다. API 키와 서명 비밀키는 실행할 때 새로 만들어 화면에 한 번만 출력합니다.

   ```bash
   deploy/seed-merchant.sh <정산 지갑 주소> "로컬 가맹점" 100
   ```

   가맹점 API는 `X-Api-Key`, `X-Timestamp`(Unix 초), `X-Signature`(HMAC-SHA256(timestamp + method + path + body)의 소문자 16진수, path에는 쿼리 문자열 포함) 헤더로 인증합니다.

   웹훅을 받으려면 네 번째 인자로 주소를 줍니다. 주소가 없는 가맹점에는 보내지 않습니다. 기본으로 `https` 공인 주소만 쓸 수 있으므로, 아래처럼 로컬 수신 서버를 쓰려면 `.env`에 `WEBHOOK_ALLOW_INTERNAL_URL=true`를 넣고 애플리케이션을 다시 기동합니다. 로컬 개발에서만 켭니다.

   ```bash
   deploy/seed-merchant.sh <정산 지갑 주소> "로컬 가맹점" 100 http://host.docker.internal:9000/webhook
   ```

   수신 서버는 `X-StablePG-Signature`가 `X-StablePG-Timestamp` 값과 요청 본문을 이어 붙인 문자열의 HMAC-SHA256(서명 비밀키, 소문자 16진수)과 같은지 확인하고 2xx로 답합니다. 다른 응답이면 1분, 5분, 30분, 2시간, 6시간 뒤에 다시 보냅니다. 같은 웹훅이 두 번 올 수 있으므로 본문의 `eventId`로 중복을 거릅니다.

   웹훅이 없던 버전으로 이미 운영하던 환경이라면, 처음 올릴 때 Kafka에 남은 과거 이벤트까지 웹훅으로 나갑니다. 원하지 않으면 애플리케이션을 멈춘 상태에서 시작 위치를 끝으로 옮긴 뒤 새 버전을 기동합니다. 새로 설치하는 환경에서는 필요 없습니다.

   ```bash
   docker compose -f deploy/docker-compose.yml --env-file .env exec kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --group webhook-sender --topic stablepg.payment --topic stablepg.settlement --reset-offsets --to-latest --execute
   ```

5. 백오피스 계정을 만듭니다. 비밀번호(12자 이상)는 화면에 보이지 않게 입력받고, DB에는 BCrypt 해시만 저장합니다. 역할은 운영자(`OPERATOR`)와 승인자(`APPROVER`)입니다.

   ```bash
   deploy/seed-admin.sh <로그인 아이디> APPROVER
   ```

   `POST /admin/v1/auth/login`에 `{"loginId": "...", "password": "..."}`를 보내 받은 `accessToken`을 이후 요청의 `Authorization: Bearer` 헤더에 넣습니다. 토큰은 8시간 동안 유효하며, 역할을 바꾸거나 계정을 지우면 이미 발급한 토큰에도 바로 적용됩니다.

6. 백오피스 화면을 띄웁니다. Node.js 24에서 확인했습니다. 서버(`localhost:8080`)가 떠 있어야 하고, 금액 소수 자릿수는 루트 `.env`의 `TOKEN_DECIMALS`를 읽습니다. 값을 바꾸면 화면도 다시 띄워야 합니다.

   ```bash
   npm --prefix admin-web ci
   ```

   ```bash
   npm --prefix admin-web run dev
   ```

   `http://localhost:5173`에서 5번에서 만든 계정으로 로그인합니다. 화면의 시각은 한국 시간입니다.

7. 운영 지표를 봅니다. 2번에서 함께 뜬 Grafana를 `http://localhost:3000`에서 로그인 없이 엽니다(보기 전용, 이 컴퓨터에서만 접속). API 응답 시간, 체인 처리 지연, 컨슈머 적체, Outbox 미발행 건수, 배치 처리 시간, 미해결 불일치 건수가 나옵니다. 대시보드 정의는 `deploy/observability/`에 있습니다. 지표 원본은 `http://localhost:8081/actuator/prometheus`이며 인증이 없으므로 이 포트를 외부에 공개하지 않습니다.

   로그는 `수준 [추적 ID] [결제 키]` 형식입니다. 결제 키로 찾으면 API, 스캐너, 컨슈머, 수집 워커의 처리 경로가 이어서 나옵니다. 컨슈머 로그의 추적 ID는 이벤트의 `eventId`입니다.

   ```bash
   docker compose -f deploy/docker-compose.yml --env-file .env logs app --no-log-prefix | grep <paymentKey>
   ```

8. (선택) 성능 측정용 합성 거래를 만듭니다. 인자는 결제 건수, 가맹점 수, 시작일, 종료일입니다. 측정 전용 DB에서만 쓰며, API로 만든 결제가 있는 DB에서는 거부됩니다. 이 데이터로 정산을 돌리면 무작위 주소로 지급 출금이 만들어지므로 실제 테스트넷 RPC에 연결하지 않습니다. 측정 방법과 결과는 [docs/performance.md](docs/performance.md)에 있습니다.

   ```bash
   deploy/sample-data.sh 1000000 100 2026-01-10 2026-01-10
   ```

9. (선택) 설계 10.2의 장애를 재현합니다. 각 스크립트는 로컬 EVM 노드와 toxiproxy를 더한 별도 compose 프로젝트를 띄우고, 장애를 넣고, 정산과 대사를 돌린 뒤 환경을 지웁니다. 2번에서 띄운 환경과 포트가 겹치므로 먼저 내립니다. 자세한 내용은 [deploy/chaos/README.md](deploy/chaos/README.md)에, 재현 기록은 [docs/postmortem/](docs/postmortem/README.md)에 있습니다.

   ```bash
   deploy/chaos/02-consumer-outage.sh
   ```

10. (선택) Kubernetes에 배포합니다. 아래 스크립트는 kind로 로컬 클러스터를 새로 만들고, 로컬 EVM 노드를 붙여 결제부터 대사까지의 흐름을 확인한 뒤 클러스터를 지웁니다. Docker, kind, kubectl, Python 3, OpenSSL, JDK 21이 필요합니다. 직접 배포하는 방법은 [docs/k8s.md](docs/k8s.md)에 있습니다.

    ```bash
    deploy/k8s/e2e.sh
    ```

테스트는 `server/`에서 `./gradlew test`로 실행합니다. 통합 테스트는 Testcontainers로 MySQL을 띄우므로 Docker가 실행 중이어야 합니다. 백오피스 화면 테스트는 `npm --prefix admin-web test`로 실행합니다. 1단계 인수 테스트(QA 7.1의 케이스와 로컬 EVM 노드 종단 흐름)만 돌리려면 `./gradlew acceptanceTest`를 실행합니다. GIWA Sepolia에서 같은 흐름을 수동으로 확인하는 절차는 [docs/e2e-testnet.md](docs/e2e-testnet.md)에 있으며, 아직 실행하지 않았습니다.

## 저장소 구조

```
stable-pg/
  README.md          이 문서
  docs/              설계 문서 (먼저 볼 문서)
  server/            Kotlin, Spring Boot 서버
  contracts/         수집 컨트랙트
  admin-web/         React 백오피스
  deploy/            Docker Compose, Kubernetes
```

## 개발 방식

설계 문서를 먼저 작성하고, 작업 단위와 완료 조건을 정한 지시서에 따라 코딩 에이전트(Claude Code)로 구현합니다. 작업 단위마다 QA 문서의 테스트 케이스를 자동 테스트로 작성해 통과해야 다음 단위로 넘어갑니다. 에이전트에게 준 규칙은 [CLAUDE.md](CLAUDE.md)에, 작업 단위는 [docs/process/work-packages.md](docs/process/work-packages.md)에 있습니다.

## 범위에서 제외한 것

메인넷과 실제 자금, 가맹점 가입 심사와 KYC/AML, 법정화폐 환전, 구매자용 지갑 앱, 운영 수준의 키 관리(HSM, MPC)는 다루지 않습니다.
