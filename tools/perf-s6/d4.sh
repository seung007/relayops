#!/bin/bash
# S6 D4: 상태 실행 중 실행자를 강제 종료(kill -9) → 실행권(5분) 동안 다른 실행자 둘이 동시에 요청해도 시작하지 않음
# → 실행권이 끝난 뒤 두 실행자가 같은 순간 요청하면 하나만 이어받아 마지막 체크포인트 다음부터 끝냄 → 같은 입력의 끊기지 않은 실행과 같은 결과.
# 별도 합성 DB(relayops-s6-d4-db, 55443)와 실행자 두 개(18085·18086)만 쓴다. 사용: d4.sh <고객 수> <증거 폴더> [기준 해시]
set -euo pipefail
N="${1:?고객 수}"; OUT="${2:?증거 폴더}"; WANT_HASH="${3:-}"; mkdir -p "$OUT"
HERE="$(cd "$(dirname "$0")" && pwd)"
JAR=${JAR:-$(ls /home/user/relayops/apps/backend/build/libs/relayops-backend-*.jar | head -1)}
ANCHOR=${ANCHOR:-2026-10-27T01:00:00+00}
PSQL="docker exec -i relayops-s6-d4-db psql -U relayops -d relayops -v ON_ERROR_STOP=1"
JAVA=/usr/lib/jvm/java-17-openjdk-amd64/bin/java
for p in 18085 18086; do fuser -k $p/tcp 2>/dev/null || true; done
docker rm -f relayops-s6-d4-db >/dev/null 2>&1 || true; docker volume rm relayops-s6-d4-pgdata >/dev/null 2>&1 || true
docker run -d --name relayops-s6-d4-db -v relayops-s6-d4-pgdata:/var/lib/postgresql/data -e POSTGRES_DB=relayops -e POSTGRES_USER=relayops \
  -e POSTGRES_PASSWORD=s6-synthetic-only -p 55443:5432 postgres:17-alpine >/dev/null
for i in $(seq 1 60); do docker exec relayops-s6-d4-db pg_isready -U relayops >/dev/null 2>&1 && break; sleep 1; done; sleep 2
start() { # start <포트> <로그>
  (nohup $JAVA -Xmx2g -jar "$JAR" --spring.profiles.active=f0,crm,crm-synthetic --relayops.crm.synthetic.acknowledged=true \
    --relayops.ai.base-url=http://127.0.0.1:18999 --relayops.ai.service-token=s6-local-token-0000001 \
    --spring.datasource.url=jdbc:postgresql://127.0.0.1:55443/relayops --spring.datasource.username=relayops --spring.datasource.password=s6-synthetic-only \
    --server.port=$1 > "$2" 2>&1 &)
  for i in $(seq 1 120); do [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$1/actuator/health || true)" = 200 ] && return 0; sleep 1; done; return 1
}
login() { # login <포트> → 쿠키 파일 경로
  local c="$OUT/cookie-$1"; rm -f "$c"
  local t; t=$(curl -s -c "$c" -b "$c" http://127.0.0.1:$1/api/console/auth/csrf | python3 -c "import json,sys;print(json.load(sys.stdin)['token'])")
  curl -s -o /dev/null -c "$c" -b "$c" -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $t" \
    -d '{"email":"f0-admin@f0.relayops.test","password":"f0-synthetic-Passw0rd!"}' http://127.0.0.1:$1/api/console/auth/login
  echo "$c"
}
run() { # run <포트> <이름>: 상태 실행 요청(응답 JSON 저장)
  local c; c=$(login "$1"); local t; t=$(curl -s -c "$c" -b "$c" http://127.0.0.1:$1/api/console/auth/csrf | python3 -c "import json,sys;print(json.load(sys.stdin)['token'])")
  curl -s -m 7200 -c "$c" -b "$c" -X POST -H "X-CSRF-TOKEN: $t" http://127.0.0.1:$1/api/console/crm/state-runs > "$OUT/run-$2.json"
  "$HERE/wait-run.sh" "$c" http://127.0.0.1:$1 "$OUT/run-$2.json"
}
job() { $PSQL -Atc "SELECT status||' processed='||processed_count||' last='||coalesce(cursor->>'lastCustomerId','-')||' lease_until='||coalesce(lease_until::text,'-')||' attempts='||(SELECT count(*) FROM job_attempts a WHERE a.job_run_id=j.id)
  FROM job_runs j WHERE job_key = 'crm.customer-state' ORDER BY id DESC LIMIT 1"; }

start 18085 "$OUT/backend-a.log"
$PSQL -v customers=$N -v seed=0.42 -v chunk=100 -v anchor="$ANCHOR" < "$HERE/seed.sql" > "$OUT/seed.txt" 2>&1
$PSQL -c "VACUUM ANALYZE" >/dev/null
echo "customers=$N anchor=$ANCHOR jar_sha256=$(sha256sum "$JAR" | cut -c1-16)" | tee "$OUT/env.txt"

# 1) 실행 A 시작 → 절반쯤 처리했을 때 강제 종료
run 18085 a-first & RUNA=$!
until [ "$($PSQL -Atc "SELECT coalesce(max(processed_count),0) FROM job_runs WHERE job_key = 'crm.customer-state'")" -ge $((N / 2)) ]; do sleep 1; done
PID_A=$(fuser 18085/tcp 2>/dev/null | awk '{print $1}'); kill -9 "$PID_A"; wait $RUNA 2>/dev/null || true
sleep 1; echo "killed_a at: $(job)" | tee -a "$OUT/env.txt"
rows_before=$($PSQL -Atc "SELECT count(*) FROM customer_state_values")
echo "values_written_before_kill=$rows_before published=$($PSQL -Atc "SELECT count(*) FROM crm_state_active_runs")" | tee -a "$OUT/env.txt"

# 2) 실행자 둘(A 재기동·B)이 실행권 안에서 동시에 요청 → 둘 다 시작하지 않아야 함
start 18085 "$OUT/backend-a2.log"; start 18086 "$OUT/backend-b.log"
run 18085 a2-in-lease & X=$!; run 18086 b-in-lease & Y=$!; wait $X $Y
echo "in_lease a2=$(cat "$OUT/run-a2-in-lease.json") b=$(cat "$OUT/run-b-in-lease.json") job=$(job)" | tee -a "$OUT/env.txt"

# 3) 실행권이 끝날 때까지 기다린 뒤 두 실행자가 같은 순간 요청 → 하나만 이어받음
until [ "$($PSQL -Atc "SELECT (lease_until < now())::text FROM job_runs WHERE job_key = 'crm.customer-state' ORDER BY id DESC LIMIT 1")" = true ]; do sleep 2; done
t0=$(date +%s.%N); run 18085 a2-after & X=$!; run 18086 b-after & Y=$!; wait $X $Y; t1=$(date +%s.%N)
echo "after_lease a2=$(cat "$OUT/run-a2-after.json") b=$(cat "$OUT/run-b-after.json") resume_seconds=$(echo "$t1 - $t0" | bc)" | tee -a "$OUT/env.txt"
echo "final job=$(job)" | tee -a "$OUT/env.txt"
$PSQL -Atc "SELECT 'attempts '||string_agg(attempt_no||':'||coalesce(result,'-')||'/'||coalesce(error_code,'-'), ' ' ORDER BY attempt_no) FROM job_attempts" | tee -a "$OUT/env.txt"
$PSQL -Atc "SELECT 'values='||count(*)||' distinct_customers='||count(DISTINCT customer_id)||' transitions='||(SELECT count(*) FROM customer_stage_transitions)||' transitions_distinct='||(SELECT count(DISTINCT customer_id) FROM customer_stage_transitions) FROM customer_state_values" | tee -a "$OUT/env.txt"
HASH=$($PSQL -Atc "SELECT result_hash FROM customer_state_runs ORDER BY id DESC LIMIT 1")
echo "published_hash=$HASH want=${WANT_HASH:-none} same=$([ "$HASH" = "$WANT_HASH" ] && echo yes || echo no)" | tee -a "$OUT/env.txt"
python3 -I "$HERE/verify.py" "docker exec -i relayops-s6-d4-db psql -U relayops -d relayops -v ON_ERROR_STOP=1" "F0 시험 회사 A" "$OUT/verify.json" > "$OUT/verify.txt" 2>&1
python3 -c "import json;d=json.load(open('$OUT/verify.json'));print('verify compared=%s mismatches=%s' % (d['compared'], d['mismatches']))" | tee -a "$OUT/env.txt"
for p in 18085 18086; do fuser -k $p/tcp >/dev/null 2>&1 || true; done
