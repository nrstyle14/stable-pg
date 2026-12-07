-- 체인: docs/03-database.md 8.2의 DDL을 그대로 옮겼다. 고치지 말 것.

CREATE TABLE chain_transfer (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  tx_hash       CHAR(66) NOT NULL,
  log_index     INT NOT NULL,
  block_number  BIGINT NOT NULL,
  block_hash    CHAR(66) NOT NULL,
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
  source_type  VARCHAR(12) NOT NULL,             -- REFUND, SETTLEMENT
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

CREATE TABLE scanned_block (              -- 리오그 탐지용, 최근 구간만 보관
  block_number  BIGINT PRIMARY KEY,
  block_hash    CHAR(66) NOT NULL,
  parent_hash   CHAR(66) NOT NULL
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
