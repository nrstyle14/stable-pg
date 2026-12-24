#!/usr/bin/env bash
# 장애 3. 정산 배치 중간 강제 종료(설계 10.2, NFR-12, TC-NFR-09)
# 가맹점 3곳의 결제와 환불을 실제 체인으로 만든 뒤, 어제를 기준일로 정산 Job을 돌리다 프로세스를 SIGKILL로 죽인다.
# 멈춘 실행을 정리(abandon)하고 재시작(restart)한 결과를, 정산 직전에 떠 둔 DB를 되살려 중단 없이 돌린 결과와 비교한다.
# 정산 기준일은 오늘보다 이전이어야 하므로, 정산 전에 업무 테이블의 날짜·시각을 하루 앞당겨 어제 거래로 만든다(lib.sh).
SCENARIO=03-settlement-kill
source "$(dirname "$0")/lib.sh"
REPORT=$OUT/$SCENARIO.txt; : > "$REPORT"
P=$CHAOS_WORK/pay
setup 15 3

section "거래 만들기(가맹점 3곳, 결제 30건씩, 환불 2건씩)"
for m in m1 m2 m3; do C pay $m 30 25 "$P-$m"; C deposit "$P-$m"; done
C mine 3; wait_caught_up
mine_until "(SELECT COUNT(*) FROM sweep WHERE status = 'CONFIRMED') = 90" 300
for m in m1 m2 m3; do
  for k in $(head -2 "$P-$m" | python3 -c "import json,sys; print(' '.join(json.loads(l)['key'] for l in sys.stdin))"); do
    C refund $m "$k" 5 "$(random_address)" >/dev/null
  done
done
mine_until "(SELECT COUNT(*) FROM refund WHERE status = 'COMPLETED') = 6" 300
wait_caught_up
show "SELECT merchant_id, COUNT(*) approved FROM payment WHERE status IN ('APPROVED') GROUP BY merchant_id"
show "SELECT merchant_id, status, COUNT(*) refunds FROM refund GROUP BY merchant_id, status"

summary() {
  sql "SELECT s.merchant_id, s.approved_amount, s.refunded_amount, s.fee_amount, s.carry_in_amount, s.payout_amount, s.status,
         (SELECT COUNT(*) FROM settlement_item i WHERE i.settlement_id = s.id) items,
         (SELECT COUNT(*) FROM ledger_txn l WHERE l.txn_type = 'SETTLEMENT_CONFIRMED' AND l.ref_type = 'SETTLEMENT' AND l.ref_id = s.id) journals,
         (SELECT COUNT(*) FROM withdrawal w WHERE w.source_type = 'SETTLEMENT' AND w.source_id = s.id) withdrawals,
         (SELECT COALESCE(SUM(w.amount), 0) FROM withdrawal w WHERE w.source_type = 'SETTLEMENT' AND w.source_id = s.id) withdrawal_amount
       FROM settlement s WHERE s.settle_date = '$KST_YESTERDAY' ORDER BY s.merchant_id"
}
latest_execution() { sql "SELECT MAX(JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID WHERE i.JOB_NAME = 'settlementJob'"; }

section "정산 직전 DB 덤프(비교용)"
shift_to_yesterday
restart_app true false   # 비교하는 동안 지급 출금이 정산 상태를 바꾸지 않게 출금 워커를 끈다
"${DC[@]}" stop app >/dev/null 2>&1
"${DC[@]}" exec -T mysql mysqldump -ustablepg -pstablepg-local --single-transaction --no-tablespaces stablepg > "$CHAOS_WORK/before.sql" 2>/dev/null
note "덤프 $(wc -c < "$CHAOS_WORK/before.sql" | tr -d ' ')바이트"
start_app

section "정산 실행 중 강제 종료"
add_latency mysql 150 downstream   # 배치를 늦춰 도중에 죽일 틈을 만든다
C admin OPERATOR POST /admin/v1/batch/jobs/settlementJob/run "{\"base\":\"$KST_YESTERDAY\"}" > "$CHAOS_WORK/run1.out" 2>&1 &
RUN_PID=$!
ready=0
for _ in $(seq 600); do
  e=$(latest_execution)
  if [ "$e" != NULL ] && [ -n "$e" ] && [ "$(sql "SELECT COUNT(*) FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = $e AND STATUS = 'COMPLETED' AND STEP_NAME LIKE 'collectPaymentWorker:%'")" -ge 1 ]; then ready=1; break; fi
  # 요청이 먼저 끝났으면 더 기다려도 실행이 나아가지 않는다.
  kill -0 "$RUN_PID" 2>/dev/null || break
  sleep 0.3
done
if [ "$ready" = 0 ]; then
  # 애플리케이션을 죽이기 전에 기록한다. 죽인 뒤에는 응답이 끊긴 연결로 바뀌어 원인을 알 수 없다.
  note "정산 실행이 죽일 지점까지 가지 않았습니다. 재현 실패"
  if kill -0 "$RUN_PID" 2>/dev/null; then
    note "실행 요청: 응답을 기다리는 중. 스레드 덤프를 애플리케이션 로그에 남깁니다"
    dump_threads
    kill "$RUN_PID" 2>/dev/null || true
  else
    note "실행 요청: 끝남. 응답: $(tail -c 2000 "$CHAOS_WORK/run1.out")"
  fi
  note "settlementJob 실행 기록:"
  show "SELECT i.JOB_INSTANCE_ID, e.JOB_EXECUTION_ID, e.STATUS, e.CREATE_TIME, e.START_TIME, e.END_TIME FROM BATCH_JOB_INSTANCE i LEFT JOIN BATCH_JOB_EXECUTION e ON e.JOB_INSTANCE_ID = i.JOB_INSTANCE_ID WHERE i.JOB_NAME = 'settlementJob'"
  exit 1
fi
EXEC=$(latest_execution)
state=$(sql "SELECT STATUS FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = $EXEC")
kill_app
note "실행 $EXEC 도중 SIGKILL(죽이기 직전 실행 상태: $state). 죽은 시점의 스텝:"
[ "$state" = STARTED ] || { note "실행 중에 죽이지 못했습니다. 재현 실패"; exit 1; }
show "SELECT STEP_NAME, STATUS, COMMIT_COUNT, READ_COUNT, WRITE_COUNT FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = $EXEC ORDER BY STEP_EXECUTION_ID"
show "SELECT COUNT(*) settlements, (SELECT COUNT(*) FROM settlement_item) items FROM settlement WHERE settle_date = '$KST_YESTERDAY'"
wait || true
remove_latency mysql downstream
start_app

section "정리 후 재시작"
note "정리 없이 다시 실행: $(C admin OPERATOR POST /admin/v1/batch/jobs/settlementJob/run "{\"base\":\"$KST_YESTERDAY\"}" || true)"
note "멈춘 실행 정리(abandon): $(C admin APPROVER POST /admin/v1/batch/executions/$EXEC/abandon)" || { note "정리 실패"; exit 1; }
note "재시작(restart): $(C admin OPERATOR POST /admin/v1/batch/executions/$EXEC/restart)"
show "SELECT e.JOB_EXECUTION_ID, e.STATUS, COUNT(s.STEP_EXECUTION_ID) steps FROM BATCH_JOB_EXECUTION e JOIN BATCH_STEP_EXECUTION s ON s.JOB_EXECUTION_ID = e.JOB_EXECUTION_ID WHERE e.JOB_EXECUTION_ID >= $EXEC GROUP BY e.JOB_EXECUTION_ID, e.STATUS"
summary > "$CHAOS_WORK/crashed.tsv"

# 대사는 강제 종료 후 재시작한 쪽의 상태로 돌린다. 아래 비교 기준 실행은 DB를 덮어쓰므로 그 앞에서 한다.
run_recon

section "비교 기준: 덤프를 되살려 중단 없이 실행"
"${DC[@]}" stop app >/dev/null 2>&1
sql "DROP DATABASE stablepg; CREATE DATABASE stablepg"
"${DC[@]}" exec -T mysql mysql -ustablepg -pstablepg-local stablepg < "$CHAOS_WORK/before.sql" 2>/dev/null
start_app
note "중단 없는 실행: $(C admin OPERATOR POST /admin/v1/batch/jobs/settlementJob/run "{\"base\":\"$KST_YESTERDAY\"}")"
summary > "$CHAOS_WORK/control.tsv"

section "비교(merchant, 승인, 환불, 수수료, 이월, 지급액, 상태, 명세, 확정 분개, 출금 건수, 출금 합계)"
note "강제 종료 후 재시작:"; tee -a "$REPORT" < "$CHAOS_WORK/crashed.tsv"
note "중단 없는 실행:"; tee -a "$REPORT" < "$CHAOS_WORK/control.tsv"
if diff "$CHAOS_WORK/crashed.tsv" "$CHAOS_WORK/control.tsv" >/dev/null; then note "결과 같음"; else note "결과 다름"; diff "$CHAOS_WORK/crashed.tsv" "$CHAOS_WORK/control.tsv" | tee -a "$REPORT"; fi
rm -f "$CHAOS_WORK/before.sql"
