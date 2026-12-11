-- 정산 지급 재시도(TC-STL-09). 같은 정산의 SETTLEMENT_CONFIRMED, PAYOUT_COMPLETED, PAYOUT_FAILED를 지급 회차마다 기록할 수 있게
-- 분개 묶음에 회차를 두고 유일 키에 넣는다. 다른 분개는 회차 0 하나뿐이라 기존 중복 방지는 그대로다.
ALTER TABLE ledger_txn ADD COLUMN attempt INT NOT NULL DEFAULT 0 AFTER ref_id;
ALTER TABLE ledger_txn DROP INDEX uk_ledger_txn, ADD UNIQUE KEY uk_ledger_txn (txn_type, ref_type, ref_id, attempt);
