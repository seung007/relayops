#!/bin/bash
# S6 D5: 큰 회사(A, 고객 N명)와 작은 회사(B, 고객 M명)의 하루 상태 실행. 같은 데이터를 두 번 만들어
#   ① B 혼자 실행  ② A를 시작하고 1초 뒤 B 실행(같은 백엔드·같은 DB)
# 의 B 완료 시간과 회사 격리(B 결과에 A 고객 없음, 두 회사 결과 각각 정답 대조)를 비교한다. 공정성 목표는 정하지 않았으므로 숫자만 기록한다.
# 별도 합성 DB(relayops-s6-d5-db, 55444)와 백엔드(18087)만 쓴다. 사용: d5.sh <A 고객 수> <B 고객 수> <증거 폴더>
set -euo pipefail
N="${1:?A 고객 수}"; M="${2:?B 고객 수}"; OUT="${3:?증거 폴더}"; mkdir -p "$OUT"
HERE="$(cd "$(dirname "$0")" && pwd)"
JAR=${JAR:-$(ls /home/user/relayops/apps/backend/build/libs/relayops-backend-*.jar | head -1)}
ANCHOR=${ANCHOR:-2026-10-27T01:00:00+00}
PSQL="docker exec -i relayops-s6-d5-db psql -U relayops -d relayops -v ON_ERROR_STOP=1"
B=http://127.0.0.1:18087

prepare() {
  fuser -k 18087/tcp 2>/dev/null || true
  docker rm -f relayops-s6-d5-db >/dev/null 2>&1 || true; docker volume rm relayops-s6-d5-pgdata >/dev/null 2>&1 || true
  docker run -d --name relayops-s6-d5-db -v relayops-s6-d5-pgdata:/var/lib/postgresql/data -e POSTGRES_DB=relayops -e POSTGRES_USER=relayops \
    -e POSTGRES_PASSWORD=s6-synthetic-only -p 55444:5432 postgres:17-alpine >/dev/null
  for i in $(seq 1 60); do docker exec relayops-s6-d5-db pg_isready -U relayops >/dev/null 2>&1 && break; sleep 1; done; sleep 2
  (nohup /usr/lib/jvm/java-17-openjdk-amd64/bin/java -Xmx2g -jar "$JAR" --spring.profiles.active=f0,crm,crm-synthetic --relayops.crm.synthetic.acknowledged=true \
    --relayops.ai.base-url=http://127.0.0.1:18999 --relayops.ai.service-token=s6-local-token-0000001 \
    --spring.datasource.url=jdbc:postgresql://127.0.0.1:55444/relayops --spring.datasource.username=relayops --spring.datasource.password=s6-synthetic-only \
    --server.port=18087 > "$OUT/backend-$1.log" 2>&1 &)
  for i in $(seq 1 120); do [ "$(curl -s -o /dev/null -w '%{http_code}' $B/actuator/health || true)" = 200 ] && break; sleep 1; done
  $PSQL -v customers=$N -v seed=0.42 -v chunk=100 -v anchor="$ANCHOR" < "$HERE/seed.sql" > "$OUT/seed-$1.txt" 2>&1
  # 작은 회사 B: 같은 생성 규칙(해시 고정값)으로 고객 M명. 측정 DB에서만 운영 관리자를 B에도 소속시킨다(상태 실행은 운영 관리자만).
  $PSQL -v m=$M -v anchor="$ANCHOR" >> "$OUT/seed-$1.txt" 2>&1 <<'SQL'
SELECT id AS b_org FROM organizations WHERE name = 'F0 시험 회사 B' \gset
INSERT INTO organization_members(organization_id, user_id, role)
SELECT :b_org, id, 'ADMIN' FROM users WHERE email_normalized = 'f0-admin@f0.relayops.test' ON CONFLICT DO NOTHING;
WITH c AS (INSERT INTO customers(organization_id, external_key, name) SELECT :b_org, 's6b-' || g, 'S6 작은 회사 고객' FROM generate_series(1, :m) g RETURNING id, external_key)
INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at)
SELECT :b_org, c.id, 's6b-' || substr(c.external_key, 5) || '-' || k, 'PAID', 9000,
       :'anchor'::timestamptz - make_interval(secs => floor(s6_rand(substr(c.external_key, 5)::bigint, k, 13) * 730 * 86400))
FROM c CROSS JOIN LATERAL generate_series(1, 1 + floor(s6_rand(substr(c.external_key, 5)::bigint, 0, 11) * 12)::int) k;
SQL
  $PSQL -c "VACUUM ANALYZE" >/dev/null
}
run_org() { # run_org <회사 이름> <결과 이름>: 운영 관리자로 로그인해 회사를 고르고 상태 실행, 걸린 시간 기록
  local c="$OUT/cookie-$2"; rm -f "$c"
  tok() { curl -s -c "$c" -b "$c" $B/api/console/auth/csrf | python3 -c "import json,sys;print(json.load(sys.stdin)['token'])"; }
  local org; org=$(curl -s -c "$c" -b "$c" -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $(tok)" \
    -d '{"email":"f0-admin@f0.relayops.test","password":"f0-synthetic-Passw0rd!"}' $B/api/console/auth/login \
    | python3 -c "import json,sys;print([o['id'] for o in json.load(sys.stdin)['organizations'] if o['name']==sys.argv[1]][0])" "$1")
  curl -s -o /dev/null -c "$c" -b "$c" -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $(tok)" -d "{\"organizationId\":\"$org\"}" $B/api/console/auth/organization
  local t0 t1; t0=$(date +%s.%N)
  curl -s -m 7200 -c "$c" -b "$c" -X POST -H "X-CSRF-TOKEN: $(tok)" $B/api/console/crm/state-runs > "$OUT/run-$2.json"
  "$HERE/wait-run.sh" "$c" "$B" "$OUT/run-$2.json"
  t1=$(date +%s.%N); echo "$2 seconds=$(echo "$t1 - $t0" | bc) $(cat "$OUT/run-$2.json")" >> "$OUT/env.txt"
}
check() { # 두 회사 결과의 격리와 정답 대조
  $PSQL -Atc "SELECT '$1 isolation: '||string_agg(o.name||' values='||(SELECT count(*) FROM customer_state_values v WHERE v.state_run_id = r.id)||
      ' foreign='||(SELECT count(*) FROM customer_state_values v JOIN customers c ON c.id = v.customer_id WHERE v.state_run_id = r.id AND c.organization_id <> r.organization_id), '; ')
    FROM customer_state_runs r JOIN organizations o ON o.id = r.organization_id" >> "$OUT/env.txt"
  for org in "F0 시험 회사 A" "F0 시험 회사 B"; do
    python3 -I "$HERE/verify.py" "docker exec -i relayops-s6-d5-db psql -U relayops -d relayops -v ON_ERROR_STOP=1" "$org" "$OUT/verify-$1-${org: -1}.json" > /dev/null 2>&1 || true
  done
}
echo "A=$N B=$M anchor=$ANCHOR jar_sha256=$(sha256sum "$JAR" | cut -c1-16)" > "$OUT/env.txt"
prepare alone; run_org "F0 시험 회사 B" b-alone; check alone
prepare together
run_org "F0 시험 회사 A" a-together & A=$!; sleep 1; run_org "F0 시험 회사 B" b-together; wait $A; check together
fuser -k 18087/tcp >/dev/null 2>&1 || true
cat "$OUT/env.txt"
