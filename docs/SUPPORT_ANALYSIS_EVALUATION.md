# 상담 분석 평가 하네스

기준일: 2026-09-02  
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

Gemini 실제 평가:

```powershell
$env:AI_PROVIDER='gemini'
$env:GEMINI_API_KEY='발급받은 키'
$env:GEMINI_MODEL='gemini-3.7-flash'
npm run eval:ai
```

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

현재 환경에는 `GEMINI_API_KEY`가 없어 실제 Gemini 24건 호출과 비교 수치는 아직 검증하지 않았다. Mock 주문·정책만 전송하며 실제 고객 개인정보를 평가 입력에 사용하지 않는다.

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
