#!/usr/bin/env sh
# .env의 값으로 ConfigMap(stablepg-config)과 Secret(stablepg-secret)을 만들거나 갱신한다. 현재 kubectl 컨텍스트에 적용한다.
# 비밀값은 표준 입력으로만 kubectl에 넘긴다. 명령행 인자, 파일, 화면에는 남기지 않는다.
# 비어 있는 설정은 넣지 않는다. 기본값이 있으면 애플리케이션이 기본값을 쓰고, 없으면 빠진 이름을 알리고 기동하지 않는다.
#
# 사용법: deploy/k8s/configure.sh [설정 파일]   (기본값은 저장소 루트의 .env)
# 이미 떠 있는 애플리케이션에는 다시 띄워야 적용된다: kubectl -n stablepg rollout restart statefulset/app
set -eu

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
ENV_FILE="${1:-$ROOT/.env}"
[ -r "$ENV_FILE" ] || { echo "설정 파일을 읽을 수 없습니다: $ENV_FILE" >&2; exit 1; }

# 개발지시서 3장에서 비밀이 '예'인 설정. 나머지 이름은 .env.example에서 읽어 ConfigMap에 넣는다.
SECRETS="CHAIN_RPC_URL CHAIN_RPC_URL_FALLBACK DEPOSIT_SEED VAULT_PRIVATE_KEY RELAYER_PRIVATE_KEY SIGNING_SECRET_KEK ADMIN_JWT_SECRET DB_URL DB_USER DB_PASSWORD"
DEFAULTS="DB_URL=jdbc:mysql://mysql:3306/stablepg
DB_USER=stablepg
KAFKA_BOOTSTRAP_SERVERS=kafka:9092"

# $1: secret 또는 config. 이름=값 줄을 출력한다. 값을 감싼 따옴표는 compose처럼 벗긴다.
pick() {
  { echo "$DEFAULTS"; cat "$ENV_FILE"; } | awk -v want="$1" -v secrets="$SECRETS" -v example="$ROOT/.env.example" '
    BEGIN {
      n = split(secrets, s, " "); for (i = 1; i <= n; i++) kind[s[i]] = "secret"
      while ((getline line < example) > 0) { sub(/=.*/, "", line); if (line != "" && !(line in kind)) kind[line] = "config" }
    }
    /^[A-Z_]+=/ {
      sub(/\r$/, ""); name = $0; sub(/=.*/, "", name); value = substr($0, length(name) + 2)
      if (value ~ /^".*"$/ || value ~ /^\047.*\047$/) value = substr(value, 2, length(value) - 2)
      if (kind[name] == want && value != "") values[name] = value
    }
    END { for (name in values) print name "=" values[name] }'
}

pick secret | grep -q '^DB_PASSWORD=' || {
  echo "DB_PASSWORD가 비어 있습니다. 클러스터에는 기본 비밀번호가 없으므로 값을 정해야 합니다(예: openssl rand -hex 24)." >&2; exit 1; }

echo "컨텍스트: $(kubectl config current-context)" >&2
kubectl create namespace stablepg --dry-run=client -o yaml | kubectl apply --server-side -f -
pick config | kubectl -n stablepg create configmap stablepg-config --from-env-file=/dev/stdin --dry-run=client -o yaml | kubectl apply --server-side -f -
# 서버 쪽 적용은 값의 사본을 last-applied-configuration 주석에 남기지 않는다.
pick secret | kubectl -n stablepg create secret generic stablepg-secret --from-env-file=/dev/stdin --dry-run=client -o yaml | kubectl apply --server-side -f -
