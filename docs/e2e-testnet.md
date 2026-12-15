# GIWA Sepolia 종단 수동 실행 절차서

요구사항 9.3의 1단계 완료 기준(테스트넷에서 결제 생성부터 승인, 부분 환불, 정산 지급, 대사 일치까지 한 번에 통과)을 확인하는 절차다. 시나리오는 [QA 문서 7.2](04-qa.md)를 따른다. 같은 단계와 금액을 로컬 EVM 노드에서 실행하는 자동 테스트는 `server/src/test/kotlin/io/stablepg/e2e/EndToEndChainTest.kt`이며, 아래 기대 결과의 금액과 건수는 그 테스트로 확인한 값이다. 자동 테스트는 기준일 제한을 넘기려고 흐름이 끝난 뒤 그 거래의 시각을 지난 날로 옮겨 정산·대사 Job을 직접 실행한다. 이 절차는 다음 날의 스케줄 실행을 기다린다.

> 이 절차는 아직 실행하지 않았다. 실행한 사람이 6장의 기록표를 채운다.

## 1. 현재 구현과 QA 7.2의 차이

절차는 현재 구현으로 실행할 수 있게 적었다. 아래 두 가지는 QA 7.2의 문구와 다르다.

| QA 7.2 | 현재 구현 | 이 절차의 방법 |
| --- | --- | --- |
| 6. 다음 날(KST) 기준일을 전날로 지정해 정산 Job을 수동 실행 | 매일 01:00 정산 Job과 02:00 대사 Job이 전날을 기준일로 자동 실행된다. 이미 완료된 기준일은 수동 실행이 409로 거부된다 | 1~5단계를 같은 날(KST) 안에 끝내고, 다음 날 자동 실행된 결과를 확인한다. 자동 실행 시각에 애플리케이션이 꺼져 있었으면 4장의 방법으로 수동 실행한다 |
| 8. 원장 합계 검증을 실행 | 합계 검증을 부르는 API가 아직 없다 | 5장의 SQL로 차대 합계와 계정 잔액을 조회한다 |

## 2. 준비

### 2.1 도구

- Docker, Docker Compose
- Foundry(`forge`, `cast`)
- `openssl`, `jq`

### 2.2 지갑

테스트넷 전용으로 새로 만든 키만 쓴다. 메인넷 자금이 있거나 다른 곳에서 쓰는 지갑은 쓰지 않는다. 키는 `.env`와 Foundry 키스토어에만 두고, 문서·커밋·로그·채팅에 남기지 않는다.

| 지갑 | 용도 | 필요한 잔액 |
| --- | --- | --- |
| 수탁 지갑 | 수집 대상, 환불·지급 전송 | 출금 가스용 테스트넷 ETH. 결제 토큰은 0에서 시작한다(8단계 비교가 간단해진다) |
| 릴레이어 | 수집 트랜잭션 전송 | 수집 가스용 테스트넷 ETH |
| 구매자 지갑 | 입금, 환불 수신 | 결제 토큰 405 이상, 전송 가스용 테스트넷 ETH |
| 정산 지갑 | 가맹점 지급 수신 | 없음 |
| 배포 지갑 | 수집 컨트랙트 배포 | 배포 가스용 테스트넷 ETH |

입금 주소에는 ETH를 넣지 않는다. 수집은 EIP-7702 위임과 릴레이어로 한다(설계 8.4).

새 지갑과 키스토어는 아래처럼 만든다. 개인키는 화면에 한 번 나오므로 바로 키스토어에 넣는다.

```bash
cast wallet new
```

```bash
cast wallet import buyer --interactive
```

입금 주소용 시드(`DEPOSIT_SEED`)와 그 시드의 `m/44'/60'/0'/0` 확장 공개키(`DEPOSIT_XPUB`)는 짝이 맞아야 한다. 아래 스크립트가 새 짝을 만들어 `.env`에 넣을 두 줄을 한 번만 출력한다. 파일에는 저장하지 않는다.

```bash
deploy/generate-deposit-keys.sh
```

### 2.3 수집 컨트랙트 배포

수탁 지갑과 릴레이어 주소를 생성자 인자로 넣어 배포한다. 배포 결과의 주소를 `SWEEP_DELEGATE_ADDRESS`에 적는다.

```bash
cd contracts && forge create src/SweepDelegate.sol:SweepDelegate --rpc-url "$CHAIN_RPC_URL" --account deployer --broadcast --constructor-args "$VAULT_ADDRESS" "$RELAYER_ADDRESS"
```

### 2.4 설정

루트의 `.env.example`을 `.env`로 복사해 채운다. 테스트넷에서 정해지는 값은 아래와 같다. 나머지는 [README](../README.md)의 실행 방법을 따른다.

| 설정 | 값 |
| --- | --- |
| `CHAIN_ID` | 91342 |
| `CHAIN_RPC_URL` | 본인 Alchemy GIWA Sepolia 엔드포인트. 키가 들어 있으므로 `.env`에만 둔다 |
| `CHAIN_RPC_URL_FALLBACK` | 다른 GIWA Sepolia 엔드포인트 |
| `TOKEN_ADDRESS` | 테스트넷 결제 토큰 컨트랙트 주소 |
| `TOKEN_DECIMALS` | 아래 명령으로 확인한 값 |
| `SWEEP_DELEGATE_ADDRESS` | 2.3에서 배포한 주소 |
| `CONFIRMATIONS` | 10 ([설계 8.1](02-design.md)) |
| `SCAN_BATCH_BLOCKS` | 10 ([설계 8.1](02-design.md)). Alchemy 무료 요금제의 eth\_getLogs 구간 한도에 맞춘 값이다 |
| `PAYMENT_EXPIRE_MINUTES` | 입금을 마칠 수 있는 충분한 시간(예: 60) |

```bash
cast call "$TOKEN_ADDRESS" "decimals()(uint8)" --rpc-url "$CHAIN_RPC_URL"
```

### 2.5 기동과 가맹점

DB는 이 실행 전용의 빈 상태로 시작한다. 8단계의 원장·온체인 비교는 이 실행의 거래만 있다고 가정한다. 빈 DB에서 스캐너는 기동 시점의 최신 블록부터 읽으므로, 결제를 만들기 전에 애플리케이션을 먼저 기동한다.

```bash
docker compose -f deploy/docker-compose.yml --env-file .env up -d --build
```

```bash
curl -i http://localhost:8080/actuator/health
```

수수료율 100bps인 가맹점 A를 만든다. 출력된 API 키와 서명 비밀키를 셸 변수 `API_KEY`, `API_SECRET`에만 넣는다.

```bash
deploy/seed-merchant.sh "$SETTLEMENT_WALLET" "가맹점 A" 100
```

### 2.6 셸 도우미

금액은 토큰 단위 × 10^`TOKEN_DECIMALS`의 정수 문자열이다. 아래 함수는 가맹점 API 서명(HMAC-SHA256(timestamp + method + path + body), 소문자 16진수)을 붙여 요청한다.

```bash
units() { echo "$1 * 10^$TOKEN_DECIMALS" | bc; }

api() {
  local method=$1 path=$2 body=${3:-} key=${4:-} ts sig
  ts=$(date +%s)
  sig=$(printf '%s%s%s%s' "$ts" "$method" "$path" "$body" | openssl dgst -sha256 -hmac "$API_SECRET" -r | cut -d' ' -f1)
  local args=(-s -X "$method" "http://localhost:8080$path" -H "X-Api-Key: $API_KEY" -H "X-Timestamp: $ts" -H "X-Signature: $sig")
  [ -n "$body" ] && args+=(-H "Content-Type: application/json" --data-raw "$body")
  [ -n "$key" ] && args+=(-H "Idempotency-Key: $key")
  curl "${args[@]}"
}

balance() { cast call "$TOKEN_ADDRESS" "balanceOf(address)(uint256)" "$1" --rpc-url "$CHAIN_RPC_URL"; }

sql() { docker compose -f deploy/docker-compose.yml exec -T mysql mysql -ustablepg -pstablepg-local stablepg -e "$1"; }
```

`sql`의 접속 정보는 compose 기본값이다. `.env`에서 바꿨으면 그 값을 쓴다.

## 3. 1일차 실행 (같은 날 KST 안에)

시작 전에 수탁 지갑의 결제 토큰 잔액을 기록한다.

```bash
balance "$VAULT_ADDRESS"
```

### 1단계. 결제 3건 생성

금액 100, 250, 40으로 만든다. 응답의 `paymentKey`와 `depositAddress`를 기록한다.

```bash
for a in 100 250 40; do api POST /api/v1/payments "{\"orderNo\":\"TESTNET-$a-$(date +%s)\",\"amount\":\"$(units $a)\"}" "testnet-$a-$(date +%s)"; echo; done
```

기대 결과: 세 응답 모두 HTTP 201, `status`는 `REQUESTED`, `chainId`는 91342.

### 2단계. 구매자 지갑에서 입금

각 입금 주소로 요청 금액을 보낸다.

```bash
cast send "$TOKEN_ADDRESS" "transfer(address,uint256)" "$DEPOSIT_100" "$(units 100)" --account buyer --rpc-url "$CHAIN_RPC_URL"
```

250, 40 결제도 같은 방법으로 보낸다. 트랜잭션 해시 세 개를 기록한다.

### 3단계. 승인과 수집 확인

컨펌 수(`CONFIRMATIONS`)만큼 블록이 쌓이면 승인되고, 승인 뒤 수집이 나간다.

```bash
api GET "/api/v1/payments/$PAYMENT_KEY_100" | jq '{status, approvedAt}'
```

```bash
sql "SELECT payment_id, status, tx_hash FROM sweep ORDER BY id"
```

```bash
balance "$VAULT_ADDRESS"
```

기대 결과:

- 세 결제의 `status`가 `APPROVED`다.
- 수집 3건이 `CONFIRMED`다. 익스플로러에서 수집 트랜잭션이 릴레이어가 보낸 타입 4 트랜잭션인지 확인한다.
- 세 입금 주소의 잔액이 0이다.
- 수탁 지갑 잔액이 시작 때보다 390 늘었다.

### 4단계. 부분 환불

250 결제에서 100을 구매자 지갑으로 환불한다.

```bash
api POST "/api/v1/payments/$PAYMENT_KEY_250/refunds" "{\"amount\":\"$(units 100)\",\"toAddress\":\"$BUYER_ADDRESS\"}" "testnet-refund-$(date +%s)"
```

```bash
api GET "/api/v1/payments/$PAYMENT_KEY_250" | jq '{status, refunds}'
```

```bash
sql "SELECT source_type, source_id, status, tx_hash FROM withdrawal ORDER BY id"
```

기대 결과: 접수 응답 HTTP 202. 출금이 확정되면 환불 `COMPLETED`, 결제 `PARTIAL_REFUNDED`, 구매자 지갑 잔액이 100 늘었다.

### 5단계. 과다 입금

네 번째 결제(10)를 만들고 15를 입금한다.

```bash
api POST /api/v1/payments "{\"orderNo\":\"TESTNET-10-$(date +%s)\",\"amount\":\"$(units 10)\"}" "testnet-10-$(date +%s)"
```

```bash
cast send "$TOKEN_ADDRESS" "transfer(address,uint256)" "$DEPOSIT_10" "$(units 15)" --account buyer --rpc-url "$CHAIN_RPC_URL"
```

```bash
sql "SELECT type, status, diff_amount, payment_id, recon_run_id FROM recon_mismatch"
```

기대 결과: 결제는 `APPROVED`이고, 과다 입금(`OVERPAYMENT`) 불일치 1건이 차이 금액 5, `recon_run_id` NULL(실시간 등록)로 있다. 이 결제도 수집되어 수탁 지갑 잔액이 시작 때보다 405 − 100 = 305 많다.

## 4. 2일차 확인 (02:00 KST 이후)

애플리케이션은 밤새 켜 둔다. 01:00에 정산 Job이, 02:00에 대사 Job이 전날을 기준일로 실행된다.

자동 실행 시각에 꺼져 있었으면 백오피스 계정(README 실행 방법 5번)으로 로그인해 받은 토큰을 `ADMIN_TOKEN`에 넣고, 정산 Job을 먼저 실행한다. 지급이 끝난 뒤 `settlementJob`을 `reconciliationJob`으로 바꿔 대사 Job을 실행한다. `base`는 1일차 날짜(KST)다.

```bash
curl -X POST http://localhost:8080/admin/v1/batch/jobs/settlementJob/run -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' -d '{"base":"<1일차 날짜 yyyy-MM-dd>"}'
```

### 6단계. 정산과 지급

```bash
sql "SELECT merchant_id, settle_date, approved_amount, refunded_amount, fee_amount, payout_amount, status FROM settlement"
```

```bash
balance "$SETTLEMENT_WALLET"
```

기대 결과(수수료율 100bps):

| 항목 | 값 |
| --- | --- |
| 승인 합계 | 400 |
| 환불 합계 | 100 |
| 수수료 | 3 (4.0 − 환급 1.0) |
| 지급액 | 297 |
| 상태 | `PAID` |

정산 지갑에 297이 도착했다. 정산 지급 출금(`source_type` = `SETTLEMENT`)이 `CONFIRMED`이고 `tx_hash`가 있다.

### 7단계. 대사

```bash
sql "SELECT recon_date, target_count, matched_count, mismatch_count, mismatch_amount, finished_at FROM recon_run"
```

```bash
sql "SELECT type, status, diff_amount, recon_run_id FROM recon_mismatch"
```

기대 결과:

- 전날 날짜의 `recon_run`이 있고 `finished_at`이 채워져 있다.
- 불일치는 5단계의 `OVERPAYMENT` 1건뿐이다. 대사는 이미 등록된 같은 건을 다시 등록하지 않고 세기만 하므로 `mismatch_count`는 1, `mismatch_amount`는 5다.
- `target_count` − `matched_count`가 `mismatch_count`와 같다. 다르면 보류된 대상(확정 전 전송 등)이 있으므로 원인을 기록한다.

### 8단계. 원장 합계와 온체인 잔액

전체 차변 합과 대변 합:

```bash
sql "SELECT side, SUM(amount) FROM ledger_entry GROUP BY side"
```

분개 묶음마다 차대가 맞는지(결과가 비어야 한다):

```bash
sql "SELECT txn_id FROM ledger_entry GROUP BY txn_id HAVING SUM(CASE side WHEN 'DR' THEN amount ELSE 0 END) <> SUM(CASE side WHEN 'CR' THEN amount ELSE 0 END)"
```

계정별 잔액(차변 − 대변):

```bash
sql "SELECT account_code, SUM(CASE side WHEN 'DR' THEN amount ELSE -amount END) AS net FROM ledger_entry GROUP BY account_code"
```

기대 결과:

- 차변 합과 대변 합이 같다. 차대가 맞지 않는 분개 묶음이 없다.
- `CUSTODY_VAULT` 잔액이 수탁 지갑의 결제 토큰 잔액 변화와 같다: 405 − 100 − 297 = 8(수수료 3 + 과다 입금 5).
- `CUSTODY_DEPOSIT` 잔액이 네 입금 주소 잔액의 합(모두 수집됐으면 0)과 같다.

## 5. 문제가 생기면

- 결과가 기대와 다르면 QA 7.4 형식으로 결함을 기록한다. 원장이 틀렸으면 치명 결함이다(QA 7.3).
- 로그나 설정을 기록에 붙일 때 RPC 주소, 키, `.env` 내용이 섞이지 않았는지 확인한다.

## 6. 실행 기록표

| 단계 | 확인 결과 | 트랜잭션 해시 | 비고 |
| --- | --- | --- | --- |
| 1. 결제 3건 생성 | | | 결제 키 |
| 2. 입금 3건 | | | |
| 3. 승인, 수집, 수탁 지갑 +390 | | | 수집 해시 3개 |
| 4. 부분 환불 100 | | | 환불 출금 해시 |
| 5. 과다 입금 불일치 | | | |
| 6. 정산 지급 297 | | | 지급 출금 해시 |
| 7. 대사(과다 입금 1건 외 불일치 없음) | | | |
| 8. 차대 합계, 수탁 자산과 온체인 잔액 | | | |

실행 일시(KST), 실행자, 애플리케이션 커밋을 함께 적는다. 설계 8.1과 다른 설정값을 썼다면 그 값도 적는다.
