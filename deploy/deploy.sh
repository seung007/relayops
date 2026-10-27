#!/bin/bash
# RelayOps 서버 배포 스크립트(검토 보완 v2 S5). 서버의 배포 폴더에서 실행한다.
#   ./deploy.sh releases/<커밋 SHA>.json
# 릴리스 기록(release.json)의 이미지 digest만 쓴다(태그·latest를 쓰지 않음). 순서:
#   1) 기록 검사 → 2) 이미지 받기(실패하면 아무것도 바꾸지 않음) → 3) DB 스키마 판이 오르면 바꾸기 직전에 백업을 만들고 읽어 보기로 확인
#   → 4) 교체 → 5) 상태 확인(최대 4분)
#   실패하면: 스키마가 그대로이고 이전에 성공한 릴리스 기록이 있을 때만 그 릴리스로 되돌린다.
#            스키마가 바뀌었거나 이전 기록이 없으면 되돌리지 않고 Java(유일한 쓰기·외부 행동 주체)를 멈춘 채 복구 절차를 남긴다.
set -euo pipefail
cd "$(dirname "$0")"
REL="${1:?사용법: ./deploy.sh releases/<SHA>.json}"
ENV_FILE=.env
[ -f "$ENV_FILE" ] || { echo "서버에 $ENV_FILE 파일이 없다. docs/DEPLOYMENT.md를 따라 먼저 만든다." >&2; exit 1; }
[ -f "$REL" ] || { echo "릴리스 기록 $REL 이 없다." >&2; exit 1; }
DC="docker compose -f compose.prod.yaml --env-file $ENV_FILE"
mkdir -p releases backups

# field 파일 키1 [키2]: 릴리스 기록의 값 하나(평가 없이 키로만 읽음)
field() { python3 -c "import json,sys;from functools import reduce;print(reduce(lambda d,k:d[k],sys.argv[2:],json.load(open(sys.argv[1]))))" "$@"; }
log() { echo "$(date -u +%FT%TZ) $*" | tee -a deploy-history.log; }
set_env() { if grep -q "^$1=" "$ENV_FILE"; then sed -i "s|^$1=.*|$1=$2|" "$ENV_FILE"; else echo "$1=$2" >> "$ENV_FILE"; fi; }

use_release() {
  local file="$1"
  for svc in backend ai web customer; do
    local ref; ref=$(field "$file" images "$svc")
    [[ "$ref" =~ @sha256:[0-9a-f]{64}$ ]] || { echo "$svc 이미지가 digest 주소가 아니다: $ref" >&2; return 1; }
    set_env "$(echo "$svc" | tr '[:lower:]' '[:upper:]')_IMAGE" "$ref"
  done
}

wait_healthy() {
  local deadline=$((SECONDS + ${HEALTH_TIMEOUT:-240}))
  while [ $SECONDS -lt $deadline ]; do
    local ok=1
    for svc in ai backend web customer; do
      cid=$($DC ps -q "$svc" 2>/dev/null || true)
      st=$( [ -n "$cid" ] && docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$cid" 2>/dev/null || echo missing)
      case "$st" in healthy|running) ;; unhealthy|exited|dead) echo "$svc: $st" >&2; return 1 ;; *) ok=0 ;; esac
    done
    [ $ok = 1 ] && return 0
    sleep 5
  done
  return 1
}

db_schema() {
  $DC exec -T postgres psql -U relayops -d relayops -Atc \
    "SELECT COALESCE(max(version::int), 0) FROM flyway_schema_history WHERE success" 2>/dev/null || echo 0
}

halt_writer() {
  $DC stop backend || true
  log "멈춤: Java를 멈춰 쓰기·예약 실행·발송을 막았다. 복구 절차: docs/DEPLOYMENT.md '스키마가 바뀐 배포가 실패했을 때'. 백업: ${BACKUP:-없음}"
}

SHA=$(field "$REL" sha)
NEW_SCHEMA=$(field "$REL" database schemaVersion)
PREV_REL=$(cat releases/CURRENT 2>/dev/null || true)
log "배포 시작 ${PREV_REL:-없음} -> $REL"

cp "$ENV_FILE" "$ENV_FILE.before-$SHA"
use_release "$REL"
if [ "${SKIP_PULL:-0}" != 1 ]; then
  $DC pull --quiet ai backend web customer || { cp "$ENV_FILE.before-$SHA" "$ENV_FILE"; log "이미지 받기 실패 $SHA (변경 없음)"; exit 1; }
fi

CUR_SCHEMA=$(db_schema)
SCHEMA_CHANGED=0
BACKUP=""
if [ "$NEW_SCHEMA" -gt "$CUR_SCHEMA" ]; then
  SCHEMA_CHANGED=1
  BACKUP="backups/pre-$SHA-$(date -u +%Y%m%dT%H%M%SZ).dump"
  # 바꾸기 직전 백업과 읽어 보기 확인. 하나라도 실패하면 바꾸지 않는다.
  if ! $DC exec -T postgres pg_dump -U relayops -d relayops -Fc > "$BACKUP" || ! $DC exec -T postgres pg_restore --list < "$BACKUP" > /dev/null; then
    cp "$ENV_FILE.before-$SHA" "$ENV_FILE"; log "스키마 $CUR_SCHEMA -> $NEW_SCHEMA 백업 실패(변경 없음)"; exit 1
  fi
  log "스키마 $CUR_SCHEMA -> $NEW_SCHEMA, 직전 백업 $BACKUP 확인"
fi

$DC up -d --no-build --remove-orphans || true
if wait_healthy; then
  echo "$REL" > releases/CURRENT
  log "배포 성공 $SHA (스키마 $NEW_SCHEMA)"
  docker image prune -f >/dev/null 2>&1 || true
  exit 0
fi

log "상태 확인 실패 $SHA"
$DC ps || true
$DC logs --tail 50 backend ai web customer || true
if [ "$SCHEMA_CHANGED" = 1 ]; then
  log "스키마가 바뀐 배포라 이전 앱으로 자동 되돌리지 않는다(새 스키마와 이전 앱의 호환을 확인하지 않음)."
  halt_writer; exit 1
fi
if [ -z "$PREV_REL" ] || [ ! -f "$PREV_REL" ]; then
  log "이전에 성공한 릴리스 기록이 없어 되돌릴 대상이 없다(임의 이미지를 이전 판으로 가정하지 않음)."
  halt_writer; exit 1
fi
log "되돌림 $SHA -> $PREV_REL"
use_release "$PREV_REL"
$DC up -d --no-build --remove-orphans || true
if wait_healthy; then log "되돌림 성공 $PREV_REL"; else log "되돌림도 실패"; halt_writer; fi
exit 1
