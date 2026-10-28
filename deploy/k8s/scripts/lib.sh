#!/usr/bin/env bash
# Kubernetes 확장 공통(배포 문서 18장). 지정한 kind 클러스터·이름공간에만 적용하고, 다른 kube-context에서는 멈춘다.
set -euo pipefail
K8S_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
ROOT=$(cd "$K8S_DIR/../.." && pwd)
CLUSTER=${RELAYOPS_KIND_CLUSTER:-relayops}
CTX="kind-$CLUSTER"
NS=relayops
ENV_FILE=${RELAYOPS_K8S_ENV:-$K8S_DIR/.env}
DB_CONTAINER=relayops-k8s-postgres
DB_VOLUME=relayops-k8s-pgdata
PG_IMAGE=postgres:17-alpine
KIND=${KIND:-kind}
KUBECTL=${KUBECTL:-kubectl}

log() { printf '[k8s %s] %s\n' "$(date -u +%H:%M:%S)" "$*" >&2; }
die() { log "멈춤: $*"; exit 1; }
k() { "$KUBECTL" --context "$CTX" "$@"; }
kn() { "$KUBECTL" --context "$CTX" -n "$NS" "$@"; }

# 잘못된 클러스터에 적용하지 않는다: 이름이 정확히 kind-<클러스터>인 context가 있고 그 API 서버가 127.0.0.1일 때만
require_context() {
  "$KUBECTL" config get-contexts -o name | grep -qx "$CTX" || die "kube-context $CTX 없음(scripts/cluster-up.sh 먼저)"
  local server; server=$("$KUBECTL" config view -o jsonpath="{.clusters[?(@.name==\"$CTX\")].cluster.server}")
  case "$server" in https://127.0.0.1:*) ;; *) die "$CTX의 API 서버가 127.0.0.1이 아님($server). 다른 클러스터로 보고 멈춤";; esac
}

nodes() { "$KIND" get nodes --name "$CLUSTER"; }

# 이미지를 노드의 containerd에 넣는다(레지스트리 없음). 한 플랫폼만 넣어 Docker의 containerd 저장소에서도 같은 방식으로 동작한다.
import_image() {
  local image=$1; shift
  local targets=("$@"); [ ${#targets[@]} -gt 0 ] || mapfile -t targets < <(nodes)
  docker image inspect "$image" >/dev/null 2>&1 || die "이미지 없음: $image"
  for node in "${targets[@]}"; do
    docker save "$image" | docker exec -i "$node" ctr -n k8s.io images import --snapshotter overlayfs --platform linux/amd64 - >/dev/null
    log "이미지 $image → $node"
  done
}

# kind Docker 네트워크의 IPv4 대역과, 그 대역 끝쪽의 고정 주소(DB .x.255.10 꼴, 노드가 받는 앞쪽 주소와 겹치지 않음)
kind_subnet() { docker network inspect kind -f '{{range .IPAM.Config}}{{.Subnet}} {{end}}' | tr ' ' '\n' | grep -m1 '\.'; }
fixed_ip() { python3 -c "import ipaddress,sys; n=ipaddress.ip_network(sys.argv[1]); print(n.broadcast_address-int(sys.argv[2]))" "$(kind_subnet)" "$1"; }
db_ip() { fixed_ip 245; }
zipkin_ip() { fixed_ip 244; }

env_value() { [ -f "$ENV_FILE" ] && grep -m1 "^$1=" "$ENV_FILE" | cut -d= -f2- || true; }
