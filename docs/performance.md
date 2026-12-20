# 성능 측정 결과

[요구사항](01-requirements.md) NFR-07~09의 측정 기록이다. QA 케이스는 [TC-NFR-04~06](04-qa.md)이다. 측정일은 2026-12-20~21(KST)이다.

| 항목 | 목표 | 측정값 | 결과 |
| --- | --- | --- | --- |
| 결제 생성·조회 API, 각각 초당 100건으로 5분 (NFR-07) | p95 200ms 이내 | 생성 p95 9.0ms, 조회 p95 6.2ms, 오류 0건 | 만족 |
| 하루 결제 100만 건 정산 (NFR-08) | 10분 이내 | 튜닝 전 109.2초, 113.8초. 튜닝 후 31.3초, 28.9초 | 만족 |
| 누적 결제 1,000만 건에서 하루 100만 건 정산 | (목표 없음) | 조회를 고치기 전 95.9초, 91.9초. 고친 뒤 32.7초, 24.7초 | 참고 |
| 결제 1,000만 건에서 DB 설계 9.2의 조회 (NFR-09) | 의도한 인덱스 사용 | 처음 점검한 조회 26개 중 1개가 전체 스캔. 고친 뒤 다시 점검한 27개 모두 사용 | 만족 |

이 수치는 아래의 노트북 한 대에서 나온 값이다. 서버, DB, 부하 도구가 같은 컴퓨터에 있어 네트워크 지연이 들어 있지 않다. 운영 환경의 성능을 보장하는 값이 아니다.

## 1. 측정 환경

| 구분 | 내용 |
| --- | --- |
| 컴퓨터 | Apple M4 Pro 12코어, 메모리 24GB, macOS 27.2.1 |
| Docker | 29.10.2, CPU 12개, 메모리 7.7GiB |
| 구성 | `deploy/docker-compose.yml`의 MySQL 8.4, Kafka 3.9.1, 애플리케이션(JDK 21) 각 1개 |
| MySQL 설정 | 이미지 기본값. `innodb_flush_log_at_trx_commit=1`, `sync_binlog=1`. 버퍼 풀은 튜닝 전 128MB(기본값), 튜닝 후 1GB 지정(MySQL이 1,152MB로 올림) |
| 체인 | 연결하지 않음. RPC 주소를 응답하지 않는 로컬 주소로 두어 스캐너, 수집, 출금은 실제로 처리하지 않는다 |

## 2. 측정 데이터

`sampleDataJob`(설계 9.7)으로 만들었다. 가맹점은 100곳이고, 결제 100건마다 승인 90건, 전액 환불 2건, 부분 환불 3건, 만료 3건, 취소 2건이다.

| 테이블 | 결제 1,000만 건일 때 행 수 |
| --- | --- |
| payment | 10,000,000 |
| payment_status_history | 30,000,000 |
| chain_transfer | 10,000,000 |
| ledger_txn | 10,500,100 |
| ledger_entry | 31,000,200 |
| refund | 500,000 |

ledger_txn과 ledger_entry에는 먼저 실행한 정산의 분개 100묶음이 들어 있다. 결제는 하루 100만 건씩 10일에 걸쳐 있다.

100만 건 생성은 98.3초 걸렸다. 나머지 900만 건은 버퍼 풀 1GB에서 크게 느려져 중간에 멈추고, 생성용 설정(버퍼 풀 4GB, 바이너리 로그 끔, `innodb_flush_log_at_trx_commit=2`, redo 로그 4GB)으로 이어서 만들었다. 다른 작업과 겹쳤으므로 생성 속도의 측정값으로 쓰지 않는다. 조회, 부하, 1,000만 건 정산 측정은 모두 이 설정을 1장의 설정(버퍼 풀 1GB)으로 되돌린 뒤에 했다.

3장의 누적 1,000만 건 정산 비교와 4장의 전체 결과 표는, 같은 조건의 1,000만 건을 처음부터 생성용 설정으로 다시 만든 DB에서 쟀다. 금액은 무작위라 앞의 DB와 다르다.

## 3. 정산 100만 건 (TC-NFR-05)

### 방법

하루에 결제 100만 건만 있는 DB에서 `settlementJob`을 실행했다. 처리 대상은 승인 결제 95만 건과 환불 5만 건이다. 회차마다 정산 결과를 지우고 MySQL과 애플리케이션을 다시 띄웠다. MySQL 8.4는 기본으로 종료할 때 버퍼 풀의 페이지 목록 일부를 저장하고 기동할 때 다시 읽으므로, 버퍼 풀이 완전히 빈 상태는 아니다. 시간은 Spring Batch의 실행 기록에서 읽었다.

### 결과

단위는 초다. 표에 없는 준비·환불 수집·확정 스텝은 합해서 3초를 넘지 않았다.

| 구성 | 결제 수집 | 합산 | 원장 검증 | 전체 |
| --- | --- | --- | --- | --- |
| 튜닝 전 1회 | 27.3 | 4.4 | 75.6 | 109.2 |
| 튜닝 전 2회 | 26.4 | 3.6 | 81.9 | 113.8 |
| 버퍼 풀만 1GB | 28.1 | 1.3 | 16.6 | 48.1 |
| 튜닝 후 1회 (버퍼 풀 1GB, 명세 다중 행 삽입) | 12.6 | 1.1 | 16.5 | 31.3 |
| 튜닝 후 2회 | 13.1 | 1.1 | 13.9 | 28.9 |

튜닝 후 정산 100건의 승인 합계(238,115,323,385,305), 환불 합계(8,805,032,106,859), 수수료(4,013,181,855,602), 지급액(225,297,109,422,844)이 원장 분개의 합계와 같았고, 원장 전체의 차변 합과 대변 합도 같았다.

이 표는 아래의 가맹점 목록 조회를 적용하기 전에 쟀고, 적용한 뒤 하루 100만 건만 있는 DB에서는 다시 재지 않았다.

### 누적 1,000만 건에서의 정산

결제 1,000만 건이 있는 DB에서 하루(승인 결제 953,937건, 환불 50,211건)를 같은 방법으로 정산했다. 고치기 전 두 번, 고친 뒤 두 번이며 단위는 초다.

| 구성 | 준비 | 결제 수집 | 합산 | 원장 검증 | 전체 |
| --- | --- | --- | --- | --- | --- |
| 고치기 전 1회 | 8.4 | 69.2 | 0.9 | 16.6 | 95.9 |
| 고치기 전 2회 | 7.8 | 65.4 | 1.0 | 16.8 | 91.9 |
| 고친 뒤 1회 | 1.7 | 13.2 | 0.9 | 16.2 | 32.7 |
| 고친 뒤 2회 | 0.7 | 12.3 | 0.9 | 10.1 | 24.7 |

원장 검증은 고치지 않았다. 고친 뒤 2회의 10.1초는 실행 간 편차이므로, 개선 효과는 준비와 결제 수집에서만 본다. 네 번 모두 정산 100건의 승인 합계, 환불 합계, 수수료, 지급액이 같았고, 정산과 원장을 맞춰 보는 검증 스텝을 통과했다.

### 원인과 조치

- **원장 검증**: 분개 1,000건을 읽는 조회 한 번에 디스크 페이지를 1,683번 읽었고 67ms가 걸렸다. 버퍼 풀이 기본값 128MB라 원장이 메모리에 들어가지 않았다. `deploy/docker-compose.yml`에서 버퍼 풀을 1GB로 지정했다. 같은 조회가 디스크 읽기 없이 7.5ms가 됐다.
- **결제 수집**: 명세를 한 행씩 넣어 100만 번 왕복했다. `SettlementStore.insertItems`를 다중 행 INSERT로 바꿨다.
- **누적 데이터에 따른 결제 수집 지연**: 가맹점 ID를 범위로 조회해서, 하루치 238,399행을 고르려고 페이지마다 가맹점 25곳의 전체 기간 241만 행을 읽었다. 범위 안의 가맹점 ID를 먼저 뽑아 목록(IN)으로 주도록 바꿨다. 같은 조회를 쓰는 대사의 승인 결제 조회에도 적용된다.
- **승인 가맹점 목록**: 정산 준비 단계와 일별 집계가 쓰며, 날짜 조건을 걸어도 ix_payment_settle 전체를 읽었다. `MIN(approved_at)`을 함께 구하게 해서 가맹점마다 기간의 첫 행만 읽는다. 두 번째 실행 기준 1,468ms가 1.0ms가 됐다.

## 4. 1,000만 건 조회 (TC-NFR-06)

### 방법

`./gradlew indexCheck`가 코드의 조회를 옮겨 실행 계획을 확인하고, 같은 조회를 이어서 세 번 실행해 시간을 잰다. 첫 값은 데이터가 버퍼 풀에 없을 수 있는 상태의 시간이다. 시간에는 로컬 연결의 왕복이 들어 있다.

`sampleDataJob`이 만들지 않는 테이블은 비어 있으면 실행 계획이 의미가 없어, 측정용 DB에만 8장의 SQL로 채웠다. sweep, outbox_event, webhook_delivery는 약 95만 행, recon_mismatch와 approval_request는 10만 행이다. settlement_item은 정산 한 번 분량인 100만 행이다.

### 튜닝 전후

| 조회 | 구분 | 접근 방식 | 인덱스 | 예상 행 | 1·2·3회 시간(ms) |
| --- | --- | --- | --- | --- | --- |
| 리오그 무효화 대상(400행) | 튜닝 전 | 전체 스캔 | 없음 | 8,994,611 | 16,894 / 19,219 / 17,108 |
| 리오그 무효화 대상(400행) | 튜닝 후 | 범위 | ix_transfer_confirm | 401 | 1.9 / 1.3 / 1.3 |

조건이 `block_number > ? AND status <> 'ORPHANED'`여서 (status, block_number) 인덱스로 범위를 잡지 못했다. 이 조회는 `FOR UPDATE`라서, 리오그가 나면 전송 테이블 전체를 읽으면서 잠그는 문제도 있었다. `status IN ('DETECTED', 'CONFIRMED') AND block_number > ?`로 바꿨다. 상태는 세 가지뿐이라 결과는 같다. 인덱스는 추가하지 않았다.

나머지 조회 25개는 처음 점검에서도 의도한 인덱스를 썼다. 다만 정산 결제 수집과 승인 가맹점 목록은 인덱스를 타면서도 읽는 양이 많아 고쳤다(3장). 아래 표는 고친 뒤의 조회를 다시 점검한 것이고, 가맹점 ID를 뽑는 조회가 늘어 27개다.

### 전체 결과 (튜닝 후)

| 인덱스 | 조회 | 접근 | 예상 행 | 결과 행 | 1·2·3회 시간(ms) |
| --- | --- | --- | --- | --- | --- |
| ix_payment_expire | 만료 대상 | range | 1 | 0 | 0.8 / 0.5 / 0.5 |
| ix_payment_settle | 결제가 있는 가맹점(파티션 1개) | range | 13063 | 25 | 6.6 / 0.5 / 0.5 |
| ix_payment_settle | 정산 결제 수집(파티션 1개) | range | 465776 | 1000 | 160.3 / 36.1 / 39.1 |
| ix_payment_settle | 승인 가맹점 목록 | range | 26126 | 100 | 38.0 / 1.0 / 0.6 |
| ix_payment_search | 백오피스 결제 검색(가맹점, 기간) | range | 19202 | 51 | 14.4 / 1.1 / 1.1 |
| ix_history_payment | 결제 상태 이력 | ref | 4 | 4 | 1.1 / 0.7 / 0.6 |
| ix_refund_payment | 결제의 환불 | ref | 1 | 1 | 0.4 / 0.4 / 0.3 |
| ix_refund_settle | 정산 환불 수집(가맹점 1곳) | range | 504 | 504 | 37.2 / 1.3 / 1.0 |
| ix_refund_control | 최근 환불 접수 건수 | range | 1510 | 1 | 0.6 / 0.5 / 0.5 |
| ix_transfer_to | 주소별 입금 합계 | ref | 1 | 1 | 0.8 / 0.4 / 0.4 |
| ix_transfer_confirm | 컨펌 확정 대상 | ref | 1 | 0 | 0.4 / 0.4 / 0.4 |
| ix_transfer_confirm | 리오그 무효화 대상 | range | 201 | 200 | 1.9 / 0.9 / 0.8 |
| ix_transfer_payment | 결제의 온체인 전송 | ref | 1 | 1 | 0.4 / 0.4 / 0.6 |
| ix_sweep_status | 수집 워커 | ref | 50 | 50 | 6.4 / 0.5 / 0.4 |
| ix_withdrawal_status | 출금 워커 | ref | 1 | 0 | 0.3 / 0.3 / 0.3 |
| ix_withdrawal_tx | 해시로 출금 찾기 | ref | 1 | 1 | 0.3 / 0.3 / 0.3 |
| ix_ledger_ref | 결제의 분개 묶음 | ref | 1 | 1 | 0.8 / 0.3 / 0.3 |
| ix_entry_txn | 분개 행 | ref | 2 | 3 | 1.0 / 0.3 / 0.3 |
| ix_entry_account | 집계 검증(하루 승인 합계) | range | 2024370 | 1 | 3835.8 / 1358.0 / 1327.4 |
| ix_entry_account | 가맹점 미정산 잔액 | ref | 215726 | 2 | 10425.4 / 2321.5 / 2560.8 |
| ix_settlement_date | 정산 목록 | ref | 100 | 51 | 1.0 / 0.7 / 0.7 |
| ix_item_settlement | 정산 명세 | index_merge | 9327 | 1000 | 141.4 / 9.4 / 7.9 |
| ix_mismatch_queue | 불일치 큐(상태) | ref | 100 | 51 | 2.1 / 0.5 / 0.5 |
| ix_mismatch_merchant | 가맹점 불일치 | index_merge | 1 | 0 | 0.4 / 0.4 / 0.3 |
| ix_webhook_retry | 웹훅 발송 대상 | range | 50 | 50 | 3.2 / 0.5 / 0.4 |
| ix_approval_queue | 승인 대기 목록 | ref | 100 | 51 | 1.9 / 0.5 / 0.4 |
| ix_outbox_relay | Outbox 릴레이 | ref | 50 | 50 | 7.2 / 0.4 / 0.4 |

DB 설계 9.2의 인덱스 중 ix_refund_status는 쓰는 조회가 아직 코드에 없어 점검하지 못했다.

## 5. 결제 API 부하 (TC-NFR-04)

### 방법

`./gradlew apiLoadTest`로 결제 생성과 조회를 각각 초당 100건, 합해서 초당 200건씩 300초 동안 보냈다. 결제 1,000만 건이 들어 있는 DB에서 쟀고, 앞의 30초는 예열로 보내 결과에서 뺐다. 모든 요청은 가맹점 서명을 거친다. 조회 대상은 부하 도구가 방금 만든 결제 중에서 무작위로 고르므로, 오래된 결제의 조회 시간은 들어 있지 않다.

응답이 늦어도 다음 요청을 미루지 않으며, 응답 시간은 보낼 예정이던 시각부터 잰다.

### 결과

| API | 요청 | 오류 | p50(ms) | p95(ms) | p99(ms) | 최대(ms) |
| --- | --- | --- | --- | --- | --- | --- |
| 결제 생성 | 30,000 | 0 | 5.8 | 9.0 | 15.7 | 100.4 |
| 결제 조회 | 30,000 | 0 | 3.7 | 6.2 | 9.1 | 81.4 |

목표를 만족해 튜닝하지 않았다.

## 6. 남은 개선점

**원장 잔액 조회**는 인덱스로 행을 찾지만, 금액을 읽으려고 원장 행을 다시 읽는다. 대사가 계정 전체 잔액(CUSTODY_DEPOSIT, CUSTODY_VAULT)을 구할 때 쓴다. 가맹점별 잔액은 원장 서비스에 있지만 아직 테스트만 부른다.

측정용 DB에만 (account_code, merchant_id, side, amount) 인덱스를 추가해 비교했다. MySQL을 다시 띄운 뒤 이어서 두 번 실행한 시간이다.

| 조회 | 지금 | 인덱스 추가 후 |
| --- | --- | --- |
| CUSTODY_DEPOSIT 전체 잔액 | 24.0초 / 25.8초 | 3.0초 / 2.1초 |
| 가맹점 1곳의 MERCHANT_PAYABLE 잔액 | 11.5초 / 2.1초 | 28ms / 17ms |

인덱스 추가와 통계 갱신에 82초 걸렸다. 인덱스 크기와, 분개를 쓸 때 늘어나는 비용은 재지 않았다. 스키마 변경이라 적용하지 않았다.

**가맹점 수**: 정산 결제 수집은 가맹점 100곳(파티션마다 25곳)에서만 쟀다. 가맹점이 많아지면 IN 목록도 길어지며, 그 영향은 재지 않았다.

## 7. 다시 측정하는 방법

실제 결제가 없는 측정 전용 DB에서만 한다. 합성 데이터는 실제 결제가 있으면 만들어지지 않는다. `.env`의 `CHAIN_RPC_URL`과 `CHAIN_RPC_URL_FALLBACK`은 `http://127.0.0.1:9`처럼 응답하지 않는 주소로 둔다. 정산을 돌리면 합성 가맹점의 무작위 주소로 지급 출금이 만들어지기 때문이다.

1. DB를 띄우고 데이터를 만든다. 중간에 끊기면 같은 인자로 다시 실행해 이어서 만든다.

   ```bash
   docker compose -f deploy/docker-compose.yml --env-file .env up -d mysql kafka
   ```

   ```bash
   deploy/sample-data.sh 1000000 100 2026-01-10 2026-01-10
   ```

2. 애플리케이션을 띄우고 백오피스 계정으로 `POST /admin/v1/batch/jobs/settlementJob/run`에 `{"base": "2026-01-10"}`을 보낸다. 시간은 `BATCH_STEP_EXECUTION`과 `BATCH_JOB_EXECUTION`의 시작·종료 시각으로 계산한다.
3. 조회를 점검한다. 먼저 8장의 SQL로 나머지 테이블을 채운다. 접속 정보는 환경 변수 `DB_URL`, `DB_USER`, `DB_PASSWORD`로 준다. 호스트에서 compose의 MySQL에 붙을 때 `DB_URL`은 `jdbc:mysql://127.0.0.1:3306/stablepg?allowPublicKeyRetrieval=true&useSSL=false`다.

   ```bash
   server/gradlew -p server indexCheck
   ```

4. 로컬 가맹점을 만들고 부하를 준다. 시드 스크립트가 출력한 키를 환경 변수 `LOAD_API_KEY`, `LOAD_SIGNING_SECRET`으로 준다. 실제 API로 결제를 만들므로, 이 뒤에는 같은 DB에 합성 데이터를 더 만들 수 없다.

   ```bash
   server/gradlew -p server apiLoadTest
   ```

## 8. 조회 점검용 채움 SQL

`sampleDataJob`이 만들지 않는 테이블을 채운다. 측정 전용 DB에서만 실행한다. 대기 상태 행은 일부만 두어 4장 표의 예상 행 50, 100이 여기서 나온다. 채운 웹훅 대기 행 50개는 짝이 되는 이벤트가 없어, 애플리케이션을 띄우면 웹훅 워커가 ERROR 로그를 남기고 실패로 끝낸다.

```sql
INSERT INTO sweep (payment_id, deposit_address, amount, tx_hash, status, created_at, updated_at)
SELECT id, deposit_address, amount, CONCAT('0x',SHA2(CONCAT('s',id),256)), IF(id%20000=10,'REQUESTED','CONFIRMED'), approved_at, approved_at FROM payment WHERE approved_at IS NOT NULL AND id <= 1000000;
INSERT INTO outbox_event (event_id, event_type, aggregate_key, payload, published_at, created_at)
SELECT UUID(), 'payment.approved', payment_key, JSON_OBJECT('paymentKey',payment_key), IF(id%20000=10,NULL,approved_at), approved_at FROM payment WHERE approved_at IS NOT NULL AND id <= 1000000;
INSERT INTO webhook_delivery (merchant_id, event_id, url, status, attempt, next_retry_at, created_at)
SELECT merchant_id, UUID(), 'https://example.com/webhook', IF(id%20000=10,'PENDING','DELIVERED'), 1, IF(id%20000=10,approved_at,NULL), approved_at FROM payment WHERE approved_at IS NOT NULL AND id <= 1000000;
INSERT INTO recon_mismatch (type, dedup_key, merchant_id, payment_id, diff_amount, status, created_at)
SELECT ELT(1+id%3,'UNDETECTED_DEPOSIT','LATE_DEPOSIT','UNDERPAID'), CONCAT('fill-',id), merchant_id, id, 1, IF(id%1000=10,'OPEN','RESOLVED'), created_at FROM payment WHERE id <= 100000;
INSERT INTO approval_request (action_type, target_type, target_id, payload, status, requested_by, created_at)
SELECT 'REFUND','REFUND', id, JSON_OBJECT(), IF(id%1000=10,'PENDING','APPROVED'), 1, created_at FROM payment WHERE id <= 100000;
ANALYZE TABLE payment, payment_status_history, refund, chain_transfer, sweep, withdrawal, ledger_txn, ledger_entry, settlement, settlement_item, recon_mismatch, outbox_event, webhook_delivery, approval_request;
```
