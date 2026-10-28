#!/bin/bash
# deploy/release-ci-gate.sh 시험: 가짜 gh로 GitHub 응답을 흉내 낸다(네트워크 없음).
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; GATE="$HERE/../release-ci-gate.sh"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
SHA=0123456789abcdef0123456789abcdef01234567
cat > "$T/gh" <<'GH'
#!/bin/bash
case "$2" in *"/actions/workflows/ci.yml/runs"*) cat "$FIX/runs.json" ;; *"/jobs"*) cat "$FIX/jobs-$(echo "$2" | sed 's|.*/runs/\([0-9]*\)/jobs.*|\1|').json" ;; esac
GH
chmod +x "$T/gh"
NAMES='"Java (Spring Boot)" "Python (FastAPI)" "Next.js" "Next.js 고객 화면 앱" "Node 참조 회귀 · 문서 구조" "배포 구성 검사(배포하지 않음)" "Kubernetes(kind) 통합 점검"'
jobs() { # jobs <결론들...> : 필수 7개 순서대로 결론
  local i=0 out="" c; eval "set -- $NAMES"; local names=("$@"); shift $#
  for c in $CONCLUSIONS; do out="$out{\"name\":\"${names[$i]}\",\"status\":\"completed\",\"conclusion\":\"$c\",\"run_attempt\":${ATTEMPT:-1}},"; i=$((i+1)); done
  echo "{\"jobs\":[${out%,}${EXTRA:+,$EXTRA}]}"
}
pass=0; fail=0
case_() { # case_ <이름> <기대 0|1>
  local got; PATH="$T:$PATH" FIX="$FIX" REPO=o/r SHA=$SHA bash "$GATE" > "$T/out" 2>&1; got=$?
  if [ "$got" = "$2" ]; then echo "OK  $1"; pass=$((pass+1)); else echo "NG  $1 (기대 $2, 실제 $got)"; cat "$T/out"; fail=$((fail+1)); fi
}
# run <id> [상태] [SHA] [경로] [결론] [시도]: 끝난 실행의 결론 기본은 success, 끝나지 않은 실행은 결론 없음(null)
run() {
  local st="${2:-completed}" c; c="${5:-$([ "$st" = completed ] && echo '"success"' || echo null)}"; [ "${c:0:1}" = '"' ] || [ "$c" = null ] || c="\"$c\""
  echo "{\"id\":$1,\"head_sha\":\"${3:-$SHA}\",\"path\":\"${4:-.github/workflows/ci.yml}\",\"status\":\"$st\",\"conclusion\":$c,\"run_attempt\":${6:-1},\"event\":\"pull_request\"}"
}
FIX="$T/f"; mkdir -p "$FIX"
echo "{\"workflow_runs\":[$(run 10)]}" > "$FIX/runs.json"
CONCLUSIONS="success success success success success success success" jobs > "$FIX/jobs-10.json"; case_ "필수 7개 성공" 0
CONCLUSIONS="success success success success success skipped success" jobs > "$FIX/jobs-10.json"; case_ "필수 작업 건너뜀은 실패" 1
CONCLUSIONS="success success success success success success" jobs > "$FIX/jobs-10.json"; case_ "필수 작업 하나 없음" 1
CONCLUSIONS="success success success success success success success" EXTRA='{"name":"Next.js","status":"completed","conclusion":"failure","run_attempt":1}' jobs > "$FIX/jobs-10.json"; case_ "같은 이름 작업 둘" 1
echo "{\"workflow_runs\":[$(run 10 completed $SHA .github/workflows/ci.yml success 2)]}" > "$FIX/runs.json"
CONCLUSIONS="success success success success success success success" ATTEMPT=2 jobs > "$FIX/jobs-10.json"; case_ "재실행 마지막 시도 성공" 0
echo "{\"workflow_runs\":[$(run 10 in_progress $SHA .github/workflows/ci.yml null 2)]}" > "$FIX/runs.json"; case_ "성공했던 실행을 재실행 중이면 거절" 1
echo "{\"workflow_runs\":[$(run 10 queued $SHA .github/workflows/ci.yml null 2)]}" > "$FIX/runs.json"; case_ "재실행이 대기 중이면 거절" 1
echo "{\"workflow_runs\":[$(run 10 completed $SHA .github/workflows/ci.yml failure 2)]}" > "$FIX/runs.json"
CONCLUSIONS="success failure success success success success success" ATTEMPT=2 jobs > "$FIX/jobs-10.json"; case_ "재실행 마지막 시도 실패" 1
CONCLUSIONS="success success success success success success success" jobs > "$FIX/jobs-10.json"
echo "{\"workflow_runs\":[$(run 10),$(run 11 completed $SHA .github/workflows/ci.yml failure)]}" > "$FIX/runs.json"
CONCLUSIONS="success failure success success success success success" jobs > "$FIX/jobs-11.json"; case_ "더 최근 CI 실행이 실패면 실패" 1
echo "{\"workflow_runs\":[$(run 10),$(run 11 in_progress)]}" > "$FIX/runs.json"; case_ "예전 성공 + 더 최근 실행 진행 중이면 거절" 1
echo "{\"workflow_runs\":[$(run 10),$(run 11 queued)]}" > "$FIX/runs.json"; case_ "예전 성공 + 더 최근 실행 대기 중이면 거절" 1
echo "{\"workflow_runs\":[$(run 10),$(run 11 completed $SHA .github/workflows/ci.yml cancelled)]}" > "$FIX/runs.json"; case_ "예전 성공 + 더 최근 실행 취소면 거절" 1
CONCLUSIONS="success success success success success success success" jobs > "$FIX/jobs-11.json"
echo "{\"workflow_runs\":[$(run 10),$(run 11 completed $SHA .github/workflows/ci.yml failure)]}" > "$FIX/runs.json"; case_ "필수 작업은 성공이어도 실행 결론이 실패면 거절" 1
echo "{\"workflow_runs\":[$(run 11),$(run 10 completed $SHA .github/workflows/ci.yml failure)]}" > "$FIX/runs.json"; case_ "응답 순서와 상관없이 id가 큰 실행이 최근(성공)" 0
echo "{\"workflow_runs\":[$(run 12 completed $SHA .github/workflows/deploy.yml)]}" > "$FIX/runs.json"
CONCLUSIONS="success success success success success success success" jobs > "$FIX/jobs-12.json"; case_ "릴리스 워크플로 실행만 있으면 실패" 1
echo "{\"workflow_runs\":[$(run 13 completed 1111111111111111111111111111111111111111)]}" > "$FIX/runs.json"
CONCLUSIONS="success success success success success success success" jobs > "$FIX/jobs-13.json"; case_ "다른 SHA의 실행은 근거가 아님" 1
echo "{\"workflow_runs\":[]}" > "$FIX/runs.json"; case_ "CI 실행 없음" 1
# 문턱의 필수 이름 목록 = ci.yml 작업 이름(작업을 더하거나 이름을 바꾸면 여기서 걸림)
want=$(python3 -c "import yaml;print('\n'.join(sorted(j['name'] for j in yaml.safe_load(open('$HERE/../../.github/workflows/ci.yml'))['jobs'].values())))")
have=$(sed -n "/^REQUIRED=/,/^NAMES/p" "$GATE" | sed '1d;$d' | sort)
if [ "$want" = "$have" ]; then echo "OK  필수 목록 = ci.yml 작업 이름"; pass=$((pass+1)); else echo "NG  필수 목록과 ci.yml 작업 이름이 다름"; diff <(echo "$want") <(echo "$have"); fail=$((fail+1)); fi
echo "통과 $pass, 실패 $fail"; [ "$fail" = 0 ]
