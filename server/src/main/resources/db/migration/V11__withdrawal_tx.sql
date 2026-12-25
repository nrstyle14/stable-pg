-- 출금 재전송 이력: docs/03-database.md 8.2. 수수료를 올려 재전송하면서 withdrawal.tx_hash에서 밀려난 해시를 남긴다(설계 8.5의 7번).
CREATE TABLE withdrawal_tx (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  withdrawal_id  BIGINT NOT NULL,
  tx_hash        CHAR(66) NOT NULL,
  created_at     DATETIME(6) NOT NULL,
  UNIQUE KEY uk_withdrawal_tx_hash (tx_hash),
  KEY ix_withdrawal_tx_withdrawal (withdrawal_id)
);
