#!/bin/bash
# 합성 시연 고객(회사 A, 실제 고객 아님)을 이 묶음의 DB에 한 번만 넣는다. tools/perf-s6/seed.sql은 함수·표를 새로 만드는 일회용이라
# 이미 넣은 DB에 다시 돌리면 실패하거나 고객이 겹친다. 그래서 넣은 흔적(s6- 고객·s6_rand 함수)이 있으면 아무것도 하지 않고 끝낸다.
#   deploy/synthetic/seed-demo.sh [고객 수, 기본 2000]
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
N="${1:-2000}"
[[ "$N" =~ ^[1-9][0-9]{0,5}$ ]] || { echo "고객 수는 1~999999" >&2; exit 2; }
# 다른 묶음(예 시연 DB 만들기)은 RELAYOPS_ENV_FILE·COMPOSE_PROJECT_NAME·RELAYOPS_COMPOSE_EXTRA(겹쳐 쓸 compose 파일)로 부른다
ENV="${RELAYOPS_ENV_FILE:-$HERE/.env}"
DC="docker compose -f $ROOT/deploy/compose.synthetic.yaml ${RELAYOPS_COMPOSE_EXTRA:+-f $RELAYOPS_COMPOSE_EXTRA} --env-file $ENV"
PSQL="$DC exec -T postgres psql -U relayops -d relayops -v ON_ERROR_STOP=1"
seeded=$($PSQL -Atc "SELECT (SELECT count(*) FROM customers c JOIN organizations o ON o.id = c.organization_id
  WHERE o.name = 'F0 시험 회사 A' AND c.external_key LIKE 's6-%') + (SELECT count(*) FROM pg_proc WHERE proname = 's6_rand')")
if [ "$seeded" != 0 ]; then echo "이미 합성 시연 고객이 있음(다시 넣지 않음)"; exit 0; fi
$PSQL -q -v customers="$N" -v seed=0.42 -v chunk=100 < "$ROOT/tools/perf-s6/seed.sql" > /dev/null
echo "합성 시연 고객 $($PSQL -Atc "SELECT count(*) FROM customers WHERE external_key LIKE 's6-%'")명 넣음"
