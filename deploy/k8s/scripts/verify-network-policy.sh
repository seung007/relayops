#!/usr/bin/env bash
# NetworkPolicy가 실제로 막는지 호출로 확인한다(정책 YAML이 있다는 것만으로 차단을 주장하지 않음). 결과 줄: PASS/FAIL 설명.
# 시험용 Pod(busybox, 이름공간 relayops·np-probe)를 잠깐 띄우고 지운다. 업무 Pod·자료는 바꾸지 않는다.
. "$(dirname "$0")/lib.sh"
require_context
BUSYBOX=${BUSYBOX_IMAGE:-docker.io/library/busybox:1.36.1}
fails=0
result() { if [ "$2" = "$3" ]; then echo "PASS $1 (기대 $2)"; else echo "FAIL $1 (기대 $2, 실제 $3)"; fails=$((fails+1)); fi; }
probe_pod() { # 이름공간 이름 라벨
  k -n "$1" run "$2" --image="$BUSYBOX" --image-pull-policy=IfNotPresent --labels="$3" --restart=Never --command -- sleep 600 >/dev/null
  k -n "$1" wait --for=condition=Ready "pod/$2" --timeout=90s >/dev/null
}
can() { # 이름공간 Pod 호스트 포트 → open|blocked
  k -n "$1" exec "$2" -- sh -c "nc -z -w 3 $3 $4" >/dev/null 2>&1 && echo open || echo blocked
}
k get ns np-probe >/dev/null 2>&1 || k create ns np-probe >/dev/null
probe_pod np-probe outsider app=outsider
probe_pod "$NS" intruder app=intruder
trap 'k -n np-probe delete pod outsider --wait=false >/dev/null 2>&1; kn delete pod intruder --wait=false >/dev/null 2>&1; k delete ns np-probe --wait=false >/dev/null 2>&1' EXIT
api_ip=$(kn get pods -l app=api -o jsonpath='{.items[0].status.podIP}')
ai_ip=$(kn get pods -l app=ai -o jsonpath='{.items[0].status.podIP}')
worker_ip=$(kn get pods -l app=worker -o jsonpath='{.items[0].status.podIP}')
result "다른 이름공간 Pod → API 업무 포트" blocked "$(can np-probe outsider "$api_ip" 8080)"
result "같은 이름공간의 입구 아닌 Pod → API 업무 포트(입구 우회)" blocked "$(can "$NS" intruder "$api_ip" 8080)"
result "입구 아닌 Pod → API 관리 포트" blocked "$(can "$NS" intruder "$api_ip" 9464)"
result "입구 아닌 Pod → 작업자 관리 포트" blocked "$(can "$NS" intruder "$worker_ip" 9464)"
result "입구 아닌 Pod → Python" blocked "$(can "$NS" intruder "$ai_ip" 8000)"
result "입구 아닌 Pod → DB" blocked "$(can "$NS" intruder "$(db_ip)" 5432)"
result "다른 이름공간 Pod → 입구(공개 입구 자체는 열림)" open "$(can np-probe outsider gateway.$NS.svc.cluster.local 18890)"
# 업무 Pod에서 나가는 길: Java → DB·Python은 열림, Java → 바깥 인터넷은 막힘, Python → DB는 막힘
api_pod=$(kn get pods -l app=api -o jsonpath='{.items[0].metadata.name}')
ai_pod=$(kn get pods -l app=ai -o jsonpath='{.items[0].metadata.name}')
jtcp() { kn exec "$api_pod" -- bash -c "timeout 3 bash -c '</dev/tcp/$1/$2'" >/dev/null 2>&1 && echo open || echo blocked; }
ptcp() { kn exec "$ai_pod" -- python -c "import socket,sys; s=socket.socket(); s.settimeout(3); s.connect(('$1',$2))" >/dev/null 2>&1 && echo open || echo blocked; }
result "Java → DB" open "$(jtcp "$(db_ip)" 5432)"
result "Java → Python" open "$(jtcp ai 8000)"
result "Java → 바깥 인터넷(1.1.1.1:443)" blocked "$(jtcp 1.1.1.1 443)"
result "Python → DB(업무 DB 접근 경계)" blocked "$(ptcp "$(db_ip)" 5432)"
result "Python → Java 업무 포트" blocked "$(ptcp "$api_ip" 8080)"
echo "정책 강제: $(k -n kube-system get ds kube-router-firewall -o jsonpath='{.spec.template.spec.containers[0].image}'), 실패 $fails"
[ $fails = 0 ]
