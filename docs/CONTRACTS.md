# RelayOps 스택 간 계약

이 문서는 **Next.js / Java / Python 세 스택 사이 입출력과 책임 경계의 기준**이다. 업무 규칙과 인수 조건은 문서 지도에 지정된 원본을 함께 따른다.
승인된 계약을 공유하면 서로의 내부 구현을 몰라도 작업할 수 있다. 문서에 적혀 있다는 사실만으로 검토 중인 변경이 승인된 것은 아니다.
계약 변경안과 영향을 먼저 보고하고 사용자 승인 후 ADR과 관련 설계를 맞춘다. 실제 코드 반영과 검증은 별도 구현 작업이며, 지원 현황은 `IMPLEMENTATION_GAP_AUDIT.md`에서 확인한다.

> **2026-09-23 확정 (ADR-044):** 아래 2026-09-12 검토 대기 3건(`summary` 필수화, 입력 `messages[].id`와 감정 근거 ID 참조 규칙, `ESCALATED` 읽기 전용)과 4.2.1·4.2.2 구체안을 사용자가 설계대로 확정했고 같은 날 코드에 반영했다. 아래 인용은 당시 경계 기록으로 남긴다.

> **2026-09-12 승인 경계 (당시 기록. 2026-09-23 ADR-044로 확정됨):** 4.1의 `summary` 필수화, 입력 `messages[].id`와 감정 근거 ID 참조 규칙, 7절의 `ESCALATED` 읽기 전용 호환·신규 쓰기 제한은 앞선 문서 수정에서 추가한 **검토 대기 제안**이다. 예시와 표는 제안을 포함하며 현재 구현 계약을 증명하지 않는다. 아래 제안만으로 필수 필드·DB enum·기존 데이터·테스트를 변경하지 않는다. 요약 제공·사람 이관 후 처리 지속이라는 기존 업무 원칙과 구체적인 API·호환성 선택을 구분한다. 승인 상태는 [ADR-036](DECISIONS.md#adr-036-고객-중심-상담-원칙과-현재-mvp의-문서-기준을-통일한다)을 따른다.

> **2026-09-14 승인 경계:** `R3_APPROVAL`은 유지하되 Java가 `requiredAuthority = AGENT | MANAGER`를 결정한다. 출고 전 전체 취소의 표준 조건은 담당 상담사가 실행 확인하고, 정책이 허용한 예외·위임 한도 초과만 운영 관리자 권한을 가진 팀장이 승인한다. 2026-09-25 코드·DB에 반영했다(V7, `approvals.required_authority`). 역할 전환 화면과 역할별 E2E는 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md)에서 추적한다.

> **2026-10-12 확정 (ADR-053):** 10절 MVP 2~3 계약, 9절의 권한·현재 값 규칙·교정 종류 보완, 4절의 위험도·다음 행동 기준(ADR-052, 결정 9로 채택)을 사용자가 확정했다. 확정은 구현 완료가 아니다. 단계별 코드 반영은 별도 구현 작업이며 지원 현황은 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md)에서 확인한다.

## 0. 세 줄 요약

```
Next.js  →  Java  →  Python
   화면      원장      제안
```

- **Next.js는 Java만 호출한다.** Python을 직접 호출하지 않는다.
- **Python은 Java나 원장을 역호출하지 않는다.** Java가 필요한 맥락을 전부 밀어넣어 Python을 호출하고, Python은 분석 제안만 돌려준다.
- **Java만 원장을 쓴다.** 상태 변경·거래 결정·Tool 실행·감사 이력은 전부 Java 안에서 일어난다.

## 1. 책임 경계

### Java (Spring Boot) — 원장의 주인

| 책임 | 내용 |
|---|---|
| 업무 원장 | 고객, Case, 메시지, 주문·결제·출고, 정책 원본·버전, 승인, Tool 실행, 감사·Outbox |
| 상태 전이 | `IN_PROGRESS · SNOOZED · RESOLVED · CLOSED` 허용 전이만 통과 |
| **법정 기한 판정** | 청약철회 7일, 제외 사유 4종, 반품비 부담 주체, 환급 3영업일. **AI가 판정하지 않는다** |
| 자동 답변 최종 게이트 | `R1-1`~`R1-11`을 Java가 원장 사실·정책·권한·상한으로 검사. Python 제안을 거부할 수 있다. |
| 거래 결정 경계 | Java가 `AGENT` 또는 `MANAGER` 권한을 정하고 해당 사람의 결정 없이 상태 변경 Tool을 실행하지 않는다 |
| 멱등성·재시도·대사 | 외부 Tool 실행의 안전 보장 |
| 정책 인덱싱 지시 | 승인·시행 중 정책만 Python에 보낸다 |

### Python (FastAPI + LangChain + LangGraph) — 판단의 제안자

| 책임 | 내용 |
|---|---|
| 문의 분석 | 의도, 엔티티 추출, 확신도, 위험도, 답변 문안 |
| 모델·검색 조합 | LangChain으로 Provider와 구조화 출력을 연결하고, FTS 기반 정책 검색 결과를 생성 입력에 제공하는 RAG를 구성 |
| 정책 검색 | Java가 보낸 정책만 인덱싱하고 검색. 원본은 갖지 않는다 |
| 분석 워크플로 | LangGraph로 한 요청 안의 분류·검색·검색어 보정 최대 1회·생성·검사를 조정. 검사 내용과 실패별 처리는 REQUIREMENTS 4절을 따름 |
| 평가 | 고정 평가셋, 프롬프트 버전 관리 |
| VOC 의견 조각 제안 (MVP 2) | 원문에서 의견 조각·원문 구간·분류를 제안. 검사와 저장은 Java(9절) |

**Python이 하지 않는 것:** 원장 조회·수정, 상태 전이, 승인, Tool 실행, 법정 기한 계산, 고객에게 직접 발송.

### Next.js — 두 개의 화면

| 화면 | 내용 |
|---|---|
| 상담사 콘솔 | 상담함 Queue, 상담 상세, 상담사 실행 확인·팀장 예외 승인, 실행 이력 |
| 고객 화면 | 문의 접수, 처리 상태, 답변 수신, 해결 여부 선택 |

**Next.js가 하지 않는 것:** 판단 로직, 상태 전이 규칙, Python 직접 호출.

## 2. 왜 이렇게 나누는가

### 2.1 AI가 원장을 못 만지는 것을 네트워크로 강제한다
Python 프로세스에는 DB 접속 정보가 없다. 코드 규칙이 아니라 **배포 구조**로 막힌다.
Python이 아무리 잘못된 판단을 내려도 원장을 바꿀 방법이 없다.

### 2.2 폐기 정책이 답변 근거로 확정되지 않게 이중 검증한다
Python은 정책 원본을 갖지 않는다. **Java가 승인·시행 중 정책만 골라서 밀어 넣는다.** 다만 인덱스 갱신 지연이나 삭제 실패 가능성까지 없다고 가정하지 않는다.

검색 결과는 `policyId`, `policyVersionId`, `indexVersion`을 반환하고, Java가 자동 발송 직전에 현재 승인·시행 상태와 버전을 다시 대조한다. 불일치하면 `NO_POLICY_EVIDENCE`로 중단한다.

### 2.3 법정 기한은 결정론적이므로 AI에게 맡기지 않는다
수령일 + 7일은 계산이지 판단이 아니다. LLM이 날짜를 세게 하면 틀릴 수 있고 재현도 안 된다.
**Java가 계산해서 판정 결과를 주고, Python은 그 결과를 문장으로 만든다.**

### 2.4 Python은 의미를 제안하고 Java가 실행을 게이트한다
Python이 `recommendedAction`으로 자동 답변을 제안해도 Java가 목표 계약의 `R1-1`~`R1-11`을 원장 사실·화이트리스트·정책 버전·권한·상한으로 검사한다. Java가 문의 의미를 독립적으로 재분류한다는 뜻은 아니다.

하나라도 미달이면 해결 답변을 자동 발송하지 않는다. 고객 정보만 부족하고 추가 질문이 허용되면 R2의 질문을 보낼 수 있다. **AI 출력은 실행 판단의 입력이지 실행 권한이 아니다.** 경로는 `AX-ROUTE.md`, 구현 지원 여부는 `IMPLEMENTATION_GAP_AUDIT.md`를 따른다.

## 3. Next.js → Java API

인증은 공개 배포 Gate 항목이다. 로컬 구현은 `X-Organization-Id`와 `X-Actor-Id` 또는 `X-Customer-Id` 헤더를 사용하되, 역할은 요청에서 받지 않고 Java가 `organization_members`와 고객 소유권을 조회해 검증한다. 공개 배포에서는 이 헤더를 신뢰하지 않고 인증 세션에서 같은 값을 주입한다.

고객 화면과 콘솔은 다른 앱이다(ADR-055). 고객 화면 앱은 3.2의 `/api/customer/…`만, 콘솔 앱은 3.1·9·10절의 `/api/console/…`만 부른다. Java는 `/api/customer/…`에 `X-Actor-Id`가 오거나 `/api/console/…`에 `X-Customer-Id`가 오면 403 `SURFACE_MISMATCH`로 거절한다.

### 3.1 상담사 콘솔

| 메서드 | 경로 | 용도 |
|---|---|---|
| `GET` | `/api/console/bootstrap` | 조직·사용자·상담 목록·Queue 건수 |
| `GET` | `/api/console/conversations/{id}` | 상담 상세 (메시지·주문·정책·분석·승인·이력) |
| `PATCH` | `/api/console/conversations/{id}/status` | 상태 전이 |
| `PATCH` | `/api/console/conversations/{id}/assignee` | 담당자 배정 |
| `POST` | `/api/console/conversations/{id}/messages` | 상담사 답변·내부 메모 |
| `PATCH` | `/api/console/messages/{id}` | 본인 메시지 수정 |
| `DELETE` | `/api/console/messages/{id}` | 소프트 삭제 |
| `POST` | `/api/console/conversations/{id}/cancellation-requests` | 취소 승인 요청 |
| `POST` | `/api/console/approvals/{id}/decision` | 승인·거절 |
| `POST` | `/api/console/task-runs/{id}/reconcile` | 실패 Tool 재실행·대사 |
| `GET` | `/api/console/queues` | 행동 기준 Queue 6종 |
| `GET` | `/api/console/kpis` | 운영 지표 |

### 3.2 고객 화면

| 메서드 | 경로 | 용도 |
|---|---|---|
| `GET` | `/api/customer/conversations/bootstrap` | 현재 테스트 고객과 본인 문의 목록 |
| `POST` | `/api/customer/conversations` | 문의 접수 |
| `GET` | `/api/customer/conversations/{id}` | 문의 상세 (공개 메시지만) |
| `POST` | `/api/customer/conversations/{id}/messages` | 고객 추가 회신 |
| `POST` | `/api/customer/conversations/{id}/resolution` | 해결 여부 선택 |
| `POST` | `/api/customer/conversations/{id}/satisfaction` | 종료 뒤 선택적 만족도 1회 제출 |

고객 응답에 **내부 메모·SYSTEM 로그·AI 확신도·이관 사유 코드를 절대 포함하지 않는다.**

### 3.3 고객 화면에 나가는 처리 단계

Java가 계산해서 내려준다. Next.js는 표시만 한다.

```
IN_PROGRESS           접수되어 담당자가 확인할 예정입니다
AI_PROCESSING         AI가 문의를 처리하고 있습니다
WAITING_APPROVAL      담당자 승인을 기다리고 있습니다
AGENT_REVIEW          상담사 확인이 필요한 문의입니다
WAITING_CUSTOMER      추가 정보를 기다리고 있습니다
AWAITING_CONFIRMATION 답변이 도착했습니다. 해결 여부를 알려주세요
CLOSED                상담이 종료되었습니다
```

## 4. Java → Python API

Java가 호출하는 쪽이다. Python은 절대 Java를 호출하지 않는다.

### 4.1 상담 분석

`summary`(비어 있으면 안 됨)와 입력 `messages[].id`는 필수다(2026-09-23 확정).

```
POST /ai/analyze
```

요청 — Java가 필요한 맥락을 **전부** 넣는다. Python은 추가 조회를 하지 않는다.

```json
{
  "conversationId": 42,
  "messages": [
    { "id": 101, "senderType": "CUSTOMER", "body": "...", "createdAt": "..." }
  ],
  "customer": { "id": 1, "tier": "VIP", "authenticated": true },
  "order": {
    "id": 7, "orderNumber": "ORD-260828-1042",
    "financialStatus": "PAID", "fulfillmentStatus": "UNFULFILLED",
    "paymentMethod": "CARD", "placedAt": "...", "deliveredAt": null,
    "carrier": "대한택배", "trackingNumber": "…", "expectedShipDate": "2026-09-30", "shippedAt": null,
    "cancellable": true
  },
  "legalJudgment": {
    "withdrawalDeadline": null,
    "withdrawalExpired": false,
    "exclusionReasons": [],
    "returnShippingBearer": null,
    "refundDueAt": null
  },
  "policyQuery": "주문 취소"
}
```

응답 — 제안이지 결정이 아니다.

```json
{
  "runId": "…",
  "summary": "고객이 출고 전 주문 취소를 요청했다. 취소 승인과 실행은 아직 완료되지 않았다.",
  "intent": "ORDER_CANCELLATION",
  "csType": "UNKNOWN",
  "confidence": 0.82,
  "sentiment": "NEUTRAL",
  "sentimentSignals": [],
  "signalMessageIds": [],
  "riskLevel": "HIGH",
  "recommendedAction": "REQUEST_CANCELLATION_APPROVAL",
  "requiresApproval": true,
  "draftResponse": "…",
  "evidence": [
    {
      "policyId": 3,
      "policyVersionId": 8,
      "version": "v3",
      "indexVersion": "policy-index-v4",
      "sourceRef": "POL-CANCEL-03#2",
      "excerpt": "…"
    }
  ],
  "provider": "gemini",
  "model": "…",
  "promptVersion": "support-analysis-v3",
  "durationMs": 812
}
```

`intent` 허용값: `ORDER_CANCELLATION · SHIPPING_STATUS · POLICY_QUESTION · RETURN_WITHDRAWAL · OTHER`
`csType` 허용값: `A1~A3 · B1~B5 · C1~C6 · D1~D7 · E1~E6 · UNKNOWN` (27유형 + UNKNOWN, 기본값 `UNKNOWN`)
`sentiment` 허용값: `POSITIVE · NEUTRAL · NEGATIVE`
`sentimentSignals` 허용값: `HONORIFIC_BREAK · SARCASM · CONVERSATION_SHUTDOWN · PROFANITY · THREAT · REPEATED_PUNCTUATION`
`recommendedAction` 허용값: `ANSWER_WITH_ORDER_STATUS · ANSWER_WITH_POLICY · ASK_CUSTOMER_INFO · REQUEST_CANCELLATION_APPROVAL · ESCALATE`
`riskLevel` 허용값: `LOW · MEDIUM · HIGH`

**위험도 등급 기준과 다음 행동 선택 기준 (ADR-052, 결정 9로 채택, ADR-053):** 두 허용값의 선택 기준이다. 위험도는 AI 제안값이며 Java가 이 값만으로 경로를 정하거나 실행을 허가하지 않는다. 프롬프트 `support-analysis-v4`(이 두 기준과 `sentimentSignals` 허용값 강제)·평가 도구·평가셋 v2는 2026-10-14 반영했다. 운영 기본 프롬프트는 v3이고 v4는 `GEMINI_PROMPT_VERSION`으로 고른다. 실제 Gemini 재측정은 남았고, 반영 현황은 `IMPLEMENTATION_GAP_AUDIT.md`에서 확인한다.

위험도 등급 기준 (ADR-052 D1):

| 등급 | 기준 |
|---|---|
| `HIGH` | 고객이 거래 변경(주문 취소·반품·청약철회·환불)이나 금전 이의를 요청한다. 지금 실행할 수 있는지와 무관하다 |
| `MEDIUM` | 거래 변경 요청은 아니지만 사람 판단이 필요하다. 상품 상태 불만, 상담사 연결 요청, 의도 판단 불가 |
| `LOW` | 확인된 주문 사실 조회나 승인된 정책 안내로 끝나는 문의 |

- 감정 표현은 위험도를 올리지 않는다. 감정은 `sentiment`·`sentimentSignals`로 따로 내고 Java가 판단한다(R1-9).

다음 행동 선택 기준 (ADR-052 D2, D2-a는 "가"):

| 상황 | 다음 행동 | 승인 필요 |
|---|---|---|
| 취소 요청, 주문 확인됨, 취소 가능, 취소 정책 근거 있음 | `REQUEST_CANCELLATION_APPROVAL` | 예 |
| 취소 요청, 주문 확인됨, 취소 불가 상태(출고·이미 취소·입금 대기 등) | `ESCALATE` | 아니오 |
| 취소 요청, 주문을 특정할 수 없음 (D2-a 가) | `ASK_CUSTOMER_INFO` | 아니오 |
| 반품·청약철회 요청 | `ESCALATE` | 아니오 |
| 배송 조회, 확인된 송장 또는 예정일 있음 | `ANSWER_WITH_ORDER_STATUS` | 아니오 |
| 배송 조회, 주문 없음 | `ASK_CUSTOMER_INFO` | 아니오 |
| 배송 조회, 확인된 송장·예정일 없음 | `ESCALATE` | 아니오 |
| 정책 질문, 근거 있음 / 없음 | `ANSWER_WITH_POLICY` / `ESCALATE` | 아니오 |
| 기타·상담사 연결 요청·판단 불가 | `ESCALATE` | 아니오 |

- `ANSWER_WITH_POLICY`는 고객이 정책 자체를 물을 때만 쓴다. 거래 변경 요청에 정책을 설명하는 내용은 답변 초안에 담고 행동은 `ESCALATE`로 둔다.
- 주문을 특정할 수 없는 취소 요청을 `ASK_CUSTOMER_INFO`로 두는 것은 아래 "필드 누락은 추가 질문 1회 후 사람" 규칙과 Java의 1회 추가 질문 경로에 맞춘 것이다.

`evidence`의 `policyId`는 정책 문서 ID, `policyVersionId`는 Java 원본 정책 버전 행 ID다. Java는 두 ID와 `version`, `indexVersion`을 현재 승인·시행 중인 원본 및 활성 검색 인덱스와 대조한다. 하나라도 다르면 근거로 인정하지 않는다.

`sentiment`, `sentimentSignals`, `signalMessageIds`는 기존 목표 계약의 필수 필드다. `summary`는 `FR-104`의 한국어 상담 요약을 API로 전달하는 필수 필드이며 비어 있으면 형식 오류다(2026-09-23 ADR-044 확정. 2026-09-12 당시에는 검토 대기 제안이었다). 고객의 요청·확인된 사실·아직 하지 않은 일을 구분한다. 입력 `messages[].id`는 필수이고, `signalMessageIds`는 입력의 고객 메시지만 참조해야 하며 Python·Java 양쪽에서 검사한다(2026-09-23 ADR-044 확정. 당시에는 검토 대기 제안이었다). 근거를 조작하거나 내부 메모를 고객 발언으로 취급하지 않는 원칙은 유지한다. 취소·반품·배송 지연 같은 상황 자체를 `NEGATIVE`로 분류하지 않고 고객의 표현만 분류한다. `NEGATIVE`는 답변 태도 보조값이며 단독 이관 명령이 아니다. 현재 Provider 지원 여부는 `IMPLEMENTATION_GAP_AUDIT.md`에서 관리한다.

**csType과 처리 경로 (계약 변경 CC-01·CC-03, 승인 2026-09-21):** `intent`는 대화 의도, `csType`은 처리 분류다. Python은 유형만 제안하고 경로는 판단하지 않는다. Java는 `apps/backend/src/main/resources/config/cs-route-map.yaml`로 경로를 정한다. 판정 순서는 R4 실패 → R3 거래 변경 → `csType` 경로 표 → R1 자동 발송 조건이다. 거래 변경은 표를 보기 전에 사람 결정으로 가므로 표를 고쳐도 승인을 건너뛸 수 없다. `UNKNOWN`·필드 누락은 추가 질문 1회 후 사람(`UNCLASSIFIED`), 표에 없는 값은 사람(`UNCLASSIFIED`), `HUMAN_HANDOFF` 유형은 `HUMAN_JUDGMENT_REQUIRED`로 이관한다. `priority: URGENT` 유형은 Case 우선순위를 `HIGH`로 올린다. `AUTO_ANSWER`·`GUIDE_ONLY`도 R1 조건을 모두 통과해야 발송하며, `GUIDE_ONLY`는 `ANSWER_WITH_POLICY`만 허용한다. 서버는 기동 시 표의 27유형 누락, 알 수 없는 경로 값, 자동 경로를 가진 기본값을 검사해 실패한다.

**계약 위반 시 Java 동작:** 응답이 스키마를 벗어나면 `INVALID_AI_OUTPUT`으로 이관한다. 주문·결제 상태와 고객 해결 답변은 변경하지 않되, 실패·이관 이력은 원장에 남긴다. 유효한 초안이 없으면 없는 상태 그대로 기록하며 대체 답변을 지어내지 않는다.

#### Java 게이트 입력 경계

로컬 PoC와 Java 계약 테스트에서는 다음 내부 API에 Python 응답을 주입한다.

```
POST /api/internal/conversations/{conversationId}/ax-route
X-Organization-Id: {organizationId}
```

본문은 `analysis`에 위 응답 객체를 넣고, Java가 이미 확정한 실행 맥락인 `triggerMessageId`, `orderId`, `requestedOperation`, `idempotencyKey`를 바깥에 둔다. `failureCode = PROVIDER_FAILURE`를 보내면 Provider 장애 경로를 재현한다. 이 API는 인증이 없는 로컬 PoC 경계이며 공개 배포 API가 아니다.

Java 응답의 `route`는 공유 enum을 사용한다. `R2_INSUFFICIENT` 안의 실제 후속 행동은 `disposition = CLARIFY | HANDOFF`로 구분한다. `R3_APPROVAL` 중 `requestedOperation = FULL_ORDER_CANCELLATION`만 MVP 거래 결정 원장을 생성하며, Java가 `requiredAuthority = AGENT | MANAGER`를 반환한다. 다른 고위험 유형은 경로 판정까지만 기록한다.

### 4.2 워크플로

`POST /ai/analyze`의 요청·응답은 **4.1의 단일 계약**을 사용한다. 이 절은 내부 절차 설명이며 별도의 `context` 입력이나 `result` 응답 래퍼를 정의하지 않는다. 그래프 추적은 분석 실행 ID로 연결할 내부 관측 기록이며, 공개 응답 필드 추가는 별도 계약 변경으로 다룬다.

Python 내부 LangGraph:

```
분류 → 정책 검색 → 근거의 유효성·질문 관련성 검사
  ├─ 검색 부족: 검색어 보정 최대 1회 → 재검색·재검사
  ├─ 최종 근거 부족·정책 충돌: 이관 제안
  └─ 근거 충분: 답변 생성 → JSON 검사·내용 검사 → 분석 종료
Java: 최신 고객·주문·정책 맥락과 AX-ROUTE 조건을 확인해 발송 또는 이관
```

LangGraph 실행은 한 분석 요청 안에서 끝난다. 고객 응답 대기, 승인 중단·재개와 Tool 실행 상태는 Java/RDB의 Case·Task·Approval 원장이 소유한다. Python 체크포인트를 장기 업무 원장으로 사용하지 않는다.

검사 기준과 반복 상한은 [REQUIREMENTS 4절](REQUIREMENTS.md#ai-분석-검사와-실패-처리)을 따른다. JSON 계약 검사와 Java의 원본 정책 버전 대조는 답변 의미 전체의 정확성을 보장하지 않는다. 자연어 내용의 평가 책임은 Python 분석·평가에 두고 Java는 직접 확인 가능한 사실·권한·상태·상한을 검사한다.

**승인 상태:** 4.2.1·4.2.2는 2026-09-23 확정·구현했다(ADR-044). 구현 범위와 남은 한계는 각 절 끝의 "구현" 문단을 따른다.

#### 4.2.1 내용 검사 실패 전달

정상 분석의 4.1 응답 형태는 유지한다. Python의 검사 로직이 내용 오류를 검출하면 정상 응답에 실패 문안을 섞지 않고 다음 오류 응답을 반환하는 안이다. 오류 정보는 LLM이 자유롭게 정하는 값이 아니라 검사 로직이 생성하며 고객 화면에 직접 노출하지 않는다.

```json
{
  "error": {
    "code": "INVALID_AI_OUTPUT",
    "stage": "CONTENT",
    "checkerVersion": "content-check-v1",
    "details": [{"field": "draftResponse", "reason": "확인된 배송 상태와 답변이 다름"}]
  }
}
```

| 상황 | 목표 전달 방식 | Java의 목표 처리 |
|---|---|---|
| 형식·필수 검사 누락·검사 불가·검출된 내용 오류 | HTTP 422, `INVALID_AI_OUTPUT`, `stage = SCHEMA | CONTENT`와 검사 버전·사유 | 기존 `R4_FAILURE`로 연결하되 실패 단계를 따로 기록. 잘못된 문안·거래 제안은 사용하지 않음 |
| 근거 없음·정책 충돌 | 정상 분석의 `ESCALATE` 제안과 근거 상태 | 최신 사실로 기존 `NO_POLICY_EVIDENCE` 경로를 적용. 고객에게 정책을 채우라고 되묻지 않음 |
| 실제 Provider 장애·timeout | HTTP 503의 `PROVIDER_FAILURE` 또는 연결·읽기 timeout | 기존 Provider 실패 경로. 오류 문안을 답변으로 대체하지 않음 |

검사 결과에는 실제 수행한 검사와 수행 불가 사유를 남긴다. 필수 검사가 실행되지 않았는데 통과로 표시하지 않는다. 검사 통과도 모든 자연어 오류가 없다는 보장은 아니며 미검출은 별도 평가한다. 실패 문안은 고객 공개 메시지로 저장하지 않고 권한·개인정보 제한이 적용되는 분석 이력에만 남긴다.

고객 안내는 확인된 접수 사실과 사람 처리 예정만 전달한다. 배정 전에는 팀장, 배정 후에는 담당 상담사가 책임지며 실패 이벤트와 이관·접수 안내는 같은 실행 식별자로 중복 방지한다. 이미 사람 연결·종료·최신 분석이 기록됐다면 이를 예전 실패 응답으로 덮어쓰지 않는다.

**구현 (2026-09-23):** Python은 `app/analysis/checks.py`(`content-check-v1`)로 형식(`SCHEMA`: 요약·초안 누락, 허용되지 않은 감정 신호, 입력에 없는 고객 메시지 ID)과 내용(`CONTENT`: 처리하지 않은 거래를 완료했다고 말함, 내부 코드·확신도 노출, 확인된 송장번호와 다른 번호)을 검사해 422로 돌려준다. 2026-09-28 `content-check-v2`에서 내용 검사 항목만 늘렸다(출고 상태 모순, 주문 원장에 없는 날짜, 도착일 약속). 오류 본문 형식은 같다. Provider 예외는 503이다. Java는 422 본문이 이 형식일 때만 `INVALID_AI_OUTPUT` + 해당 단계로, 5xx·연결 실패는 `PROVIDER_FAILURE`(`PROVIDER`)로, 그 밖의 본문은 `INVALID_AI_OUTPUT`(`CALL_CONTRACT`)으로 기록한다(`ax_analysis_runs.failure_stage`). 실패 전달은 `runId`로 중복을 막는다.

**호환성 영향 (구현 전 기록):** 현재 Java `AiOrchestrationService`는 호출 예외를 모두 `PROVIDER_FAILURE`로 보낸다. 이 구체안에는 HTTP 상태·오류 본문을 구분하는 Java 어댑터, Python 오류 응답, 양쪽 계약 테스트가 필요하다. 알 수 없는 오류 본문·기존 FastAPI 검증 응답을 내용 오류로 추측하지 않고 호출 계약 실패로 기록한다. 새 오류 형식을 받지 못하는 소비자를 둔 채 자동 발송을 활성화하지 않는다. 고객용 화면에는 기존 이관 상태를 사용하며 새 고객 API·도메인 경로 enum을 요구하지 않는다. `INVALID_AI_OUTPUT`의 의미 확장도 이 구체안 승인 범위다.

#### 4.2.2 최신 맥락과 단일 발송

MVP 1의 발송 확정 시점은 **고객 화면에서 읽을 수 있는 공개 메시지를 Java가 DB에 커밋한 시점**이다. 외부 메시징 전달 성공까지 증명하는 기준은 아니며 외부 전송을 붙일 때 별도 계약이 필요하다.

1. Java는 분석 시작 시 조직·고객·Case, 분석에 사용한 메시지 ID와 수정 상태, 대상 주문·결제·출고, 적용 정책 버전, 사람 연결·자동화 모드·발송 횟수의 스냅샷을 분석 실행에 연결한다. 브라우저나 LLM이 보낸 값을 권위 있는 현재값으로 사용하지 않는다.
2. Python 호출 중에는 DB 잠금을 유지하지 않는다. 응답을 받은 뒤 짧은 Java 트랜잭션에서 현재값과 비교하고 정책·권한·발송 상한을 다시 검사한다.
3. 사람 요청·상담사 공개 답변·고객의 새 메시지나 수정·주문 또는 정책 변경이 먼저 반영됐다면 이전 답변을 공개 저장하지 않는다. 이미 최신 작업이나 사람이 처리 중이면 그 작업을 유지하고, 처리 주체가 없으면 최신 맥락과 변경 사유를 사람에게 전달한다. 읽음 처리 같은 무관한 변경은 무효화 사유로 삼지 않는다.
4. 검사와 공개 메시지·발송 횟수·감사·Outbox 저장은 같은 트랜잭션으로 묶는다. 관련 Case·주문·정책 변경 경로 모두에 일관된 잠금·버전 확인 규칙을 적용해야 하며 '조회 후 별도 저장'만으로 완료로 보지 않는다. 동시 응답·중복 콜백은 같은 분석 실행으로 한 번만 공개 저장한다.
5. 오래된 분석 폐기는 같은 답변의 자동 재생성을 시작하는 신호가 아니다. 새로운 고객 메시지는 별도 입력으로 기존 상한과 사람 요청 규칙 아래 처리한다. 주문 취소는 사람 결정 직후 Tool 실행 시에도 주문 상태·결정 유효기간을 다시 확인한다.

**구현 (2026-09-23):** Java가 분석 전에 `ax_context_snapshots`에 고객 메시지(마지막 ID·수정/삭제 해시), 사람 공개 답변, AI 공개 메시지 수, Case 상태·자동화 모드, 주문·결제·출고 해시, 시행 중 정책·인덱스 해시를 남기고 `contextSnapshotId`로 경로 판정에 넘긴다. 판정 트랜잭션은 Case 행을 잠근 채 주문·정책 행에 공유 잠금을 걸고 비교한다. 상태 변경·사람 요청·상담사 답변·다른 AI 답변·고객 새 메시지는 옛 분석을 버린다(`disposition = STALE_DISCARDED`, 사유는 달라진 항목). 기존 메시지 수정·삭제, 주문 변경, 정책 변경은 사람에게 넘긴다(`CONTEXT_CHANGED`). 실패 응답도 같은 비교를 먼저 거쳐 최신 처리를 덮어쓰지 않는다. 고객 메시지 트랜잭션 안에서 불리던 분석은 커밋 뒤로 옮겨, Python 호출 중에는 DB 잠금을 잡지 않는다. 내부 `ax-route` 경계로 `contextSnapshotId` 없이 들어온 요청은 비교를 건너뛴다(로컬 PoC·계약 시험용).

새 입력이 공개 메시지 커밋 **후** 도착했다면 이미 전달한 답변을 없었던 것으로 취급하지 않고 다음 입력으로 처리한다. 동시성 검증은 커밋 전·후를 구분한다. 이 설계에는 Java 분석 스냅샷 저장·관련 쓰기 경로의 동시성 제어가 필요하며 기존 DB·호환성 검토 전에는 스키마를 변경하지 않는다. Python에 별도의 장기 상태 원장을 추가하지 않는다.

### 4.3 정책 인덱싱

```
PUT    /ai/policies          승인·시행 중 정책 전체 교체
DELETE /ai/policies/{id}     폐기·시행 종료된 정책 제거
```

Java만 호출한다. **Python은 여기 들어온 것 외에는 어떤 정책도 모른다.** 각 인덱싱 작업과 검색 결과에는 `indexVersion`과 `policyVersionId`를 포함한다. Java는 자동 발송 직전에 현재 정책 버전과 다시 대조한다.

### 4.4 장애 시 Java의 동작

| 상황 | Java 동작 |
|---|---|
| Python 응답 없음 · timeout | `PROVIDER_FAILURE`로 이관. 자동 답변 금지 |
| 스키마 위반 | `INVALID_AI_OUTPUT`으로 이관 |
| 고객이 제공할 정보만 부족하고 추가 질문 예산이 남음 | `R2_INSUFFICIENT` + `CLARIFY`. 필요한 정보 1회 질문 후 고객 대기 |
| 저확신·유효 정책 없음·분류 불가 또는 질문 후에도 미달 | `R2_INSUFFICIENT` + `HANDOFF`. 사유와 확인된 맥락을 사람에게 전달 |

사람 연결 요청·자동화 차단 모드는 위 추가 질문보다 우선한다. 고객에게 정책 부재나 Provider 장애를 해결하라고 되묻지 않는다. 기술 실패인 R4와 분석이 유효하지만 판단 근거가 부족한 R2를 구분한다.

**어떤 경우에도 Python 장애가 원장을 오염시키지 않는다.**

## 5. 자동 답변 게이트 — 누가 무엇을 판정하는가

| 조건 | 제안 | 최종 판정 |
|---|---|---|
| `R1-1` 읽기 전용 의도 | Python `intent` | Java 화이트리스트 대조 |
| `R1-2` 거래 불변 | Python `requiresApproval` | Java 허용 Action 대조 |
| `R1-3` 고객·주문 확정 식별 | — | **Java 원장** |
| `R1-4` 승인·시행 중 정책 근거 | Python `evidence` | **Java** — `policyId`·`policyVersionId`·`indexVersion`을 원본과 재검증 |
| `R1-5` JSON 계약 | Python 자체 검증 | **Java 재검증** |
| `R1-6` 확신도 임계 | Python `confidence` | **Java가 임계값 적용** (임계값은 Java 설정) |
| `R1-7` 자동 처리 상한 | — | **Java 원장** (일반 자동 답변 1회, 추가 질문 또는 감정 회복 응답 합계 1회) |
| `R1-8` 행동 신호 없음 | — | **Java** — 사람 요청 표현, 반복·회신 횟수 |
| `R1-9` 회복 불가 감정 신호 없음 | Python `sentiment`·표현 근거 | **Java** — 첫 경미한 부정은 1회 회복 응답, 모욕·위협 또는 회복 후 반복은 이관 |
| `R1-10` 법적 검토 필요 신호 없음 | — | **Java** — 기관·절차 표현과 현재 행동 의사를 함께 판정 |
| `R1-11` 자동화 제외 고객 아님 | — | **Java 원장** — `automation_excluded`와 조직 설정. VIP 여부와 독립 |

임계값·화이트리스트는 **Java 설정에 둔다.** Python이 바뀌어도 안전 기준은 유지된다.
`R1-8`의 반복·회신 횟수와 `R1-9`의 회복 응답 상한은 PoC 결과로 조정할 수 있다. `R1-11`은 VIP 등급이 아니라 별도 자동화 제외 속성을 검사하며, 게이트 ID와 책임 경계는 이 계약을 따른다.

## 6. 법정 기한 판정 계약

Java가 계산하고 Python은 받기만 한다. 규칙과 필드 정의는 `docs/LEGAL-DEADLINES.md` 8절이 단일 소스다.

```json
"legalJudgment": {
  "basis": "WRITTEN_NOTICE_RECEIVED",
  "basisDate": "2026-08-28",
  "withdrawalDeadline": "2026-09-04",
  "withdrawalExpired": false,
  "daysRemaining": 2,
  "agreedLongerPeriodDays": null,

  "adMismatchClaimed": false,
  "adMismatchDeadlines": null,

  "exclusionNoticeGiven": false,
  "customOrderConsentObtained": false,
  "exclusionReasons": [],
  "exclusionApplicable": false,

  "returnShippingBearer": "CUSTOMER",
  "partialUseClaimed": false,

  "refundBasis": "GOODS_RETURNED",
  "refundBasisDate": null,
  "refundDueAt": null,
  "refundOverdue": false,
  "lateInterestAnnualRate": 0.15,

  "requiresHumanJudgment": false,
  "humanJudgmentReasons": []
}
```

| 필드 | 허용값 |
|---|---|
| `basis` | `WRITTEN_NOTICE_RECEIVED` · `GOODS_DELIVERED` · `ADDRESS_KNOWN` · `OBSTRUCTION_ENDED` |
| `exclusionReasons` | `DAMAGED_BY_CUSTOMER` · `VALUE_DIMINISHED` · `RESALE_IMPOSSIBLE` · `SEAL_BROKEN` · `SERVICE_STARTED` · `DECREE_SPECIFIED` |
| `returnShippingBearer` | `CUSTOMER` · `SELLER` |
| `refundBasis` | `GOODS_RETURNED` · `WITHDRAWAL_DECLARED` |

`exclusionReasons`에는 주장된 사유 중 적용 가능한 것만 담고, 하나라도 있으면 `exclusionApplicable`이 true다. 적용 조건은 사유별로 다르다(LEGAL-DEADLINES 1절·8절, ADR-049).
- `VALUE_DIMINISHED`·`RESALE_IMPOSSIBLE`·`SEAL_BROKEN`·`SERVICE_STARTED`(`L-09`~`L-12`): `exclusionNoticeGiven = true`일 때만. 제17조 ② 단서(`L-14`) — **표시·조치를 하지 않은 사업자는 이 사유를 적용할 수 없다.**
- `DECREE_SPECIFIED`(주문제작, `L-13`, 시행령 제21조): `customOrderConsentObtained = true`일 때만. 개별 거래마다 서면 동의가 필요하다.
- `DAMAGED_BY_CUSTOMER`(`L-08`): 고지·동의 조건 없이 사람이 판정한다.

**Python은 이 값을 문장으로 바꿀 뿐, 다시 계산하거나 뒤집지 않는다.**

## 7. 공유 enum — 세 스택이 같은 값을 쓴다

```
ConversationStatus   IN_PROGRESS · SNOOZED · RESOLVED · CLOSED
ResolutionOutcome    CONFIRMED_RESOLVED · ASSUMED_RESOLVED · ABANDONED_NO_RESPONSE · FAILED
Route                R1_AUTO · R2_INSUFFICIENT · R3_APPROVAL · R4_FAILURE
RequiredAuthority    AGENT · MANAGER
HandoffReason        NO_POLICY_EVIDENCE · LOW_CONFIDENCE · UNCLASSIFIED · MISSING_CONTEXT ·
                     INVALID_AI_OUTPUT · PROVIDER_FAILURE · TOOL_FAILURE · APPROVAL_EXPIRED ·
                     PERMISSION_DENIED · CUSTOMER_REJECTED_RESOLUTION ·
                     AUTO_REPLY_LIMIT_REACHED · AUTO_REPLY_SEND_FAILED
HandoffReasonTarget  HUMAN_REQUESTED · REPEATED_WITHOUT_PROGRESS · AUTO_REPLY_NOT_LANDING ·
                     NEGATIVE_SENTIMENT · LEGAL_REVIEW_REQUIRED · AUTOMATION_EXCLUDED_CUSTOMER
HandoffReasonByDesign HUMAN_JUDGMENT_REQUIRED
HandoffReasonContext CONTEXT_CHANGED
AnalysisFailureStage SCHEMA · CONTENT · CALL_CONTRACT · PROVIDER
CsType               A1~A3 · B1~B5 · C1~C6 · D1~D7 · E1~E6 · UNKNOWN
CsRoute              AUTO_ANSWER · GUIDE_ONLY · ASK_ONCE_THEN_HUMAN · HUMAN_HANDOFF
CustomerStage        IN_PROGRESS · AI_PROCESSING · WAITING_APPROVAL · AGENT_REVIEW ·
                     WAITING_CUSTOMER · AWAITING_CONFIRMATION · CLOSED
```

MVP 2 VOC 값(`VocSourceType`·`SubjectType`·`Attribute`·`Polarity` 등)은 9.5절에, MVP 2~3 값은 10.6절에 있다.

`HUMAN_JUDGMENT_REQUIRED`(CC-02)는 유형상 사람이 판정해야 하는 **설계상 이관**이다. 개선 대상 이관(`NO_POLICY_EVIDENCE`·`LOW_CONFIDENCE`·`MISSING_CONTEXT` 등)과 섞어 집계하지 않는다. `CsRoute`는 Java 내부 경로 표 값이며 Python 응답에는 없다.

`HandoffReasonTarget`은 별도 런타임 타입을 만들라는 뜻이 아니라, 기존 `HandoffReason`에 추가될 **목표 계약 6종**을 구분해 적은 것이다. `R1-8`~`R1-11` 구현과 같은 변경에서 세 스택에 반영한다.

**종료값 (2026-09-23 확정):** `ESCALATED`는 DB Trigger로 새로 쓰지 못하게 막고 과거 데이터 읽기용으로만 남긴다. 아래는 당시 제안 기록이다. 위 `ResolutionOutcome` 목록은 `ESCALATED`를 읽기 호환값으로만 보존하고 신규 종료값에서 제외하는 안이다. 기존 저장소·클라이언트 영향과 전환 방식을 검토·승인하기 전에는 이 표만으로 enum이나 데이터를 변경하지 않는다. 사람 이관만으로 해결 완료로 간주하지 않는 원칙은 유지하며, 과거 이관 데이터를 해결 성공으로 재분류하지 않는다.

`HUMAN_REQUESTED`는 사람 연결 요청이 접수되어 담당 배정을 기다리는 자동화 모드다. 제안만 된 상태가 아니며 즉시 고객 대상 AI 해결 답변·추가 질문을 중단한다. `HUMAN_ONLY`도 같은 발송 제한을 가진다. 사실에 근거한 접수·운영시간 안내는 별도의 시스템 안내이며 내부 AI 요약·검색 보조와 함께 허용한다. 종료·승인·Tool 결과는 이 모드만으로 변경하지 않는다.

공유 값과 필수 필드를 변경할 때는 세 스택의 호환성을 함께 검증한다. 설계 변경만으로 구현이 완료됐다고 표시하지 않는다.

### 7.1 취소 실행 API 계약

- 취소 요청 본문: `orderId`, `policyVersionId`, `idempotencyKey`, `reason`. MVP는 출고 전 결제 완료 주문의 전체 취소다. 서버가 대상 품목·수량·금액을 고정한다.
- 거래 결정 본문: `decision` (`APPROVED` 또는 `REJECTED`), `reasonCode`, `reason`. **거절에는 `reasonCode`가 필수**이며 허용값은 `ALREADY_SHIPPED`(이미 출고, 반품 안내로) · `ORDER_NOT_MATCHED`(본인 주문 아님·주문 미식별) · `DUPLICATE_REQUEST`(중복 요청) · `EXCLUSION_APPLIES`(LEGAL-DEADLINES 배제 사유 해당, `reason`에 근거 메모 필수)다. 없으면 `REJECTION_REASON_REQUIRED`, 허용값이 아니면 `INVALID_REJECTION_REASON`(400). 위임 한도 초과는 결정자를 정할 뿐 거절 사유가 아니다(ADR-049). 승인에는 `reasonCode`를 쓰지 않는다. 담당 상담사는 `requiredAuthority = AGENT`인 자신의 Case만, 운영 관리자 권한은 `MANAGER` 결정을 수행한다. 동일 결정 재요청은 기존 결과를 반환하고 반대 결정은 충돌로 거절한다.
- 요청·결정·대사 응답: `taskId`, `claimId`, `approvalId`, `requiredAuthority`, `taskStatus`, `approvalStatus`, `attempts`, `errorCode`, `expiresAt`, `rejectionReasonCode`, `withdrawalDeclaredOn`, `refundDueOn`, `refundOverdue`.
- 환급 기한(ADR-049, LEGAL `L-17`): 출고 전 전체 취소는 재화를 공급하지 않은 상태의 청약철회이므로 청약철회를 한 날부터 3영업일 안에 환급한다. `withdrawalDeclaredOn`은 고객이 취소 의사를 보낸 메시지의 조직 현지 날짜(`L-07` 발송 기준. AX 경로는 분석한 메시지, 상담사 요청은 그 시점까지의 마지막 고객 메시지), `refundDueOn`은 그 다음 날부터 세어 3번째 영업일(조직 영업일 달력)이다. 요청 시점에 고정한다. 모의 커머스는 취소와 환급을 함께 처리한다고 보고 취소 Tool 성공 시각을 환급 완료로 본다. `refundOverdue`는 성공일이 기한보다 늦거나, 아직 성공하지 않았는데 오늘이 기한을 넘긴 경우이며 거절된 요청은 false다. 콘솔 상담 목록 요약에도 같은 값(`refundDueOn`, `refundOverdue`)을 싣고, 기한 초과 Case는 행동 Queue 상단에 둔다.
- `requiredAuthority`는 요청 시점에 Java가 정해 고정한다. MVP 1 기준: 주문 금액이 조직 설정 `agent_cancellation_limit_krw`(데모 100,000원) 이하이면 `AGENT`(표준 전체 취소, S-1~S-6), 초과하면 `MANAGER`(A-2 위임 한도 초과). 사유는 `approvals.authority_reason`(`STANDARD_CANCELLATION` · `AGENT_LIMIT_EXCEEDED`)에 남긴다.
- `AGENT` 결정은 그 Case의 담당자만 한다. 담당자가 없으면 누구도 결정하지 못하고 팀장이 먼저 배정한다. `MANAGER` 결정은 운영 관리자 권한만 한다. 권한이 다른 결정은 `PERMISSION_DENIED`(403)로 막는다. 결과 확인·재시도(`reconcile`)는 팀장 또는 담당자가 한다.
- AX 경로의 `R3_APPROVAL` 응답도 `requiredAuthority`를 돌려준다. `AGENT`이고 담당자가 있으면 다음 처리자는 담당 상담사, 그 밖에는 팀장이다.
- 상담 상세의 `commerce`에는 해당 고객 주문·품목·결제·출고와 해당 Case의 취소 업무를 제공한다. 고객 상세에는 내부 승인 근거를 노출하지 않는다.
- 승인 유효기간은 요청 시점부터 조직 설정 `approval_validity_hours`로 계산하고 `expiresAt`에 고정한다. 데모 초기값은 24시간이다. 승인받았더라도 첫 실행 전 만료되면 실행하지 않는다.
- Task 상태는 `CREATED`, `WAITING_APPROVAL`, `EXECUTING`, `SUCCEEDED`, `FAILED`, `CANCELED`다. 거절·만료는 `CANCELED`, 실행 오류는 `FAILED`로 기록한다.
- 같은 키에 다른 주문·정책 버전·요청 사유를 보내면 `IDEMPOTENCY_CONFLICT`. 다른 키로 같은 주문에 진행 중이거나 성공한 취소 업무를 중복 생성하면 `CANCELLATION_ALREADY_EXISTS`. 실행 전 거절·만료된 요청은 이력을 보존하며 새 키로 다시 요청할 수 있다.
- `reconcile`은 결과 조회 및 재시도 가능 오류의 남은 시도만 허용한다. 시도 횟수를 초기화하지 않는다. 최초 포함 최대 3회, 영구 오류는 재실행하지 않는다.

## 8. 계약을 바꾸는 절차

1. 현재 승인된 계약과 변경 이유, 호출자·데이터·테스트 영향을 대조해 수정안을 보고한다.
2. 사용자 승인 후 해당 계약을 수정하고 `docs/DECISIONS.md`에 승인 범위와 이유를 기록한다. 미승인 제안은 검토 대기로 남긴다.
3. 관련 요구사항·인수 조건과 영향받는 스택의 지침을 같은 기준으로 맞춘다.
4. 별도 구현 지시를 받은 뒤 코드 반영과 호환성·회귀 검증을 수행한다. 문서 수정만으로 코드를 바꾸지 않는다.

계약 없이 스택 사이 호출을 추가하지 않는다.

## 9. VOC 계약 (MVP 2 첫 조각 2-1)

ADR-051(2026-10-06 채택)을 따른다.

### 9.1 Next.js → Java

| 메서드 | 경로 | 용도 | 권한 |
|---|---|---|---|
| `POST` | `/api/console/voc/collections` | 아직 수집하지 않은 종료(`CLOSED`) Case를 Case id 오름차순으로 골라, 고객 메시지(`sender_type = CUSTOMER`, `deleted_at` 없음)를 작성 순서대로 빈 줄(`\n\n`)로 이어 붙여 Case당 VOC Source 1건으로 수집. 고객 메시지가 없는 Case는 건너뛴다. 본문 `{ "limit": 1~500, 기본 200 }`. 응답 `{ "created", "skippedDuplicates" }` | ADMIN·MANAGER |
| `POST` | `/api/console/voc/extractions` | 분석 실행이 한 번도 없는 VOC Source를 오래된 순으로 분석. 실패 이력이 있는 원천은 고르지 않는다(단건 API로만 다시 실행). 동기 실행이며 본문 `{ "limit": 1~10, 기본 3 }`. Python 호출 시간 제한은 60초다. 응답 `{ "succeeded", "partial", "failed" }`. 다른 분석이 실행 중이면 409 | ADMIN·MANAGER |
| `POST` | `/api/console/voc/sources/{id}/extractions` | 원천 한 건 분석·재분석. 성공(`SUCCEEDED`·`PARTIAL`) 실행이 이미 있거나 분석이 실행 중이면 409 | ADMIN·MANAGER |
| `GET` | `/api/console/voc/observations` | 의견 조각 목록(현재 값). 조건 `subjectType`·`attribute`·`polarity`·`origin`·`includeDismissed`(기본 `false`), `from`·`to`(시간대 포함 ISO-8601, `voc_sources.occurred_at` 기준), `page`(0부터)·`size`(기본 50, 최대 200). MVP 2-2 이후 조건·응답 확장은 10.2 | 조직 구성원(기획자는 가린 값) |
| `GET` | `/api/console/voc/sources/{id}` | 원문, 의견 조각과 원문 구간, AI 원래 값, 교정 이력, 분석 실행 기록 | 조직 구성원(기획자는 가린 값) |
| `POST` | `/api/console/voc/observations/{id}/corrections` | 교정. `{ "type": "RELABEL", "subjectType", "attribute", "polarity", "reason" }`(세 값 모두 필수) 또는 `{ "type": "DISMISS", "reason" }` 또는 `{ "type": "REGRADE", "severity"?, "journeyStage"?, "reason" }`(ADR-053, D23. 둘 중 하나 이상, 사유 필수). `DISMISS` 뒤의 `RELABEL`은 복원과 값 변경을 함께 한다. 의견 아님 조각에 `REGRADE`는 409 | ADMIN·MANAGER·CX_MANAGER 전체, AGENT는 현재 담당 Case의 의견만 |
| `POST` | `/api/console/voc/sources/{id}/observations` | 놓친 의견 추가. `{ "spanStart", "spanEnd", "subjectType", "attribute", "polarity", "reason" }`. 원문 문자열은 Java가 구간에서 잘라 저장. 성공한 AI 분석이 있는 원천에만 추가할 수 있다(없으면 409). 응답 201 | 교정과 같음 |
| `GET` | `/api/console/voc/taxonomy` | 화면 선택지용 분류 값 목록. `{ "version", "subjects": [{ "code", "name", "attributes": [{ "code", "name" }] }], "polarities": [{ "code", "name" }] }`. YAML 순서를 지킨다 | 조직 구성원 |

오류: 권한 없음 403, 조직 밖 자원 404, 구간 범위·대상-속성 조합 오류 400(`VOC_SPAN_OUT_OF_RANGE`·`VOC_INVALID_LABEL`), 사유 누락 400(`VOC_REASON_REQUIRED`, 300자 초과는 `VOC_REASON_TOO_LONG`), 현재 값과 같은 값 바꾸기 400(`VOC_NO_CHANGE`), 이미 의견 아님인 조각에 다시 의견 아님 409(`VOC_ALREADY_DISMISSED`), 이미 성공한 원천 재분석 409(`VOC_ALREADY_EXTRACTED`), 분석 실행 중 409(`VOC_EXTRACTION_RUNNING`), AI 분석 전 사람 추가 409(`VOC_NOT_EXTRACTED`).

원문 구간은 API 전체에서 유니코드 코드 포인트 기준이다. 화면은 JavaScript `Array.from(text)` 기준으로 바꿔 강조한다.

**권한 보완 (ADR-053, D3·D26):** 역할 `CX_MANAGER`(CS/CX 관리자)·`PLANNER`(기획자)를 더한다. 위 표에서 "교정과 같음"은 사람 추가(`…/sources/{id}/observations`)에도 같은 권한을 쓴다는 뜻이며, 교정·사람 추가는 ADMIN·MANAGER·CX_MANAGER 전체, AGENT는 현재 담당 Case의 의견만 한다. 외부 상담 기록·후기·반품 사유 원천은 담당 개념이 없어 AGENT가 교정할 수 없다. PLANNER는 읽기만 하며 원문은 개인정보 형태와 고객 이름 일치를 가린 값으로 본다. 능력별 전체 표는 10.4가 단일 소스다. `isManager()` 하나로 판정하지 않고 능력별 검사 함수와 엔드포인트별 표로 판정한다.

### 9.2 Java → Python

```
POST /ai/voc/observations
```

요청 — Java가 원문과 분류 값 목록을 모두 넣는다. Python은 추가 조회를 하지 않는다.

```json
{
  "sourceId": 123,
  "sourceType": "SUPPORT_REQUEST",
  "text": "맛은 좋은데 포장이 터져서 왔어요",
  "context": { "csType": "B3" },
  "taxonomy": {
    "version": "voc-taxonomy-v1",
    "subjects": [
      { "code": "PRODUCT", "attributes": ["QUALITY", "SIZE_FIT", "DEFECT", "DESCRIPTION_MISMATCH", "PRICE"] },
      { "code": "PACKAGING", "attributes": ["DAMAGE", "EXCESS"] }
    ],
    "polarities": ["POSITIVE", "NEGATIVE", "NEUTRAL"]
  },
  "maxObservations": 10
}
```

`subjects`는 예시로 일부만 적었다. 실제 요청에는 9.5의 전체 목록이 들어가며, Provider가 같은 기준을 쓰도록 선택 필드 `subjects[].name`·`subjects[].note`·`subjects[].attributeGuide`(속성 코드 → 이름과 예시)와 `polarityGuide`(감정 신호 코드 → 설명)를 함께 보낸다. `maxObservations`는 1~10이며 기본 10이다. 1이면 원문 전체를 하나로 분류한다(가설 비교용, 구간은 글 전체).

응답 200

```json
{
  "provider": "local-baseline",
  "model": "voc-rules-v1",
  "promptVersion": "voc-obs-v1",
  "taxonomyVersion": "voc-taxonomy-v1",
  "observations": [
    { "spanStart": 0, "spanEnd": 6, "quote": "맛은 좋은데", "subjectType": "PRODUCT", "attribute": "QUALITY", "polarity": "POSITIVE", "confidence": 0.8 },
    { "spanStart": 7, "spanEnd": 18, "quote": "포장이 터져서 왔어요", "subjectType": "PACKAGING", "attribute": "DAMAGE", "polarity": "NEGATIVE", "confidence": 0.8 }
  ]
}
```

- `spanStart`·`spanEnd`는 유니코드 코드 포인트 기준 0부터이며 시작 포함·끝 미포함이다. `quote`는 그 구간의 원문 문자열과 글자 단위로 같아야 한다.
- 구간은 Python이 계산한다. 모델에게 숫자 위치를 세게 하지 않고, 모델이 낸 `quote`를 원문에서 글자 그대로 찾아 왼쪽부터 아직 쓰지 않은 첫 위치를 쓴다. 같은 문장이 나온 위치를 모두 썼으면 가장 왼쪽 위치를 다시 쓴다(완전히 같은 제안은 Java가 `VOC_DUPLICATE`로 제외). 찾지 못하면 `spanStart`·`spanEnd`를 `null`로 보내고 Java가 제외한다. Python은 원문과 `quote`를 고치지 않는다.
- `observations`는 0~`maxObservations`개다. 의견이 없으면 빈 배열이 정상이다. 개수를 넘으면 Python이 422(`INVALID_AI_OUTPUT`)로 돌려준다.
- `context.csType`은 Case 최근 분석의 문의 유형이며 없으면 생략한다.
- `confidence`는 선택값이며 정답 확률로 해석하지 않는다.
- `text`는 고객 메시지 여러 개를 빈 줄로 이어 붙인 글일 수 있다. 메시지 경계를 넘는 조각도 원문 구간 검사만 통과하면 저장하고, 원래 메시지는 조각의 시작 위치로 찾는다.
- Python은 형식(Schema)만 검사한다. 형식 오류는 422, Provider 장애는 503으로 MVP 1 분석과 같다.

### 9.3 Java 검사와 저장

| 검사 | 실패 시 |
|---|---|
| 응답 형식, 조각 10개 이하, `taxonomyVersion` 일치 | 실행 전체 `FAILED`, 저장 없음. 사유 `INVALID_AI_OUTPUT`·`VOC_TOO_MANY`·`VOC_TAXONOMY_MISMATCH` |
| Python 호출 실패 | 실행 전체 `FAILED`. 사유 `PROVIDER_FAILURE`(응답 없음·5xx)·`INVALID_AI_OUTPUT`(422)·`PROVIDER_DISABLED`(AI 연결 꺼짐) |
| 구간 없음(`null`) 또는 범위 밖(0 ≤ 시작 < 끝 ≤ 원문 길이가 아님) | 해당 조각만 제외, 사유 `VOC_SPAN_OUT_OF_RANGE` |
| `quote`와 원문 구간 일치 | 해당 조각만 제외, 사유 `VOC_SPAN_MISMATCH` |
| 대상·속성 조합과 감정 신호가 분류 값 목록에 있음 | 해당 조각만 제외, 사유 `VOC_INVALID_LABEL` |
| 같은 실행 안에서 구간과 분류가 모두 같은 제안 | 뒤의 것만 제외, 사유 `VOC_DUPLICATE` |

위에서부터 차례로 보고 처음 걸린 사유 하나만 남긴다. 제안이 0건(의견 없음)이거나 제외가 없으면 `SUCCEEDED`, 일부만 제외되면 `PARTIAL`이다. **제안이 1건 이상인데 저장이 0건이면 `FAILED`(`VOC_ALL_REJECTED`)**이며, 그 원천은 단건 API로 다시 분석할 수 있다. 제외 사유와 원래 제안은 실행 기록에 남긴다. 분석 시험의 같은 판정은 Python 평가 하네스(`app.evaluation.voc_observations.java_checks`)에도 옮겨 두었다.

### 9.4 데이터 (V14)

| 테이블 | 핵심 열 | 규칙 |
|---|---|---|
| `voc_sources` | `source_type`, `source_system`, `source_record_id`(`conversation:{id}`), `original_text`, `message_segments`(메시지 id별 구간 JSON), `occurred_at`(첫 고객 메시지 시각, 시간대 포함), `collected_at`, `conversation_id`, `customer_id`, `order_id` | (조직, 원천 시스템, 원천 레코드 ID) 유일. 원문·원천 열 변경 금지. `order_id`는 그 Case의 가장 최근 취소 요청 주문 → 없으면 가장 최근 분석(`ax_analysis_runs.order_id`) → 없으면 비움 |
| `voc_extraction_runs` | `source_id`, `provider`, `model`, `prompt_version`, `taxonomy_version`, `status`, `proposed_count`, `saved_count`, `rejected_items`, `failure_code`, `latency_ms` | 원천당 `SUCCEEDED`·`PARTIAL` 실행 최대 1건. `FAILED`는 여러 건 가능 |
| `voc_observations` | `source_id`, `run_id`, `origin`, `span_start`, `span_end`, `quote`, `reason`, `created_by`, `created_at` | 변경 금지. `origin = HUMAN`이면 `run_id` 없음, 추가 사유 `reason` 필수 |
| `voc_classifications` | `observation_id`, `taxonomy_version`, `subject_type`, `attribute`, `polarity`, `confidence`, `origin`, `created_at` | 조각당 원래 분류 1건(사람이 추가한 조각은 `origin = HUMAN`). 변경 금지 |
| `classification_corrections` | `observation_id`, `correction_type`, `taxonomy_version`, 이전 값 3개, 새 값 3개, `reason`, `actor_id`, `created_at`. V16에서 `previous_severity`·`new_severity`·`previous_journey_stage`·`new_journey_stage` 추가 | 추가만 가능. 현재 값 규칙은 아래. `DISMISS`는 새 값을 비우고 목록·집계에서 뺀다 |

모든 테이블은 `organization_id`와 복합 외래 키로 조직을 묶는다. 교정과 사람 추가는 감사 이력에 남긴다.

**현재 값 규칙 (ADR-053, D23 — 위 2-1 계산식을 바꾼다):**

- 의견 아님 여부와 분류 값(대상·속성·감정 신호)은 마지막 `RELABEL`·`DISMISS`만 보고 계산한다. 마지막 교정이 `REGRADE`여도 이 두 값은 그 앞의 `RELABEL`·`DISMISS`로 정한다. 마지막 교정 하나로 전체 현재 값을 정하지 않는다.
- 심각도는 마지막 `RELABEL` 전에 사람이 정한 값과 새 파생값 중 큰 값이다. 사람이 올린 값은 유지하고, 낮춘 값은 새 분류의 파생값보다 낮아지지 않는다. `RELABEL` 뒤의 `REGRADE`는 그대로 쓴다.
- 여정 단계의 사람 값은 `RELABEL`이 오면 다시 파생값으로 돌아간다.

### 9.5 분류 값 목록 `voc-taxonomy-v1`

```
VocSourceType   SUPPORT_REQUEST · PRODUCT_REVIEW · CANCELLATION_REASON · RETURN_REASON  (2-1은 SUPPORT_REQUEST만, 4종 사용은 10절)
VocOrigin       AI · HUMAN
VocRunStatus    SUCCEEDED · PARTIAL · FAILED
CorrectionType  RELABEL · DISMISS · REGRADE  (REGRADE는 ADR-053, 심각도·여정 단계 변경)
Polarity        POSITIVE · NEGATIVE · NEUTRAL
SubjectType → Attribute
  PRODUCT    QUALITY · SIZE_FIT · DEFECT · DESCRIPTION_MISMATCH · PRICE
  PACKAGING  DAMAGE · EXCESS
  DELIVERY   DELAY · WRONG_ITEM · MISSING_ITEM · TRACKING
  ORDER      CANCELLATION · PAYMENT · ORDER_CHANGE
  SERVICE    RESPONSE_TIME · ACCURACY · ATTITUDE · REPEAT_EXPLANATION
  POLICY     RETURN_EXCHANGE · REFUND · SHIPPING_FEE
  OTHER      GENERAL
```

값의 뜻과 예시 문장은 `config/voc-taxonomy.yaml`이 단일 기준이다. 목록을 바꾸면 버전을 올리고 이전 버전 분류는 그대로 둔다.

## 10. MVP 2~3 계약 (ADR-053)

상태: **확정 (ADR-053, 2026-10-12).** 결정 근거는 ADR-053과 설계 v6의 D번호(예: D23, 정의는 `design/RelayOps_MVP1-3_통합설계_v6.md` 2부 B 5절. 4절의 ADR-052 D1·D2와 다른 번호)로 짧게 참조하며, 이 절은 근거를 반복하지 않는다. 확정은 구현 완료가 아니다. 구현 순서는 단계 1 → 2 → 3 → 4 → 5a → 5b이고(D1), 지원 현황은 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md)에서 확인한다. 9절(MVP 2-1)의 계약은 이 절이 바꾸는 부분(9절의 보완 문단)을 뺀 나머지가 그대로 유효하다.

공통 규칙:

- Next.js는 Java만 호출하고, Python은 Java를 호출하지 않으며 원장 DB를 수정하지 않는다(0절).
- 분석 실행(탐지·고객 가치·지표·결과 기록) API는 분석 기준 시각 `asOf`를 필수로 받고 `asOf ≤ 지금`이다(D7). 분석 입력을 쓰는 작업은 조직 단위 잠금을 잡고, 분석 실행은 `cutoff`를 저장한다(D8).
- 이 절의 경로는 모두 `/api/console/…`(Next.js → Java) 또는 `/ai/…`(Java → Python)이며, 표의 `…`는 같은 행 앞 경로를 이어 쓴다는 뜻이다.

### 10.1 수집 형식 `POST /api/console/cdp/ingestions`

```json
{
  "sourceSystem": "COMMERCE",
  "batchKey": "world-v1-commerce-001",
  "products": [{ "sku": "B-200", "name": "미니 블렌더", "category": "HOME_APPLIANCE", "unitCost": 21000, "listPrice": 39000 }],
  "customers": [{ "sourceCustomerId": "c-1042", "recordKind": "MEMBER", "displayName": "김민수", "email": "m@example.com", "phone": "010-1234-5678",
                  "verifiedLinks": [{ "sourceSystem": "CRM", "sourceCustomerId": "m-77" }] }],
  "orders": [{ "sourceOrderId": "o-9001", "sourceCustomerId": "c-1042", "orderedAt": "2026-02-03T10:00:00+09:00",
               "items": [{ "sku": "B-200", "quantity": 1, "unitPrice": 39000 }],
               "payment": { "amount": 39000 },
               "fulfillment": { "status": "DELIVERED", "shippedAt": "…", "deliveredAt": "…" },
               "cancellation": { "canceledAt": "…", "reasonText": "…" },
               "return": { "requestedAt": "…", "reasonCode": "DEFECT", "reasonText": "…", "productSku": "B-200", "receivedAt": "…", "refundedAt": "…", "refundAmount": 39000 } }],
  "reviews": [{ "sourceReviewId": "r-501", "sourceOrderId": "o-9001", "sku": "B-200", "sourceCustomerId": "c-1042",
                "rating": 2, "text": "…", "writtenAt": "…" }],
  "chats": [{ "sourceChatId": "ch-77", "sourceCustomerId": "i-55", "sourceOrderId": null, "contactReasonCode": "B1",
              "closedAt": "…", "messages": [{ "senderType": "CUSTOMER", "body": "…", "sentAt": "…" }] }]
}
```

- 반품의 `receivedAt`은 `refundedAt`이 있으면 필수다. 없으면 그 레코드를 `RETURN_RECEIVED_AT_REQUIRED`로 거절한다.
- 응답: `{ runId, created{products, customers, orders, reviews, vocSources}, duplicates{…}, rejected[{kind, sourceId, reason}], identity{matched, newProfiles, reviewRequired} }`.
- 원문 이메일·전화는 저장·기록하지 않는다(D4). 비회원 주문자는 `recordKind: GUEST`, `sourceCustomerId: guest:{sourceOrderId}`다.
- 한 번에 한 원천의 한 묶음을 받고, 같은 `batchKey`를 다시 보내면 409다. 검증 연결 대상 레코드가 아직 없으면 그 레코드를 `VERIFIED_LINK_TARGET_MISSING`으로 거절한다(D13).
- 레코드별 형식 거절 사유(`rejected[].reason`): `CUSTOMER_RECORD_MISSING`, `INVALID_ORDER`, `INVALID_ORDER_ITEMS`, `INVALID_ORDERED_AT`, `INVALID_PAYMENT`, `INVALID_FULFILLMENT_STATUS`, `INVALID_RETURN_REASON`, `INVALID_PRODUCT`, `INVALID_CUSTOMER_RECORD`, `INVALID_REVIEW`, `INVALID_CHAT`. 묶음 전체 오류는 10.8.5(2026-10-14 사용자 승인).
- 수집한 외부 상담 기록(`chats`)으로 만든 VOC 원천의 `message_segments`는 RelayOps 메시지 ID가 없으므로 묶음 안 메시지 순번 `messageIndex`로 위치를 남긴다(2026-10-14 사용자 승인).

### 10.2 Next.js → Java (단계별)

| 단계 | 경로 | 요지 |
|---|---|---|
| 1 | `GET /api/console/members` | 작업자 목록 |
| 1 | `POST /api/console/cdp/ingestions` | 10.1 |
| 1 | `GET /api/console/cdp/ingestions`, `GET …/{runId}` | 수집 기록 조회(읽기 전용, 원천+`batchKey`로도 찾음). 10.8.3 (ADR-054 U2) |
| 1 | `GET /api/console/customers` | 기준 고객 검색(이름 가린 값·원천 ID) |
| 1 | `GET /api/console/customers/{id}/profile` | Customer 360 |
| 1 | `GET /api/console/identity/records` | 원천 레코드별 현재 연결·기준 고객(페이지, 평가용) |
| 1 | `GET /api/console/identity/reviews`, `POST …/identity/reviews/records/{recordId}/decision` | 검토 묶음과 후보, 레코드별 결정 `{ decision: SAME_CUSTOMER\|SEPARATE, targetCustomerId?, reason }` |
| 2 | 기존 VOC API 확장 (9.1) | 조건 `sourceType`·`productId`·`severity`·`journeyStage`, 응답에 축·문의 이유·상품. 교정 `REGRADE { severity?, journeyStage?, reason }`. `GET /api/console/voc/safety-flags`, `POST …/{id}/decision { decision: ADDED_OBSERVATION\|NOT_A_SAFETY_ISSUE, reason }` |
| 2 | `GET /api/console/customers/{id}/summary`, `POST /api/console/customers/{id}/summary-runs { asOf }` | 고객 누적 요약 조회(최신 성공 실행·`inputChanged`)·만들기(D59, 10.7) |
| 3 | `POST /api/console/issues/detections { asOf, preview? }`, `POST …/detections/{runId}/recalculations` | 탐지(저장 asOf는 줄지 않음, 더 이른 asOf는 미리보기)·재계산 비교 |
| 3 | `GET /api/console/issues`, `GET …/{id}` | 목록·상세 |
| 3 | `POST /api/console/issues/{id}/decision { decision: CONFIRMED\|REJECTED\|CLOSED, reason, decidedAsOf }` | 상태 이름을 결정 값으로(7.1의 `APPROVED`·`REJECTED` 방식과 같음) |
| 3·5a | `POST /api/console/comments { targetType: ISSUE\|PROPOSAL\|ACTION, targetId, body, onBehalfOfTarget? }` | 작업 의견(댓글). `onBehalfOfTarget`은 받는 쪽 대신 기록(10.8.4 P4) |
| 4 | `POST /api/console/customer-values/runs { asOf, inputFrom? }`(관측 고객 가치·RFM·세그먼트만), `POST …/runs/{id}/recalculations`, `GET …/runs/latest`, `GET …/runs/{id}/snapshots` | 계산·재계산·결과·고객별 값. 예측은 보류(ADR-053) |
| 5a | `POST /api/console/issues/{id}/impacts { asOf, drivers, expectedEffect, verificationMetricCode }`, `GET …/{id}/impact-analysis?asOf=`, `POST …/{id}/proposals { …, supersedesProposalId? }`, `POST …/{id}/proposal-drafts` | 영향 분석·가설·제안·AI 초안. 반려 뒤 새 제안은 이전 제안을 연결(10.8.4 U4) |
| 5a | `POST /api/console/proposals/{id}/revisions { …, impactAnalysisId }`(10.8.4 U3), `…/approval-requests`, `…/decision { decision: APPROVED\|REJECTED, reason, ownerId, primaryTarget, secondaryTargets, metricCode, periodDays, measureFrom, asOf }` | 개정·승인 |
| 5a | `GET /api/console/improvement-actions`, `GET …/{id}`, `POST …/{id}/status`, `POST …/{id}/outcome { asOf, externalFactors, limitations }` | 과제·결과 |
| 5a | `GET /api/console/lineage?from=OUTCOME\|ISSUE\|SOURCE_RECORD&id=` | 계보 |
| 5a | `GET /api/console/proposals/{id}/report?view=print`, `POST …/{id}/report-deliveries { targets[], format }`(10.8.4 P1), `GET /api/console/report-inbox?target=`, `GET·POST /api/console/settings/report-review-stage` | 개선 보고서 조회·승인 뒤 전달·받는 쪽 전달함 (D56·D57, 10.7) |
| 5b | `POST /api/console/evidence-items`, `GET /api/console/evaluation-candidates`, `POST …/{id}/decision`, `POST /api/console/evaluation-sets`, `GET …/{label}/export` | 근거·평가 환류 |

**단계 3~5b 응답 형식** (2026-10-15 사용자 승인)

- 탐지 `POST …/issues/detections` → `{ asOf, preview, previewReason?, runId, items[{ subjectType, attribute, productId, rules[], sourceCount, customerCount, issueId?, created? }] }`. 저장한 실행이면 `issueId`·`created`(새 Issue인지)를 싣는다. 저장하지 않은 이유 `previewReason: AS_OF_BEFORE_LAST_SAVED`.
- Issue `GET /api/console/issues`, `GET …/{id}`, 결정 응답 → `{ issueId, title, status, subjectType, attribute, productId, sourceCount, customerCount, sourceBreakdown, validEvidenceCount, hasNoEvidence }`. D32 지표 중 원천 수·기준 고객 수·원천 유형별 수만이고 `hasNoEvidence`는 D31 "근거 없음" 표시.
- 고객 가치 실행 `POST /api/console/customer-values/runs` → `{ runId, asOf, inputFrom, valueVersion: "value-v1", segmentVersion: "segment-v1", customerCount, costMissingOrders, inputFingerprint }`. 재계산 `POST …/runs/{id}/recalculations` → 실행 응답 + `{ recalculatedFrom, sameAsOriginal, inputChanged }`(같은 asOf·입력 시작·버전으로 다시 계산해 새 실행으로 남기고, 값 일치와 원장 변경(입력 지문 SHA-256)을 따로 알림, AC-VOC-22). 최근 결과 `GET …/runs/latest` → `{ lastRun{runId, asOf, createdAt}, result{state: NONE|HAS_RESULT, customerCount, costMissingOrders, valueVersion, segmentVersion, segments{세그먼트: 고객 수}} }`(10.8.1). 고객별 값 `GET …/runs/{id}/snapshots` → `items[{ customerId, revenue, cost, contribution, contribution12m, completedOrders, costMissingOrders, rfm{recencyDays, frequency, monetary, r, f, m}, segments[] }]`, 공헌이익 내림차순, RFM 대상이 아니면 빈 문자열.
- 영향 분석 `POST …/issues/{id}/impacts` → `{ impactAnalysisId, issueId, asOf, drivers[], expectedEffect, verificationMetricCode, businessImpact: "HYPOTHESIS", comparison{ complainants{count, valueRunId, segmentShares, observedValueSum, observedValueMedian}, exposed{…}, window{from, to}, fixedNote } }`. 노출 고객군 기간은 유효 근거 원천 발생 시각의 처음~끝(D41·AC-VOC-13).
- 제안(작성·개정·승인 요청·결정) → `{ proposalId, issueId, status, supersedesProposalId, approvalRequested, revisionId, revisionCount, problem, ltvDrivers, businessImpactHypothesis, metricCode, impactAnalysisId, actionId }`. 과제 `GET /api/console/improvement-actions/{id}`, `POST …/{id}/status { status, reason }` → `{ actionId, proposalId, status, ownerId, primaryTarget, secondaryTargets, metricCode, periodDays, measureFrom }`.
- 전달 `POST …/proposals/{id}/report-deliveries` → `{ proposalId, deliveries[{deliveryId, target, format}] }`. 전달함 `GET /api/console/report-inbox?target=` → `{ target, items[{deliveryId, proposalId, revisionId, format, deliveredAt, problem}] }`. 검수 단계 `GET·POST /api/console/settings/report-review-stage` → `{ stage, thresholds }`, 변경 요청 `{ stage, reason }`.
- 근거 자료 `POST /api/console/evidence-items`·`GET …/evidence-items` → `{ evidenceId, type, title, url, collectedAt, publishedAt, publishedAtUnknown, claim, applicability, similarities, differences, sideEffects, limitations }`(요청 형식은 10.8.4).

### 10.3 Java → Python

| 경로 | 내용 |
|---|---|
| `POST /ai/voc/observations` | 9.2에 더해: `sourceType` 4종, `context.rating`·`productName`·`returnReasonCode` 선택, `taxonomy.severities`·`severityGuide`. 응답 조각에 `severity` 선택(AI 제안, 올리기만 반영). 보내는 원문 범위는 2-1과 같음(가린 값 아님). AI에 보내기 전 개인정보를 가릴지(ADR-051 보류 4)는 실데이터를 받기 전에 다시 결정. 요청 `taxonomy.version`은 `voc-taxonomy-v1`을 유지하고(v2의 대상·속성·감정 값은 v1과 같음), v2에서 더한 축은 Java가 결정론으로 파생해 `voc_observation_axes.derivation_version`(`voc-taxonomy-v2+severity-dictionary-v1`)과 `voc_safety_flags.dictionary_version`(`severity-dictionary-v1`)에 따로 남긴다. v2 요청 전환은 남은 일(2026-10-14 사용자 승인) |
| `POST /ai/customers/summary` 새 | 요청 `{ customerRef(가린 값), asOf, cases[{caseId, closedAt, summary, resolution}], observations[{sourceId, sourceType, quote(가린 원문), subject, attribute, sentiment}] }`, 응답 `{ situation[], needs[], problems[], actions[], outcomes[] }` 각 줄 `{ text, citations[] }`, 인용 표기는 10.7. 응답 `promptVersion`은 Local Baseline `summary-rules-v1`, Gemini `customer-summary-v1`. 형식 오류 422, 장애 503. Java가 인용 범위를 검사(D59, 10.7) |
| `POST /ai/improvements/proposals` 새 | 요청 `{ issue{subjectType, attribute, productName?, title, sourceCount, customerCount, window{from,to}, sourceBreakdown, severityMax}, excerpts[{observationId, quote, sourceType}] (가린 원문 + 고객 이름의 원문 일치(D4 범위)도 같은 길이 `*`, ≤20), impact{complainants{count, segmentShares, observedValueSum}, exposed{…}}, evidence[{id, type, title, claim}], ltvDrivers[], metrics[{code, name, definition}] }` → `{ provider, model, promptVersion, problem, scope, rootCauseHypothesis, proposedAction, ltvDrivers[], businessImpactHypothesis, metricCode, citedObservationIds[], citedEvidenceIds[] }`. 규칙 기반 기준선은 근거 상위 3개를 인용한 템플릿 초안. 형식 오류 422, 장애 503 |
| 정답 분석기 `world-gold` | `VOC_AI_PROVIDER=world-gold`(D55), `WORLD_GOLD_PATH`: 원문 SHA-256으로 세계 정답 조각을 찾아 돌려줌(심각도 제안 포함). 의견 추출에만 쓰고 MVP 1 상담 분석(`AI_PROVIDER`)과 개선 보고서 초안에는 쓰지 않음. 운영 경로에서 쓰지 않음 |

### 10.4 능력 표 (권한)

역할 `CX_MANAGER`(CS/CX 관리자)·`PLANNER`(기획자)는 ADR-053에서 더했다(D2·D3). 개선 제안 승인은 ADMIN·MANAGER가 기본이고, 조직 설정 `planner_can_approve_improvements`(기본 `false`)가 켜진 경우에만 PLANNER가 승인한다(D58).

| 능력 | ADMIN·MANAGER | CX_MANAGER | PLANNER | AGENT |
|---|---|---|---|---|
| 상담 목록·상세 읽기 (MVP 1) | ○ | ○ | × | ○ |
| `GET /api/console/bootstrap` (MVP 1) | ○ | ○ | 상담 목록 빈 배열 | ○ |
| `GET /api/console/queues` (MVP 1) | ○ | ○ | × | ○ |
| `GET /api/console/kpis` (MVP 1 운영 지표) | ○ | ○ | × | ○ |
| 고객 화면 | 콘솔에 없음. 별도 고객 화면 앱(ADR-055) | | | |
| 작업자 목록 `GET /api/console/members` | ○ | ○ | ○ | ○ |
| 상담 변경 (MVP 1) | ○ | × | × | 담당만 |
| 수집 실행 | ○ | × | × | × |
| 수집 기록 조회 (10.8.3) | ○ | × | × | × |
| 고객 목록·Customer 360 | ○ | ○ | × | ○(가치·세그먼트·VIP 기준 제외) |
| 식별 충돌 결정 | ○ | ○ | × | × |
| VOC 목록·원천 읽기 | ○ | ○ | 가린 값 | ○ |
| VOC 수집·분석 실행 | ○ | × | × | × |
| VOC 교정·사람 추가 | ○ | ○ | × | 담당 Case만 |
| 안전 표현 결정 | ○ | ○ | × | ×(자기 Case의 안전 표현 검토를 스스로 닫지 않게) |
| Issue 탐지·확정·반려·종결 | ○ | ○ | × | × |
| Issue·제안·과제 읽기 | ○ | ○ | 가린 발췌 | ○ |
| 작업 의견(댓글) 작성 | ○ | ○ | ○ | 제안에만 |
| 영향 가설·근거 자료·제안 작성 | ○ | ○ | ○ | × |
| 제안 승인 요청 | × | ○ | ○ | × |
| 제안 승인·반려 | ○ | × | 설정 시 | × |
| 과제 상태 전환 | ○ | 담당 과제 | 담당 과제 | × |
| 과제 결과 기록 | ○ | ○ | 담당 과제 | × |
| 고객 가치 실행 | ○ | × | × | × |
| 고객 가치 결과 읽기 | ○ | ○ | ○ | × |
| 고객 누적 요약 읽기·만들기 (D59) | ○ | ○ | × | ○ |
| 검수 단계 넘어가기 승인 (D57) | ○ | × | × | × |
| 평가 후보 결정·평가셋 | ○ | ○ | × | × |
| 계보 | ○ | ○ | 가린 값 | × |
| 개선 보고서 읽기·전달함 (D56) | ○ | ○ | ○ | × |
| 개선 보고서 전달 (D56) | ○ | ○ | 설정 시 | × |

단계 3~5b 구현은 이 표를 따른다. 근거 자료 목록 읽기는 조직 구성원 전원이다. 승인 요청은 CS/CX 관리자·기획자만, 개선 보고서 전달의 기획자 "설정 시"는 `planner_can_approve_improvements`로 판단한다(2026-10-15 사용자 승인).

### 10.5 데이터 (마이그레이션 V15~V20)

공통: 새 최상위 테이블은 `organization_id … REFERENCES organizations(id)`와 (id, organization_id) 복합 외래 키를 둔다. "추가만"은 UPDATE·DELETE 트리거로 막는다(TRUNCATE는 시험 전용). 분석 입력 테이블은 모두 `created_at`(기록 시점, D8)을 둔다. 컬럼 단위 정의는 마이그레이션 파일이 기준이고, 여기에는 계약에 걸리는 테이블만 적는다.

| 마이그레이션 | 테이블·변경 |
|---|---|
| V15 | `organization_members.role`에 `CX_MANAGER`·`PLANNER`. `organization_settings`에 `planner_can_approve_improvements`·`analysis_as_of_default`·`synthetic_world`(10.8.1). `products`(sku 유일). `orders`에 `ordered_at`·`canceled_at`·`source_system`·`source_order_id`(원천 있을 때 유일), `order_items`에 `product_id`·`unit_cost`, `fulfillments`에 `delivered_at`, `order_returns`에 `reason_code`·`refund_amount`·`return_product_id`. `product_reviews`(원천 ID 유일). `source_customer_records`(변경 금지; 가린 이름·이메일 해시·가린 이메일·전화 해시·가린 전화·`hash_key_version`). `identity_links`(추가만) + `identity_link_candidates`. `identity_ambiguous_identifiers`(추가만). `customer_aliases`(추가만, 최신 행이 현재). `cdp_ingestion_runs`(원천·`batch_key` 유일). **기존 MVP 1 행 채우기:** `ordered_at` = 그 주문의 가장 이른 감사 기록 시각(없으면 `updated_at`), `CANCELED` 주문의 `canceled_at` = 취소 성공 감사 기록 시각(없으면 `updated_at`), `DELIVERED` 배송의 `delivered_at` = `fulfillments.updated_at`. 추정으로 채운 열은 `*_estimated = true`와 채운 건수를 마이그레이션 기록에 남긴다. MVP 1 테이블을 바꾸는 변경이라 적용 전 사용자 승인이 필요하다 |
| V16 | `voc_sources`에 `product_id`·`source_customer_record_id`·`contact_reason_kind`·`contact_reason_code`(변경 금지 트리거 갱신, 백필 없음). `voc_observation_axes`(추가만; 여정·심각도·사전 일치 표현·AI 제안 심각도·파생 버전). `voc_classifications`에 `ai_severity`. `classification_corrections`에 `REGRADE`와 이전·새 심각도·여정 단계. `voc_safety_flags`(추가만). 조회 뷰 `voc_source_context`. `customer_summary_runs`(추가만, D59) |
| V17 | `organization_settings`에 Issue 규칙 설정(D29): `issue_window_days`(28)·`issue_product_repeat_days`(56)·`issue_repeat_sources`(5)·`issue_repeat_customers`(3)·`issue_baseline_weeks`(26)·`issue_baseline_probability`(0.001)·`issue_surge_days`(7)·`issue_surge_sources`(4)·`issue_surge_customers`(3)·`issue_surge_multiplier`(2.0)·`issue_surge_compare_weeks`(8)·`issue_high_sources`(2)·`issue_critical_sources`(1)(2026-10-15 사용자 승인). `issue_detection_runs`, `issues` + `issue_status_history`(열린 Issue 키 유일, 상태 전이 트리거), `issue_detection_hits`, `issue_observation_links`(추가만), `comments`(추가만) |
| V18 | `customer_value_runs`, `customer_value_snapshots`, `segment_memberships`. 예측·검증용 기간 비교 테이블은 보류(ADR-053) |
| V19 | `issue_value_impacts`(추가만), `improvement_draft_runs`, `improvement_proposals`(상태 전이 트리거) + `improvement_proposal_revisions`(추가만) + `proposal_revision_citations`, `improvement_actions` + 이력, `improvement_outcomes`. `comments`에 `proposal_id`·`action_id`·`on_behalf_of_target`(10.8.4). `improvement_proposal_revisions.impact_analysis_id`, `improvement_proposals.supersedes_proposal_id`(10.8.4). `organization_settings`에 `outcome_maturation_days`(기본 30)·`feedback_target_recipients`·`report_review_stage`·`report_review_thresholds`. `improvement_report_deliveries`(추가만, D56), `report_review_stage_changes`(추가만, D57) |
| V20 | `evidence_items`(추가만; 외부 유형의 같은 점·다른 점·부작용·한계 4칸과 각 확인 상태, 10.8.4) + `evidence_links`, `evaluation_case_candidates` + 결정 행, `evaluation_dataset_versions`·`evaluation_dataset_items` |

### 10.6 값 목록

#### 10.6.1 분류 값 목록 v2 추가분 (기본 심각도는 부정 의견에만)

`voc-taxonomy-v2`(D25)는 9.5의 v1 대상·속성·감정 신호 값을 그대로 쓰고 속성별 여정 단계·기본 심각도·기본 LTV 영향 요소를 더한다. v1 파일은 그대로 보존한다.

| 대상/속성 | 여정 | 기본 심각도 | 기본 LTV 영향 요소 |
|---|---|---|---|
| PRODUCT/QUALITY | USE | LOW | RETENTION, PURCHASE_FREQUENCY |
| PRODUCT/SIZE_FIT | USE | LOW | CONTRIBUTION_MARGIN, SERVICE_COST |
| PRODUCT/DEFECT | USE | MEDIUM | RETENTION, CONTRIBUTION_MARGIN, SERVICE_COST |
| PRODUCT/DESCRIPTION_MISMATCH | DISCOVERY | MEDIUM | CONTRIBUTION_MARGIN, RETENTION |
| PRODUCT/PRICE | DISCOVERY | LOW | AOV, PURCHASE_FREQUENCY |
| PACKAGING/DAMAGE | DELIVERY | MEDIUM | CONTRIBUTION_MARGIN, SERVICE_COST |
| PACKAGING/EXCESS | DELIVERY | LOW | CONTRIBUTION_MARGIN |
| DELIVERY/DELAY | DELIVERY | MEDIUM | RETENTION, SERVICE_COST |
| DELIVERY/WRONG_ITEM | FULFILLMENT | MEDIUM | CONTRIBUTION_MARGIN, SERVICE_COST |
| DELIVERY/MISSING_ITEM | FULFILLMENT | MEDIUM | CONTRIBUTION_MARGIN, SERVICE_COST |
| DELIVERY/TRACKING | DELIVERY | LOW | SERVICE_COST |
| ORDER/CANCELLATION | ORDER | MEDIUM | SERVICE_COST, PURCHASE_FREQUENCY |
| ORDER/PAYMENT | PAYMENT | HIGH | SERVICE_COST, RETENTION |
| ORDER/ORDER_CHANGE | ORDER | LOW | SERVICE_COST |
| SERVICE/RESPONSE_TIME | SUPPORT | LOW | SERVICE_COST, RETENTION |
| SERVICE/ACCURACY | SUPPORT | MEDIUM | SERVICE_COST, RETENTION |
| SERVICE/ATTITUDE | SUPPORT | LOW | RETENTION |
| SERVICE/REPEAT_EXPLANATION | SUPPORT | MEDIUM | SERVICE_COST, RETENTION |
| POLICY/RETURN_EXCHANGE | RETURN | MEDIUM | RETENTION, SERVICE_COST |
| POLICY/REFUND | RETURN | HIGH | RETENTION, SERVICE_COST |
| POLICY/SHIPPING_FEE | RETURN | LOW | AOV, PURCHASE_FREQUENCY |
| OTHER/GENERAL | UNKNOWN | LOW | (없음) |

#### 10.6.2 심각도 표현 사전 v1 (부정 의견 구간의 하한, CRITICAL 목록은 안전 표현 검토에도 사용)

| 하한 | 표현 | 제외 |
|---|---|---|
| CRITICAL | 다쳤·다쳐·부상·상처가·피가 나·화상을 입·데였·알레르기 반응·두드러기·발진·부작용·이물질·벌레가·곰팡이·유리 조각·파편·감전·불이 붙·연기가 나·발화·폭발·식중독·배탈·구토·토했·삼켰·질식 | 구간 사전만: 일치 바로 뒤(공백·조사 포함 4자 안) "없었·없어요·없습니다·아니"(예: "이물질은 없었지만"). 안전 표현 검토는 제외 없음 |
| HIGH | 이중 결제·두 번 결제·결제가 두 번·환불이 안·환불을 안·환불이 아직·반품을 거부·반품 거절·청약철회·사기를 당·사기 같·소비자원·신고할·신고했·신고하겠·[이가] 샜·[이가] 새서·새어 나·누수 | 부정 의견 구간에만 적용(동음이의는 표현을 구체적으로 적어 피함: "연기가 나"·"화상을 입"·"신고할"처럼). 시험에 "배송이 연기됐어요"·"화상 상담"·"밤새서"·"사기 그릇"을 넣어 일치하지 않음을 확인 |

사전 목록은 업계 표준이 아니다. 고위험 미탐(M-52)과 사전 오탐 비율(M-56)로 점검한다.

#### 10.6.3 그 밖

| 값 | 내용 |
|---|---|
| 심각도 | `NONE`·`LOW`·`MEDIUM`·`HIGH`·`CRITICAL`(D21) |
| 여정 단계 | `DISCOVERY`·`ORDER`·`PAYMENT`·`FULFILLMENT`·`DELIVERY`·`USE`·`RETURN`·`SUPPORT`·`UNKNOWN`(D20) |
| 고객 원천 시스템 | `CRM`·`COMMERCE`·`INTERACTION`(D16). VOC 원천의 `source_system`은 기존 `RELAYOPS_CONVERSATION`에 `COMMERCE`·`INTERACTION`을 더한다 |
| 레코드 종류 `recordKind` | `MEMBER`·`GUEST`·`CONTACT`(D9) |
| 식별 연결 | 확정된 연결 규칙 `SOURCE_ID`·`EMAIL`·`PHONE`·`NEW_PROFILE`·`MANUAL`, 검토 대기 `REVIEW_REQUIRED`(D9·D10). 결정 값은 10.2 |
| 반품 사유 코드 | `SIZE`·`DEFECT`·`DAMAGED`·`WRONG_ITEM`·`CHANGE_OF_MIND`·`OTHER` |
| 상품 분류 | `FOOD`·`APPAREL`·`HOME_APPLIANCE`·`COSMETICS`·`KITCHEN` |
| LTV 영향 요소 | `RETENTION`·`PURCHASE_FREQUENCY`·`AOV`·`CONTRIBUTION_MARGIN`·`SERVICE_COST` |
| Issue 규칙 | `REPEAT`·`SURGE`·`HIGH_SEVERITY` |
| Issue 상태 | `CANDIDATE` → `CONFIRMED`·`REJECTED`(사유) → `CLOSED`(사유)(D31) |
| 과제 상태 | `PLANNED` → `IN_PROGRESS` → `MEASURING` → `COMPLETED`, 언제든 `CANCELED`(사유)(D44) |
| 지표 코드 | `ISSUE_SOURCES_PER_1000_ORDERS`·`PRODUCT_RETURN_RATE`·`ISSUE_SUPPORT_CASE_RATE` |
| 세그먼트 | `HIGH_VALUE`·`AT_RISK`·`NEW`·`REGULAR` |
| 가치 버전 | `value-v1`, 세그먼트 `segment-v1`. 예측 모델 `rfm-cell-v1`과 단순 기준선 3종은 시험 코드에만 둔다(ADR-053 보류) |
| 개선 보고서 전달 형식 | `IN_APP`·`EXPORT`(D56) |
| Issue 제목 | `{상품 이름 또는 대상} · {속성} {규칙들}`, 자동 제목이며 사람이 고치지 않음(2026-10-15 사용자 승인) |
| 평소 대비 기준(D29) | λ = 직전 26주 원천 수 ÷ 182일 × 28일, 기준 = P(X ≥ k) ≤ 0.001인 가장 작은 k(하한 5). REPEAT 상품 무관 키에 쓴다(2026-10-15 사용자 승인) |
| 올린 심각도(D29) | 현재 심각도가 `HIGH` 이상이고 속성 기본 심각도(부정 의견에만)보다 높은 조각. HIGH_SEVERITY 규칙이 센다(2026-10-15 사용자 승인) |
| 원가 없음(D35) | 품목 원가가 하나라도 비었거나 품목이 없는 취소 아닌 주문. `costMissingOrders`로 센다(2026-10-15 사용자 승인) |
| HIGH_VALUE 상위 20%(D39) | 최근 12개월 주문이 있는 고객 수 × 0.2 올림, 그 순위 값 이상(동점 포함), 공헌이익 0 이하는 제외(2026-10-15 사용자 승인) |
| RFM 점수 방향(D36) | R은 경과일이 짧을수록 높은 점수(경과일에 음수를 붙여 순위), F·M은 클수록 높은 점수. 공식 1 + ⌊5 × (RANK − 1) / n⌋ 그대로(2026-10-15 사용자 승인) |
| 고객 가치 12개월 기준 | asOf에서 UTC 달력 12개월 전 초과, 주문 시각 기준. D40 VIP 기준과 같은 방식(2026-10-15 사용자 승인) |
| 반영 대상 | `PRODUCT`·`LOGISTICS`·`SERVICE_PROCESS`·`SUPPORT_POLICY`·`AI_EVALUATION`(DOMAIN 반영 대상 목록의 코드 값)(2026-10-15 사용자 승인) |

### 10.7 고객 누적 요약, 개선 보고서, 검수 단계

#### 고객 누적 요약 (D59, FR-220)

- 입력: 한 기준 고객의 `asOf`까지 종료된 Case(최근 AI 상담 요약과 해결 결과)와 그 고객에게 이어진 VOC 원천의 현재 값 의견 조각(의견 아님 제외). 최근 것부터 최대 Case 20건·조각 60개다. 고객 가치·세그먼트·VIP 기준 충족은 입력에 넣지 않는다.
- 출력: 5칸(`situation`·`needs`·`problems`·`actions`·`outcomes`) 각 0~5줄, 줄마다 `citations`(Case ID 또는 VOC 원천 ID) 1개 이상. Java는 준 입력 밖 ID 인용과 빈 인용을 저장 거부하고 실행 기록에 사유를 남긴다.
- 인용 표기는 Case `case:{id}`, VOC 원천 `source:{id}`이며 Java가 준 입력 목록과 문자열로 대조한다. 실패 사유(`customer_summary_runs.failure_reason`, 응답 `failureReason`)는 입력 밖 인용 `SUMMARY_CITATION_OUT_OF_INPUT`, 빈 인용 `SUMMARY_EMPTY_CITATION`, 형식 오류 `INVALID_AI_OUTPUT`, 장애 `PROVIDER_FAILURE`, AI 꺼짐 `PROVIDER_DISABLED`다(2026-10-14 사용자 승인).
- 생성은 사람이 요청할 때만 한다(`POST …/summary-runs`). `customer_summary_runs`(추가만)에 쌓고, 조회(`GET …/summary`)는 최신 성공 실행과 함께 현재 입력 지문이 다르면 `inputChanged`를 돌려준다. 새 입력이 생겨도 저절로 다시 만들지 않는다.
- 분석기 설정은 `VOC_AI_PROVIDER`(D55)다. Local Baseline은 `summary-rules-v1`, Gemini는 프롬프트 버전 `customer-summary-v1`이다(2026-10-14 사용자 승인).
- 보이는 곳은 상담 상세 업무 패널(그 Case 고객의 기준 고객)과 Customer 360이다. 권한은 10.4가 기준이며 PLANNER는 403이다.
- 처리 경로·승인·법정 기한·자동 전송·고객 응답에 넣지 않는다(패키지 의존 검사, D40과 같은 방식). 요약을 MVP 1 `POST /ai/analyze` 입력에 넣지 않는다(4.1은 바뀌지 않는다).

#### 개선 보고서와 전달 (D56)

- 보고서는 승인된 개선 제안의 최신 개정판(문제점·근거 원문 발췌·영향 고객군·원인 가설·해결안·LTV 영향 요소·검증 지표)과 인용한 근거 자료를 읽기 화면으로 조립한 것이며 새 원장은 없다.
- 받는 쪽은 반영 대상별 조직 설정 `feedback_target_recipients`(반영 대상 → 받는 부서 이름·담당자)로 정한다. 전달 때 그 대상의 받는 쪽 정보를 전달 행에 복사해 둔다(2026-10-15 사용자 승인).
- 전달은 승인 뒤에만 한다(아니면 409 `REPORT_NOT_APPROVED`). `improvement_report_deliveries`(추가만)에 제안 개정판·반영 대상·받는 쪽·전달자·전달 시각·형식(`IN_APP`·`EXPORT`)을 한 줄씩 남긴다. 외부 메일·메신저 발송은 범위 밖이다. 내려받기는 인쇄용 화면(`?view=print`)에서 브라우저 "PDF로 저장"으로 하고, `EXPORT`는 "내보내기용 보고서를 제공했다"는 기록이다(10.8.4 P1).
- 승인 뒤 근거가 교정되면 보고서의 당시 인용은 유지하고 `correctedAfterApproval`로 "이후 교정됨"을 표시한다. 승인·과제 상태는 자동으로 바꾸지 않는다(10.8.4 P7). 보고서의 비교 정보 항목은 "비교 정보와 해석 한계"로 부르고 고정 문구를 붙인다(P2).
- 결과 측정이 끝나면 같은 받는 쪽에 결과 보고(기준 값·결과 값·한계)를 같은 방식으로 전달한다.

#### AI 보고서 검수 단계 (D57)

- 조직 설정 `report_review_stage`(1·2·3, 기본 1)와 `report_review_thresholds`(기준값·유지 기간·표본 비율, 기본 비어 있음). 비어 있으면 1단계로 고정하고 단계 변경 API는 409(`REVIEW_THRESHOLDS_NOT_SET`)다.
- 1단계는 모든 AI 초안을 사람이 승인해야 전달하고, 2단계는 위험 신호 초안 전부와 표본, 3단계는 위험 신호 초안만 확인한다.
- 위험 신호는 근거 Issue 최고 심각도 `HIGH` 이상, 받는 쪽이 회사 밖 부서로 설정됨, 근거 원천 3건 미만이다.
- 단계를 넘어가는 것은 팀장 승인으로만 하고, 되돌림은 표본 반려 또는 M-59가 기준값을 넘을 때 자동으로 한다. 둘 다 `report_review_stage_changes`(추가만; 사유·당시 M-59 값, 자동 되돌림의 행위자는 `SYSTEM`)에 남긴다.
- 이번 구현 범위는 1단계 동작·설정·기록·M-59 집계까지다. 기준값·유지 기간·표본 비율은 측정 뒤에 정하며 합성 데이터로 정하지 않는다.

### 10.8 응답 공통 규칙과 출력물 (ADR-054)

상태: **확정 (ADR-054, 2026-10-14).** 출력물 설계(`design/RelayOps_MVP2-3_출력물설계.md`)에서 따라 나온 응답 규칙이다. 여기부터 번호는 "짧은 이름(번호)"로 적고, 설계 v6 결정은 "설계 v6 D번호"로 출처를 붙인다.

#### 10.8.1 마지막 실행과 보여 줄 결과

분석 결과를 보여 주는 응답은 상태 하나로 고르지 않고 두 가지를 함께 싣는다. 마지막 실행이 실패해도 이전 성공 결과를 보여 줄 수 있어서다. 빈 배열 `[]`만으로 "해당 없음"이라고 판단하지 않는다.

```json
{
  "items": [],
  "total": 0, "page": 0, "size": 50,
  "inputCount": 128,
  "lastRun": { "id": 31, "status": "FAILED", "asOf": "2026-03-01T00:00:00+09:00", "cutoff": "2026-03-01T09:12:03+09:00",
               "finishedAt": "…", "failureReason": "PROVIDER_UNAVAILABLE" },
  "result": { "state": "HAS_RESULT", "runId": 30, "asOf": "2026-02-22T00:00:00+09:00" },
  "syntheticData": true
}
```

| 필드 | 타입 | 필수 | 뜻 |
|---|---|---|---|
| `inputCount` | 정수 | 분석 응답만 | 이 실행이 읽을 입력 건수. 0이면 화면은 "아직 들어온 자료가 없습니다" |
| `lastRun` | 객체 또는 `null` | 분석 응답만 | 마지막 실행. `null`이면 실행한 적 없음. `status`는 `SUCCEEDED`·`FAILED`, `failureReason`은 실패 때만 |
| `result.state` | `HAS_RESULT`·`EMPTY`·`NONE` | 분석 응답만 | 보여 줄 결과가 있음 · 성공했지만 0건 · 보여 줄 결과 없음. `runId`·`asOf`는 그 결과를 만든 실행(마지막 실행과 다를 수 있음) |
| `syntheticData` | 불리언 | 결과·보고서·고객 가치·Customer 360 응답 | `true`면 화면 머리에 "모의 결과"(P8). 조직 설정 `synthetic_world`(V15, `npm run world:reset`이 `true`로 둠)에서 온다 |

| 조합 | 화면 |
|---|---|
| `inputCount` 0 | "아직 들어온 자료가 없습니다" |
| `lastRun` null | "실행하지 않았습니다 · 기준 시각을 정해 실행" |
| 성공 · `HAS_RESULT` | 결과 + "기준 {asOf}" |
| 성공 · `EMPTY` | "{asOf} 기준 결과 없음" |
| 실패 · `HAS_RESULT` | "{사유} · 이전 결과(기준 {result.asOf}) 표시" |
| 실패 · `NONE` | "{사유} · 다시 실행" |

분석 응답: 고객 누적 요약 조회, Issue 목록·탐지, 고객 가치 결과, 영향 분석, 개선 제안 AI 초안, 결과 기록. 단계 1에서는 수집 기록 목록과 식별 충돌 검토 목록이 `lastRun`(마지막 수집 실행)과 `inputCount`를 싣고 `result`는 싣지 않는다(실행 결과가 아니라 현재 상태 목록이므로).

#### 10.8.2 목록 공통

고객 의견 목록(`VocService.observations`) 방식을 그대로 쓴다. `page`(0부터)·`size`(기본 50, 최대 200), 응답 `{ items, total, page, size }`, 마지막 페이지 뒤를 요청해도 `total`은 실제 건수. 정렬 선택은 없다. 조회 인자 이름은 기존 관례(`page`·`size`·`status`·`sourceSystem` 등)를 따른다.

| 목록 | 고정 정렬 | 기본 필터 | 비고 |
|---|---|---|---|
| 수집 기록 `GET …/cdp/ingestions` | 받은 시각 내림차순, id | 없음 | U2 |
| 기준 고객 검색 `GET …/customers` | 최근 주문 시각 내림차순, id | 없음(검색어 `q` 필수) | |
| 원천 레코드 `GET …/identity/records` | 원천, 원천 ID | 없음 | 평가용 |
| 식별 충돌 검토 `GET …/identity/reviews` | 검토 묶음 생성 오래된 순, 묶음 id | `status=PENDING` | **묶음 단위 페이지** |
| Issue 목록 | 상태(후보 → 확정 → 반려·종결), 최고 심각도 내림차순, 원천 수 내림차순, id | 열린 Issue(`CANDIDATE`·`CONFIRMED`) | |
| 개선 과제 목록 | 상태, 측정 끝 날짜 오름차순, id | 완료·취소 제외 | |
| 보고서 전달함 | 전달 시각 내림차순, id | 없음 | |
| 평가 후보 | 생성 오래된 순, id | 검토 대기만 | |

#### 10.8.3 단계 1 응답

**수집 기록 조회 (U2, 읽기 전용, ADMIN·MANAGER)**

- `GET /api/console/cdp/ingestions?sourceSystem=&batchKey=&page=&size=` → items `{ runId, sourceSystem, batchKey, receivedAt, requestedBy, status: COMPLETED|FAILED, created{products, customers, orders, reviews, vocSources}, duplicates{…}, rejectedCount, identity{matched, newProfiles, reviewRequired} }`. `sourceSystem`+`batchKey`로 찾으면 0건 또는 1건이다(원천·`batch_key` 유일).
- `GET …/cdp/ingestions/{runId}` → 10.1의 응답 전체 + `rejected[{kind, sourceId, reason}]` + `receivedAt`·`requestedBy`. 다른 조직의 실행은 404.
- 이유: 같은 `batchKey` 재전송은 409(수집 묶음 처리, 설계 v6 D13)라, 응답을 놓친 쪽이 결과를 확인할 길이 이것뿐이다.

**기준 고객 검색** `GET /api/console/customers?q=&page=&size=` → items `{ customerId, maskedName, sourceRefs[{sourceSystem, sourceCustomerId, recordKind}], lastOrderedAt }`. `q`는 가린 이름 또는 원천 고객 ID. 별칭 ID로 찾으면 기준 고객을 돌려주고 `redirectedFrom`을 붙인다(Customer 360 구성, 설계 v6 D14).

**Customer 360** `GET /api/console/customers/{id}/profile`

```json
{
  "customer": { "id": 7, "maskedName": "김*수", "maskedEmail": "m*@example.com", "maskedPhone": "010-****-5678" },
  "redirectedFrom": null,
  "sourceRecords": [{ "recordId": 101, "sourceSystem": "COMMERCE", "sourceCustomerId": "c-1042", "recordKind": "MEMBER",
                      "linkRule": "EMAIL", "linkStatus": "LINKED", "linkEvidence": "EMAIL_AND_PHONE" }],
  "orders": [{ "orderId": 9001, "orderedAt": "…", "status": "DELIVERED", "items": [{ "productName": "미니 블렌더", "quantity": 1 }], "canceledAt": null, "return": null }],
  "cases": [{ "caseId": 55, "openedAt": "…", "closedAt": "…", "csType": "B1", "resolution": "RESOLVED", "origin": "RELAYOPS" }],
  "vocSources": { "count": 3, "byType": { "PRODUCT_REVIEW": 1, "RETURN_REASON": 1, "SUPPORT_REQUEST": 1 } },
  "value": { "latestSnapshot": null, "segments": [], "vipCriteriaMet": false },
  "issues": [{ "issueId": 12, "title": "미니 블렌더 · 작동 불량 반복", "status": "CONFIRMED" }],
  "summary": { "lastRun": null, "result": { "state": "NONE" } },
  "syntheticData": true
}
```

- `linkEvidence`는 `VERIFIED_ID`·`EMAIL_ONLY`·`PHONE_ONLY`·`EMAIL_AND_PHONE`·`MANUAL`. `linkStatus`는 `LINKED`·`REVIEW_REQUIRED`.
- `cases[].origin`은 `RELAYOPS`(MVP 1에서 처리한 상담)·`IMPORTED`(수집한 외부 상담 기록). 화면은 둘을 나눠 보여 주고, 수집한 기록은 "수집 원천(과거 시각)"으로 표시한다(U1).
- `value.vipCriteriaMet`(D40)은 기준 고객과 별칭 묶음의 주문 중 asOf 전 12개월(주문 시각): 순결제액은 취소 주문을 빼고 반품 환불은 `refund_amount`(없으면 주문 금액), 결제 `REFUNDED`는 주문 금액을 뺀 값이며, 완료 주문은 취소 아님·배송 완료(`DELIVERED`)·환불 없음이다(2026-10-14 사용자 승인). 등급(`customers.tier`)은 읽지 않는다.
- AGENT 응답에는 `value` 필드를 넣지 않는다(10.4, 고객 가치 사용 제한 설계 v6 D40). `summary`는 단계 2부터 채우고 그 전에는 `result.state: NONE`. PLANNER는 403.

**원천 레코드** `GET /api/console/identity/records?sourceSystem=&linkStatus=&page=&size=` → items `{ recordId, sourceSystem, sourceCustomerId, recordKind, customerId, linkRule, linkStatus, reviewGroupId }`.

**식별 충돌 검토** `GET /api/console/identity/reviews?status=PENDING|DECIDED&page=&size=` → items(묶음 단위) `{ reviewGroupId, createdAt, status, records[{ recordId, sourceSystem, sourceCustomerId, recordKind, maskedName, maskedEmail, maskedPhone, candidateCustomerIds[], conflictReasons[] }] }` + `lastRun`(마지막 수집 실행)·`inputCount`(검토 대기 레코드 수). `conflictReasons`는 반대 근거 (a)~(e)의 코드(설계 v6 D9)다.

`POST …/identity/reviews/records/{recordId}/decision { decision: SAME_CUSTOMER|SEPARATE, targetCustomerId?, reason }` → `{ recordId, customerId, linkRule: "MANUAL", decidedBy, decidedAt }`. `SAME_CUSTOMER`에 `targetCustomerId`가 없으면 400. 검토 대기가 아닌 레코드는 409 `IDENTITY_RECORD_NOT_PENDING`. 결정은 조직 단위 잠금 안에서 차례로 처리한다(기록 시점, 설계 v6 D8).

#### 10.8.4 단계 5a·5b에 더하는 필드 (P4·P5·P7·U3·U4·P1)

| 경로·테이블 | 추가 | 규칙 |
|---|---|---|
| `POST /api/console/comments` | `onBehalfOfTarget?`(반영 대상 코드) | P4. 값이 있으면 받는 쪽(`feedback_target_recipients`의 그 대상) 대신 기록한 댓글. 화면은 "{받는 부서} 대신 기록"으로 표시. `comments.on_behalf_of_target`(V19) |
| `POST /api/console/evidence-items`, `POST /ai/improvements/proposals`의 `evidence[]` | `similarities`·`differences`·`sideEffects`·`limitations` 각 `{ text, status: UNVERIFIED|VERIFIED }` | P5. 외부 유형(`OFFICIAL_SOURCE`·`BENCHMARK`·`SIMILAR_CASE`·`VENDOR_CASE`)은 4칸 모두 필수이되 `text`는 비울 수 있고 비면 `UNVERIFIED`. AI 초안 요청에 그대로 넘기고 프롬프트는 "미확인 칸은 추측해 채우지 않는다". `evidence_items` 8칸(V20) 등록 요청은 `{ type, title, url, collectedAt, publishedAt?, publishedAtUnknown?, claim, applicability, similarities{text, status?}, differences, sideEffects, limitations }`이고, 빈 `text`는 `status`와 관계없이 `UNVERIFIED`로 저장한다(2026-10-15 사용자 승인) |
| `POST /api/console/proposals/{id}/revisions` | `impactAnalysisId`(필수) | U3. 같은 조직·같은 Issue의 `issue_value_impacts` 행이 아니면 409 `IMPACT_ANALYSIS_MISMATCH`. `improvement_proposal_revisions.impact_analysis_id`(V19) |
| `POST /api/console/issues/{id}/proposals` | `supersedesProposalId?` | U4. 같은 Issue의 `REJECTED` 제안이 아니면 409 `SUPERSEDED_PROPOSAL_MISMATCH`. 반려 제안의 상태는 바꾸지 않는다. `improvement_proposals.supersedes_proposal_id`(V19) |
| `GET /api/console/proposals/{id}/report` | `impactAnalysis{ id, asOf, newerExists }`, `excerpts[].correctedAfterApproval`, `comparison{ complainants, exposed, fixedNote }`, `syntheticData` | U3·P7·P2·P8. `fixedNote`는 고정 문구 "불량률 아님 · 손실액 아님 · 의견 없는 고객의 경험은 알 수 없음". `?view=print`는 같은 응답에 인쇄용 화면 표시만 더한다(P1, 가림·권한 동일) |
| `GET /api/console/improvement-actions/{id}` | `evidenceCorrectedAfterApproval{ count, latestAt }` | P7. 승인 뒤 교정된 근거 조각 수. 상태는 자동으로 바꾸지 않는다 |
| `POST /api/console/proposals/{id}/report-deliveries` | `{ targets[], format: IN_APP|EXPORT }` | P1. `EXPORT`는 인쇄용 화면에서 "내보내기"를 눌렀을 때 남기는 "내보내기용 보고서를 제공했다"는 기록. 같은 받는 쪽에 다시 보내면 새 기록 |

#### 10.8.5 오류 코드 (MVP 2~3, 한 표로 모음)

| 코드 | HTTP | 어디서 | 화면의 다음 행동 |
|---|---|---|---|
| `VERIFIED_LINK_TARGET_MISSING` | 레코드별 거절 | 10.1 | 대상 원천을 먼저 보낸 뒤 다시 보냄 |
| `RETURN_RECEIVED_AT_REQUIRED` | 레코드별 거절 | 10.1 | 반품 도착일을 채워 다시 보냄 |
| `INGESTION_BATCH_DUPLICATE` | 409 | 10.1 | 수집 기록(U2)에서 결과 확인 |
| `IDENTITY_RECORD_NOT_PENDING` | 409 | 10.8.3 | 목록 새로 고침 |
| `REGRADE_NOT_ALLOWED` | 409 | 9절 보완(의견 아님 조각) | 교정 대상 확인 |
| `ISSUE_HAS_NO_EVIDENCE` | 409 | 제안 작성·승인 | 근거 교정 결과 확인 |
| `IMPACT_ANALYSIS_MISMATCH` | 409 | 10.8.4 | 이 Issue의 영향 분석을 고름 |
| `SUPERSEDED_PROPOSAL_MISMATCH` | 409 | 10.8.4 | 같은 Issue의 반려 제안만 연결 |
| `REPORT_NOT_APPROVED` | 409 | 10.7 전달 | 승인 뒤 전달 |
| `NOT_MEASURABLE` | 409 | 결과 기록(설계 v6 D46·D47) | 사유 표시, 과제 유지 |
| `REVIEW_THRESHOLDS_NOT_SET` | 409 | 10.7 검수 단계 | 기준값 설정 뒤 변경 |
| `INVALID_SOURCE_SYSTEM`, `INVALID_BATCH_KEY` | 400 | 10.1 (원천 시스템 값 밖, 묶음 키 없음·120자 초과) | 요청 수정 |
| `INVALID_DECISION`, `TARGET_CUSTOMER_REQUIRED`, `TARGET_NOT_CANDIDATE`, `INVALID_STATUS` | 400 | 10.8.3 식별 충돌 결정·목록 (결정 값 밖, 같은 고객 결정에 대상 없음, 후보 아닌 대상, 목록 `status` 값 밖. 사유 없음은 기존 `REASON_REQUIRED`) | 요청 수정 |
| `QUERY_REQUIRED` | 400 | 10.8.3 기준 고객 검색 | 검색어 입력 |
| `AS_OF_REQUIRED`, `INVALID_AS_OF`, `AS_OF_IN_FUTURE` | 400 | 10.7 `POST …/summary-runs` (asOf 없음·형식 오류·지금보다 늦음) | asOf 수정 |
| `VOC_SAFETY_FLAG_DECIDED` | 409 | 안전 표현 결정(9.1 확장) | 목록 새로 고침 |
| `AS_OF_REQUIRED`, `INVALID_AS_OF`, `AS_OF_IN_FUTURE` | 400 | 탐지·고객 가치 실행·영향 분석·제안 결정의 asOf (10.2) | asOf 수정 |
| `INVALID_STATUS_TRANSITION` | 409 | Issue 결정·과제 상태 | 목록 새로 고침 |
| `INVALID_DECIDED_AS_OF` | 400 | Issue 결정(마지막 근거 발생 시각 이전) | 결정 기준 시각 수정 |
| `INVALID_DECISION`, `REASON_REQUIRED` | 400 | Issue 결정(반려·종결 사유 필수, 확정은 선택)·제안 결정 | 요청 수정 |
| `ISSUE_NOT_CONFIRMED`, `PROPOSAL_NOT_DRAFT` | 409 | 제안 작성·개정·승인 요청·결정 | 상태 확인 |
| `OUTCOME_REQUIRED` | 409 | 과제를 결과 기록 없이 완료 | 결과 기록 뒤 완료 |
| `INVALID_LTV_DRIVER`, `INVALID_METRIC_CODE`, `INVALID_TARGET`, `INVALID_PERIOD`, `INVALID_MEASURE_FROM`, `INVALID_OWNER`, `INVALID_FORMAT`, `INVALID_STAGE`, `PROPOSAL_FIELDS_REQUIRED`, `APPROVAL_FIELDS_REQUIRED`, `IMPACT_ANALYSIS_REQUIRED`, `EXPECTED_EFFECT_REQUIRED` | 400 | 단계 5a 영향 분석·제안·승인·전달·검수 단계 | 요청 수정 |
| `EVIDENCE_FIELD_REQUIRED`, `EVIDENCE_TYPE_NOT_AVAILABLE`, `INVALID_STATUS`, `INVALID_DATE` | 400 | 근거 자료 등록(내부 3유형은 아직 받지 않음) | 요청 수정 |
| `SURFACE_MISMATCH` | 403 | ADR-055 화면 신원 혼용(고객 경로에 작업자 신원, 콘솔 경로에 고객 신원) | 맞는 화면에서 다시 |

본문 형식은 기존 `{ code, message }`(`ApiExceptionHandler`)다. `INGESTION_BATCH_DUPLICATE`·`IDENTITY_RECORD_NOT_PENDING`·`REGRADE_NOT_ALLOWED`·`ISSUE_HAS_NO_EVIDENCE`·`REPORT_NOT_APPROVED`는 설계 v6에 409로만 있던 것에 이번에 이름을 붙였다. 표의 400·403 행과 `VOC_SAFETY_FLAG_DECIDED`는 구현 단계 1·2에서 정해 2026-10-14 사용자 승인으로 옮겼다(10.8.6). 단계 3~5b에서 정한 행은 2026-10-15 사용자 승인으로 옮겼다(10.8.7~10.8.10).

#### 10.8.6 구현에서 정한 공유 값 (확정(2026-10-14 사용자 승인))

구현 단계 1·2에서 정한 값 13줄을 2026-10-14 사용자 승인으로 확정하고 아래 절로 옮겼다.

- 인용 표기 `case:{id}`·`source:{id}` → 10.7 고객 누적 요약
- 요약 실패 사유 `SUMMARY_CITATION_OUT_OF_INPUT`·`SUMMARY_EMPTY_CITATION` → 10.7 고객 누적 요약
- 요약 요청 오류 `AS_OF_REQUIRED`·`INVALID_AS_OF`·`AS_OF_IN_FUTURE` → 10.8.5
- 요약 프롬프트 버전 `customer-summary-v1` → 10.3 `POST /ai/customers/summary` 행, 10.7
- 외부 상담 기록 구간 `messageIndex` → 10.1
- 수집 레코드별 거절 사유 11개 → 10.1
- 수집 요청 오류 `INVALID_SOURCE_SYSTEM`·`INVALID_BATCH_KEY` → 10.8.5
- 식별 검토 오류 `INVALID_DECISION`·`TARGET_CUSTOMER_REQUIRED`·`TARGET_NOT_CANDIDATE`·`INVALID_STATUS` → 10.8.5
- 고객 검색 오류 `QUERY_REQUIRED` → 10.8.5
- 안전 표현 결정 중복 `VOC_SAFETY_FLAG_DECIDED` → 10.8.5
- 분류 요청 버전(v1 유지, 파생·사전 버전 따로) → 10.3 `POST /ai/voc/observations` 행
- 화면 신원 혼용 `SURFACE_MISMATCH` → 10.8.5
- VIP 기준의 완료 주문·순결제액 해석 → 10.8.3 Customer 360

#### 10.8.7 단계 3에서 구현으로 정한 값 (확정(2026-10-15 사용자 승인))

- 탐지 응답·`previewReason`, Issue 응답 → 10.2 "단계 3~5b 응답 형식"
- 규칙 이름 → 10.6.3 Issue 규칙(이미 있음)
- Issue 제목, 평소 대비 기준, 올린 심각도 → 10.6.3
- 결정 오류 `INVALID_STATUS_TRANSITION`·`INVALID_DECIDED_AS_OF`·`INVALID_DECISION`·`REASON_REQUIRED` → 10.8.5
- 탐지 요청 오류 `AS_OF_REQUIRED`·`INVALID_AS_OF`·`AS_OF_IN_FUTURE` → 10.8.5
- 규칙 설정 열과 기본값 → 10.5 V17 행

#### 10.8.8 단계 4에서 구현으로 정한 값 (확정(2026-10-15 사용자 승인))

- 실행·재계산·최근 결과·고객별 값 응답 → 10.2 "단계 3~5b 응답 형식"
- 원가 없음, HIGH_VALUE 상위 20%, RFM 점수 방향, 12개월 기준 → 10.6.3
- 권한 → 10.4 표 그대로

#### 10.8.9 단계 5a에서 구현으로 정한 값 (확정(2026-10-15 사용자 승인))

- 영향 분석·제안·과제·전달·전달함·검수 단계 응답 → 10.2 "단계 3~5b 응답 형식"
- 오류 → 10.8.5
- 반영 대상 값 → 10.6.3
- 받는 쪽 정보 복사 → 10.7 개선 보고서와 전달
- 권한 → 10.4 표와 그 아래 문장. 승인 요청(팀장 제외)과 보고서 전달(기획자는 설정 시)은 10.4에 맞춰 코드를 고침

#### 10.8.10 단계 5b에서 구현으로 정한 값 (확정(2026-10-15 사용자 승인))

- 등록 요청 형식과 빈 글의 확인 상태 → 10.8.4 근거 자료 행
- 응답 → 10.2 "단계 3~5b 응답 형식"
- 오류 → 10.8.5
- 권한 → 10.4 표와 그 아래 문장

#### 10.8.11 콘솔 화면을 위해 구현으로 정한 값 (구현에서 정함, 사용자 승인 대기)

> **상태: 구현에서 정함, 사용자 승인 대기.** 콘솔 화면(설계 v6 D53, 2026-10-15)을 만들며 10.2에 없는 읽기 경로와 필드를 정했다. 확정 계약이 아니다.

| 구분 | 값 | 어디서 | 뜻·이유 |
|---|---|---|---|
| Issue 목록 | `GET /api/console/issues?status=OPEN\|ALL` 기본 `OPEN`, 응답에 `lastRun{id, asOf, status, finishedAt}`(10.8.1 형식)·`inputCount`(조각 수)·`canDecide` | 반복 문제 목록 | 출력물 설계 1.3 기본 필터(열린 Issue)와 1.1 데이터 상태 |
| Issue 상세 추가 필드 | `rules[]`, `maxSeverity`, `lastHit{runId, asOf, sourceCount, customerCount}` | `GET …/issues/{id}` | S3 "규칙 판정 근거"·최고 심각도 |
| Issue 근거 목록 | `GET /api/console/issues/{id}/evidence` → `items[{ observationId, sourceId, sourceType, quote, masked, occurredAt, severity, valid }]` | S3 상세 | 기획자는 가린 발췌(`masked: true`), 교정으로 빠진 조각은 `valid: false` |
| 영향 분석·제안 목록 | `GET /api/console/issues/{id}/impacts`(상담사 403), `GET …/issues/{id}/proposals`, `GET /api/console/proposals/{id}`(개정판 전체 `revisions[{revisionId, number, origin, …}]`, `decidedAt`, `decisionReason`) | S4·S5 | — |
| 과제 목록 | `GET /api/console/improvement-actions?includeDone=` → `items[과제 응답 + problem, issueTitle]`, 정렬 상태·측정 끝·id | S7 | 출력물 설계 1.3 |
| 과제 응답 추가 | `evidenceCorrectedAfterApproval{ count, latestAt }` | 과제 | 10.8.4 P7 필드를 그대로 씀 |
| 개선 보고서 응답 | `{ title, proposalId, revisionNumber, approvedAt, approvedBy, recipients[{target, role: PRIMARY\|SECONDARY, recipient}], syntheticData, decision{owner, measureFrom, periodDays, primaryTarget, secondaryTargets}, observed{sourceCount, from, to}, excerpts[{observationId, sourceType, quote, masked, correctedAfterApproval}](최근 5개), impactAnalysis{id, asOf, newerExists}, comparison, hypothesis, proposedAction, businessImpactHypothesis, ltvDrivers, evidence[], metric{code, baseline{from,to}, measurement{from,to}, maturationDays} }` | `GET /api/console/proposals/{id}/report` | 출력물 설계 5.1의 8칸. 승인 전 409 `REPORT_NOT_APPROVED`, 상담사 403 |
| Customer 360 가치 | `value.latestSnapshot{ runId, asOf, revenue, cost, contribution, contribution12m, completedOrders, rfm[r,f,m] }`, `value.segments[]` | 10.8.3 | 조직의 가장 최근 가치 실행 기준. 그 실행에 이 고객이 없으면 `null` |

#### 10.8.12 단계 3·5a 남은 것에서 구현으로 정한 값 (구현에서 정함, 사용자 승인 대기)

> **상태: 구현에서 정함, 사용자 승인 대기.** 2026-10-15 구현에서 설계 v6·10.2에 이름이나 형식이 없어 정했다. 확정 계약이 아니다.

| 구분 | 값 | 어디서 | 뜻·이유 |
|---|---|---|---|
| 마이그레이션 번호 | V21 `comments`, V22 `improvement_draft_runs`·`proposal_revision_citations`·`improvement_outcomes`·`report_review_stage_changes.actor_type` | 10.5 | 10.5는 V17·V19에 두었으나 구현 순서 때문에 뒤 번호로 더함 |
| 재계산 응답 | `{ runId, asOf, cutoff, same, items[{ subjectType, attribute, productId, rules, sourceCount, customerCount, original{rules, sourceCount, customerCount}\|null, same }] }` | `POST …/detections/{runId}/recalculations` | 저장 결과에만 있던 키는 `rules: []`로 싣는다 |
| Issue `resolution` | `{ relayopsCases, closedCases, confirmedResolved, resolvedRate, recontacts, recontactRate, note }` | Issue 상세(D32) | 비율 분모는 종료된 RelayOps Case. 재문의 = 그 Case를 `related_conversation_id`로 이은 새 Case가 종료 뒤 7일 안 |
| 작업 의견 | 요청 `{ targetType: ISSUE\|PROPOSAL\|ACTION, targetId, body(≤4000), onBehalfOfTarget? }`, 응답 `{ commentId, targetType, body, author, authorRole, onBehalfOfTarget, createdAt }`, 목록 `GET /api/console/comments?targetType=&targetId=` | 10.2·10.8.4 P4 | 오류 400 `INVALID_TARGET_TYPE`·`COMMENT_BODY_REQUIRED`·`INVALID_TARGET` |
| AI 초안 실패 사유 | `DRAFT_CITATION_OUT_OF_INPUT`, `DRAFT_NO_OBSERVATION_CITED`, `DRAFT_INVALID_CODE`, `DRAFT_EMPTY_FIELD`, 그리고 `INVALID_AI_OUTPUT`·`PROVIDER_FAILURE`·`PROVIDER_DISABLED` | `improvement_draft_runs.failure_reason`, 초안 응답 `failureReason` | D42 검사 항목별 이름 |
| AI 초안 응답·기록 | 성공 `제안 응답 + { status: "DRAFT", draftStatus: "SUCCEEDED" }`, 실패 `{ status: "FAILED", failureReason }`, 기록 `GET …/issues/{id}/proposal-drafts` → `items[{ runId, status, failureReason, provider, model, promptVersion, proposalId, createdAt }]` | `POST …/issues/{id}/proposal-drafts` | 실패도 200으로 돌려주고 기록에 남긴다 |
| 초안 분석기 | 규칙 기반 기준선 `proposal-template-v1`(근거 상위 3개 인용, 상품 키면 `PRODUCT_RETURN_RATE`), Gemini `proposal-draft-v1`. `VOC_AI_PROVIDER=gemini`만 Gemini, 그 밖은 기준선 | 10.3 | D55 "초안은 local·gemini 중 하나" |
| 초안 요청 `excerpts` | 유효 근거 최근 20개, 원문은 `VocService.maskText`로 가림. `evidence`는 조직 근거 자료 최근 10개 | 10.3 | — |
| 결과 기록 오류 | 409 `ACTION_NOT_MEASURING`, 409 `OUTCOME_TOO_EARLY`(측정 끝 + 성숙 지연 전), 400 `OUTCOME_FIELDS_REQUIRED`, 409 `OUTCOME_REQUIRED`(결과 없이 완료) | `POST …/improvement-actions/{id}/outcome`, 과제 상태 | `NOT_MEASURABLE`은 10.8.5 그대로, 메시지에 어느 기간의 어느 값인지 |
| 결과 응답 | `{ outcomeId, actionId, asOf, cutoff, metricCode, baseline{from, to, numerator, denominator, value, unlinkedRatio}, result{…}, maturationDays, externalFactors, limitations, interpretation: BEFORE_AFTER_ONLY, fixedNote, syntheticData }`, 없으면 `{ state: "NONE" }` | 결과 기록·조회 | 파생 버전 `metrics-v1` 저장 |
| 지표 계산 세부 | 미연결 비율 = 기간 시작 ~ 기간 끝 + 성숙 지연 사이에 발생한 키 일치 원천 중 주문 연결 없음 비율(원천이 없으면 비율 없음). `PRODUCT_RETURN_RATE` 분모 = 주문 묶음 중 배송 완료가 기간 끝 + 성숙 지연 이하, 분자 = 그중 반품 요청이 같은 한도 이하. 상품 무관 키면 분모 0(측정 불가) | D46 | — |
| 과제 응답 추가 | `policyReviewNeeded`(완료 + 상담 정책 대상), `supportAnalysisEvaluationTarget`(AI 평가 대상), `hasOutcome` | D48 | — |
| 계보 응답 | `{ from, id, masked, outcomes[], actions[], proposals[], issues[], observations[{observationId, sourceId, issueId, quote}], sources[], sourceRecords[], orders[] }`, 오류 400 `INVALID_LINEAGE_FROM` | `GET /api/console/lineage` | 시작점의 Issue 묶음을 위아래로 모두 싣는다 |
| 검수 자동 되돌림 | 2·3단계에서 AI 원본 개정판이 있는 제안이 반려되면 1단계로, `report_review_stage_changes.actor_type = SYSTEM`(changed_by 없음) | D57 | M-59 집계 기준 되돌림은 건너뜀 |

#### 10.8.13 단계 5b 남은 것에서 구현으로 정한 값 (구현에서 정함, 사용자 승인 대기)

> **상태: 구현에서 정함, 사용자 승인 대기.** 2026-10-15 내부 근거·근거 연결·평가 환류(D51)를 구현하며 10.2·10.5에 이름이나 형식이 없어 정했다. 확정 계약이 아니다.

| 구분 | 값 | 어디서 | 뜻·이유 |
|---|---|---|---|
| 마이그레이션 번호 | V23 `evidence_items` 내부 3유형 열(`internal_conversation_id`·`internal_metric_code`·`policy_version_id`), `evaluation_case_candidates`·`evaluation_candidate_decisions`·`evaluation_dataset_versions`·`evaluation_dataset_items` | 10.5 | 10.5는 V20에 두었으나 V20이 이미 적용돼 뒤 번호로 더함 |
| 근거 연결 저장 | 10.5의 `evidence_links` 대신 V22 `proposal_revision_citations.evidence_id`(개정판 단위, 추가만) | 제안·개정판, 보고서 7칸 | 제안 개정판이 인용한 근거를 한 표에 두려고. 별도 `evidence_links` 표는 만들지 않음 |
| 내부 근거 등록 | 요청 `{ type: INTERNAL_CASE\|INTERNAL_METRIC\|POLICY, title, claim, internalConversationId \| internalMetricCode \| policyVersionId }`. 외부 4칸·URL·수집일은 비움 | `POST /api/console/evidence-items` | 오류 400 `INTERNAL_REF_REQUIRED`(참조 없음·없는 Case·없는 정책 버전). 지표 코드는 형식만 확인 |
| 근거 응답 추가 | `internalConversationId`, `internalMetricCode`, `policyVersionId`. 내부 유형은 `url`·`collectedAt`·`applicability`·4칸이 `null` | 근거 목록·보고서 `evidence[]` | — |
| 제안 근거 연결 | 제안·개정판 요청에 `evidenceIds[]`, 개정판 응답에 `evidenceIds[]` | `POST …/issues/{id}/proposals`, `POST …/proposals/{id}/revisions` | 오류 400 `EVIDENCE_NOT_FOUND`(다른 조직·없는 id), 이때 제안도 저장 안 함 |
| 평가 후보 생기는 때 | 목록 조회 때 맞춤: `CORRECTION`(RELABEL·DISMISS 교정이 있는 원천), `HUMAN_ADDITION`(사람 추가 조각이 있는 원천), `AI_EVALUATION_ACTION`(주 대상이나 보조 대상이 AI 평가인 과제가 완료되면 그 Issue 근거 원천, D48). 조직·원천당 1건 | `GET /api/console/evaluation-candidates?status=DECIDED` | 기본은 검토 대기만(출력물 설계 1.3), 최대 200건 |
| 평가 후보 응답 | `items[{ candidateId, sourceId, reason, actionId, createdAt, maskedText, observations[{quote, subjectType, attribute, polarity}], decision{decision, reason}\|null }]`, `total` | 위 | 원문은 `VocService.maskText`로 같은 길이 가림, 인용은 가린 원문의 같은 구간 |
| 평가 후보 결정 | 요청 `{ decision: APPROVED\|REJECTED, reason }`(제외는 사유 필수), 409 `CANDIDATE_ALREADY_DECIDED`. 승인 때 가린 원문과 기대 조각을 결정 행에 고정 저장 | `POST …/evaluation-candidates/{id}/decision` | 승인 뒤 원문·교정이 바뀌어도 평가셋 내용은 그대로 |
| 평가셋 버전 | 요청 `{ label }`(영문·숫자·`.-_` 60자), 응답 `{ label, versionId, itemCount }`. 오류 400 `INVALID_LABEL`, 409 `EVALUATION_SET_EXISTS`, 409 `NO_APPROVED_CANDIDATES`. 그때까지 승인된 후보 전부를 담음. 목록 `GET /api/console/evaluation-sets` → `items[{label, itemCount, createdAt}]` | `POST /api/console/evaluation-sets` | AC-VOC-25: 승인 전 후보는 어떤 버전에도 없음 |
| 내보내기 형식 | JSON 배열, 사례 `{ id: "<label>:<candidateId>", split: "feedback", category: "feedback-<reason 소문자>", messages: [가린 원문], expected: [{quote, subjectType, attribute, polarity}], datasetVersion }` | `GET …/evaluation-sets/{label}/export` | 평가 하네스 `--cases` 입력 형식. 결과 파일이 사례 id를 남기므로 버전이 결과에 남음(AC-VOC-28) |

