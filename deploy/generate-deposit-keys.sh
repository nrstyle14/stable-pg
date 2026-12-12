#!/usr/bin/env sh
# 입금 주소용 키 짝(DEPOSIT_SEED, DEPOSIT_XPUB)을 새로 만들어 화면에 한 번만 출력한다(설계 8.3).
# DEPOSIT_SEED는 무작위 32바이트 BIP-32 시드, DEPOSIT_XPUB는 그 시드의 m/44'/60'/0'/0 확장 공개키다.
# 출력한 두 줄을 .env에만 넣는다. 이 스크립트는 키를 파일에 저장하지 않는다. 테스트넷·로컬 전용이다.
#
# 사용법: deploy/generate-deposit-keys.sh
# JDK 21이 필요하다.
set -eu

cd "$(dirname "$0")/../server"
./gradlew -q --console=plain generateDepositKeys
