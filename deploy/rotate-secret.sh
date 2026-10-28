#!/bin/bash
# 서버 ~/relayops 에서 운영자가 실행한다. .env 와 DB 볼륨을 지우지 않고 비밀값 하나만 바꾼다(데이터 보존).
# 바꾸기 전 .env 를 .env.bak-<UTC 시각>(600)으로 남기고, 새 값은 임시 파일에 쓴 뒤 한 번에 바꿔 넣는다. 값은 화면에 찍지 않는다.
#   printf '%s' "$NEW_DEMO_PASSWORD" | bash rotate-secret.sh demo-password   # 검토자 기본 인증. caddy만 다시 띄움
#   bash rotate-secret.sh db-password       # 앱 DB 계정 비밀번호. ALTER ROLE 뒤 backend만 다시 띄움(데이터 그대로)
#   bash rotate-secret.sh staff-password    # 합성 시험 직원 계정. backend가 시작할 때 시드 계정만 새 값으로 바꾸고 그 계정의 기존 세션을 끊음
set -euo pipefail
cd "$(dirname "$0")"
KIND="${1:?demo-password | db-password | staff-password}"
ENV_FILE="${ENV_FILE:-.env}"
COMPOSE_FILE_PATH="${COMPOSE_FILE_PATH:-compose.prod.yaml}"
DC="docker compose -f $COMPOSE_FILE_PATH --env-file $ENV_FILE"
[ -f "$ENV_FILE" ] || { echo "$ENV_FILE 없음: bootstrap-env.sh 를 먼저 실행" >&2; exit 1; }

backup() {
  local name; name="$ENV_FILE.bak-$(date -u +%Y%m%dT%H%M%SZ)"
  umask 077; cp -p "$ENV_FILE" "$name"; chmod 600 "$name"
  echo "보관: $name"
}

# set_value KEY VALUE: 그 줄만 바꾸거나(없으면 더함) 다른 줄은 그대로 둔다
set_value() {
  local key="$1" value="$2" tmp
  tmp=$(mktemp "$ENV_FILE.XXXXXX"); chmod 600 "$tmp"
  KEY="$key" VALUE="$value" awk 'BEGIN { k = ENVIRON["KEY"]; v = ENVIRON["VALUE"]; done = 0 }
    index($0, k "=") == 1 { print k "=" v; done = 1; next } { print }
    END { if (!done) print k "=" v }' "$ENV_FILE" > "$tmp"
  mv "$tmp" "$ENV_FILE"
}

case "$KIND" in
  demo-password)
    PW=$(cat)
    [ -n "$PW" ] || { echo "새 비밀번호를 표준 입력으로 주세요" >&2; exit 1; }
    HASH=$(printf '%s\n' "$PW" | docker run --rm -i caddy:2-alpine caddy hash-password)
    # shellcheck disable=SC2016  # bcrypt 해시는 문자 그대로 "$2"로 시작한다
    case "$HASH" in '$2'*) ;; *) echo "비밀번호 해시 생성 실패" >&2; exit 1 ;; esac
    backup
    set_value BASIC_AUTH_HASH "'$HASH'"
    $DC up -d --no-deps --force-recreate caddy </dev/null
    ;;
  db-password)
    NEW=$(openssl rand -hex 24)
    backup
    # 먼저 DB 쪽 계정을 바꾸고(실패하면 .env 는 그대로) 그다음 .env, 마지막에 backend를 다시 띄운다. 값은 명령줄이 아니라 표준 입력으로 보낸다.
    printf "ALTER ROLE relayops PASSWORD '%s';\n" "$NEW" | $DC exec -T postgres psql -v ON_ERROR_STOP=1 -q -U relayops -d relayops
    set_value RELAYOPS_DB_PASSWORD "$NEW"
    $DC up -d --no-deps --force-recreate backend </dev/null
    ;;
  staff-password)
    NEW=$(openssl rand -hex 16)
    backup
    set_value RELAYOPS_F0_SEED_PASSWORD "$NEW"
    set_value RELAYOPS_F0_SEED_PASSWORD_SYNC true
    $DC up -d --no-deps --force-recreate backend </dev/null
    echo "새 직원 시험 비밀번호는 서버에서 grep '^RELAYOPS_F0_SEED_PASSWORD=' $ENV_FILE 로 읽어 검토자에게 따로 전한다"
    ;;
  *) echo "알 수 없는 종류: $KIND" >&2; exit 1 ;;
esac
echo "$KIND 바꿈(DB 볼륨·다른 값 그대로)"
