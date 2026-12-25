# StablePG DB 설계

## 1. 개요와 표기 규칙

StablePG는 MySQL 8(InnoDB)에 24개 테이블을 둔다. 이 문서는 [StablePG 설계 문서](02-design.md)에서 데이터 모델을 분리한 것으로, ERD 5장과 관계 정의, 전체 DDL, 인덱스 설계 근거를 담는다.

| 영역 | 테이블 | ERD |
| --- | --- | --- |
| 가맹점·결제 | merchant, payment, payment\_status\_history, refund | 2장 |
| 체인 | chain\_transfer, sweep, withdrawal, withdrawal\_tx, scanned\_block, scan\_cursor, wallet\_nonce | 3장 |
| 원장·정산 | ledger\_txn, ledger\_entry, settlement, settlement\_item | 4장 |
| 대사 | recon\_run, recon\_mismatch | 5장 |
| 이벤트·운영 | outbox\_event, processed\_event, webhook\_delivery, daily\_merchant\_stat, admin\_user, approval\_request, audit\_log | 6장 |

Spring Batch 메타 테이블(BATCH\_\*)은 프레임워크 기본 스키마를 그대로 쓰므로 이 문서에서 다루지 않는다.

### 1.1 공통 규칙

- 기본키는 BIGINT 자동 증가다. 외부에 노출하는 식별자는 별도 키 컬럼(payment\_key, refund\_key)을 쓴다.
- 금액은 토큰 최소 단위의 정수로 DECIMAL(38,0)에 저장한다.
- 시각은 DATETIME(6)에 UTC로 저장한다. 정산 기준일 같은 날짜는 KST 기준 DATE다.
- 주소는 0x를 포함한 CHAR(42), 해시는 CHAR(66)이며 소문자로 정규화해 저장한다.
- 상태와 유형은 VARCHAR에 영문 대문자 코드로 저장한다.
- 물리 외래키 제약은 걸지 않는다. 참조 무결성은 인덱스와 애플리케이션 검증, 대사 배치로 관리한다. 대량 삽입 배치와 합성 데이터 생성의 부담을 줄이기 위함이다.

### 1.2 ERD 읽는 법

- 컬럼 뒤의 PK는 기본키, UK는 단일 컬럼 유일 제약, FK는 다른 테이블을 가리키는 컬럼, NULL은 NULL 허용이다. 표시가 없으면 NOT NULL이다.
- 여러 컬럼을 묶은 유일 제약과 인덱스는 그림에 넣지 않고 9장에 정리한다.
- 관계선은 부모의 키 컬럼 행에서 자식의 FK 컬럼 행으로 이어진다. 세로 막대 쪽이 1, 세 갈래 쪽이 N이다.
- 실선은 항상 값이 있는 참조다. 점선은 NULL을 허용하거나, 유형 컬럼(source\_type, item\_type, ref\_type)에 따라 가리키는 테이블이 달라지는 참조다.
- 테이블 이름 옆에 ERD 번호가 붙은 상자는 다른 장에서 정의한 테이블이며 키 컬럼만 보인다.
- DECIMAL(38)은 DECIMAL(38,0)과 같다. Mermaid 문법이 타입 안의 쉼표를 받지 않아 줄여 적었다.

## 2. ERD 1: 가맹점·결제

```mermaid
erDiagram
    merchant ||--o{ payment : "merchant_id"
    merchant ||--o{ refund : "merchant_id"
    payment ||--o{ refund : "payment_id"
    payment ||--o{ payment_status_history : "payment_id"

    merchant {
        BIGINT id PK
        VARCHAR(100) name
        INT fee_rate_bps
        CHAR(42) settlement_address
        CHAR(8) api_key_prefix
        CHAR(64) api_key_hash UK
        VARBINARY(255) signing_secret
        VARCHAR(500) webhook_url "NULL 허용"
        TINYINT(1) settlement_hold
        DATETIME(6) created_at
        DATETIME(6) updated_at
    }
    payment {
        BIGINT id PK
        CHAR(26) payment_key UK
        BIGINT merchant_id FK
        VARCHAR(64) order_no
        DECIMAL(38) amount
        DECIMAL(38) fee_amount
        DECIMAL(38) refund_reserved
        CHAR(42) deposit_address UK
        BIGINT derivation_index UK
        VARCHAR(20) status
        VARCHAR(64) idempotency_key
        CHAR(64) request_hash
        DATETIME(6) expires_at
        DATETIME(6) approved_at "NULL 허용"
        DATETIME(6) created_at
        DATETIME(6) updated_at
    }
    refund {
        BIGINT id PK
        CHAR(26) refund_key UK
        BIGINT payment_id FK
        BIGINT merchant_id FK
        DECIMAL(38) amount
        DECIMAL(38) fee_refund
        CHAR(42) to_address
        VARCHAR(200) reason "NULL 허용"
        VARCHAR(20) status
        VARCHAR(64) idempotency_key
        VARCHAR(50) requested_by
        VARCHAR(50) approved_by "NULL 허용"
        DATETIME(6) completed_at "NULL 허용"
        DATETIME(6) created_at
        DATETIME(6) updated_at
    }
    payment_status_history {
        BIGINT id PK
        BIGINT payment_id FK
        VARCHAR(20) from_status "NULL 허용"
        VARCHAR(20) to_status
        VARCHAR(200) reason "NULL 허용"
        VARCHAR(50) actor
        DATETIME(6) created_at
    }
```

merchant.id는 payment.merchant\_id와 refund.merchant\_id가, payment.id는 refund.payment\_id와 payment\_status\_history.payment\_id가 가리킨다. 네 관계 모두 1:N이고 NULL을 허용하지 않는다. 위쪽으로 돌아가는 선이 merchant와 refund의 관계다.

## 3. ERD 2: 체인

```mermaid
erDiagram
    payment |o..o{ chain_transfer : "payment_id (NULL 허용)"
    payment ||--o{ sweep : "payment_id"
    refund ||..o| withdrawal : "source_id (source_type=REFUND)"
    settlement ||..o| withdrawal : "source_id (source_type=SETTLEMENT)"
    withdrawal ||--o{ withdrawal_tx : "withdrawal_id"

    payment {
        BIGINT id PK "ERD 1"
    }
    refund {
        BIGINT id PK "ERD 1"
    }
    settlement {
        BIGINT id PK "ERD 3"
    }
    chain_transfer {
        BIGINT id PK
        CHAR(66) tx_hash
        INT log_index
        BIGINT block_number
        CHAR(66) block_hash
        DATETIME(6) block_timestamp
        CHAR(42) from_address
        CHAR(42) to_address
        DECIMAL(38) amount
        VARCHAR(10) direction
        VARCHAR(10) status
        BIGINT payment_id FK "NULL 허용"
        DATETIME(6) created_at
    }
    sweep {
        BIGINT id PK
        BIGINT payment_id FK
        CHAR(42) deposit_address
        DECIMAL(38) amount
        CHAR(66) tx_hash "NULL 허용"
        VARCHAR(10) status
        DATETIME(6) created_at
        DATETIME(6) updated_at
    }
    withdrawal {
        BIGINT id PK
        VARCHAR(12) source_type
        BIGINT source_id FK
        CHAR(42) to_address
        DECIMAL(38) amount
        BIGINT nonce "NULL 허용"
        TEXT raw_tx "NULL 허용"
        CHAR(66) tx_hash "NULL 허용"
        VARCHAR(10) status
        INT attempt
        DATETIME(6) created_at
        DATETIME(6) updated_at
    }
    withdrawal_tx {
        BIGINT id PK
        BIGINT withdrawal_id FK
        CHAR(66) tx_hash UK
        DATETIME(6) created_at
    }
    scanned_block {
        BIGINT block_number PK
        CHAR(66) block_hash
        CHAR(66) parent_hash
        DATETIME(6) block_timestamp
    }
    scan_cursor {
        BIGINT chain_id PK
        BIGINT last_block_number
        DATETIME(6) updated_at
    }
    wallet_nonce {
        CHAR(42) wallet_address PK
        BIGINT next_nonce
    }
```

chain\_transfer.payment\_id는 입금이 결제와 매칭된 뒤에 채워지므로 NULL을 허용한다. withdrawal.source\_id는 source\_type이 REFUND이면 refund.id를, SETTLEMENT이면 settlement.id를 가리키며 원천 1건에 출금은 최대 1건이다. withdrawal\_tx는 수수료를 올려 재전송하면서 withdrawal.tx\_hash에서 밀려난 같은 nonce의 다른 트랜잭션 해시다. 어느 쪽이 블록에 들어갈지 알 수 없으므로 확정 처리와 대사가 함께 찾는다. 한 번도 재전송하지 않은 출금에는 행이 없다.

## 4. ERD 3: 원장·정산

```mermaid
erDiagram
    merchant ||--o{ settlement : "merchant_id"
    settlement ||--o{ settlement_item : "settlement_id"
    ledger_txn ||--|{ ledger_entry : "txn_id"
    merchant |o..o{ ledger_entry : "merchant_id (NULL 허용)"
    payment ||..o| settlement_item : "item_id (item_type=PAYMENT)"
    refund ||..o| settlement_item : "item_id (item_type=REFUND)"

    merchant {
        BIGINT id PK "ERD 1"
    }
    payment {
        BIGINT id PK "ERD 1"
    }
    refund {
        BIGINT id PK "ERD 1"
    }
    settlement {
        BIGINT id PK
        BIGINT merchant_id FK
        DATE settle_date
        DECIMAL(38) approved_amount
        DECIMAL(38) refunded_amount
        DECIMAL(38) fee_amount
        DECIMAL(38) carry_in_amount
        DECIMAL(38) payout_amount
        VARCHAR(20) status
        DATETIME(6) created_at
        DATETIME(6) updated_at
    }
    settlement_item {
        BIGINT id PK
        BIGINT settlement_id FK
        VARCHAR(10) item_type
        BIGINT item_id FK
        DECIMAL(38) amount
        DECIMAL(38) fee_amount
    }
    ledger_txn {
        BIGINT id PK
        VARCHAR(30) txn_type
        VARCHAR(20) ref_type
        BIGINT ref_id FK
        INT attempt
        DATETIME(6) created_at
    }
    ledger_entry {
        BIGINT id PK
        BIGINT txn_id FK
        VARCHAR(30) account_code
        BIGINT merchant_id FK "NULL 허용"
        CHAR(2) side
        DECIMAL(38) amount
        DATETIME(6) created_at
    }
```

그림에 선으로 그리지 않은 참조가 두 가지 있다. 둘 다 유형 컬럼에 따라 대상 테이블이 달라진다.

| 컬럼 | 유형 컬럼 값 | 가리키는 곳 |
| --- | --- | --- |
| settlement\_item.item\_id | item\_type = PAYMENT | payment.id |
| settlement\_item.item\_id | item\_type = REFUND | refund.id |
| ledger\_txn.ref\_id | ref\_type = PAYMENT | payment.id |
| ledger\_txn.ref\_id | ref\_type = REFUND | refund.id |
| ledger\_txn.ref\_id | ref\_type = SETTLEMENT | settlement.id |
| ledger\_txn.ref\_id | ref\_type = SWEEP | sweep.id |
| ledger\_txn.ref\_id | ref\_type = MISMATCH | recon\_mismatch.id |

## 5. ERD 4: 대사

```mermaid
erDiagram
    recon_run |o..o{ recon_mismatch : "recon_run_id"
    merchant |o..o{ recon_mismatch : "merchant_id"
    payment |o..o{ recon_mismatch : "payment_id"
    chain_transfer |o..o{ recon_mismatch : "chain_transfer_id"

    merchant {
        BIGINT id PK "ERD 1"
    }
    payment {
        BIGINT id PK "ERD 1"
    }
    chain_transfer {
        BIGINT id PK "ERD 2"
    }
    recon_run {
        BIGINT id PK
        DATE recon_date
        BIGINT target_count
        BIGINT matched_count
        BIGINT mismatch_count
        DECIMAL(38) mismatch_amount
        DATETIME(6) started_at
        DATETIME(6) finished_at "NULL 허용"
    }
    recon_mismatch {
        BIGINT id PK
        BIGINT recon_run_id FK "NULL 허용"
        VARCHAR(30) type
        VARCHAR(100) dedup_key
        BIGINT merchant_id FK "NULL 허용"
        BIGINT payment_id FK "NULL 허용"
        BIGINT chain_transfer_id FK "NULL 허용"
        DECIMAL(38) diff_amount
        VARCHAR(15) status
        VARCHAR(50) assignee "NULL 허용"
        VARCHAR(20) resolution_type "NULL 허용"
        VARCHAR(500) resolution_note "NULL 허용"
        DATETIME(6) resolved_at "NULL 허용"
        DATETIME(6) created_at
    }
```

recon\_run\_id는 배치가 등록한 불일치에만 값이 있고, 입금 매칭 중 실시간으로 등록한 불일치는 NULL이다. 미감지 입금처럼 전송 로그가 없는 불일치는 chain\_transfer\_id가 NULL이고, dedup\_key에 주소와 기준일을 담아 중복 등록을 막는다.

## 6. ERD 5: 이벤트·운영

```mermaid
erDiagram
    outbox_event ||..o{ processed_event : "event_id"
    outbox_event ||..o{ webhook_delivery : "event_id"
    merchant ||--o{ webhook_delivery : "merchant_id"
    merchant ||--o{ daily_merchant_stat : "merchant_id"
    admin_user ||--o{ approval_request : "requested_by (가맹점 환불은 0)"
    admin_user |o..o{ approval_request : "decided_by (NULL 허용)"
    admin_user ||--o{ audit_log : "actor_id"

    merchant {
        BIGINT id PK "ERD 1"
    }
    outbox_event {
        BIGINT id PK
        CHAR(36) event_id UK
        VARCHAR(50) event_type
        VARCHAR(64) aggregate_key
        JSON payload
        DATETIME(6) published_at "NULL 허용"
        DATETIME(6) created_at
    }
    processed_event {
        VARCHAR(50) consumer_group PK
        CHAR(36) event_id PK, FK
        DATETIME(6) processed_at
    }
    webhook_delivery {
        BIGINT id PK
        BIGINT merchant_id FK
        CHAR(36) event_id FK
        VARCHAR(500) url
        VARCHAR(10) status
        INT attempt
        DATETIME(6) next_retry_at "NULL 허용"
        INT last_response_code "NULL 허용"
        DATETIME(6) created_at
    }
    daily_merchant_stat {
        DATE stat_date PK
        BIGINT merchant_id PK, FK
        BIGINT approved_count
        DECIMAL(38) approved_amount
        BIGINT refunded_count
        DECIMAL(38) refunded_amount
        DECIMAL(38) fee_amount
    }
    admin_user {
        BIGINT id PK
        VARCHAR(50) login_id UK
        VARCHAR(100) password_hash
        VARCHAR(10) role
        DATETIME(6) created_at
        DATETIME(6) updated_at
    }
    approval_request {
        BIGINT id PK
        VARCHAR(30) action_type
        VARCHAR(20) target_type
        BIGINT target_id
        JSON payload
        VARCHAR(10) status
        BIGINT requested_by FK
        BIGINT decided_by FK "NULL 허용"
        DATETIME(6) decided_at "NULL 허용"
        DATETIME(6) created_at
        VARCHAR(60) pending_key UK "생성 컬럼, NULL 허용"
    }
    audit_log {
        BIGINT id PK
        BIGINT actor_id FK
        VARCHAR(50) action
        VARCHAR(20) target_type
        BIGINT target_id
        JSON before_json "NULL 허용"
        JSON after_json "NULL 허용"
        DATETIME(6) created_at
    }
```

processed\_event와 webhook\_delivery는 outbox\_event의 id가 아니라 event\_id 값으로 이어진다. Kafka로 전달되는 식별자가 event\_id이기 때문이다. approval\_request는 admin\_user를 두 번 가리키며, decided\_by는 승인 또는 반려 전까지 NULL이다.

## 7. 관계 정의

모든 참조는 논리 참조이며 자식 컬럼에 인덱스를 둔다. 관계는 부모 기준으로 적는다.

| 부모 | 자식 컬럼 | 관계 | NULL | 비고 |
| --- | --- | --- | --- | --- |
| merchant.id | payment.merchant\_id | 1:N | 불가 |  |
| merchant.id | refund.merchant\_id | 1:N | 불가 | 정산 대상 조회를 위해 결제의 가맹점을 복제 |
| merchant.id | settlement.merchant\_id | 1:N | 불가 | 기준일당 1건 |
| merchant.id | ledger\_entry.merchant\_id | 1:N | 허용 | MERCHANT\_PAYABLE 계정 행에만 값이 있음 |
| merchant.id | recon\_mismatch.merchant\_id | 1:N | 허용 | 가맹점을 특정할 수 있는 불일치만 |
| merchant.id | webhook\_delivery.merchant\_id | 1:N | 불가 |  |
| merchant.id | daily\_merchant\_stat.merchant\_id | 1:N | 불가 | 기본키의 일부 |
| payment.id | payment\_status\_history.payment\_id | 1:N | 불가 | 상태가 바뀔 때마다 1행 |
| payment.id | refund.payment\_id | 1:N | 불가 | 부분 환불을 여러 번 허용 |
| payment.id | chain\_transfer.payment\_id | 1:N | 허용 | 결제와 매칭되기 전에는 NULL. 과다·중복 입금이면 N건 |
| payment.id | sweep.payment\_id | 1:N | 불가 | 재입금이 있으면 수집이 여러 건 |
| payment.id | settlement\_item.item\_id | 1:0..1 | 불가 | item\_type이 PAYMENT일 때 |
| payment.id | recon\_mismatch.payment\_id | 1:N | 허용 |  |
| refund.id | withdrawal.source\_id | 1:0..1 | 불가 | source\_type이 REFUND일 때 |
| refund.id | settlement\_item.item\_id | 1:0..1 | 불가 | item\_type이 REFUND일 때 |
| settlement.id | settlement\_item.settlement\_id | 1:N | 불가 |  |
| settlement.id | withdrawal.source\_id | 1:0..1 | 불가 | source\_type이 SETTLEMENT일 때. 이월·보류 건은 출금 없음 |
| withdrawal.id | withdrawal\_tx.withdrawal\_id | 1:N | 불가 | 수수료를 올려 재전송한 출금만. 실패한 출금을 새 nonce로 재시도하면 지운다 |
| ledger\_txn.id | ledger\_entry.txn\_id | 1:N | 불가 | 한 묶음에 2행 이상, 차변 합과 대변 합이 같음 |
| payment.id, refund.id, settlement.id, sweep.id, recon\_mismatch.id | ledger\_txn.ref\_id | 1:N | 불가 | ref\_type으로 대상 테이블을 구분. 원인 1건에 분개 이름별로 1묶음. 정산 지급 분개, 불일치 환불 분개, 결제 승인·취소 분개만 회차(attempt)마다 1묶음 |
| chain\_transfer.id | recon\_mismatch.chain\_transfer\_id | 1:N | 허용 |  |
| recon\_run.id | recon\_mismatch.recon\_run\_id | 1:N | 허용 | 실시간으로 등록된 불일치는 NULL |
| outbox\_event.event\_id | processed\_event.event\_id | 1:N | 불가 | 컨슈머 그룹당 1행 |
| outbox\_event.event\_id | webhook\_delivery.event\_id | 1:N | 불가 | 가맹점당 1행 |
| admin\_user.id | approval\_request.requested\_by | 1:N | 불가 |  |
| admin\_user.id | approval\_request.decided\_by | 1:N | 허용 | 승인 또는 반려 전에는 NULL. requested\_by와 달라야 함 |
| admin\_user.id | audit\_log.actor\_id | 1:N | 불가 |  |

### 7.1 키가 아닌 값으로 맞추는 관계

| 왼쪽 | 오른쪽 | 용도 |
| --- | --- | --- |
| payment.deposit\_address | chain\_transfer.to\_address | 입금 전송을 결제와 매칭 |
| payment.deposit\_address | sweep.deposit\_address | 수집 대상 주소 확인 |
| withdrawal.tx\_hash, withdrawal\_tx.tx\_hash, sweep.tx\_hash | chain\_transfer.tx\_hash | 출금·수집 전송의 확정 확인 |
| chain\_transfer.block\_number | scanned\_block.block\_number | 리오그 시 무효화할 전송 범위 결정 |
| approval\_request.target\_type, target\_id | refund, settlement, merchant | 승인 대상 조회 |
| audit\_log.target\_type, target\_id | 변경된 테이블 | 감사 대상 조회 |

### 7.2 참조가 없는 테이블

scanned\_block, scan\_cursor, wallet\_nonce는 다른 테이블을 가리키지 않는다. refund.requested\_by와 approved\_by는 MERCHANT, ADMIN:{id} 형식의 문자열이며 admin\_user를 참조하는 키가 아니다.

## 8. 테이블 정의

### 8.1 가맹점·결제

```sql
CREATE TABLE merchant (
  id                  BIGINT PRIMARY KEY AUTO_INCREMENT,
  name                VARCHAR(100) NOT NULL,
  fee_rate_bps        INT NOT NULL,              -- 수수료율, 1bps = 0.01%
  settlement_address  CHAR(42) NOT NULL,
  api_key_prefix      CHAR(8) NOT NULL,
  api_key_hash        CHAR(64) NOT NULL,         -- SHA-256
  signing_secret      VARBINARY(255) NOT NULL,   -- 요청 서명 검증용, 암호화 저장
  webhook_url         VARCHAR(500),
  settlement_hold     TINYINT(1) NOT NULL DEFAULT 0,
  created_at          DATETIME(6) NOT NULL,
  updated_at          DATETIME(6) NOT NULL,
  UNIQUE KEY uk_merchant_api_key (api_key_hash)
);

CREATE TABLE payment (
  id                BIGINT PRIMARY KEY AUTO_INCREMENT,
  payment_key       CHAR(26) NOT NULL,           -- ULID, 외부 노출
  merchant_id       BIGINT NOT NULL,
  order_no          VARCHAR(64) NOT NULL,
  amount            DECIMAL(38,0) NOT NULL,
  fee_amount        DECIMAL(38,0) NOT NULL DEFAULT 0,  -- 승인 시 확정
  refund_reserved   DECIMAL(38,0) NOT NULL DEFAULT 0,  -- 진행 중 포함 누적 환불액
  deposit_address   CHAR(42) NOT NULL,
  derivation_index  BIGINT NOT NULL,
  status            VARCHAR(20) NOT NULL,        -- REQUESTED, DETECTED, APPROVED, PARTIAL_REFUNDED, REFUNDED, CANCELED, EXPIRED
  idempotency_key   VARCHAR(64) NOT NULL,
  request_hash      CHAR(64) NOT NULL,           -- 같은 멱등키의 본문 변조 탐지
  expires_at        DATETIME(6) NOT NULL,
  approved_at       DATETIME(6),
  created_at        DATETIME(6) NOT NULL,
  updated_at        DATETIME(6) NOT NULL,
  UNIQUE KEY uk_payment_key (payment_key),
  UNIQUE KEY uk_payment_idem (merchant_id, idempotency_key),
  UNIQUE KEY uk_payment_order (merchant_id, order_no),
  UNIQUE KEY uk_payment_address (deposit_address),
  UNIQUE KEY uk_payment_derivation (derivation_index),
  KEY ix_payment_expire (status, expires_at),
  KEY ix_payment_settle (merchant_id, approved_at),
  KEY ix_payment_search (merchant_id, created_at)
);

CREATE TABLE payment_status_history (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  payment_id   BIGINT NOT NULL,
  from_status  VARCHAR(20),
  to_status    VARCHAR(20) NOT NULL,
  reason       VARCHAR(200),
  actor        VARCHAR(50) NOT NULL,             -- MERCHANT, SYSTEM, ADMIN:{id}
  created_at   DATETIME(6) NOT NULL,
  KEY ix_history_payment (payment_id, id)
);

CREATE TABLE refund (
  id               BIGINT PRIMARY KEY AUTO_INCREMENT,
  refund_key       CHAR(26) NOT NULL,
  payment_id       BIGINT NOT NULL,
  merchant_id      BIGINT NOT NULL,
  amount           DECIMAL(38,0) NOT NULL,
  fee_refund       DECIMAL(38,0) NOT NULL,       -- 환급할 수수료
  to_address       CHAR(42) NOT NULL,
  reason           VARCHAR(200),                 -- 가맹점이 보낸 환불 사유. 선택값
  status           VARCHAR(20) NOT NULL,         -- REQUESTED, PENDING_APPROVAL, SENDING, COMPLETED, FAILED, REJECTED
  idempotency_key  VARCHAR(64) NOT NULL,
  requested_by     VARCHAR(50) NOT NULL,
  approved_by      VARCHAR(50),
  completed_at     DATETIME(6),
  created_at       DATETIME(6) NOT NULL,
  updated_at       DATETIME(6) NOT NULL,
  UNIQUE KEY uk_refund_key (refund_key),
  UNIQUE KEY uk_refund_idem (merchant_id, idempotency_key),
  KEY ix_refund_payment (payment_id),
  KEY ix_refund_settle (merchant_id, completed_at),
  KEY ix_refund_status (status, created_at),
  KEY ix_refund_control (merchant_id, created_at)
);
```

### 8.2 체인

```sql
CREATE TABLE chain_transfer (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  tx_hash       CHAR(66) NOT NULL,
  log_index     INT NOT NULL,
  block_number  BIGINT NOT NULL,
  block_hash    CHAR(66) NOT NULL,
  block_timestamp DATETIME(6),                   -- 블록 시각. 지연 입금 판정(설계 8.6). 컬럼 추가 전 행은 NULL
  from_address  CHAR(42) NOT NULL,
  to_address    CHAR(42) NOT NULL,
  amount        DECIMAL(38,0) NOT NULL,
  direction     VARCHAR(10) NOT NULL,            -- DEPOSIT, SWEEP, WITHDRAWAL
  status        VARCHAR(10) NOT NULL,            -- DETECTED, CONFIRMED, ORPHANED
  payment_id    BIGINT,
  created_at    DATETIME(6) NOT NULL,
  UNIQUE KEY uk_transfer_log (tx_hash, log_index),
  KEY ix_transfer_to (to_address),
  KEY ix_transfer_confirm (status, block_number),
  KEY ix_transfer_payment (payment_id)
);

CREATE TABLE sweep (
  id               BIGINT PRIMARY KEY AUTO_INCREMENT,
  payment_id       BIGINT NOT NULL,
  deposit_address  CHAR(42) NOT NULL,
  amount           DECIMAL(38,0) NOT NULL,
  tx_hash          CHAR(66),
  status           VARCHAR(10) NOT NULL,         -- REQUESTED, SENT, CONFIRMED, FAILED
  created_at       DATETIME(6) NOT NULL,
  updated_at       DATETIME(6) NOT NULL,
  KEY ix_sweep_payment (payment_id),
  KEY ix_sweep_address (deposit_address),
  KEY ix_sweep_status (status)
);

CREATE TABLE withdrawal (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  source_type  VARCHAR(12) NOT NULL,             -- REFUND, SETTLEMENT, MISMATCH
  source_id    BIGINT NOT NULL,
  to_address   CHAR(42) NOT NULL,
  amount       DECIMAL(38,0) NOT NULL,
  nonce        BIGINT,
  raw_tx       TEXT,                             -- 서명된 트랜잭션, 재전송용
  tx_hash      CHAR(66),
  status       VARCHAR(10) NOT NULL,             -- REQUESTED, SIGNED, SENT, CONFIRMED, FAILED
  attempt      INT NOT NULL DEFAULT 0,
  created_at   DATETIME(6) NOT NULL,
  updated_at   DATETIME(6) NOT NULL,
  UNIQUE KEY uk_withdrawal_source (source_type, source_id),
  KEY ix_withdrawal_status (status),
  KEY ix_withdrawal_tx (tx_hash)
);

CREATE TABLE withdrawal_tx (              -- 수수료를 올려 재전송하면서 밀려난 해시
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  withdrawal_id  BIGINT NOT NULL,
  tx_hash        CHAR(66) NOT NULL,
  created_at     DATETIME(6) NOT NULL,
  UNIQUE KEY uk_withdrawal_tx_hash (tx_hash),
  KEY ix_withdrawal_tx_withdrawal (withdrawal_id)
);

CREATE TABLE scanned_block (              -- 리오그 탐지용, 최근 구간만 보관
  block_number  BIGINT PRIMARY KEY,
  block_hash    CHAR(66) NOT NULL,
  parent_hash   CHAR(66) NOT NULL,
  block_timestamp DATETIME(6)                    -- 블록 시각. 만료 기준 시각(설계 9.3). 컬럼 추가 전 행은 NULL
);

CREATE TABLE scan_cursor (
  chain_id           BIGINT PRIMARY KEY,
  last_block_number  BIGINT NOT NULL,
  updated_at         DATETIME(6) NOT NULL
);

CREATE TABLE wallet_nonce (               -- 출금·릴레이어 지갑별 nonce 직렬화
  wallet_address  CHAR(42) PRIMARY KEY,
  next_nonce      BIGINT NOT NULL
);
```

### 8.3 원장·정산

```sql
CREATE TABLE ledger_txn (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  txn_type    VARCHAR(30) NOT NULL,              -- 설계 문서 5.2의 분개 이름
  ref_type    VARCHAR(20) NOT NULL,              -- PAYMENT, REFUND, SETTLEMENT, SWEEP, MISMATCH
  ref_id      BIGINT NOT NULL,
  attempt     INT NOT NULL DEFAULT 0,            -- 정산 지급·불일치 환불·결제 승인 회차. 재시도나 재승인마다 1씩 늘고, 그 밖의 분개는 0
  created_at  DATETIME(6) NOT NULL,
  UNIQUE KEY uk_ledger_txn (txn_type, ref_type, ref_id, attempt),
  KEY ix_ledger_ref (ref_type, ref_id)
);

CREATE TABLE ledger_entry (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  txn_id        BIGINT NOT NULL,
  account_code  VARCHAR(30) NOT NULL,
  merchant_id   BIGINT,
  side          CHAR(2) NOT NULL,                -- DR, CR
  amount        DECIMAL(38,0) NOT NULL,
  created_at    DATETIME(6) NOT NULL,
  KEY ix_entry_txn (txn_id),
  KEY ix_entry_account (account_code, merchant_id, created_at)
);

CREATE TABLE settlement (
  id               BIGINT PRIMARY KEY AUTO_INCREMENT,
  merchant_id      BIGINT NOT NULL,
  settle_date      DATE NOT NULL,                -- 기준일, KST
  approved_amount  DECIMAL(38,0) NOT NULL,
  refunded_amount  DECIMAL(38,0) NOT NULL,
  fee_amount       DECIMAL(38,0) NOT NULL,       -- 승인 수수료 - 환급 수수료
  carry_in_amount  DECIMAL(38,0) NOT NULL,       -- 이전 정산에서 이월된 음수
  payout_amount    DECIMAL(38,0) NOT NULL,
  status           VARCHAR(20) NOT NULL,         -- CALCULATED, CONFIRMED, PAYOUT_REQUESTED, PAID, PAYOUT_FAILED, HELD, CARRIED_OVER
  created_at       DATETIME(6) NOT NULL,
  updated_at       DATETIME(6) NOT NULL,
  UNIQUE KEY uk_settlement (merchant_id, settle_date),
  KEY ix_settlement_date (settle_date, status),
  KEY ix_settlement_status (status)
);

CREATE TABLE settlement_item (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  settlement_id  BIGINT NOT NULL,
  item_type      VARCHAR(10) NOT NULL,           -- PAYMENT, REFUND
  item_id        BIGINT NOT NULL,
  amount         DECIMAL(38,0) NOT NULL,
  fee_amount     DECIMAL(38,0) NOT NULL,
  UNIQUE KEY uk_item (item_type, item_id),
  KEY ix_item_settlement (settlement_id)
);
```

### 8.4 대사

```sql
CREATE TABLE recon_run (
  id               BIGINT PRIMARY KEY AUTO_INCREMENT,
  recon_date       DATE NOT NULL,
  target_count     BIGINT NOT NULL DEFAULT 0,
  matched_count    BIGINT NOT NULL DEFAULT 0,
  mismatch_count   BIGINT NOT NULL DEFAULT 0,
  mismatch_amount  DECIMAL(38,0) NOT NULL DEFAULT 0,
  started_at       DATETIME(6) NOT NULL,
  finished_at      DATETIME(6),
  KEY ix_recon_date (recon_date)
);

CREATE TABLE recon_mismatch (
  id                 BIGINT PRIMARY KEY AUTO_INCREMENT,
  recon_run_id       BIGINT,                     -- 실시간 등록 건은 NULL
  type               VARCHAR(30) NOT NULL,       -- 요구사항 5.2의 8개 유형
  dedup_key          VARCHAR(100) NOT NULL,      -- 유형별 원인 식별자
  merchant_id        BIGINT,
  payment_id         BIGINT,
  chain_transfer_id  BIGINT,
  diff_amount        DECIMAL(38,0) NOT NULL,
  status             VARCHAR(15) NOT NULL,       -- OPEN, INVESTIGATING, RESOLVED
  assignee           VARCHAR(50),
  resolution_type    VARCHAR(20),                -- MANUAL_MATCH, REFUND, REVERSAL, ASSIGN_TO_MERCHANT, NO_ACTION
  resolution_note    VARCHAR(500),
  resolved_at        DATETIME(6),
  created_at         DATETIME(6) NOT NULL,
  UNIQUE KEY uk_mismatch (type, dedup_key),
  KEY ix_mismatch_queue (status, type, created_at),
  KEY ix_mismatch_merchant (merchant_id, status),
  KEY ix_mismatch_payment (payment_id),
  KEY ix_mismatch_run (recon_run_id)
);
```

### 8.5 이벤트·운영

```sql
CREATE TABLE outbox_event (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  event_id       CHAR(36) NOT NULL,              -- UUID
  event_type     VARCHAR(50) NOT NULL,
  aggregate_key  VARCHAR(64) NOT NULL,           -- Kafka 파티션 키
  payload        JSON NOT NULL,
  published_at   DATETIME(6),
  created_at     DATETIME(6) NOT NULL,
  UNIQUE KEY uk_outbox_event (event_id),
  KEY ix_outbox_relay (published_at, id)
);

CREATE TABLE processed_event (
  consumer_group  VARCHAR(50) NOT NULL,
  event_id        CHAR(36) NOT NULL,
  processed_at    DATETIME(6) NOT NULL,
  PRIMARY KEY (consumer_group, event_id)
);

CREATE TABLE webhook_delivery (
  id                  BIGINT PRIMARY KEY AUTO_INCREMENT,
  merchant_id         BIGINT NOT NULL,
  event_id            CHAR(36) NOT NULL,
  url                 VARCHAR(500) NOT NULL,
  status              VARCHAR(10) NOT NULL,      -- PENDING, DELIVERED, FAILED
  attempt             INT NOT NULL DEFAULT 0,
  next_retry_at       DATETIME(6),
  last_response_code  INT,
  created_at          DATETIME(6) NOT NULL,
  UNIQUE KEY uk_webhook (merchant_id, event_id),
  KEY ix_webhook_retry (status, next_retry_at)
);

CREATE TABLE daily_merchant_stat (
  stat_date        DATE NOT NULL,
  merchant_id      BIGINT NOT NULL,
  approved_count   BIGINT NOT NULL DEFAULT 0,
  approved_amount  DECIMAL(38,0) NOT NULL DEFAULT 0,
  refunded_count   BIGINT NOT NULL DEFAULT 0,
  refunded_amount  DECIMAL(38,0) NOT NULL DEFAULT 0,
  fee_amount       DECIMAL(38,0) NOT NULL DEFAULT 0,
  PRIMARY KEY (stat_date, merchant_id)
);

CREATE TABLE admin_user (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  login_id       VARCHAR(50) NOT NULL,
  password_hash  VARCHAR(100) NOT NULL,
  role           VARCHAR(10) NOT NULL,           -- OPERATOR, APPROVER
  created_at     DATETIME(6) NOT NULL,
  updated_at     DATETIME(6) NOT NULL,
  UNIQUE KEY uk_admin_login (login_id)
);

CREATE TABLE approval_request (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  action_type   VARCHAR(30) NOT NULL,            -- REFUND, SETTLEMENT_RELEASE, SETTLEMENT_ADDRESS_CHANGE
  target_type   VARCHAR(20) NOT NULL,            -- REFUND, SETTLEMENT, MERCHANT
  target_id     BIGINT NOT NULL,
  payload       JSON NOT NULL,                   -- 승인 시 적용할 변경 내용
  status        VARCHAR(10) NOT NULL,            -- PENDING, APPROVED, REJECTED
  requested_by  BIGINT NOT NULL,                 -- 요청한 admin_user.id. 가맹점 API로 들어온 통제 대상 환불은 0(가맹점 요청)
  decided_by    BIGINT,
  decided_at    DATETIME(6),
  created_at    DATETIME(6) NOT NULL,
  pending_key   VARCHAR(60) GENERATED ALWAYS AS (IF(status = 'PENDING', CONCAT(action_type, ':', target_id), NULL)) STORED,  -- 대기 중일 때만 값이 있다
  UNIQUE KEY uk_approval_pending (pending_key),
  KEY ix_approval_queue (status, created_at),
  KEY ix_approval_target (target_type, target_id)
);

CREATE TABLE audit_log (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  actor_id     BIGINT NOT NULL,
  action       VARCHAR(50) NOT NULL,
  target_type  VARCHAR(20) NOT NULL,
  target_id    BIGINT NOT NULL,
  before_json  JSON,
  after_json   JSON,
  created_at   DATETIME(6) NOT NULL,
  KEY ix_audit_target (target_type, target_id),
  KEY ix_audit_actor (actor_id, created_at)
);
```

## 9. 유일 제약과 인덱스 설계 근거

### 9.1 멱등성과 중복 방지를 맡는 유일 제약

| 제약 | 막는 것 | 요구사항 |
| --- | --- | --- |
| payment (merchant\_id, idempotency\_key) | 같은 멱등키로 결제가 두 번 생성되는 것 | PAY-02, NFR-04 |
| payment (merchant\_id, order\_no) | 같은 주문에 결제가 두 번 생성되는 것 | PAY-01 |
| payment (deposit\_address), (derivation\_index) | 입금 주소 재사용 | CHN-10 |
| refund (merchant\_id, idempotency\_key) | 같은 환불 요청의 중복 접수 | PAY-09 |
| chain\_transfer (tx\_hash, log\_index) | 같은 전송 로그의 중복 수집 | NFR-02 |
| withdrawal (source\_type, source\_id) | 환불·정산 1건에 출금이 두 번 만들어지는 것 | CHN-06 |
| withdrawal\_tx (tx\_hash) | 같은 트랜잭션 해시가 두 출금에 이어지는 것 | CHN-07 |
| ledger\_txn (txn\_type, ref\_type, ref\_id) | 같은 원인의 분개가 두 번 기록되는 것 | NFR-02 |
| settlement (merchant\_id, settle\_date) | 같은 기준일 정산의 중복 생성 | STL-05 |
| settlement\_item (item\_type, item\_id) | 결제·환불 1건이 두 정산에 들어가는 것 | STL-05, STL-06 |
| recon\_mismatch (type, dedup\_key) | 대사 재실행 시 같은 불일치의 중복 등록 | BAT-04 |
| outbox\_event (event\_id) | 이벤트 식별자 충돌 | EVT-02 |
| processed\_event (consumer\_group, event\_id) | 같은 이벤트의 중복 반영 | EVT-03 |
| webhook\_delivery (merchant\_id, event\_id) | 같은 이벤트의 웹훅 발송 행 중복 | PAY-12 |
| approval\_request (pending\_key) | 같은 작업·대상에 대기 중인 승인 요청이 둘 생기는 것 | ADM-04 |

### 9.2 조회 경로별 인덱스

| 인덱스 | 쓰는 곳 | 조건 |
| --- | --- | --- |
| payment ix\_payment\_expire (status, expires\_at) | paymentExpireJob | status가 REQUESTED이고 expires\_at이 지난 행 |
| payment ix\_payment\_settle (merchant\_id, approved\_at) | settlementJob의 결제 수집 | 가맹점별 기준일 범위 |
| payment ix\_payment\_search (merchant\_id, created\_at) | 백오피스 결제 검색 | 가맹점과 기간 |
| payment\_status\_history ix\_history\_payment (payment\_id, id) | 결제 상세의 상태 이력 | 결제별 시간순 |
| refund ix\_refund\_payment (payment\_id) | 결제 상세, 환불 조회 |  |
| refund ix\_refund\_settle (merchant\_id, completed\_at) | settlementJob의 환불 수집 | 가맹점별 기준일 범위 |
| refund ix\_refund\_status (status, created\_at) | 승인 대기 목록, 전송 워커 |  |
| refund ix\_refund\_control (merchant\_id, created\_at) | 환불 반복 건수 통제 | 가맹점별 최근 접수 건수 |
| chain\_transfer ix\_transfer\_to (to\_address) | 입금 전송과 결제 매칭 |  |
| chain\_transfer ix\_transfer\_confirm (status, block\_number) | 컨펌 확정, 리오그 무효화 | DETECTED이면서 블록 번호 범위 |
| chain\_transfer ix\_transfer\_payment (payment\_id) | 결제 상세의 온체인 전송 |  |
| sweep ix\_sweep\_status (status), withdrawal ix\_withdrawal\_status (status) | 수집·출금 워커 | 처리 대기 건 |
| withdrawal ix\_withdrawal\_tx (tx\_hash) | 출금 전송 확정 처리 |  |
| withdrawal\_tx ix\_withdrawal\_tx\_withdrawal (withdrawal\_id) | 출금의 이전 해시까지 확정 확인 | 재전송한 출금 |
| ledger\_txn ix\_ledger\_ref (ref\_type, ref\_id) | 결제 상세의 분개, 대사 |  |
| ledger\_entry ix\_entry\_txn (txn\_id) | 분개 묶음 조회, 차대 합계 검증 |  |
| ledger\_entry ix\_entry\_account (account\_code, merchant\_id, created\_at) | 계정 잔액, 정산 검증, 집계 검증 | 계정·가맹점별 기간 합계 |
| settlement ix\_settlement\_date (settle\_date, status) | 백오피스 정산 목록 |  |
| settlement ix\_settlement\_status (status) | 대시보드의 정산 대기 금액 | 지급이 끝나지 않은 상태의 행 |
| settlement\_item ix\_item\_settlement (settlement\_id) | 정산 명세, 정산 합산 |  |
| recon\_mismatch ix\_mismatch\_queue (status, type, created\_at) | 백오피스 불일치 큐 |  |
| recon\_mismatch ix\_mismatch\_merchant (merchant\_id, status) | 미해결 불일치 가맹점의 정산 보류 |  |
| outbox\_event ix\_outbox\_relay (published\_at, id) | Outbox 릴레이 | published\_at이 NULL인 행을 id 순으로 |
| webhook\_delivery ix\_webhook\_retry (status, next\_retry\_at) | 웹훅 재시도 |  |
| approval\_request ix\_approval\_queue (status, created\_at) | 승인 대기 목록 |  |

### 9.3 대량 데이터에서 확인할 항목

- 결제 1,000만 건에서 9.2의 조회가 의도한 인덱스를 타는지 실행 계획으로 확인하고, 튜닝 전후 수치를 기록한다(NFR-09).
- 백오피스 결제 검색에서 트랜잭션 해시 조건은 chain\_transfer에서 payment\_id를 먼저 찾은 뒤 결제를 조회한다.
- outbox\_event, processed\_event, scanned\_block은 보관 기간이 지난 행을 주기적으로 삭제해 크기를 일정하게 유지한다.
- processed\_event의 보관 기간은 DLQ 토픽의 보관 기간(설계 7.1, 30일)보다 길어야 한다. 먼저 지우면 이미 처리한 이벤트가 DLQ 목록에 다시 나타나고, 재처리할 때 두 번 반영된다.
- payment와 ledger\_entry는 단일 테이블로 시작한다. 측정 결과 필요하면 월 단위 파티셔닝을 검토한다.
