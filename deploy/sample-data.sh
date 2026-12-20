#!/usr/bin/env sh
# 성능 측정용 합성 거래를 만든다(sampleDataJob). 측정 전용 DB에서만 쓴다. 실제 결제가 있는 DB면 거부한다.
# 합성 가맹점의 정산 지갑은 무작위 주소다. 이 DB로 정산 Job을 돌리면 지급 출금이 만들어지므로, 실제 테스트넷 RPC에 연결하지 않는다.
#
# 다른 설정 파일을 쓰려면 ENV_FILE 환경 변수로 경로를 준다. 기본값은 저장소 루트의 .env다.
#
# 사용법: deploy/sample-data.sh <결제 건수> <가맹점 수> <시작일> <종료일>
# 예:     deploy/sample-data.sh 1000000 100 2026-01-01 2026-01-10
set -eu

if [ $# -ne 4 ]; then
  echo "사용법: $0 <결제 건수> <가맹점 수> <시작일 yyyy-MM-dd> <종료일 yyyy-MM-dd>" >&2
  exit 1
fi

ENV_FILE="${ENV_FILE:-.env}"
COUNT="$1"; MERCHANTS="$2"; FROM="$3"; TO="$4"
cd "$(dirname "$0")/.."

# 생성하는 동안 이 컨테이너가 스캐너, 워커, 컨슈머, 배치 스케줄을 돌리지 않게 끈다.
docker compose -f deploy/docker-compose.yml --env-file "$ENV_FILE" run --rm --no-TTY app \
  --spring.main.web-application-type=none \
  --logging.level.root=WARN \
  --stablepg.outbox.relay-enabled=false \
  --stablepg.scanner.enabled=false \
  --stablepg.sweep-worker.enabled=false \
  --stablepg.withdrawal-worker.enabled=false \
  --stablepg.webhook-worker.enabled=false \
  --stablepg.batch.scheduler-enabled=false \
  --stablepg.consumers.auto-startup=false \
  "--stablepg.sample.count=${COUNT}" \
  "--stablepg.sample.merchant-count=${MERCHANTS}" \
  "--stablepg.sample.from-date=${FROM}" \
  "--stablepg.sample.to-date=${TO}"
