#!/bin/bash
# DB 지표용 전용 계정(relayops_monitor, pg_monitor 권한만)을 만들거나 비밀번호를 맞춘다(관측 R5). 서버 배포 폴더에서 한 번 실행한다.
#   ./observability/monitor-role.sh            .env의 OBS_PG_MONITOR_PASSWORD로 계정을 만든다(이미 있으면 비밀번호만 맞춤)
# 업무 표 읽기 권한은 주지 않는다(pg_monitor는 통계·설정 보기 권한). 비밀번호는 명령줄·로그에 남기지 않는다.
set -euo pipefail
cd "$(dirname "$0")/.."
ENV_FILE="${ENV_FILE:-.env}"
COMPOSE_FILE_PATH="${COMPOSE_FILE_PATH:-compose.prod.yaml}"
pw=$({ grep -E '^OBS_PG_MONITOR_PASSWORD=' "$ENV_FILE" || true; } | tail -1 | cut -d= -f2- | sed "s/^'//; s/'$//")
[ -n "$pw" ] || { echo "$ENV_FILE에 OBS_PG_MONITOR_PASSWORD가 없다" >&2; exit 1; }
[[ "$pw" =~ ^[A-Za-z0-9._-]{16,}$ ]] || { echo "OBS_PG_MONITOR_PASSWORD는 영숫자·._- 16자 이상으로 둔다" >&2; exit 1; }
# psql 변수로 넘겨 SQL 안에서 따옴표 처리(format %L)한다
printf '%s' "$pw" | docker compose -f "$COMPOSE_FILE_PATH" --env-file "$ENV_FILE" exec -T postgres sh -c '
  read -r PW; psql -U relayops -d relayops -v ON_ERROR_STOP=1 -q -v pw="$PW" <<SQL
SELECT format(CASE WHEN EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '"'"'relayops_monitor'"'"')
              THEN '"'"'ALTER ROLE relayops_monitor LOGIN PASSWORD %L'"'"' ELSE '"'"'CREATE ROLE relayops_monitor LOGIN PASSWORD %L'"'"' END, :'"'"'pw'"'"') \gexec
GRANT pg_monitor TO relayops_monitor;
REVOKE ALL ON SCHEMA public FROM relayops_monitor;
SQL'
echo "relayops_monitor 준비됨(pg_monitor)"
