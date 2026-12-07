-- 대사: docs/03-database.md 8.4의 DDL을 그대로 옮겼다. 고치지 말 것.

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
