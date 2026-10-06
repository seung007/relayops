# RelayOps 스택 간 계약

이 문서는 **Next.js / Java / Python 세 스택 사이 입출력과 책임 경계의 기준**이다. 업무 규칙과 인수 조건은 문서 지도에 지정된 원본을 함께 따른다.
승인된 계약을 공유하면 서로의 내부 구현을 몰라도 작업할 수 있다. 문서에 적혀 있다는 사실만으로 검토 중인 변경이 승인된 것은 아니다.
계약 변경안과 영향을 먼저 보고하고 사용자 승인 후 ADR과 관련 설계를 맞춘다. 실제 코드 반영과 검증은 별도 구현 작업이며, 지원 현황은 `IMPLEMENTATION_GAP_AUDIT.md`에서 확인한다.

> **2026-09-23 확정 (ADR-044):** 아래 2026-09-12 검토 대기 3건(`summary` 필수화, 입력 `messages[].id`와 감정 근거 ID 참조 규칙, `ESCALATED` 읽기 전용)과 4.2.1·4.2.2 구체안을 사용자가 설계대로 확정했고 같은 날 코드에 반영했다. 아래 인용은 당시 경계 기록으로 남긴다.

> **2026-09-12 승인 경계 (2026-09-23 확정됨):** 4.1의 `summary` 필수화, 입력 `messages[].id`와 감정 근거 ID 참조 규칙, 7절의 `ESCALATED` 읽기 전용 호환·신규 쓰기 제한은 앞선 문서 수정에서 추가한 **검토 대기 제안**이다. 예시와 표는 제안을 포함하며 현재 구현 계약을 증명하지 않는다. 아래 제안만으로 필수 필드·DB enum·기존 데이터·테스트를 변경하지 않는다. 요약 제공·사람 이관 후 처리 지속이라는 기존 업무 원칙과 구체적인 API·호환성 선택을 구분한다. 승인 상태는 [ADR-036](DECISIONS.md#adr-036-고객-중심-상담-원칙과-현재-mvp의-문서-기준을-통일한다)을 따른다.

> **2026-09-14 승인 경계:** `R3_APPROVAL`은 유지하되 Java가 `requiredAuthority = AGENT | MANAGER`를 결정한다. 출고 전 전체 취소의 표준 조건은 담당 상담사가 실행 확인하고, 정책이 허용한 예외·위임 한도 초과만 운영 관리자 권한을 가진 팀장이 승인한다. 2026-09-25 코드·DB에 반영했다(V7, `approvals.required_authority`). 역할 전환 화면과 역할별 E2E는 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md)에서 추적한다.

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

`evidence`의 `policyId`는 정책 문서 ID, `policyVersionId`는 Java 원본 정책 버전 행 ID다. Java는 두 ID와 `version`, `indexVersion`을 현재 승인·시행 중인 원본 및 활성 검색 인덱스와 대조한다. 하나라도 다르면 근거로 인정하지 않는다.

`sentiment`, `sentimentSignals`, `signalMessageIds`는 기존 목표 계약의 필수 필드다. `summary`는 `FR-104`의 한국어 상담 요약을 API로 전달하는 제안이며, 필수화는 검토 대기다. 고객의 요청·확인된 사실·아직 하지 않은 일을 구분한다. 입력 `messages[].id` 도입과 `signalMessageIds`가 해당 고객 메시지만 참조하도록 검증하는 구체적 계약도 검토 대기다. 근거를 조작하거나 내부 메모를 고객 발언으로 취급하지 않는 원칙은 유지한다. 취소·반품·배송 지연 같은 상황 자체를 `NEGATIVE`로 분류하지 않고 고객의 표현만 분류한다. `NEGATIVE`는 답변 태도 보조값이며 단독 이관 명령이 아니다. 현재 Provider 지원 여부는 `IMPLEMENTATION_GAP_AUDIT.md`에서 관리한다.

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

MVP 2 VOC 값(`VocSourceType`·`SubjectType`·`Attribute`·`Polarity` 등)은 9.5절에 있다.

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
| `GET` | `/api/console/voc/observations` | 의견 조각 목록(현재 값). 조건 `subjectType`·`attribute`·`polarity`·`origin`·`includeDismissed`(기본 `false`), `from`·`to`(시간대 포함 ISO-8601, `voc_sources.occurred_at` 기준), `page`(0부터)·`size`(기본 50, 최대 200) | 조직 구성원 |
| `GET` | `/api/console/voc/sources/{id}` | 원문, 의견 조각과 원문 구간, AI 원래 값, 교정 이력, 분석 실행 기록 | 조직 구성원 |
| `POST` | `/api/console/voc/observations/{id}/corrections` | 교정. `{ "type": "RELABEL", "subjectType", "attribute", "polarity", "reason" }`(세 값 모두 필수) 또는 `{ "type": "DISMISS", "reason" }`. `DISMISS` 뒤의 `RELABEL`은 복원과 값 변경을 함께 한다 | ADMIN·MANAGER 전체, AGENT는 현재 담당 Case의 의견만 |
| `POST` | `/api/console/voc/sources/{id}/observations` | 놓친 의견 추가. `{ "spanStart", "spanEnd", "subjectType", "attribute", "polarity", "reason" }`. 원문 문자열은 Java가 구간에서 잘라 저장. 성공한 AI 분석이 있는 원천에만 추가할 수 있다(없으면 409). 응답 201 | 교정과 같음 |
| `GET` | `/api/console/voc/taxonomy` | 화면 선택지용 분류 값 목록. `{ "version", "subjects": [{ "code", "name", "attributes": [{ "code", "name" }] }], "polarities": [{ "code", "name" }] }`. YAML 순서를 지킨다 | 조직 구성원 |

오류: 권한 없음 403, 조직 밖 자원 404, 구간 범위·대상-속성 조합 오류 400(`VOC_SPAN_OUT_OF_RANGE`·`VOC_INVALID_LABEL`), 사유 누락 400(`VOC_REASON_REQUIRED`, 300자 초과는 `VOC_REASON_TOO_LONG`), 현재 값과 같은 값 바꾸기 400(`VOC_NO_CHANGE`), 이미 의견 아님인 조각에 다시 의견 아님 409(`VOC_ALREADY_DISMISSED`), 이미 성공한 원천 재분석 409(`VOC_ALREADY_EXTRACTED`), 분석 실행 중 409(`VOC_EXTRACTION_RUNNING`), AI 분석 전 사람 추가 409(`VOC_NOT_EXTRACTED`).

원문 구간은 API 전체에서 유니코드 코드 포인트 기준이다. 화면은 JavaScript `Array.from(text)` 기준으로 바꿔 강조한다.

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
| `classification_corrections` | `observation_id`, `correction_type`, `taxonomy_version`, 이전 값 3개, 새 값 3개, `reason`, `actor_id`, `created_at` | 추가만 가능. 현재 값 = 마지막 교정, 없으면 원래 분류. `DISMISS`는 새 값을 비우고 목록·집계에서 뺀다 |

모든 테이블은 `organization_id`와 복합 외래 키로 조직을 묶는다. 교정과 사람 추가는 감사 이력에 남긴다.

### 9.5 분류 값 목록 `voc-taxonomy-v1`

```
VocSourceType   SUPPORT_REQUEST · PRODUCT_REVIEW · CANCELLATION_REASON · RETURN_REASON  (2-1은 SUPPORT_REQUEST만)
VocOrigin       AI · HUMAN
VocRunStatus    SUCCEEDED · PARTIAL · FAILED
CorrectionType  RELABEL · DISMISS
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
