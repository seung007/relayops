#!/usr/bin/env bash
# 다시 켬: DB → 노드 → Pod 준비 확인. 같은 자료로 이어진다.
. "$(dirname "$0")/lib.sh"
docker start "$DB_CONTAINER" >/dev/null && log "DB 켬"
mapfile -t ns < <(docker ps -a --filter "label=io.x-k8s.kind.cluster=$CLUSTER" --format '{{.Names}}')
[ ${#ns[@]} -gt 0 ] || die "클러스터 $CLUSTER 노드가 없음(scripts/cluster-up.sh)"
docker start "${ns[@]}" >/dev/null && log "노드 켬: ${ns[*]}"
require_context
for _ in $(seq 1 60); do k get nodes >/dev/null 2>&1 && break; sleep 3; done
k wait --for=condition=Ready node --all --timeout=180s >/dev/null
for d in ai worker ai-worker api gateway; do kn rollout status "deploy/$d" --timeout=300s >/dev/null || log "확인 필요: $d"; done
kn get pods -o wide
