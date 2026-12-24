#!/usr/bin/env bash
# 장애 2. 컨슈머 중단 중 이벤트 적체(설계 10.2, NFR-11, TC-NFR-08)
# 컨슈머만 끄고(스캐너와 outbox 릴레이는 동작) 입금 50건을 확정시킨 뒤 컨슈머를 다시 켠다.
# 적체분을 처리하는 도중 프로세스를 한 번 더 강제 종료(SIGKILL)해, 오프셋을 커밋하지 못한 이벤트가 다시 오게 만든다.
SCENARIO=02-consumer-outage
source "$(dirname "$0")/lib.sh"
REPORT=$OUT/$SCENARIO.txt; : > "$REPORT"
P=$CHAOS_WORK/pay
setup 15 1

section "정상 구간"
C pay m1 3 25 "$P-normal"; C deposit "$P-normal"; C mine 3
wait_caught_up; note "normal: $(C get "$P-normal")"

section "컨슈머 중단(스캐너·릴레이는 동작)"
restart_app false
note "컨슈머를 끄고 재기동"
C pay m1 50 25 "$P-backlog"; C deposit "$P-backlog"; C mine 3
for _ in $(seq 120); do
  [ "$(sql "SELECT COUNT(*) FROM chain_transfer WHERE direction = 'DEPOSIT' AND status = 'CONFIRMED'")" -ge 53 ] && [ "$(outbox_unpublished)" = 0 ] && break
  sleep 1
done
sleep 15
note "확정된 입금 전송(전체): $(sql "SELECT COUNT(*) FROM chain_transfer WHERE direction = 'DEPOSIT' AND status = 'CONFIRMED'")건"
note "발행 대기 outbox: $(outbox_unpublished)건, 컨슈머 적체(전체 그룹 합): $(consumer_lag)"
note "지표 consumer_lag: $(prom 'sum by(group)(stablepg_consumer_lag_records)')"
backlog=$(C get "$P-backlog"); note "backlog 결제 상태: $backlog"
lag=$(consumer_lag)
if [ "$lag" = 0 ] || ! echo "$backlog" | grep -q '"REQUESTED": 50'; then note "컨슈머가 멈추지 않았습니다(적체 $lag). 재현 실패"; exit 1; fi

section "컨슈머 재기동, 처리 도중 강제 종료"
save_logs
export CHAOS_CONSUMERS=true
"${DC[@]}" up -d --no-build --force-recreate app >/dev/null 2>&1
add_latency mysql 100 downstream   # 처리를 늦춰 도중에 죽일 틈을 만든다
approved=0
for _ in $(seq 600); do
  approved=$(sql "SELECT COUNT(*) FROM payment WHERE status = 'APPROVED' AND payment_key IN ($(keys_of "$P-backlog"))")
  [ "$approved" -ge 10 ] && break
  sleep 0.5
done
kill_app
note "승인 ${approved}건 처리된 시점에 SIGKILL"
[ "$approved" -lt 50 ] || note "주의: 모두 처리된 뒤에 죽였습니다. 중복 수신이 생기지 않았을 수 있습니다"
remove_latency mysql downstream
start_app
wait_caught_up 300
note "재기동 뒤 따라잡음. 컨슈머 적체: $(consumer_lag)"

section "결과"
ids=$(sql "SELECT GROUP_CONCAT(id) FROM payment WHERE payment_key IN ($(keys_of "$P-backlog"))")
note "backlog 결제 상태: $(C get "$P-backlog")"
show "SELECT COUNT(*) approved_journals, COUNT(DISTINCT ref_id) payments FROM ledger_txn WHERE txn_type = 'PAYMENT_APPROVED' AND ref_type = 'PAYMENT' AND ref_id IN ($ids)"
show "SELECT COUNT(*) approved_events, COUNT(DISTINCT aggregate_key) payments FROM outbox_event WHERE event_type = 'payment.approved' AND aggregate_key IN ($(keys_of "$P-backlog"))"
show "SELECT COUNT(*) sweeps, COUNT(DISTINCT payment_id) payments FROM sweep WHERE payment_id IN ($ids)"
show "SELECT consumer_group, COUNT(*) processed FROM processed_event GROUP BY consumer_group"
save_logs
note "중복 수신을 건너뛴 로그(그룹별):"
grep -o '이미 처리한 이벤트를 건너뜁니다: group=[a-z-]*' "$CHAOS_WORK/app.log" | sort | uniq -c | tee -a "$REPORT" || note "없음"

run_recon
