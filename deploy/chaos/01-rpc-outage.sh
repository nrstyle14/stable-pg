#!/usr/bin/env bash
# 장애 1. RPC 중단(설계 10.2, NFR-10, TC-NFR-07)
# 결제 생성·조회와 입금이 계속되는 중에 애플리케이션과 노드 사이의 연결(주·보조 엔드포인트 모두)을 끊었다가 되살린다.
# 결제 만료를 3분으로 줄여 차단 중에 만료가 지나는 결제를 만든다. 차단 시간은 CHAOS_OUTAGE_SECONDS(기본 300초).
# 결제 묶음
#   normal  차단 전에 만들고 입금. 차단 전에 승인돼야 한다
#   outage  차단 중에 만들고 바로 입금. 만료 전에 입금했지만 스캐너가 읽지 못한다. 블록 시각이 만료 전이므로 복구 후 승인돼야 한다
#   late    차단 직후 만들고 입금하지 않다가, 만료가 지난 뒤 입금한다(진짜 지연 입금). 지연 입금으로 등록되고 결제는 만료돼야 한다
# 만료 Job은 스캐너가 읽은 블록의 시각까지만 만료하므로(설계 9.3) 차단 중에는 어느 결제도 만료되지 않아야 한다.
SCENARIO=01-rpc-outage
source "$(dirname "$0")/lib.sh"
REPORT=$OUT/$SCENARIO.txt; : > "$REPORT"
OUTAGE=${CHAOS_OUTAGE_SECONDS:-300}
P=$CHAOS_WORK/pay
setup 3 1

section "정상 구간"
C pay m1 5 25 "$P-normal"; C deposit "$P-normal"; C mine 3
wait_caught_up
note "normal: $(C get "$P-normal")"

section "차단: 주·보조 RPC 연결 끊기 ${OUTAGE}초"
proxy_enabled rpc false; proxy_enabled rpc-fallback false
start=$(date +%s); note "차단 시작"
C pay m1 4 25 "$P-late"
done_late=0; api_ok=0; api_err=0; round=0
while [ $(( $(date +%s) - start )) -lt "$OUTAGE" ]; do
  round=$((round + 1))
  before=$(wc -l < "$P-outage" 2>/dev/null || echo 0)
  if C pay m1 2 25 "$P-outage"; then api_ok=$((api_ok + 2)); else api_err=$((api_err + 1)); fi
  C deposit "$P-outage" "$before"
  C mine 1
  if [ $done_late = 0 ] && [ $(( $(date +%s) - start )) -ge 200 ]; then C deposit "$P-late"; done_late=1; note "late 묶음 입금(만료 3분이 지난 뒤)"; fi
  got=$(C get "$P-outage"); errs=$(echo "$got" | json_field "['errors']")
  api_ok=$((api_ok + $(echo "$got" | json_field "['payments']") - errs)); api_err=$((api_err + errs))
  [ $((round % 3)) = 1 ] && note "차단 $(( $(date +%s) - start ))초: 노드 블록 $(head_block), 스캔 커서 $(cursor_block), 지표 chain_scan_lag=$(prom stablepg_chain_scan_lag_blocks) chain_scan_age=$(prom stablepg_chain_scan_age_seconds)"
  sleep 15
done
[ $done_late = 1 ] || { C deposit "$P-late"; note "late 묶음 입금"; }
note "차단 중 결제 API 호출: 성공 $api_ok, 실패 $api_err"
note "차단 중 결제 상태: outage $(C get "$P-outage"), late $(C get "$P-late")"
note "차단 끝 직전: 노드 블록 $(head_block), 스캔 커서 $(cursor_block)"

section "복구"
proxy_enabled rpc true; proxy_enabled rpc-fallback true
C mine 3
rs=$(date +%s); wait_caught_up 600; note "따라잡기 $(( $(date +%s) - rs ))초: 노드 블록 $(head_block), 스캔 커서 $(cursor_block)"
for g in normal outage late; do note "$g: $(C get "$P-$g")"; done

section "수집 누락 확인"
sent=$(cat "$P"-*.tx | python3 -c "import json,sys; print('\n'.join(json.loads(l)['tx'] for l in sys.stdin))" | sort -u)
recorded=$(sql "SELECT DISTINCT tx_hash FROM chain_transfer WHERE direction = 'DEPOSIT'" | sort -u)
note "보낸 입금 $(echo "$sent" | wc -l | tr -d ' ')건, 기록된 입금 전송 $(echo "$recorded" | wc -l | tr -d ' ')건, 빠진 것 $(comm -23 <(echo "$sent") <(echo "$recorded") | wc -l | tr -d ' ')건"
show "SELECT direction, status, COUNT(*) cnt FROM chain_transfer GROUP BY direction, status"
show "SELECT status, COUNT(*) cnt FROM payment GROUP BY status"

section "지연 입금 분류(입금 블록 시각과 결제 만료 시각 비교)"
sql "SELECT m.id, p.payment_key, t.block_number, UNIX_TIMESTAMP(p.expires_at), UNIX_TIMESTAMP(t.created_at) FROM recon_mismatch m
     JOIN chain_transfer t ON t.id = m.chain_transfer_id JOIN payment p ON p.id = m.payment_id WHERE m.type = 'LATE_DEPOSIT' ORDER BY m.id" > "$CHAOS_WORK/late.tsv"
python3 - "$CHAOS_WORK/late.tsv" "$P" <<'E' | tee -a "$REPORT"
import json, subprocess, sys, os
rows = [l.split('\t') for l in open(sys.argv[1]).read().split('\n') if l.strip()]
group = {}
for g in ('normal', 'outage', 'late'):
    path = f"{sys.argv[2]}-{g}"
    if os.path.exists(path):
        for l in open(path):
            group[json.loads(l)['key']] = g
before = after = 0
for mid, key, block, expires, detected in rows:
    out = subprocess.run([sys.executable, os.environ['CHAOS_CLIENT'], 'block-time', block], capture_output=True, text=True).stdout.split()
    bt = int(out[1])
    kind = '만료 전 입금' if bt < float(expires) else '만료 후 입금'
    before += kind == '만료 전 입금'; after += kind == '만료 후 입금'
    print(f"mismatch {mid} 묶음={group.get(key, '?')} 입금 블록 시각-만료={bt - float(expires):+.0f}초 감지-만료={float(detected) - float(expires):+.0f}초 → {kind}")
print(f"지연 입금 불일치 {len(rows)}건: 만료 후 입금 {after}건, 만료 전에 입금했으나 차단으로 늦게 처리된 것 {before}건")
E

run_recon
