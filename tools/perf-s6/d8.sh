#!/bin/bash
# S6 D8: 별도 합성 DB에 실제 복원. 원본은 d1.sh가 만든 relayops-s6-db(합성)이고, 복원 대상은 새 컨테이너 relayops-s6-restore-db(55442)다.
# 다른 DB·볼륨은 건드리지 않는다. 사용: d8.sh <증거 폴더>
#   1) pg_dump -Fc(시간·크기) → 2) pg_restore --list → 3) 새 DB에 pg_restore(시간) → 4) 표별 행 수·핵심 표 내용 해시 대조
#   → 5) 원천 사건 대사(deploy.sh와 같은 쿼리) → 6) 복원 DB에 Java를 예약·작업자 끈 채로 띄워 준비 확인(쓰기 재개는 사람 판단)
set -euo pipefail
OUT="${1:?증거 폴더}"; mkdir -p "$OUT"
HERE="$(cd "$(dirname "$0")" && pwd)"
JAR=${JAR:-$(ls /home/user/relayops/apps/backend/build/libs/relayops-backend-*.jar | head -1)}
SRC="docker exec -i relayops-s6-db"
DST="docker exec -i relayops-s6-restore-db"
docker rm -f relayops-s6-restore-db >/dev/null 2>&1 || true
docker volume rm relayops-s6-restore-pgdata >/dev/null 2>&1 || true
docker run -d --name relayops-s6-restore-db -v relayops-s6-restore-pgdata:/var/lib/postgresql/data -e POSTGRES_DB=relayops -e POSTGRES_USER=relayops \
  -e POSTGRES_PASSWORD=s6-synthetic-only -p 55442:5432 postgres:17-alpine >/dev/null
for i in $(seq 1 60); do docker exec relayops-s6-restore-db pg_isready -U relayops >/dev/null 2>&1 && break; sleep 1; done; sleep 2

t0=$(date +%s.%N); $SRC pg_dump -U relayops -d relayops -Fc > "$OUT/backup.dump"; t1=$(date +%s.%N)
echo "dump_seconds=$(echo "$t1 - $t0" | bc) dump_bytes=$(stat -c %s "$OUT/backup.dump") source_db=$($SRC psql -U relayops -d relayops -Atc "select pg_size_pretty(pg_database_size('relayops'))")" | tee "$OUT/env.txt"
$DST pg_restore --list < "$OUT/backup.dump" > "$OUT/list.txt"; echo "list_entries=$(grep -vc '^;' "$OUT/list.txt")" | tee -a "$OUT/env.txt"
t0=$(date +%s.%N); $DST pg_restore -U relayops -d relayops --no-owner --exit-on-error < "$OUT/backup.dump" > "$OUT/restore.txt" 2>&1; t1=$(date +%s.%N)
echo "restore_seconds=$(echo "$t1 - $t0" | bc) restored_db=$($DST psql -U relayops -d relayops -Atc "select pg_size_pretty(pg_database_size('relayops'))")" | tee -a "$OUT/env.txt"

# 표별 행 수(공개 스키마 전체)와 핵심 표 내용 해시
counts() { $1 psql -U relayops -d relayops -At -c "SELECT string_agg(format('%s=%s', c.relname, (xpath('/row/n/text()', query_to_xml(format('SELECT count(*) AS n FROM public.%I', c.relname), false, true, '')))[1]::text), E'\n' ORDER BY c.relname)
  FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public' AND c.relkind = 'r'"; }
counts "$SRC" > "$OUT/counts-source.txt"; counts "$DST" > "$OUT/counts-restored.txt"
echo "tables=$(wc -l < "$OUT/counts-source.txt") count_diff=$(diff "$OUT/counts-source.txt" "$OUT/counts-restored.txt" | grep -c '^[<>]' || true)" | tee -a "$OUT/env.txt"
HASH_SQL="SELECT 'orders', md5(string_agg(id||'|'||customer_id||'|'||status||'|'||ordered_at, ',' ORDER BY id)) FROM orders
 UNION ALL SELECT 'crm_source_events', md5(string_agg(organization_id||'|'||input_seq||'|'||source_type||'|'||source_id||'|'||event_type||'|'||payload::text, ',' ORDER BY organization_id, input_seq)) FROM crm_source_events
 UNION ALL SELECT 'crm_tenant_cursors', md5(string_agg(organization_id||'|'||committed_input_seq, ',' ORDER BY organization_id)) FROM crm_tenant_cursors
 UNION ALL SELECT 'customer_state_values', md5(string_agg(state_run_id||'|'||customer_id||'|'||coalesce(stage,'-')||'|'||reason_code, ',' ORDER BY state_run_id, customer_id)) FROM customer_state_values
 UNION ALL SELECT 'crm_state_active_runs', md5(string_agg(organization_id||'|'||basis_date||'|'||state_run_id, ',' ORDER BY organization_id, basis_date)) FROM crm_state_active_runs
 UNION ALL SELECT 'crm_store_cycle_daily', md5(string_agg(organization_id||'|'||cycle_date||'|'||revision||'|'||cycle_days||'|'||is_active, ',' ORDER BY organization_id, cycle_date, revision)) FROM crm_store_cycle_daily
 UNION ALL SELECT 'flyway_schema_history', md5(string_agg(coalesce(version,'-')||'|'||checksum||'|'||success, ',' ORDER BY installed_rank)) FROM flyway_schema_history"
$SRC psql -U relayops -d relayops -At -F' ' -c "$HASH_SQL" | sort > "$OUT/hash-source.txt"; $DST psql -U relayops -d relayops -At -F' ' -c "$HASH_SQL" | sort > "$OUT/hash-restored.txt"
echo "hash_tables=$(wc -l < "$OUT/hash-source.txt") hash_diff=$(diff "$OUT/hash-source.txt" "$OUT/hash-restored.txt" | grep -c '^[<>]' || true)" | tee -a "$OUT/env.txt"
RECON="SELECT
   (SELECT count(*) FROM orders o WHERE NOT EXISTS (SELECT 1 FROM crm_source_events e WHERE e.organization_id = o.organization_id AND e.source_type = 'ORDER' AND e.source_id = o.id::text))
 + (SELECT count(*) FROM order_items i WHERE NOT EXISTS (SELECT 1 FROM crm_source_events e WHERE e.organization_id = i.organization_id AND e.source_type = 'ORDER_LINE' AND e.source_id = i.id::text))
 + (SELECT count(*) FROM order_returns r WHERE NOT EXISTS (SELECT 1 FROM crm_source_events e WHERE e.organization_id = r.organization_id AND e.source_type = 'RETURN' AND e.source_id = r.order_id::text))
 + (SELECT count(*) FROM (SELECT organization_id, max(input_seq) m FROM crm_source_events GROUP BY 1) e LEFT JOIN crm_tenant_cursors c USING (organization_id)
    WHERE c.committed_input_seq IS NULL OR c.committed_input_seq < e.m)"
echo "reconcile_mismatch=$($DST psql -U relayops -d relayops -Atc "$RECON")" | tee -a "$OUT/env.txt"

# 복원 DB로 Java를 예약 실행·작업자 없이 띄워 준비 확인만 한다(f0,crm). 하루 실행·발송은 사람이 대사 뒤 켠다.
fuser -k 18084/tcp 2>/dev/null || true
(nohup /usr/lib/jvm/java-17-openjdk-amd64/bin/java -Xmx2g -jar "$JAR" --spring.profiles.active=f0,crm \
  --relayops.commerce.worker-enabled=false --relayops.closure.worker-enabled=false --relayops.crm.synthetic.scheduler-enabled=false \
  --relayops.ai.base-url=http://127.0.0.1:18999 --relayops.ai.service-token=s6-local-token-0000001 \
  --spring.datasource.url=jdbc:postgresql://127.0.0.1:55442/relayops --spring.datasource.username=relayops --spring.datasource.password=s6-synthetic-only \
  --server.port=18084 > "$OUT/backend.log" 2>&1 &)
code=000; for i in $(seq 1 180); do code=$(curl -s -o /dev/null -w "%{http_code}" http://127.0.0.1:18084/actuator/health/readiness || true); [ "$code" = 200 ] && break; sleep 1; done
echo "restored_backend_readiness=$code flyway_applied_on_start=$(grep -c 'Migrating schema' "$OUT/backend.log" || true) schedulers=$(grep -c 'CrmDailyScheduler\|CancellationWorker' "$OUT/backend.log" || true)" | tee -a "$OUT/env.txt"
echo "after_start count_diff=$(counts "$DST" | diff "$OUT/counts-restored.txt" - | grep -c '^[<>]' || true)" | tee -a "$OUT/env.txt"
fuser -k 18084/tcp >/dev/null 2>&1 || true
