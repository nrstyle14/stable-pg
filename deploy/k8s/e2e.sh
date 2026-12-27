#!/usr/bin/env bash
# 로컬 클러스터 종단 검증(WP-24). kind 클러스터를 새로 만들어 전체 구성을 배포하고, WP-15의 종단 흐름(QA 7.2)을 실제 파드로 실행한다.
# 결제 3건 → 입금 → 승인 → 수집 → 부분 환불 → 과다 입금 → 정산 → 지급 → 대사 → 원장과 온체인 잔액 비교. 값이 다르면 실패로 끝난다.
#
# - 체인은 클러스터 안의 anvil이다. 메인넷이나 테스트넷에 붙지 않는다.
# - 키와 비밀번호는 실행할 때마다 저장소 밖 임시 폴더에 새로 만들고 끝나면 지운다. 화면에 쓰지 않는다.
# - kubeconfig도 임시 폴더에 두므로 사용자의 kubectl 설정과 다른 클러스터를 건드리지 않는다.
#
# 필요한 것: Docker, kind, kubectl, Python 3, OpenSSL, JDK 21(입금 키 생성용)
# 환경 변수: K8S_KEEP=1이면 끝난 뒤 클러스터와 임시 폴더를 남긴다.
# 사용법: deploy/k8s/e2e.sh
set -euo pipefail
export PYTHONDONTWRITEBYTECODE=1
umask 077

K8S=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$K8S/../.." && pwd)
CLUSTER=stablepg-e2e
WORK=$(mktemp -d "${TMPDIR:-/tmp}/stablepg-k8s.XXXXXX")
export KUBECONFIG=$WORK/kubeconfig
export CHAOS_WORK=$WORK   # client.py(장애 재현 도구)가 키와 주소를 읽는 폴더
API_PORT=18080 WEB_PORT=18081 RPC_PORT=18545
NODE=http://localhost:8545
CREATED=0

k() { kubectl -n stablepg "$@"; }
C() { python3 "$ROOT/deploy/chaos/client.py" "$@"; }
cast() { k exec deploy/anvil -- cast "$@"; }
sql() { k exec mysql-0 -- sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -N -B -u"$MYSQL_USER" stablepg -e "$1"' sql "$1"; }
field() { python3 -c "import json,sys; d=json.load(sys.stdin); d=d[0] if isinstance(d,list) else d; print(d['$1'] if '$1' else d)"; }
balance() { cast call --rpc-url $NODE "$TOKEN" 'balanceOf(address)(uint256)' "$1" | cut -d' ' -f1; }
step() { printf '\n== %s\n' "$*"; }
check() { # 이름, 실제, 기대
  if [ "$2" = "$3" ]; then printf '  통과  %s: %s\n' "$1" "$2"; else printf '  실패  %s: 실제 %s, 기대 %s\n' "$1" "$2" "$3" >&2; exit 1; fi
}
wait_sql() { # 이름, 조건(SQL), 제한(초)
  for _ in $(seq "${3:-120}"); do [ "$(sql "SELECT IF($2, 1, 0)")" = 1 ] && return 0; sleep 1; done
  echo "  시간 초과: $1" >&2; exit 1
}
pids=() images=()
forward() { # 대상, 로컬 포트, 원격 포트
  # 함수(k)를 거치면 $!가 kubectl이 아니라 하위 셸이라 끝날 때 kubectl이 남는다.
  kubectl -n stablepg port-forward "$1" "$2:$3" >/dev/null 2>&1 & pids+=($!); disown
  for _ in $(seq 60); do (exec 3<>"/dev/tcp/127.0.0.1/$2") 2>/dev/null && return 0; sleep 0.5; done
  echo "포트 연결 실패: $1" >&2; exit 1
}
teardown() {
  local code=$?
  if [ "$code" != 0 ] && [ "$CREATED" = 1 ]; then
    k get pods >&2 || true
    k logs app-0 -c app --tail 40 >&2 || true
    echo "실패했습니다." >&2
  fi
  for p in ${pids[@]+"${pids[@]}"}; do kill "$p" 2>/dev/null || true; done
  if [ "${K8S_KEEP:-0}" = 1 ]; then
    echo "남겼습니다: 클러스터 $CLUSTER, KUBECONFIG=$KUBECONFIG" >&2
    echo "정리: kind delete cluster --name $CLUSTER 뒤에 $WORK 폴더(키가 들어 있음)를 지웁니다." >&2
  else
    [ "$CREATED" = 1 ] && kind delete cluster --name "$CLUSTER" >/dev/null 2>&1 || true
    rm -rf "$WORK"
  fi
  exit "$code"
}
trap teardown EXIT

for p in $API_PORT $WEB_PORT $RPC_PORT; do
  if (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null; then echo "포트 $p를 이미 쓰고 있습니다." >&2; exit 1; fi
done
if kind get clusters 2>/dev/null | grep -qx "$CLUSTER"; then
  echo "클러스터 $CLUSTER가 이미 있습니다. 확인한 뒤 kind delete cluster --name $CLUSTER로 지우고 다시 실행하세요." >&2; exit 1
fi

step "클러스터와 이미지"
CREATED=1
kind create cluster --name "$CLUSTER" --config "$K8S/kind.yaml" --wait 120s >"$WORK/kind.log" 2>&1 || { cat "$WORK/kind.log" >&2; exit 1; }
# 이미 받아 둔 공개 이미지는 노드에 넣어 다시 받지 않는다. 없으면 노드가 직접 받는다.
arch=$(docker version --format '{{.Server.Arch}}')
for image in mysql:8.4 apache/kafka:3.9.1 ghcr.io/foundry-rs/foundry:v1.7.1; do
  if docker image inspect "$image" >/dev/null 2>&1; then
    docker save --platform "linux/$arch" "$image" 2>/dev/null |
      docker exec -i "$CLUSTER-control-plane" ctr --namespace k8s.io images import --platform "linux/$arch" - >/dev/null 2>&1 || true
  fi & images+=($!)
done
"$K8S/load-images.sh" "$CLUSTER" 6 >"$WORK/images.log" 2>&1 || { cat "$WORK/images.log" >&2; exit 1; }
wait "${images[@]}"

step "로컬 체인과 설정"
kubectl apply -f "$K8S/base/namespace.yaml" >/dev/null
k apply -f "$K8S/local/anvil.yaml" >/dev/null
k rollout status deploy/anvil --timeout 300s >/dev/null
vault=$(cast wallet new --json); relayer=$(cast wallet new --json)
VAULT=$(echo "$vault" | field address); RELAYER=$(echo "$relayer" | field address)
BUYER=$(cast wallet new --json | field address); WALLET=$(cast wallet new --json | field address)
FUNDER=$(cast rpc --rpc-url $NODE eth_accounts | field '')
for a in "$VAULT" "$RELAYER"; do cast rpc --rpc-url $NODE anvil_setBalance "$a" 0x56bc75e2d63100000 >/dev/null; done
BIN=$ROOT/server/src/test/resources/chain
TOKEN=$(cast send --rpc-url $NODE --unlocked --from "$FUNDER" --json --create "0x$(cat "$BIN/TestToken.bin")" | field contractAddress)
DELEGATE=$(cast send --rpc-url $NODE --unlocked --from "$FUNDER" --json \
  --create "0x$(cat "$BIN/SweepDelegate.bin")$(cast abi-encode 'f(address,address)' "$VAULT" "$RELAYER" | sed s/^0x//)" | field contractAddress)
{
  echo "CHAIN_ID=$(cast chain-id --rpc-url $NODE)"
  echo "CHAIN_RPC_URL=http://anvil:8545"
  echo "CHAIN_RPC_URL_FALLBACK=http://anvil:8545"
  echo "TOKEN_ADDRESS=$TOKEN"
  echo "TOKEN_DECIMALS=6"
  echo "CONFIRMATIONS=3"
  "$ROOT/deploy/generate-deposit-keys.sh" 2>/dev/null | grep -E '^DEPOSIT_(SEED|XPUB)='
  echo "VAULT_ADDRESS=$VAULT"
  echo "VAULT_PRIVATE_KEY=$(echo "$vault" | field private_key | sed s/^0x//)"
  echo "RELAYER_PRIVATE_KEY=$(echo "$relayer" | field private_key | sed s/^0x//)"
  echo "SWEEP_DELEGATE_ADDRESS=$DELEGATE"
  echo "REFUND_APPROVAL_AMOUNT=1000000000"
  echo "SIGNING_SECRET_KEK=$(openssl rand -base64 32)"
  echo "ADMIN_JWT_SECRET=$(openssl rand -base64 32)"
  echo "DB_PASSWORD=$(openssl rand -hex 24)"
} > "$WORK/env"
"$K8S/configure.sh" "$WORK/env" >/dev/null 2>&1

step "배포"
kubectl apply -k "$K8S/local" >/dev/null
k rollout status statefulset/app --timeout 420s
k rollout status deploy/admin-web --timeout 120s
wait_sql "스캐너 시작" "(SELECT COUNT(*) FROM scan_cursor) >= 1" 60
check "Secret 값이 ConfigMap에 섞이지 않음" "$(k get configmap stablepg-config -o json | python3 -c "import json,sys; print(sum(any(w in n for w in ('KEY','SECRET','SEED','KEK','PASSWORD','RPC','DB_')) for n in json.load(sys.stdin)['data']))")" 0

step "네트워크 정책"
# 다른 네임스페이스에서 실제로 듣고 있는 파드(준비 확인 통과)를 막힘 확인의 대조로 쓴다.
kubectl -n default run probe --image stablepg-admin-web:local --image-pull-policy Never --restart Never \
  --overrides '{"spec":{"containers":[{"name":"probe","image":"stablepg-admin-web:local","imagePullPolicy":"Never","command":["nginx","-g","daemon off;","-c","/tmp/probe.conf"],"volumeMounts":[{"name":"c","mountPath":"/tmp/probe.conf","subPath":"probe.conf"}],"readinessProbe":{"tcpSocket":{"port":8080},"periodSeconds":1}}],"volumes":[{"name":"c","configMap":{"name":"probe"}}]}}' \
  --dry-run=client -o yaml > "$WORK/probe.yaml"
kubectl -n default create configmap probe --from-literal=probe.conf='pid /tmp/n.pid; events {} http { client_body_temp_path /tmp/a; proxy_temp_path /tmp/b; fastcgi_temp_path /tmp/c; uwsgi_temp_path /tmp/d; scgi_temp_path /tmp/e; server { listen 8080; return 200; } }' >/dev/null
kubectl apply -f "$WORK/probe.yaml" >/dev/null
kubectl -n default wait --for=condition=Ready pod/probe --timeout 60s >/dev/null
PROBE=$(kubectl -n default get pod probe -o jsonpath='{.status.podIP}')
reach() { k exec app-0 -c app -- timeout 5 bash -c "exec 3<>/dev/tcp/$1" >/dev/null 2>&1 && echo 연결됨 || echo 막힘; }
check "app → mysql" "$(reach mysql/3306)" 연결됨
check "app → kafka" "$(reach kafka/9092)" 연결됨
check "app → anvil" "$(reach anvil/8545)" 연결됨
check "kafka 파드 안의 관리 명령" "$(k exec kafka-0 -- timeout 20 /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list 2>/dev/null | grep -c '^stablepg.payment$')" 1
check "app → 클러스터 안 다른 파드(내부 주소)" "$(reach "$PROBE/8080")" 막힘
check "app → Kubernetes API(내부 주소)" "$(reach kubernetes.default.svc/443)" 막힘

step "가맹점과 백오피스 계정"
"$K8S/seed-merchant.sh" "$WALLET" "종단 가맹점" 100 2>/dev/null | python3 -c "
import json,re,sys
t=sys.stdin.read(); g=lambda k: re.search(k+r'\s+(\S+)', t).group(1)
json.dump({'merchantId': int(g('merchantId')), 'apiKey': g('apiKey'), 'signingSecret': g('signingSecret')}, open(sys.argv[1], 'w'))" "$WORK/merchant-m1.json"
PW=$(openssl rand -base64 18)
echo "$PW" | "$K8S/seed-admin.sh" e2e-operator OPERATOR >/dev/null 2>&1
printf '{"loginId":"e2e-operator","password":"%s"}' "$PW" > "$WORK/admin-OPERATOR.json"
python3 -c "import json,sys; json.dump(dict(rpc='http://127.0.0.1:$RPC_PORT', funder=sys.argv[1], token=sys.argv[2], vault=sys.argv[3]), open(sys.argv[4],'w'))" "$FUNDER" "$TOKEN" "$VAULT" "$WORK/chain.json"
export CHAOS_API=http://localhost:$API_PORT
forward svc/anvil $RPC_PORT 8545; forward svc/app $API_PORT 8080; forward svc/admin-web $WEB_PORT 8080
C mint "$FUNDER" 1000000

step "1~3. 결제 3건(100, 250, 40), 입금, 승인, 수집"
P=$WORK/pay
for a in 100 250 40; do C pay m1 1 $a "$P"; done
C deposit "$P"
wait_sql "승인 3건" "(SELECT COUNT(*) FROM payment WHERE status = 'APPROVED') = 3"
wait_sql "수집 3건" "(SELECT COUNT(*) FROM sweep WHERE status = 'CONFIRMED') = 3"
check "수탁 지갑 잔액" "$(balance "$VAULT")" 390000000

step "4. 250 결제에서 100 부분 환불"
C refund m1 "$(sed -n 2p "$P" | field key)" 100 "$BUYER" >/dev/null
wait_sql "환불 완료" "(SELECT COUNT(*) FROM refund WHERE status = 'COMPLETED') = 1"
check "구매자 지갑 도착" "$(balance "$BUYER")" 100000000
check "결제 상태" "$(sql "SELECT status FROM payment WHERE amount = 250000000")" PARTIAL_REFUNDED

step "5. 10 결제에 15 입금"
C pay m1 1 10 "$WORK/over"
sed -i.bak 's/"amount": 10000000/"amount": 15000000/' "$WORK/over"
C deposit "$WORK/over"
wait_sql "과다 입금 결제 수집" "(SELECT COUNT(*) FROM sweep WHERE status = 'CONFIRMED') = 4"
wait_sql "과다 입금 불일치" "(SELECT COUNT(*) FROM recon_mismatch) = 1" 30
check "불일치" "$(sql "SELECT CONCAT_WS(' ', type, diff_amount, IFNULL(recon_run_id, '실시간')) FROM recon_mismatch")" "OVERPAYMENT 5000000 실시간"
check "수탁 지갑 잔액" "$(balance "$VAULT")" 305000000

step "6. 정산과 지급"
wait_sql "이벤트 발행" "(SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL) = 0" 30
# 정산과 대사는 지난 날만 기준일로 받는다. 애플리케이션을 0으로 줄이고 업무 테이블의 시각을 하루 앞당긴 뒤 다시 1로 늘린다(deploy/chaos와 같은 방법).
k scale statefulset/app --replicas=0 >/dev/null
k wait --for=delete pod/app-0 --timeout 90s >/dev/null
sql "$(sql "SET SESSION group_concat_max_len = 65536; SELECT CONCAT('UPDATE \`', TABLE_NAME, '\` SET ', GROUP_CONCAT(CONCAT('\`', COLUMN_NAME, '\` = \`', COLUMN_NAME, '\` - INTERVAL 1 DAY') SEPARATOR ', '), ';')
  FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = 'stablepg' AND DATA_TYPE IN ('datetime', 'date', 'timestamp')
  AND TABLE_NAME NOT LIKE 'BATCH\\_%' AND TABLE_NAME <> 'flyway_schema_history' GROUP BY TABLE_NAME")"
k scale statefulset/app --replicas=1 >/dev/null
k rollout status statefulset/app --timeout 300s >/dev/null
DAY=$(sql "SELECT DATE(CONVERT_TZ(MIN(approved_at), '+00:00', '+09:00')) FROM payment")
# 백오피스 요청은 화면(nginx)의 /admin/v1을 거쳐 보낸다.
admin() { CHAOS_API=http://localhost:$WEB_PORT C admin OPERATOR "$@"; }
admin POST /admin/v1/batch/jobs/settlementJob/run "{\"base\":\"$DAY\"}" >/dev/null
wait_sql "지급 완료" "(SELECT COUNT(*) FROM settlement WHERE status = 'PAID') = 1"
check "정산(승인·환불·수수료·지급)" "$(sql "SELECT CONCAT_WS(' ', approved_amount, refunded_amount, fee_amount, payout_amount) FROM settlement")" "400000000 100000000 3000000 297000000"
check "정산 지갑 도착" "$(balance "$WALLET")" 297000000

step "7. 대사"
# 합계 비교(REC-06)는 최근 블록(컨펌 수 + 60)을 빼고 비교한다. 지급까지 비교 범위에 들어가도록 블록을 더 만들고 스캐너가 읽을 때까지 기다린다.
C mine 80
wait_sql "스캐너가 새 블록을 읽음" "(SELECT MAX(last_block_number) FROM scan_cursor) >= $(cast block-number --rpc-url $NODE)"
admin POST /admin/v1/batch/jobs/reconciliationJob/run "{\"base\":\"$DAY\"}" >/dev/null
# 입금 4 + 승인 4 + 환불 출금 1 + 잔액 4 + 정산 누락 4. 지급 출금은 시각을 앞당긴 뒤에 나갔으므로 이 기준일의 대상이 아니다.
check "대사 결과(대상, 일치, 불일치, 금액)" "$(sql "SELECT CONCAT_WS(' ', target_count, matched_count, mismatch_count, mismatch_amount) FROM recon_run WHERE finished_at IS NOT NULL")" "17 16 1 5000000"
check "합계 비교(REC-06)" "$(k logs app-0 -c app | grep '수탁 자산 잔액이' | sed -E 's/.*수탁 자산 잔액이 ([^:]*): block=[0-9]+ /\1 /')" "원장과 일치합니다 deposit=0 underpaid=0 vault=8000000"
check "불일치는 과다 입금 1건뿐" "$(sql "SELECT GROUP_CONCAT(type) FROM recon_mismatch")" OVERPAYMENT

step "8. 원장과 온체인 잔액"
check "전체 차변 − 대변" "$(sql "SELECT SUM(IF(side = 'DR', amount, -amount)) FROM ledger_entry")" 0
check "차대가 다른 분개 묶음" "$(sql "SELECT COUNT(*) FROM (SELECT txn_id FROM ledger_entry GROUP BY txn_id HAVING SUM(IF(side = 'DR', amount, -amount)) <> 0) t")" 0
check "수탁 지갑 온체인 잔액" "$(balance "$VAULT")" 8000000
check "CUSTODY_VAULT 원장 잔액" "$(sql "SELECT SUM(IF(side = 'DR', amount, -amount)) FROM ledger_entry WHERE account_code = 'CUSTODY_VAULT'")" 8000000
check "CUSTODY_DEPOSIT 원장 잔액" "$(sql "SELECT SUM(IF(side = 'DR', amount, -amount)) FROM ledger_entry WHERE account_code = 'CUSTODY_DEPOSIT'")" 0
check "입금 주소 4개의 온체인 잔액" "$(cat "$P" "$WORK/over" | while read -r l; do balance "$(echo "$l" | field address)" </dev/null; done | sort -u)" 0

printf '\n종단 흐름을 모두 통과했습니다.\n'
