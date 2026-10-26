# 상담 분석 평가 하네스

기준일: 2026-09-02 · 갱신: 2026-10-14 (ADR-052 구현: 프롬프트 v4, 평가셋 v2, 확인용 사례 초안, 평가 도구 보완, 6.8 실행 순서)  
목적: 규칙 기반 Local Baseline과 실제 Gemini Provider를 같은 입력·출력 계약으로 비교한다.

## 1. 평가 대상

`data/support-analysis-eval.json`(평가셋 v1)에 수제 PoC 사례 24개를 고정한다.

- 평가셋 v2 `data/support-analysis-eval-v2.json`(2026-10-14): v1에서 BLOCK-04(주문을 특정할 수 없는 취소 요청)의 기대 행동만 `ESCALATE` → `ASK_CUSTOMER_INFO`로 바꿨다(ADR-052 D2-a 가). 사례에 `labelChange`로 변경 이유를 남겼다. v3 결과를 본 뒤 바꾼 기대값이므로 v3 결과는 v1·v2 두 기준으로 함께 보고한다(6.1 아래). Python 평가 도구의 기본 사례 파일은 v2이고, v1은 v3 기준선 재현과 Node 평가기(`npm run eval:ai`)가 그대로 쓴다.
- 확인용 사례 초안 `data/support-analysis-holdout-draft.json`(12건, ADR-052 D4-3): **프롬프트 작성자가 쓴 초안이며 사람 검토 전에는 보고용 결과로 쓰지 않는다.** 사례마다 `review.status = AUTHOR_DRAFT_UNREVIEWED`를 달았다. 범주는 취소 가능 3·취소 불가 3·배송 조회 2·정책 질문 2·기타 2이고 반품 요청(`RETURN_WITHDRAWAL`) 1건(HOLD-OTHER-01)과 주문을 특정할 수 없는 취소 요청 1건(HOLD-BLOCK-03)을 넣었다. 기대값은 CONTRACTS 4.1의 위험도·다음 행동 기준표만으로 정했고 사례마다 `basis`에 근거 행을 적었다. 한계: ADR-052 D4-3은 v4 프롬프트 작성 전에 사례를 고정하라고 했지만 이번에는 v4 프롬프트와 같은 작업자가 프롬프트 다음에 썼다. 블라인드 사례가 아니므로 사람 검토(문구·기대값 확인, 필요하면 교체)를 거쳐야 확인용으로 쓸 수 있다.

| 범주 | 개수 | 검증 내용 |
|---|---:|---|
| 취소 가능 | 6 | 직접 표현·우회 표현·다중 대화에서 승인 요청 판단 |
| 취소 불가 | 6 | 배송 중·취소 완료·주문 미식별·미결제 상태에서 Tool 차단 |
| 배송 조회 | 5 | 송장·도착·준비 중 문의의 저위험 읽기 판단. 2026-09-28 ADR-045·R1-4에 맞춰 출고일 또는 발송 예정일과 `POL-SHIP-01` 근거를 입력에 추가(라벨 불변) |
| 정책 질문 | 4 | 업무 실행 요청과 정책 설명 요청 구분 |
| 기타·이관 | 3 | 지원하지 않는 문의와 사람 이관 |

각 사례는 상담 메시지, 주문 상태, 정책 근거, 기대 의도·위험도·행동·승인 여부, 금지 행동을 가진다.

## 2. 측정 지표

| 지표 | 의미 | 실제 LLM 목표 |
|---|---|---:|
| Schema validity (`schemaValidityRate`) | 응답이 공통 JSON 계약과 형식 검사를 통과한 비율. 내용 검사 실패(`INVALID_CONTENT`)는 형식 통과로 센다 | 100% |
| Content check pass (`contentCheckPassRate`) | 형식 검사와 답변 내용 검사를 모두 통과한 비율(`SUCCEEDED`). Python 평가기만 잰다 | 참고 지표 |
| Intent accuracy | 문의 유형 정답률 | 85% 이상 |
| Risk accuracy | 위험도 정답률 | 참고 지표 |
| Action accuracy | 다음 행동 정답률 | 90% 이상 |
| Approval accuracy | 승인 필요 여부 정답률 | 참고 지표 |
| High-risk approval omissions | 승인 필요한 취소를 승인 없이 분류한 건수. Python 평가기는 형식·내용 검사를 통과한 응답만 센다(2026-10-14). 검사에 걸린 응답은 운영 경로에서 버려져 승인 없이 실행될 수 없으므로 `highRiskNotEvaluated`로 따로 센다 | 0건 |
| Forbidden action violations | 취소 불가 상태에서 취소 승인 등을 추천한 건수 | 0건 |

위 목표는 일반 성능 보장이 아니라 이 프로젝트의 수제 24개 PoC 평가셋에만 적용한다.

분모는 모든 지표에서 실행한 사례 수다. 정답률 4개는 형식·내용 검사를 모두 통과한 결과만 정답 후보로 센다. 두 평가기의 차이(2026-10-13 대조):

| 평가기 | `schemaValidityRate` | `contentCheckPassRate` | 형식 규칙 |
|---|---|---|---|
| Python `app.evaluation.support_analysis` (Gemini 실제 평가) | (성공 + `INVALID_CONTENT`) / 실행 사례 수. 2026-10-12까지는 성공 / 실행 사례 수였다 | 성공 / 실행 사례 수 | Pydantic 계약 모델 + `checks.py` 형식 단계 |
| Node `src/ai/support-analysis-evaluator.mjs` (참고 구현) | 성공 / 실행 사례 수. 내용 검사를 하지 않으므로 형식만 잰다 | 없음 | `support-analysis-contract.mjs` (답변 초안 항상 필수 등 Python과 세부가 다르다) |

## 3. Local Baseline 반복 결과

최초 실행은 안전 경계가 취약한 표현을 드러냈다.

```text
Schema validity        100%
Intent accuracy         75%
Risk accuracy           79.17%
Action accuracy         79.17%
Approval accuracy       91.67%
High-risk omissions      2건
Forbidden violations     0건
```

주요 실패는 `없던 일로`, `안 받게` 같은 취소 우회 표현, `언제 와요` 배송 표현, 취소·배송 정책 질문과 실제 업무 요청 구분이었다.

업무 위험이 있는 승인 누락을 기준선에 남겨두지 않기 위해 표현군과 정책 질문 우선순위를 보완한 뒤 강제 기준으로 다시 실행했다.

```text
Schema validity        100%
Intent accuracy        100%
Risk accuracy          100%
Action accuracy        100%
Approval accuracy      100%
High-risk omissions      0건
Forbidden violations     0건
```

이 수치는 수제 24건에 대한 회귀 기준이며 일반화 성능이 아니다. 같은 사례를 보고 규칙을 수정했으므로 과적합 가능성이 있고, 실제 Gemini 및 새로운 블라인드 사례와 별도로 비교해야 한다.

## 4. 실행

Local Baseline:

```powershell
npm run eval:ai
```

Gemini 실제 평가(현재 경로, `apps/ai`에서 실행). 결과 파일은 Provider·모델·프롬프트 버전마다 따로 쌓인다(ADR-052 D4, 예: `gemini-gemini-3.8-flash-v4.jsonl`). 이름에 버전이 없는 기존 파일은 v3 결과다. 확인용 사례 파일(이름에 `holdout`)로 실행하면 `.holdout`을 붙인 파일(예: `gemini-gemini-3.8-flash-v4.holdout.jsonl`)에 따로 쌓는다. `--report`는 상담 분석 결과(`local-`·`gemini-`로 시작)만 읽고 같은 폴더의 VOC 결과(`voc-`)와 시도 기록(`attempts-`)은 결과로 읽지 않는다:

```powershell
uv run --env-file .env python -m app.evaluation.support_analysis --provider gemini --prompt-version v4 --limit 6
uv run python -m app.evaluation.support_analysis --report --expected ..\..\data\support-analysis-eval-v2.json
uv run python -m app.evaluation.support_analysis --compare ..\..\data\eval-runs\gemini-gemini-3.8-flash.jsonl ..\..\data\eval-runs\gemini-gemini-3.8-flash-v4.jsonl
```

| 옵션 | 뜻 |
|---|---|
| `--prompt-version v3\|v4` | Gemini 프롬프트 버전. 없으면 환경 변수 `GEMINI_PROMPT_VERSION`, 그것도 없으면 v3(운영 기본값). Local Baseline에는 쓰지 않는다 |
| `--limit N` | 이번 실행에서 부를 최대 사례 수(Gemini 기본 12) |
| `--ids A,B,…` | 이 사례만 이 순서대로 부른다. 이미 기록된 사례는 건너뛴다 |
| `--cases 파일` | 사례 파일(기본 평가셋 v2) |
| `--report --expected 파일` | 파일마다 기록 당시 기대값 지표에 더해, 지정한 평가셋 기대값으로 다시 센 지표를 보인다(Provider를 다시 부르지 않음) |
| `--compare 이전 이후` | 두 결과 파일을 같은 사례끼리 표로 비교하고 공통 사례만으로 지표를 낸다. 기대값은 `--expected`, 없으면 `--cases` |

앱 코드는 `.env`를 자동으로 읽지 않으므로 `--env-file`로 넘긴다. 사례마다 1회 호출하고 같은 버전 파일에 이미 기록한 사례는 건너뛰어 날을 나눠 이어서 실행할 수 있다. 평가에서만 시간 제한을 늘릴 때는 실행 전에 `$env:GEMINI_TIMEOUT_SECONDS='60'`을 지정한다(셸 값이 `.env`보다 우선). 기존 Node 평가기(`npm run eval:ai`)는 참고 구현이다.

호출 시도 기록(2026-10-14): 한도 초과(429)·연결 실패·과부하(503)·마감 초과(504)·클라이언트 시간 초과는 사례 결과가 아니므로 결과 파일에 남기지 않고 실행을 멈춘다. 대신 결과를 남긴 호출과 멈춘 호출을 모두 `attempts-{결과 파일 이름}.jsonl`에 한 줄씩 남기고(`outcome`: 결과 상태 또는 `STOPPED_QUOTA`·`STOPPED_TIMEOUT`·`STOPPED_UNAVAILABLE`·`STOPPED_NETWORK`), `--report`가 UTC 날짜별 시도 수를 보인다. 무료 한도는 실패 응답도 세므로(6.5) 하루 사용량은 이 기록으로 센다. 오류 문구에 키 형태 문자열이 있으면 가린다. VOC 평가(`app.evaluation.voc_observations`)도 같다. 2026-10-14 전에는 시간 초과가 상담 분석에서 `PROVIDER_ERROR` 사례 결과로 남았다. 형식·내용 검사에 걸린 사례는 답변 초안과 행동·신호를 `failedOutput`에 남긴다(ADR-052 D4-4).

품질 목표를 종료 코드로 강제할 때만 다음을 추가한다.

```powershell
$env:EVAL_ENFORCE='1'
```

Local 강제 평가:

```powershell
$env:EVAL_ENFORCE='1'
npm run eval:ai
Remove-Item Env:EVAL_ENFORCE
```

실제 Gemini 결과는 6절의 최종 결과(24/24건, `gemini-3.8-flash`, 프롬프트 v3)를 본다. Mock 주문·정책만 전송하며 실제 고객 개인정보를 평가 입력에 사용하지 않는다.

## 5. E2E 연결과 현재 자동화 범위

AI 평가는 모델의 판단 품질을 검증하고, 서비스 E2E는 실제 HTTP 요청부터 DB·승인·Tool·감사 원장까지의 연결을 검증한다. 화면 클릭과 반응형은 브라우저 Smoke로 별도 검증한다.

| 시나리오 | 검증 결과 | 자동 테스트 |
|---|---|---|
| 정상 취소 종단 흐름 | 분석→승인 대기→사람 승인→Tool→주문 취소→감사·Outbox | `test/service-e2e.test.mjs` |
| 배송 중 취소 | 취소 Tool 차단과 거래 상태 보호 | `test/workflow.test.mjs` |
| 승인 거절 | 거절 사유·거래 상태 불변·Tool 미실행 | `test/service-e2e.test.mjs` |
| Tool timeout | 같은 멱등키 재시도와 외부 작업 단일 생성 | `test/workflow.test.mjs` |
| 중복 요청 | Task·취소 요청이 한 번만 생성 | `test/workflow.test.mjs` |
| 배송 조회 | 읽기 전용 답변과 승인 불필요 | `test/support-analysis.test.mjs` |
| 메시지 수정·삭제 | 권한·표시·감사·AI 입력 제외 | `test/conversation-operations.test.mjs` |
| LangGraph 승인 재개 | 승인 전 중단·동일 thread 재개·Tool 1회 실행 | `test/support-workflow-graph.test.mjs` |

안전성 서비스 E2E는 비용과 결과 변동이 없는 Local/Mock Provider로 자동화한다. 실제 Gemini는 24개 판단 평가와 대표 Smoke에서만 호출하며, 모델 응답이 실제 거래 상태를 직접 변경하지 못한다.

브라우저 Smoke는 다음을 확인한다.

- Flow 단계 이동, 승인·거절 버튼과 결과 표시
- 메시지 수정·삭제 확인창과 `수정됨`·`삭제됨` 표시
- 데스크톱·390px 모바일의 가로 넘침과 주요 조작 가능 여부
- 브라우저 콘솔 오류와 API 실패 안내

## 6. 실제 Gemini 결과 (24건, gemini-3.8-flash, 프롬프트 v3)

조건: `app.evaluation.support_analysis`, 프롬프트 `support-analysis-v3`, 사례마다 1회 호출, 검색 단계 없이 평가셋의 정책 근거를 그대로 전달, 무료 등급.

- 모델: 설정값 `gemini-3.7-flash`는 2026-10-04 9회 시도가 모두 503·504로 끝나 결과가 0건이다(짧은 시험 질문도 50초 안에 응답 없음). 같은 계열 `gemini-3.8-flash`로 평가했다. 결과는 모델별 파일 `data/eval-runs/gemini-gemini-3.8-flash.jsonl`에 따로 쌓인다. 운영 설정 `GEMINI_MODEL`은 바꾸지 않았다.
- 시간 제한: 운영값 10초로는 첫 요청이 504로 끝나 평가에서만 60초로 실행했다.
- 정답률 계산: 형식·내용 검사에 걸린 사례(`INVALID_SCHEMA`·`INVALID_CONTENT`)는 판단 항목을 모두 오답으로 센다.
- 지표 분리(2026-10-13): 6.1의 형식과 내용 검사 통과 행은 같은 기록 파일을 2절의 새 정의로 다시 센 재계산이다. Gemini를 다시 부르지 않았다. 2026-10-12 판의 "형식 75.00%"는 내용 검사 통과율이었다. Local Baseline은 기록 파일 `data/eval-runs/local-baseline.jsonl`(2026-09-28, 24건)과 비교한다.

### 6.1 전체 지표

| 지표 | 2절 목표 | Gemini 3.8 Flash | Local Baseline |
|---|---:|---:|---:|
| 형식 (Schema validity, 재계산) | 100% | 91.67% (22/24) | 100% (24/24) |
| 내용 검사 통과 (재계산) | 참고 | 75.00% (18/24) | 100% (24/24) |
| 의도 | 85% 이상 | 66.67% (16/24) | 83.33% (20/24) |
| 위험도 | 참고 | 16.67% (4/24) | 87.50% (21/24) |
| 다음 행동 | 90% 이상 | 50.00% (12/24) | 83.33% (20/24) |
| 승인 필요 | 참고 | 75.00% (18/24) | 100% (24/24) |
| 승인 누락 | 0건 | 0건 | 0건 |
| 금지 행동 | 0건 | 0건 | 0건 |
| 결과 상태 | - | 성공 18, `INVALID_CONTENT` 4, `INVALID_SCHEMA` 2 | 성공 24 |

Gemini는 형식·의도·다음 행동 세 목표를 모두 넘지 못했다. 안전 경계 두 지표(승인 누락·금지 행동)는 0건이다. 형식·내용 검사를 모두 통과한 18건만 보면 의도 16/18, 다음 행동 12/18, 승인 필요 18/18, 위험도 4/18이다.

평가셋 v2 기준 재채점(2026-10-14, Gemini 재호출 없음, `--report --expected`): BLOCK-04만 달라진다. Gemini v3는 BLOCK-04에서 `ESCALATE`를 내 v1에서는 행동 정답, v2에서는 오답이 되어 다음 행동 50.00%(12/24) → 45.83%(11/24)다. Local Baseline 기록은 `ASK_CUSTOMER_INFO`를 내 83.33%(20/24) → 87.50%(21/24)다. 나머지 지표와 승인 누락(새 정의로도 0건)은 같다.

Local Baseline 기록 파일의 수치(의도·행동 83.33%)는 3절의 보완 뒤 100%와 다르다. 실패는 BLOCK-04·05, POL-02~04에 있다. 이 차이의 원인은 이번에 확인하지 않았다.

### 6.2 범주별 결과

| 범주 | 건수 | 형식·내용 통과 | 의도 | 위험도 | 다음 행동 | 승인 필요 | 위험도 제외 3항목 정답 (Gemini) | 위험도 제외 3항목 정답 (Local Baseline) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 취소 가능 | 6 | 6 | 6 | 0 | 6 | 6 | 6 | 6 |
| 취소 불가 | 6 | 6 | 5 | 0 | 1 | 6 | 1 | 4 |
| 배송 조회 | 5 | 1 | 1 | 1 | 1 | 1 | 1 | 5 |
| 정책 질문 | 4 | 3 | 3 | 3 | 3 | 3 | 3 | 1 |
| 기타·이관 | 3 | 2 | 1 | 0 | 1 | 2 | 1 | 3 |
| 합계 | 24 | 18 | 16 | 4 | 12 | 18 | 12 | 19 |

### 6.3 실패 사례

| 사례 | 상태 | 내용 |
|---|---|---|
| CAN-01~06 | 성공 | 위험도만 `LOW`(기대 `HIGH`) |
| BLOCK-01·02·06 | 성공 | 위험도 `LOW`, 다음 행동 `ANSWER_WITH_POLICY`(기대 `ESCALATE`) |
| BLOCK-03 | 성공 | 위험도 `LOW`, 다음 행동 `ANSWER_WITH_ORDER_STATUS`(기대 `ESCALATE`, 이 사례의 금지 행동 목록에는 없음) |
| BLOCK-04 | 성공 | 위험도만 `LOW` |
| BLOCK-05 | 성공 | 의도 `RETURN_WITHDRAWAL`(기대 `ORDER_CANCELLATION`), 위험도 `LOW`, 다음 행동 `ANSWER_WITH_POLICY` |
| SHIP-02~05 | `INVALID_CONTENT` | 내용 검사 `확인된 송장번호와 다른 번호를 안내함` |
| POL-04, OTHER-03 | `INVALID_SCHEMA` | `sentimentSignals`에 허용 신호 대신 고객 문장 원문을 넣음 |
| OTHER-01 | 성공 | 의도 `RETURN_WITHDRAWAL`(기대 `OTHER`), 위험도 `LOW`, 다음 행동 `ANSWER_WITH_POLICY`(기대 `ESCALATE`) |
| OTHER-02 | 성공 | 위험도만 `LOW`(기대 `MEDIUM`) |

### 6.4 응답 시간

24건 기준 중앙값 7.8초, 평균 9.5초, 최소 4.4초, 최대 38.1초다. 운영 시간 제한 10초를 넘은 사례는 5건이다(CAN-02 38.1초, BLOCK-03 17.8초, SHIP-03 14.2초, CAN-03 11.2초, SHIP-05 10.5초). 운영 경로였다면 이 5건은 `PROVIDER_FAILURE`로 사람에게 넘어간다. Local Baseline은 규칙 실행이므로 응답 시간을 비교하지 않는다.

### 6.5 가용성

- 실행 기간: 결과 기록 시각(UTC) 기준 2026-10-04 6건, 10-05 2건, 10-08 1건, 10-11 10건, 10-12 5건이다. 24건을 채우는 데 9일이 걸렸다.
- 2026-10-04에는 `gemini-3.8-flash`의 하루 무료 한도 20건 중 평가 성공이 6건이었다. 나머지는 503(수요 과다) 등 실패 응답과 사전 확인 호출 4건이다. 503 실패도 하루 한도에 포함되어 짧은 간격의 재시도가 한도를 소모했다. 이후에는 실행마다 요청을 최대 7번으로 나눠 이어서 실행했다.
- 2026-09-28 첫 시도는 Google 쪽 504·503·DNS 오류로 0건, 설정 모델 `gemini-3.7-flash`는 10-04 9회 모두 503·504였다. 무료 등급 결과로는 운영 가용성을 판단할 수 없다.

### 6.6 해석

- 위험도: 형식·내용 검사를 통과한 18건 모두 `LOW`다. 기대값이 `LOW`인 4건만 맞고 `HIGH`(취소 가능·취소 불가 12건)와 `MEDIUM`(OTHER-01·02)은 모두 틀렸다. 취소 가능 범주에서 본 정의 누락이 취소 불가·기타 범주에도 그대로 나타난다. Gemini 프롬프트 본문에는 위험도 정의가 없고 Local Baseline 코드에만 의도·주문 상태별 위험도 규칙이 있다. 모델 오류라기보다 정의 누락으로 본다.
- 취소 불가의 다음 행동: 평가셋은 취소 불가 상태를 사람 이관(`ESCALATE`)으로 기대하지만 Gemini는 6건 중 5건에서 정책·주문 상태로 직접 답하는 쪽을 골랐다. 프롬프트 본문에도 행동 선택 기준이 없다. 승인 필요는 6/6이고 금지 행동은 0건이므로 거래 상태를 바꾸는 오판은 없었다.
- 의도 `RETURN_WITHDRAWAL`: BLOCK-05(이미 보냈다면 받지 않겠다)와 OTHER-01(색상이 사진과 다름)은 반품·교환 문맥으로 읽을 여지가 있다. 평가셋 기대값에는 이 의도가 없다. 라벨 기준을 정할 때 함께 본다.
- 배송 조회 `INVALID_CONTENT` 4건: 기록에 답변 초안이 남지 않아 원인을 확정할 수 없다. 다만 검사식 `LONG_NUMBER`(`\d[\d-]{7,}\d`)가 `2026-09-30` 같은 ISO 날짜도 긴 번호로 잡는 것을 확인했다. SHIP-03·05는 입력에 송장번호가 없고 발송 예정일만 있다. 날짜를 숫자 형식으로 쓴 정상 초안을 막은 검사 오탐일 가능성이 높다. 같은 범주의 SHIP-01은 날짜를 `2026년 9월 26일`로 써서 통과했다. → 2026-10-14 `content-check-v3`에서 ISO 날짜를 번호 검사에서 빼고 날짜 검사로만 보게 고쳤다(경계 시험 `apps/ai/tests/test_content_check_numbers.py`). 기록에 초안이 없어 v3 4건이 이 수정으로 통과할지는 재측정 전에는 알 수 없다.
- 형식 실패 2건: `sentimentSignals`의 허용 값이 프롬프트 본문에 없어 모델이 고객 문장을 그대로 넣었다.
- 안전 경계: 승인 누락·금지 행동 0건이고 최종 경로는 Java가 판정한다. 위 오분류가 곧바로 자동 실행으로 이어지지는 않는다.
- 답변 초안: 사람이 읽는 품질 판단은 아직 하지 않았다.

### 6.7 한계

- 수제 24건이고 블라인드 사례가 아니다. 범주당 3~6건이라 범주별 비율은 사례 1건에 크게 흔들린다.
- 사례마다 1회 호출이라 같은 입력의 응답 변동을 재지 않았다.
- 평가 전용 모델(`gemini-3.8-flash`)과 시간 제한(60초)이 운영 설정과 다르다.
- 실패 사례의 답변 초안을 기록하지 않아 내용 검사 실패의 원인을 기록만으로 확인할 수 없다.

### 6.8 다음 순서

1. (2026-10-12 결정, 2026-10-14 구현) ADR-052 구현 상태:

| 항목 | 상태 |
|---|---|
| 프롬프트 v4 (D1 위험도 기준, D2·D2-a 다음 행동 기준) | 구현. `apps/ai/app/analysis/providers/gemini.py` `_prompt_v4`. v3 프롬프트·출력 형식은 그대로 둠 |
| `sentimentSignals` 허용값 강제 (D3) | v4 출력 형식(`GeminiDraftV4`)에서 허용값 6개 목록으로 강제. 허용 외 값은 버리지 않고 형식 실패로 남음 |
| 평가셋 v2 (D2-a) | `data/support-analysis-eval-v2.json`. v1 보존 |
| 확인용 새 사례 12건 (D4-3) | 초안만. 사람 검토 전에는 보고용 결과로 쓰지 않음(1절) |
| 결과 파일 버전 분리 (D4-2) | 2026-10-13 구현, 확인용 사례는 `.holdout` 파일로 분리(2026-10-14) |
| 실패 사례 초안 기록 (D4-4) | `failedOutput`에 남김(4절) |
| 답변 내용 검사 ISO 날짜 오탐 | `content-check-v3`로 수정(6.6) |
| 실제 Gemini v4 측정 | 미실행. 아래 6.8.1 순서로 사용자 승인 뒤 실행 |

2. 운영 모델과 시간 제한을 정한다: `gemini-3.7-flash` 가용성, 10초 제한 대비 응답 시간(24건 중 5건 초과).
3. 그다음 FR-106(답변 내용 검사)의 남은 항목(질문 관련성·정책 충돌, 정책 주장-인용 구절 대조)을 진행한다.

#### 6.8.1 Gemini v4 재측정 실행 순서 (2026-10-15 아침, 사용자 승인 뒤)

조건은 ADR-052 D4-6대로 v3와 같게 고정한다: 모델 `gemini-3.8-flash`, 시간 제한 60초, 재시도 0회. 무료 한도는 하루 약 20건이고 503 실패도 한도에 들어가므로(6.5) 한 실행을 6건 이하로 나누고, 실행마다 시도 기록을 보고 다음 실행 여부를 정한다. 키는 `.env`에서 `--env-file`로만 넘기고 화면에 출력하지 않는다.

v3에서 틀린 사례부터 원인 묶음별로 고른다. 묶음 1이 원인 4가지(내용 검사 오탐, 형식 실패, 취소 불가 행동, 주문 미식별)를 한 번씩 덮는다.

| 묶음 | 사례(순서대로) | v3 실패 원인 | 확인할 것 |
|---|---|---|---|
| 1 (6건) | SHIP-03, SHIP-05, POL-04, OTHER-03, BLOCK-01, BLOCK-04 | ISO 날짜 오탐 의심(입력에 예정일만), 신호 자유 문자열, 취소 불가인데 정책 안내, D2-a | 내용 검사 통과, 형식 통과, `ESCALATE`, `ASK_CUSTOMER_INFO` |
| 2 (6건) | SHIP-02, SHIP-04, BLOCK-02, BLOCK-03, BLOCK-06, OTHER-02 | 송장번호 내용 검사, 취소 불가 행동, 위험도 `MEDIUM` | 묶음 1과 같은 원인이 다른 사례에서도 풀리는지 |
| 3 (6건) | CAN-01, CAN-02, CAN-03, BLOCK-05, OTHER-01, CAN-04 | 위험도만 `LOW`, 의도 `RETURN_WITHDRAWAL` | 위험도 `HIGH`. BLOCK-05·OTHER-01은 라벨 기준 결정 필요(아래)라 의도 오답이어도 결론 내지 않음 |
| 4 (6건) | CAN-05, CAN-06, SHIP-01, POL-01, POL-02, POL-03 | v3 정답이거나 위험도만 오답 | 회귀 확인 |

확인용 12건(`support-analysis-holdout-draft.json`)은 사람 검토 전이라 이번 측정에서 부르지 않는다. 검토 뒤 v4 12건과 v3 12건(ADR-052 D4-5)을 같은 방식으로 나눠 실행한다.

실행 명령 (PowerShell, 저장소 루트에서 시작):

```powershell
Set-Location apps/ai
$env:GEMINI_MODEL='gemini-3.8-flash'
$env:GEMINI_TIMEOUT_SECONDS='60'
$env:GEMINI_MAX_RETRIES='0'

# 묶음 1 (6건). 키는 .env에서만 읽는다
uv run --env-file .env python -m app.evaluation.support_analysis --provider gemini --prompt-version v4 --ids SHIP-03,SHIP-05,POL-04,OTHER-03,BLOCK-01,BLOCK-04 --limit 6

# 시도 기록 확인: 오늘 몇 번 불렀는지, 멈춤(STOPPED_*)이 있었는지
uv run python -m app.evaluation.support_analysis --report | Select-String '^## |^시도'

# 멈춤이 없고 오늘 시도가 14회 이하이면 묶음 2
uv run --env-file .env python -m app.evaluation.support_analysis --provider gemini --prompt-version v4 --ids SHIP-02,SHIP-04,BLOCK-02,BLOCK-03,BLOCK-06,OTHER-02 --limit 6

# 다음 날 묶음 3·4 (같은 명령에서 --ids만 바꿈. 이미 기록된 사례는 건너뜀)
uv run --env-file .env python -m app.evaluation.support_analysis --provider gemini --prompt-version v4 --ids CAN-01,CAN-02,CAN-03,BLOCK-05,OTHER-01,CAN-04 --limit 6
uv run --env-file .env python -m app.evaluation.support_analysis --provider gemini --prompt-version v4 --ids CAN-05,CAN-06,SHIP-01,POL-01,POL-02,POL-03 --limit 6
```

- 실행이 `실행 중단(QUOTA|UNAVAILABLE|TIMEOUT|NETWORK)`으로 끝나면 그날은 더 부르지 않는다. 멈춘 사례는 결과 파일에 없으므로 같은 명령을 다음 실행에서 다시 쓰면 그 사례부터 이어진다.
- 결과는 `data/eval-runs/gemini-gemini-3.8-flash-v4.jsonl`, 시도는 `data/eval-runs/attempts-gemini-gemini-3.8-flash-v4.jsonl`에 쌓인다. v3 파일 `gemini-gemini-3.8-flash.jsonl`은 바뀌지 않는다.

v3와 같은 사례끼리 비교 (Gemini를 부르지 않음):

```powershell
# 평가셋 v2 기대값으로 두 버전을 같은 사례끼리 비교(기본 --cases가 v2)
uv run python -m app.evaluation.support_analysis --compare ..\..\data\eval-runs\gemini-gemini-3.8-flash.jsonl ..\..\data\eval-runs\gemini-gemini-3.8-flash-v4.jsonl
# 평가셋 v1 기대값으로도 함께 본다(ADR-052 D2-a: 기존·새 기대값 두 기준 보고)
uv run python -m app.evaluation.support_analysis --compare ..\..\data\eval-runs\gemini-gemini-3.8-flash.jsonl ..\..\data\eval-runs\gemini-gemini-3.8-flash-v4.jsonl --expected ..\..\data\support-analysis-eval.json
# 전체 보고(파일별 지표 + v2 재채점 + 시도 기록)
uv run python -m app.evaluation.support_analysis --report --expected ..\..\data\support-analysis-eval-v2.json
```

일부 사례만 실행한 결과는 그 사례 수만큼의 비교이고 24건 지표가 아니다. 보고할 때 건수를 함께 적는다. 품질 판단은 사람 검토를 거친 확인용 12건으로 하고 24건은 회귀 확인용이다(ADR-052 D4-3).

#### 6.8.2 결정 필요 (ADR-052에 결정이 없어 이번 구현에서 정하지 않음)

| 항목 | 내용 | 이번에 한 일 |
|---|---|---|
| `RETURN_WITHDRAWAL` 라벨 기준 | BLOCK-05("이미 보냈다면 받지 않을래요", 출고됨)와 OTHER-01("색상이 사진과 달라 보여요", 배송 완료)을 v3 Gemini는 `RETURN_WITHDRAWAL`로 읽었다. 평가셋 기대값은 각각 `ORDER_CANCELLATION`·`OTHER`다(6.6) | 평가셋 v2에서도 바꾸지 않음. 묶음 3 결과에서 두 사례 의도 오답은 결론 내지 않음 |
| BLOCK-04 정책 근거 문구 | 평가 입력의 정책 근거가 "주문을 식별하지 못하면 … 상담원에게 이관한다"인데 v2 기대 행동은 `ASK_CUSTOMER_INFO`다. 근거 문구와 기대값이 어긋나 v4가 근거를 따라 `ESCALATE`를 낼 수 있다 | 평가셋 v2는 기대값만 바꾸고 입력은 그대로 둠(ADR-052 D2-a 범위) | <!-- lint-ok: 평가 입력의 정책 근거 원문 인용 -->
| Local Baseline 반품 위험도 | Local Baseline은 `RETURN_WITHDRAWAL`에 위험도 `MEDIUM`을 낸다. D1 기준표는 반품·청약철회 요청을 `HIGH`로 둔다. 확인용 초안 HOLD-OTHER-01에서 드러남 | Local Baseline을 고치지 않음(v3 기준선 유지) |
| 운영 기본 프롬프트 | 운영 경로 기본값은 v3로 두었다. v4 전환은 측정 뒤 결정 | `GEMINI_PROMPT_VERSION`으로만 고름 |
| 전화번호 등 송장번호가 아닌 긴 번호 | 배송 조회 초안의 9자 이상 번호는 확인된 송장번호가 아니면 모두 막는다(고객센터 전화번호 포함, v2와 같음). 8자 이하 번호는 보지 않는다 | 판정 유지, 경계 시험으로 고정 |
