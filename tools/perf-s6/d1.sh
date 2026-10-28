#!/bin/bash
# 저장소 사본: tools/perf-s6/. 증거(원출력)는 실행할 때 준 폴더에 남는다. 설계서 6부 1장 "대용량 실측(S6)" 표의 숫자가 이 스크립트에서 나왔다.
# S6 D1: 별도 합성 DB(relayops-s6-db, 볼륨 relayops-s6-pgdata, 55440)와 별도 백엔드(18082)만 쓴다. 다른 DB·볼륨은 건드리지 않음.
#   d1.sh <고객 수> <증거 폴더>
set -euo pipefail
N="${1:?고객 수}"; OUT="${2:?증거 폴더}"; mkdir -p "$OUT"
HERE="$(cd "$(dirname "$0")" && pwd)"
JAR=${JAR:-$(ls /home/user/relayops/apps/backend/build/libs/relayops-backend-*.jar | head -1)}
PSQL="docker exec -i relayops-s6-db psql -U relayops -d relayops -v ON_ERROR_STOP=1"
fuser -k 18082/tcp 2>/dev/null || true
docker rm -f relayops-s6-db >/dev/null 2>&1 || true
docker volume rm relayops-s6-pgdata >/dev/null 2>&1 || true
docker run -d --name relayops-s6-db -v relayops-s6-pgdata:/var/lib/postgresql/data -e POSTGRES_DB=relayops -e POSTGRES_USER=relayops \
  -e POSTGRES_PASSWORD=s6-synthetic-only -p 55440:5432 postgres:17-alpine >/dev/null
for i in $(seq 1 60); do docker exec relayops-s6-db pg_isready -U relayops >/dev/null 2>&1 && break; sleep 1; done; sleep 2
{
  echo "head=$(git -C /home/user/relayops rev-parse HEAD)"; echo "jar=$JAR jar_sha256=$(sha256sum $JAR | cut -c1-16) worktree_dirty=$(git -C /home/user/relayops status --porcelain -- apps/backend/src/main | wc -l) anchor=${ANCHOR:-now}"; echo "customers_param=$N seed_chunk=${CHUNK:-1000}"
  echo "host_cpus=$(nproc) host_mem_gb=$(free -g | awk '/Mem/{print $2}')"; echo "db=$(docker exec relayops-s6-db postgres --version)"
  echo "db_settings=$(docker exec relayops-s6-db psql -U relayops -Atc "select string_agg(name||'='||setting||coalesce(unit,''), ' ') from pg_settings where name in ('shared_buffers','work_mem','max_connections')")"
  echo "java=$(/usr/lib/jvm/java-17-openjdk-amd64/bin/java -version 2>&1 | head -1)"
} > "$OUT/env.txt"
(nohup /usr/lib/jvm/java-17-openjdk-amd64/bin/java -Xmx2g -jar "$JAR" --spring.profiles.active=f0,crm,crm-synthetic \
  --relayops.crm.synthetic.acknowledged=true --relayops.ai.base-url=http://127.0.0.1:18999 --relayops.ai.service-token=s6-local-token-0000001 \
  --spring.datasource.url=jdbc:postgresql://127.0.0.1:55440/relayops --spring.datasource.username=relayops --spring.datasource.password=s6-synthetic-only \
  --server.port=18082 > "$OUT/backend.log" 2>&1 &)
for i in $(seq 1 120); do [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18082/actuator/health)" = 200 ] && break; sleep 1; done
PID=$(fuser 18082/tcp 2>/dev/null | awk '{print $1}')
echo "backend_pid=$PID" >> "$OUT/env.txt"
t0=$(date +%s.%N)
$PSQL -v customers=$N -v seed=0.42 -v chunk=${CHUNK:-1000} ${ANCHOR:+-v anchor="$ANCHOR"} < $HERE/seed.sql > "$OUT/seed.txt" 2>&1
# MESSAGES=1: 상담 목록 부하(R1)에 쓰는 합성 메시지를 함께 넣는다
[ -n "${MESSAGES:-}" ] && $PSQL < $HERE/seed_messages.sql >> "$OUT/seed.txt" 2>&1
t1=$(date +%s.%N); echo "seed_seconds=$(echo "$t1 - $t0" | bc)" >> "$OUT/env.txt"
$PSQL -Atc "select 'rows customers='||(select count(*) from customers where external_key like 's6-%')||' orders='||(select count(*) from orders where order_number like 's6-%')||' items='||(select count(*) from order_items where product_name='S6 품목')||' conversations='||(select count(*) from conversations where subject='S6 합성 상담')||' source_events='||(select count(*) from crm_source_events)||' db_size='||pg_size_pretty(pg_database_size('relayops'))" >> "$OUT/env.txt"
$PSQL -c "VACUUM ANALYZE" >/dev/null
# 운영 관리자 로그인 → 오늘 상태 실행(한 요청 안에서 끝까지)
C="$OUT/cookie"; rm -f "$C"
tok() { curl -s -c "$C" -b "$C" http://127.0.0.1:18082/api/console/auth/csrf | python3 -c "import json,sys;print(json.load(sys.stdin)['token'])"; }
curl -s -o /dev/null -c "$C" -b "$C" -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $(tok)" \
  -d '{"email":"f0-admin@f0.relayops.test","password":"f0-synthetic-Passw0rd!"}' http://127.0.0.1:18082/api/console/auth/login
# 메모리 표본(1초): 자바 RSS·DB 컨테이너 메모리
( while kill -0 $PID 2>/dev/null; do echo "$(date +%s) $(awk '/VmRSS/{print $2}' /proc/$PID/status) $(docker stats --no-stream --format '{{.MemUsage}}' relayops-s6-db | cut -d/ -f1)"; sleep 1; done ) > "$OUT/mem.txt" &
SAMPLER=$!
# 실행 중간(절반 처리)과 끝난 뒤 살아 있는 객체 분포(전체 GC 뒤): 공유 구매일(TreeSet·LocalDate)이 얼마나 차지하고 실행 뒤 놓이는지
( until [ "$($PSQL -Atc "select count(*) from customer_state_values" 2>/dev/null || echo 0)" -ge $((N/2)) ]; do sleep 1; done
  /usr/lib/jvm/java-17-openjdk-amd64/bin/jcmd $PID GC.class_histogram > "$OUT/hist-mid.txt" 2>&1 ) &
HIST=$!
# D2: 일괄 계산과 동시에 조회 부하(DURING_SECONDS가 있으면 상태 실행 요청과 같은 순간 시작)
if [ -n "${DURING_SECONDS:-}" ]; then
  ( D2_KINDS="${D2_KINDS:-}" node "$HERE/d2.mjs" http://127.0.0.1:18082 "$DURING_SECONDS" "$OUT/d2.json" > "$OUT/d2.txt" 2>&1 ) & D2PID=$!
fi
r0=$(date +%s.%N)
curl -s -m 7200 -c "$C" -b "$C" -X POST -H "X-CSRF-TOKEN: $(tok)" http://127.0.0.1:18082/api/console/crm/state-runs > "$OUT/state-run.json"
"$HERE/wait-run.sh" "$C" http://127.0.0.1:18082 "$OUT/state-run.json"  # 202 접수 뒤 끝날 때까지(측정 시간에 포함)
r1=$(date +%s.%N)
kill $SAMPLER 2>/dev/null || true
wait $HIST 2>/dev/null || true
/usr/lib/jvm/java-17-openjdk-amd64/bin/jcmd $PID GC.class_histogram > "$OUT/hist-after.txt" 2>&1 || true
for f in mid after; do echo "heap_$f $(awk '/Total/{printf "total_mb=%d", $3/1048576}' "$OUT/hist-$f.txt") $(awk '$4=="java.time.LocalDate"{printf "LocalDate=%d(%dKB) ", $2, $3/1024} $4=="java.util.TreeMap$Entry"{printf "TreeMapEntry=%d(%dKB) ", $2, $3/1024}' "$OUT/hist-$f.txt")" >> "$OUT/env.txt"; done
echo "state_run_seconds=$(echo "$r1 - $r0" | bc)" >> "$OUT/env.txt"
[ -n "${D2PID:-}" ] && { wait $D2PID || true; echo "d2 $(cat "$OUT/d2.txt")" >> "$OUT/env.txt"; }
echo "java_peak_rss_mb=$(awk '{if($2>m)m=$2}END{print int(m/1024)}' "$OUT/mem.txt")" >> "$OUT/env.txt"
grep -o 'VmHWM.*' /proc/$PID/status >> "$OUT/env.txt" || true
$PSQL -Atc "select 'published rows='||row_count||' hash='||coalesce(result_hash,'-')||' published_at='||coalesce(published_at::text,'-') from customer_state_runs order by id desc limit 1" >> "$OUT/env.txt"
python3 -I $HERE/verify.py "docker exec -i relayops-s6-db psql -U relayops -d relayops -v ON_ERROR_STOP=1" "F0 시험 회사 A" "$OUT/verify.json" > "$OUT/verify.txt" 2>&1
cat "$OUT/env.txt"; cat "$OUT/state-run.json"; echo; cat "$OUT/verify.txt"
