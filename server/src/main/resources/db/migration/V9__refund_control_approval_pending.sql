-- 환불 반복 건수 통제(PAY-10)가 가맹점별 최근 접수 건수를 셀 때 쓴다.
ALTER TABLE refund ADD KEY ix_refund_control (merchant_id, created_at);

-- 같은 작업·대상에 대기 중인 승인 요청이 둘 생기는 것을 유일 제약으로 막는다(ADM-04).
-- 대기 중일 때만 값이 있고 결정되면 NULL이 되므로, 결정된 요청은 몇 건이든 남고 다시 요청할 수 있다.
ALTER TABLE approval_request
  ADD COLUMN pending_key VARCHAR(60) GENERATED ALWAYS AS (IF(status = 'PENDING', CONCAT(action_type, ':', target_id), NULL)) STORED AFTER created_at,
  ADD UNIQUE KEY uk_approval_pending (pending_key);
