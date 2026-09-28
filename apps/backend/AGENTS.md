# RelayOps Backend — Java / Spring Boot

## 이 스택의 한 줄 책임

**원장의 주인.** 상태 전이, 법정 기한 판정, 승인 경계, Tool 실행, 감사 이력이 전부 여기서 일어난다.
AI가 무엇을 제안하든 최종 판정은 이쪽이다.

## 작업 전 읽을 문서

루트 지침과 `docs/AI_HANDOFF.md`를 읽은 뒤, 아래 문서에서 작업에 관련된 절과 승인 상태만 확인한다.

1. `docs/CONTRACTS.md` — 다른 스택과의 계약. **여기를 어기면 안 된다**
2. `docs/REQUIREMENTS.md` — FR·NFR·인수 조건
3. `docs/AX-ROUTE.md` — 처리 경로 결정표와 R1 11조건
4. `docs/LEGAL-DEADLINES.md` — 법정 기한 규칙

## 기술 선택

| 항목 | 선택 | 이유 |
|---|---|---|
| 언어 | Java 17 | 주력 스택 |
| 프레임워크 | Spring Boot 3.x | 표준 |
| 빌드 | Gradle | — |
| DB | PostgreSQL (로컬 Docker) | 기존 SQLite에서 이전. 날짜·타임존 연산이 법정 기한 계산에 필요 |
| 마이그레이션 | Flyway | 스키마 변경 이력이 감사 대상 |
| 테스트 | JUnit 5 + Testcontainers | 실제 DB로 상태 전이 검증 |
| HTTP 클라이언트 | RestClient | Python 호출 |

## 패키지 구조

```
com.relayops
├── conversation      Case 생명주기, 상태 전이, 메시지
├── customer          고객 식별, 인증 경계
├── commerce          주문·결제·출고 Mock, Tool Adapter, 재시도·대사
├── policy            정책 원본·버전·시행일, Python 인덱싱 동기화
├── legal             ★ 법정 기한 판정 — 이 프로젝트의 차별점
├── ax                자동 답변 게이트, 경로 판정, Python 클라이언트
├── approval          승인 요청·결정·만료
├── audit             Audit·Outbox
└── api               console / customer 컨트롤러
```

## 반드시 지킬 불변 조건

1. 외부 변경 작업 하나에 멱등키 하나. 완료된 취소는 재실행하지 않는다.
2. Java가 요구 권한을 판정하고 해당 사람의 거래 결정 없이 상태 변경 Tool을 실행하지 않는다. 표준 전체 취소는 담당 상담사, 허용된 예외·권한 초과는 운영 관리자 권한을 가진 팀장이 결정한다.
3. 외부 시스템 성공 확인 전 고객에게 완료라고 알리지 않는다.
4. `CLOSED` Case는 다시 열지 않는다. 새 문의는 관련 새 Case로 만든다.
5. **법정 기한은 Java가 계산한다.** AI 응답으로 기한을 판정하지 않는다.
6. **자동 답변은 목표 계약의 R1-1~R1-11을 Java가 다시 검사한 뒤에만 나간다.** Python 제안을 그대로 믿지 않는다. 지원 현황은 `IMPLEMENTATION_GAP_AUDIT.md`에서만 확인한다.
7. Python 장애 시 거래 변경과 AI 해결 답변을 중단하고 실패·이관 이력을 남긴다. 자동 분석이 끝나도 미해결 Case의 후속 처리 책임은 유지한다.
8. 승인·거절·실행·실패는 Audit과 Outbox에 남긴다.

## 담당 기능

| 우선순위 | 기능 | 인수 조건 |
|---:|---|---|
| 1 | Case 생명주기·상태 전이 | `FR-004`, `FR-109`, `FR-110` |
| 2 | 자동 답변 게이트 최종 판정 | `R1-1`~`R1-11`, 기본 이관 사유 12종과 추가 사유 6종 |
| 3 | **법정 기한 판정** | `LEGAL-DEADLINES.md`의 규칙표 전부. 영업일 계산 포함 |
| 4 | 승인 경계와 Tool 실행 | `FR-009`~`FR-011`, `NFR-001` |
| 5 | 행동 기준 Queue 6종 | `FR-117` |
| 6 | 감사·Outbox·KPI | `FR-012`, `FR-123` |

## 하지 않는 것

- 문의 분류, 답변 문안 생성, 정책 검색 → Python
- 화면 렌더링 → Next.js
- LangGraph 실행 → Python

## 기존 Node 구현 활용법

기존 구현·테스트의 지위와 이동·삭제 조건은 루트 `AGENTS.md`의 기존 Node 구현 절을 따른다. 참고 시나리오를 현재 승인된 요구사항과 대조하며, 이 지침에서 별도 인수 기준이나 테스트 개수를 고정하지 않는다.

## 검증

- 취소 요청·결정·대사는 `CONTRACTS.md` 7.1을 따른다. `requiredAuthority`와 결정 유효기간은 요청별로 고정한다. 현재 관리자 전용 구현과 목표 역할 분리의 차이는 `IMPLEMENTATION_GAP_AUDIT.md`에서 확인한다.
- Local Commerce Mock은 외부 결과를 독립 트랜잭션으로 기록한다. CRM 거래 반영·감사·Outbox는 하나의 트랜잭션이다.
- 현재 로컬 취소 실행은 조직별 DB 잠금으로 직렬화한다. 실제 원격 Provider 도입 전 네트워크 대기 중 잠금을 유지하지 않는 실행 임대 구조를 별도로 검증한다.
- `relayops.commerce.worker-enabled=false`로 테스트 중 예약 실행을 끄고, `CancellationWorker.poll()`을 명시적으로 호출해 검증한다.

```powershell
./gradlew test
```

실행 전 Java 17, Gradle wrapper와 필요한 Docker 환경을 확인한다. 과거 세션의 설치 상태를 현재 환경의 사실로 사용하지 않는다.
