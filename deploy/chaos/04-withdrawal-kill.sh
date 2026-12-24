#!/usr/bin/env bash
# 장애 4. 출금 전송 직후 프로세스 종료(설계 10.2, 8.5)
# 환불 출금을 서명해 SIGNED로 저장한 뒤 전송 응답을 받기 전에 프로세스를 SIGKILL로 죽인다. 두 경우를 재현한다.
#   A. 전송이 노드에 닿았다: 노드→애플리케이션 응답만 6초 늦춘다. 트랜잭션은 블록에 들어가고 응답은 받지 못한다
#   B. 전송이 노드에 닿지 못했다: 애플리케이션→노드 요청을 6초 늦추고, 죽인 직후 연결을 끊어 요청을 버린다
# 기대: 재기동 후 저장된 서명 트랜잭션을 그대로 다시 보내고, 온체인 출금 1건, 완료 분개 1건.
SCENARIO=04-withdrawal-kill
source "$(dirname "$0")/lib.sh"
REPORT=$OUT/$SCENARIO.txt; : > "$REPORT"
P=$CHAOS_WORK/pay
setup 15 1

section "준비: 결제 2건 승인, 수집 완료"
C pay m1 2 100 "$P"; C deposit "$P"; C mine 3; wait_caught_up
mine_until "(SELECT COUNT(*) FROM sweep WHERE status = 'CONFIRMED') = 2" 300

withdrawal_of() { sql "SELECT w.id, w.status, w.nonce, w.tx_hash, w.attempt FROM withdrawal w JOIN refund r ON r.id = w.source_id AND w.source_type = 'REFUND' WHERE r.to_address = '$1'"; }
wait_signed() {
  for _ in $(seq 600); do
    [ "$(withdrawal_of "$1" | cut -f2)" = SIGNED ] && return 0
    sleep 0.2
  done
  note "SIGNED를 보지 못했습니다: $(withdrawal_of "$1")"; return 1
}
check() {
  local to=$1 hash
  mine_until "(SELECT COUNT(*) FROM withdrawal w JOIN refund r ON r.id = w.source_id AND w.source_type = 'REFUND' WHERE r.to_address = '$to' AND w.status = 'CONFIRMED') = 1" 180
  hash=$(withdrawal_of "$to" | cut -f4)
  note "출금(id, 상태, nonce, 해시, 전송 표시 횟수 attempt): $(withdrawal_of "$to" | tr '\t' ' ')"
  note "온체인 수탁 지갑→받는 주소 토큰 전송: $(C token-transfers "$to")"
  show "SELECT r.status refund_status, (SELECT COUNT(*) FROM ledger_txn l WHERE l.txn_type = 'REFUND_COMPLETED' AND l.ref_type = 'REFUND' AND l.ref_id = r.id) completed_journals FROM refund r WHERE r.to_address = '$to'"
  save_logs
  note "이 출금의 워커 로그:"
  grep -E "txHash=$hash|withdrawalId=$(withdrawal_of "$to" | cut -f1)[^0-9]" "$CHAOS_WORK/app.log" | sed -E 's/^([^ ]+) +[A-Z]+ +\[[^]]*\] \[[^]]*\] [0-9]+ --- \[[^]]*\] \[[^]]*\] [^:]+: /\1 /' | cut -c1-200 | sort -u | tee -a "$REPORT"
}

section "A. 전송이 노드에 닿은 뒤 응답 전에 종료"
TO_A=$(random_address)
add_latency rpc 6000 downstream; add_latency rpc-fallback 6000 downstream
key=$(sed -n 1p "$P" | python3 -c "import json,sys; print(json.load(sys.stdin)['key'])")
C refund m1 "$key" 10 "$TO_A" >/dev/null
wait_signed "$TO_A"; sleep 1.5
kill_app
note "SIGNED 저장 확인 후 SIGKILL: $(withdrawal_of "$TO_A" | tr '\t' ' ')"
note "죽은 시점의 온체인 전송: $(C token-transfers "$TO_A")"
remove_latency rpc downstream; remove_latency rpc-fallback downstream
start_app
check "$TO_A"

section "B. 전송이 노드에 닿기 전에 종료"
TO_B=$(random_address)
C automine off
add_latency rpc 6000 upstream; add_latency rpc-fallback 6000 upstream
key=$(sed -n 2p "$P" | python3 -c "import json,sys; print(json.load(sys.stdin)['key'])")
C refund m1 "$key" 10 "$TO_B" >/dev/null
wait_signed "$TO_B"
kill_app
proxy_enabled rpc false; proxy_enabled rpc-fallback false   # 늦춰 둔 전송 요청을 버린다
hash=$(withdrawal_of "$TO_B" | cut -f4)
note "SIGNED 저장 확인 후 SIGKILL: $(withdrawal_of "$TO_B" | tr '\t' ' ')"
note "죽은 시점에 노드가 아는가: $(cast tx --rpc-url $NODE "$hash" >/dev/null 2>&1 && echo 안다 || echo 모른다)"
C drop-all; C automine on
remove_latency rpc upstream; remove_latency rpc-fallback upstream
proxy_enabled rpc true; proxy_enabled rpc-fallback true
start_app
check "$TO_B"

run_recon
