#!/usr/bin/env sh
# 로컬 개발용 가맹점을 만든다. 저장소 루트의 .env로 compose를 실행해 애플리케이션의 발급 기능을 그대로 쓴다.
# API 키와 서명 비밀키는 실행할 때마다 새로 만들어 화면에 한 번만 출력한다. 이 스크립트에는 키를 넣지 않는다.
#
# 다른 설정 파일을 쓰려면 ENV_FILE 환경 변수로 경로를 준다. 기본값은 저장소 루트의 .env다.
#
# 사용법: deploy/seed-merchant.sh <정산 지갑 주소> [가맹점 이름] [수수료율 bps] [웹훅 URL]
# 예:     deploy/seed-merchant.sh 0x<테스트넷 지갑 주소> "로컬 가맹점" 100 http://host.docker.internal:9000/webhook
set -eu

if [ $# -lt 1 ]; then
  echo "사용법: $0 <정산 지갑 주소> [가맹점 이름] [수수료율 bps] [웹훅 URL]" >&2
  exit 1
fi

SETTLEMENT_ADDRESS="$1"
MERCHANT_NAME="${2:-로컬 가맹점}"
FEE_RATE_BPS="${3:-100}"
WEBHOOK_URL="${4:-}"
ENV_FILE="${ENV_FILE:-.env}"

cd "$(dirname "$0")/.."

docker compose -f deploy/docker-compose.yml --env-file "$ENV_FILE" run --rm --no-TTY app \
  --spring.main.web-application-type=none \
  --logging.level.root=WARN \
  "--stablepg.seed.merchant-name=${MERCHANT_NAME}" \
  "--stablepg.seed.settlement-address=${SETTLEMENT_ADDRESS}" \
  "--stablepg.seed.fee-rate-bps=${FEE_RATE_BPS}" \
  "--stablepg.seed.webhook-url=${WEBHOOK_URL}"
