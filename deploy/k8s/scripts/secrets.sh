#!/usr/bin/env bash
# 비밀값 준비: deploy/k8s/.env(저장소 제외)에 없을 때만 새로 만들고 Secret relayops-secrets로 넣는다. 값은 화면에 찍지 않는다.
# DB 비밀번호는 DB 컨테이너를 처음 만들 때 쓰인 값과 같아야 한다(db.sh가 같은 파일을 읽음).
. "$(dirname "$0")/lib.sh"
require_context
umask 077
touch "$ENV_FILE"
add() { grep -q "^$1=" "$ENV_FILE" || echo "$1=$2" >> "$ENV_FILE"; }
add RELAYOPS_DB_PASSWORD "$(openssl rand -hex 16)"
add RELAYOPS_AI_SERVICE_TOKEN "$(openssl rand -hex 24)"
add RELAYOPS_VISITOR_CODE_SECRET "$(openssl rand -hex 32)"
add RELAYOPS_AUTH_KEY_HASH_SECRET "$(openssl rand -hex 32)"
add RELAYOPS_EDGE_SECRET "$(openssl rand -hex 32)"
add RELAYOPS_F0_SEED_PASSWORD "$(openssl rand -hex 12)"
k get ns "$NS" >/dev/null 2>&1 || k create ns "$NS" >/dev/null
k -n "$NS" create secret generic relayops-secrets \
  --from-literal=RELAYOPS_DB_PASSWORD="$(env_value RELAYOPS_DB_PASSWORD)" \
  --from-literal=RELAYOPS_AI_SERVICE_TOKEN="$(env_value RELAYOPS_AI_SERVICE_TOKEN)" \
  --from-literal=AI_INTERNAL_CREDENTIALS="$(env_value RELAYOPS_AI_SERVICE_TOKEN)=*" \
  --from-literal=RELAYOPS_VISITOR_CODE_SECRET="$(env_value RELAYOPS_VISITOR_CODE_SECRET)" \
  --from-literal=RELAYOPS_AUTH_KEY_HASH_SECRET="$(env_value RELAYOPS_AUTH_KEY_HASH_SECRET)" \
  --from-literal=RELAYOPS_EDGE_SECRET="$(env_value RELAYOPS_EDGE_SECRET)" \
  --from-literal=RELAYOPS_F0_SEED_PASSWORD="$(env_value RELAYOPS_F0_SEED_PASSWORD)" \
  --dry-run=client -o yaml | k apply -f - >/dev/null
log "Secret relayops-secrets 적용(값 표시 없음, 원본 $ENV_FILE)"
