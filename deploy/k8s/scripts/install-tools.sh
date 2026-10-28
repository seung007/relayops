#!/usr/bin/env bash
# kind·kubectl 고정 판을 받아 공식 SHA-256으로 확인한 뒤에만 설치한다(Linux amd64, WSL2 포함). 기본 위치 ~/.local/bin
#   bash deploy/k8s/scripts/install-tools.sh [설치 폴더]
set -euo pipefail
DEST=${1:-$HOME/.local/bin}
KIND_VERSION=v0.27.0
KIND_SHA=a6875aaea358acf0ac07786b1a6755d08fd640f4c79b7a2e46681cc13f49a04b
KUBECTL_VERSION=v1.32.2
KUBECTL_SHA=4f6a959dcc5b702135f8354cc7109b542a2933c46b808b248a214c1f69f817ea
mkdir -p "$DEST"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
curl -fsSLo "$tmp/kind" "https://github.com/kubernetes-sigs/kind/releases/download/$KIND_VERSION/kind-linux-amd64"
curl -fsSLo "$tmp/kubectl" "https://dl.k8s.io/release/$KUBECTL_VERSION/bin/linux/amd64/kubectl"
echo "$KIND_SHA  $tmp/kind" | sha256sum -c - >/dev/null
echo "$KUBECTL_SHA  $tmp/kubectl" | sha256sum -c - >/dev/null
install -m 0755 "$tmp/kind" "$DEST/kind"
install -m 0755 "$tmp/kubectl" "$DEST/kubectl"
echo "설치: $DEST/kind ($KIND_VERSION), $DEST/kubectl ($KUBECTL_VERSION). PATH에 $DEST가 있어야 한다"
