#!/bin/bash
# 서버 ~/relayops/.env 를 처음 한 번 만든다. CD가 SSH로 실행하며, 이미 있으면 건드리지 않는다.
#   printf '%s' "$DEMO_PASSWORD" | bash bootstrap-env.sh <SITE_ADDRESS> <GHCR_OWNER>
# 검토자 비밀번호는 표준 입력으로만 받는다(명령줄·로그에 남기지 않음). DB 비밀번호는 서버에서 생성한다.
set -euo pipefail
cd "$(dirname "$0")"
SITE="${1:?SITE_ADDRESS가 필요하다}"
OWNER="${2:?GHCR_OWNER가 필요하다}"
if [ -f .env ]; then
  # 단계 1(V15)부터 필요한 해시 키가 없는 기존 .env에는 키만 더한다(다른 값은 건드리지 않음)
  if ! grep -q '^RELAYOPS_IDENTITY_HASH_KEY=' .env; then
    umask 077
    echo "RELAYOPS_IDENTITY_HASH_KEY=$(openssl rand -hex 32)" >> .env
    echo ".env에 RELAYOPS_IDENTITY_HASH_KEY 추가"
  fi
  echo ".env 있음: 유지 (비밀번호를 바꾸려면 서버에서 .env 를 지우고 다시 배포)"
  exit 0
fi
PW=$(cat)
[ -n "$PW" ] || { echo "DEMO_PASSWORD 저장소 비밀값이 비어 있다" >&2; exit 1; }
HASH=$(printf '%s\n' "$PW" | docker run --rm -i caddy:2-alpine caddy hash-password)
# shellcheck disable=SC2016  # bcrypt 해시는 문자 그대로 "$2"로 시작한다
case "$HASH" in '$2'*) ;; *) echo "비밀번호 해시 생성 실패" >&2; exit 1 ;; esac
umask 077
{
  echo "RELAYOPS_DB_PASSWORD=$(openssl rand -hex 24)"
  echo "RELAYOPS_IDENTITY_HASH_KEY=$(openssl rand -hex 32)"
  echo "BASIC_AUTH_USER=demo"
  echo "BASIC_AUTH_HASH='$HASH'"
  echo "SITE_ADDRESS=$SITE"
  echo "TAG=latest"
  echo "GHCR_OWNER=$OWNER"
  echo "AI_PROVIDER=local"
} > .env
echo ".env 생성: 접속 주소 https://$SITE (아이디 demo)"
