#!/bin/bash
# 서버 밖 DB 백업(무료 배포 최종 보강 R4). 서버 배포 폴더에서 실행한다. 서버 디스크를 잃어도 DB를 되살릴 수 있게 하루 한 번 S3 호환 저장소에 올린다.
# 무료 추천: 같은 Oracle 계정의 Object Storage(S3 호환 주소). 다른 S3 호환 저장소도 같은 설정으로 쓴다.
#   ./backup-offsite.sh            백업 만들기 → 읽어 보기(pg_restore --list) → 올리기 → 올린 파일 크기·해시 대조 → KEEP_DAYS 넘은 원격 백업 지움
#   ./backup-offsite.sh --list     원격 백업 목록
#   ./backup-offsite.sh --fetch <이름>   원격 백업 하나를 backups/로 받기(복원은 docs/DEPLOYMENT.md 복구 절차)
# 설정은 .env에서만 읽는다(값을 출력하지 않음): OFFSITE_S3_ENDPOINT, OFFSITE_S3_REGION, OFFSITE_S3_BUCKET, OFFSITE_S3_ACCESS_KEY_ID,
#   OFFSITE_S3_SECRET_ACCESS_KEY, 선택 OFFSITE_PREFIX(기본 relayops-db), KEEP_DAYS(기본 7).
# 도구: 서버에 rclone이 있으면 그것을 쓰고, 없으면 rclone 공식 이미지(x86·ARM 둘 다 있음)를 그때만 띄운다.
set -euo pipefail
cd "$(dirname "$0")"
ENV_FILE=.env
COMPOSE_FILE_PATH="${COMPOSE_FILE_PATH:-compose.prod.yaml}"
DC="docker compose -f $COMPOSE_FILE_PATH --env-file $ENV_FILE"
RCLONE_IMAGE="${RCLONE_IMAGE:-rclone/rclone:1.68.2}"
val() { { grep -E "^$1=" "$ENV_FILE" || true; } | tail -1 | cut -d= -f2- | sed "s/^'//; s/'$//"; }
for key in OFFSITE_S3_ENDPOINT OFFSITE_S3_REGION OFFSITE_S3_BUCKET OFFSITE_S3_ACCESS_KEY_ID OFFSITE_S3_SECRET_ACCESS_KEY; do
  [ -n "$(val "$key")" ] || { echo "$ENV_FILE에 $key가 없다(docs/DEPLOYMENT.md 서버 밖 백업)." >&2; exit 1; }
done
PREFIX="$(val OFFSITE_PREFIX)"; PREFIX="${PREFIX:-relayops-db}"
KEEP_DAYS="$(val KEEP_DAYS)"; KEEP_DAYS="${KEEP_DAYS:-7}"
REMOTE="offsite:$(val OFFSITE_S3_BUCKET)/$PREFIX"
mkdir -p backups
# 비밀값은 환경 변수로만 넘긴다(명령줄·로그에 남지 않게 env 파일을 따로 만들고 바로 지움)
RENV=$(mktemp); trap 'rm -f "$RENV"' EXIT; chmod 600 "$RENV"
{
  echo "RCLONE_CONFIG_OFFSITE_TYPE=s3"; echo "RCLONE_CONFIG_OFFSITE_PROVIDER=Other"
  echo "RCLONE_CONFIG_OFFSITE_ENDPOINT=$(val OFFSITE_S3_ENDPOINT)"; echo "RCLONE_CONFIG_OFFSITE_REGION=$(val OFFSITE_S3_REGION)"
  echo "RCLONE_CONFIG_OFFSITE_ACCESS_KEY_ID=$(val OFFSITE_S3_ACCESS_KEY_ID)"; echo "RCLONE_CONFIG_OFFSITE_SECRET_ACCESS_KEY=$(val OFFSITE_S3_SECRET_ACCESS_KEY)"
  echo "RCLONE_CONFIG_OFFSITE_FORCE_PATH_STYLE=true"; echo "RCLONE_S3_NO_CHECK_BUCKET=true"
} > "$RENV"
# 서버에 rclone이 있으면 그것을, 없으면 공식 이미지를 그때만 띄워 쓴다. BK는 rclone이 보는 백업 폴더 경로.
if command -v rclone >/dev/null && [ "${RCLONE_USE_DOCKER:-0}" != 1 ]; then
  BK="$PWD/backups"
  rclone() { ( set -a; . "$RENV"; set +a; command rclone "$@" ); }
else
  BK=/backups
  rclone() { docker run --rm --network "${RCLONE_NETWORK:-host}" --env-file "$RENV" -v "$PWD/backups:/backups" "$RCLONE_IMAGE" "$@"; }
fi
log() { echo "$(date -u +%FT%TZ) offsite $*" | tee -a deploy-history.log; }

case "${1:-}" in
  --list) rclone lsl "$REMOTE/"; exit 0 ;;
  --fetch)
    name="${2:?받을 백업 이름}"; [[ "$name" =~ ^[A-Za-z0-9._-]+\.dump$ ]] || { echo "이름 형식이 다르다" >&2; exit 1; }
    rclone copyto "$REMOTE/$name" "$BK/$name"
    $DC exec -T postgres pg_restore --list < "backups/$name" > /dev/null && log "받음·읽어 보기 성공 $name"; exit 0 ;;
esac

name="offsite-$(date -u +%Y%m%dT%H%M%SZ).dump"
$DC exec -T postgres pg_dump -U relayops -d relayops -Fc > "backups/$name"
$DC exec -T postgres pg_restore --list < "backups/$name" > /dev/null || { log "백업 읽어 보기 실패 $name(올리지 않음)"; exit 1; }
rclone copyto "$BK/$name" "$REMOTE/$name"
local_size=$(stat -c %s "backups/$name")
remote_size=$(rclone size --json "$REMOTE/$name" | python3 -c "import json,sys;print(json.load(sys.stdin)['bytes'])")
[ "$local_size" = "$remote_size" ] || { log "올린 크기 불일치 $name($local_size≠$remote_size)"; exit 1; }
# 내용 대조: 올린 것을 다시 내려받아 해시를 비교한다(S3 ETag는 큰 파일에서 내용 해시가 아니어서 쓰지 않음)
[ "$(rclone cat "$REMOTE/$name" 2>/dev/null | sha256sum | cut -d' ' -f1)" = "$(sha256sum "backups/$name" | cut -d' ' -f1)" ] \
  || { log "올린 내용 대조 실패 $name"; exit 1; }
rclone delete "$REMOTE/" --min-age "${KEEP_DAYS}d" --include "offsite-*.dump"
# 서버 안 사본은 최근 2개만 둔다(서버 디스크를 아끼고, 원격이 정본)
ls -1t backups/offsite-*.dump 2>/dev/null | tail -n +3 | xargs -r rm -f
log "올림·대조 성공 $name ($local_size bytes), ${KEEP_DAYS}일 넘은 원격 백업 정리"
