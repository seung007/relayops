#!/usr/bin/env bash
# Kubernetes 확장 전용 PostgreSQL(클러스터 밖, Compose DB와 다른 볼륨). kind Docker 네트워크의 고정 주소에만 붙고 PC 포트에는 열지 않는다.
#   bash deploy/k8s/scripts/db.sh up                       # 없으면 만들고 켬(볼륨이 있으면 그 자료 그대로)
#   bash deploy/k8s/scripts/db.sh restore <덤프> <sha256>   # 새 빈 볼륨에만 복원(자료가 있으면 멈춤)
#   bash deploy/k8s/scripts/db.sh stop | start | status
. "$(dirname "$0")/lib.sh"
PG_DIGEST=postgres@sha256:266d3c257594e195b309ae9d1805e54c788f1d7b375f56bf6c367aac6c917e7b
psql_db() { docker exec "$DB_CONTAINER" psql -U relayops -d relayops -Atc "$1"; }
wait_ready() {
  for _ in $(seq 1 60); do docker exec "$DB_CONTAINER" pg_isready -U relayops -d relayops >/dev/null 2>&1 && return 0; sleep 2; done
  die "DB가 준비되지 않음"
}
up() {
  password=$(env_value RELAYOPS_DB_PASSWORD); [ -n "$password" ] || die "비밀값 없음: scripts/secrets.sh 먼저"
  if docker container inspect "$DB_CONTAINER" >/dev/null 2>&1; then
    docker start "$DB_CONTAINER" >/dev/null
  else
    ip=$(db_ip)
    docker run -d --name "$DB_CONTAINER" --network kind --ip "$ip" --restart unless-stopped \
      -e POSTGRES_DB=relayops -e POSTGRES_USER=relayops -e POSTGRES_PASSWORD="$password" \
      -v "$DB_VOLUME:/var/lib/postgresql/data" --health-cmd "pg_isready -U relayops -d relayops" --health-interval 5s \
      "$PG_IMAGE" >/dev/null || die "DB 컨테이너를 kind 네트워크 고정 주소 $ip 로 만들지 못함. kind 네트워크를 cluster-up.sh가 만들었는지 확인(다른 도구가 만든 경우 대역이 자동 할당이라 고정 주소를 거절함)"
    log "DB 컨테이너 $DB_CONTAINER($ip, 볼륨 $DB_VOLUME)"
  fi
  wait_ready
  docker image inspect -f '{{index .RepoDigests 0}}' "$PG_IMAGE" | grep -q "${PG_DIGEST#postgres@}" || log "주의: $PG_IMAGE digest가 시연 DB 덤프 때와 다름"
}
case "${1:-}" in
  up) up ;;
  restore)
    dump=${2:?덤프 경로}; sum=${3:?sha256}
    echo "$sum  $dump" | sha256sum -c - >/dev/null || die "SHA-256 불일치"
    up
    tables=$(psql_db "SELECT count(*) FROM pg_tables WHERE schemaname = 'public'")
    [ "$tables" = 0 ] || die "DB가 비어 있지 않음(표 $tables개). 덮어쓰지 않음"
    docker cp "$dump" "$DB_CONTAINER:/tmp/restore.dump"
    docker exec "$DB_CONTAINER" pg_restore -U relayops -d relayops --no-owner --exit-on-error /tmp/restore.dump
    docker exec "$DB_CONTAINER" rm -f /tmp/restore.dump
    log "복원: Flyway $(psql_db "SELECT max(version::int) FROM flyway_schema_history"), 고객 $(psql_db 'SELECT count(*) FROM customers')명"
    ;;
  stop) docker stop "$DB_CONTAINER" >/dev/null && log "DB 멈춤(볼륨 $DB_VOLUME 그대로)" ;;
  start) docker start "$DB_CONTAINER" >/dev/null && wait_ready && log "DB 켬" ;;
  status) docker ps -a --filter "name=^$DB_CONTAINER$" --format '{{.Names}} {{.Status}}'; echo "주소 $(db_ip)" ;;
  *) die "사용: db.sh up|restore <덤프> <sha256>|stop|start|status" ;;
esac
