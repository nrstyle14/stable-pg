-- 정산 대기 금액 조회용 인덱스: docs/03-database.md 8장, 9.2. 대시보드가 지급이 끝나지 않은 상태의 정산만 읽는다(ADM-10).
ALTER TABLE settlement ADD KEY ix_settlement_status (status);
