#!/bin/bash
# 후속 ⑥ 합성 시험 DB와 백엔드를 새로 만든다. 별도 컨테이너 relayops-fu-e2e-db(포트 55434)만 쓰고 다른 DB·볼륨은 건드리지 않는다.
# 먼저: apps/backend에서 ./gradlew bootJar, apps/ai에서 로컬 Python(아래 README) 실행.
set -e
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$(cd "$HERE/../../.." && pwd); OUT=${1:-/tmp/relayops-fu-e2e}; mkdir -p "$OUT"
TOKEN=${RELAYOPS_E2E_SERVICE_TOKEN:-fu-e2e-local-service-token-0001}
fuser -k 18081/tcp 2>/dev/null || true; sleep 2
docker rm -f relayops-fu-e2e-db >/dev/null 2>&1 || true
docker run -d --name relayops-fu-e2e-db -e POSTGRES_DB=relayops -e POSTGRES_USER=relayops -e POSTGRES_PASSWORD=fu-synthetic-only -p 55434:5432 postgres:17-alpine >/dev/null
for i in $(seq 1 30); do docker exec relayops-fu-e2e-db pg_isready -U relayops >/dev/null 2>&1 && break; sleep 1; done; sleep 1
# 출력 방향을 묶음 전체에 건다(백그라운드 묶음이 이 스크립트의 표준 출력을 잡고 있지 않게)
(cd "$ROOT/apps/backend" && exec nohup java -jar build/libs/relayops-backend-0.1.0-SNAPSHOT.jar --spring.profiles.active=f0,crm,crm-synthetic \
  --relayops.crm.synthetic.acknowledged=true --relayops.ai.base-url=http://127.0.0.1:18000 --relayops.ai.service-token=$TOKEN \
  --spring.datasource.url=jdbc:postgresql://127.0.0.1:55434/relayops --spring.datasource.username=relayops --spring.datasource.password=fu-synthetic-only \
  --server.port=18081) > "$OUT/backend.log" 2>&1 &
for i in $(seq 1 90); do c=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18081/actuator/health || true); [ "$c" = 200 ] && break; sleep 1; done
docker cp "$HERE/seed.sql" relayops-fu-e2e-db:/tmp/seed.sql
docker exec relayops-fu-e2e-db psql -U relayops -d relayops -v ON_ERROR_STOP=1 -f /tmp/seed.sql 2>&1 | grep NOTICE
echo "backend=$c"
