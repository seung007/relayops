#!/usr/bin/env bash
# 명시적 제거(되돌릴 수 없음). 확인 문구를 직접 입력해야 진행한다.
#   bash deploy/k8s/scripts/destroy.sh            # 클러스터만 지움(Python 색인 PVC 포함). DB 볼륨·관측 볼륨은 남김
#   bash deploy/k8s/scripts/destroy.sh --with-db  # 위 + DB 컨테이너·볼륨(relayops-k8s-pgdata)까지. 두 번째 확인 문구 필요
. "$(dirname "$0")/lib.sh"
read -r -p "kind 클러스터 $CLUSTER를 지웁니다(PVC 포함). 진행하려면 DELETE-RELAYOPS-K8S 입력: " answer
[ "$answer" = DELETE-RELAYOPS-K8S ] || die "취소"
"$KIND" delete cluster --name "$CLUSTER"
if [ "${1:-}" = --with-db ]; then
  read -r -p "DB 볼륨 $DB_VOLUME까지 지웁니다. 진행하려면 DELETE-RELAYOPS-K8S-DB 입력: " again
  [ "$again" = DELETE-RELAYOPS-K8S-DB ] || die "DB는 남김"
  docker rm -f "$DB_CONTAINER" >/dev/null 2>&1 || true
  docker volume rm "$DB_VOLUME"
fi
log "제거 끝. Compose 묶음·다른 볼륨은 건드리지 않음"
