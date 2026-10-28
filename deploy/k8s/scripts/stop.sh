#!/usr/bin/env bash
# 자료를 지키며 멈춤: kind 노드 컨테이너·DB 컨테이너·관측 묶음을 멈춘다. 클러스터·PVC·DB 볼륨·관측 볼륨은 그대로 남는다(지우지 않음).
. "$(dirname "$0")/lib.sh"
mapfile -t ns < <(nodes)
[ ${#ns[@]} -gt 0 ] && docker stop "${ns[@]}" >/dev/null && log "노드 멈춤: ${ns[*]}"
docker stop "$DB_CONTAINER" >/dev/null 2>&1 && log "DB 멈춤(볼륨 $DB_VOLUME 그대로)" || true
bash "$(dirname "$0")/obs.sh" down 2>/dev/null || true
