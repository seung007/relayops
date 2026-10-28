#!/bin/bash
# 긴 작업 응답(202+statusUrl)을 받은 파일을 끝난 상태로 바꾼다. 202가 아니면 그대로 둔다(같은 날 끝남·409 등).
# 사용: wait-run.sh <쿠키 파일> <기본 주소 http://127.0.0.1:포트> <응답 JSON 파일>
# 서버가 꺼지면(측정 시나리오의 강제 종료) 마지막으로 본 상태를 남기고 끝낸다.
set -uo pipefail
C="$1"; B="$2"; F="$3"
url=$(python3 -I -c "import json,sys
try:
    d=json.load(open(sys.argv[1]))
except Exception:
    sys.exit(0)
print(d.get('statusUrl') or '' if d.get('status')=='RUNNING' and not d.get('resumable') else '')" "$F")
[ -z "$url" ] && exit 0
while true; do
  body=$(curl -s -m 30 -c "$C" -b "$C" "$B$url") || exit 0
  [ -z "$body" ] && exit 0
  printf '%s' "$body" > "$F"
  python3 -I -c "import json,sys; d=json.loads(sys.argv[1]); sys.exit(0 if d.get('status')=='RUNNING' and not d.get('resumable') else 1)" "$body" || exit 0
  sleep 1
done
