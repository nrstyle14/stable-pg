#!/usr/bin/env bash
# 장애 재현 공통 함수(WP-22). 시나리오 스크립트(01~04)가 source한다. 로컬 전용이다.
#
# - 시나리오마다 새 환경을 띄우고(compose 프로젝트 stablepg-chaos) 끝나면 볼륨까지 지운다.
# - 키(입금 시드, 수탁 지갑·릴레이어 개인키, KEK, JWT 서명키), 가맹점 API 키, 백오피스 비밀번호는 실행할 때마다
#   저장소 밖 작업 폴더(CHAOS_WORK, 기본은 임시 폴더)에 새로 만들고, 끝나면 폴더째 지운다. 화면과 결과 파일에 쓰지 않는다.
# - 체인은 compose 안의 anvil이다. 메인넷이나 테스트넷에 붙지 않는다.
#
# 환경 변수
#   CHAOS_OUT   결과 파일을 남길 폴더. 기본은 작업 폴더(끝나면 지워짐)
#   CHAOS_KEEP  1이면 끝난 뒤 환경과 작업 폴더를 남긴다(직접 조사할 때)
set -euo pipefail
export PYTHONDONTWRITEBYTECODE=1

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CHAOS=$ROOT/deploy/chaos
PROJECT=stablepg-chaos
umask 077
export CHAOS_WORK=${CHAOS_WORK:-$(mktemp -d "${TMPDIR:-/tmp}/stablepg-chaos.XXXXXX")}
OUT=${CHAOS_OUT:-$CHAOS_WORK}
mkdir -p "$CHAOS_WORK" "$OUT"
DC=(docker compose -p "$PROJECT" -f "$ROOT/deploy/docker-compose.yml" -f "$CHAOS/docker-compose.chaos.yml" --env-file "$CHAOS_WORK/env")
NODE=http://localhost:8545   # anvil 컨테이너 안에서 본 노드 주소
KST_TODAY=$(TZ=Asia/Seoul date +%F)
KST_YESTERDAY=$(python3 -c "import datetime,zoneinfo; print(datetime.datetime.now(zoneinfo.ZoneInfo('Asia/Seoul')).date() - datetime.timedelta(days=1))")

export CHAOS_CLIENT=$CHAOS/client.py
C() { python3 "$CHAOS_CLIENT" "$@"; }

# 결과 기록. 시나리오 스크립트가 REPORT를 정한다.
note() { printf '%s  %s\n' "$(date -u +%H:%M:%S)" "$*" | tee -a "$REPORT"; }
section() { printf '\n== %s\n' "$*" | tee -a "$REPORT"; }

sql() { "${DC[@]}" exec -T mysql mysql -N -B -ustablepg -pstablepg-local stablepg -e "$1" 2>/dev/null; }
show() { "${DC[@]}" exec -T mysql mysql -t -ustablepg -pstablepg-local stablepg -e "$1" 2>/dev/null | tee -a "$REPORT"; }
cast() { "${DC[@]}" exec -T anvil cast "$@"; }

# toxiproxy: 연결 끊기와 지연
toxi() { curl -sf -X "$1" "http://127.0.0.1:8474$2" ${3:+-d "$3"} >/dev/null; }
proxy_enabled() { toxi POST "/proxies/$1" "{\"enabled\":$2}"; }
add_latency() { toxi POST "/proxies/$1/toxics" "{\"name\":\"lat-$3\",\"type\":\"latency\",\"stream\":\"$3\",\"attributes\":{\"latency\":$2}}"; }
remove_latency() { toxi DELETE "/proxies/$1/toxics/lat-$2"; }

check_ports() {
  for p in 3306 29092 8080 8081 9090 3000 18545 8474; do
    if (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null; then
      echo "포트 $p를 이미 쓰고 있습니다. 실행 중인 compose를 내린 뒤 다시 실행하세요." >&2
      exit 1
    fi
  done
}

wait_health() {
  for _ in $(seq 240); do curl -sf localhost:8081/actuator/health >/dev/null && return 0; sleep 1; done
  echo "애플리케이션이 기동하지 않았습니다." >&2
  "${DC[@]}" logs --tail 80 app >&2
  return 1
}

json_field() { python3 -c "import json,sys; d=json.load(sys.stdin); d=d[0] if isinstance(d,list) else d; print(d$1)"; }

# 애플리케이션 로그를 컨테이너별 파일로 남기고 app.log로 합친다. 같은 컨테이너는 덮어써서 중복되지 않는다.
save_logs() {
  local id
  id=$("${DC[@]}" ps -aq app 2>/dev/null | head -1)
  [ -n "$id" ] && "${DC[@]}" logs --no-log-prefix app > "$CHAOS_WORK/app-$id.log" 2>/dev/null || true
  cat "$CHAOS_WORK"/app-*.log > "$CHAOS_WORK/app.log" 2>/dev/null || true
}

seed_merchant() {
  local name=$1 addr out
  addr=$(cast wallet new --json | json_field "['address']")
  out=$("${DC[@]}" run --rm --no-TTY app --spring.main.web-application-type=none --logging.level.root=WARN \
    "--stablepg.seed.merchant-name=chaos-$name" "--stablepg.seed.settlement-address=$addr" --stablepg.seed.fee-rate-bps=100 2>/dev/null)
  printf '%s\n' "$out" | python3 -c "
import json,re,sys
t=sys.stdin.read(); g=lambda k: re.search(k+r'\s+(\S+)', t).group(1)
json.dump({'merchantId': int(g('merchantId')), 'apiKey': g('apiKey'), 'signingSecret': g('signingSecret')}, open(sys.argv[1], 'w'))
" "$CHAOS_WORK/merchant-$name.json"
}

seed_admin() {
  local role=$1 login="chaos-$(echo "$1" | tr 'A-Z' 'a-z')" pw
  pw=$(openssl rand -base64 18)
  SEED_ADMIN_PASSWORD=$pw "${DC[@]}" run --rm --no-TTY -e SEED_ADMIN_PASSWORD app --spring.main.web-application-type=none \
    --logging.level.root=WARN "--stablepg.seed.admin-login=$login" "--stablepg.seed.admin-role=$role" >/dev/null 2>&1
  python3 -c "import json,sys; json.dump({'loginId': sys.argv[1], 'password': sys.argv[2]}, open(sys.argv[3], 'w'))" "$login" "$pw" "$CHAOS_WORK/admin-$role.json"
}

# 새 환경을 띄운다. $1: 결제 만료 시간(분), $2: 만들 가맹점 수
setup() {
  local expire=${1:-15} merchants=${2:-1}
  check_ports
  trap teardown EXIT
  note "작업 폴더: $CHAOS_WORK"
  : > "$CHAOS_WORK/env"
  "${DC[@]}" build -q app >/dev/null
  "${DC[@]}" up -d --no-build anvil mysql kafka toxiproxy >/dev/null 2>&1
  for _ in $(seq 60); do cast chain-id --rpc-url $NODE >/dev/null 2>&1 && break; sleep 1; done

  local vault relayer funder token delegate bin=$ROOT/server/src/test/resources/chain
  vault=$(cast wallet new --json); relayer=$(cast wallet new --json)
  local va vk ra rk
  va=$(echo "$vault" | json_field "['address']"); vk=$(echo "$vault" | json_field "['private_key']")
  ra=$(echo "$relayer" | json_field "['address']"); rk=$(echo "$relayer" | json_field "['private_key']")
  funder=$(cast rpc --rpc-url $NODE eth_accounts | json_field "")
  for a in "$va" "$ra"; do cast rpc --rpc-url $NODE anvil_setBalance "$a" 0x56bc75e2d63100000 >/dev/null; done
  token=$(cast send --rpc-url $NODE --unlocked --from "$funder" --json --create "0x$(cat "$bin/TestToken.bin")" | json_field "['contractAddress']")
  delegate=$(cast send --rpc-url $NODE --unlocked --from "$funder" --json \
    --create "0x$(cat "$bin/SweepDelegate.bin")$(cast abi-encode 'f(address,address)' "$va" "$ra" | sed s/^0x//)" | json_field "['contractAddress']")
  "$ROOT/deploy/generate-deposit-keys.sh" > "$CHAOS_WORK/deposit.out" 2>/dev/null

  {
    echo "CHAIN_ID=$(cast chain-id --rpc-url $NODE)"
    echo "CHAIN_RPC_URL=http://toxiproxy:28545"
    echo "CHAIN_RPC_URL_FALLBACK=http://toxiproxy:28546"
    echo "TOKEN_ADDRESS=$token"
    echo "TOKEN_DECIMALS=6"
    echo "CONFIRMATIONS=3"
    grep -E '^DEPOSIT_(SEED|XPUB)=' "$CHAOS_WORK/deposit.out"
    echo "VAULT_ADDRESS=$va"
    echo "VAULT_PRIVATE_KEY=${vk#0x}"
    echo "RELAYER_PRIVATE_KEY=${rk#0x}"
    echo "SWEEP_DELEGATE_ADDRESS=$delegate"
    echo "PAYMENT_EXPIRE_MINUTES=$expire"
    echo "REFUND_APPROVAL_AMOUNT=1000000000"
    echo "SIGNING_SECRET_KEK=$(openssl rand -base64 32)"
    echo "ADMIN_JWT_SECRET=$(openssl rand -base64 32)"
    echo "DB_URL=jdbc:mysql://toxiproxy:23306/stablepg"
  } > "$CHAOS_WORK/env"
  rm -f "$CHAOS_WORK/deposit.out"
  python3 -c "import json,sys; json.dump(dict(rpc='http://127.0.0.1:18545', funder=sys.argv[1], token=sys.argv[2], vault=sys.argv[3]), open(sys.argv[4],'w'))" \
    "$funder" "$token" "$va" "$CHAOS_WORK/chain.json"
  C mint "$funder" 100000000

  for i in $(seq "$merchants"); do seed_merchant "m$i"; done
  seed_admin OPERATOR
  seed_admin APPROVER
  "${DC[@]}" up -d --no-build app prometheus grafana >/dev/null 2>&1
  wait_health
  # 스캐너는 처음 돌 때 그 시점의 최신 블록을 커서로 잡는다. 그 전에 보낸 입금은 읽지 않으므로 커서가 생길 때까지 기다린다.
  for _ in $(seq 60); do [ "$(sql "SELECT COUNT(*) FROM scan_cursor")" -ge 1 ] && break; sleep 1; done
  note "환경 기동: 로컬 EVM 노드, 컨펌 3, 결제 만료 ${expire}분, 가맹점 ${merchants}곳"
}

# 애플리케이션을 새 설정으로 다시 만든다. $1: 컨슈머 기동, $2: 출금 워커 기동(true/false)
restart_app() {
  save_logs
  export CHAOS_CONSUMERS=${1:-true} CHAOS_WITHDRAWAL_WORKER=${2:-true}
  "${DC[@]}" up -d --no-build --force-recreate app >/dev/null 2>&1
  wait_health
}

kill_app() { docker kill -s KILL "$("${DC[@]}" ps -q app)" >/dev/null; }
# JVM 스레드 덤프를 애플리케이션 로그(표준 출력)에 남긴다. 프로세스는 계속 돈다.
dump_threads() { docker kill -s QUIT "$("${DC[@]}" ps -q app)" >/dev/null 2>&1 || true; sleep 2; }
start_app() { "${DC[@]}" start app >/dev/null 2>&1; wait_health; }

head_block() { cast block-number --rpc-url $NODE; }
cursor_block() { sql "SELECT COALESCE(MAX(last_block_number), 0) FROM scan_cursor"; }
outbox_unpublished() { sql "SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL"; }
consumer_lag() {
  "${DC[@]}" exec -T kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --all-groups 2>/dev/null |
    awk '$6 ~ /^[0-9]+$/ { s += $6 } END { print s + 0 }'
}

# 스캐너가 노드 끝까지 읽고, outbox와 컨슈머 적체가 0이 될 때까지 기다린다.
wait_caught_up() {
  local limit=${1:-300}
  for _ in $(seq "$limit"); do
    if [ "$(cursor_block)" -ge "$(( $(head_block) ))" ] && [ "$(outbox_unpublished)" = 0 ] && [ "$(consumer_lag)" = 0 ]; then return 0; fi
    sleep 1
  done
  note "따라잡기 시간 초과: cursor=$(cursor_block) head=$(head_block) outbox=$(outbox_unpublished) lag=$(consumer_lag)"
  return 1
}

prom() { curl -s localhost:9090/api/v1/query --data-urlencode "query=$1" | python3 -c "
import json,sys; r=json.load(sys.stdin)['data']['result']
print(json.dumps([[{k:v for k,v in x['metric'].items() if k not in ('__name__','instance','job')}, x['value'][1]] for x in r], ensure_ascii=False))"; }

# 대사·정산 Job은 기준일이 오늘(KST)보다 이전이어야 한다. 오늘 만든 거래를 확인하려고, 애플리케이션을 멈추고
# 업무 테이블의 날짜·시각 컬럼을 모두 정확히 하루 앞당긴 뒤 다시 띄운다. 거래 사이의 상대 시각은 그대로다.
# Spring Batch 메타 테이블과 Flyway 이력은 건드리지 않는다. 이후 기준일은 KST_YESTERDAY다.
shift_to_yesterday() {
  [ "${SHIFTED:-0}" = 1 ] && return 0
  save_logs
  "${DC[@]}" stop app >/dev/null 2>&1
  local stmts
  stmts=$(sql "SET SESSION group_concat_max_len = 65536; SELECT CONCAT('UPDATE \`', TABLE_NAME, '\` SET ', GROUP_CONCAT(CONCAT('\`', COLUMN_NAME, '\` = \`', COLUMN_NAME, '\` - INTERVAL 1 DAY') SEPARATOR ', '), ';')
    FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = 'stablepg' AND DATA_TYPE IN ('datetime', 'date', 'timestamp')
    AND TABLE_NAME NOT LIKE 'BATCH\\_%' AND TABLE_NAME <> 'flyway_schema_history' GROUP BY TABLE_NAME")
  sql "$stmts"
  start_app
  SHIFTED=1
  note "애플리케이션을 멈추고 업무 테이블의 날짜·시각을 하루 앞당김(오늘 거래 → $KST_YESTERDAY 거래)"
}

# 실제 체인은 블록을 계속 만들지만 로컬 노드는 트랜잭션이 있을 때만 만든다. 진행 중인 수집·출금이 컨펌을 받도록 블록을 더 만든다.
settle_in_flight() {
  note "진행 중인 수집·출금(컨펌 전): 수집 $(sql "SELECT COUNT(*) FROM sweep WHERE status IN ('REQUESTED','SENT')")건, 출금 $(sql "SELECT COUNT(*) FROM withdrawal WHERE status IN ('REQUESTED','SIGNED','SENT')")건"
  if [ "${CHAOS_WITHDRAWAL_WORKER:-true}" = true ]; then
    mine_until "(SELECT COUNT(*) FROM sweep WHERE status IN ('REQUESTED','SENT')) + (SELECT COUNT(*) FROM withdrawal WHERE status IN ('REQUESTED','SIGNED','SENT')) = 0" 300
  else
    mine_until "(SELECT COUNT(*) FROM sweep WHERE status IN ('REQUESTED','SENT')) = 0" 300
  fi
}

run_recon() {
  [ "${SHIFTED:-0}" = 1 ] || settle_in_flight
  shift_to_yesterday
  # 운영 일정(설계 9.1)은 정산(01:00) 다음 대사(02:00)다. 그날 정산을 돌리지 않았으면 먼저 돌린다.
  # 돌리지 않으면 대사의 정산 누락 확인(settlementCoverageStep)이 그날 승인 결제를 모두 누락으로 잡는다.
  if [ "$(sql "SELECT COUNT(*) FROM settlement WHERE settle_date = '$KST_YESTERDAY'")" = 0 ]; then
    section "정산(settlementJob, 기준일 $KST_YESTERDAY) — 대사 전 운영 순서대로"
    note "실행 결과: $(C admin OPERATOR POST /admin/v1/batch/jobs/settlementJob/run "{\"base\":\"$KST_YESTERDAY\"}")"
    # 운영에서는 대사까지 한 시간이 있다. 그 사이 지급 출금이 끝나도록 블록을 만든다.
    settle_in_flight
  fi
  section "대사(reconciliationJob, 기준일 $KST_YESTERDAY)"
  note "실행 결과: $(C admin OPERATOR POST /admin/v1/batch/jobs/reconciliationJob/run "{\"base\":\"$KST_YESTERDAY\"}")"
  show "SELECT id, recon_date, target_count, matched_count, mismatch_count, mismatch_amount FROM recon_run WHERE recon_date = '$KST_YESTERDAY'"
  note "대사가 새로 등록한 불일치(유형별):"
  show "SELECT m.type, COUNT(*) cnt FROM recon_mismatch m JOIN recon_run r ON r.id = m.recon_run_id WHERE r.recon_date = '$KST_YESTERDAY' GROUP BY m.type"
  note "전체 불일치(실시간 등록 포함):"
  show "SELECT type, status, IF(recon_run_id IS NULL, '실시간', '대사') source, COUNT(*) cnt FROM recon_mismatch GROUP BY type, status, source"
  note "수탁 자산 합계 비교(REC-06) 로그:"
  "${DC[@]}" logs --no-log-prefix app 2>/dev/null | grep -E '수탁 자산 잔액이' | sed -E 's/^([^ ]+) .* : /\1 /' | tee -a "$REPORT"
}

teardown() {
  local code=$?
  save_logs
  if [ -s "$CHAOS_WORK/app.log" ]; then
    grep -E ' (WARN|ERROR) ' "$CHAOS_WORK/app.log" | sed -E 's/^[^ ]+ +//' | cut -c1-220 | sort | uniq -c | sort -rn | head -30 > "$OUT/${SCENARIO:-chaos}-warn.txt" || true
  fi
  # 실패하면 원인을 찾을 수 있게 애플리케이션 로그와 요청 응답(run*.out)만 결과 폴더에 남긴다. 키와 자격 증명 파일은 옮기지 않는다.
  if [ "$code" != 0 ]; then
    for f in "$CHAOS_WORK"/app.log "$CHAOS_WORK"/run*.out; do
      if [ -s "$f" ]; then cp "$f" "$OUT/${SCENARIO:-chaos}-fail-$(basename "$f")" || true; fi
    done
    echo "실패했습니다. 애플리케이션 로그와 요청 응답: $OUT/${SCENARIO:-chaos}-fail-*" >&2
  fi
  if [ "${CHAOS_KEEP:-0}" = 1 ]; then
    echo "환경과 작업 폴더를 남겼습니다: $CHAOS_WORK (정리: docker compose -p $PROJECT down -v)" >&2
  else
    "${DC[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
    # 키와 자격 증명은 결과 폴더와 같은 곳이어도 지운다.
    rm -f "$CHAOS_WORK"/app-*.log "$CHAOS_WORK"/env "$CHAOS_WORK"/chain.json "$CHAOS_WORK"/merchant-*.json "$CHAOS_WORK"/admin-*.json "$CHAOS_WORK"/token-*
    [ "$OUT" = "$CHAOS_WORK" ] || rm -rf "$CHAOS_WORK"
  fi
  exit $code
}

# 조건(SQL이 1을 돌려줌)이 참이 될 때까지 1초마다 블록을 하나씩 만든다. 컨펌이 필요한 처리를 진행시킨다.
mine_until() {
  local cond=$1 limit=${2:-180}
  for _ in $(seq "$limit"); do
    [ "$(sql "SELECT IF($cond, 1, 0)")" = 1 ] && return 0
    C mine 1; sleep 1
  done
  note "시간 초과: $cond"; return 1
}

random_address() { cast wallet new --json | json_field "['address']" | tr 'A-F' 'a-f'; }
keys_of() { python3 -c "import json,sys; print(','.join(\"'%s'\" % json.loads(l)['key'] for l in open(sys.argv[1])))" "$1"; }
