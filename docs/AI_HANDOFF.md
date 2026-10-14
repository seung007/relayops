# RelayOps AI 인수인계

마지막 갱신: 2026-10-14 (MVP 2~3 단계 0·1·2 구현 완료와 검토 반영 5건. 작업 브랜치 `claude/exciting-mendel-08utyf`, main 미반영)
현재 단계: **MVP 1 핵심 흐름 구현, 잔여 구현·검증 있음(답변 내용 검사 FR-106 부분 구현, 법정 판정의 Case 연결 미구현, ADR-052 기준 Gemini 재비교 전) + MVP 2~3 구현 단계 0(화면 분리, ADR-055)·1(기반과 고객 식별 연결, V15)·2(원천 확장·분류 축·고객 누적 요약, V16) 완료(작업 브랜치, 검토 반영 5건 포함, main 미반영). 다음은 Gemini 확인용 측정이며 단계 3(반복 문제)은 측정 뒤 사용자 지시로 시작한다.**

## 구현 진행 기록 (작업 브랜치 `claude/exciting-mendel-08utyf`, 검토 전 main에 합치지 않음)

사용자 지시(2026-10-14): 단계 0(ADR-055) → 단계 1(V15) → 단계 2(V16)까지 진행하고 멈춘다. 단계 3은 Gemini 측정 뒤 사용자 지시로 시작한다. 기준 커밋 `57b9c41`(origin/main). 이전 브랜치 커밋 `3ffa1a7`·`d9b282f`·`968f279`·`af66701`은 합치지 않았다.

| 단계 | 상태 | 실행한 시험 | 미실행 시험과 사유 | 건너뛴 기능 |
|---|---|---|---|---|
| 0 고객 화면 앱 분리 | 완료 | Java 전체 139건, 세 스택 API E2E 14개 + E2E-07·08, 고객 화면·콘솔 역할·고객 의견 브라우저 E2E, Python 38건, web·customer 타입 검사·빌드 (CHANGELOG) | 배포 이미지 실제 빌드(이 환경의 Docker 빌드는 프록시 인증서 문제로 과거 실패, CI Deploy에서 확인 필요) | 없음 |
| 1 기반과 고객 연결 (V15) | 완료(API·DB·콘솔 화면) | Java 전체 153건(CdpIntegrationTest 10·IdentityHasherTest 4 포함), 세 스택 API E2E 15개(CDP-01 포함)+E2E-07·08, 브라우저 E2E 3종, 데이터 있는 DB에 V15 적용·기존 행 채우기 확인 | 없음 | 합성 세계 생성기 `world:reset`(설계 v6 D6·D54): 단계 1 인수 조건에 없어 미루었음 |
| 2 원천 확장·분류 축·고객 누적 요약 (V16) | 완료(API·DB·콘솔 화면) | Java 전체 161건(Stage2IntegrationTest 5·VocAxesTest 3 포함), Python 40건, 세 스택 API E2E 16개(CDP-01·02 포함)+E2E-07·08, 브라우저 E2E 4종(새 고객 확인 화면 포함), 데이터 있는 DB에 V16 적용·축 채움 확인 | 실제 Gemini(지시로 호출하지 않음) | Gemini 고객 누적 요약: Gemini를 쓰지 않는 범위라 Local Baseline만. 분류 요청 버전 v2 전환: 기존 정답셋·시험이 v1 기준이라 값은 같게 두고 버전 문자열만 남김 |

## 0. 현재 상태

설계 확정·구현·테스트 통과·실측을 나눠 적는다. 테스트 수는 아래 날짜에 기록된 실행 결과이며 이 문서를 고칠 때 다시 실행한 값이 아니다. 구현 지원 현황의 원본은 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md), 측정 결과의 원본은 [METRICS](METRICS.md)와 각 평가 문서다.

| 구분 | 설계 | 구현 | 테스트 통과 기록 | 실측 |
|---|---|---|---|---|
| MVP 1 | 확정. 상담 분석 평가 기준 ADR-052 채택(2026-10-12) | 대부분 구현. 답변 내용 검사(FR-106) 부분 구현. 법정 기한은 판정 엔진과 취소 흐름의 거절 사유·환급 기한(ADR-049)까지이며 반품·청약철회 판정의 Case 연결은 미구현 | 2026-09-29 로컬 Docker PostgreSQL·Local Baseline: Java 120건, Python 21건, 세 스택 E2E 13개, 고객 화면·콘솔 역할별 UI E2E (CHANGELOG "법정 기한을 기존 취소 흐름에 적용") | 실제 Gemini 상담 분석 24건 1회, 프롬프트 v3 ([SUPPORT_ANALYSIS_EVALUATION](SUPPORT_ANALYSIS_EVALUATION.md) 6절). ADR-052 기준 재평가는 아직 |
| MVP 2-1 | 확정(ADR-051) | 구현(V14, Java `voc`, Python `app/voc`, 콘솔 "고객 의견") | 2026-10-06 새로 받은 저장소: Java 136건(VOC 16건 포함, PostgreSQL 17 컨테이너), Python 34건, Node 참조 41건, web 타입 검사·빌드, 고객 의견 화면 E2E (CHANGELOG "MVP 2 첫 조각 구현"). 같은 날 세 스택 E2E 스크립트는 미실행 | Local Baseline만(METRICS 3-5). Gemini 측정 미실행 |
| 화면 분리(ADR-055) | 확정(2026-10-14) | 구현(작업 브랜치): 고객 화면 앱 `apps/customer`, Java `SurfaceGuardFilter` | 위 구현 진행 기록 단계 0 | — |
| MVP 2~3 단계 1·2 (2-3·2-4 일부, FR-201·204·205·213~215·220) | 확정(ADR-053·054) | 구현(작업 브랜치): V15·V16, `cdp`·`summary` 패키지, 콘솔 "고객 확인" 화면, 2026-10-14 검토 반영 5건 | 2026-10-14 Docker PostgreSQL 17·Local Baseline: Java 168건, Python 40건, 세 스택 API E2E 16개+E2E-07·08, 브라우저 E2E 4종 (CHANGELOG "검토 반영") | Local Baseline만. Gemini 측정 미실행 |
| MVP 2~3 단계 3~6, MVP 3 | 확정(ADR-053, 2026-10-12) | 없음. FR-217 예측 CLV는 보류 | — | — |
| CI/CD | ADR-050 | CI·Deploy 워크플로 | 2026-10-06 CI #4 네 작업 통과, Deploy #4 이미지 업로드까지 성공 | EC2 실배포는 사용자 결정으로 보류 |

## 1. 남은 작업

- **MVP 1 상담 분석:** ADR-052 구현(프롬프트 v4, 평가셋 v2, 확인용 새 사례 12건. 결과 파일 이름의 프롬프트 버전 분리는 2026-10-13 구현) → Gemini 재비교 → FR-106(답변 내용 검사). 운영 모델·시간 제한은 아직 결정하지 않았다(SUPPORT_ANALYSIS_EVALUATION 6.8)
- **MVP 1 법정 기한:** 판정 엔진의 Case·분석 흐름 연결, 반품·청약철회 판정의 Case 연결과 보류 4건, LEGAL-DEADLINES 12절 미결 항목
- **MVP 2 측정:** 고객 의견 분석 Gemini 정답셋 측정. 반복 문제(단계 3) 구현 전까지 끝낸다. **측정 없이 반복 문제 구현을 시작하지 않는다**
- **MVP 2~3 구현:** 단계 0~2는 작업 브랜치에서 완료(검토 반영 포함, main 미반영). 남은 것은 단계 3~6(ADR-053, 구현 격차 2-4·2-5절)과 단계 1·2의 작은 일(합성 세계 생성기 `world:reset`, Gemini 고객 누적 요약, 분류 요청 버전 v2 전환). 전체 설계와 결정 D1~D59 근거는 `docs/design/RelayOps_MVP1-3_통합설계_v6.md`(동결 기록, 기준은 원본 문서)
- **MVP 2~3 설계 마무리(2026-10-14):** 출력물 설계(`docs/design/RelayOps_MVP2-3_출력물설계.md`)·응답 공통 규칙(ADR-054, `CONTRACTS.md` 10.8)까지 확정해 남은 설계 결정은 없다. 남은 문서 작업은 번호에 짧은 이름을 붙이는 정리(검토용 목록 확인과 설계 v6 결정 표에 두 칸 추가 승인 대기)
- **운영:** EC2 생성과 저장소 비밀값 3개(`EC2_HOST`·`EC2_SSH_KEY`·`DEMO_PASSWORD`, DEPLOYMENT 2~4절)

## 2. 다음 한 단계

작업 브랜치 `claude/exciting-mendel-08utyf`의 단계 0~2(위 구현 진행 기록)를 사용자가 검토한다. 검토 전에는 main에 합치지 않는다. 그다음은 Gemini 확인용 측정(M-41~M-46)이다. 남은 작은 일: 합성 세계 생성기(`world:reset`, 설계 v6 D6·D54), Gemini 고객 누적 요약, 분류 요청 버전 v2 전환. 단계 3(반복 문제)은 측정 뒤 사용자 지시로 시작한다(ADR-053). MVP 1의 ADR-052 구현도 사용자 지시 뒤 병행한다. 구현 기간에는 새 설계를 하지 않는다(WORK_METHOD 6단계).

## 3. 읽는 순서와 실행 환경

루트 `AGENTS.md` → 이 문서 → [문서 지도](README.md)의 해당 주제 원본과 관련 절만 읽는다. 문제 정의는 `PRODUCT_PLAN.md` 1절로 고정이다. 고치거나 새 문제 문장을 더하지 않고, 필요하면 결정 기록 형식으로 사용자에게 제안한다(`AGENTS.md` 한 줄 정의 절). 전체 문서·과거 조사·코드를 매번 기본 입력으로 넣지 않는다.

Claude Code 진입 규칙은 루트 `CLAUDE.md`에 있다. 실행 환경은 세션마다 명령으로 직접 확인하고, 과거 세션의 셸·Docker 장애를 현재 제약으로 재사용하지 않는다. 이 프로젝트 폴더는 Git 저장소다(원격 `github.com/seung007/relayops`, 비공개). 명령이 실패하면 실패한 명령과 오류를 근거로 적는다.

검증 순서는 TEST-PLAN 4.2, 고객 역할 과업은 FORMATIVE_USABILITY_TEST 과업 7, 결과 해석은 METRICS 2-6을 따른다. 고객 미해결·무응답·AI 단독 처리 후 확인·사람 처리 후 해결·만족도를 구분하며 새 설문 UI를 추가하지 않는다.

## 4. 확정한 구현 기준

- 조직 역할은 고객·상담사·팀장·대표·AI로 설명하고, 운영 관리자 권한은 팀장이 사용하는 시스템 권한으로 구분한다.
- 미배정은 팀장, 배정 후에는 상담사가 고객 응답과 Case 진행을 책임진다. 표준 전체 취소는 담당 상담사가 실행 확인하고, 정책이 허용한 예외·권한 초과만 팀장이 승인한다. 결정 대기 중에도 담당 상담사가 고객 안내를 책임진다.
- 운영시간·응답 목표·고객 정보 대기·실패 종결·선택적 만족도는 `REQUIREMENTS.md` 3.6과 `DOMAIN.md` 10-2에 고정했다.
- MVP 2·3의 Service CDP·VOC·고객 가치는 보존하지만 MVP 1 구현 완료를 대신하지 않는다.

상세 변경·검증 기록은 [CHANGELOG](CHANGELOG.md), 실제 구현 지원 여부는 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md)를 따른다. 기록을 구현 지시로 해석하지 않는다.

## 5. 승인 경계

ADR-036에서 검토 대기로 남겼던 API 필수 필드·근거 참조·종료값 호환성 제안 3건과 CONTRACTS 4.2.1·4.2.2(내용 오류 전달·발송 직전 맥락 확인)는 2026-09-23 ADR-044로 확정·반영됐다. 역할별 거래 결정은 `requiredAuthority = AGENT | MANAGER` 목표 계약과 ADR-038을 따른다. 고객 도움 평가와 기존 KPI 해석 정정은 ADR-041을 따른다. 문서 승인은 제품 코드 변경 승인이 아니다.

수집 원문·과거 기록을 검사 통과를 위해 고치지 않는다. 구현할 때는 관련 테스트와 구현 격차를 같은 작업에서 갱신한다.

## 6. 기억할 결정 (상세는 DECISIONS)

- ADR-039: AI 검사·LangGraph 설명 통일. 근거 검사와 실제 Gemini 품질 검증을 완료로 취급하지 않는다
- ADR-040·DOMAIN 10-1: VIP는 사람 상담의 다음 배정에만 우선 고려하며 긴급·응답 기한·진행 중 상담·거래 결정 순서를 보호한다
- ADR-042: 위험도 제안·Java 판정, 요약 용도, RAG 검색 실패의 한계와 단계별 AI 역할. 단순 배송 고정 문안 비교는 평가 계획이며 새 제품 경로가 아니다
- 전달용 DESIGN_REPORT와 PDF는 MVP 1만 설명한다. 후속 확장을 전달 문서에서 뺀 것이며 DOMAIN·REQUIREMENTS의 장기 범위를 줄인 것이 아니다

## 7. 현재 코드 구성

현재 코드에는 다음이 들어 있다.

- Java: 상담 목록·사용자별 읽음·담당 배정·Queue·메시지 수정/소프트 삭제·만족도·운영시간 응답 목표. 취소 결정은 상담사 실행 확인·팀장 예외 승인으로 분리(ADR-038). 콘솔 상세의 상담 보조(`agentAssist`)와 공개 필드 전용 고객 응답(ADR-048)
- CS 유형 경로 표: Python `csType` 제안 → Java `config/cs-route-map.yaml` 판정(R4 → R3 → 표 → R1), `HUMAN_JUDGMENT_REQUIRED`, URGENT 우선순위. Java 경로 시험 통과
- Python: FastAPI, SQLite FTS 기반 RAG, Local Baseline·Gemini Provider, LangGraph 최대 1회 재검색. 근거 노드는 결과 존재 여부만 분기하며 질문 관련성·답변 내용 검사는 남음
- 통합: Java가 승인·시행 중 정책과 상담·주문 맥락을 Python에 전달하고 결과를 AX 게이트로 판정
- Next.js: 상담 목록·대화·업무 3분할 콘솔(업무 패널에 AI 상담 보조 영역·초안 넣기), 문의 접수·추가 회신·해결 확인·만족도 고객 화면, 모바일 작업 탭
- MVP 2-1 고객 의견: Java `voc`(수집·분석·원문 구간 판정·교정·사람 추가, V14 Trigger로 원문·기록 보호), Python `app/voc`(Local Baseline·Gemini, quote → 구간 계산), 콘솔 "고객 의견" 화면(원문 강조·교정·드래그 추가)

상세 변경·검증 연혁은 [CHANGELOG](CHANGELOG.md), 실제 구현 지원 여부는 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md)를 따른다. 기록을 구현 지시로 해석하지 않는다.

## 8. 작업 종료 체크리스트

- 변경한 기능에 단위·통합 테스트가 있는가?
- 역할·책임·상태·Queue가 요구사항과 같은 의미인가?
- `npm run docs:all`과 해당 스택 테스트의 실제 결과를 CHANGELOG에 기록했는가?
- `IMPLEMENTATION_GAP_AUDIT.md`가 실제 지원 상태와 일치하는가?
