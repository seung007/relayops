#!/bin/bash
# 합성 데모 설정 검사(N6, 띄우지 않음): compose.prod.yaml이 
#  1) 시드 비밀번호 없이는 시작하지 않고,
#  2) 기본(f0,crm)에서는 합성 확인이 false라 Java→Python 합성 경로가 닫혀 있고,
#  3) RELAYOPS_PROFILES=f0,crm,crm-synthetic + RELAYOPS_SYNTHETIC_ACKNOWLEDGED=true면 가드 값(확인·내부 AI 이름·서비스 토큰)이 실제 backend 컨테이너에 가며
#     예약 실행·발송 스캔은 꺼지고 업무 시계 차이는 넣지 않으며, 새로 밖에 여는 포트가 없는지 본다.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"; cd "$ROOT/deploy"
E=$(mktemp); trap 'rm -f "$E" "$E".*' EXIT
base() { printf '%s\n' RELAYOPS_DB_PASSWORD=x RELAYOPS_IDENTITY_HASH_KEY=x RELAYOPS_AI_SERVICE_TOKEN=x RELAYOPS_AUTH_KEY_HASH_SECRET=x \
  RELAYOPS_VISITOR_CODE_SECRET=x BASIC_AUTH_HASH=x AI_IMAGE=a@sha256:0 BACKEND_IMAGE=b@sha256:0 WEB_IMAGE=c@sha256:0 CUSTOMER_IMAGE=d@sha256:0 "$@"; }
base RELAYOPS_PROFILES=f0,crm > "$E.noseed"
if docker compose -f compose.prod.yaml --env-file "$E.noseed" config -q 2>/dev/null; then echo "시드 비밀번호 없이 시작함"; exit 1; fi
echo "seed password required OK"
check() { # check <env 파일> <기대 profiles> <기대 acknowledged>
  docker compose -f compose.prod.yaml --env-file "$1" config --format json | python3 -c "
import json, sys
s = json.load(sys.stdin)['services']; b = s['backend']['environment']
assert b['SPRING_PROFILES_ACTIVE'] == '$2', b['SPRING_PROFILES_ACTIVE']
assert b['RELAYOPS_CRM_SYNTHETIC_ACKNOWLEDGED'] == '$3', b['RELAYOPS_CRM_SYNTHETIC_ACKNOWLEDGED']
assert b['RELAYOPS_CRM_SYNTHETIC_INTERNAL_AI_HOSTS'] == 'ai' and b['RELAYOPS_AI_BASE_URL'] == 'http://ai:8000'
assert b['RELAYOPS_CRM_SYNTHETIC_SCHEDULER_ENABLED'] == 'false' and b['RELAYOPS_CRM_FLOW_DISPATCH_SCAN_ENABLED'] == 'false'
assert 'RELAYOPS_CRM_SYNTHETIC_BUSINESS_CLOCK_OFFSET' not in b, '업무 시계 차이는 넣지 않음(값이 있으면 f0,crm이 시작 거부)'
assert b['RELAYOPS_AI_SERVICE_TOKEN'] and s['ai']['environment']['RELAYOPS_AI_INTERNAL_CREDENTIALS'].endswith('=*')
assert b['RELAYOPS_F0_SEED_PASSWORD'] == 'seed-x'
ports = {n: v.get('ports') for n, v in s.items() if v.get('ports')}
assert list(ports) == ['caddy'], ports
print('$2 OK')"
}
base RELAYOPS_F0_SEED_PASSWORD=seed-x RELAYOPS_PROFILES=f0,crm > "$E.plain"
check "$E.plain" f0,crm false
base RELAYOPS_F0_SEED_PASSWORD=seed-x RELAYOPS_PROFILES=f0,crm,crm-synthetic RELAYOPS_SYNTHETIC_ACKNOWLEDGED=true > "$E.demo"
check "$E.demo" f0,crm,crm-synthetic true
echo "합성 데모 설정 검사 통과"
