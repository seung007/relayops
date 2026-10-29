#!/usr/bin/env bash
# 클러스터 준비: kind 클러스터(없을 때만 만듦) → NetworkPolicy 강제 컨트롤러 → metrics-server. 이미 있으면 덮어쓰지 않는다.
#   bash deploy/k8s/scripts/cluster-up.sh
# RELAYOPS_KIND_NO_NEGATIVE_OOM=1: CAP_SYS_RESOURCE가 없는 환경(이 저장소의 검증 환경)에서만. 음수 oom_score_adj를 0으로 바꾸는 runc 감싸개를 노드에 넣는다.
. "$(dirname "$0")/lib.sh"
command -v "$KIND" >/dev/null || die "kind 없음(배포 문서 18장의 고정 판 v0.27.0)"
command -v "$KUBECTL" >/dev/null || die "kubectl 없음"
if "$KIND" get clusters | grep -qx "$CLUSTER"; then
  log "클러스터 $CLUSTER 이미 있음(그대로 씀)"
else
  config="$K8S_DIR/kind/cluster.yaml"
  if [ "${RELAYOPS_KIND_NO_NEGATIVE_OOM:-0}" = 1 ]; then
    config=$(mktemp); trap 'rm -f "$config"' EXIT
    python3 - "$K8S_DIR/kind/cluster.yaml" "$K8S_DIR/kind/runc-no-negative-oom.sh" > "$config" <<'PY'
import sys
src, wrapper = sys.argv[1], sys.argv[2]
out = []
for line in open(src, encoding="utf-8"):
    out.append(line.rstrip("\n"))
    if line.strip().startswith("image: kindest/node"):
        out.append(f"    extraMounts: [{{hostPath: {wrapper}, containerPath: /usr/local/sbin/runc-nooom, readOnly: true}}]")
out.append("containerdConfigPatches:")
out.append("  - |-")
out.append('    [plugins."io.containerd.grpc.v1.cri".containerd.runtimes.runc.options]')
out.append('      BinaryName = "/usr/local/sbin/runc-nooom"')
print("\n".join(out))
PY
    log "검증 환경용 runc 감싸개를 씀(음수 oom_score_adj → 0)"
  fi
  ensure_kind_network
  "$KIND" create cluster --config "$config" --wait 240s
fi
require_context
for image in docker.io/cloudnativelabs/kube-router:v2.5.0 registry.k8s.io/metrics-server/metrics-server:v0.7.2; do
  docker image inspect "$image" >/dev/null 2>&1 || docker pull -q "$image" >/dev/null
  import_image "$image"
done
k apply -f "$K8S_DIR/cluster/network-policy-controller.yaml" >/dev/null
k apply -f "$K8S_DIR/cluster/metrics-server.yaml" >/dev/null
k -n kube-system rollout status ds/kube-router-firewall --timeout=180s >/dev/null
k -n kube-system rollout status deploy/metrics-server --timeout=180s >/dev/null
# metrics-server Pod가 떠도 API 서버의 집계 확인이 실패하면 HPA가 CPU를 읽지 못한다(검증 환경에서 처음 만든 클러스터에서 403이 계속됨, API 서버 재시작 뒤 해소)
for _ in $(seq 1 40); do
  [ "$(k get apiservice v1beta1.metrics.k8s.io -o jsonpath='{.status.conditions[?(@.type=="Available")].status}')" = True ] && break; sleep 3
done
[ "$(k get apiservice v1beta1.metrics.k8s.io -o jsonpath='{.status.conditions[?(@.type=="Available")].status}')" = True ] \
  && log "metrics API 준비됨(HPA가 CPU를 읽음)" \
  || log "주의: metrics API 준비 안 됨 → HPA 자동 확장이 동작하지 않음. 확인: kubectl get apiservice v1beta1.metrics.k8s.io (배포 문서 18-2)"
k get nodes -o wide
log "클러스터 준비 끝. 정책 차단 확인: bash deploy/k8s/scripts/verify-network-policy.sh"
