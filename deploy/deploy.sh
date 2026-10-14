#!/bin/bash
# RelayOps 데모 서버 배포 스크립트. 서버의 배포 폴더에서 실행한다.
#   ./deploy.sh <새 이미지 TAG>
# 순서: 새 TAG로 이미지 받기 → 컨테이너 교체 → 상태 확인(최대 4분, unhealthy 판정 시 즉시 실패)
#       → 실패하면 직전 TAG로 되돌리고 실패 코드로 끝낸다(CD가 실패로 표시).
set -euo pipefail
cd "$(dirname "$0")"
NEW="${1:?사용법: ./deploy.sh <TAG>}"
ENV_FILE=.env
[ -f "$ENV_FILE" ] || { echo "서버에 $ENV_FILE 파일이 없다. docs/DEPLOYMENT.md 3절을 따라 먼저 만든다." >&2; exit 1; }
DC="docker compose -f compose.prod.yaml --env-file $ENV_FILE"
PREV=$(grep -E '^TAG=' "$ENV_FILE" | cut -d= -f2- || true); PREV=${PREV:-latest}

set_tag() { if grep -q '^TAG=' "$ENV_FILE"; then sed -i "s/^TAG=.*/TAG=$1/" "$ENV_FILE"; else echo "TAG=$1" >> "$ENV_FILE"; fi; }
log() { echo "$(date -u +%FT%TZ) $*" | tee -a deploy-history.log; }

wait_healthy() {
  local deadline=$((SECONDS + ${HEALTH_TIMEOUT:-240}))
  while [ $SECONDS -lt $deadline ]; do
    local ok=1
    for svc in ai backend web customer; do
      cid=$($DC ps -q "$svc" 2>/dev/null || true)
      st=$( [ -n "$cid" ] && docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$cid" 2>/dev/null || echo missing)
      # Docker가 이미 unhealthy(재시도 소진)·exited로 판정했으면 남은 시간을 기다리지 않는다.
      case "$st" in healthy) ;; unhealthy|exited|dead) echo "$svc: $st" >&2; return 1 ;; *) ok=0 ;; esac
    done
    [ $ok = 1 ] && return 0
    sleep 5
  done
  return 1
}

log "배포 시작 $PREV -> $NEW"
if [ "${SKIP_PULL:-0}" != 1 ]; then
  # 이미지 받기 실패는 아직 아무것도 바꾸지 않은 상태이므로 TAG를 바꾸기 전에 끝낸다.
  TAG="$NEW" $DC pull --quiet ai backend web customer || { log "이미지 받기 실패 $NEW (변경 없음)"; exit 1; }
fi
set_tag "$NEW"
# 새 backend가 상태 확인에 실패하면 web의 depends_on 때문에 up 자체가 실패 코드를 낸다.
# 여기서 끝나면 되돌림이 실행되지 않으므로, 판정은 아래 wait_healthy에 맡긴다.
$DC up -d --no-build --remove-orphans || true
if wait_healthy; then
  log "배포 성공 $NEW"
  docker image prune -f >/dev/null 2>&1 || true
  exit 0
fi

log "상태 확인 실패, 되돌림 $NEW -> $PREV"
$DC ps
$DC logs --tail 50 backend ai web customer || true
set_tag "$PREV"
$DC up -d --no-build --remove-orphans || true
if wait_healthy; then log "되돌림 성공 $PREV"; else log "되돌림도 실패: 수동 확인 필요"; fi
exit 1
