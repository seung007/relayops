> **이 문서는 2026-09-04에 `docs/DOMAIN.md`로 통합되었습니다. 기준 문서가 아닙니다.**

# RelayOps CRM 맥락

마지막 갱신: 2026-09-03

실제 상담 조직의 일상 업무, 상태축, 채택 조건과 검증 가설은 [CRM 실무 운영 모델](./CRM_OPERATING_MODEL.md)을 기준으로 한다. 이 문서는 CRM 개념과 RelayOps의 데이터·기능 경계를 설명한다.

## 1. CRM이란 무엇인가

CRM은 Customer Relationship Management, 즉 고객 관계 관리다. 고객과 잠재 고객을 대상으로 발생한 접점과 업무를 한곳에서 기록하고, 관계를 더 잘 유지하기 위한 전략·프로세스·데이터·소프트웨어를 함께 뜻한다.

Salesforce는 CRM을 현재 및 잠재 고객과의 모든 상호작용을 관리하는 시스템으로 설명하며, 연락처·서비스 이슈·영업 기회·마케팅 활동을 중앙 기록으로 연결한다고 정의한다. Microsoft Dynamics 365는 고객 서비스의 `Case`를 여러 채널과 담당자를 거치며 접수부터 해결까지 추적하는 핵심 기록으로 설명한다.

근거:

- [Salesforce: What is CRM?](https://www.salesforce.com/crm/what-is-crm/)
- [Microsoft Learn: Overview of case management](https://learn.microsoft.com/en-gb/dynamics365/customer-service/administer/overview-cases)
- [Microsoft Learn: Dynamics 365 Customer Service](https://learn.microsoft.com/en-us/dynamics365/customer-service/implement/overview)

CRM은 단순 고객 주소록이 아니다. 다음 네 가지가 동시에 있어야 한다.

1. **고객 원장**: 고객 식별자, 연락처, 동의, 등급, 관계 정보
2. **상호작용 이력**: 문의, 답변, 메모, 구매, 불만, 처리 결과
3. **업무 프로세스**: 담당자, 상태, 우선순위, 승인, 해결 기준
4. **학습과 개선**: 응답 시간, 해결률, 반복 문의, 정책 병목 분석

## 2. 왜 사용하는가

고객 정보가 메신저·주문 시스템·상담원 개인 기억에 흩어지면 다음 문제가 생긴다.

- 고객이 같은 내용을 반복해서 설명한다.
- 담당자가 바뀔 때 맥락이 사라진다.
- 누가 언제 무엇을 처리했는지 증명하기 어렵다.
- 주문 상태와 상담 답변이 어긋난다.
- 반복 문의와 정책 문제를 수치로 발견하지 못한다.
- AI가 참고해야 할 신뢰 가능한 업무 원본이 없다.

CRM은 고객별 기록을 중심으로 이 정보를 연결해 서비스 품질, 처리 속도, 책임 추적성과 데이터 기반 개선을 가능하게 한다.

## 3. 어떻게 사용하는가

고객 서비스 CRM의 기본 순환은 다음과 같다.

```text
고객 식별
  → 문의 접수와 Case 생성
  → 고객·주문·과거 이력 결합
  → 우선순위와 담당자 결정
  → 정책 확인과 업무 처리
  → 필요 시 승인·이관
  → 고객 응답과 Case 종료
  → 이벤트·지표 분석
  → 정책과 자동화 개선
```

Microsoft의 Case Management 구성요소도 Case, 고객 활동, 지식 문서, Queue, SLA, Routing, Business Process Flow를 중심으로 한다. 채널톡·Zendesk·Intercom·Salesforce의 공개 문서를 비교하면 표현은 달라도 문의 유입, 분류, Queue·담당자 배정, 응답, 대기, 해결·종료, 품질 분석이 반복되는 공통 운영 흐름이다. RelayOps는 2주 프로젝트 범위에서 이 중 Case, Activity, Knowledge, Assignment, Status Transition, Approval을 먼저 구현한다.

상담원이 CRM을 사용하는 직접적인 이유는 기록을 남기기 위해서가 아니라 **지금 답해야 할 상담, 기다리는 상담, 승인받을 업무와 다음 행동을 놓치지 않기 위해서**다. 따라서 RelayOps는 입력 필드의 수보다 한 화면의 고객 맥락, 응답 의무, 대기 이유·기한, 다음 행동의 명확성을 우선한다.

### RelayOps의 Case 생성 기준

실제 서비스에서는 고객이 사전 질문에 문의 유형·문의 내용·주문 정보를 입력하고 제출한 시점에 Case를 생성한다. 입력 화면만 열고 제출하지 않은 경우에는 Case를 만들지 않는다. 현재 로컬 MVP에는 고객용 접수 화면이 없으므로 시드·Mock 메시지가 이 제출을 대신한다.

```text
사전 질문 제출
  → 고객·주문 식별
  → Case 생성
  → 담당자·상태 초기화
  → AI 분석 또는 상담원 처리 시작
```

MVP에서는 하나의 대화가 하나의 Case를 나타낸다. 같은 주문에서 취소와 배송처럼 주제가 늘어나면 Case를 분할하지 않고 상담 태그와 여러 Task로 구분한다. 다른 주문이나 종료 후 발생한 새 문제는 새로운 Case로 만들고 고객·주문·이전 Case 참조로 맥락을 연결한다.

### 해결과 종료

`해결됨`과 `종료됨`을 구분한다.

| 상태 | 의미 | 후속 동작 |
|---|---|---|
| `IN_PROGRESS` | 상담원이 고객 문제를 처리 중 | 답변·Task·승인 진행 |
| `SNOOZED` | 고객 답변이나 추가 확인을 기다림 | 조건 충족 또는 고객 응답 시 진행중 복귀 |
| `RESOLVED` | 답변 또는 업무 처리를 완료하고 고객 확인을 기다림 | 고객 이의 제기 시 진행중 복귀 |
| `CLOSED` | 처리 결과와 종료 사유가 확정된 종결 상태 | 다시 열지 않고 관련 새 Case 생성 |

최종 답변이나 Tool 결과를 안내한 뒤 고객이 해결을 확인하면 `CONFIRMED_RESOLVED`, 추가 요청 없이 유예 시간이 지나면 `ASSUMED_RESOLVED`로 종료한다. 추가 정보가 필요하다는 질문에 고객이 답하지 않은 경우에는 해결로 계산하지 않고 `ABANDONED_NO_RESPONSE`로 종료한다. 유예 시간은 운영 설정으로 두며 특정 제품의 값을 그대로 복제하지 않는다.

Zendesk도 상담원이 해결한 Ticket을 `Solved`로 둔 뒤 일정 기간 후 `Closed`로 전환하고, Closed 이후 답변은 기존 Ticket을 다시 열지 않고 관련 Follow-up Ticket을 생성한다. Intercom은 AI 결과를 Confirmed resolved, Assumed resolved, Escalated, Abandoned로 나누어 측정한다.

근거:

- [Zendesk: Solved와 Closed의 차이](https://support.zendesk.com/hc/en-us/articles/4408887712154-What-is-the-difference-between-a-solved-ticket-and-a-closed-ticket)
- [Zendesk: Closed Ticket의 Follow-up](https://support.zendesk.com/hc/en-us/articles/4408883882522-Creating-a-follow-up-for-a-closed-ticket/)
- [Intercom: Fin AI Agent reporting](https://www.intercom.com/help/en/articles/7837533-fin-ai-agent-reporting)

## 4. CRM의 종류와 RelayOps 위치

| 구분 | 목적 | RelayOps 적용 |
|---|---|---|
| 운영 CRM | 고객 접점과 반복 업무 실행 | 핵심 범위 |
| 분석 CRM | 고객·상담 데이터를 지표로 분석 | 이벤트 기반 최소 범위 |
| 협업 CRM | 부서·상담원 간 맥락 공유 | 담당자·내부 메모·감사 이력 |
| 전략 CRM | 고객 중심의 장기 사업 전략 | 포트폴리오 범위 밖 |

RelayOps의 정확한 분류는 **이커머스 고객 서비스 CRM + 상담 Case Management + 통제된 AX 자동화**다. 영업 파이프라인, 리드 관리, 마케팅 캠페인을 다루는 영업 CRM 전체를 만들지 않는다.

## 5. CRM·상담도구·거래 데이터의 경계

| 시스템 | 원본 책임 | RelayOps에서의 역할 |
|---|---|---|
| CRM | 고객, 상담 Case, 접점, 담당자, 처리 이력 | RelayOps SaaS의 중심 |
| 상담 수신함 | 채널 메시지 송수신과 상담원 작업 화면 | CRM Case를 조작하는 UI |
| Local Commerce Mock | 주문, 결제, 출고의 테스트 상태 | AX 상담 시나리오를 검증하는 로컬 Adapter |
| 지식 검색 | 승인된 정책·매뉴얼의 검색 파생본 | 답변과 판단의 근거 제공 |
| AI Agent | 분류·요약·검색·제한된 Tool 요청 | 원장을 직접 수정하지 않는 보조 실행자 |

실제 서비스에서는 외부 거래 시스템의 주문 상태를 조회해야 하지만, 현재 프로젝트는 로컬 Mock Adapter만 사용한다.

## 6. RelayOps의 CRM 데이터 모델

```text
Organization ─ Member(User, Role)
      │
      ├─ Customer ─ Order ─ OrderItem / Payment / Fulfillment
      │      │
      │      └─ Conversation(Case, MVP 1:1)
      │             ├─ Message(Activity)
      │             ├─ ConversationRead
      │             ├─ StatusHistory
      │             ├─ ResolutionOutcome
      │             ├─ RelatedCase
      │             └─ TaskRun ─ Claim ─ Approval ─ ToolExecution
      │
      └─ PolicyDocument ─ PolicyVersion ─ SearchChunk
```

정규화 원칙:

- 고객과 상담을 분리해 한 고객의 여러 상담을 보존한다.
- 메시지와 상태 이력을 분리해 상태 변경이 대화를 덮어쓰지 않게 한다.
- 사용자별 읽음 원장을 두어 `안 읽음`을 상담 상태로 저장하지 않는다.
- 승인과 AI Task 상태를 상담 상태와 분리한다.
- 주문·결제·출고는 각각의 상태와 변경 시점을 독립적으로 보존한다.
- 정책 원본·버전과 검색용 청크를 분리한다.
- 종료된 Case는 수정 가능한 업무 공간으로 다시 열지 않고 새 Case에서 참조한다.
- Case 상태, 해결 결과, 응답 필요, 승인 상태, Task 상태를 서로 다른 책임으로 관리한다.

## 7. RelayOps에서 구현할 CRM 기능

### 현재 P0

- 고객·주문·상담 통합 맥락 조회
- 진행중·고객 대기·해결됨·종료됨 Case 상태와 전이 이력
- 해결 결과와 종료 후 관련 새 Case
- 사용자별 안 읽음과 응답 필요 분리
- 담당자 배정
- 고객 답변·내부 메모·SYSTEM 로그 분리
- 본인 WEB 메시지 수정과 `수정됨` 표시
- 승인 Queue와 승인·거절
- 주문 취소 Tool, 멱등성, 재시도, 결과 대사
- 감사 이벤트와 Outbox

### 현재 AX 수직 흐름

- 문의 의도·요약·위험도·추천 행동의 구조화 분석
- 승인·시행 중인 정책 근거 연결
- 고위험 취소 추천과 사람 승인 요청 연결
- 분석 실행과 생성된 Task의 추적 가능한 연결
- 배송 문의의 저위험 읽기 전용 분석

배송·정책 문의의 **고객 자동 전송**은 아직 구현되지 않았다. 현재는 분석 결과만 운영 화면에 표시된다. 확정된 목표는 `AX-ROUTE` R1 조건을 모두 만족할 때 AI가 고객에게 직접 답변하는 것이며, 요구사항 ID는 `FR-114`다.

현재 분석 Provider는 외부 LLM이 아닌 결정론적 로컬 기준선이다. Provider 계약과 출력 검증은 구현됐지만 실제 LLM 비교·평가는 아직 남아 있다.

### 이후 P1

- 고객 프로필 수정, 태그와 동의 정보
- 사람이 AI 분류·요약을 교정하는 기능
- AI 자동 답변 이후의 상담원 사후 정정 흐름
- SLA 응답 기한과 초과 Queue
- 실제 LLM Provider와 기준선 비교
- 실제 상담원 형성 평가에서 확인된 화면·입력·상태 개선
- 상담원 채택, 첫 응답, 재문의, CSAT를 포함한 운영 대시보드

### 배제

- 영업 리드·기회·견적 파이프라인
- 마케팅 캠페인 자동화
- 자체 주문·재고·배송 시스템 구축
- 공개되지 않은 채널톡 API 또는 내부 구조 복제
- AI의 무승인 금전·고객 권리 변경

## 8. 외부 처리 경계와 실패 복구

외부 처리는 RelayOps 밖의 Commerce·결제·WMS·메시징 시스템을 조회하거나 그 상태를 변경하는 작업이다. 현재는 실제 쇼핑몰 API 대신 Local Commerce Mock으로 같은 계약과 장애를 재현한다.

| Tool 계약 | 역할 | 현재 구현 |
|---|---|---|
| `readOrder` | 최신 주문·결제·출고 상태 조회 | Local Mock |
| `cancelOrder` | 승인된 취소를 멱등키로 실행 | Local Mock |
| `getCancellationResult` | 응답 유실 후 외부 처리 결과 대사 | Local Mock |

```text
승인 완료
  → 최신 주문 상태 재검증
  → 멱등키로 cancelOrder 실행
  → 성공: 내부 거래 상태와 고객 안내 반영
  → timeout: 같은 키로 제한 재시도
  → 결과 미확인: getCancellationResult로 대사
  → 영구 실패: 거래 상태를 유지하고 상담원 이관
```

LangGraph나 LLM이 이 경계를 우회할 수 없도록 Tool Runner가 승인 상태·정책 버전·최신 주문 상태를 다시 검증한다. 외부 성공을 확인하기 전에는 고객에게 완료라고 안내하지 않는다.

## 9. 측정과 KPI

각 단계의 상태 변화와 시각을 Audit·Outbox·실행 원장에 남기고 같은 `case_id`, `task_run_id`, `analysis_run_id`로 연결한다.

```text
case.created
ai.analysis.started → ai.analysis.completed | ai.analysis.failed
approval.requested → approval.approved | approval.rejected
tool.started → tool.succeeded | tool.failed | tool.reconciled
case.resolved → case.closed
```

### 핵심 KPI

| 지표 | 정의 | 목적 |
|---|---|---|
| 안전한 Task 완료율 | 정책·권한·승인 규칙을 지키고 확정 결과까지 도달한 Task / 시작 Task | 주문 취소 수직 흐름의 대표 KPI |
| 전체 처리 시간 | `case.created`부터 `case.resolved`까지 | AX 적용 전후의 처리 병목 확인 |
| 승인 대기 시간 | `approval.requested`부터 결정까지 | 사람 승인 병목 확인 |
| 잘못된·중복 실행 건수 | 취소 불가·미승인·동일 키 중복 실행 | 안전 가드레일, 목표 0건 |

### 보조 지표

- AI 첫 시도 검증 통과율과 보정 후 회복률
- Schema·의도·추천 행동 정확도와 승인 누락
- 정책 근거 없음 처리율과 근거 출처 정확도
- Provider별 응답 지연·호출 비용
- 오류 코드별 실패·재시도·대사 비율

### 실사용 검증 지표

- 대상 Case 중 RelayOps 안에서 끝까지 처리한 비율
- Case당 화면 이동·수동 입력·처리 시간
- AI 제안의 채택·수정·거절 비율
- 고객 확인 해결률, 재문의율, 반복 설명 횟수와 CSAT
- 미배정·응답 누락·대기 기한 초과 건수

상담원 이관율은 무조건 낮추는 목표로 사용하지 않는다. 주문 취소처럼 의도적으로 사람 승인이 필요한 업무에서는 올바른 이관이 안전한 결과이기 때문이다. 현재는 이벤트와 실행 원장을 기반으로 안전·처리 KPI API와 이력 화면을 제공한다. 상담원 채택과 고객 결과 지표는 실제 사용자가 반복해서 사용하기 전에는 프로젝트 성과로 주장하지 않는다.

## 10. AX가 붙는 위치

SaaS CRM이 먼저 고객·상담·업무 상태를 구조화해야 AI가 안전하게 작동할 수 있다.

```text
CRM 원장과 운영 규칙
  → AI 의도 분류·요약
  → 승인 정책 검색
  → 허용 Tool 선택
  → 위험도에 따른 사람 승인
  → 실행 결과와 근거 기록
  → 평가셋과 KPI로 개선
```

AI의 가치는 챗봇 화면 자체가 아니라 상담원이 반복해서 하던 탐색·확인·기록·실행 시간을 줄이면서 실패를 추적 가능하게 만드는 데 있다.
