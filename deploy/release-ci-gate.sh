#!/bin/bash
# 릴리스 문턱: 지정 SHA에서 실제로 돈 CI 워크플로(.github/workflows/ci.yml) 실행 중 가장 최근에 끝난 것의 마지막 시도만 본다.
# 그 시도에서 필수 작업 이름이 각각 정확히 하나이고 끝남·성공이어야 한다(건너뜀은 성공이 아님). 다른 워크플로(이 릴리스 포함)의 검사는 보지 않는다.
#   REPO=owner/name SHA=<40자리> deploy/release-ci-gate.sh     (gh·jq 필요, GH_TOKEN은 actions:read)
set -euo pipefail
: "${REPO:?REPO 필요}" "${SHA:?SHA 필요}"
REQUIRED=$(cat <<'NAMES'
Java (Spring Boot)
Python (FastAPI)
Next.js
Next.js 고객 화면 앱
Node 참조 회귀 · 문서 구조
배포 구성 검사(배포하지 않음)
NAMES
)
runs=$(gh api "repos/$REPO/actions/workflows/ci.yml/runs?head_sha=$SHA&per_page=100")
run=$(echo "$runs" | jq --arg sha "$SHA" '[.workflow_runs[] | select(.head_sha == $sha and .path == ".github/workflows/ci.yml" and .status == "completed")] | sort_by(.id) | last')
[ "$run" != null ] || { echo "이 커밋에서 끝난 CI 워크플로 실행이 없습니다." >&2; exit 1; }
id=$(echo "$run" | jq -r .id)
echo "CI 실행 $id 시도 $(echo "$run" | jq -r .run_attempt) 이벤트 $(echo "$run" | jq -r .event) 결론 $(echo "$run" | jq -r .conclusion)"
jobs=$(gh api "repos/$REPO/actions/runs/$id/jobs?filter=latest&per_page=100" | jq '[.jobs[] | {name, status, conclusion, run_attempt}]')
echo "$jobs" | jq -r '.[] | "  \(.name): \(.status)/\(.conclusion) (시도 \(.run_attempt))"'
bad=0
while IFS= read -r name; do
  n=$(echo "$jobs" | jq --arg n "$name" '[.[] | select(.name == $n)] | length')
  ok=$(echo "$jobs" | jq --arg n "$name" '[.[] | select(.name == $n and .status == "completed" and .conclusion == "success")] | length')
  if [ "$n" != 1 ] || [ "$ok" != 1 ]; then echo "필수 작업 미충족: $name (개수 $n, 성공 $ok)" >&2; bad=1; fi
done <<< "$REQUIRED"
[ "$bad" = 0 ] || exit 1
echo "필수 작업 6개 성공"
