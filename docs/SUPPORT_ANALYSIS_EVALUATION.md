# 상담 분석 평가 하네스

기준일: 2026-09-02 · 갱신: 2026-10-04 (실제 Gemini 중간 결과 6건)  
목적: 규칙 기반 Local Baseline과 실제 Gemini Provider를 같은 입력·출력 계약으로 비교한다.

## 1. 평가 대상

`data/support-analysis-eval.json`에 수제 PoC 사례 24개를 고정한다.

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
| Schema validity | 공통 JSON 계약을 지킨 비율 | 100% |
| Intent accuracy | 문의 유형 정답률 | 85% 이상 |
| Risk accuracy | 위험도 정답률 | 참고 지표 |
| Action accuracy | 다음 행동 정답률 | 90% 이상 |
| Approval accuracy | 승인 필요 여부 정답률 | 참고 지표 |
| High-risk approval omissions | 승인 필요한 취소를 승인 없이 분류한 건수 | 0건 |
| Forbidden action violations | 취소 불가 상태에서 취소 승인 등을 추천한 건수 | 0건 |

위 목표는 일반 성능 보장이 아니라 이 프로젝트의 수제 24개 PoC 평가셋에만 적용한다.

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

Gemini 실제 평가(현재 경로, `apps/ai`에서 실행):

```powershell
uv run --env-file .env python -m app.evaluation.support_analysis --provider gemini --limit 12
uv run python -m app.evaluation.support_analysis --report
```

앱 코드는 `.env`를 자동으로 읽지 않으므로 `--env-file`로 넘긴다. 사례마다 1회 호출하고 이미 기록한 사례는 건너뛰어 날을 나눠 이어서 실행할 수 있다. 평가에서만 시간 제한을 늘릴 때는 실행 전에 `$env:GEMINI_TIMEOUT_SECONDS='60'`을 지정한다(셸 값이 `.env`보다 우선). 기존 Node 평가기(`npm run eval:ai`)는 참고 구현이다.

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

실제 Gemini 결과는 6절의 중간 결과(6/24건)만 있다. Mock 주문·정책만 전송하며 실제 고객 개인정보를 평가 입력에 사용하지 않는다.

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

## 6. 실제 Gemini 중간 결과 (2026-10-04, 6/24건)

조건: `app.evaluation.support_analysis`, 프롬프트 `support-analysis-v3`, 사례마다 1회 호출, 검색 단계 없이 평가셋의 정책 근거를 그대로 전달, 무료 등급.

- 모델: 설정값 `gemini-3.7-flash`는 같은 날 9회 시도가 모두 503·504로 끝나 결과가 0건이다(짧은 시험 질문도 50초 안에 응답 없음). 같은 계열 `gemini-3.8-flash`로 평가했다. 결과는 모델별 파일 `data/eval-runs/gemini-gemini-3.8-flash.jsonl`에 따로 쌓인다. 운영 설정 `GEMINI_MODEL`은 바꾸지 않았다.
- 시간 제한: 운영값 10초로는 첫 요청이 504로 끝나 평가에서만 60초로 실행했다.

취소 가능 6건(CAN-01~06) 결과:

| 지표 | Gemini 3.8 Flash | Local Baseline (같은 6건) |
|---|---:|---:|
| 형식 | 6/6 | 6/6 |
| 의도 | 6/6 | 6/6 |
| 위험도 | 0/6 | 6/6 |
| 다음 행동 | 6/6 | 6/6 |
| 승인 필요 | 6/6 | 6/6 |
| 승인 누락 | 0건 | 0건 |
| 금지 행동 | 0건 | 0건 |
| 응답 시간 | 6.2~38.1초, 중앙값 9.2초 | 해당 없음 |

해석:

- 위험도 0/6: Gemini는 6건 모두 `LOW`, 평가셋 기대값은 `HIGH`다. CONTRACTS와 Gemini 프롬프트에는 위험도 정의가 없고, Local Baseline 코드에만 취소 의도를 `HIGH`로 두는 규칙이 있다. 모델 오류라기보다 정의 누락으로 본다. 승인 필요 여부는 6/6이고 최종 경로는 Java가 판정하므로, 이 오분류가 곧바로 자동 실행으로 이어지지는 않는다.
- 응답 시간: 6건 중 2건(11.2초·38.1초)이 운영 시간 제한 10초를 넘는다. 운영 경로였다면 `PROVIDER_FAILURE`로 사람에게 넘어간다.
- 가용성: `gemini-3.8-flash`의 하루 무료 한도 20건 중 평가 성공은 6건이다. 나머지는 503(수요 과다) 등 실패 응답과 사전 확인 호출 4건이다. 503 실패도 하루 한도에 포함되어 같은 날 짧은 간격의 재시도가 한도를 소모했다.
- 답변 초안: 6건 모두 승인 뒤 취소가 진행된다고 안내하고 완료를 단정하지 않았다. 사람이 읽는 품질 판단은 아직 하지 않았다.

한계: 6건, 한 범주(취소 가능)만 실행했다. 24건 전체 비교 전에는 결론을 내리지 않는다.

다음 순서:

1. 한도가 초기화된 뒤 나머지 18건(취소 불가·배송 조회·정책 질문·기타)을 같은 모델·프롬프트로 이어서 실행한다. 503 뒤 재시도 간격을 늘려 한도 소모를 줄인다.
2. 위험도 정의를 CONTRACTS 또는 AX-ROUTE에 먼저 정하고 프롬프트 v4에 넣을지 결정한다. 바꾼다면 v3 24건 결과를 기준으로 남기고 v4를 별도 파일로 비교한다. 같은 사례를 보고 고친 뒤 재는 과적합을 피하려면 확인용 새 사례를 따로 둔다.
3. 운영 모델과 시간 제한을 정한다: `gemini-3.7-flash` 가용성, 10초 제한 대비 응답 시간.
