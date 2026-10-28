#!/bin/bash
# 서버 ~/relayops/.env 를 처음 한 번 만든다. 서버에서 운영자가 실행하며(릴리스 작업은 부르지 않음), 이미 있으면 빠진 비밀값만 더한다.
# 실행 설정(RELAYOPS_PROFILES)은 일부러 넣지 않는다. 배포마다 운영자가 정해 적어야 compose가 시작된다.
#   printf '%s' "$DEMO_PASSWORD" | bash bootstrap-env.sh <SITE_ADDRESS> <GHCR_OWNER> [CUSTOMER_SITE_ADDRESS]
# 고객 화면 입구 주소를 주지 않고 SITE_ADDRESS가 sslip.io 이름이면 customer.<같은 이름>을 쓴다(두 입구 모두 443 자동 HTTPS, 유료 도메인 없음).
# 검토자 비밀번호는 표준 입력으로만 받는다(명령줄·로그에 남기지 않음). DB 비밀번호는 서버에서 생성한다.
set -euo pipefail
cd "$(dirname "$0")"
SITE="${1:?SITE_ADDRESS가 필요하다}"
OWNER="${2:?GHCR_OWNER가 필요하다}"
CUSTOMER_SITE="${3:-}"
if [ -z "$CUSTOMER_SITE" ] && [[ "$SITE" == *.sslip.io ]]; then CUSTOMER_SITE="customer.$SITE"; fi
add_secret() {
  if ! grep -q "^$1=" .env; then
    umask 077
    echo "$1=$(openssl rand -hex 32)" >> .env
    echo ".env에 $1 추가"
  fi
}
if [ -f .env ]; then
  # 기존 .env에는 빠진 키만 더한다(다른 값은 건드리지 않음). 값은 화면에 찍지 않는다.
  for key in RELAYOPS_IDENTITY_HASH_KEY RELAYOPS_AI_SERVICE_TOKEN RELAYOPS_AUTH_KEY_HASH_SECRET RELAYOPS_VISITOR_CODE_SECRET RELAYOPS_F0_SEED_PASSWORD; do add_secret "$key"; done
  echo ".env 있음: 유지 (비밀값을 바꾸려면 rotate-secret.sh 를 쓴다. .env 나 DB 볼륨을 지우지 않는다)"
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
  [ -z "$CUSTOMER_SITE" ] || echo "CUSTOMER_SITE_ADDRESS=$CUSTOMER_SITE"
  echo "GHCR_OWNER=$OWNER"
  echo "AI_PROVIDER=local"
} > .env
for key in RELAYOPS_AI_SERVICE_TOKEN RELAYOPS_AUTH_KEY_HASH_SECRET RELAYOPS_VISITOR_CODE_SECRET RELAYOPS_F0_SEED_PASSWORD; do add_secret "$key" >/dev/null; done
# 직원 시험 계정 비밀번호는 서버 .env의 RELAYOPS_F0_SEED_PASSWORD 값이다(화면에 찍지 않음, 검토자에게 따로 전달)
echo ".env 생성: 접속 주소 https://$SITE${CUSTOMER_SITE:+ · 고객 화면 https://$CUSTOMER_SITE} (아이디 demo)"
