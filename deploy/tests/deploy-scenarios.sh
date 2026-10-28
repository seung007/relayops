#!/bin/bash
# deploy/deploy.sh 대표 경로 시험(격리된 로컬 Docker, 실서버 아님). 실제 compose.prod.yaml·Caddyfile·deploy.sh 사본과 실제 앱 이미지를 쓴다.
# 프로젝트 이름 relayops-deploytest로만 띄우고 끝나면 그 프로젝트의 컨테이너·볼륨만 지운다(다른 DB·볼륨은 건드리지 않음).
#   GOOD_BACKEND=<repo@sha256:…> GOOD_AI=… GOOD_WEB=… GOOD_CUSTOMER=… BROKEN=<repo@sha256:…> deploy/tests/deploy-scenarios.sh <작업 폴더>
# 이미지는 digest 주소여야 한다(로컬 레지스트리에 올려 얻음). BROKEN은 곧바로 끝나는 이미지(상태 확인 실패 흉내).
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/../.." && pwd)"
W="${1:?작업 폴더}"; SRV="$W/server"
export COMPOSE_PROJECT_NAME=relayops-deploytest
: "${GOOD_BACKEND:?}" "${GOOD_AI:?}" "${GOOD_WEB:?}" "${GOOD_CUSTOMER:?}" "${BROKEN:?}"
LATEST=$(ls "$ROOT"/apps/backend/src/main/resources/db/migration | sed -n 's/^V\([0-9]*\)__.*/\1/p' | sort -n | tail -1)
pass=0; fail=0
ok() { echo "OK  $*"; pass=$((pass + 1)); }
ng() { echo "NG  $*"; fail=$((fail + 1)); }
check() { if eval "$1"; then ok "$2"; else ng "$2"; fi; }
DC() { docker compose -f "$SRV/compose.prod.yaml" --env-file "$SRV/.env" "$@"; }
psql_() { DC exec -T postgres psql -U relayops -d relayops -Atc "$1" 2>/dev/null; }
schema() { psql_ "SELECT max(version::int) FROM flyway_schema_history WHERE success"; }
running() { docker inspect -f '{{.State.Running}}' "$(DC ps -a -q "$1")" 2>/dev/null; }
image_of() { docker inspect -f '{{.Config.Image}}' "$(DC ps -q "$1")" 2>/dev/null; }
last_log() { tail -n "${1:-30}" "$SRV/deploy-history.log"; }

rel() { # rel <이름> <스키마> <backend> <ai> <web> <customer> → releases/<sha>.json 경로
  local sha; sha=$(printf '%s' "$1" | sha1sum | cut -c1-40)
  python3 -c "import json,sys; print(json.dumps({'schema':'relayops-release/1','sha':sys.argv[1],'images':{'backend':sys.argv[3],'ai':sys.argv[4],'web':sys.argv[5],'customer':sys.argv[6]},'database':{'schemaVersion':int(sys.argv[2])}}))" \
    "$sha" "$2" "$3" "$4" "$5" "$6" > "$SRV/releases/$sha.json"
  echo "releases/$sha.json"
}
deploy() { (cd "$SRV" && SKIP_PULL=1 HEALTH_TIMEOUT=${HEALTH_TIMEOUT:-300} ./deploy.sh "$@") > "$W/last-deploy.txt" 2>&1; }
to_previous_schema() { # 최신 판이 만든 것을 지우고 기록을 한 판 내림. 스키마가 오르는 배포를 흉내 낸다.
  DC stop backend >/dev/null 2>&1
  case "$LATEST" in
    50) psql_ "DROP TABLE IF EXISTS customer_order_claims, order_verification_challenges, visitor_sessions CASCADE" >/dev/null ;;
    51) psql_ "DROP INDEX IF EXISTS order_items_org_order" >/dev/null ;;
    52) psql_ "DROP INDEX IF EXISTS conversations_org_list_order; DROP INDEX IF EXISTS messages_org_conversation_cover" >/dev/null ;;
    53) psql_ "DROP TABLE IF EXISTS crm_fake_channel_behaviors, crm_fake_channel_requests, crm_fake_channel_accepts, crm_fake_channel_results; DROP INDEX IF EXISTS crm_message_attempts_due; ALTER TABLE crm_message_attempts DROP COLUMN IF EXISTS provider_request_id, DROP COLUMN IF EXISTS delivered_at, DROP COLUMN IF EXISTS last_response" >/dev/null ;;
    *) echo "to_previous_schema: V$LATEST 되돌리는 법을 시험에 더해야 함" >&2; exit 2 ;;
  esac
  psql_ "DELETE FROM flyway_schema_history WHERE version = '$LATEST'" >/dev/null
}

reset_all() {
  DC down -v --remove-orphans >/dev/null 2>&1 || true
  rm -rf "$SRV"; mkdir -p "$SRV/releases"
  cp "$ROOT/deploy/compose.prod.yaml" "$ROOT/deploy/Caddyfile" "$ROOT/deploy/deploy.sh" "$ROOT/deploy/compose.observability.yaml" "$SRV/"
  cp -r "$ROOT/deploy/observability" "$SRV/"
  local hash; hash=$(printf '%s\n' "deploytest-$RANDOM" | docker run --rm -i caddy:2-alpine caddy hash-password)
  umask 077
  { for k in RELAYOPS_DB_PASSWORD RELAYOPS_IDENTITY_HASH_KEY RELAYOPS_AI_SERVICE_TOKEN RELAYOPS_AUTH_KEY_HASH_SECRET RELAYOPS_VISITOR_CODE_SECRET RELAYOPS_F0_SEED_PASSWORD; do echo "$k=$(openssl rand -hex 24)"; done
    echo "RELAYOPS_PROFILES=f0,crm"; echo "BASIC_AUTH_HASH='$hash'"; echo "AI_PROVIDER=local"; } > "$SRV/.env"
  umask 022
}

reset_all
GOOD=$(rel good-a "$LATEST" "$GOOD_BACKEND" "$GOOD_AI" "$GOOD_WEB" "$GOOD_CUSTOMER")
GOOD2=$(rel good-b "$LATEST" "$GOOD_BACKEND" "$GOOD_AI" "$GOOD_WEB" "$GOOD_CUSTOMER")
BAD_SAME=$(rel bad-same "$LATEST" "$BROKEN" "$GOOD_AI" "$GOOD_WEB" "$GOOD_CUSTOMER")
BAD_WEB=$(rel bad-web "$LATEST" "$GOOD_BACKEND" "$GOOD_AI" "$BROKEN" "$GOOD_CUSTOMER")
OLDER=$(rel older "$((LATEST - 1))" "$GOOD_BACKEND" "$GOOD_AI" "$GOOD_WEB" "$GOOD_CUSTOMER")

echo "== 1. 이전 릴리스 없음 + 빈 DB에서 첫 배포 실패"
deploy "$BAD_SAME"; rc=$?
check '[ $rc != 0 ]' "실패로 끝남"
check 'last_log 5 | grep -q "최초 설치"' "새 DB를 최초 설치로 판정"
check '[ "$(running backend)" != true ]' "Java 멈춤 상태"
check '[ ! -f "$SRV/releases/CURRENT" ]' "성공 기록 없음"

echo "== 2. 최초 설치(빈 DB) 성공"
DC down -v >/dev/null 2>&1; rm -f "$SRV/deploy-history.log"
deploy "$GOOD"; rc=$?
check '[ $rc = 0 ]' "성공"
check '[ "$(schema)" = "$LATEST" ]' "실제 스키마 판 = 기록 $LATEST"
check '[ -f "$SRV/${GOOD%.json}.config/SHA256SUMS" ]' "구성 보관본 저장"
check '[ "$(cat "$SRV/releases/CURRENT")" = "$GOOD" ]' "CURRENT 갱신"
check 'grep -q "observability/grafana/dashboards/relayops-crm-jobs.json" "$SRV/${GOOD%.json}.config/SHA256SUMS" && grep -q "compose.observability.yaml" "$SRV/${GOOD%.json}.config/SHA256SUMS"' "관측 구성(대시보드·알림 규칙) 해시가 구성 보관본에 들어감"
check 'last_log 3 | grep -q "관측 묶음 꺼짐"' "관측을 켜지 않으면 관측 기동 없이 앱만"
check '[ "$(DC exec -T backend curl -s -o /dev/null -w "%{http_code}" http://localhost:8080/actuator/prometheus)" != 200 ]' "업무 포트에는 지표 주소 없음"

echo "== 3. 같은 스키마 실패 → 조건 확인 후 자동 되돌림 → 되돌린 뒤 확인"
deploy "$BAD_SAME"; rc=$?
check '[ $rc != 0 ]' "실패로 끝남(되돌려도 이번 배포는 실패)"
check 'last_log 3 | grep -q "되돌림 성공·확인"' "되돌림 성공·확인 기록"
check '[ "$(image_of backend)" = "$GOOD_BACKEND" ]' "실행 중 backend 이미지 = 이전 기록 digest"
check '[ "$(DC exec -T backend curl -fsS -o /dev/null -w "%{http_code}" http://localhost:9464/actuator/health/readiness)" = 200 ]' "되돌린 뒤 backend 준비 200"
check '[ "$(cat "$SRV/releases/CURRENT")" = "$GOOD" ]' "CURRENT는 이전 성공 그대로"

echo "== 4. 구성 보관본이 바뀌었으면 되돌리지 않고 멈춤"
echo "# 변조" >> "$SRV/${GOOD%.json}.config/Caddyfile"
deploy "$BAD_SAME"; rc=$?
check '[ $rc != 0 ]' "실패로 끝남"
check 'last_log 4 | grep -q "구성 보관본 해시 불일치"' "되돌리기 거부 이유: 해시 불일치"
check 'last_log 2 | grep -q "멈춤 확인"' "Java 멈춤 확인 기록"
check '[ "$(running backend)" != true ]' "Java 실제 정지"
check '[ "$(psql_ "SELECT count(*) FROM pg_stat_activity WHERE datname = '"'"'relayops'"'"' AND pid <> pg_backend_pid() AND backend_type = '"'"'client backend'"'"'")" = 0 ]' "DB 앱 연결 0"
deploy "$GOOD2"; check '[ $? = 0 ]' "새 정상 릴리스로 복구"

echo "== 5. 이전 기록의 스키마가 지금 DB와 다르면 되돌리지 않음"
python3 -c "import json,sys;p=sys.argv[1];r=json.load(open(p));r['database']['schemaVersion']-=1;json.dump(r,open(p,'w'))" "$SRV/$GOOD2"
deploy "$BAD_SAME"; rc=$?
check '[ $rc != 0 ] && last_log 4 | grep -q "보관본 스키마와 이전 기록 불일치\|DB 스키마"' "스키마 호환 불명으로 되돌리기 거부"
python3 -c "import json,sys;p=sys.argv[1];r=json.load(open(p));r['database']['schemaVersion']+=1;json.dump(r,open(p,'w'))" "$SRV/$GOOD2"
deploy "$GOOD"; check '[ $? = 0 ]' "정상 릴리스로 복구"

echo "== 6. 낮은 스키마 릴리스는 바꾸지 않음"
before=$(image_of backend)
deploy "$OLDER"; rc=$?
check '[ $rc != 0 ] && last_log 1 | grep -q "호환을 확인하지 않아"' "거부"
check '[ "$(image_of backend)" = "$before" ] && [ "$(running backend)" = true ]' "실행 중 앱 그대로"

echo "== 7. 스키마가 오르는 배포가 실패하면 되돌리지 않고 멈춤, 백업은 읽힘"
to_previous_schema
deploy "$BAD_WEB"; rc=$?
check '[ $rc != 0 ]' "실패로 끝남"
check 'last_log 6 | grep -q "직전 백업 backups/"' "직전 백업 기록"
B=$(ls -t "$SRV"/backups/*.dump 2>/dev/null | head -1)
DC exec -T postgres pg_restore --list < "$B" > "$W/backup-list.txt" 2>&1; brc=$?
check '[ -s "$B" ] && [ $brc = 0 ] && grep -q "TABLE DATA public orders " "$W/backup-list.txt"' "백업 파일 읽기(목록에 주문 표 데이터)"
check 'last_log 3 | grep -q "자동 되돌리지 않는다"' "자동 되돌리기 안 함"
check '[ "$(running backend)" != true ]' "Java 정지"
deploy "$GOOD"; check '[ $? = 0 ]' "같은 스키마 정상 릴리스로 복구"

echo "== 8. 쓰기 중지 전환: 멈춤 확인 → 백업 → 마이그레이션 전용 실행 → 대사 → 재기동"
to_previous_schema
psql_ "SELECT count(*) FROM organizations" > "$W/orgs-before.txt"
WRITER_STOP_VERSIONS="$LATEST" deploy "$GOOD"; rc=$?
check '[ $rc = 0 ]' "성공"
check 'grep -q "쓰기 중지 확인" "$W/last-deploy.txt"' "쓰기 중지 확인 기록"
check 'grep -q "migrate-only: applied=1 schema=$LATEST" "$W/last-deploy.txt"' "마이그레이션 전용 실행이 한 판만 적용"
check '! grep -q "Started RelayOpsBackendApplication\|Spring Boot ::" "$W/last-deploy.txt"' "마이그레이션 전용 실행에 Spring 기동 없음"
check 'grep -q "마이그레이션 전용 실행·대사 통과" "$W/last-deploy.txt"' "대사 통과"
check '[ "$(schema)" = "$LATEST" ]' "실제 스키마 판 = 기록"

echo "== 9. 대사가 맞지 않으면 쓰기를 다시 켜지 않음"
to_previous_schema
psql_ "ALTER TABLE orders DISABLE TRIGGER USER; INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at) SELECT organization_id, id, 'DEPLOYTEST-NO-EVENT', 'PAID', 1000, now() FROM customers LIMIT 1; ALTER TABLE orders ENABLE TRIGGER USER" >/dev/null
WRITER_STOP_VERSIONS="$LATEST" deploy "$GOOD"; rc=$?
check '[ $rc != 0 ] && grep -q "대사 불일치" "$W/last-deploy.txt"' "대사 불일치로 멈춤"
check '[ "$(running backend)" != true ]' "Java 정지 유지"
psql_ "ALTER TABLE orders DISABLE TRIGGER USER; DELETE FROM orders WHERE order_number = 'DEPLOYTEST-NO-EVENT'; ALTER TABLE orders ENABLE TRIGGER USER" >/dev/null

echo "== 10. DB 상태 불명(기록 없이 표가 있음)이면 바꾸지 않음"
DC down -v >/dev/null 2>&1; DC up -d postgres >/dev/null; sleep 6
psql_ "CREATE TABLE stray(id int)" >/dev/null
cp "$SRV/.env" "$W/env-before"
deploy "$GOOD"; rc=$?
check '[ $rc != 0 ] && last_log 1 | grep -q "DB 상태 불명"' "불명으로 거부"
check 'cmp -s "$SRV/.env" "$W/env-before"' ".env 그대로"
check '[ -z "$(DC ps -q backend)" ]' "앱을 띄우지 않음"

DC down -v --remove-orphans >/dev/null 2>&1
echo "== 11. 이 서버 구조용 이미지가 기록에 없으면 바꾸지 않음"
cp "$SRV/.env" "$W/env-before"
ARM_ONLY="releases/$(printf arm-only | sha1sum | cut -c1-40).json"
python3 -c "import json,sys; r=json.load(open(sys.argv[1])); r['sha']=sys.argv[3]; r['platforms']=['linux/arm64']; json.dump(r, open(sys.argv[2],'w'))" \
  "$SRV/$GOOD" "$SRV/$ARM_ONLY" "$(printf arm-only | sha1sum | cut -c1-40)"
deploy "$ARM_ONLY"; rc=$?
check '[ $rc != 0 ] && last_log 1 | grep -q "이 서버 구조(linux/amd64)용 이미지가 기록(linux/arm64)에 없음"' "구조가 맞지 않아 거부"
check '[ -z "$(DC ps -q backend)" ] && cmp -s "$SRV/.env" "$W/env-before"' "앱을 띄우지 않고 .env 그대로"

DC down -v --remove-orphans >/dev/null 2>&1
echo "== 12. 관측 묶음이 실패해도 앱 배포는 성공, 기록은 따로"
echo "OBS_ENABLED=1" >> "$SRV/.env"   # OBS_GRAFANA_ADMIN_PASSWORD 등이 없어 관측 묶음은 뜨지 못한다
deploy "$GOOD2"; rc=$?
check '[ $rc = 0 ]' "앱 배포 성공"
check 'last_log 3 | grep -q "관측 실패: 관측 묶음을 올리지 못함(앱은 정상)"' "관측 실패를 앱 성공과 따로 기록"
sed -i '/^OBS_ENABLED=/d' "$SRV/.env"

DC down -v --remove-orphans >/dev/null 2>&1
echo "통과 $pass, 실패 $fail"; [ "$fail" = 0 ]
