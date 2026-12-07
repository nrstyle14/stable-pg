-- 원장·정산: docs/03-database.md 8.3의 DDL을 그대로 옮겼다. 고치지 말 것.

CREATE TABLE ledger_txn (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  txn_type    VARCHAR(30) NOT NULL,              -- 설계 문서 5.2의 분개 이름
  ref_type    VARCHAR(20) NOT NULL,              -- PAYMENT, REFUND, SETTLEMENT, SWEEP, MISMATCH
  ref_id      BIGINT NOT NULL,
  created_at  DATETIME(6) NOT NULL,
  UNIQUE KEY uk_ledger_txn (txn_type, ref_type, ref_id),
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
  KEY ix_settlement_date (settle_date, status)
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
