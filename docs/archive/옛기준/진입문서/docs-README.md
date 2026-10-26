# RelayOps 문서 지도

새 작업자는 프로젝트 루트의 `AGENTS.md`부터 읽는다. 이 문서는 전체 목록이다.

## 현재 읽을 문서

> **옛 전제 · 대체 예정 (2026-10-22)** — 지금은 설계 단계. 먼저 `../CLAUDE.md` 2절과 `../research/relayops-expansion/자료실/01_결정사항.md` 5절을 봄. 아래 'MVP 2~3 구현 단계' 안내는 옛 순서.

**MVP 2~3 구현 단계 0~2는 2026-10-14 작업 브랜치 `claude/exciting-mendel-08utyf`에 구현했고 사용자 검토 대기다(main 미반영). 다음은 Gemini 확인용 측정이며, MVP 1의 남은 일(ADR-052 기준 재비교, FR-106)과 병행한다.** MVP 2~3 설계는 2026-10-12 확정했다(ADR-053). 단계 3부터의 구현은 측정 뒤 사용자 지시로 시작하며, 확정 설계를 지금 구현된 범위로 읽지 않는다(실제 상태는 `IMPLEMENTATION_GAP_AUDIT.md`).

1. 처음 이해할 때: [서비스 설계서](DESIGN_REPORT.md).
2. 범위·남은 결정을 확인할 때: [요구사항](REQUIREMENTS.md) 3.5·3.6·4절.
3. 작업을 이어받을 때: [인수인계](AI_HANDOFF.md)와 해당 주제의 원본 문서만 읽는다.

인수인계에는 현재 범위·보류·다음 작업만 둔다. 정책표와 변경 이력을 복제하지 않는다. 문서 정리 작업은 중복 설명을 참조로 바꾸는 작업이며, 개별 기능·API의 새 설계로 넘어가는 지시가 아니다.

`PROJECT_PROPOSAL.md`는 소개용 진입점이고, `archive/DESIGN_REVIEW_REQUEST.md`는 보관한 이전 검토 기록이다. 두 문서에서 운영 정책을 새로 정하지 않는다. 조사안과 raw·archive는 관련 근거가 필요할 때만 읽고 현재 규칙으로 자동 적용하지 않는다.

## 계층

아래 계층은 읽기 목적의 구분이다. 번호만으로 충돌의 정답을 고르지 않는다. **주제별 원본, 사용자 합의, 변경의 승인 상태**를 확인하고 다른 표현을 맞춘다. 새 문장이나 최근 수정 파일이 자동으로 우선하지 않는다.

| 계층 | 문서 | 책임 |
|---:|---|---|
| 0 진입 | `../AGENTS.md` | 작업 시작 순서와 금지 사항 |
| | `AI_HANDOFF.md` | **현재 위치와 다음 한 단계** |
| 1 용어 | `UBIQUITOUS-LANGUAGE.md` | **용어 사전. 여기 없는 말을 쓰지 않는다** |
| 2 왜 | `DOMAIN.md` | 무엇을 왜 만드는가. 도메인 정의·경계·방향성·ERD |
| 3 무엇 | `REQUIREMENTS.md` | **구현·인수 판정의 단일 기준** |
| 4 어떻게 | `CONTRACTS.md` | 세 스택 사이의 계약 |
| | `AX-ROUTE.md` | 처리 경로 결정표와 게이트 |
| | `LEGAL-DEADLINES.md` | 법정 기한 규칙 `L-01`~`L-27` |
| | `METRICS.md` | 지표 `M-01`~`M-61` 정의와 측정 결과 |
| | `TEST-PLAN.md` | 검증 방법과 PoC |
| | `POC-A-CASES.md` | PoC-A 입력·초기 상태·기대 경로 정답표 |
| 5 격차 | `IMPLEMENTATION_GAP_AUDIT.md` | 설계와 코드의 차이, 구현 순서 |
| 6 기록 | `DECISIONS.md` | 아키텍처 결정(ADR) |
| | `CHANGELOG.md` | 변경 이력과 검증 결과 |

스택별 지침은 `../apps/backend/AGENTS.md`, `../apps/ai/AGENTS.md`, `../apps/web/AGENTS.md`에 있다.

## 보조 문서

| 문서 | 내용 |
|---|---|
| `PROJECT_PROPOSAL.md` | 제출·소개용 짧은 진입점. 상세 설명은 DESIGN_REPORT 참조 |
| `PRODUCT_PLAN.md` | 제품 기획서. 문제 정의 원본(1절), 사업 모델, 일정 |
| `WORK_METHOD.md` | 기획·조사·설계 작업 순서와 결정 규칙 |
| `design/RelayOps_MVP1-3_통합설계_v6.md` | MVP 1~3 통합 설계 확정본(2026-10-12, ADR-053의 근거). **동결 기록이며 기준이 아니다.** 규칙은 위 원본 문서를 따른다 |
| `DESIGN_REPORT.md` | 처음 보는 사람이 5분 안에 서비스·도메인·운영정책·AX·데이터·MVP·검증 구조를 이해하도록 정리한 설계서 |
| `DESIGN_REVIEW_REQUEST.md` | 과거 피드백 질문지. 현재 설계나 작업 기준이 아님 |
| `CHANNELTALK_PARITY.md` | 채널톡 공개 동작 대응표와 표현 경계 |
| `CS_AI_POLICY.md` | CS 유형 27개별 AI 적용 기준. 판정 순서·조건 원본은 `AX-ROUTE.md` |
| `SUPPORT_ANALYSIS_EVALUATION.md` | AI 분석 평가 방법과 실측 |
| `RETRIEVAL_EVALUATION.md` | 정책 검색 평가 방법과 실측 |
| `FORMATIVE_USABILITY_TEST.md` | 형성 사용성 평가 스크립트와 결과 양식 |
| `BENCHMARK-EVIDENCE.md` | 외부 기업 사례의 근거 수준·적용 가능 범위·RelayOps 반영 경계 |
| `DEPLOYMENT.md` | 비공개 데모 서버 준비·배포·되돌림·장애 시험 절차. 구성 선택 이유는 ADR-050 |
| `AI_WORKFLOW.md` | 컨텍스트 패킷, 스킬 라우팅, 토큰 가드 |
| `AUTOMATION.md` | lifecycle Hook과 자동 실행 지점 |
| `AUTO_LOG.md` | Hook이 남기는 파일 단위 흔적 |
| `archive/` | 통합·해체되거나 옛 전제(문의 처리 중심)로 보관한 문서. **기준이 아니다.** AI는 "옛 기록"·"왜 바꿨나"를 물을 때만 읽는다 |
| `research/` | 2026-08~09 council 심의 기록과 초기 조사 메모. **기준이 아니다.** 외부 수집 원문은 `../research/relayops-expansion/raw/` |
| `archive/relayops-expansion/CRM_POLICY_REVIEW.md` | 보관(2026-10-22). 옛 전제의 상담 운영 논의. 기준 아님 |
| `../research/AX_JOB_SKILLS_2026-09-12.md` | 채용 상태를 확인한 AX 공고와 포트폴리오 역량 대조. 제품 요구사항을 대신하지 않음 |

## 내용별 기준 문서

| 내용 | 기준 문서 |
|---|---|
| 제품 정의 한 문장 | `DOMAIN.md` 1절 **한 곳만.** 나머지는 인용이다 |
| 문제 정의(본질·문제·확장) | `PRODUCT_PLAN.md` 1절 **한 곳만, 고정.** 변경 절차는 `WORK_METHOD.md` 2단계 |
| 용어 | `UBIQUITOUS-LANGUAGE.md` |
| 현재·후속 MVP와 미확정 운영 결정 | `REQUIREMENTS.md` 3.6·4절 |
| Case 상태·해결·종료 조건 | `REQUIREMENTS.md` 3.2·7절. DOMAIN은 의미 설명, CONTRACTS는 코드 표현 |
| 자동화 경로·사람 요청·게이트 | `AX-ROUTE.md` |
| 반복 상한·VIP 등 초기 설정값 | `DOMAIN.md` 10절 |
| 인수 조건 | `REQUIREMENTS.md` |
| 법정 기한 규칙 | `LEGAL-DEADLINES.md` |
| KPI 정의·측정 결과 | `METRICS.md` |
| 스택 간 API·데이터 | `CONTRACTS.md` |
| AI 검사·재검색·재생성 경계 | `REQUIREMENTS.md` 4절. 실행 방식은 CONTRACTS 4.2, 검증 방법은 TEST-PLAN 3절 |
| 구현 지원 현황 | `IMPLEMENTATION_GAP_AUDIT.md` **한 곳만** |
| 다음 한 단계 | `AI_HANDOFF.md` |
| 변경 이력 | `CHANGELOG.md` |

상태·행동 코드가 API와 테스트에 다시 등장하는 것은 필요한 반복이다. 다른 문서에서 같은 규칙의 기본값이나 판단 조건을 독립적으로 다시 정의하지 않는다. 요구사항은 규칙 ID와 인수 조건을 연결하고, 작업 지침은 원본의 관련 절을 참조한다.

반복 표를 제거할 때는 원본에 모든 규칙과 예외가 있는지 먼저 대조한다. 빠진 설명만 원본으로 옮기고 링크를 남긴다. 기능·인수 조건, 외부 근거, 과거 결정 기록을 글자 수를 줄이기 위해 삭제하지 않는다.

**계약 결정 상태:** ADR-036에서 검토 대기로 남겼던 API 필수 필드·근거 참조·종료값 호환성 제안 3건은 2026-09-23 ADR-044로 확정·반영됐다(`CONTRACTS.md` 상단). ADR-052(상담 분석 위험도·다음 행동 기준)와 ADR-053(MVP 2~3 설계)은 2026-10-12 채택됐다. 채택은 구현 완료가 아니며 구현 상태는 `IMPLEMENTATION_GAP_AUDIT.md`를 따른다. `DESIGN_REPORT.md`와 `PROJECT_PROPOSAL.md`의 추가 축약·통합은 설명 누락 검토 후 결정하며 이번 정리에서 수행하지 않는다.

AI 검사 목적·상한·LangGraph 적용 범위는 ADR-039로 통일했다. 내용 검사 실패 전달과 발송 시 맥락 변경 동시성의 계약은 CONTRACTS 4.2.1·4.2.2에 확정됐다(ADR-044). 재생성 실험이나 후속 MVP의 그래프 확장 후보를 현재 구현 지시로 읽지 않는다.

**설계 문서는 목표 상태만 쓴다.** "아직 구현되지 않았다" 같은 지원 현황은 `IMPLEMENTATION_GAP_AUDIT.md`에서만 관리한다. 그래야 목표와 현재 상태가 함께 낡지 않는다.

**충돌 해결 절차:** 해당 주제 원본 확인 → 기존 사용자 합의와 대조 → 수정안·영향 보고 → 승인된 범위만 수정 → ADR·변경 기록 → 인수 조건·계약·요약의 관련 문구만 동기화. 문서 수정은 코드 수정 허가가 아니며, `설계 확정`·`구현 완료`·`테스트 통과`는 별도로 판정한다.

## 검사

```powershell
npm run docs:check   # 필수 문서 존재와 최신성
npm run docs:lint    # 용어·정의·낡은 ID·금지 표현
npm run docs:all     # 둘 다
```

`docs:lint`의 정당한 예외는 해당 줄 끝에 `<!-- lint-ok: 사유 -->`를 붙인다. 사유 없이 억제하지 않는다. 외부 수집 원문(`research/` 아래 `raw/`)은 고치지 않으므로 용어 규칙만 경고로 낮춰 보여 준다. 기획 결정 원본(`research/relayops-expansion/자료실/01_결정사항.md`)과 과거 조사·블로그 기록은 그대로 검사하고 줄 단위 `lint-ok`로만 예외를 둔다.

SaaS 개발 서버 진입 시 `predev` lifecycle이 `docs:check`를 자동 실행한다.
