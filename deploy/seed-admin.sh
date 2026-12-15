#!/usr/bin/env sh
# 백오피스 계정을 만든다(ADM-01). 저장소 루트의 .env로 compose를 실행해 애플리케이션의 계정 생성 기능을 그대로 쓴다.
# 비밀번호는 실행할 때 화면에 보이지 않게 입력받아 환경 변수로만 컨테이너에 넘긴다. 명령행 인자, 파일, 로그에는 남기지 않는다.
# DB에는 BCrypt 해시만 저장된다. 비밀번호는 12자 이상이어야 한다.
#
# 다른 설정 파일을 쓰려면 ENV_FILE 환경 변수로 경로를 준다. 기본값은 저장소 루트의 .env다.
#
# 사용법: deploy/seed-admin.sh <로그인 아이디> <OPERATOR|APPROVER>
set -eu

if [ $# -ne 2 ]; then
  echo "사용법: $0 <로그인 아이디> <OPERATOR|APPROVER>" >&2
  exit 1
fi

LOGIN_ID="$1"
ROLE="$2"
case "$ROLE" in
  OPERATOR|APPROVER) ;;
  *) echo "역할은 OPERATOR 또는 APPROVER여야 합니다: $ROLE" >&2; exit 1 ;;
esac
ENV_FILE="${ENV_FILE:-.env}"

# 입력을 안내하기 전에 화면 표시를 끈다. 순서가 바뀌면 빨리 입력한 글자가 화면에 남는다.
trap 'stty echo' EXIT
trap 'exit 130' INT TERM
stty -echo
printf '비밀번호: ' >&2
read -r PASSWORD
printf '\n비밀번호 확인: ' >&2
read -r PASSWORD_CONFIRM
stty echo
printf '\n' >&2
if [ "$PASSWORD" != "$PASSWORD_CONFIRM" ]; then
  echo "비밀번호가 서로 다릅니다." >&2
  exit 1
fi

cd "$(dirname "$0")/.."

SEED_ADMIN_PASSWORD="$PASSWORD" docker compose -f deploy/docker-compose.yml --env-file "$ENV_FILE" run --rm --no-TTY \
  -e SEED_ADMIN_PASSWORD app \
  --spring.main.web-application-type=none \
  --logging.level.root=WARN \
  "--stablepg.seed.admin-login=${LOGIN_ID}" \
  "--stablepg.seed.admin-role=${ROLE}"
