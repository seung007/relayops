#!/bin/bash
# RelayOps 서버 배포 스크립트(검토 보완 v2 S5, S6 후속 5장). 서버의 배포 폴더에서 실행한다.
#   ./deploy.sh releases/<커밋 SHA>.json
# 릴리스 기록(release.json)의 이미지 digest만 쓴다(태그·latest를 쓰지 않음). 순서:
#   1) 기록 검사 → 2) 이미지 받기(실패하면 아무것도 바꾸지 않음) → 3) DB만 띄워 상태 판정(기존 판 / 확인된 빈 DB / 불명)
#   → 4) 스키마가 오르면: 쓰기 중지가 필요한 판이 끼면 Java를 멈추고 멈춘 것을 확인 → 백업·읽어 보기 → 마이그레이션 전용 실행 → 대사
#        (그 밖의 판은 백업·읽어 보기 뒤 앱 기동이 적용) → 5) 교체 → 6) 상태 확인(최대 4분) + 실제 스키마 판 = 기록의 판
#   성공하면 이 릴리스의 구성(비밀값 제외)을 releases/<SHA>.config/에 보관한다.
#   실패하면: 스키마가 그대로이고, 이전 성공 릴리스의 구성 보관본이 온전하고(해시 일치), 그 보관본의 이미지가 이전 기록과 같고,
#            이전 기록의 스키마 판이 지금 DB 판과 같을 때만 그 구성·이미지로 되돌리고 되돌린 뒤 상태를 다시 확인한다.
#            아니면 되돌리지 않고 Java(유일한 쓰기·외부 행동 주체)를 멈춘 채 복구 절차를 남긴다.
set -euo pipefail
cd "$(dirname "$0")"
REL="${1:?사용법: ./deploy.sh releases/<SHA>.json}"
ENV_FILE=.env
[ -f "$ENV_FILE" ] || { echo "서버에 $ENV_FILE 파일이 없다. docs/DEPLOYMENT.md를 따라 먼저 만든다." >&2; exit 1; }
[ -f "$REL" ] || { echo "릴리스 기록 $REL 이 없다." >&2; exit 1; }
COMPOSE_FILE_PATH="${COMPOSE_FILE_PATH:-compose.prod.yaml}"
DC="docker compose -f $COMPOSE_FILE_PATH --env-file $ENV_FILE"
mkdir -p releases backups
# 쓰기를 멈추고 적용해야 하는 마이그레이션 판(docs/DEPLOYMENT.md 5장: V44·V45 기준선·트리거, V46 판 이력 채우기). V47~V50은 추가형이라 멈추지 않는다.
WRITER_STOP_VERSIONS="${WRITER_STOP_VERSIONS:-44 45 46}"   # 시험에서만 바꿈(deploy/tests/deploy-scenarios.sh)

# field 파일 키1 [키2]: 릴리스 기록의 값 하나(평가 없이 키로만 읽음)
field() { python3 -c "import json,sys;from functools import reduce;print(reduce(lambda d,k:d[k],sys.argv[2:],json.load(open(sys.argv[1]))))" "$@"; }
log() { echo "$(date -u +%FT%TZ) $*" | tee -a deploy-history.log; }
set_env() { if grep -q "^$1=" "$ENV_FILE"; then sed -i "s|^$1=.*|$1=$2|" "$ENV_FILE"; else echo "$1=$2" >> "$ENV_FILE"; fi; }
SERVICES="backend ai web customer"

use_release() {
  local file="$1"
  for svc in $SERVICES; do
    local ref; ref=$(field "$file" images "$svc")
    [[ "$ref" =~ @sha256:[0-9a-f]{64}$ ]] || { echo "$svc 이미지가 digest 주소가 아니다: $ref" >&2; return 1; }
    set_env "$(echo "$svc" | tr '[:lower:]' '[:upper:]')_IMAGE" "$ref"
  done
}

wait_healthy() { # wait_healthy <compose 명령>
  local dc="$1" deadline=$((SECONDS + ${HEALTH_TIMEOUT:-240}))
  while [ $SECONDS -lt $deadline ]; do
    local ok=1
    for svc in ai backend web customer; do
      cid=$($dc ps -q "$svc" 2>/dev/null || true)
      st=$( [ -n "$cid" ] && docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$cid" 2>/dev/null || echo missing)
      case "$st" in healthy|running) ;; unhealthy|exited|dead) echo "$svc: $st" >&2; return 1 ;; *) ok=0 ;; esac
    done
    [ $ok = 1 ] && return 0
    sleep 5
  done
  return 1
}

psql_db() { $DC exec -T postgres psql -U relayops -d relayops -v ON_ERROR_STOP=1 -Atc "$1"; }

# DB 상태: "EXISTING <판>" / "EMPTY"(public에 표가 하나도 없는 새 DB) / "UNKNOWN <이유>". 불명을 0판으로 보지 않는다.
db_state() {
  local kind out
  # 이력 표가 없을 때 그 표를 참조하는 문장은 분석 단계에서 실패하므로, 표 유무를 먼저 묻고 있을 때만 이력을 읽는다.
  kind=$(psql_db "SELECT CASE WHEN to_regclass('public.flyway_schema_history') IS NOT NULL THEN 'HISTORY'
      WHEN (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public') = 0 THEN 'EMPTY'
      ELSE 'OTHER' END" 2>/dev/null) || { echo "UNKNOWN DB 조회 실패"; return; }
  case "$kind" in
    EMPTY) echo EMPTY; return ;;
    OTHER) echo "UNKNOWN 마이그레이션 기록 없이 다른 표가 있음"; return ;;
    HISTORY) ;;
    *) echo "UNKNOWN DB 조회 결과 이상"; return ;;
  esac
  out=$(psql_db "SELECT CASE WHEN EXISTS (SELECT 1 FROM flyway_schema_history WHERE NOT success) THEN 'UNKNOWN 실패한 마이그레이션 기록'
      ELSE 'EXISTING ' || COALESCE((SELECT max(version::int) FROM flyway_schema_history WHERE success AND version IS NOT NULL)::text, 'none') END" 2>/dev/null) \
    || { echo "UNKNOWN DB 조회 실패"; return; }
  [ "$out" = "EXISTING none" ] && out="UNKNOWN 성공한 판 없음"
  echo "$out"
}

# DB만 띄우고 준비될 때까지 기다린다(최초 설치도 여기서 DB가 생김). 앱은 건드리지 않는다.
ensure_db() {
  $DC up -d postgres >/dev/null
  local deadline=$((SECONDS + 120))
  while [ $SECONDS -lt $deadline ]; do
    $DC exec -T postgres pg_isready -U relayops -d relayops >/dev/null 2>&1 && return 0
    sleep 2
  done
  return 1
}

# Java를 멈추고 실제로 멈췄는지 확인한다: 컨테이너가 실행 중이 아니고 DB에 남은 앱 연결이 없음.
stop_writer() {
  $DC stop -t 60 backend >/dev/null 2>&1 || true
  local cid; cid=$($DC ps -a -q backend 2>/dev/null || true)
  if [ -n "$cid" ] && [ "$(docker inspect -f '{{.State.Running}}' "$cid" 2>/dev/null || echo unknown)" != false ]; then return 1; fi
  local deadline=$((SECONDS + 60)) left
  while [ $SECONDS -lt $deadline ]; do
    left=$(psql_db "SELECT count(*) FROM pg_stat_activity WHERE datname = 'relayops' AND pid <> pg_backend_pid() AND backend_type = 'client backend'" 2>/dev/null || echo unknown)
    [ "$left" = 0 ] && return 0
    sleep 2
  done
  return 1
}

halt_writer() {
  if stop_writer; then
    log "멈춤 확인: Java 컨테이너 정지·DB 앱 연결 0. 쓰기·예약 실행·발송이 멈췄다. 복구 절차: docs/DEPLOYMENT.md '스키마가 바뀐 배포가 실패했을 때'. 백업: ${BACKUP:-없음}"
  else
    log "멈춤 불명: Java 정지 또는 DB 앱 연결 0을 확인하지 못했다. 사람이 서버에서 확인한다(docker compose ps, pg_stat_activity). 백업: ${BACKUP:-없음}"
  fi
}

# 쓰기 중지 전환의 대사(docs/DEPLOYMENT.md 5장): 기존 원천 행마다 원천 사건이 있고, 회사 순번이 사건 번호보다 작지 않고, 회복 진입마다 근거 판 행이 있다.
reconcile() {
  local bad
  bad=$(psql_db "SELECT
      (SELECT count(*) FROM orders o WHERE NOT EXISTS (SELECT 1 FROM crm_source_events e WHERE e.organization_id = o.organization_id AND e.source_type = 'ORDER' AND e.source_id = o.id::text))
    + (SELECT count(*) FROM order_items i WHERE NOT EXISTS (SELECT 1 FROM crm_source_events e WHERE e.organization_id = i.organization_id AND e.source_type = 'ORDER_LINE' AND e.source_id = i.id::text))
    + (SELECT count(*) FROM payments p WHERE NOT EXISTS (SELECT 1 FROM crm_source_events e WHERE e.organization_id = p.organization_id AND e.source_type = 'PAYMENT' AND e.source_id = p.order_id::text))
    + (SELECT count(*) FROM order_returns r WHERE NOT EXISTS (SELECT 1 FROM crm_source_events e WHERE e.organization_id = r.organization_id AND e.source_type = 'RETURN' AND e.source_id = r.order_id::text))
    + (SELECT count(*) FROM (SELECT organization_id, max(input_seq) m FROM crm_source_events GROUP BY 1) e
         LEFT JOIN crm_tenant_cursors c USING (organization_id) WHERE c.committed_input_seq IS NULL OR c.committed_input_seq < e.m)
    + (SELECT count(*) FROM crm_recovery_entries x WHERE NOT EXISTS
         (SELECT 1 FROM crm_recovery_basis_revisions r WHERE r.entry_id = x.id AND r.revision = x.basis_revision))") || { echo "대사 조회 실패"; return 1; }
  [ "$bad" = 0 ] || { echo "대사 불일치 $bad건"; return 1; }
}

# 관측 구성(compose.observability.yaml, observability/ 설정·대시보드·알림 규칙)이 있으면 함께 해시한다. 예전 보관본에는 없어 해시가 그대로 맞는다.
config_hash() { (cd "$1" && sha256sum compose.prod.yaml Caddyfile deploy.sh images.env schema 2>/dev/null
  [ -d observability ] && find compose.observability.yaml observability -type f ! -name '*.prom' 2>/dev/null | LC_ALL=C sort | xargs -r sha256sum) ; }

# 성공한 릴리스의 구성(비밀값 제외)·이미지·스키마를 보관한다. 되돌릴 때는 이 보관본의 구성으로만 띄운다.
save_config() {
  local dir="releases/$SHA.config"
  rm -rf "$dir.tmp"; mkdir -p "$dir.tmp"
  cp "$COMPOSE_FILE_PATH" "$dir.tmp/compose.prod.yaml"; cp Caddyfile "$dir.tmp/Caddyfile"; cp deploy.sh "$dir.tmp/deploy.sh"
  if [ -f compose.observability.yaml ] && [ -d observability ]; then
    cp compose.observability.yaml "$dir.tmp/"; mkdir -p "$dir.tmp/observability"
    tar cf - --exclude='*.prom' -C observability . | tar xf - -C "$dir.tmp/observability"
  fi
  for svc in $SERVICES; do echo "$svc=$(field "$REL" images "$svc")"; done > "$dir.tmp/images.env"
  echo "$NEW_SCHEMA" > "$dir.tmp/schema"
  config_hash "$dir.tmp" > "$dir.tmp/SHA256SUMS"
  rm -rf "$dir"; mv "$dir.tmp" "$dir"
}

# 되돌리기 조건을 하나씩 확인하고 이유를 남긴다. 모두 맞으면 0.
rollback_allowed() {
  local prev="$1" dir; dir="${prev%.json}.config"
  [ -n "$prev" ] && [ -f "$prev" ] || { echo "이전 성공 릴리스 기록 없음"; return 1; }
  [ -d "$dir" ] || { echo "이전 릴리스 구성 보관본 없음($dir)"; return 1; }
  [ "$(config_hash "$dir")" = "$(cat "$dir/SHA256SUMS" 2>/dev/null)" ] || { echo "구성 보관본 해시 불일치"; return 1; }
  for svc in $SERVICES; do
    [ "$(grep "^$svc=" "$dir/images.env" | cut -d= -f2-)" = "$(field "$prev" images "$svc")" ] || { echo "보관본 이미지와 이전 기록 불일치($svc)"; return 1; }
  done
  local prev_schema now; prev_schema=$(field "$prev" database schemaVersion); now=$(db_state)
  [ "$(cat "$dir/schema")" = "$prev_schema" ] || { echo "보관본 스키마와 이전 기록 불일치"; return 1; }
  [ "$now" = "EXISTING $prev_schema" ] || { echo "DB 스키마($now)가 이전 릴리스 판($prev_schema)과 다름"; return 1; }
}

# 관측 묶음(따로 된 Compose 프로젝트)을 올린다. .env의 OBS_ENABLED=1일 때만. 실패해도 앱 배포는 성공으로 두고 따로 남긴다(앱 정상 ≠ 관측 정상).
start_observability() {
  [ "$(grep -E '^OBS_ENABLED=' "$ENV_FILE" | tail -1 | cut -d= -f2-)" = 1 ] || { log "관측 묶음 꺼짐(OBS_ENABLED≠1)"; return 0; }
  [ -f compose.observability.yaml ] || { log "관측 실패: compose.observability.yaml 없음(앱은 정상)"; return 0; }
  if docker compose -p relayops-obs -f compose.observability.yaml --env-file "$ENV_FILE" up -d --remove-orphans >/dev/null 2>&1; then
    log "관측 묶음 기동(앱과 별도): $(docker compose -p relayops-obs -f compose.observability.yaml --env-file "$ENV_FILE" ps --format '{{.Service}}={{.State}}' 2>/dev/null | tr '\n' ' ')"
  else
    log "관측 실패: 관측 묶음을 올리지 못함(앱은 정상). docs/DEPLOYMENT.md 14장"
  fi
}

# 되돌린 뒤 확인: 상태 확인 통과, 실제로 도는 이미지가 이전 기록의 digest, DB 판 그대로.
verify_running() { # verify_running <compose 명령> <릴리스 기록>
  local dc="$1" file="$2"
  wait_healthy "$dc" || return 1
  for svc in $SERVICES; do
    local cid want got; cid=$($dc ps -q "$svc"); want=$(field "$file" images "$svc")
    got=$(docker inspect -f '{{.Config.Image}}' "$cid")
    [ "$got" = "$want" ] || { echo "$svc 실행 이미지가 기록과 다름" >&2; return 1; }
  done
  [ "$(db_state)" = "EXISTING $(field "$file" database schemaVersion)" ] || { echo "스키마 판이 기록과 다름" >&2; return 1; }
}

SHA=$(field "$REL" sha)
NEW_SCHEMA=$(field "$REL" database schemaVersion)
PREV_REL=$(cat releases/CURRENT 2>/dev/null || true)
log "배포 시작 ${PREV_REL:-없음} -> $REL"

# CPU 구조: 이 서버 구조용 이미지가 기록에 있어야 한다(무료 ARM 서버 등). 구조 칸이 없는 예전 기록은 linux/amd64만 만든 것.
case "$(docker info --format '{{.Architecture}}' 2>/dev/null)" in
  x86_64|amd64) HOST_PLATFORM=linux/amd64 ;; aarch64|arm64) HOST_PLATFORM=linux/arm64 ;; *) HOST_PLATFORM=unknown ;;
esac
REL_PLATFORMS=$(python3 -c "import json,sys;print(' '.join(json.load(open(sys.argv[1])).get('platforms',['linux/amd64'])))" "$REL")
case " $REL_PLATFORMS " in
  *" $HOST_PLATFORM "*) ;;
  *) log "이 서버 구조($HOST_PLATFORM)용 이미지가 기록($REL_PLATFORMS)에 없음 $SHA (변경 없음)"; exit 1 ;;
esac

cp "$ENV_FILE" "$ENV_FILE.before-$SHA"
restore_env() { cp "$ENV_FILE.before-$SHA" "$ENV_FILE"; }
use_release "$REL"
if [ "${SKIP_PULL:-0}" != 1 ]; then
  $DC pull --quiet ai backend web customer || { restore_env; log "이미지 받기 실패 $SHA (변경 없음)"; exit 1; }
fi
for svc in $SERVICES; do # 받은 이미지가 이 서버 구조인지(에뮬레이션으로 도는 이미지를 쓰지 않음)
  got=$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "$(field "$REL" images "$svc")" 2>/dev/null || echo missing)
  [ "$got" = "$HOST_PLATFORM" ] || { restore_env; log "$svc 이미지 구조 $got ≠ 서버 $HOST_PLATFORM $SHA (변경 없음)"; exit 1; }
done

ensure_db || { restore_env; log "DB 준비 실패 $SHA (변경 없음)"; exit 1; }
STATE=$(db_state)
case "$STATE" in
  EMPTY) CUR_SCHEMA=0; log "새 DB 확인(표 없음): 최초 설치" ;;
  EXISTING\ *) CUR_SCHEMA=${STATE#EXISTING } ;;
  *) restore_env; log "DB 상태 불명($STATE): 바꾸지 않는다 $SHA"; exit 1 ;;
esac
if [ "$NEW_SCHEMA" -lt "$CUR_SCHEMA" ] && [ "${ALLOW_OLDER_SCHEMA:-}" != "$CUR_SCHEMA" ]; then
  restore_env; log "릴리스 스키마 $NEW_SCHEMA < DB $CUR_SCHEMA: 호환을 확인하지 않아 바꾸지 않는다(확인했으면 ALLOW_OLDER_SCHEMA=$CUR_SCHEMA)"; exit 1
fi

SCHEMA_CHANGED=0
BACKUP=""
if [ "$STATE" != EMPTY ] && [ "$NEW_SCHEMA" -gt "$CUR_SCHEMA" ]; then
  SCHEMA_CHANGED=1
  STOP=0
  for v in $WRITER_STOP_VERSIONS; do [ "$v" -gt "$CUR_SCHEMA" ] && [ "$v" -le "$NEW_SCHEMA" ] && STOP=1; done
  if [ "$STOP" = 1 ]; then
    stop_writer || { log "쓰기 중지 확인 실패: 전환하지 않는다(Java는 멈춘 상태로 둠)"; restore_env; halt_writer; exit 1; }
    log "쓰기 중지 확인(스키마 $CUR_SCHEMA -> $NEW_SCHEMA에 쓰기 중지 판 포함)"
  fi
  BACKUP="backups/pre-$SHA-$(date -u +%Y%m%dT%H%M%SZ).dump"
  # 바꾸기 직전 백업과 읽어 보기 확인. 하나라도 실패하면 바꾸지 않는다.
  if ! $DC exec -T postgres pg_dump -U relayops -d relayops -Fc > "$BACKUP" || ! $DC exec -T postgres pg_restore --list < "$BACKUP" > /dev/null; then
    restore_env; log "스키마 $CUR_SCHEMA -> $NEW_SCHEMA 백업 실패(변경 없음)"
    if [ "$STOP" = 1 ]; then halt_writer; else $DC up -d --no-build backend >/dev/null 2>&1 || true; fi
    exit 1
  fi
  log "스키마 $CUR_SCHEMA -> $NEW_SCHEMA, 직전 백업 $BACKUP 확인"
  if [ "$STOP" = 1 ]; then
    # 앱을 띄우지 않고 새 이미지로 마이그레이션만(합성 시드·보정·작업자 없음), 이어서 대사. 맞을 때만 재기동한다.
    if ! $DC run --rm --no-deps -e RELAYOPS_MIGRATE_ONLY=true backend; then log "마이그레이션 전용 실행 실패"; halt_writer; exit 1; fi
    [ "$(db_state)" = "EXISTING $NEW_SCHEMA" ] || { log "마이그레이션 뒤 스키마 판이 $NEW_SCHEMA 아님"; halt_writer; exit 1; }
    if ! msg=$(reconcile); then log "$msg: 쓰기를 다시 켜지 않는다"; halt_writer; exit 1; fi
    log "마이그레이션 전용 실행·대사 통과(스키마 $NEW_SCHEMA)"
  fi
fi

$DC up -d --no-build --remove-orphans || true
if wait_healthy "$DC" && [ "$(db_state)" = "EXISTING $NEW_SCHEMA" ]; then
  save_config
  echo "$REL" > releases/CURRENT
  log "배포 성공 $SHA (스키마 $NEW_SCHEMA, 구성 보관 releases/$SHA.config)"
  start_observability
  docker image prune -f >/dev/null 2>&1 || true
  exit 0
fi

log "상태 확인 또는 스키마 확인 실패 $SHA (DB: $(db_state))"
$DC ps || true
$DC logs --tail 50 backend ai web customer || true
if [ "$SCHEMA_CHANGED" = 1 ] || [ "$STATE" = EMPTY ]; then
  log "스키마가 바뀐(또는 최초 설치) 배포라 이전 앱으로 자동 되돌리지 않는다."
  halt_writer; exit 1
fi
if ! why=$(rollback_allowed "$PREV_REL"); then
  log "자동 되돌리기 조건 불충족: $why"
  halt_writer; exit 1
fi
PREV_DIR="${PREV_REL%.json}.config"
log "되돌림 $SHA -> $PREV_REL (보관 구성 $PREV_DIR)"
restore_env
use_release "$PREV_REL"
DC_PREV="docker compose -f $PREV_DIR/compose.prod.yaml --env-file $ENV_FILE"
$DC_PREV up -d --no-build --remove-orphans || true
if verify_running "$DC_PREV" "$PREV_REL"; then
  log "되돌림 성공·확인 $PREV_REL (상태 확인, 실행 이미지 digest, 스키마 판)"
else
  log "되돌림 확인 실패"; DC="$DC_PREV"; halt_writer
fi
exit 1
