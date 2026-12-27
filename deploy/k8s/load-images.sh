#!/usr/bin/env bash
# 이미지를 만들어 kind 클러스터에 넣는다. 화면 이미지에는 TOKEN_DECIMALS가 빌드 시점에 들어가므로 서버 설정과 같은 값을 준다.
#
# 사용법: deploy/k8s/load-images.sh <kind 클러스터 이름> <TOKEN_DECIMALS>
set -euo pipefail
[ $# -eq 2 ] || { echo "사용법: $0 <kind 클러스터 이름> <TOKEN_DECIMALS>" >&2; exit 1; }
cd "$(dirname "$0")/../.."

docker build -q -t stablepg-app:local server & app=$!
docker build -q -t stablepg-admin-web:local --build-arg "TOKEN_DECIMALS=$2" admin-web & web=$!
wait $app; wait $web
kind load docker-image --name "$1" stablepg-app:local stablepg-admin-web:local
