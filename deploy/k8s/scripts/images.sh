#!/usr/bin/env bash
# 이미지 준비·적재: 정해진 커밋의 jar로 Java 이미지를 만들고(또는 이미 있는 태그를 쓰고) Python·Caddy와 함께 노드에 넣는다. 레지스트리를 쓰지 않는다.
#   bash deploy/k8s/scripts/images.sh <태그>     예: k8s-$(git rev-parse --short HEAD)
. "$(dirname "$0")/lib.sh"
TAG=${1:?태그 필요(예: k8s-<짧은 SHA>)}
require_context
if ! docker image inspect "relayops-backend:$TAG" >/dev/null 2>&1; then
  [ -z "$(git -C "$ROOT" status --porcelain -- apps/backend)" ] || die "apps/backend에 커밋하지 않은 변경이 있어 태그와 코드가 어긋남"
  (cd "$ROOT/apps/backend" && ./gradlew bootJar --no-daemon -q)
  docker build -q -t "relayops-backend:$TAG" "$ROOT/apps/backend" >/dev/null
fi
docker image inspect "relayops-ai:$TAG" >/dev/null 2>&1 || docker build -q -t "relayops-ai:$TAG" "$ROOT/apps/ai" >/dev/null
docker image inspect docker.io/library/caddy:2-alpine >/dev/null 2>&1 || docker pull -q docker.io/library/caddy:2-alpine >/dev/null
mapfile -t workers < <(nodes | grep -v control-plane)
import_image "relayops-backend:$TAG" "${workers[@]}"
import_image docker.io/library/caddy:2-alpine "${workers[@]}"
# Python은 zone b 노드에만 둔다(색인 PVC가 그 노드에 묶임)
zone_b=$(k get nodes -l relayops.io/zone=b -o jsonpath='{.items[0].metadata.name}')
import_image "relayops-ai:$TAG" "$zone_b"
for image in "relayops-backend:$TAG" "relayops-ai:$TAG"; do
  log "$image id $(docker image inspect -f '{{.Id}}' "$image")"
done
