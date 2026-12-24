-- 블록 시각: docs/03-database.md 8.2. 지연 입금을 블록 시각으로 판정하고(설계 8.6),
-- 만료 Job이 스캔이 지난 시각까지만 만료하게 한다(설계 9.3). 이전에 저장된 행은 NULL로 둔다.
ALTER TABLE chain_transfer ADD COLUMN block_timestamp DATETIME(6) NULL AFTER block_hash;
ALTER TABLE scanned_block ADD COLUMN block_timestamp DATETIME(6) NULL;
