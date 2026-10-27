#!/bin/bash
# S6: 실제 수집 주소(POST /api/console/cdp/ingestions → CdpService.ingest)의 묶음 크기·동시 요청별 시간, 잠금 대기, 중간 실패 롤백, 입력 경계 정합성.
# 별도 합성 DB(relayops-s6-ingest-db, 볼륨 relayops-s6-ingest-pgdata, 55441)와 기본 설정(머리글 방식) 백엔드(18083)만 쓴다. 사용: ingest.sh <증거 폴더>
set -euo pipefail
OUT="${1:?증거 폴더}"; mkdir -p "$OUT"
HERE="$(cd "$(dirname "$0")" && pwd)"
JAR=${JAR:-$(ls /home/user/relayops/apps/backend/build/libs/relayops-backend-*.jar | head -1)}
PSQL="docker exec -i relayops-s6-ingest-db psql -U relayops -d relayops -v ON_ERROR_STOP=1 -At"
fuser -k 18083/tcp 2>/dev/null || true
docker rm -f relayops-s6-ingest-db >/dev/null 2>&1 || true
docker volume rm relayops-s6-ingest-pgdata >/dev/null 2>&1 || true
docker run -d --name relayops-s6-ingest-db -v relayops-s6-ingest-pgdata:/var/lib/postgresql/data -e POSTGRES_DB=relayops -e POSTGRES_USER=relayops \
  -e POSTGRES_PASSWORD=s6-synthetic-only -p 55441:5432 postgres:17-alpine >/dev/null
for i in $(seq 1 60); do docker exec relayops-s6-ingest-db pg_isready -U relayops >/dev/null 2>&1 && break; sleep 1; done; sleep 2
(nohup /usr/lib/jvm/java-17-openjdk-amd64/bin/java -Xmx2g -jar "$JAR" --relayops.ai.base-url=http://127.0.0.1:18999 \
  --spring.datasource.url=jdbc:postgresql://127.0.0.1:55441/relayops --spring.datasource.username=relayops --spring.datasource.password=s6-synthetic-only \
  --server.port=18083 > "$OUT/backend.log" 2>&1 &)
for i in $(seq 1 120); do [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18083/actuator/health)" = 200 ] && break; sleep 1; done
{ echo "head=$(git -C /home/user/relayops rev-parse HEAD) jar=$(basename $JAR) profile=default(머리글) host_cpus=$(nproc)"
  echo "db_settings=$($PSQL -c "select string_agg(name||'='||setting||coalesce(unit,''), ' ') from pg_settings where name in ('shared_buffers','work_mem','max_connections')")"; } > "$OUT/env.txt"
mapfile -t ACTORS < <($PSQL -c "SELECT m.organization_id||' '||m.user_id FROM organization_members m WHERE m.role IN ('ADMIN','MANAGER') ORDER BY m.organization_id, m.user_id" | awk '!seen[$1]++')
read -r ORG1 ACT1 <<< "${ACTORS[0]}"
# 기본 설정 시드에는 관리자 있는 회사가 하나뿐이라 다른 회사 동시 수집용 합성 회사를 하나 만든다(이 측정 DB에만).
ORG2=$($PSQL -c "INSERT INTO organizations(name) VALUES ('S6 수집 시험 회사 B') RETURNING id" | head -1); ACT2=$ACT1
$PSQL -c "INSERT INTO organization_members(organization_id, user_id, role) VALUES ($ORG2, $ACT2, 'ADMIN')" >/dev/null
echo "org1=$ORG1 actor1=$ACT1 org2=$ORG2 actor2=$ACT2" >> "$OUT/env.txt"

state() { $PSQL -c "SELECT (SELECT count(*) FROM orders WHERE organization_id=$1)||' '||(SELECT count(*) FROM crm_source_events WHERE organization_id=$1)||' '||COALESCE((SELECT committed_input_seq FROM crm_tenant_cursors WHERE organization_id=$1),0)||' '||(SELECT count(*) FROM cdp_ingestion_runs WHERE organization_id=$1)"; }
# 입력 경계 정합성: 사건 번호는 회사마다 1부터 빈틈 없이 늘어야 하고(롤백은 번호를 되돌림), 경계 b 이하 사건은 정확히 b개여야 한다.
dense() { $PSQL -c "SELECT COALESCE(max(input_seq),0)||' '||count(*)||' '||count(DISTINCT input_seq) FROM crm_source_events WHERE organization_id=$1"; }
post() { # post <org> <actor> <payload> <label>
  curl -s -o "$OUT/resp-$4.json" -w "$4 http=%{http_code} seconds=%{time_total}\n" -H 'Content-Type: application/json' \
    -H "X-Organization-Id: $1" -H "X-Actor-Id: $2" --data-binary @"$3" http://127.0.0.1:18083/api/console/cdp/ingestions; }
sampler() { # 0.2초마다 대기 이벤트와 경계 확인
  while [ -f "$OUT/.sampling" ]; do
    $PSQL -c "SELECT to_char(clock_timestamp(),'HH24:MI:SS.MS')||' waits='||COALESCE(string_agg(wait_event_type||':'||wait_event||'x'||n, ','),'-')||' boundary_check='||
      (SELECT string_agg(o||':'||b||'/'||(SELECT count(*) FROM crm_source_events e WHERE e.organization_id=o AND e.input_seq<=b), ',')
       FROM (SELECT organization_id o, committed_input_seq b FROM crm_tenant_cursors) c)
      FROM (SELECT wait_event_type, wait_event, count(*) n FROM pg_stat_activity WHERE datname='relayops' AND state='active' AND wait_event IS NOT NULL
            AND backend_type='client backend' GROUP BY 1,2) w" 2>/dev/null || true
    sleep 0.2
  done > "$OUT/samples-$1.txt"; }

echo "before org1: orders events seq runs = $(state $ORG1); dense(max count distinct)=$(dense $ORG1)" >> "$OUT/env.txt"
# 1) 묶음 크기(순차, 한 요청 = 한 트랜잭션)
for B in 100 500 1000 2000 5000 10000; do
  python3 -I $HERE/ingest_payload.py "size-$B" $B $(( (B+4)/5 )) "$OUT/p-size-$B.json"
  before=$(state $ORG1); r=$(post $ORG1 $ACT1 "$OUT/p-size-$B.json" "size-$B"); after=$(state $ORG1)
  echo "$r orders_per_batch=$B before=[$before] after=[$after] cursor_bytes=$($PSQL -c "select pg_relation_size('crm_tenant_cursors')")" | tee -a "$OUT/sizes.txt"
done
echo "after sizes org1 dense=$(dense $ORG1)" >> "$OUT/env.txt"
# 2) 동시 요청: 같은 회사 K개(각 1,000건), 다른 회사 2개
for K in 2 4; do
  for i in $(seq 1 $K); do python3 -I $HERE/ingest_payload.py "conc$K-$i" 1000 200 "$OUT/p-conc$K-$i.json"; done
  touch "$OUT/.sampling"; sampler "same$K" & SP=$!
  PIDS=(); t0=$(date +%s.%N); for i in $(seq 1 $K); do post $ORG1 $ACT1 "$OUT/p-conc$K-$i.json" "same$K-$i" > "$OUT/r-same$K-$i.txt" & PIDS+=($!); done; wait "${PIDS[@]}" || true
  t1=$(date +%s.%N); rm -f "$OUT/.sampling"; wait $SP || true
  echo "same_org K=$K wall=$(echo "$t1 - $t0" | bc) $(cat $OUT/r-same$K-*.txt | tr '\n' ' ') dense=$(dense $ORG1)" | tee -a "$OUT/concurrency.txt"
done
python3 -I $HERE/ingest_payload.py "two-a" 1000 200 "$OUT/p-two-a.json"; python3 -I $HERE/ingest_payload.py "two-b" 1000 200 "$OUT/p-two-b.json"
touch "$OUT/.sampling"; sampler "two-orgs" & SP=$!
t0=$(date +%s.%N); post $ORG1 $ACT1 "$OUT/p-two-a.json" two-a > "$OUT/r-two-a.txt" & A=$!; post $ORG2 $ACT2 "$OUT/p-two-b.json" two-b > "$OUT/r-two-b.txt" & Bp=$!; wait $A $Bp || true
t1=$(date +%s.%N); rm -f "$OUT/.sampling"; wait $SP || true
echo "two_orgs wall=$(echo "$t1 - $t0" | bc) $(cat $OUT/r-two-*.txt | tr '\n' ' ') dense1=$(dense $ORG1) dense2=$(dense $ORG2)" | tee -a "$OUT/concurrency.txt"
# 3) 중간 실패: 마지막 주문 쓰기에서 DB 오류 → 묶음 전체 롤백, 같은 묶음 키로 다시 보내면 성공
python3 -I $HERE/ingest_payload.py "fail" 1000 200 "$OUT/p-fail.json"
$PSQL -c "CREATE FUNCTION s6_fail() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN IF NEW.order_number = 'fail-o999' THEN RAISE EXCEPTION 's6 injected failure'; END IF; RETURN NEW; END \$\$;
          CREATE TRIGGER s6_fail BEFORE INSERT ON orders FOR EACH ROW EXECUTE FUNCTION s6_fail();" >/dev/null
before=$(state $ORG1); r=$(post $ORG1 $ACT1 "$OUT/p-fail.json" "fail-1"); after=$(state $ORG1)
echo "$r before=[$before] after=[$after] dense=$(dense $ORG1)" | tee -a "$OUT/rollback.txt"
$PSQL -c "DROP TRIGGER s6_fail ON orders; DROP FUNCTION s6_fail();" >/dev/null
r=$(post $ORG1 $ACT1 "$OUT/p-fail.json" "fail-retry"); echo "$r after_retry=[$(state $ORG1)] dense=$(dense $ORG1)" | tee -a "$OUT/rollback.txt"
grep -c "s6 injected failure" "$OUT/backend.log" | sed 's/^/backend_log_injected_failure_lines=/' >> "$OUT/rollback.txt"
fuser -k 18083/tcp >/dev/null 2>&1 || true
cat "$OUT/env.txt" "$OUT/sizes.txt" "$OUT/concurrency.txt" "$OUT/rollback.txt"
