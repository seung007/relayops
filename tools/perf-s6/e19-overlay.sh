#!/bin/bash
# E19 상담 목록 HTTP 다시 재기(2026-10-28). 10만 측정 DB 원본 볼륨은 읽기 전용 아래층으로만 쓰고, 바뀌는 파일은 위층 폴더에만 쌓는다.
# 원본 볼륨·컨테이너는 바꾸지 않는다. 끝나면 위층만 버리면 된다(원본 파일 목록 지문을 전후로 비교).
#   1) e19-overlay.sh mount <원본 볼륨 이름> <작업 폴더>     원본 컨테이너가 멈춰 있어야 한다
#   2) e19-overlay.sh db <작업 폴더> <원본 컨테이너 이름>     같은 비밀번호로 overlay DB를 127.0.0.1:55441에 띄운다(WAL 128MB 상한)
#   3) e19-overlay.sh run <phase> <jar> <초> <초당 요청> <작업 폴더>   상담 목록만 세션 20개로 잰다(백엔드 127.0.0.1:18083, f0,crm)
#   4) e19-overlay.sh verify <원본 볼륨 이름> <작업 폴더>    원본 파일 목록 지문이 mount 때와 같은지 본다
# 한계: Postgres는 표 파일을 쓰기 모드로 열기 때문에 overlay가 읽은 표도 통째로 위층에 복사한다. 큰 표(원천 사건·상태 값)를 읽는
#       요청이나 같은 시각 상태 실행은 디스크가 넉넉할 때만 섞는다.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cmd=${1:?mount|db|run|verify}; shift
manifest() { find "$1" -type f -printf '%P %s %T@\n' | sort | sha256sum | cut -c1-16; }
case "$cmd" in
  mount)
    VOL=$1; W=$2; L=/var/lib/docker/volumes/$VOL/_data
    mkdir -p "$W/upper" "$W/work" "$W/merged"
    chown "$(stat -c '%u:%g' "$L")" "$W/upper"; chmod "$(stat -c '%a' "$L")" "$W/upper"
    echo "lower_manifest=$(manifest "$L")" > "$W/lower-manifest-before.txt"
    mount -t overlay overlay -o "lowerdir=$L,upperdir=$W/upper,workdir=$W/work" "$W/merged"
    cat "$W/lower-manifest-before.txt" ;;
  db)
    W=$1; SRC=$2
    PW=$(docker inspect "$SRC" --format '{{range .Config.Env}}{{println .}}{{end}}' | sed -n 's/^POSTGRES_PASSWORD=//p')
    docker run -d --name relayops-s6-ovl-db -v "$W/merged:/var/lib/postgresql/data" -e POSTGRES_PASSWORD="$PW" -p 127.0.0.1:55441:5432 \
      postgres:17-alpine postgres -c max_wal_size=128MB -c min_wal_size=32MB >/dev/null
    for i in $(seq 1 60); do docker exec relayops-s6-ovl-db pg_isready -U relayops >/dev/null 2>&1 && break; sleep 1; done ;;
  run)
    PHASE=$1; JAR=$2; SEC=$3; RPS=$4; W=$5; OUT=$W/$PHASE-${RPS}rps; PORT=18083; mkdir -p "$OUT"
    PW=$(docker inspect relayops-s6-ovl-db --format '{{range .Config.Env}}{{println .}}{{end}}' | sed -n 's/^POSTGRES_PASSWORD=//p')
    fuser -k $PORT/tcp 2>/dev/null || true; sleep 1
    { echo "phase=$PHASE jar=$(basename "$JAR") jar_sha256=$(sha256sum "$JAR" | cut -c1-16) seconds=$SEC rps=$RPS kinds=conversations"
      echo "host_cpus=$(nproc) host_mem_gb=$(free -g | awk '/Mem/{print $2}')"
      echo "db=$(docker exec relayops-s6-ovl-db postgres --version) settings=$(docker exec relayops-s6-ovl-db psql -U relayops -Atc "select string_agg(name||'='||setting||coalesce(unit,''), ' ') from pg_settings where name in ('shared_buffers','work_mem','max_wal_size','max_connections')")"
      echo "flyway_before=$(docker exec relayops-s6-ovl-db psql -U relayops -d relayops -Atc "select version from flyway_schema_history order by installed_rank desc limit 1")"; } > "$OUT/env.txt"
    (nohup java -Xmx2g -jar "$JAR" --spring.profiles.active=f0,crm \
      --relayops.ai.base-url=http://127.0.0.1:18999 --relayops.ai.service-token=s6-local-token-0000001 \
      --spring.datasource.url=jdbc:postgresql://127.0.0.1:55441/relayops --spring.datasource.username=relayops --spring.datasource.password="$PW" \
      --server.port=$PORT > "$OUT/backend.log" 2>&1 &)
    t0=$(date +%s)
    for i in $(seq 1 600); do [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/actuator/health)" = 200 ] && break; sleep 1; done
    echo "startup_seconds=$(( $(date +%s) - t0 ))" >> "$OUT/env.txt"
    echo "flyway_after=$(docker exec relayops-s6-ovl-db psql -U relayops -d relayops -Atc "select version from flyway_schema_history order by installed_rank desc limit 1")" >> "$OUT/env.txt"
    node "$HERE/e19-page.mjs" http://127.0.0.1:$PORT "$OUT/page.json" || echo "page_failed" >> "$OUT/env.txt"
    D2_KINDS=conversations D2_RPS=$RPS node "$HERE/d2.mjs" http://127.0.0.1:$PORT "$SEC" "$OUT/d2.json" > "$OUT/d2.txt" 2>&1 || true
    echo "upper=$(du -sh "$W/upper" | cut -f1) free=$(df -h / | awk 'NR==2{print $4}')" >> "$OUT/env.txt"
    fuser -k $PORT/tcp 2>/dev/null || true ;;
  verify)
    VOL=$1; W=$2
    echo "lower_manifest_after=$(manifest /var/lib/docker/volumes/$VOL/_data)"; cat "$W/lower-manifest-before.txt" ;;
esac
