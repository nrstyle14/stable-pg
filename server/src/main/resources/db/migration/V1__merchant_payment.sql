-- 가맹점·결제: docs/03-database.md 8.1의 DDL을 그대로 옮겼다. 고치지 말 것.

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
  KEY ix_refund_status (status, created_at)
);
