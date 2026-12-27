#!/usr/bin/env sh
# 클러스터에 백오피스 계정을 만든다. 비밀번호(12자 이상)는 화면에 보이지 않게 입력받아 표준 입력으로만 파드에 넘긴다.
# 표준 입력이 터미널이 아니면 첫 줄을 비밀번호로 읽는다(e2e.sh).
#
# 사용법: deploy/k8s/seed-admin.sh <로그인 아이디> <OPERATOR|APPROVER>
set -eu

if [ $# -ne 2 ]; then
  echo "사용법: $0 <로그인 아이디> <OPERATOR|APPROVER>" >&2
  exit 1
fi
case "$2" in
  OPERATOR|APPROVER) ;;
  *) echo "역할은 OPERATOR 또는 APPROVER여야 합니다: $2" >&2; exit 1 ;;
esac

if [ -t 0 ]; then
  trap 'stty echo' EXIT
  trap 'exit 130' INT TERM
  stty -echo
  printf '비밀번호: ' >&2
  read -r PASSWORD
  printf '\n비밀번호 확인: ' >&2
  read -r PASSWORD_CONFIRM
  stty echo
  printf '\n' >&2
  [ "$PASSWORD" = "$PASSWORD_CONFIRM" ] || { echo "비밀번호가 서로 다릅니다." >&2; exit 1; }
else
  read -r PASSWORD
fi

. "$(dirname "$0")/seed.sh"
printf '%s' "$PASSWORD" | run_seed "--stablepg.seed.admin-login=$1" "--stablepg.seed.admin-role=$2"
