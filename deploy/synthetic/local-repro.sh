#!/bin/bash
# 합성 환경 로컬 재현과 점검(검토 보완 v2 S5). 이미지는 이 컴퓨터에서만 만들고 어디에도 올리지 않는다. 합성 회사만, 실제 발송·결제·유료 LLM 없음.
#   deploy/synthetic/local-repro.sh up      # jar 빌드 → 이미지 빌드 → 기동 → 점검
#   deploy/synthetic/local-repro.sh check   # 떠 있는 묶음 점검만
#   deploy/synthetic/local-repro.sh down    # 이 묶음의 컨테이너만 내림(DB·정책 색인 볼륨은 남김)
#   deploy/synthetic/local-repro.sh reset   # 이 묶음의 볼륨까지 지움(확인 문구를 직접 입력해야 진행, 다른 DB·볼륨은 건드리지 않음)
#   REPRO_PREBUILT=1 …/local-repro.sh up    # relayops-*:synthetic-local 이미지를 미리 만들어 둔 경우(사내 프록시 등으로 빌드를 따로 할 때) 빌드 생략
# 비밀값은 deploy/synthetic/.env에 무작위로 한 번 만들고(저장소에 올리지 않음) 화면·로그에 찍지 않는다.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
ENV="$HERE/.env"
# 뛰다가 아메리카노 연결 값 두 개가 다 있을 때만 Java에 바깥으로 나가는 네트워크를 더한다(deploy/compose.ddaiga.yaml)
DDAIGA=""
if grep -qs '^DDAIGA_SYNC_URL=.' "$ENV" && grep -qs '^DDAIGA_SYNC_SECRET=.' "$ENV"; then DDAIGA="-f $ROOT/deploy/compose.ddaiga.yaml"; fi
DC="docker compose -f $ROOT/deploy/compose.synthetic.yaml $DDAIGA --env-file $ENV"
STAFF=http://127.0.0.1:18880
CUSTOMER=http://127.0.0.1:18881
# 합성 시드 직원 공통 비밀번호: .env에 새 값이 있으면 그 값, 없으면 검증 전용 기본값(application-f0.yml)
PASSWORD=$(grep -s '^RELAYOPS_F0_SEED_PASSWORD=' "$ENV" | cut -d= -f2-); PASSWORD="${PASSWORD:-f0-synthetic-Passw0rd!}"
pass=0; fail=0
ok() { echo "OK  $*"; pass=$((pass + 1)); }
ng() { echo "NG  $*"; fail=$((fail + 1)); }
expect() { if [ "$1" = "$2" ]; then ok "$3 ($1)"; else ng "$3 (기대 $2, 실제 $1)"; fi; }

secrets() {
  umask 077
  if [ ! -f "$ENV" ]; then
    { echo "RELAYOPS_DB_PASSWORD=$(openssl rand -hex 16)"; echo "RELAYOPS_AI_SERVICE_TOKEN=$(openssl rand -hex 24)";
      echo "RELAYOPS_VISITOR_CODE_SECRET=$(openssl rand -hex 32)"; echo "RELAYOPS_AUTH_KEY_HASH_SECRET=$(openssl rand -hex 32)"; } > "$ENV"
  fi
  # PC 공개 입구가 Vercel 화면 서버를 알아보는 값(서버 전용). 예전 .env에는 없으므로 없을 때만 덧붙인다(다른 값은 그대로)
  grep -q '^RELAYOPS_EDGE_SECRET=' "$ENV" || echo "RELAYOPS_EDGE_SECRET=$(openssl rand -hex 32)" >> "$ENV"
}

up() {
  secrets
  BUILD=--build
  if [ "${REPRO_PREBUILT:-0}" = 1 ]; then BUILD=--no-build; else (cd "$ROOT/apps/backend" && ./gradlew bootJar --no-daemon -q); fi
  $DC up -d $BUILD postgres ai backend
  wait_for backend
  # 방문자 화면이 쓸 회사 번호는 DB가 정한 값을 읽어 고객 화면 빌드 인자로 넣는다.
  org=$($DC exec -T postgres psql -U relayops -d relayops -Atc "SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'")
  grep -q '^VISITOR_ORGANIZATION_ID=' "$ENV" && sed -i "s/^VISITOR_ORGANIZATION_ID=.*/VISITOR_ORGANIZATION_ID=$org/" "$ENV" || echo "VISITOR_ORGANIZATION_ID=$org" >> "$ENV"
  if [ "${REPRO_PREBUILT:-0}" = 1 ]; then
    echo "주의: 미리 만든 고객 화면 이미지는 방문자 회사 번호 $org 로 빌드돼 있어야 한다" >&2
  fi
  $DC up -d $BUILD web customer caddy
  for _ in $(seq 1 60); do [ "$(curl -s -o /dev/null -w '%{http_code}' $STAFF/login)" = 200 ] && break; sleep 2; done
  check
}

wait_for() {
  for _ in $(seq 1 90); do
    st=$(docker inspect -f '{{.State.Health.Status}}' "$($DC ps -q "$1")" 2>/dev/null || echo missing)
    [ "$st" = healthy ] && return 0; [ "$st" = unhealthy ] && { $DC logs --tail 80 "$1"; return 1; }; sleep 2
  done
  return 1
}

check() {
  J=$(mktemp -d)
  expect "$(curl -s -o /dev/null -w '%{http_code}' $STAFF/login)" 200 "직원 입구 로그인 화면"
  expect "$(curl -s -o /dev/null -w '%{http_code}' $CUSTOMER/visitor)" 200 "고객 입구 방문자 화면"
  expect "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18880/backend/console/me)" 401 "로그인 전 본인 정보 401"
  # 직원 로그인 → 회사 → 허용 기능(헤더 신원 없이 세션만)
  c=$J/owner; curl -s -c $c -b $c $STAFF/backend/console/auth/csrf -o $J/csrf.json
  t=$(python3 -c "import json;print(json.load(open('$J/csrf.json'))['token'])")
  expect "$(curl -s -o /dev/null -w '%{http_code}' -c $c -b $c -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $t" \
    -d "{\"email\":\"f0-owner@f0.relayops.test\",\"password\":\"$PASSWORD\"}" $STAFF/backend/console/auth/login)" 200 "대표 로그인"
  curl -s -c $c -b $c $STAFF/backend/console/me -o $J/me.json
  python3 - "$J/me.json" <<'PY' && ok "본인 정보에 회사와 CRM 허용 기능" || ng "본인 정보에 회사와 CRM 허용 기능"
import json, sys
me = json.load(open(sys.argv[1]))
assert me["organization"]["name"] == "F0 시험 회사 A", me
assert {"CUSTOMER_STATE_READ", "AB_EXPERIMENT_READ", "FLOW_PERIOD_REPORT_READ"} <= set(me["capabilities"]), me["capabilities"]
PY
  expect "$(curl -s -o /dev/null -w '%{http_code}' -b $c -H 'X-Organization-Id: 999' -H 'X-Actor-Id: 1' $STAFF/backend/console/crm/kpis)" 200 "옛 신원 머리글을 무시하고 세션 회사로 응답"
  # Python: 모델 묶음 적재, 서비스 토큰 없이는 거절, DB·바깥 연결 없음
  $DC exec -T ai python -c "import json,urllib.request;print(json.dumps(json.load(urllib.request.urlopen('http://localhost:8000/health'))))" > $J/ai.json
  python3 - "$J/ai.json" "$ROOT/apps/ai/models/cstype/ACTIVE" <<'PY' && ok "Python 모델 묶음이 해시 검사를 통과해 실림" || ng "Python 모델 묶음 적재"
import json, sys
h = json.load(open(sys.argv[1]))["cstypeModel"]
assert h["loaded"] and h["version"] == open(sys.argv[2]).read().strip() and h["problem"] is None, h
PY
  code=$($DC exec -T backend sh -c "curl -s -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' -d '{}' http://ai:8000/ai/policy-search" || true)
  expect "$code" 401 "Python 내부 주소는 서비스 토큰 없으면 거절"
  $DC exec -T ai python -c "import socket;socket.create_connection(('postgres',5432),2)" >/dev/null 2>&1 && ng "Python이 DB에 닿음" || ok "Python에서 DB 이름·포트에 닿지 않음"
  $DC exec -T ai python -c "import socket;socket.create_connection(('1.1.1.1',443),3)" >/dev/null 2>&1 && ng "Python 바깥 연결" || ok "Python 바깥 연결 없음(내부 네트워크)"
  # 정책 색인(관리자): 합성 정책 하나를 넣고 Python으로 새 판을 만든다
  $DC exec -T postgres psql -U relayops -d relayops -Atc "WITH d AS (INSERT INTO policy_documents(organization_id, title) SELECT id, '합성 반품 정책' FROM organizations WHERE name = 'F0 시험 회사 A' AND NOT EXISTS (SELECT 1 FROM policy_documents WHERE title = '합성 반품 정책') RETURNING id, organization_id) INSERT INTO policy_versions(organization_id, policy_id, version, status, effective_from, body) SELECT organization_id, id, 1, 'APPROVED', now() - interval '1 day', '수령 후 7일 안에 반품을 신청할 수 있습니다.' FROM d" >/dev/null
  a=$J/admin; curl -s -c $a -b $a $STAFF/backend/console/auth/csrf -o $J/csrf2.json; t2=$(python3 -c "import json;print(json.load(open('$J/csrf2.json'))['token'])")
  curl -s -o /dev/null -c $a -b $a -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $t2" -d "{\"email\":\"f0-admin@f0.relayops.test\",\"password\":\"$PASSWORD\"}" $STAFF/backend/console/auth/login
  t2=$(curl -s -c $a -b $a $STAFF/backend/console/auth/csrf | python3 -c "import json,sys;print(json.load(sys.stdin)['token'])")
  r=$(curl -s -c $a -b $a -X POST -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $t2" -d '{}' $STAFF/backend/console/crm/policy-index/rebuild | python3 -c "import json,sys;print(json.load(sys.stdin).get('result'))")
  expect "$r" ACTIVATED "관리자 정책 색인 새 판(Java → Python, 서비스 토큰)"
  # 방문자: 고객 입구로 문의 시작(머리글 토큰), 쿠키 없음
  org=$(grep '^VISITOR_ORGANIZATION_ID=' "$ENV" | cut -d= -f2)
  expect "$(curl -s -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' -d "{\"organizationId\":\"$org\",\"subject\":\"합성 문의\",\"message\":\"배송 문의\"}" $CUSTOMER/backend/customer/visitor-conversations)" 201 "고객 입구 방문자 문의 시작"
  # 로그인 실패 제한은 실제 접속자별: 호스트에서 위조 X-Forwarded-For로 5번 틀린 뒤, 입구 컨테이너 안(다른 주소)의 정상 로그인은 막히지 않는다
  for i in 1 2 3 4 5 6; do
    x=$J/bad$i; curl -s -c $x -b $x $STAFF/backend/console/auth/csrf -o $J/c$i.json; tk=$(python3 -c "import json;print(json.load(open('$J/c$i.json'))['token'])")
    last=$(curl -s -o /dev/null -w '%{http_code}' -c $x -b $x -H 'Content-Type: application/json' -H "X-CSRF-TOKEN: $tk" -H "X-Forwarded-For: 203.0.113.$i" \
      -d "{\"email\":\"nobody$i@f0.relayops.test\",\"password\":\"wrong\"}" $STAFF/backend/console/auth/login)
  done
  expect "$last" 429 "같은 접속자는 위조 머리글을 바꿔도 6번째에 제한"
  # 다른 접속자: 입구 네트워크에 붙은 일회용 컨테이너(신뢰 프록시가 아닌 주소)에서 입구를 거쳐 정상 로그인
  other=$(docker run --rm --network relayops-synthetic_edge relayops-web:synthetic-local node -e '
    const base = "http://caddy:18880/backend/console/auth";
    (async () => {
      const r1 = await fetch(base + "/csrf"); const cookie = r1.headers.get("set-cookie").split(";")[0]; const { token } = await r1.json();
      const r2 = await fetch(base + "/login", { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-TOKEN": token, cookie },
        body: JSON.stringify({ email: "f0-agent@f0.relayops.test", password: process.argv[1] }) });
      console.log(r2.status);
    })().catch(() => console.log(0));' "$PASSWORD" || true)
  expect "$other" 200 "다른 접속자의 정상 로그인은 막히지 않음"
  rm -rf "$J"
  echo "checks=$((pass + fail)) fail=$fail"
  [ "$fail" = 0 ]
}

case "${1:-up}" in
  up) up ;;
  check) check ;;
  # 멈춤: 컨테이너만 내리고 DB·정책 색인 볼륨은 남긴다(다시 up 하면 같은 자료)
  down|stop) $DC down ;;
  # 초기화: 이 묶음의 볼륨까지 지운다. 되돌릴 수 없으므로 프로젝트 이름을 직접 입력해야 진행한다
  reset)
    # 실제 고객사(뛰다가 아메리카노) 문의가 있으면 멈추고, 저장소 밖 백업을 만든 뒤 두 번째 문구까지 받아야 지운다(설계서 2부 10장, 배포 문서 17장)
    if docker volume ls -q --filter name=relayops-synthetic_synthetic-pgdata | grep -q .; then
      $DC up -d postgres >/dev/null
      for _ in $(seq 1 60); do docker exec relayops-synthetic-postgres-1 pg_isready -U relayops -d relayops >/dev/null 2>&1 && break; sleep 2; done
      real=$(docker exec relayops-synthetic-postgres-1 psql -U relayops -d relayops -Atc \
        "SELECT CASE WHEN to_regclass('public.ddaiga_inbound_items') IS NULL THEN 0 ELSE (SELECT count(*) FROM ddaiga_inbound_items) END" 2>/dev/null || echo "?")
      case "$real" in
        ''|*[!0-9]*) echo "실제 고객사 문의가 있는지 확인하지 못해 지우지 않습니다." >&2; exit 1 ;;
      esac
      if [ "$real" -gt 0 ]; then
        echo "멈춤: 이 DB에 뛰다가 아메리카노 실제 문의가 $real 건 있습니다. 먼저 저장소 밖으로 백업합니다." >&2
        out="${RELAYOPS_BACKUP_DIR:-$HOME/RelayOps-backups}"
        case "$(cd "$(dirname "$out")" 2>/dev/null && pwd)/$(basename "$out")/" in "$ROOT"/*) echo "백업은 저장소 밖에만 남깁니다." >&2; exit 1 ;; esac
        mkdir -p "$out"; file="$out/relayops-$(date +%Y%m%d-%H%M%S).dump"
        docker exec relayops-synthetic-postgres-1 pg_dump -U relayops -d relayops -Fc -f /tmp/relayops-backup.dump \
          && docker cp relayops-synthetic-postgres-1:/tmp/relayops-backup.dump "$file" \
          && [ "$(wc -c < "$file")" -ge 1024 ] || { echo "백업 실패로 초기화를 중단합니다." >&2; exit 1; }
        docker exec relayops-synthetic-postgres-1 rm -f /tmp/relayops-backup.dump >/dev/null
        (cd "$out" && sha256sum "$(basename "$file")" > "$(basename "$file").sha256")
        echo "백업함: $file. 그래도 실제 문의까지 지우려면 DELETE-REAL-DDAIGA-INQUIRIES 을 입력:" >&2
        read -r real_answer
        [ "$real_answer" = "DELETE-REAL-DDAIGA-INQUIRIES" ] || { echo "취소(아무것도 지우지 않음)" >&2; exit 1; }
      fi
    fi
    echo "relayops-synthetic 묶음의 DB·정책 색인 볼륨을 지웁니다(되돌릴 수 없음). 진행하려면 RESET-RELAYOPS-SYNTHETIC 을 입력:" >&2
    read -r answer
    [ "$answer" = "RESET-RELAYOPS-SYNTHETIC" ] || { echo "취소" >&2; exit 1; }
    $DC down -v ;;
  *) echo "사용법: $0 up|check|down|reset" >&2; exit 2 ;;
esac
