#!/bin/bash
# S6 D6 다시 재기(무료 배포 최종 보강 R2): 흐름을 켠 뒤에 유효 대상이 생기는 장면에서 실제 FAKE 발송·오류·재시도를 잰다.
# 합성 DB(relayops-s6-db, d1.sh로 고객 N명·상태 실행까지 끝낸 것)와 별도 백엔드(18083)만 쓴다. 실제 대행사·고객에게 보내지 않는다(FAKE 대행사 기록만).
# 업무 시계: 기동 설정 relayops.crm.synthetic.business-clock-offset(crm-synthetic 전용, 바꾸는 주소 없음)으로 정한다.
#   1) 차이 0으로 띄워 흐름을 켠다(켠 시각 T0 = 실제 시각).
#   2) 새 상품 S6-R2를 고객마다 한 번 산 것으로 넣는다(1단계 = 다음 날 10:00 KST > T0, 기존 규칙 그대로 주기 30일 - 3일).
#   3) 업무 시각이 1단계 + 1시간이 되도록 차이를 정해 다시 띄우고, 오늘 상태 실행 → 흐름 하루 실행(진입·발송) → 발송 스캔(재시도·대사)을 돌린다.
#   4) 업무 시각을 2단계 + 1시간으로 옮겨 다시 상태 실행 → 흐름 실행(2단계 발송).
# 사용: d6r.sh <증거 폴더>   환경: PER_MINUTE(시험 한도, 기본 6000 = 초당 100), WORKERS(스캔 일꾼, 기본 4), DRAIN_SECONDS(스캔 기다림, 기본 1500)
set -euo pipefail
OUT="${1:?증거 폴더}"; mkdir -p "$OUT"
HERE="$(cd "$(dirname "$0")" && pwd)"
JAR=${JAR:-$(ls /home/user/relayops/apps/backend/build/libs/relayops-backend-*.jar | head -1)}
PSQL="docker exec -i relayops-s6-db psql -U relayops -d relayops -v ON_ERROR_STOP=1"
B=http://127.0.0.1:18083
PER_MINUTE=${PER_MINUTE:-6000}; WORKERS=${WORKERS:-4}; DRAIN_SECONDS=${DRAIN_SECONDS:-1500}

start() { # start <업무 시계 차이(ISO-8601, 예 PT0S)> <로그 이름>
  fuser -k 18083/tcp >/dev/null 2>&1 || true; sleep 2
  (nohup /usr/lib/jvm/java-17-openjdk-amd64/bin/java -Xmx2g -jar "$JAR" --spring.profiles.active=f0,crm,crm-synthetic \
    --relayops.crm.synthetic.acknowledged=true --relayops.ai.base-url=http://127.0.0.1:18999 --relayops.ai.service-token=s6-local-token-0000001 \
    --relayops.crm.synthetic.business-clock-offset="$1" --relayops.crm.flow-dispatch.scan-enabled=true \
    --relayops.crm.flow-dispatch.per-company-per-minute=$PER_MINUTE --relayops.crm.flow-dispatch.workers=$WORKERS \
    --spring.datasource.url=jdbc:postgresql://127.0.0.1:55440/relayops --spring.datasource.username=relayops --spring.datasource.password=s6-synthetic-only \
    --spring.datasource.hikari.maximum-pool-size=20 --server.port=18083 > "$OUT/backend-$2.log" 2>&1 &)
  for i in $(seq 1 120); do [ "$(curl -s -o /dev/null -w '%{http_code}' $B/actuator/health || true)" = 200 ] && break; sleep 1; done
  PID=$(fuser 18083/tcp 2>/dev/null | awk '{print $1}')
  # 백엔드의 바깥 연결 기록(1초마다): 원격 주소가 DB(127.0.0.1:55440)·로컬 AI 주소 말고 있으면 외부 호출이다
  ( while kill -0 $PID 2>/dev/null; do python3 -I "$HERE/netsample.py" "$PID" || true; sleep 1; done ) \
    > "$OUT/net-$2.txt" 2>/dev/null &
}
login() { # login <이메일> <쿠키>
  rm -f "$2"; local t; t=$(curl -s -c "$2" -b "$2" $B/api/console/auth/csrf | python3 -c "import json,sys;print(json.load(sys.stdin)['token'])")
  curl -s -o /dev/null -c "$2" -b "$2" -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $t" -d "{\"email\":\"$1\",\"password\":\"f0-synthetic-Passw0rd!\"}" $B/api/console/auth/login
}
tok() { curl -s -c "$1" -b "$1" $B/api/console/auth/csrf | python3 -c "import json,sys;print(json.load(sys.stdin)['token'])"; }
post() { # post <쿠키> <경로> [본문] → 결과 파일 이름은 호출자가 정함. 202(접수)면 끝날 때까지 상태 주소를 본 뒤 끝난 상태를 낸다
  local f; f=$(mktemp)
  curl -s -m 7200 -c "$1" -b "$1" -X POST -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $(tok "$1")" ${3:+-d "$3"} "$B$2" > "$f"
  "$HERE/wait-run.sh" "$1" "$B" "$f"; cat "$f"; rm -f "$f"
}
runs() { # runs <단계 이름>: 상태 실행 → 흐름 실행(같은 순간 하나 더 보내 동시 실행 거절 확인)
  local A="$OUT/cookie-admin"; login f0-admin@f0.relayops.test "$A"
  local t0 t1; t0=$(date +%s.%N); post "$A" /api/console/crm/state-runs > "$OUT/state-$1.json"; t1=$(date +%s.%N)
  echo "$1 state_run_seconds=$(echo "$t1 - $t0" | bc) $(cut -c1-300 "$OUT/state-$1.json")" >> "$OUT/env.txt"
  local A2="$OUT/cookie-admin2"; login f0-admin@f0.relayops.test "$A2"
  t0=$(date +%s.%N)
  post "$A" /api/console/crm/flow-evaluation-runs > "$OUT/flow-$1.json" & local F=$!
  sleep 2; post "$A2" /api/console/crm/flow-evaluation-runs > "$OUT/flow-$1-concurrent.json"
  wait $F; t1=$(date +%s.%N)
  echo "$1 flow_run_seconds=$(echo "$t1 - $t0" | bc) $(cut -c1-300 "$OUT/flow-$1.json") concurrent=$(cut -c1-200 "$OUT/flow-$1-concurrent.json")" >> "$OUT/env.txt"
}
counts() { # counts <단계 이름>
  $PSQL -At >> "$OUT/env.txt" <<SQL
SELECT id AS org FROM organizations WHERE name = 'F0 시험 회사 A' \gset
SELECT '$1 enrollments='||count(*)||' treatment='||count(*) FILTER (WHERE experiment_group = 'TREATMENT')||' control='||count(*) FILTER (WHERE experiment_group = 'CONTROL')
  ||' status '||(SELECT string_agg(status||'='||n, ' ' ORDER BY status) FROM (SELECT status, count(*) n FROM crm_flow_enrollments WHERE organization_id = :org GROUP BY 1) x)
  FROM crm_flow_enrollments WHERE organization_id = :org;
SELECT '$1 attempts '||coalesce(string_agg(step||':'||status||coalesce('('||reason||')','')||'='||n, ' ' ORDER BY step, status, reason), '-')
  FROM (SELECT step, status, reason, count(*) n FROM crm_message_attempts WHERE organization_id = :org AND enrollment_id IS NOT NULL GROUP BY 1,2,3) s;
SELECT '$1 calls='||count(*)||' responses '||coalesce((SELECT string_agg(response||'='||n, ' ' ORDER BY response) FROM (SELECT response, count(*) n FROM crm_fake_channel_requests WHERE organization_id = :org GROUP BY 1) r), '-')
  ||' accepts='||(SELECT count(*) FROM crm_fake_channel_accepts WHERE organization_id = :org)
  ||' keys_called='||count(DISTINCT idempotency_key)||' max_accepts_per_key='||coalesce((SELECT max(n) FROM (SELECT count(*) n FROM crm_fake_channel_accepts WHERE organization_id = :org GROUP BY idempotency_key) a), 0)
  FROM crm_fake_channel_requests WHERE organization_id = :org;
SELECT '$1 retries_scheduled='||count(*) FILTER (WHERE status = 'SCHEDULED' AND attempts > 0)||' unknown='||count(*) FILTER (WHERE status = 'UNKNOWN')
  ||' attempts_sum='||coalesce(sum(attempts), 0)||' duplicate_keys='||(count(*) - count(DISTINCT idempotency_key))
  FROM crm_message_attempts WHERE organization_id = :org AND enrollment_id IS NOT NULL;
-- 초당 호출 수(업무 시각 기준 초 단위 묶음): 최대·중앙·전체 평균
SELECT '$1 tps max='||coalesce(max(n),0)||' p50='||coalesce(percentile_disc(0.5) WITHIN GROUP (ORDER BY n),0)||' seconds_with_calls='||count(*)
  ||' avg_over_span='||coalesce(round((sum(n) / greatest(extract(epoch FROM max(sec) - min(sec)) + 1, 1))::numeric, 1), 0)
  FROM (SELECT date_trunc('second', called_at) sec, count(*) n FROM crm_fake_channel_requests WHERE organization_id = :org GROUP BY 1) t;
-- 동의 없는 고객에게 접수(ACCEPTED·UNKNOWN)된 발송, 대조군 발송
SELECT '$1 sent_without_consent='||count(*) FROM crm_message_attempts m
WHERE m.organization_id = :org AND m.enrollment_id IS NOT NULL AND m.status IN ('ACCEPTED','UNKNOWN') AND COALESCE((SELECT e.status FROM crm_consent_events e
  WHERE e.organization_id = m.organization_id AND e.customer_id = m.customer_id ORDER BY e.source_occurred_at DESC, (e.status = 'REVOKED') DESC LIMIT 1), 'UNKNOWN') <> 'GRANTED';
SELECT '$1 control_with_attempts='||count(*) FROM crm_message_attempts m JOIN crm_flow_enrollments e ON e.id = m.enrollment_id WHERE e.experiment_group = 'CONTROL';
SQL
}

echo "head=$(git -C /home/user/relayops rev-parse HEAD) jar_sha256=$(sha256sum "$JAR" | cut -c1-16) per_minute=$PER_MINUTE workers=$WORKERS" > "$OUT/env.txt"
# 1) 흐름 켜기(업무 시계 차이 0 = 실제 시각)
start PT0S enable
M="$OUT/cookie-marketer"; login f0-marketer@f0.relayops.test "$M"
post "$M" /api/console/flows/CONSUMABLE_REORDER_V1/enable '{"reason":"S6 D6 다시 재기(R2) 합성"}' > "$OUT/enable.json"
T0=$(python3 -c "import json;print(json.load(open('$OUT/enable.json'))['activated_at'])"); echo "activated_at=$T0" >> "$OUT/env.txt"

# 2) 합성 구매·동의·FAKE 응답 지정. 1단계 = (켠 날 KST + 1일) 10:00, 2단계 = 그 3일 뒤
STEP1=$(python3 - "$T0" <<'PY'
import sys, datetime, zoneinfo
t0 = datetime.datetime.fromisoformat(sys.argv[1].replace('Z', '+00:00'))
kst = zoneinfo.ZoneInfo('Asia/Seoul'); d = t0.astimezone(kst).date() + datetime.timedelta(days=1)
print(datetime.datetime.combine(d, datetime.time(10, 0), kst).isoformat())
PY
)
echo "step1_at=$STEP1" >> "$OUT/env.txt"
$PSQL -At -v step1="$STEP1" > "$OUT/setup.txt" <<'SQL'
SELECT id AS org FROM organizations WHERE name = 'F0 시험 회사 A' \gset
SELECT id AS admin FROM users WHERE email_normalized = 'f0-admin@f0.relayops.test' \gset
-- 기존 S6 상품 주기는 끈다(새 상품 하나만 대상이 되게, 새 판으로 남김)
INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by)
SELECT :org, p.id, (SELECT max(version) FROM crm_product_cycles c WHERE c.organization_id = :org AND c.product_id = p.id) + 1, FALSE, 30, 'R2 측정: 새 상품만', :admin
FROM products p WHERE p.organization_id = :org AND p.sku LIKE 'S6-%' AND p.sku <> 'S6-R2'
  AND (SELECT c.enabled FROM crm_product_cycles c WHERE c.organization_id = :org AND c.product_id = p.id ORDER BY c.version DESC LIMIT 1) AND EXISTS (SELECT 1 FROM crm_product_cycles c WHERE c.organization_id = :org AND c.product_id = p.id);
INSERT INTO products(organization_id, sku, name, category) SELECT :org, 'S6-R2', 'R2 합성 소모품', 'HOME_APPLIANCE'
WHERE NOT EXISTS (SELECT 1 FROM products WHERE organization_id = :org AND sku = 'S6-R2');
SELECT id AS product FROM products WHERE organization_id = :org AND sku = 'S6-R2' \gset
-- 새 상품 주기 30일(켜짐). 앞선 실행이 꺼 두었으면 켠 새 판을 더한다
INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by)
SELECT :org, :product, COALESCE((SELECT max(version) FROM crm_product_cycles WHERE organization_id = :org AND product_id = :product), 0) + 1, TRUE, 30, 'R2 측정', :admin
WHERE NOT COALESCE((SELECT enabled FROM crm_product_cycles WHERE organization_id = :org AND product_id = :product ORDER BY version DESC LIMIT 1), FALSE);
-- 기준 구매: 1단계 27일 전 12:00 KST(주기 30일 - 3일). 원천 사건 순번 행을 한 거래에서 오래 붙잡지 않게 1,000명씩 따로 커밋한다
-- (한 거래에 주문을 많이 넣으면 순번 갱신이 거래 크기의 제곱으로 느려지는 알려진 문제, 설계서 6부 1장 D1)
SELECT format($f$WITH o AS (INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at)
  SELECT %s, id, 's6r2-' || rn, 'PAID', 9000, %L::timestamptz - interval '27 days' + interval '2 hours'
  FROM s6_customers WHERE rn > %s AND rn <= %s AND NOT EXISTS (SELECT 1 FROM orders x WHERE x.order_number = 's6r2-' || rn) RETURNING id)
  INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id) SELECT %s, o.id, 'R2 합성 소모품', 1, 9000, %s FROM o$f$,
  :org, :'step1', g, g + 1000, :org, :product)
FROM generate_series(0, (SELECT max(rn) FROM s6_customers), 1000) g \gexec
-- 동의: 92% 동의, 3% 철회, 나머지 기록 없음. FAKE 응답: 1% 429(1회), 1% 명확한 미접수(1회), 0.3% 계속 실패, 0.5% 접수 뒤 유실(1회),
-- 0.5% 무응답(접수 안 함, 1회), 0.2% 거절. 나머지 정상 접수
INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
SELECT :org, id, 'EMAIL', 'ADVERTISING', CASE WHEN s6_rand(rn, 0, 41) < 0.92 THEN 'GRANTED' ELSE 'REVOKED' END, 'S6_R2', 's6r2-consent-' || rn,
       :'step1'::timestamptz - interval '60 days', 'synthetic:s6r2', TRUE
FROM s6_customers WHERE s6_rand(rn, 0, 41) < 0.95 ON CONFLICT DO NOTHING;
INSERT INTO crm_fake_channel_behaviors(organization_id, customer_id, behavior, fail_times, retry_after_seconds)
SELECT :org, id, b.behavior, b.fail_times, b.retry_after FROM (
  SELECT id, CASE WHEN r < 0.010 THEN 'RATE_LIMITED' WHEN r < 0.020 THEN 'FAILED_RETRYABLE' WHEN r < 0.023 THEN 'FAILED_RETRYABLE'
                  WHEN r < 0.028 THEN 'LOST_AFTER_ACCEPT' WHEN r < 0.033 THEN 'TIMEOUT' WHEN r < 0.035 THEN 'REJECTED' END AS behavior,
         CASE WHEN r < 0.020 OR (r >= 0.023 AND r < 0.033) THEN 1 END AS fail_times, CASE WHEN r < 0.010 THEN 0 END AS retry_after
  FROM (SELECT id, s6_rand(rn, 0, 42) AS r FROM s6_customers) x) b WHERE b.behavior IS NOT NULL ON CONFLICT DO NOTHING;
SELECT 'setup orders='||(SELECT count(*) FROM orders WHERE order_number LIKE 's6r2-%')||' consent_granted='||(SELECT count(*) FROM crm_consent_events WHERE source = 'S6_R2' AND status = 'GRANTED')
  ||' behaviors '||(SELECT string_agg(behavior||'='||n, ' ') FROM (SELECT behavior, count(*) n FROM crm_fake_channel_behaviors WHERE organization_id = :org GROUP BY 1) b);
SQL
grep "^setup" "$OUT/setup.txt" >> "$OUT/env.txt"
$PSQL -c "VACUUM ANALYZE" >/dev/null

# 3) 업무 시각 = 1단계 + STEP1_SHIFT_HOURS(기본 1시간, 단계 유효 48시간 안이어야 함)
offset() { python3 - "$1" <<'PY'
import sys, datetime
target = datetime.datetime.fromisoformat(sys.argv[1]); now = datetime.datetime.now(datetime.timezone.utc)
print(f"PT{int((target - now).total_seconds())}S")
PY
}
OFF1=$(offset "$(python3 -c "import datetime;print((datetime.datetime.fromisoformat('$STEP1')+datetime.timedelta(hours=${STEP1_SHIFT_HOURS:-1})).isoformat())")")
echo "step1_shift_hours=${STEP1_SHIFT_HOURS:-1}" >> "$OUT/env.txt"
echo "offset_step1=$OFF1" >> "$OUT/env.txt"
start "$OFF1" step1
runs step1; counts step1-after-run
sleep "$DRAIN_SECONDS"; counts step1-after-scan

# 4) 업무 시각 = 2단계 + 1시간(1단계 + 3일)
OFF2=$(offset "$(python3 -c "import datetime;print((datetime.datetime.fromisoformat('$STEP1')+datetime.timedelta(days=3, hours=1)).isoformat())")")
echo "offset_step2=$OFF2" >> "$OUT/env.txt"
start "$OFF2" step2
runs step2; counts step2-after-run
sleep "${DRAIN2_SECONDS:-$DRAIN_SECONDS}"; counts step2-after-scan
fuser -k 18083/tcp >/dev/null 2>&1 || true
# 바깥 연결: DB·로컬 AI·자기 자신(요청자) 말고는 없어야 한다
# 연결 표본(로컬>원격)에서 원격 주소만 모아 센다. 백엔드가 받는 쪽(로컬 18083)인 연결은 들어온 요청이라 뺀다
echo "outbound_remote_endpoints=$(cat "$OUT"/net-*.txt | tr ' ' '\n' | grep -v '^$' | grep -v ':18083>' | sed 's/.*>//; s/:[0-9]*$//' | sort | uniq -c | tr '\n' ';')" >> "$OUT/env.txt"
cat "$OUT/env.txt"
