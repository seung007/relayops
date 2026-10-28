#!/bin/bash
# S6 D6: 고객 N명 합성 DB(relayops-s6-db, d1.sh가 만들고 상태 실행까지 끝낸 것)에서 하루 흐름 실행(선정 → 진입 → FAKE 발송).
# 실제 외부 발송 없음(FAKE_EMAIL은 DB 기록만). 발송 속도 조절(초당 건수)·공급자 429·재시도 흉내는 지금 코드에 없어 재지 않는다.
# 사용: d6.sh <증거 폴더>   (백엔드 18082가 떠 있어야 함: d1.sh 끝난 상태)
set -euo pipefail
OUT="${1:?증거 폴더}"; mkdir -p "$OUT"
PSQL="docker exec -i relayops-s6-db psql -U relayops -d relayops -v ON_ERROR_STOP=1"
B=http://127.0.0.1:18082
login() { # login <이메일> <쿠키>
  rm -f "$2"; local t; t=$(curl -s -c "$2" -b "$2" $B/api/console/auth/csrf | python3 -c "import json,sys;print(json.load(sys.stdin)['token'])")
  curl -s -o /dev/null -c "$2" -b "$2" -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $t" -d "{\"email\":\"$1\",\"password\":\"f0-synthetic-Passw0rd!\"}" $B/api/console/auth/login
}
tok() { curl -s -c "$1" -b "$1" $B/api/console/auth/csrf | python3 -c "import json,sys;print(json.load(sys.stdin)['token'])"; }

# 합성 동의(70% 동의·10% 철회·나머지 기록 없음)와 FAKE 결과 지정(1% UNKNOWN·0.5% FAILED), 상품 주기 30일(합성 DB 설정)
$PSQL -At > "$OUT/setup.txt" <<'SQL'
SELECT id AS org FROM organizations WHERE name = 'F0 시험 회사 A' \gset
SELECT id AS admin FROM users WHERE email_normalized = 'f0-admin@f0.relayops.test' \gset
INSERT INTO crm_consent_events(organization_id, customer_id, channel, purpose, status, source, source_event_id, source_occurred_at, evidence_ref, is_fake)
SELECT :org, id, 'EMAIL', 'ADVERTISING', CASE WHEN s6_rand(rn, 0, 21) < 0.7 THEN 'GRANTED' ELSE 'REVOKED' END, 'S6_SYNTHETIC', 's6-consent-' || rn,
       now() - interval '30 days', 'synthetic:s6', TRUE
FROM s6_customers WHERE s6_rand(rn, 0, 21) < 0.8;
INSERT INTO crm_fake_channel_outcomes(organization_id, customer_id, outcome)
SELECT :org, id, CASE WHEN s6_rand(rn, 0, 22) < 0.01 THEN 'UNKNOWN' ELSE 'FAILED' END FROM s6_customers WHERE s6_rand(rn, 0, 22) < 0.015;
INSERT INTO crm_product_cycles(organization_id, product_id, version, enabled, cycle_days, reason, set_by)
SELECT :org, p.id, COALESCE((SELECT max(version) FROM crm_product_cycles c WHERE c.organization_id = :org AND c.product_id = p.id), 0) + 1, TRUE, 30, 'S6 D6 합성', :admin
FROM products p WHERE p.organization_id = :org AND p.sku LIKE 'S6-%';
SELECT 'consent granted='||count(*) FILTER (WHERE status = 'GRANTED')||' revoked='||count(*) FILTER (WHERE status = 'REVOKED') FROM crm_consent_events WHERE source = 'S6_SYNTHETIC';
SQL
# 흐름 켜기(마케팅 담당자, 사유 필수)
M="$OUT/cookie-marketer"; login f0-marketer@f0.relayops.test "$M"
curl -s -o "$OUT/enable.json" -w "enable http=%{http_code}\n" -c "$M" -b "$M" -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $(tok "$M")" \
  -d '{"reason":"S6 D6 합성 측정"}' $B/api/console/flows/CONSUMABLE_REORDER_V1/enable | tee -a "$OUT/env.txt"
# 하루 흐름 실행(운영 관리자)
A="$OUT/cookie-admin"; login f0-admin@f0.relayops.test "$A"
t0=$(date +%s.%N)
curl -s -m 7200 -c "$A" -b "$A" -X POST -H "X-CSRF-TOKEN: $(tok "$A")" $B/api/console/crm/flow-evaluation-runs > "$OUT/run.json"
"$HERE/wait-run.sh" "$A" "$B" "$OUT/run.json"
t1=$(date +%s.%N)
echo "flow_run_seconds=$(echo "$t1 - $t0" | bc) $(cat "$OUT/run.json")" | tee -a "$OUT/env.txt"
$PSQL -At > "$OUT/counts.txt" <<'SQL'
SELECT id AS org FROM organizations WHERE name = 'F0 시험 회사 A' \gset
SELECT 'enrollments='||count(*)||' customers='||count(DISTINCT customer_id)||' treatment='||count(*) FILTER (WHERE experiment_group = 'TREATMENT')||' control='||count(*) FILTER (WHERE experiment_group <> 'TREATMENT') FROM crm_flow_enrollments WHERE organization_id = :org;
SELECT 'attempts '||string_agg(status||'='||n, ' ' ORDER BY status) FROM (SELECT status, count(*) n FROM crm_message_attempts WHERE organization_id = :org GROUP BY 1) s;
SELECT 'duplicate_keys='||(SELECT count(*) - count(DISTINCT idempotency_key) FROM crm_message_attempts WHERE organization_id = :org);
SELECT 'active_enrollments_per_customer_max='||coalesce(max(n),0) FROM (SELECT customer_id, count(*) n FROM crm_flow_enrollments WHERE organization_id = :org AND status IN ('ACTIVE','PAUSED') GROUP BY 1) x;
-- 동의 상태가 GRANTED가 아닌 고객에게 접수(ACCEPTED·UNKNOWN)된 FAKE 발송
SELECT 'sent_without_consent='||count(*) FROM crm_message_attempts m
WHERE m.organization_id = :org AND m.status IN ('ACCEPTED','UNKNOWN') AND COALESCE((SELECT e.status FROM crm_consent_events e WHERE e.organization_id = m.organization_id AND e.customer_id = m.customer_id
  ORDER BY e.source_occurred_at DESC, (e.status = 'REVOKED') DESC LIMIT 1), 'UNKNOWN') <> 'GRANTED';
SELECT 'channels '||string_agg(DISTINCT channel, ',') FROM crm_message_attempts WHERE organization_id = :org;
SQL
cat "$OUT/counts.txt" | tee -a "$OUT/env.txt"
echo "outbound_http_in_backend_log=$(grep -ciE 'RestClient|WebClient|HttpClient.*send|sending to provider' "$OUT/../d2-100k/backend.log" || true)" | tee -a "$OUT/env.txt"
