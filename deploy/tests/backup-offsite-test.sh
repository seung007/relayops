#!/bin/bash
# deploy/backup-offsite.sh 시험: 로컬 S3 호환 저장소(파이썬 moto 서버, MOTO=<moto_server 경로>)와 PostgreSQL 하나로 백업 → 올림 → 대조 → 목록 → 받기 → 다른 DB에 복원까지.
# 실제 클라우드 저장소·비용 없음. 프로젝트 이름 relayops-offsitetest만 쓰고 끝나면 지운다.
#   deploy/tests/backup-offsite-test.sh <작업 폴더>
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/../.." && pwd)"
W="${1:?작업 폴더}"; SRV="$W/server"; rm -rf "$SRV"; mkdir -p "$SRV"
export COMPOSE_PROJECT_NAME=relayops-offsitetest
pass=0; fail=0
check() { if eval "$1"; then echo "OK  $2"; pass=$((pass + 1)); else echo "NG  $2"; fail=$((fail + 1)); fi; }
cp "$ROOT/deploy/backup-offsite.sh" "$SRV/"
cat > "$SRV/compose.test.yaml" <<'YAML'
services:
  postgres:
    image: postgres:17-alpine
    environment: { POSTGRES_DB: relayops, POSTGRES_USER: relayops, POSTGRES_PASSWORD: offsite-test-only }
YAML
KEY=$(openssl rand -hex 12); SECRET=$(openssl rand -hex 20)
umask 077
cat > "$SRV/.env" <<ENV
OFFSITE_S3_ENDPOINT=http://127.0.0.1:19000
OFFSITE_S3_REGION=us-east-1
OFFSITE_S3_BUCKET=relayops-backup
OFFSITE_S3_ACCESS_KEY_ID=$KEY
OFFSITE_S3_SECRET_ACCESS_KEY=$SECRET
KEEP_DAYS=7
ENV
umask 022
MOTO="${MOTO:-moto_server}"
( "$MOTO" -H 127.0.0.1 -p 19000 > "$W/moto.log" 2>&1 & echo $! > "$W/moto.pid" )
DC() { docker compose -f "$SRV/compose.test.yaml" "$@"; }
DC up -d postgres >/dev/null 2>&1
for i in $(seq 1 60); do DC exec -T postgres pg_isready -U relayops >/dev/null 2>&1 && curl -s -o /dev/null http://127.0.0.1:19000/ && break; sleep 1; done; sleep 2
RCLONE_CONFIG_T_TYPE=s3 RCLONE_CONFIG_T_PROVIDER=Other RCLONE_CONFIG_T_ENDPOINT=http://127.0.0.1:19000 RCLONE_CONFIG_T_ACCESS_KEY_ID="$KEY" \
  RCLONE_CONFIG_T_SECRET_ACCESS_KEY="$SECRET" RCLONE_CONFIG_T_REGION=us-east-1 rclone mkdir t:relayops-backup
DC exec -T postgres psql -U relayops -d relayops -qc "CREATE TABLE t(id int, v text); INSERT INTO t SELECT g, md5(g::text) FROM generate_series(1, 5000) g" >/dev/null
want=$(DC exec -T postgres psql -U relayops -d relayops -Atc "SELECT md5(string_agg(v, ',' ORDER BY id)) FROM t")

(cd "$SRV" && COMPOSE_FILE_PATH=compose.test.yaml ./backup-offsite.sh) > "$W/run.txt" 2>&1; rc=$?
check '[ $rc = 0 ] && grep -q "올림·대조 성공" "$SRV/deploy-history.log"' "백업·올림·대조 성공"
check '! grep -q "$SECRET" "$W/run.txt" "$SRV/deploy-history.log"' "비밀값이 출력·기록에 없음"
M="$SRV/observability/textfile/relayops_backup.prom"
check 'grep -qx "relayops_backup_last_exit_code 0" "$M" && grep -q "^relayops_backup_last_success_timestamp_seconds [0-9]" "$M" && grep -q "^relayops_backup_last_size_bytes [1-9]" "$M"' "백업 결과 지표(성공·시각·크기)"
first_ok=$(awk '$1 == "relayops_backup_last_success_timestamp_seconds" {print $2}' "$M")
name=$(ls "$SRV/backups" | head -1)
(cd "$SRV" && COMPOSE_FILE_PATH=compose.test.yaml ./backup-offsite.sh --list) > "$W/list.txt" 2>&1
check 'grep -q "$name" "$W/list.txt"' "원격 목록에 보임"
rm -f "$SRV/backups/$name"
(cd "$SRV" && COMPOSE_FILE_PATH=compose.test.yaml ./backup-offsite.sh --fetch "$name") > "$W/fetch.txt" 2>&1
check '[ -s "$SRV/backups/$name" ]' "원격에서 받음(서버 사본을 지운 뒤)"
DC exec -T postgres psql -U relayops -d postgres -qc "CREATE DATABASE restored" >/dev/null
DC exec -T postgres pg_restore -U relayops -d restored < "$SRV/backups/$name"
got=$(DC exec -T postgres psql -U relayops -d restored -Atc "SELECT md5(string_agg(v, ',' ORDER BY id)) FROM t")
check '[ -n "$want" ] && [ "$got" = "$want" ]' "다른 DB에 복원한 내용 해시 = 원본"
(cd "$SRV" && COMPOSE_FILE_PATH=compose.test.yaml ./backup-offsite.sh --fetch '../etc/passwd') > /dev/null 2>&1
check '[ $? != 0 ]' "이상한 이름은 받지 않음"
sed -i 's|^OFFSITE_S3_ENDPOINT=.*|OFFSITE_S3_ENDPOINT=http://127.0.0.1:19999|' "$SRV/.env"
(cd "$SRV" && RCLONE_RETRIES=1 RCLONE_LOW_LEVEL_RETRIES=1 COMPOSE_FILE_PATH=compose.test.yaml timeout 120 ./backup-offsite.sh) > /dev/null 2>&1; rc=$?
check '[ $rc != 0 ] && ! grep -qx "relayops_backup_last_exit_code 0" "$M" && grep -qx "relayops_backup_last_success_timestamp_seconds $first_ok" "$M"' "올리기 실패 → 지표 실패, 마지막 성공 시각은 그대로"
check '! grep -rq "$SECRET" "$SRV/observability"' "지표 파일에 비밀값 없음"
sed -i '/^OFFSITE_S3_BUCKET=/d' "$SRV/.env"
(cd "$SRV" && COMPOSE_FILE_PATH=compose.test.yaml ./backup-offsite.sh) > /dev/null 2>&1
check '[ $? != 0 ]' "설정이 빠지면 실패"
DC down -v >/dev/null 2>&1; kill "$(cat "$W/moto.pid")" 2>/dev/null
echo "통과 $pass, 실패 $fail"; [ "$fail" = 0 ]
