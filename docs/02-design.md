# StablePG 설계 문서

## 1. 설계 개요

StablePG는 단일 Spring Boot 애플리케이션으로 결제, 원장, 체인 연동, 정산, 대사, 백오피스 API를 제공한다. 이 문서는 [StablePG 요구사항 정의서](01-requirements.md)의 요구사항 ID를 기준으로 데이터 모델, API, 이벤트, 배치를 설계한다.

### 1.1 설계 원칙

- 금액 판단의 기준은 원장이다. 집계 테이블과 정산 금액은 원장에서 언제든 다시 산출할 수 있어야 한다.
- 상태 변경, 분개, Outbox 기록은 하나의 DB 트랜잭션으로 묶는다.
- RPC 호출, Kafka 발행, 웹훅 발송은 DB 트랜잭션 밖에서 수행한다.
- 모든 쓰기는 유일 제약으로 멱등하게 만든다. 재시도와 중복 수신을 정상 경로로 취급한다.
- 체인은 신뢰하지 않는 외부 원천으로 본다. 이벤트 수집과 잔액 대사를 함께 사용한다.

### 1.2 기술 스택

| 구분 | 선택 |
| --- | --- |
| 언어·런타임 | Kotlin, JDK 21 |
| 프레임워크 | Spring Boot 3, Spring Batch 5, Spring Data JPA |
| 저장소 | MySQL 8 (InnoDB) |
| 메시징 | Apache Kafka |
| 체인 | GIWA Sepolia (체인 ID 91342), Alchemy RPC |
| 백오피스 | React, TypeScript |
| 테스트 | JUnit 5, Testcontainers (MySQL, Kafka), 로컬 EVM 노드 |
| 실행 | docker compose, 3단계에서 Kubernetes |

### 1.3 구현 전 확인 사항

- [ ] 사용할 JVM 이더리움 라이브러리가 EIP-7702 트랜잭션 서명을 지원하는지 확인한다. 지원하지 않으면 서명 모듈만 별도 구현한다.
- [ ] 결제 토큰의 심볼과 소수 자릿수를 컨트랙트에서 조회해 설정값으로 고정한다.
- [ ] 입금 확정 기준을 컨펌 수로 할지, 노드의 safe 또는 finalized 블록 기준으로 할지 정한다. 이 문서는 컨펌 수 설정값을 기본으로 한다.

## 2. 아키텍처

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

가맹점 요청과 백오피스 요청은 같은 애플리케이션의 서로 다른 API로 들어온다. 체인과의 통신은 체인 연동 모듈만 담당하고, 모듈 사이의 비동기 처리는 Outbox를 거쳐 Kafka로 전달한다.

| 모듈 | 책임 | 주요 요구사항 |
| --- | --- | --- |
| 결제·환불 API | 결제 상태 머신, 환불 한도와 승인 통제, 가맹점 인증, 웹훅 | PAY-01\~14 |
| 원장 | 분개 기록, 차대 합계 검증, 계정 잔액 조회 | LED-01\~07 |
| 이벤트 | Outbox 릴레이, 멱등 컨슈머, DLQ | EVT-01\~06 |
| 체인 연동 | 블록 스캔, 리오그 처리, 주소 파생, 수집, 출금 | CHN-01\~15 |
| 배치 | 정산, 대사, 집계, 결제 만료 | STL, REC, AGG, BAT |
| 백오피스 API | 조회, 승인 요청, 불일치 처리, 배치 제어, 감사 로그 | ADM-01\~11 |

## 3·4. 데이터 모델

ERD, 관계 정의, 전체 DDL, 인덱스 설계는 [StablePG DB 설계](03-database.md) 문서로 분리했다. 이 문서의 나머지 장은 그 문서의 테이블과 컬럼 이름을 그대로 사용한다.

## 5. 원장 설계

### 5.1 계정

수탁 자산은 보관 위치에 따라 둘로 나눈다. 수집 전후 이동을 원장에 남기고(CHN-14), 위치별 온체인 잔액과 대사하기 위함이다(REC-06).

| 계정 코드 | 성격 | 의미 |
| --- | --- | --- |
| CUSTODY\_DEPOSIT | 자산 | 입금 주소에 남아 있는 토큰 |
| CUSTODY\_VAULT | 자산 | 수탁 지갑에 있는 토큰 |
| MERCHANT\_PAYABLE | 부채 | 가맹점 미정산금. 가맹점별로 구분 |
| REFUND\_PAYABLE | 부채 | 전송 중인 환불 |
| PAYOUT\_PAYABLE | 부채 | 전송 중인 정산 지급 |
| SUSPENSE | 부채 | 주인이 정해지지 않은 미확인 입금 |
| FEE\_REVENUE | 수익 | 수수료 수익 |

가스비는 릴레이어·수탁 지갑의 ETH로 지불하며 토큰 원장의 범위 밖이다.

### 5.2 분개 규칙

A는 승인액, F는 수수료, R은 환불액, f는 환급 수수료, P는 정산 지급액, X는 미확인 입금액, S는 확정된 수집 전송액(수집 시점 입금 주소 잔액 전부)이다.

| 분개 이름(txn\_type) | 발생 시점 | 차변 | 대변 |
| --- | --- | --- | --- |
| PAYMENT\_APPROVED | 결제 승인 | CUSTODY\_DEPOSIT A | MERCHANT\_PAYABLE A−F, FEE\_REVENUE F |
| SWEEP\_CONFIRMED | 수집 확정 | CUSTODY\_VAULT S | CUSTODY\_DEPOSIT S |
| REFUND\_ACCEPTED | 환불 전송 개시 | MERCHANT\_PAYABLE R−f, FEE\_REVENUE f | REFUND\_PAYABLE R |
| REFUND\_COMPLETED | 환불 전송 확정 | REFUND\_PAYABLE R | CUSTODY\_VAULT R |
| REFUND\_FAILED | 환불 전송 실패 | REFUND\_PAYABLE R | MERCHANT\_PAYABLE R−f, FEE\_REVENUE f |
| SETTLEMENT\_CONFIRMED | 정산 확정 | MERCHANT\_PAYABLE P | PAYOUT\_PAYABLE P |
| PAYOUT\_COMPLETED | 정산 지급 확정 | PAYOUT\_PAYABLE P | CUSTODY\_VAULT P |
| PAYOUT\_FAILED | 정산 지급 실패 | PAYOUT\_PAYABLE P | MERCHANT\_PAYABLE P |
| SUSPENSE\_RECEIVED | 과다·중복·지연·미감지 입금 등록 | CUSTODY\_DEPOSIT X | SUSPENSE X |
| SUSPENSE\_TO\_MERCHANT | 운영자가 가맹점 귀속 또는 수동 승인 | SUSPENSE X | MERCHANT\_PAYABLE X−F, FEE\_REVENUE F |
| SUSPENSE\_TO\_REFUND | 운영자가 환불 처리(불일치 환불 전송 개시) | SUSPENSE X | REFUND\_PAYABLE X |
| SUSPENSE\_REFUND\_COMPLETED | 불일치 환불 전송 확정 | REFUND\_PAYABLE X | CUSTODY\_VAULT X |
| SUSPENSE\_REFUND\_FAILED | 불일치 환불 전송 실패 | REFUND\_PAYABLE X | SUSPENSE X |
| PAYMENT\_REVERTED | 리오그로 입금 소실 | MERCHANT\_PAYABLE A−F, FEE\_REVENUE F | CUSTODY\_DEPOSIT A |

### 5.3 계산 규칙

- 수수료 F는 A × fee\_rate\_bps ÷ 10000의 소수점 이하를 버린 값이다.
- 부분 환불의 환급 수수료 f는 F × R ÷ A의 소수점 이하를 버린 값이다. 마지막 환불로 누적 환불액이 A에 도달하면 남은 수수료 전부를 환급한다.
- 한 분개 묶음의 차변 합과 대변 합이 다르면 저장을 거부한다.
- 같은 원인으로 같은 분개가 두 번 기록되지 않도록 ledger\_txn의 (txn\_type, ref\_type, ref\_id, attempt) 유일 제약을 사용한다. attempt는 정산 지급 회차, 불일치 환불 회차, 결제 승인 회차이며, 정산 지급 분개(SETTLEMENT\_CONFIRMED, PAYOUT\_COMPLETED, PAYOUT\_FAILED), 불일치 환불 분개(SUSPENSE\_TO\_REFUND, SUSPENSE\_REFUND\_COMPLETED, SUSPENSE\_REFUND\_FAILED), 결제 승인 분개(PAYMENT\_APPROVED, PAYMENT\_REVERTED) 외에는 항상 0이다.
- 지급이 실패해 재시도하면 PAYOUT\_FAILED로 MERCHANT\_PAYABLE에 돌아간 지급액을 다음 회차의 SETTLEMENT\_CONFIRMED로 다시 묶는다. 같은 회차의 PAYOUT\_COMPLETED 또는 PAYOUT\_FAILED가 그 회차를 끝낸다.
- 불일치 환불이 실패하면 SUSPENSE\_REFUND\_FAILED로 미확인 입금(SUSPENSE)에 되돌리고, 운영자가 다시 환불하면 다음 회차의 SUSPENSE\_TO\_REFUND로 다시 묶는다.
- 리오그로 PAYMENT\_REVERTED를 기록한 결제가 다시 승인되면 다음 회차의 PAYMENT\_APPROVED로 기록한다. 같은 회차의 PAYMENT\_REVERTED가 그 회차의 승인을 취소한다.
- 수탁 지갑에서 직접 환불할 잔액이 부족하면 수집이 끝날 때까지 출금을 대기시킨다.

## 6. API 명세

### 6.1 공통 규칙

- 가맹점 API의 기본 경로는 /api/v1, 백오피스 API는 /admin/v1이다. 본문은 JSON이다.
- 금액은 토큰 최소 단위의 정수를 문자열로 주고받는다.
- 가맹점 인증은 세 개의 헤더로 한다. X-Api-Key는 가맹점 식별, X-Timestamp는 요청 시각(허용 오차 5분), X-Signature는 서명 비밀키로 계산한 HMAC-SHA256(timestamp + method + path + body)이다.
- 생성 요청(결제 생성, 환불 요청)은 Idempotency-Key 헤더가 필수다. 같은 키에 같은 본문이면 최초 응답을 반환하고, 본문이 다르면 409를 반환한다.
- 백오피스 인증은 로그인으로 발급한 토큰을 Authorization 헤더로 전달한다. 역할은 토큰 값이 아니라 요청마다 admin\_user에서 읽으므로, 역할을 바꾸거나 계정을 지우면 이미 발급한 토큰에도 바로 적용된다.
- 목록 조회는 cursor와 size로 페이지를 넘긴다.

오류 응답은 다음 형식을 따른다.

```json
{ "code": "REFUND_AMOUNT_EXCEEDED", "message": "환불 가능 금액을 초과했습니다.", "traceId": "01JE..." }
```

| HTTP | code | 상황 |
| --- | --- | --- |
| 400 | INVALID\_REQUEST | 필수 값 누락, 형식 오류 |
| 401 | INVALID\_SIGNATURE | API 키 또는 서명 불일치, 시각 오차 초과 |
| 401 | UNAUTHORIZED | 백오피스 로그인 실패, 토큰 없음·위조·만료, 없어진 계정 |
| 403 | FORBIDDEN | 백오피스 역할 부족 |
| 404 | PAYMENT\_NOT\_FOUND, REFUND\_NOT\_FOUND | 대상 없음 |
| 404 | RESOURCE\_NOT\_FOUND | 백오피스 대상 없음(정산, 불일치, 가맹점, 승인 요청, 배치 실행) |
| 409 | IDEMPOTENCY\_CONFLICT | 같은 멱등키에 다른 본문 |
| 409 | DUPLICATE\_ORDER\_NO | 같은 주문번호의 결제가 이미 있음 |
| 409 | INVALID\_PAYMENT\_STATUS | 현재 상태에서 허용되지 않는 요청 |
| 422 | REFUND\_AMOUNT\_EXCEEDED | 누적 환불액이 승인액 초과 |
| 403 | APPROVAL\_SELF\_NOT\_ALLOWED | 요청자와 승인자가 같음 |
| 409 | APPROVAL\_NOT\_PENDING | 이미 승인되거나 반려된 승인 요청 |
| 409 | INVALID\_STATUS | 백오피스 대상의 현재 상태에서 허용되지 않는 작업, 같은 대상에 대기 중인 승인 요청이 있음 |

### 6.2 가맹점 API

| 메서드 | 경로 | 설명 | 요구사항 |
| --- | --- | --- | --- |
| POST | /api/v1/payments | 결제 생성 | PAY-01, PAY-02 |
| GET | /api/v1/payments/{paymentKey} | 결제 조회 | PAY-03 |
| GET | /api/v1/payments?orderNo= | 주문번호로 결제 조회 | PAY-03 |
| POST | /api/v1/payments/{paymentKey}/cancel | 결제 취소 | PAY-06 |
| POST | /api/v1/payments/{paymentKey}/refunds | 환불 요청 | PAY-08, PAY-09 |
| GET | /api/v1/refunds/{refundKey} | 환불 조회 | PAY-09 |
| GET | /api/v1/settlements?date= | 기준일 정산 조회 | STL-06 |
| GET | /api/v1/settlements/{id}/items | 정산 명세 조회 | STL-06 |

결제 생성 요청과 응답은 다음과 같다.

```json
POST /api/v1/payments
{ "orderNo": "ORD-20261204-0001", "amount": "25000000" }

201 Created
{
  "paymentKey": "01JE8Z6Q3W9M4T7X2K5N8R1VBC",
  "orderNo": "ORD-20261204-0001",
  "amount": "25000000",
  "status": "REQUESTED",
  "depositAddress": "0x...",
  "tokenAddress": "0x1E743C166FaeeEe5b840A471a6760535AE4076B0",
  "chainId": 91342,
  "expiresAt": "2026-12-04T01:15:00+09:00"
}
```

환불 요청과 응답은 다음과 같다.

```json
POST /api/v1/payments/{paymentKey}/refunds
{ "amount": "10000000", "toAddress": "0x...", "reason": "부분 취소" }

202 Accepted
{
  "refundKey": "01JE8ZC2H5...",
  "paymentKey": "01JE8Z6Q3W9M4T7X2K5N8R1VBC",
  "amount": "10000000",
  "status": "SENDING",
  "reason": "부분 취소",
  "txHash": null
}
```

reason은 선택값이며 200자까지 refund.reason에 저장한다. 같은 멱등키에 reason이 다르면 다른 요청으로 본다.

통제 대상 환불(PAY-10)은 status가 PENDING\_APPROVAL로 반환되고, 승인자 승인 후 SENDING으로 바뀐다.

### 6.3 웹훅

| 이벤트 | 발송 시점 | 주요 본문 |
| --- | --- | --- |
| payment.approved | 결제 승인 | paymentKey, orderNo, amount, txHash, approvedAt |
| payment.expired | 결제 만료 | paymentKey, orderNo |
| refund.completed | 환불 전송 확정 | refundKey, paymentKey, amount, txHash |
| refund.failed | 환불 전송 실패 | refundKey, paymentKey, amount |
| settlement.paid | 정산 지급 확정 | settlementId, settleDate, payoutAmount, txHash |

- X-StablePG-Timestamp 헤더에 보내는 시각(Unix 초)을, X-StablePG-Signature 헤더에 서명 비밀키로 계산한 HMAC-SHA256(timestamp + body)를 싣는다. 재시도할 때마다 새 시각으로 서명한다.
- 2xx가 아니면 1분, 5분, 30분, 2시간, 6시간 간격으로 최대 5회 재시도한다. 첫 발송까지 여섯 번 모두 실패하면 FAILED로 끝낸다.
- 본문의 eventId는 재시도해도 같다. 가맹점은 eventId로 중복을 걸러야 한다.
- 웹훅 주소는 https 공인 주소만 허용한다. 등록할 때와 보내기 직전에 검사하고, 내부 주소로는 보내지 않는다. 로컬 개발과 테스트에서만 WEBHOOK\_ALLOW\_INTERNAL\_URL로 푼다.

### 6.4 백오피스 API

| 메서드 | 경로 | 설명 | 권한 | 요구사항 |
| --- | --- | --- | --- | --- |
| POST | /admin/v1/auth/login | 로그인 | 전체 | ADM-01 |
| GET | /admin/v1/payments | 결제 검색(기간, 가맹점, 상태, 주문번호, 트랜잭션 해시) | 운영자 | ADM-02 |
| GET | /admin/v1/payments/{paymentKey} | 결제 상세(상태 이력, 분개, 환불, 온체인 전송) | 운영자 | ADM-03 |
| POST | /admin/v1/payments/{paymentKey}/refunds | 환불 요청 | 운영자 | ADM-04 |
| GET | /admin/v1/approvals | 승인 대기 목록 | 승인자 | ADM-04 |
| GET | /admin/v1/approvals/mine | 본인이 올린 승인 요청과 처리 결과(최신순) | 운영자 | ADM-04 |
| POST | /admin/v1/approvals/{id}/approve | 승인 | 승인자 | ADM-04 |
| POST | /admin/v1/approvals/{id}/reject | 반려 | 승인자 | ADM-04 |
| GET | /admin/v1/mismatches | 불일치 목록(유형, 상태, 가맹점) | 운영자 | ADM-05 |
| POST | /admin/v1/mismatches/{id}/assign | 담당자 지정, 조사 중으로 변경 | 운영자 | ADM-05 |
| POST | /admin/v1/mismatches/{id}/resolve | 조치 유형과 사유를 기록하고 해결 | 운영자 | ADM-05 |
| GET | /admin/v1/settlements | 정산 목록(기준일, 가맹점, 상태) | 운영자 | ADM-06 |
| GET | /admin/v1/settlements/{id} | 정산 상세와 명세 | 운영자 | ADM-06 |
| POST | /admin/v1/settlements/{id}/hold | 정산 보류 | 운영자 | ADM-06 |
| POST | /admin/v1/settlements/{id}/release | 보류 해제 요청(승인 필요) | 운영자 | ADM-06 |
| POST | /admin/v1/settlements/{id}/retry-payout | 지급 재시도 | 운영자 | ADM-06 |
| GET | /admin/v1/batch/executions | 배치 실행 이력 | 운영자 | ADM-07 |
| POST | /admin/v1/batch/jobs/{jobName}/run | 기준일을 지정해 수동 실행 | 운영자 | ADM-07 |
| POST | /admin/v1/batch/executions/{id}/restart | 실패한 실행 재시작 | 운영자 | ADM-07 |
| POST | /admin/v1/batch/executions/{id}/abandon | 멈춘 실행을 FAILED로 정리(9.2) | 승인자 | ADM-07 |
| GET | /admin/v1/withdrawals | 오래 확정되지 않은 출금 목록(8.5) | 운영자 | CHN-07 |
| POST | /admin/v1/withdrawals/{id}/resend | 같은 nonce로 수수료를 올려 재전송 | 운영자 | CHN-07 |
| GET | /admin/v1/dlq | DLQ 이벤트 목록 | 운영자 | ADM-08 |
| POST | /admin/v1/dlq/{eventId}/reprocess | DLQ 이벤트 재처리 | 운영자 | ADM-08 |
| GET | /admin/v1/merchants | 가맹점 목록 | 운영자 | ADM-09 |
| PATCH | /admin/v1/merchants/{id} | 수수료율, 웹훅 주소 변경 | 운영자 | ADM-09 |
| POST | /admin/v1/merchants/{id}/settlement-address | 정산 지갑 변경 요청(승인 필요) | 운영자 | ADM-09 |
| POST | /admin/v1/merchants/{id}/api-keys/rotate | API 키 재발급 | 운영자 | ADM-09 |
| GET | /admin/v1/dashboard/summary | 일 거래액, 미해결 불일치, 정산 대기 금액, 체인 지연 | 운영자 | ADM-10 |
| GET | /admin/v1/audit-logs | 감사 로그 조회 | 승인자 | ADM-11 |

불일치 해결 요청의 resolutionType은 MANUAL\_MATCH, REFUND, REVERSAL, ASSIGN\_TO\_MERCHANT, NO\_ACTION 중 하나이며, 원장에 영향을 주는 유형은 5.2의 분개를 함께 기록한다. REFUND는 돌려보낼 주소(refundAddress)를 함께 받는다.

불일치 응답과 정산 명세에는 결제 상세로 이어지도록 paymentKey를 함께 준다. 환불 명세의 paymentKey는 원 결제의 것이고, 결제와 이어지지 않은 불일치는 null이다.

## 7. 이벤트 설계

### 7.1 토픽

| 토픽 | 파티션 키 | 이벤트 유형 |
| --- | --- | --- |
| stablepg.chain.transfer | 입금 주소 | transfer.detected, transfer.confirmed, transfer.orphaned |
| stablepg.payment | paymentKey | payment.approved, payment.expired, payment.canceled, payment.reverted, refund.accepted, refund.completed, refund.failed |
| stablepg.settlement | 가맹점 ID | settlement.confirmed, settlement.paid, settlement.payout\_failed |
| stablepg.recon | 가맹점 ID | mismatch.opened, mismatch.resolved |
| {토픽}.dlq | 원본과 동일 | 재시도 한도를 넘긴 이벤트 |

환불 이벤트는 결제와 같은 키를 사용해 한 결제의 승인과 환불 순서를 보장한다(EVT-04).

DLQ 토픽의 보관 기간은 30일이다(stablepg.event.dlq-retention-days). 백오피스의 DLQ 목록은 이 토픽을 읽으므로, 보관 기간이 지난 이벤트는 조회하거나 재처리할 수 없다. 이미 있는 토픽도 기동할 때 이 값으로 맞춘다.

### 7.2 이벤트 형식

```json
{
  "eventId": "7c1f0a2e-...",
  "type": "payment.approved",
  "occurredAt": "2026-12-04T01:02:03.123+09:00",
  "aggregateKey": "01JE8Z6Q3W9M4T7X2K5N8R1VBC",
  "payload": { "merchantId": 1, "amount": "25000000", "feeAmount": "250000", "txHash": "0x..." }
}
```

### 7.3 Outbox 릴레이

1. 도메인 서비스가 상태 변경과 같은 트랜잭션에서 outbox\_event에 행을 추가한다.
2. 릴레이가 0.5초마다 published\_at이 비어 있는 행을 id 순으로 잠금 조회(FOR UPDATE SKIP LOCKED)한다.
3. Kafka 발행이 성공한 행만 published\_at을 채운다.
4. 발행 후 갱신 전에 중단되면 같은 이벤트가 다시 발행된다. 중복은 컨슈머가 걸러 낸다.
5. 발행 완료 후 7일이 지난 행은 정리 작업으로 삭제한다.

### 7.4 컨슈머

| 컨슈머 그룹 | 구독 토픽 | 하는 일 | 요구사항 |
| --- | --- | --- | --- |
| payment-matcher | stablepg.chain.transfer | 입금을 결제와 매칭해 입금 감지·승인·복구 처리. 매칭되지 않으면 불일치 등록 | PAY-04, PAY-05, PAY-07 |
| sweep-requester | stablepg.payment, stablepg.recon | 승인된 결제와, 수집 후 다시 들어온 입금(중복·지연 입금 불일치)의 수집 요청 생성 | CHN-11, CHN-15 |
| webhook-sender | stablepg.payment, stablepg.settlement | 웹훅 발송과 재시도 예약 | PAY-12 |
| stat-aggregator | stablepg.payment | 일별 집계 증분 갱신 | AGG-01 |
| settlement-holder | stablepg.recon | 미해결 불일치 가맹점의 정산 자동 보류 | STL-09 |

- 컨슈머는 처리와 같은 트랜잭션에서 processed\_event에 (컨슈머 그룹, eventId)를 추가한다. 유일 제약 위반이면 이미 처리한 이벤트로 보고 건너뛴다(EVT-03).
- 오프셋은 처리 트랜잭션 커밋 후 수동 커밋한다.
- 처리 실패 시 1초, 5초, 30초 간격으로 3회 재시도하고, 계속 실패하면 DLQ 토픽으로 보낸다(EVT-05).
- DLQ 재처리는 요청을 감사 로그에 먼저 커밋한 뒤 원래 토픽에 발행한다. 발행 결과를 받지 못하면 발행 여부를 알 수 없는 것으로 안내한다. 두 번 발행돼도 eventId로 한 번만 반영된다.
- 웹훅 발송과 집계는 결제 처리 경로와 다른 컨슈머 그룹이므로, 이들이 지연되거나 실패해도 승인 처리에 영향을 주지 않는다(EVT-06).

## 8. 체인 연동 설계

### 8.1 블록 스캐너

1. scan\_cursor의 다음 블록부터 최신 블록까지를 구간으로 잡는다. 한 번에 처리하는 구간 크기는 설정값으로 둔다.
2. 구간 첫 블록의 부모 해시를 scanned\_block의 직전 블록 해시와 비교한다. 다르면 8.2의 리오그 처리를 먼저 한다.
3. 결제 토큰 컨트랙트의 Transfer 로그를 구간 단위로 조회한다.
4. 수신 주소가 입금 주소이면 DEPOSIT, 송신이 입금 주소이고 수신이 수탁 지갑이면 SWEEP, 송신이 수탁 지갑이면 WITHDRAWAL로 분류해 chain\_transfer에 저장한다. (tx\_hash, log\_index) 유일 제약으로 재수집을 흡수한다.
5. 전송 저장, Outbox 기록(transfer.detected), 커서 갱신을 한 트랜잭션으로 커밋한다.
6. 블록 번호가 최신 블록에서 컨펌 수만큼 뒤에 있는 DETECTED 전송을 CONFIRMED로 바꾸고 transfer.confirmed를 발행한다.

스캐너는 단일 인스턴스로 실행한다. 최신 블록과 커서의 차이를 지표로 노출한다(CHN-08).

스캐너 설정값은 GIWA Sepolia 기준으로 아래와 같이 둔다. GIWA Sepolia는 OP Stack 기반이며 블록 시간은 약 1초다. 스캐너는 1초마다 실행된다.

| 설정 | 값 | 근거 |
| --- | --- | --- |
| CONFIRMATIONS (stablepg.chain.confirmations) | 10 | 입금에서 승인까지 약 10초. 시퀀서가 만든 블록이 L1에 게시되기 전 몇 블록 재구성될 수 있다고 보고 여유를 둔다. 그보다 깊은 재구성은 8.2 리오그 처리와 대사가 잡는다 |
| SCAN\_BATCH\_BLOCKS (stablepg.chain.scan-batch-blocks) | 10 | Alchemy 무료 요금제의 eth\_getLogs 조회 구간 한도가 10블록이다. 1초마다 최대 10블록을 읽으므로 블록 생성 속도보다 빠르게 따라잡는다 |

로컬 자동 테스트는 컨펌 수 3, 구간 5블록으로 줄여 실행한다. 입금 확정을 노드의 safe 또는 finalized 블록 기준으로 바꿀지는 1.3의 확인 사항으로 남긴다.

### 8.2 리오그 처리

1. scanned\_block을 뒤에서부터 노드의 블록 해시와 비교해 마지막으로 일치하는 블록을 찾는다.
2. 그 이후 블록에서 수집한 전송을 ORPHANED로 바꾸고 transfer.orphaned를 발행한다.
3. 커서를 일치 블록으로 되돌리고 다시 수집한다.
4. payment-matcher는 transfer.orphaned를 받으면 입금 감지 상태의 결제를 요청 상태로 되돌린다. 이미 승인된 결제면 PAYMENT\_REVERTED 분개를 기록하고 소실 트랜잭션 불일치를 등록한 뒤 결제를 요청 상태로 되돌리고 payment.reverted를 발행한다.
5. payment-matcher는 이벤트를 처리할 때 전송의 현재 상태를 확인하고, 이벤트가 이미 지난 상태를 가리키면 결제를 바꾸지 않고 처리 완료로 기록한다. DLQ에 있던 이벤트는 그 사이 전송 상태가 바뀐 뒤에 재처리될 수 있기 때문이다. transfer.detected는 ORPHANED면, transfer.confirmed는 CONFIRMED가 아니면, transfer.orphaned는 다시 CONFIRMED가 됐으면 건너뛴다.

### 8.3 입금 주소 파생

- 주소는 BIP-32 확장 공개키에서 파생한다. 결제 API는 확장 공개키만 설정으로 받아 주소를 계산한다(CHN-09).
- 파생 번호는 DB 시퀀스로 발급하고 payment.derivation\_index에 저장한다. 유일 제약으로 재사용을 막는다(CHN-10).
- 시드는 서명 모듈만 환경 변수로 읽는다. 서명 모듈은 수집에 필요한 EIP-7702 위임 서명만 만든다(CHN-13).

### 8.4 EIP-7702 수집

1. sweep-requester가 승인된 결제에 대해 sweep 행을 REQUESTED로 만든다.
2. 수집 워커가 서명 모듈에 해당 입금 주소의 위임 서명을 요청한다. 위임 대상은 수집 컨트랙트 주소다.
3. 릴레이어 지갑이 위임 서명을 실은 트랜잭션을 보낸다. 수신자는 입금 주소, 호출은 수집 함수다. 가스비는 릴레이어가 낸다(CHN-11).
4. 스캐너가 SWEEP 전송을 확정하면 sweep을 CONFIRMED로 바꾸고 SWEEP\_CONFIRMED 분개를 기록한다(CHN-14).
5. 이미 위임된 주소에 다시 입금이 들어오면 위임 서명 없이 수집 함수만 호출한다(CHN-15).

수집 컨트랙트는 다음을 만족해야 한다(CHN-12).

- 수탁 지갑 주소와 릴레이어 주소를 배포 시 고정하고 변경할 수 없게 한다.
- 수집 함수는 릴레이어만 호출할 수 있다.
- 수집 함수는 지정한 토큰의 잔액 전부를 수탁 지갑으로만 전송한다.
- 그 외 임의 호출 기능을 두지 않는다.

### 8.5 출금

1. 환불 접수, 정산 확정, 불일치 환불 조치 시 withdrawal 행을 REQUESTED로 만든다(source\_type REFUND, SETTLEMENT, MISMATCH). (source\_type, source\_id) 유일 제약으로 중복 생성을 막는다(CHN-06).
2. 출금 워커는 지갑당 하나만 동작한다. wallet\_nonce 행을 잠그고 nonce를 배정한 뒤 트랜잭션에 서명한다.
3. 서명한 트랜잭션과 해시를 SIGNED 상태로 먼저 저장하고 커밋한 다음 전송한다. 전송 후 SENT로 바꾼다.
4. 저장과 전송 사이에 중단되면 재기동 시 저장된 서명 트랜잭션을 그대로 다시 전송한다. 같은 nonce이므로 두 번 실행되지 않는다.
5. 스캐너가 WITHDRAWAL 전송을 확정하면 CONFIRMED로 바꾸고 REFUND\_COMPLETED, PAYOUT\_COMPLETED, SUSPENSE\_REFUND\_COMPLETED 중 원천에 맞는 분개를 기록한다.
6. 영수증이 실패로 확정되면 FAILED로 바꾸고 실패 분개를 기록한다.
   정산 지급 재시도와 불일치 환불 재시도는 같은 출금 행을 FAILED에서 REQUESTED로 되돌리고 서명 트랜잭션, nonce, 해시를 지워 새로 서명하게 한다. 원천 1건에 출금 행은 계속 1건이다.
7. 마지막 상태 변경 뒤 일정 시간(기본 10분) 확정되지 않은 출금은 운영자 확인 대상으로 올린다(CHN-07). 운영자는 서명이 있는 SIGNED, SENT 건을 같은 nonce로 수수료를 올려 재전송할 수 있다. 수수료를 올리는 재전송은 운영자가 실행했을 때만 한다.
   - 우선 수수료와 최대 수수료는 각각 이전 값의 112.5%와 현재 네트워크 추정값 중 큰 값이다. 받는 주소, 금액, 가스 한도는 그대로다.
   - 재전송 수수료에는 가스당 상한이 있다(stablepg.withdrawal.resend-max-fee-gwei, 기본 10 gwei). 네트워크 추정값이 상한보다 크면 상한까지만 올리고, 이전 값의 112.5%가 상한을 넘으면 재전송을 거부한다.
   - 이전 해시를 withdrawal\_tx에 옮기고 새 서명 트랜잭션과 해시를 SIGNED로 저장해 커밋한다. 전송은 출금 워커가 3, 4번과 같이 저장된 트랜잭션으로 한다.
   - nonce가 이미 블록에 들어갔으면 재전송을 거부한다. 재전송한 출금은 다시 일정 시간이 지나야 또 재전송할 수 있다.
   - 같은 nonce의 트랜잭션은 하나만 블록에 들어간다. 확정 처리는 현재 해시와 이전 해시를 모두 확인하고, 이전 트랜잭션이 들어갔으면 그 해시를 withdrawal.tx\_hash로 되돌린다. 대사도 이전 해시로 출금을 찾는다.

### 8.6 RPC 장애 대응

- 호출 실패는 간격을 늘려 가며 재시도한다. 연속 실패가 기준을 넘으면 보조 엔드포인트로 전환한다(CHN-05).
- 스캐너가 멈춰도 결제 생성과 조회는 DB만 사용하므로 계속 동작한다(NFR-10).
- 복구 후에는 커서부터 이어서 수집하므로 누락이 없다. 입금이 만료 뒤에 들어왔는지는 처리 시각이 아니라 입금이 들어간 블록의 시각(chain\_transfer.block\_timestamp)으로 판단한다. 블록 시각이 만료 시각과 같거나 늦은 입금, 그리고 만료·취소된 결제에 들어온 입금은 지연 입금 불일치로 등록된다.
- 만료 Job은 스캐너가 읽은 마지막 블록의 시각까지만 만료한다(9.3). 그래서 RPC가 멈춘 동안에는 결제가 만료되지 않고, 복구 후 블록 시각이 만료 전인 입금은 정상 승인된다.

## 9. 배치 Job 설계

### 9.1 Job 목록

| Job | 실행 시각(KST) | Job 파라미터 | 요구사항 |
| --- | --- | --- | --- |
| paymentExpireJob | 1분마다 | runAt | PAY-07 |
| settlementJob | 매일 01:00 | settleDate(전일) | STL-01\~07 |
| reconciliationJob | 매일 02:00 | reconDate(전일) | REC-01\~06 |
| dailyStatJob | 매일 02:30 | statDate(전일) | AGG-01, AGG-02 |
| sampleDataJob | 수동 | count, merchantCount, fromDate, toDate | BAT-06 |

### 9.2 공통 규칙

- 기준일을 Job 파라미터로 사용한다. 같은 Job에 같은 기준일이면 같은 JobInstance가 되어 동시 실행과 완료 후 중복 실행이 막힌다(BAT-05).
- 완료된 기준일을 다시 계산해야 할 때는 rerun 파라미터를 추가해 새 JobInstance로 실행한다. 이때도 결과가 같도록 모든 쓰기는 유일 제약 기반의 삽입 또는 갱신으로 한다(BAT-04).
- 리더는 기본키 범위로 페이지를 넘긴다. OFFSET 방식은 쓰지 않는다.
- 실패한 실행은 실패한 스텝과 파티션부터 재시작한다(BAT-03).
- 스케줄 실행과 백오피스 수동 실행은 같은 실행 진입점을 사용한다. 수동 실행과 재시작은 실행한 운영자를 식별하지 않는 파라미터 requestedBy(ADMIN:{id})로 남겨, 실행 도중 서버가 죽어도 실행 이력에서 실행자를 알 수 있다.
- 실행 진입점은 Job과 기준값 단위의 MySQL 이름 잠금(GET\_LOCK)을 잡은 동안에만 Job을 실행한다. 잠금을 잡지 못하면 같은 기준값이 실행 중이므로 rerun이어도 거부한다. 서버를 여러 대 띄워도 같은 DB를 쓰는 한 하나만 실행된다. 잠금은 실행 배제만 맡고, 데이터 중복 방지는 유일 제약과 조건부 갱신이 맡는다.
- 프로세스가 실행 중에 죽으면 연결이 끊기면서 잠금이 풀리고, 실행은 진행 중 상태로 남는다. 잠금을 잡았는데 같은 기준값의 진행 중 실행이 있으면 멈춘 실행으로 보고 새 실행을 거부한다. 운영자가 멈춘 실행 정리를 요청하면 같은 잠금을 잡은 채 그 실행과 스텝을 FAILED로 끝내고, 다음 실행은 같은 JobInstance를 실패한 스텝부터 재시작한다.
- 기준일의 하루는 KST 00:00:00 이상, 다음 날 00:00:00 미만이다.

### 9.3 paymentExpireJob

| 스텝 | 구성 | 내용 |
| --- | --- | --- |
| expireStep | 청크 500 | 리더는 status가 REQUESTED이고 expires\_at이 지난 결제를 ix\_payment\_expire로 조회한다. 라이터는 status가 여전히 REQUESTED인 행만 EXPIRED로 바꾸고, 바뀐 건에 한해 상태 이력과 payment.expired Outbox를 기록한다 |

- 기준 시각 파라미터는 runAt이다. 스케줄 실행은 실행 시각을 분 단위로 자른 값을 쓰고, 미래 시각은 받지 않는다.
- 만료 기준 시각은 runAt과, 스캐너 커서 블록의 블록 시각(scanned\_block.block\_timestamp) 중 이른 쪽이다. expires\_at이 기준 시각과 같거나 이전이면 만료다. 커서가 없거나 블록 시각을 모르거나 스캐너를 끈 실행이면 runAt을 쓴다. 블록이 생기지 않으면 커서 블록의 시각이 멈추므로 만료도 다음 블록까지 미뤄진다.
- 라이터는 그 결제의 입금 주소에 블록 시각이 만료 전이고, 결제에 연결되지 않았으며, 요청 금액 이상인 무효화되지 않은 입금 전송이 있으면 만료하지 않는다. 입금 매칭이 아직 처리하지 않은 입금이다. 다음 실행에서 다시 판정한다.
- 리더는 ix\_payment\_expire만 읽는 조회로 기본키 순서의 페이지를 고른 뒤, 페이지에 든 행만 기본키로 다시 읽는다.
- 한 실행은 최대 stablepg.batch.expire-max-per-run건(기본 10,000)만 처리한다. 남은 건은 다음 분 실행이 이어서 처리한다.
- 1분마다 JobInstance가 생기므로, 실행이 모두 끝났고 보관 기간(stablepg.batch.history-retention-days, 기본 7일)이 지난 이 Job의 실행 이력은 매시 정리한다. 기준일 Job의 이력은 지우지 않는다. 지우면 같은 기준일이 rerun 없이 다시 실행될 수 있기 때문이다.

### 9.4 settlementJob

| 스텝 | 구성 | 내용 |
| --- | --- | --- |
| 1. prepareStep | 태스크릿 | 기준일에 승인 또는 환불 완료 건이 있는 가맹점과 이월 잔액이 있는 가맹점마다 settlement 행을 CALCULATED로 만든다. 이미 있으면 건너뛴다 |
| 2. collectPaymentStep | 파티션(가맹점), 청크 1000 | 리더는 기준일에 승인된 결제를 ix\_payment\_settle로 조회한다. 라이터는 settlement\_item을 삽입하며 (item\_type, item\_id) 중복은 무시한다 |
| 3. collectRefundStep | 파티션(가맹점), 청크 1000 | 기준일에 완료된 환불을 같은 방식으로 settlement\_item에 삽입한다 |
| 4. calculateStep | 파티션(가맹점) | settlement\_item을 합산해 승인 합계, 환불 합계, 수수료를 채운다. 지급액은 승인 합계 − 환불 합계 − 수수료 + 이월액이다 |
| 5. confirmStep | 청크 100 | 지급액이 0 이하면 CARRIED\_OVER로 두고 다음 기준일의 이월액으로 넘긴다. 보류 가맹점이면 HELD로 둔다. 그 외에는 CONFIRMED로 바꾸고 SETTLEMENT\_CONFIRMED 분개, withdrawal 생성, Outbox 기록을 한 트랜잭션으로 처리한다 |

- 파티션 수는 설정값이며 가맹점 ID 범위로 나눈다(BAT-02).
- 지급 전송과 확정은 배치가 아니라 8.5의 출금 워커가 처리한다. 확정되면 settlement가 PAID로 바뀐다.
- 4번 스텝 뒤 verifyStep(태스크릿)이 CALCULATED 정산마다 명세에 든 결제의 PAYMENT\_APPROVED와 환불의 REFUND\_ACCEPTED 분개에서 MERCHANT\_PAYABLE 증감을 더해 지급액 − 이월액과 일치하는지 검증하고, 다르면 Job을 실패시킨다. 환불은 전송 개시 때 차감되고 완료된 날 정산에 들어가므로 날짜가 아니라 명세 건으로 맞춘다.
- 이월액은 기준일 이전 가장 최근 정산이 음수로 이월(CARRIED\_OVER)됐을 때 그 지급액이다.
- 정산 상태는 CALCULATED에서 CONFIRMED, CARRIED\_OVER, HELD로 간다. 지급 출금이 확정되면 PAID, 실패하면 PAYOUT\_FAILED다. 운영자가 지급을 재시도하면 PAYOUT\_REQUESTED가 되고 다시 PAID 또는 PAYOUT\_FAILED로 간다.
- 보류 가맹점이거나 정산 지갑으로 출금할 수 없는 주소면 HELD로 둔다.
- 보류는 가맹점 단위(merchant.settlement\_hold)다. 운영자가 정산을 보류하면 그 가맹점의 플래그를 켜고, 이미 확정·지급 중인 정산은 그대로 둔다. 보류 해제는 승인자의 승인을 거친다. 승인되면 플래그를 끄고 그 가맹점의 HELD 정산을 모두 CONFIRMED로 바꿔 SETTLEMENT\_CONFIRMED 분개, withdrawal 생성, Outbox 기록을 한 트랜잭션으로 처리한다(HELD → CONFIRMED). 정산 지갑으로 출금할 수 없으면 HELD로 남는다.
- 자동 보류(STL-09, SETTLEMENT\_AUTO\_HOLD)를 켜면 settlement-holder가 mismatch.opened를 받아 그 가맹점의 플래그를 켠다. 해제는 위와 같은 승인 절차로만 한다. 이때 그 가맹점에 해결되지 않은(OPEN, INVESTIGATING) 불일치가 남아 있으면 해제 승인을 거절한다(INVALID\_STATUS).
- 승인이 기준일을 넘겨 늦게 확정된 결제는 다음 기준일에 포함된다. 어느 정산에도 들지 못한 건은 대사에서 정산 누락으로 잡는다.

### 9.5 reconciliationJob

| 스텝 | 구성 | 내용 | 등록하는 불일치 |
| --- | --- | --- | --- |
| 1. openRunStep | 태스크릿 | recon\_run 행을 만들고, 스캐너 커서의 블록 번호를 고정 블록으로 Job 실행 컨텍스트에 둔다. 커서가 없으면 실패한다 |  |
| 2. depositMatchStep | 청크 1000 | 기준일에 확정된 DEPOSIT 전송마다 대응하는 PAYMENT\_APPROVED 또는 SUSPENSE\_RECEIVED 분개가 있는지 확인한다 | 과소 입금, 과다 입금, 중복 입금, 지연 입금 |
| 3. ledgerToChainStep | 청크 1000 | 기준일의 승인 분개마다 CONFIRMED 상태의 전송이 있는지 확인한다 | 소실 트랜잭션 |
| 4. withdrawalMatchStep | 청크 1000 | 기준일의 WITHDRAWAL 전송과 withdrawal, 완료 분개를 금액까지 대조한다 | 출금 불일치 |
| 5. balanceCheckStep | 청크 200 | 미수집 상태의 입금 주소와 최근 사용한 입금 주소, 수탁 지갑의 온체인 잔액을 조회해 CUSTODY\_DEPOSIT, CUSTODY\_VAULT 잔액과 비교한다 | 미감지 입금 |
| 6. settlementCoverageStep | 청크 1000 | 기준일 이전에 승인됐으나 settlement\_item에 없는 결제를 찾는다 | 정산 누락 |
| 7. closeRunStep | 태스크릿 | 대상·일치·불일치 건수와 금액을 recon\_run에 기록한다 |  |

- 불일치는 (type, dedup\_key) 유일 제약으로 삽입한다. 재실행해도 같은 불일치가 중복 등록되지 않는다.
- 과소·과다·중복·지연 입금의 대부분은 payment-matcher가 실시간으로 먼저 등록한다. 2번 스텝은 실시간 경로가 놓친 건을 잡는 안전망이다.
- 5번 스텝의 잔액 조회는 대사 시작 시점의 블록 번호를 고정해 수행한다. 조회 중 들어온 입금으로 오탐이 생기지 않게 하기 위함이다.

#### 대상과 판정

- 대상은 기준일(KST)의 하루다. 2번과 4번은 전송의 감지 시각(chain\_transfer.created\_at), 3번과 6번은 결제의 승인 시각으로 기준일을 정한다.
- 2번: 결제가 연결된 전송은 승인 분개가 있으면 일치다. 결제가 연결되지 않은 전송은 실시간 경로와 같은 규칙(입금액과 결제 금액, 블록 시각과 만료 시각, 결제 상태)으로 과소·과다·중복·지연 입금을 판정한다. 아직 판정할 수 없는 건(만료 전의 미달 입금 등)은 대상 건수에만 넣는다.
- 3번: 승인 결제에 CONFIRMED 상태의 DEPOSIT 전송이 연결돼 있으면 일치, DETECTED 전송만 있으면 보류, 연결된 전송이 없거나 ORPHANED면 소실 트랜잭션이다. 대사는 결제를 되돌리지 않고 소실 트랜잭션만 등록한다. 역분개는 운영자 조치다.
- 4번: 해시가 같은 withdrawal이 있고 금액과 받는 주소가 같으며 CONFIRMED이고 원천별 완료 분개가 있으면 일치다. 아직 SIGNED·SENT면 보류, 없거나 다르면 출금 불일치다.
- 5번 대상은 기준일에 만든 결제의 입금 주소와, 아직 확정되지 않은 수집(REQUESTED, SENT, FAILED)이 남은 입금 주소, 그리고 수탁 지갑이다. 주소별 기대 잔액은 고정 블록까지 ORPHANED가 아닌 DEPOSIT 전송 합 − 고정 블록까지 ORPHANED가 아닌 SWEEP 전송 합 + 그 주소에 이미 등록한 미감지 입금 합이다. 온체인 잔액이 기대 잔액보다 크면 차이를 미감지 입금으로 등록하고 SUSPENSE\_RECEIVED를 기록한다(CHN-04). 온체인 RPC는 트랜잭션 밖에서 호출하고, 200개 주소 단위로 결과를 기록한다.
- 5번의 원장 잔액 비교(REC-06)는 입금 주소 잔액 합과 CUSTODY\_DEPOSIT, 수탁 지갑 잔액과 CUSTODY\_VAULT의 차이를 로그로 남긴다. 양쪽을 모두 마감 블록까지로 맞춰, 대사 도중 확정되는 전송이 영향을 주지 않게 한다. 규칙은 아래 "합계 비교의 마감 블록"에 있다. 주소 단위로 원인을 특정할 수 없으므로 불일치로 등록하지 않는다.
- 대상 건수는 각 스텝이 확인한 건수의 합이다. 이미 등록된 같은 원인의 불일치를 다시 만나면 새로 만들지 않고 불일치 건수와 금액에만 더한다. 그래서 같은 날을 다시 대사해도 같은 결과 요약이 나온다.

#### 합계 비교의 마감 블록

- 마감 블록 = 고정 블록 − CONFIRMATIONS − 여유(stablepg.batch.recon-cutoff-margin-blocks, 기본 60블록, 약 1분). 여유는 확정된 전송의 분개를 Kafka 컨슈머와 출금 워커가 기록할 시간이다.
- 온체인: 고정 블록의 잔액에서 마감 블록 뒤, 고정 블록까지의 입금·수집·출금 전송을 되돌린다. 마감 블록의 잔액을 노드에서 따로 읽지 않으므로 과거 상태를 보관하는 노드가 필요 없다.
- 원장: 현재 잔액에서 마감 블록 뒤의 CONFIRMED 전송이 만든 분개(PAYMENT\_APPROVED, PAYMENT\_REVERTED, SUSPENSE\_RECEIVED, SWEEP\_CONFIRMED, 출금 완료 분개)를 뺀다. 분개 시각이 아니라 전송이 든 블록으로 자른다. 잔액과 뺄 분개는 한 스냅샷(REPEATABLE READ)에서 읽는다.
- 입금 주소 합에는 마감 블록 뒤에 수집된 주소도 넣는다. 이 주소는 미감지 입금 확인과 대상 건수에는 넣지 않는다.
- 미감지 입금은 전송 기록이 없어 양쪽에서 빼지 않는다.
- 과소 입금은 불일치로 등록만 하고 분개하지 않으므로, 마감 블록까지 확정된 과소 입금액을 입금 주소 합에서 빼고 비교한다. 뺀 금액은 로그에 따로 남긴다. 수집 전이면 대상 주소에 남은 금액을 뺀다. 수집된 뒤에는 SWEEP\_CONFIRMED가 과소 입금액까지 CUSTODY\_DEPOSIT에서 줄이므로, 기준일과 관계없이 수집된 과소 입금액을 모두 뺀다.
- 분개 기록이 여유보다 오래 밀렸거나 컨펌 수보다 깊은 리오그가 처리되는 중이면 차이가 남는다.

#### dedup\_key 구성 규칙

| 불일치 유형 | dedup\_key | 근거 |
| --- | --- | --- |
| 과소·과다·중복·지연 입금 | transfer:{chain\_transfer.id} | 전송 1건이 원인 1건이다. 실시간 경로와 같은 키라 실시간 등록분과 겹치지 않는다 |
| 소실 트랜잭션 | transfer:{chain\_transfer.id}, 연결된 전송이 없으면 payment:{payment.id} | 리오그로 사라진 전송 단위. 실시간 경로(리오그 처리)와 같은 키 |
| 출금 불일치 | transfer:{chain\_transfer.id} | WITHDRAWAL 전송 1건 단위 |
| 정산 누락 | payment:{payment.id} | 결제 1건은 한 번만 정산된다 |
| 미감지 입금 | address:{입금 주소}:{기준일} | 같은 주소에서 날마다 새로 늘어난 차이를 따로 등록한다. 이전에 등록한 차이는 기대 잔액에 넣어 다시 등록하지 않는다 |

#### 불일치 처리

- 상태는 OPEN에서 담당자 지정으로 INVESTIGATING, 조치 기록으로 RESOLVED가 된다. 조사 중에 담당자를 바꾸면 담당자만 바뀐다. RESOLVED는 끝 상태다. 대사와 실시간 경로는 불일치를 해결 처리하지 않는다.
- MANUAL\_MATCH와 ASSIGN\_TO\_MERCHANT는 SUSPENSE\_TO\_MERCHANT를 기록한다. 수수료는 결제 가맹점의 수수료율로 5.3대로 계산한다.
- REFUND는 SUSPENSE\_TO\_REFUND와 불일치 환불 출금(source\_type MISMATCH)을 만들고, 전송이 확정될 때까지 INVESTIGATING으로 둔다. 확정되면 SUSPENSE\_REFUND\_COMPLETED와 함께 RESOLVED가 되고, 실패하면 SUSPENSE\_REFUND\_FAILED로 되돌린다. 다시 환불하면 같은 출금 행을 같은 주소로 다시 보낸다.
- REVERSAL은 결제가 아직 APPROVED면 실시간 리오그 처리와 같이 PAYMENT\_REVERTED를 기록하고 결제를 REQUESTED로 되돌리고 payment.reverted를 발행한다. 이미 되돌려졌으면 조치만 기록한다.
- 해결하면 mismatch.resolved 이벤트를 발행한다.

### 9.6 dailyStatJob

| 스텝 | 구성 | 내용 |
| --- | --- | --- |
| 1. rebuildStep | 파티션(가맹점) | 기준일의 결제와 환불을 가맹점별로 합산해 daily\_merchant\_stat을 덮어쓴다 |
| 2. verifyStep | 태스크릿 | 집계의 승인·환불·수수료 합계가 원장의 기준일 분개 합계와 같은지 검증한다. 다르면 Job을 실패시킨다 |

낮 동안은 stat-aggregator 컨슈머가 증분 갱신하고, 이 Job이 전일 값을 원장 기준으로 확정한다.

### 9.7 sampleDataJob

지정한 건수만큼 결제, 전송, 분개, 환불을 일관된 상태로 생성한다. 다중 행 삽입으로 청크 5000 단위로 쓰며, 정산 배치의 100만 건 처리 시간과 조회 쿼리의 1,000만 건 실행 계획 측정에 사용한다(NFR-08, NFR-09).

## 10. 동시성과 정합성 설계

| 상황 | 방어 수단 | 요구사항 |
| --- | --- | --- |
| 같은 멱등키의 동시 결제 생성 | (merchant\_id, idempotency\_key) 유일 제약. 위반 시 기존 행을 조회해 반환하고, request\_hash가 다르면 409 | NFR-04 |
| 같은 결제의 동시 환불 | 조건부 갱신 한 문장으로 한도를 예약한다. 영향 행이 0이면 한도 초과로 거부 | NFR-03 |
| 만료 처리와 입금 감지의 경합 | 양쪽 모두 status가 REQUESTED인 행만 갱신한다. 진 쪽은 영향 행 0을 보고 물러나며, 입금이 졌으면 지연 입금 불일치로 등록 | NFR-05 |
| 이벤트 중복 수신 | processed\_event 유일 제약을 처리와 같은 트랜잭션에 포함 | NFR-02, NFR-11 |
| 같은 원인의 분개 중복 | ledger\_txn (txn\_type, ref\_type, ref\_id, attempt) 유일 제약 | NFR-01, NFR-02 |
| 전송 로그 재수집 | chain\_transfer (tx\_hash, log\_index) 유일 제약 | NFR-02 |
| 출금 중복 전송 | withdrawal 유일 제약, wallet\_nonce 행 잠금, 서명 트랜잭션 선저장 | NFR-06 |
| 정산 중복 생성 | settlement (merchant\_id, settle\_date), settlement\_item (item\_type, item\_id) 유일 제약 | NFR-12 |
| 배치 동시 실행 | 기준일 파라미터로 JobInstance를 식별 | BAT-05 |
| 승인 요청의 동시 승인 | 대기 상태인 행만 조건부 갱신 | ADM-04 |
| 같은 대상의 승인 요청 중복 | approval\_request (pending\_key) 유일 제약. 위반 시 409 | ADM-04 |
| 같은 가맹점의 동시 환불 접수와 반복 건수 통제 | 접수 트랜잭션의 첫 문장으로 가맹점 행을 잠가 한 건씩 세고 접수한다 | PAY-10 |

환불 한도 예약은 다음 한 문장으로 처리한다.

```sql
UPDATE payment
   SET refund_reserved = refund_reserved + :amount
 WHERE id = :paymentId
   AND status IN ('APPROVED', 'PARTIAL_REFUNDED')
   AND refund_reserved + :amount <= amount;
```

환불 전송이 실패하거나 승인자가 반려하면 예약한 금액을 같은 방식으로 되돌린다.

### 10.1 트랜잭션 경계

- 한 트랜잭션에는 한 집합체의 상태 변경, 그에 따른 분개, Outbox 기록만 넣는다.
- 트랜잭션 안에서 RPC, Kafka, HTTP를 호출하지 않는다. 호출이 필요한 작업은 요청 행을 저장해 커밋한 뒤 워커가 수행한다.
- 결제 승인은 결제 상태 변경, 상태 이력, PAYMENT\_APPROVED 분개, payment.approved Outbox, processed\_event를 한 번에 커밋한다. 이 중 하나라도 실패하면 전부 되돌린다.
- 상태 전이는 도메인 객체의 전이 표로만 수행한다. 표에 없는 전이는 예외를 던진다(요구사항 3.1).

### 10.2 장애 시나리오별 기대 동작

| 장애 | 기대 동작 | 검증 |
| --- | --- | --- |
| RPC 중단 | 스캐너만 멈추고 API는 동작. 복구 후 커서부터 재개 | 복구 후 대사 불일치 0건, 지연 입금만 별도 등록 |
| 컨슈머 중단 중 이벤트 적체 | 재기동 후 적체분을 순서대로 처리. 중복 수신분은 건너뜀 | 분개 건수가 입금 건수와 일치 |
| 정산 배치 중간 강제 종료 | 재시작 시 실패한 파티션부터 이어서 처리 | 정산 건수와 금액이 정상 실행과 동일 |
| 출금 전송 직후 프로세스 종료 | 저장된 서명 트랜잭션 재전송 | 온체인 출금 1건, 분개 1건 |

### 10.3 운영 지표와 로그

지표 9종을 관리 포트(8081)의 `/actuator/prometheus`로 노출하고, 수집기(Prometheus)와 대시보드(Grafana)로 본다(NFR-15, CHN-08).

| 지표 | 이름 | 라벨 | 값 |
| --- | --- | --- | --- |
| API 응답 시간 | http\_server\_requests\_seconds | method, uri(경로 형식), status 등 | 요청별 처리 시간 분포. 대시보드는 p95를 쓴다 |
| 체인 처리 지연 | stablepg\_chain\_scan\_lag\_blocks | 없음 | 최신 블록 − 스캔 커서. RPC가 끊기면 최신 블록을 읽지 못해 마지막 값에 머문다 |
| 스캔 경과 시간 | stablepg\_chain\_scan\_age\_seconds | 없음 | 마지막으로 스캔에 성공한 뒤 지난 시간. RPC가 끊겨도 늘어난다 |
| 컨슈머 적체 | stablepg\_consumer\_lag\_records | group, topic | 토픽 끝 오프셋 − 커밋 오프셋. 브로커에서 읽어 컨슈머가 멈춰도 보인다 |
| Outbox 미발행 건수 | stablepg\_outbox\_unpublished\_events | 없음 | published\_at이 비어 있는 행 수 |
| 배치 처리 시간 | stablepg\_batch\_last\_duration\_seconds | batch\_job | Job별 마지막 실행이 걸린 시간. 진행 중이면 지금까지 걸린 시간 |
| 미해결 불일치 건수 | stablepg\_mismatch\_unresolved | type | 상태가 OPEN, INVESTIGATING인 불일치 수 |
| 멈춘 출금 건수 | stablepg\_withdrawal\_stuck | status | 마지막 상태 변경 뒤 기준 시간(stablepg.metrics.withdrawal-stuck-minutes, 기본 10분)보다 오래 REQUESTED, SIGNED, SENT에 머문 출금 수. 전송 실패는 상태 변경으로 보지 않는다. 8.5의 7번 확인 대상과 잔액이 모자라 대기하는 출금을 알린다 |
| 멈춘 배치 실행 건수 | stablepg\_batch\_stalled\_executions | batch\_job | 시작한 뒤 기준 시간(stablepg.metrics.batch-stalled-minutes, 기본 30분)보다 오래 STARTING, STARTED인 실행 수. 9.2의 멈춘 실행을 알린다 |

- 컨슈머 적체, Outbox, 배치, 불일치, 멈춘 출금 지표는 10초마다 갱신한다. 읽지 못하면 오래된 값을 남기지 않고 비운다.
- 라벨에 결제 키, 가맹점 ID, 비밀값을 넣지 않는다.
- 지표와 상태 확인 엔드포인트에는 인증이 없다. API 포트(8080)와 나눈 관리 포트에서만 응답하고, 관리 포트는 외부에 공개하지 않는다.
- 출금 워커가 SIGNED 출금을 다시 보낼 때는 출금 ID, nonce, 해시를 INFO 로그로 남긴다(8.5의 4번).
- 로그에는 추적 ID와 결제 키를 넣는다(NFR-16). 추적 ID는 API 요청과 스캐너·워커·배치의 실행마다 새로 만들고, 컨슈머는 이벤트의 eventId를 쓴다. 한 결제의 전체 경로는 결제 키로 찾는다.

## 11. 패키지 구조와 테스트 전략

### 11.1 저장소 구조

```
stable-pg/
  server/                      Kotlin, Spring Boot
    src/main/kotlin/io/stablepg/
      merchant/                가맹점, API 키, 요청 서명 검증
      payment/                 결제 상태 머신, 결제 API
      refund/                  환불, 한도 예약, 승인 통제
      ledger/                  계정, 분개 규칙, 합계 검증
      chain/
        scanner/               블록 스캔, 리오그 처리
        address/               입금 주소 파생
        sweep/                 EIP-7702 수집, 서명 모듈
        withdrawal/            출금 워커, nonce 관리
      event/                   Outbox 릴레이, 컨슈머, DLQ
      webhook/                 웹훅 발송과 재시도
      settlement/              정산 도메인
      reconciliation/          대사 도메인, 불일치 처리
      stat/                    일별 집계
      batch/                   Job 구성, 실행 진입점
      admin/                   백오피스 API, 승인 요청, 감사 로그
      common/                  오류 형식, 추적 ID, 지표 갱신, 설정
  contracts/                   수집 컨트랙트와 테스트
  admin-web/                   React 백오피스
  deploy/                      docker compose, Kubernetes 매니페스트
  docs/                        설계 문서, 성능 측정, 포스트모템
```

모듈 간 호출은 각 패키지의 공개 서비스 인터페이스로만 한다. 다른 패키지의 리포지토리를 직접 사용하지 않는다.

### 11.2 테스트 전략

| 종류 | 대상 | 환경 |
| --- | --- | --- |
| 단위 | 상태 전이 표, 수수료·환급 계산, 분개 규칙의 차대 합계 | 외부 의존 없음 |
| 통합 | 멱등키, 환불 한도 동시성, 이벤트 중복 수신, Outbox 재발행, 배치 재시작 | Testcontainers의 MySQL, Kafka |
| 체인 | 입금 감지, 컨펌, 리오그, 수집, 출금 | 로컬 EVM 노드의 스냅샷과 되돌리기 기능 |
| 컨트랙트 | 수집 컨트랙트의 호출자 제한, 수신처 고정 | 컨트랙트 테스트 도구 |
| 종단 | 결제 생성부터 승인, 부분 환불, 정산 지급, 대사 일치까지 | docker compose, GIWA Sepolia |
| 성능 | API 응답 시간, 정산 배치 100만 건, 1,000만 건 조회 쿼리 | sampleDataJob으로 생성한 데이터 |

### 11.3 인수 기준과 테스트 대응

| 인수 기준(요구사항 9.4) | 테스트 종류 | 검증 방법 |
| --- | --- | --- |
| 1. 같은 멱등키 동시 100회 | 통합 | 100개 스레드로 요청 후 결제 행 수 1 확인 |
| 2. 승인액 100에 60씩 동시 환불 2회 | 통합 | 성공 1건, 422 응답 1건, refund\_reserved 60 확인 |
| 3. 같은 입금 이벤트 3회 수신 | 통합 | 같은 eventId를 3회 발행 후 분개 묶음 1건 확인 |
| 4. 리오그 주입 | 체인 | 승인 후 블록을 되돌려 역분개와 상태 복구 확인 |
| 5. 이벤트 없는 잔액 증가 | 체인 | 스캐너를 끈 구간에 입금하고 커서를 건너뛴 뒤 대사 실행 |
| 6. 정산 배치 중간 종료 후 재시작 | 통합 | 특정 파티션에서 예외를 주입하고 재시작 결과를 정상 실행과 비교 |
| 7. 같은 기준일 2회 실행 | 통합 | rerun 실행 후 settlement, settlement\_item 행 수 불변 확인 |
| 8. 차대 합계와 온체인 잔액 일치 | 종단 | 모든 시나리오 후 원장 검증 API와 대사 결과 확인 |
