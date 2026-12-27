#!/usr/bin/env sh
# 클러스터에 개발용 가맹점을 만든다. API 키와 서명 비밀키는 새로 만들어 화면에 한 번만 출력한다.
#
# 사용법: deploy/k8s/seed-merchant.sh <정산 지갑 주소> [가맹점 이름] [수수료율 bps] [웹훅 URL]
set -eu

if [ $# -lt 1 ]; then
  echo "사용법: $0 <정산 지갑 주소> [가맹점 이름] [수수료율 bps] [웹훅 URL]" >&2
  exit 1
fi

. "$(dirname "$0")/seed.sh"
run_seed \
  "--stablepg.seed.merchant-name=${2:-로컬 가맹점}" \
  "--stablepg.seed.settlement-address=$1" \
  "--stablepg.seed.fee-rate-bps=${3:-100}" \
  "--stablepg.seed.webhook-url=${4:-}" </dev/null
