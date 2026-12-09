#!/usr/bin/env bash
# 배포: 확정 태그 → context·이름공간 확인 → 이미지가 노드에 있는지 → 마이그레이션 게이트(Job, Flyway만) → 적용 → rollout·입구 확인 → 실패 시 복귀.
#   bash deploy/k8s/scripts/deploy.sh <태그>
# 복귀 규칙: 이번 마이그레이션이 스키마 판을 올리지 않았으면 api·worker를 이전 ReplicaSet으로 되돌린다(kubectl rollout undo).
# 판을 올렸으면 옛 코드가 새 스키마와 맞는지 이 스크립트가 알 수 없으므로 되돌리지 않고 멈춘다(사람이 판단, 배포 문서 18장).
. "$(dirname "$0")/lib.sh"
TAG=${1:?태그 필요}
# Python 이미지는 Java와 따로 바뀔 수 있다(코드가 같으면 같은 이미지). 기본은 같은 태그
AI_TAG=${AI_TAG:-$TAG}
ROLLOUT_TIMEOUT=${ROLLOUT_TIMEOUT:-240s}
require_context
k get ns "$NS" >/dev/null 2>&1 && kn get secret relayops-secrets >/dev/null 2>&1 || die "Secret 없음: scripts/secrets.sh 먼저"
docker exec "$DB_CONTAINER" pg_isready -U relayops -d relayops >/dev/null 2>&1 || die "DB가 꺼져 있음: scripts/db.sh up"
for node in $(nodes | grep -v control-plane); do
  docker exec "$node" crictl inspecti "docker.io/library/relayops-backend:$TAG" >/dev/null 2>&1 || die "$node에 relayops-backend:$TAG 없음(scripts/images.sh $TAG)"
done
for node in $(nodes | grep -v control-plane); do
  docker exec "$node" crictl inspecti "docker.io/library/relayops-ai:$AI_TAG" >/dev/null 2>&1 || die "$node에 relayops-ai:$AI_TAG 없음(scripts/images.sh $AI_TAG)"
done

psql_db() { docker exec "$DB_CONTAINER" psql -U relayops -d relayops -Atc "$1"; }
schema() { psql_db "SELECT COALESCE(max(version::int), 0) FROM flyway_schema_history WHERE success" 2>/dev/null || echo 0; }
before=$(schema)
prev_api=$(kn get deploy api -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null || true)
log "배포 시작 태그=$TAG, 지금 스키마 판=$before, 지금 api 이미지=${prev_api:-없음}"

render() {
  "$KUBECTL" kustomize "$K8S_DIR/app" | sed \
    -e "s#image: relayops-backend:local#image: relayops-backend:$TAG#" \
    -e "s#image: relayops-ai:local#image: relayops-ai:$AI_TAG#" \
    -e "s#192\.0\.2\.0/24#$(kind_subnet)#g; s#192\.0\.2\.10#$(db_ip)#g; s#192\.0\.2\.11#$(zipkin_ip)#g"
}
manifest=$(mktemp); trap 'rm -f "$manifest"' EXIT
render > "$manifest"
! grep -q "192\.0\.2\." "$manifest" || die "외부 주소를 채우지 못함"

# 1) 이름공간·정책·외부 주소·설정을 먼저 적용(마이그레이션 Job이 DB에 닿게)
python3 - "$manifest" <<'PY' | k apply -f - >/dev/null
import sys
docs = open(sys.argv[1], encoding="utf-8").read().split("\n---\n")
keep = ("kind: Namespace", "kind: NetworkPolicy", "kind: ConfigMap", "kind: Service\n", "kind: EndpointSlice")
print("\n---\n".join(d for d in docs if any(k in d for k in keep) and "type: NodePort" not in d))
PY

# 2) 마이그레이션 게이트: 같은 이미지로 Flyway만(RELAYOPS_MIGRATE_ONLY). 실패하면 아무것도 바꾸지 않고 멈춘다
job="migrate-$(printf %s "$TAG" | tr -c 'a-z0-9-' '-' | cut -c1-40)-$(date +%s)"
cat <<YAML | kn apply -f - >/dev/null
apiVersion: batch/v1
kind: Job
metadata: {name: $job, labels: {app: migrate}}
spec:
  backoffLimit: 0
  ttlSecondsAfterFinished: 3600
  template:
    metadata: {labels: {app: migrate}}
    spec:
      restartPolicy: Never
      containers:
        - name: migrate
          image: relayops-backend:$TAG
          imagePullPolicy: IfNotPresent
          envFrom: [{configMapRef: {name: relayops-config}}]
          env:
            - {name: RELAYOPS_MIGRATE_ONLY, value: "true"}
            - {name: RELAYOPS_DB_PASSWORD, valueFrom: {secretKeyRef: {name: relayops-secrets, key: RELAYOPS_DB_PASSWORD}}}
          resources: {requests: {cpu: 100m, memory: 256Mi}, limits: {memory: 768Mi}}
YAML
if ! kn wait --for=condition=complete "job/$job" --timeout=300s >/dev/null 2>&1; then
  kn logs "job/$job" --tail=30 >&2 || true
  die "마이그레이션 게이트 실패($job). 앱은 그대로"
fi
after=$(schema)
log "마이그레이션 게이트 통과: 스키마 판 $before → $after"

# 3) 적용과 rollout 확인
k apply -f "$manifest" >/dev/null
ok=1
for d in ai worker ai-worker api gateway; do
  kn rollout status "deploy/$d" --timeout="$ROLLOUT_TIMEOUT" >/dev/null 2>&1 || { log "rollout 실패: $d"; ok=0; }
done
# 4) 입구 확인: 비밀값 없이 404, 있으면 업무 API 401(로그인 전). 입구 Pod 교체 직후의 짧은 끊김을 넘기려 30초까지 다시 본다
if [ $ok = 1 ]; then
  secret=$(env_value RELAYOPS_EDGE_SECRET)
  for _ in $(seq 1 15); do
    plain=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18892/api/console/me || true)
    edged=$(curl -s -o /dev/null -w '%{http_code}' -H "X-RelayOps-Edge: $secret" http://127.0.0.1:18892/api/console/me || true)
    [ "$plain" = 404 ] && [ "$edged" = 401 ] && break
    sleep 2
  done
  [ "$plain" = 404 ] && [ "$edged" = 401 ] || { log "입구 확인 실패(비밀값 없음 $plain, 있음 $edged)"; ok=0; }
fi
if [ $ok = 1 ]; then
  log "배포 완료 태그=$TAG"
  kn get pods -o wide
  exit 0
fi
if [ "$after" != "$before" ]; then
  die "배포 실패. 이번 배포가 스키마 판을 $before → $after로 올렸으므로 자동으로 되돌리지 않음(옛 이미지가 새 스키마와 맞는지 확인 필요)"
fi
log "배포 실패 → 스키마 판이 같으므로 api·worker를 이전 판으로 되돌림"
restored=1
for d in api worker; do
  if kn rollout undo "deploy/$d" >/dev/null 2>&1; then
    kn rollout status "deploy/$d" --timeout="$ROLLOUT_TIMEOUT" >/dev/null || restored=0
  else
    log "$d: 되돌릴 이전 판이 없음(이번 배포가 같은 판이었거나 첫 배포)"; restored=0
  fi
done
[ $restored = 1 ] && log "복귀 완료: api $(kn get deploy api -o jsonpath='{.spec.template.spec.containers[0].image}')" || log "복귀를 끝내지 못함: 사람이 확인(kubectl rollout history)"
exit 1
