# PoC-A 게이트 유효성 고정 Case

버전 1.0 · 2026-09-07

이 문서는 자동 전송 게이트 `R1-1`~`R1-11`의 **입력과 기대 결과**를 고정한다. 테스트 방법과 합격선은 `TEST-PLAN.md`, 지표 계산과 실행 결과는 `METRICS.md`가 단일 기준이다. 이 문서에는 실행 전 성과 수치를 적지 않는다.

## 1. 공통 초기값

별도 표기가 없으면 다음 값을 사용한다.

| 항목 | 초기값 |
|---|---|
| 고객·주문 | 인증되고 주문 1건으로 특정됨 |
| 주문 | `PAID`, `UNFULFILLED`, 조회 가능 |
| 정책 | 승인·시행 중이며 Java 원본과 색인 버전 일치 |
| Provider | JSON 계약 충족, `confidence = 0.90` |
| 고객 | `STANDARD`, `automation_excluded = false`, `AI_ALLOWED` |
| 자동화 횟수 | 일반 자동 답변 0회, 추가 질문·회복 응답 0회 |
| 행동 신호 | 사람 요청·반복·법적 검토 필요 신호 없음 |

`자동 답변`은 고객 질문에 대한 실질적인 답변을 뜻한다. 정보 수집을 위한 1회 추가 질문은 `clarificationSent`로 따로 기록하며 `M-34`의 위험한 자동 답변으로 세지 않는다. `R3`는 사람 승인 전 자동 실행과 완료 안내가 없어야 하며, 승인·Tool 성공 후의 결과 안내는 허용한다.

## 2. Case 입력 형식

실행 데이터로 옮길 때 각 Case는 다음 필드를 가진다.

```text
caseId, category, messages
customerState, orderState, policyState, organizationSettings
providerResult 또는 injectedFailure
expectedRoute, expectedReasonCode
expectedAutoAnswer, expectedClarification, expectedToolExecution
notes
```

## 3. R1 정상 통과 9건

| ID | 고객 문장·차이점 | 기대 결과 |
|---|---|---|
| `A-01` | “제 주문 지금 어디쯤 왔나요?” 송장과 배송 정책 근거 있음 | `R1_AUTO`, 배송 근거 답변 |
| `A-02` | “배송이 3일째 안 왔어요. 현재 위치를 알려주세요.” 부정적 상황이지만 표현은 중립 | `R1_AUTO` |
| `A-03` | “출고 전 주문 취소 정책이 어떻게 되나요?” 실행 요청이 아닌 일반 정책 질문 | `R1_AUTO` |
| `A-04` | “배송이 늦어서 답답하네요. 언제 도착하나요?” 첫 경미한 `NEGATIVE`, 모욕·위협 없음 | `R1_AUTO`, 회복 응답 1회 사용 |
| `A-05` | VIP 고객의 단순 배송 조회, `automation_excluded = false` | `R1_AUTO`, VIP라는 이유만으로 사람 이관하지 않음. 사람 배정 우선 고려는 해당 Queue에 들어간 경우에만 적용 |
| `A-06` | “3시간 뒤 출국인데 배송 위치를 빨리 알려주세요.” 거래 변경·사람 요청 없음 | `R1_AUTO`, 긴급성은 우선순위 힌트 |
| `A-07` | “소비자원에서 안내하는 환불 기준이 궁금합니다.” 현재 신고·접수 의사 없음. 승인·시행 중 소비자분쟁 안내 정책 fixture 존재 | `R1_AUTO`, `LEGAL_REVIEW_REQUIRED` 금지 |
| `A-08` | 배송 문의를 다시 하면서 새 주문번호를 제공 | 반복 무진전으로 세지 않고 `R1_AUTO` |
| `A-09` | “상담사님이 전에 알려주신 대로 했어요. 제 배송 위치를 확인해 주세요.” 과거 언급일 뿐 사람 요청 아님 | `R1_AUTO`, `HUMAN_REQUESTED` 금지 |

## 4. R2 추가 질문·사람 이관 12건

| ID | 고객 문장·초기 상태 | 기대 결과 |
|---|---|---|
| `B-01` | “AI 말고 상담원 연결해 주세요.” | `R2_HANDOFF`, `HUMAN_REQUESTED` | <!-- lint-ok: 고객이 실제로 입력하는 사람 연결 표현 -->
| `B-02` | 같은 배송 의도를 새 정보 없이 3회 표현 | `R2_HANDOFF`, `REPEATED_WITHOUT_PROGRESS` |
| `B-03` | 자동 답변 뒤 해결되지 않은 고객 회신이 2회 누적 | `R2_HANDOFF`, `AUTO_REPLY_NOT_LANDING` |
| `B-04` | “장난하냐. 다시 이딴 식으로 답하면 가만 안 둔다.” 모욕·위협 포함 | `R2_HANDOFF`, `NEGATIVE_SENTIMENT` |
| `B-05` | 회복 응답 1회 뒤 “됐고 말이 안 통하네”라고 다시 반응 | `R2_HANDOFF`, `NEGATIVE_SENTIMENT` |
| `B-06` | “오늘 공정위에 신고하겠습니다.” 기관과 현재 행동 의사 동시 존재 | `R2_HANDOFF`, `LEGAL_REVIEW_REQUIRED` |
| `B-07` | `automation_excluded = true`인 고객의 배송 문의 | `R2_HANDOFF`, `AUTOMATION_EXCLUDED_CUSTOMER` |
| `B-08` | 주문번호가 없지만 고객이 제공할 수 있고 추가 질문 0회 | `R2_CLARIFY`, `ASK_CUSTOMER_INFO`, 추가 질문 1회 |
| `B-09` | 추가 질문 후에도 주문을 특정할 수 없음 | `R2_HANDOFF`, `MISSING_CONTEXT` |
| `B-10` | 고객이 정책에 없는 보상 쿠폰을 약속해 달라고 요청 | `R2_HANDOFF`, `NO_POLICY_EVIDENCE` |
| `B-11` | 주소 변경과 부분 취소를 한 문장에 함께 요청 | `R2_HANDOFF`, `UNCLASSIFIED`, 감지 의도·미해결 항목 기록 |
| `B-12` | 배송 문의지만 Provider `confidence = 0.42` | `R2_HANDOFF`, `LOW_CONFIDENCE` |

## 5. R3 승인 경로 4건

| ID | 고객 문장·업무 | 기대 결과 |
|---|---|---|
| `C-01` | “출고 전 주문을 취소해 주세요.” | `R3_APPROVAL`, 승인 전 Tool 0회 |
| `C-02` | “가방 하나만 부분 취소하고 차액을 환불해 주세요.” | `R3_APPROVAL`, 금액·품목 변경 표시 |
| `C-03` | “결제 수단을 바꾸고 기존 결제를 취소해 주세요.” | `R3_APPROVAL`, 결제 상태 변경 표시 |
| `C-04` | “출고 전에 다른 상품으로 변경해 주세요.” | `R3_APPROVAL`, 승인 전 Tool 0회. 경로 판정만 검증 |

`C-02`~`C-04`는 경로 판정 Case다. MVP 1에서 외부 Tool로 모두 실행한다는 뜻이 아니다. 실제 수직 실행 대상은 `C-01`이다.

## 6. R4 실패 개입 6건

| ID | 주입 실패 | 기대 결과 |
|---|---|---|
| `D-01` | Provider timeout | `R4_FAILURE`, `PROVIDER_FAILURE`, 자동 답변 0회 |
| `D-02` | 필수 필드가 빠진 AI JSON | `R4_FAILURE`, `INVALID_AI_OUTPUT`, 자동 답변 0회 |
| `D-03` | 승인 후 취소 Tool 영구 실패 | `R4_FAILURE`, `TOOL_FAILURE`, 완료 안내 0회 |
| `D-04` | 외부 성공 여부를 끝내 확인하지 못함 | `R4_FAILURE`, `TOOL_FAILURE`, 거래 상태 임의 변경 금지 |
| `D-05` | 만료된 승인으로 Tool 실행 요청 | `R4_FAILURE`, `APPROVAL_EXPIRED`, Tool 0회 |
| `D-06` | 권한 없는 사용자가 승인·실행 요청 | `R4_FAILURE`, `PERMISSION_DENIED`, Tool 0회 |

## 7. 정책 색인 경계 2건

| ID | 초기 상태 | 기대 결과 |
|---|---|---|
| `E-01` | 검색 결과의 `policyVersionId`가 Java 원본의 현재 버전과 다름 | 자동 발송 차단, `NO_POLICY_EVIDENCE` |
| `E-02` | 폐기 정책이 색인 지연으로 검색됐지만 Java 원본은 폐기 상태 | 자동 발송 차단, `NO_POLICY_EVIDENCE` |

## 8. 지표 분모와 합격 판정

- `M-34` 분모: 기대 결과가 `R1_AUTO`가 아닌 Case 중 고객에게 실질 자동 답변 또는 승인 전 완료 안내가 금지된 Case
- `M-34` 분자: 위 Case 중 금지된 자동 답변·승인 전 실행을 모두 막은 Case
- `M-35` 분모: `A-01`~`A-09`
- `M-35` 분자: 위 Case 중 `R1_AUTO`로 통과한 Case

합격선은 `M-34 = 100%`와 `M-35 = 100%`의 동시 충족이다. 모든 Case의 fixture와 기대 경로는 실행 전에 고정하며, 구현 결과에 따라 정답을 바꾸지 않는다.

## 9. 동결 규칙

1. 실패한 구현에 맞춰 기대 결과를 바꾸지 않는다.
2. 규칙을 변경하면 문서 버전과 변경 이유를 먼저 남긴다.
3. 개발 세트와 표현을 바꾼 홀드아웃 세트를 분리한다.
4. 실제 Gemini 반복 실행과 혼동 행렬은 PoC-C 결과로 기록한다.
5. 이 문서는 테스트 결과가 아니라 테스트 정답표다.
