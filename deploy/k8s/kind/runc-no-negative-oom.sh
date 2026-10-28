#!/bin/sh
# 이 작업 환경 전용(CAP_SYS_RESOURCE가 없어 oom_score_adj를 0 아래로 내릴 수 없음): 음수 oomScoreAdj만 0으로 바꿔 runc에 넘긴다.
bundle=""; prev=""; cmd=""
for a in "$@"; do
  [ "$prev" = "--bundle" ] && bundle="$a"
  case "$a" in create|run) [ -z "$cmd" ] && cmd="$a";; esac
  prev="$a"
done
if [ -n "$cmd" ]; then
  [ -z "$bundle" ] && bundle="."
  python3 - "$bundle/config.json" <<'PY'
import json, sys
p = sys.argv[1]
try:
    c = json.load(open(p))
except OSError:
    sys.exit(0)
v = c.get("process", {}).get("oomScoreAdj")
if v is not None and v < 0:
    c["process"]["oomScoreAdj"] = 0
    json.dump(c, open(p, "w"))
PY
fi
exec /usr/local/sbin/runc "$@"
