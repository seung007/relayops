#!/usr/bin/env bash
# Kubernetes 구성 정적 검사(클러스터 없이): kustomize 렌더, 입구 Caddy 규칙이 Compose 공개 입구(:18890)와 같은지, 비밀값이 manifest에 없는지,
# 역할·정책·자원 설정이 빠지지 않았는지. CI(deploy-config)에서 돈다.
set -euo pipefail
K8S=$(cd "$(dirname "$0")/.." && pwd); ROOT=$(cd "$K8S/../.." && pwd)
KUBECTL=${KUBECTL:-kubectl}
fail() { echo "FAIL $*"; exit 1; }
out=$("$KUBECTL" kustomize "$K8S/app")
# 허용·차단·머리글 줄만 비교한다(Java로 넘기는 방법은 Kubernetes에서 Pod별 분산이라 다름)
rules() { awk '/^:18890 \{/{f=1} f{print} f&&/^\}/{exit}' "$1" | grep -E '^[[:space:]]*(@edge|path |expression |handle|request_header |header_up |respond )' | sed 's/^[[:space:]]*//'; }
diff <(rules "$ROOT/deploy/synthetic/Caddyfile") <(rules "$K8S/app/Caddyfile") >/dev/null || fail "입구 Caddy 허용 규칙이 Compose와 다름"
[ "$(rules "$K8S/app/Caddyfile" | wc -l)" -ge 10 ] || fail "입구 규칙 줄을 찾지 못함"
echo "OK  입구 허용·차단·머리글 규칙 = Compose :18890"
for want in "RELAYOPS_RUNTIME_ROLE" "value: api" "value: worker" "kind: HorizontalPodAutoscaler" "kind: PodDisruptionBudget" "name: default-deny" \
            "topologyKey: kubernetes.io/hostname" "RELAYOPS_MIGRATE_ONLY" ; do
  case "$want" in RELAYOPS_MIGRATE_ONLY) grep -q "$want" "$K8S/scripts/deploy.sh" || fail "$want 없음";; *) grep -q "$want" <<<"$out" || fail "$want 없음";; esac
done
echo "OK  역할·HPA·PDB·기본 차단·노드 분산·마이그레이션 게이트"
# 모든 컨테이너에 자원 요청이 있음
python3 - <<PY || fail "자원 요청 없는 컨테이너"
import sys, re
docs = """$out""".split("\n---\n")
for d in docs:
    if re.search(r"^kind: Deployment$", d, re.M) and "requests:" not in d:
        print(d.split("name:")[1].split("\n")[0]); sys.exit(1)
PY
echo "OK  컨테이너 자원 요청"
grep -Eiq "(password|token|secret)[\"']?: *[\"']?[A-Za-z0-9]{16,}" <<<"$out" && fail "비밀값처럼 보이는 값이 manifest에 있음"
grep -q "NEXT_PUBLIC" <<<"$out" && fail "브라우저 공개 변수가 manifest에 있음"
echo "OK  manifest에 비밀값 없음"
grep -q "type: NodePort" <<<"$out" && [ "$(grep -c 'type: NodePort' <<<"$out")" = 1 ] || fail "NodePort는 입구 하나만"
grep -q 'listenAddress: "127.0.0.1"' "$K8S/kind/cluster.yaml" && grep -q 'apiServerAddress: "127.0.0.1"' "$K8S/kind/cluster.yaml" || fail "kind 포트가 127.0.0.1이 아님"
echo "OK  바깥 포트는 127.0.0.1의 입구 하나, API 서버도 127.0.0.1"
for f in api gateway; do grep -q "matchLabelKeys: \[pod-template-hash\]" "$K8S/app/$f.yaml" || fail "$f 노드 분산이 같은 판끼리 세지 않음(순차 교체 뒤 한 노드에 몰림)"; done
echo "OK  api·gateway 노드 분산은 같은 판 Pod끼리"
grep -q "SPRING_DATASOURCE_HIKARI_CONNECTIONINITSQL.*idle_in_transaction_session_timeout = '120s'" "$K8S/app/worker.yaml" || fail "작업자 DB 세션의 멈춘 트랜잭션 제한(120s) 없음"
grep -q "idle_in_transaction" "$K8S/app/api.yaml" && fail "API에는 멈춘 트랜잭션 제한을 두지 않음(작업자 전용)"
echo "OK  작업자 DB 세션만 멈춘 트랜잭션 120s 제한"
for f in "$K8S"/scripts/*.sh "$K8S"/tests/*.sh "$K8S"/kind/*.sh; do bash -n "$f"; done
echo "OK  스크립트 문법"
echo "Kubernetes 구성 검사 통과"
