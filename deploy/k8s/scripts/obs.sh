#!/usr/bin/env bash
# 관측 묶음 켜기·끄기(클러스터 밖, 기존 이미지 재사용). 끄기는 컨테이너만 내리고 자료 볼륨은 남긴다.
#   bash deploy/k8s/scripts/obs.sh up | down | grafana-password
. "$(dirname "$0")/lib.sh"
OBS="$K8S_DIR/obs"
dc() { ZIPKIN_IP=$(zipkin_ip) OBS_GRAFANA_ADMIN_PASSWORD=$(env_value OBS_GRAFANA_ADMIN_PASSWORD) OBS_PG_MONITOR_PASSWORD=$(env_value OBS_PG_MONITOR_PASSWORD) \
  docker compose -f "$OBS/compose.yaml" "$@"; }
case "${1:-}" in
  up)
    require_context
    umask 077
    grep -q '^OBS_GRAFANA_ADMIN_PASSWORD=' "$ENV_FILE" || echo "OBS_GRAFANA_ADMIN_PASSWORD=$(openssl rand -hex 12)" >> "$ENV_FILE"
    grep -q '^OBS_PG_MONITOR_PASSWORD=' "$ENV_FILE" || echo "OBS_PG_MONITOR_PASSWORD=$(openssl rand -hex 16)" >> "$ENV_FILE"
    k apply -f "$OBS/rbac.yaml" >/dev/null
    mkdir -p "$OBS/.k8s"
    for _ in $(seq 1 20); do token=$(k -n kube-system get secret relayops-observer-token -o jsonpath='{.data.token}' 2>/dev/null || true); [ -n "$token" ] && break; sleep 1; done
    echo "$token" | base64 -d > "$OBS/.k8s/token"
    k -n kube-system get secret relayops-observer-token -o jsonpath='{.data.ca\.crt}' | base64 -d > "$OBS/.k8s/ca.crt"
    # 관측 컨테이너의 비루트 사용자가 읽게 연다(읽기 전용 관측 계정 토큰, 폴더는 저장소 제외). PC 다른 사용자에게 숨겨야 하면 이 폴더 권한을 따로 좁힌다
    chmod 755 "$OBS/.k8s"; chmod 644 "$OBS/.k8s/token" "$OBS/.k8s/ca.crt"
    # DB 지표 전용 계정(pg_monitor만)
    printf '%s' "$(env_value OBS_PG_MONITOR_PASSWORD)" | docker exec -i "$DB_CONTAINER" sh -c 'read -r PW; psql -U relayops -d relayops -v ON_ERROR_STOP=1 -q -v pw="$PW" <<SQL
SELECT format(CASE WHEN EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '"'"'relayops_monitor'"'"') THEN '"'"'ALTER ROLE relayops_monitor LOGIN PASSWORD %L'"'"' ELSE '"'"'CREATE ROLE relayops_monitor LOGIN PASSWORD %L'"'"' END, :'"'"'pw'"'"') \gexec
GRANT pg_monitor TO relayops_monitor;
SQL'
    dc up -d
    log "관측 묶음 켬. Grafana http://127.0.0.1:${OBS_GRAFANA_PORT:-13300} (admin, 비밀번호는 $ENV_FILE의 OBS_GRAFANA_ADMIN_PASSWORD)"
    ;;
  down) dc down && log "관측 묶음 멈춤(자료 볼륨 그대로)" ;;
  *) die "사용: obs.sh up|down" ;;
esac
