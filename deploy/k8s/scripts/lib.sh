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
# kind가 만드는 "kind" 네트워크는 Docker 판에 따라 IPv4 대역이 자동 할당이라 고정 주소(--ip)를 거절한다(GitHub 러너에서 확인).
# 클러스터를 만들기 전에 겹치지 않는 IPv4 대역으로 직접 만들어 두면 kind는 있는 네트워크를 그대로 쓴다. 이미 있으면 건드리지 않는다.
ensure_kind_network() {
  docker network inspect kind >/dev/null 2>&1 && return 0
  local subnet
  subnet=$(docker network ls -q | xargs -r docker network inspect -f '{{range .IPAM.Config}}{{.Subnet}} {{end}}' | python3 -c '
import ipaddress, sys
used = [ipaddress.ip_network(x) for x in sys.stdin.read().split() if "." in x]
for third in range(30, 15, -1):
    net = ipaddress.ip_network(f"172.{third}.0.0/16")
    if not any(net.overlaps(u) for u in used):
        print(net); break
')
  [ -n "$subnet" ] || die "kind 네트워크에 쓸 빈 IPv4 대역(172.16~30.0.0/16)이 없음"
  docker network create -d bridge -o com.docker.network.bridge.enable_ip_masquerade=true --subnet "$subnet" kind >/dev/null
  log "kind 네트워크를 고정 대역 $subnet 으로 만듦"
}
kind_subnet() { docker network inspect kind -f '{{range .IPAM.Config}}{{.Subnet}} {{end}}' | tr ' ' '\n' | grep -m1 '\.'; }
fixed_ip() { python3 -c "import ipaddress,sys; n=ipaddress.ip_network(sys.argv[1]); print(n.broadcast_address-int(sys.argv[2]))" "$(kind_subnet)" "$1"; }
db_ip() { fixed_ip 245; }
zipkin_ip() { fixed_ip 244; }

env_value() { [ -f "$ENV_FILE" ] && grep -m1 "^$1=" "$ENV_FILE" | cut -d= -f2- || true; }
