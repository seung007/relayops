> **이 문서는 2026-09-04에 해체되었습니다. 기준 문서가 아닙니다.**
>
> ERD와 검색 인덱스 경계 → `docs/DOMAIN.md` 9-2절
> AX 확장 순서 → `docs/IMPLEMENTATION_GAP_AUDIT.md` 6절
> 나머지는 `DOMAIN.md`·`REQUIREMENTS.md`·`CHANNELTALK_PARITY.md`·`IMPLEMENTATION_GAP_AUDIT.md`와 중복이었고, 2주 WBS는 3스택 분리 이전 일정이라 폐기했습니다.

# RelayOps 제품 청사진 v5

작성일: 2026-09-03

## 1. 한 문장 정의

> **RelayOps는 CS 전담 조직도 법무 인력도 없는 스타트업이, 담당자가 바뀌어도 같은 문의에 같은 답을 내도록 판정 기준을 시스템에 두는 B2B SaaS 고객 서비스 CRM이다.**

정의의 원본은 `docs/DOMAIN.md` 1절이다. 여기서 고치지 않는다.

**"멀티테넌트"라고 쓰지 않는다.** 현재 `organization_id = 1`은 로컬 데모 경계이며 멀티테넌시는 구현되지 않았다.

구현·인수 판정의 단일 기준은 `docs/REQUIREMENTS.md`다. 경로 판정은 그 문서 3.1절 `AX-ROUTE` 결정표를 따른다.

핵심 문제·암묵지·데이터·소통·KPI의 상세 근거는 `docs/DOMAIN.md`에서 관리한다.
채널톡 공개 동작과 RelayOps 구현 범위의 대응 근거는 `docs/CHANNELTALK_PARITY.md`에서 관리한다.
CRM의 정의, Case 생명주기, 외부 처리와 KPI는 `docs/DOMAIN.md`, 구현 인수 조건은 `docs/REQUIREMENTS.md`에서 관리한다.

## 2. 솔루션 청사진

```text
[상담 채널]
     ↓
[Case Intake·Lifecycle] ── 고객·주문 연결 ── [Commerce RDB/Tool]
     ↓                                      ↑
[Policy Retrieval] ── 승인 문서 근거         │ 제한된 읽기/쓰기 Tool
     ↓                                      │
[Task Orchestrator] ── 규칙·상태 검증 ── [Human Approval]
     ↓                                      │
[Tool Runner] ── 멱등성·재시도·대사 ────────┘
     ↓
[RDB State + Audit + Outbox] ── 운영 지표·고객 안내
```

### 계층별 책임

| 계층 | 책임 | 하지 않는 일 |
|---|---|---|
| SaaS/RDB | 고객·주문·상담·승인·현재 상태의 원본 | LLM 답변을 원본으로 저장 |
| Policy Retrieval | 승인된 정책의 근거 탐색과 인용 | 실시간 주문·결제 조회 |
| Task Orchestrator | 입력 검증, 분기, 승인, 상태 전이 | 자유형 무제한 Agent 실행 |
| Commerce Tool | 외부 시스템 조회·변경 계약 | 비공개 채널톡 API 추정 |
| Audit/Outbox | 변경 이유 보존과 후속 이벤트 발행 | 실패 숨기기 |
| AI Agent | 의도 분류, 정보 수집, 근거 검증, 위험도 판단, **조건 통과 시 고객에게 자동 답변**, 고위험 승인 요청, 이관 판단 | DB 직접 수정, 승인 없는 거래 변경, 근거 없는 완료 안내, 조건 미달 상태의 자동 전송 |
| Customer Surface | 고객의 문의 제출, 처리 상태 확인, 답변 수신, 해결 여부 선택 | 외부 채널 API 복제, 실시간 WebSocket 채팅 서버 |

## 3. 선정 근거

공식 채널톡 문서에서 ALF 태스크는 주문 조회, 취소, 반품, 교환 같은 실제 업무를 함수·코드·조건 분기·상담사 승인으로 처리한다. 테스트 환경과 실행 로그도 제공한다.

- [ALF 태스크](https://docs.channel.io/help/ko/articles/%ED%83%9C%EC%8A%A4%ED%81%AC-ALF-v2-2a16be8b)
- [ALF 테스트](https://docs.channel.io/help/ko/articles/ALF-%ED%85%8C%EC%8A%A4%ED%8A%B8-bffe077d)
- [ALF 통계](https://docs.channel.io/help/ko/articles/ALF-%ED%86%B5%EA%B3%84--932cae8a)

따라서 이 주제는 상담 UI만 복제하는 프로젝트가 아니라 다음 AX 역량을 한 흐름으로 증명할 수 있다.

- 고객 업무 프로세스 분석
- 관계형 업무 데이터 설계
- 외부 시스템 Tool 연결
- 사람 승인과 실패 분기
- AI 실행·비용·품질 평가

## 4. 공개 동작과 자체 설계 구분

### 공식 문서에서 확인

- 주문 조회·취소·반품·교환 태스크
- 자연어 트리거와 고객·상담 조건 필터
- 함수·코드·브라우저 자동화 단계
- 조건·실패 분기와 상담사 승인
- 테스트/라이브 환경과 실행 로그
- 해결률, 비용 절감, CX 지표

### 포트폴리오를 위한 자체 설계

- 내부 테이블과 정규화 방식
- 상태 이름과 상태 전이
- 멱등키, 감사 이벤트, Transactional Outbox
- 승인 금액과 위험도 기준
- 이후 적용할 RAG·모델·평가 파이프라인

## 5. 첫 제품 범위

### 포함

- 조직과 상담사 역할
- 고객용 Local Test Surface: 문의 입력, AI 처리 상태 확인, 답변 수신, `해결됨`/`해결되지 않음` 선택, 상담사 연결 상태 확인
- 고객 문의 제출 기반 Case 접수와 LangGraph 실행 연결
- 배송·정책 저위험 문의의 조건부 AI 자동 답변
- 근거 부족·저확신의 1회 추가 질문 또는 상담사 이관
- 행동 기준 상담함 Queue 6종과 문의 유형 보조 필터 4종
- 진행중·고객 대기·해결됨·종료됨 상담 상태와 담당자
- 종료 결과와 종료 후 관련 새 Case
- 사용자별 안 읽음 목록
- 고객·상품·주문·주문품목·결제·출고
- 상담함, 고객 응대·내부 메모·로그 메시지, 고객·주문 맥락
- 상담사 본인 WEB 메시지 수정, 작성자·운영 관리자의 상담사 메시지 소프트 삭제와 `수정됨`·`삭제됨` 표시. 외부 채널은 RelayOps 표시만 제거
- 출고 전 주문의 전체 취소 요청
- 별도 ALF 승인 목록과 승인·거절
- 업무 상태와 감사 이력
- Hook 발행을 위한 Outbox 이벤트

### 배제

- 실제 결제사·쇼핑몰 API와 채널톡 비공개 API
- 실시간 WebSocket 채팅 서버
- 전화·부재중 상담과 실제 외부 메신저 송수신
- 고객 메시지·SYSTEM 로그 수정 및 삭제
- 고객용 읽음 확인
- 부분 취소 금액 재계산
- 반품·교환·배송지 변경
- 자체 LLM 학습
- 무제한 자유형 Agent
- 결제·요금제와 공개 가입

## 6. 핵심 상태 전이

```text
상담: IN_PROGRESS ↔ SNOOZED(고객 대기) → RESOLVED → CLOSED
해결 이의: RESOLVED → IN_PROGRESS
종료 후 재문의: CLOSED는 유지하고 related_case_id를 가진 새 IN_PROGRESS Case 생성
읽음: 사용자별 last_read_message_id로 별도 계산
태스크: CREATED → WAITING_APPROVAL → SUCCEEDED | CANCELED | FAILED
승인: PENDING → APPROVED | REJECTED
취소: REQUESTED → COMPLETED | REJECTED | FAILED
주문: PAYMENT_COMPLETED | PREPARING → CANCELED
결제: PAID → REFUND_PENDING → REFUNDED
출고: UNFULFILLED | READY → CANCELED
```

고객 대기 상담에 고객 또는 상담사이 메시지를 보내면 진행중으로 돌아간다. 고객이 `해결되지 않음`을 선택하면 `RESOLVED`에서 진행중으로 돌아가고 사람 응답 필요 Queue로 간다. `RESOLVED`는 고객 확인 전 다시 진행할 수 있지만 `CLOSED`는 종결 상태다. 종료 결과는 해결 확인, 유예 종료, 추가 정보 무응답, 이관, 실패를 구분한다. 안 읽음, 승인 대기, AI 처리 중, 실행 실패는 상담 상태를 대체하지 않고 독립 배지와 Queue 조건으로 표시한다.

이 상태 모델은 현재 스키마·API·UI·회귀 테스트에 반영되어 있다. 대기 이유·재개 시각 전용 컬럼은 `FR-118`로 남아 있다.

## 7. 정규화 RDB

```mermaid
erDiagram
  ORGANIZATIONS ||--o{ ORGANIZATION_MEMBERS : has
  USERS ||--o{ ORGANIZATION_MEMBERS : joins
  ORGANIZATIONS ||--o{ CUSTOMERS : owns
  ORGANIZATIONS ||--o{ PRODUCTS : owns
  CUSTOMERS ||--o{ ORDERS : places
  ORDERS ||--|{ ORDER_ITEMS : contains
  PRODUCTS ||--o{ ORDER_ITEMS : referenced_by
  ORDERS ||--|| PAYMENTS : paid_by
  ORDERS ||--|| FULFILLMENTS : fulfilled_by
  CUSTOMERS ||--o{ CONVERSATIONS : opens
  CONVERSATIONS ||--o{ CONVERSATIONS : relates_to
  CONVERSATIONS ||--o{ MESSAGES : contains
  TASK_DEFINITIONS ||--o{ TASK_VERSIONS : versions
  TASK_VERSIONS ||--o{ TASK_RUNS : executes
  CONVERSATIONS ||--o{ TASK_RUNS : starts
  TASK_RUNS ||--|| CANCELLATION_CLAIMS : creates
  CANCELLATION_CLAIMS ||--|{ CANCELLATION_ITEMS : targets
  ORDER_ITEMS ||--o{ CANCELLATION_ITEMS : claimed
  CANCELLATION_CLAIMS ||--|| APPROVALS : requires
  POLICY_DOCUMENTS ||--o{ POLICY_VERSIONS : versions
  POLICY_VERSIONS ||--o{ CANCELLATION_CLAIMS : governs
```

분리 이유:

- 주문과 품목을 분리해야 부분 취소로 확장할 수 있다.
- 결제와 출고는 주문과 상태 변화 주기 및 외부 시스템이 다르다.
- 정책·태스크는 버전을 고정해야 과거 실행을 재현할 수 있다.
- 클레임과 승인은 다른 책임이며 승인 없는 자동 변경을 차단해야 한다.
- 감사 로그는 현재 상태가 아니라 상태가 변한 이유를 보존한다.

## 8. 자동화에 필요한 데이터

### 업무 입력

- 고객 식별키와 상담 ID
- 주문번호, 주문 품목, 결제·출고 현재 상태
- 고객 요청 유형과 취소 사유
- 적용할 정책·태스크 버전

### 실행 통제

- 멱등키
- 실행 상태와 시작·종료 시각
- 승인자, 승인 시각, 결정 사유
- 외부 도구 입력·출력과 오류 코드
- 재시도 횟수와 최종 결과

### 운영 개선

- Case 접수·해결·종료 시각과 종료 결과
- 안전한 업무 완료율과 전체 상담 처리 시간
- 승인 대기 시간과 위험·중복 실행 건수
- AI 업무 적합도와 상담사 전환 사유
- 정책·태스크 버전별 실패율
- 모델, 프롬프트, 검색 근거, 토큰, 비용

## 9. RAG 자료 경계

### 포함

- 승인된 취소·반품·교환·환불 정책
- 상담 매뉴얼과 승인된 FAQ
- 상품 사용·문제 해결 문서
- 문서 버전, 시행일, 출처, 승인 상태

### 배제

- 실시간 주문·결제·재고·배송 상태
- 고객 이름, 연락처, 주소, 결제 정보
- API 키와 내부 자격증명
- 폐기·미승인·충돌 문서

원칙: RAG는 규칙을 찾고, RDB·Tool은 현재 거래 상태를 읽고 변경한다.

## 10. AX 확장 순서

1. SaaS 원본 데이터와 상태 전이를 먼저 완성한다.
2. 주문 읽기·취소 Tool을 명시적 JSON Schema로 감싼다.
3. 정책 문서 버전 관리와 검색 평가셋을 만든다.
4. 의도 분류와 정책 검색을 연결하고, `AX-ROUTE` R1 조건을 모두 만족할 때만 고객에게 자동 답변한다. 낮은 확신·근거 부족·분류 불가는 추가 질문 또는 상담사 이관으로 끝낸다.
5. 상담사·관리자 과업 테스트로 상태·다음 행동·화면 흐름을 검증한다.
6. 검증된 업무 절차를 LangGraph 상태 그래프로 표현하되 RDB·권한·ToolRunner가 최종 통제를 맡는다.
7. Agent가 Tool을 요청하되 금전 변경은 승인 경계를 유지한다.
8. Recall@k, 안전한 업무 완료율, 처리·승인 시간, 채택·재문의, p95 지연, 건당 비용을 측정한다.

## 11. 2주 WBS

| 기간 | 결과물 | 완료 기준 |
|---|---|---|
| 1~2일 | SaaS 세로 흐름 | 상담→주문→취소 요청→승인→감사 이력 동작 |
| 3일 | API·DB 보강 | 인증 경계, 입력 검증, 상태 전이 테스트 |
| 4~5일 | Tool 계층 | 주문 조회·취소 Mock Adapter, 실패·재시도·멱등성 |
| 6~7일 | RAG v1 | 승인 정책 수집, 청킹, 출처 응답, Recall@k 기준선 |
| 8~9일 | Agent 흐름 | 구조화 분석, 정보 수집, 정책 근거, Tool 제안, 사람 승인 |
| 10일 | 평가 | 12개 핵심 시나리오 자동 회귀 테스트 |
| 11일 | 형성 사용성 평가 | 대체 상담사 3명·관리자 역할 1명의 핵심 과업 관찰 |
| 12일 | 관측·디자인 수정 | 관찰된 P0 문제와 오류·빈 상태 마감 |
| 13일 | LangGraph·LLM 검증 | 검증된 절차화와 실제 Provider 비교 |
| 14일 | 포트폴리오 | 아키텍처, 수치, 실패·개선 기록, 발표 자료 |

## 12. 첫 완성본의 인수 조건

- 배송 전 주문만 취소 승인 요청을 만들 수 있다.
- 같은 주문의 같은 요청은 여러 번 실행되지 않는다.
- 승인 결과가 주문·품목·결제·출고·태스크에 일관되게 반영된다.
- 승인자·정책 버전·결정·시각이 감사 이력에 남는다.
- Hook 발행 대상이 같은 트랜잭션의 Outbox에 기록된다.
- 배송 중 주문은 취소하지 않고 반품·상담사 확인으로 분기한다.
- 해결과 종료를 구분하고 종료된 Case는 다시 열지 않는다.
- 종료 후 재문의는 고객·주문·이전 Case를 연결한 새 Case로 생성한다.
- 핵심 KPI를 화면 추정이 아니라 단계 이벤트와 실행 원장에서 계산한다.
- 배송·정책 문의가 R1 조건을 모두 만족할 때만 고객에게 자동 답변된다.
- 근거 부족·저확신·분류 불가·Provider 실패·Tool 실패는 자동 답변 없이 사람 개입 Queue로 끝난다.
- 고객이 문의 제출부터 해결 확인까지 로컬 고객 화면에서 완결할 수 있다.
- 자동 처리 경로에 최대 반복 횟수와 종료 조건이 있다.

## 13. 구현 진행 현황

2026-09-03 기준:

| WBS | 상태 | 구현 근거 |
|---|---|---|
| 1~2일 SaaS 세로 흐름 | 완료 | 상담→주문→취소 요청→승인→감사 이력 |
| 3일 API·DB 보강 | 로컬 기준 완료 | 상태 제약·멱등성·`RESOLVED`·종료 결과·관련 Case와 마이그레이션 |
| 4~5일 Tool 계층 | 로컬 기준 완료 | Adapter, 실행 원장, timeout 재시도, 응답 유실 대사, 영구 실패 전환 |
| 6~7일 RAG v1 | 진행 중 | 정책 적재·FTS·12문항 평가 완료, Precision@3 개선·실제 문서 확장 필요 |
| 8~9일 Agent 흐름 | 로컬 기준 완료 | 의도·요약·위험도·행동 구조화, 정책 근거, 승인 Task 연결, 분석 원장 |
| 10일 평가 | 진행 중 | 검색 12문항·AI 24문항·업무 회귀 27개 통과, 실제 Gemini 비교는 미실행 |
| 11일 관측성 | 핵심 완료 | Case·승인·Tool 원장의 핵심 KPI 집계 API와 이력 화면, 장기 추세는 후속 |
| 12일 이후 | 진행 중 | LangGraph 승인 중단/재개 완료, 고객용 Local Test Surface와 해결 확인 완료(`FR-112`·`FR-120`), 워크플로 연결·자동 답변·형성 평가·실제 LLM 비교 대기 |

### 채널톡 공개 동작 정합성 보강

상담 상태·사용자별 안 읽음·메시지 수정·승인 목록은 `docs/CHANNELTALK_PARITY.md`의 첫 복제 범위에 맞춰 구현했다. 현재 LangGraph는 검증된 취소·배송 절차만 표현하며 RDB·권한·ToolRunner가 최종 통제를 맡는다. 5절 `포함`에 새로 들어간 고객용 Local Test Surface, 조건부 자동 답변, 행동 기준 Queue는 아직 미구현이며 `docs/REQUIREMENTS.md` 11절 순서로 진행한다. 다음은 상담사·관리자 과업의 사람 검증과 실제 LLM 비교다. 고객 프로필 CRUD와 복잡한 SLA·Queue 자동화는 2주 범위 밖의 후속 백로그다.

현재 Tool 계층은 실제 Cafe24 연동이 아니라 장애를 재현할 수 있는 로컬 Provider다.
외부 연동 시에도 `readOrder`, `cancelOrder`, `getCancellationResult` 계약과 Tool 실행 원장은 유지한다.
