# RelayOps AI 인수인계

마지막 갱신: 2026-10-06 (MVP 2 첫 조각 2-1 구현·Local Baseline 측정, CI/CD 통과, EC2 실배포 보류)
현재 단계: **MVP 1 목표 스택의 첫 통합 구현 뒤 역할별 거래 결정 설계를 확정했다. 코드 반영과 PostgreSQL 기반 공식 E2E 검증이 남아 있다.**

Claude Code 진입 규칙은 루트 `CLAUDE.md`에 정리했다. 과거 세션의 Windows 셸 장애를 현재 제약으로 재사용하지 말고 Node·Java·Gradle·Docker를 직접 확인한다. 이번 확인에서는 Claude Code 2.1.259, Node 24.15.0, npm 11.12.1, Java 17, Gradle 8.14.5와 Docker Compose 설정 해석이 가능했다. Docker 사용자 설정 파일 접근 경고는 별도로 남아 있다. 이 프로젝트 폴더는 Git 저장소가 아니므로 `git status` 실패를 연결 문제로 표현하지 않는다.

AI 검사·LangGraph 설명은 ADR-039로 통일했다. 근거 검사와 실제 Gemini 품질 검증은 완료된 것으로 취급하지 않는다. 문서 정리 승인과 신규 기술 계약·제품 구현을 구분한다.

VIP 적용 범위는 ADR-040·DOMAIN 10-1로 명확히 했다. 사람 상담의 다음 배정에만 우선 고려하며 긴급·응답 기한·진행 중 상담·거래 결정 순서를 보호한다. 설계와 전달용 PDF만 갱신했으며 제품 구현 확인은 TEST-PLAN의 VIP 시나리오로 진행한다.

AI 활용 재검토는 ADR-042에 기록했다. 위험도 제안·Java 판정, 요약 용도, RAG 검색 실패의 한계와 단계별 AI 역할을 설명에 반영했다. 단순 배송 고정 문안 비교는 평가 계획이며 새로운 제품 경로가 아니다. MVP 1·2·3 범위, 실제 구현 상태와 아래 다음 작업은 유지한다.

전달용 DESIGN_REPORT와 PDF는 MVP 1만 설명한다. 첫 페이지는 긴 비교 표 대신 반복 설명 방지·AI 응답 경계·역할별 거래 결정·고객 도움을 네 가지 짧은 설명으로 정리했다. 후속 확장 설명을 전달 문서에서 제외한 것이며 DOMAIN·REQUIREMENTS의 장기 범위를 축소한 것은 아니다.

## 1. 현재 범위와 읽는 순서

MVP 1의 고객 중심 AX 상담 운영에 집중한다. 후속 확장 범위는 삭제하지 않고 기존 요구사항에 보존한다.

루트 `AGENTS.md` → 이 문서 → [문서 지도](README.md)의 해당 주제 원본과 관련 절만 읽는다. 전체 문서·과거 조사·코드를 매번 기본 입력으로 넣지 않는다.

## 2. 확정한 구현 기준

- 조직 역할은 고객·상담사·팀장·대표·AI로 설명하고, 운영 관리자 권한은 팀장이 사용하는 시스템 권한으로 구분한다.
- 미배정은 팀장, 배정 후에는 상담사가 고객 응답과 Case 진행을 책임진다. 표준 전체 취소는 담당 상담사가 실행 확인하고, 정책이 허용한 예외·권한 초과만 팀장이 승인한다. 결정 대기 중에도 담당 상담사가 고객 안내를 책임진다.
- 운영시간·응답 목표·고객 정보 대기·실패 종결·선택적 만족도는 `REQUIREMENTS.md` 3.6과 `DOMAIN.md` 10-2에 고정했다.
- MVP 2·3의 Service CDP·VOC·고객 가치는 보존하지만 MVP 1 구현 완료를 대신하지 않는다.

상세 변경·검증 기록은 [CHANGELOG](CHANGELOG.md), 실제 구현 지원 여부는 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md)를 따른다. 기록을 구현 지시로 해석하지 않는다.

## 3. 승인 경계

앞서 추가한 API 필수 필드·근거 참조·종료값 호환성 제안은 [CONTRACTS](CONTRACTS.md) 상단과 ADR-036의 검토 대기 표시를 따른다. 역할별 거래 결정은 별개로 승인됐으며 `requiredAuthority = AGENT | MANAGER` 목표 계약과 ADR-038을 따른다.

남은 실패 전달·발송 시 최신 맥락 검증은 CONTRACTS 4.2.1·4.2.2에 구체안으로 작성했다. 내용 오류 422 응답, 기존 오류 코드의 의미 확장, Java 스냅샷·동시성 방식은 호출자·DB 호환성과 사용자 확인을 거쳐 확정한다. 이번 승인은 문서 보완이며 제품 코드 변경 승인이 아니다. 고객 도움 평가와 기존 KPI 해석 정정은 ADR-041을 따른다.

수집 원문·과거 기록을 검사 통과를 위해 고치지 않는다. 기능은 `REQUIREMENTS.md`의 MVP 1 P0 순서로 구현하고 관련 테스트와 구현 격차를 같은 작업에서 갱신한다.

## 4. 다음 한 단계

CS 유형 경로 표(ADR-043)는 2026-09-23 반영했고 Java 경로 시험 22건이 PostgreSQL에서 통과했다. 같은 날 종료 Case 담당 정보 갱신 결함을 고쳤고, `.\gradlew.bat test` 전체 52건 통과를 확인했다(2026-09-23).

CONTRACTS 4.2.1·4.2.2와 요약·메시지 ID·`ESCALATED` 검토 대기 3건은 2026-09-23 확정·반영했다(ADR-044). 취소 결정 역할 분리(ADR-038)는 2026-09-25 Java·DB에 반영했다. Java 전체 64건이 2026-09-27 PostgreSQL 컨테이너에서 통과했다. 콘솔 작업자 전환과 권한 표시도 반영했다. 같은 유형 안의 안내 분기(ADR-045)도 2026-09-27 반영했다(Java 67건·Python 12건 통과). 정책 문구 6개 시드(V9)와 유예 종결(FR-121, V10)도 반영했다. 세 스택 E2E(FR-124)는 `AC-E2E-01`~`13`이 Local Baseline으로 통과했다(Java 76건·Python 12건). 설계서 리뷰 피드백에 따라 AI의 두 역할(직접 안내·상담 보조)을 원본 문서와 MVP 1 설계서 v4에 명시했다(ADR-047). 상담사 화면의 AI 상담 보조 영역(FR-104·FR-105)은 2026-09-28 반영했다(ADR-048). 불확실한 지점은 Java 원장 계산, 참고 지식은 Java YAML, 고객 API는 공개 필드 전용 응답, 고객 화면 AI 표시는 `AI 답변`이다. 로컬 Docker PostgreSQL에서 Java 82건·Python 12건·web tsc·세 스택 E2E(수동 07·08 포함)·고객 화면 E2E가 Local Baseline으로 통과했다. 다음 한 단계는 실제 Gemini 평가(상담 요약·초안 품질 포함)다. 결제 없이 무료 등급(하루 20건)으로 진행하며, `app.evaluation.support_analysis`로 고정 평가셋을 날짜별로 나눠 실행한다(배송 5건 입력을 ADR-045·R1-4에 맞게 보정했고 Local Baseline 24건 기록 완료). 하루 12건씩 `--provider gemini`로 이틀에 나눠 실행한 뒤 `--report`로 비교한다. 2026-09-28 첫 시도는 Google 쪽 504·503·DNS 오류로 결과 0건이었다(한도 문제 아님). 2026-10-04에는 `gemini-3.7-flash`가 9회 모두 503·504로 0건이어서 평가 전용으로 `gemini-3.8-flash`(시간 제한 60초)를 써 취소 가능 6건을 기록했다. 의도·행동·승인 6/6, 위험도 0/6(위험도 정의 누락), 2건이 10초 초과다. 나머지 18건은 한도 초기화 뒤 같은 조건으로 이어서 실행하고, 위험도 정의·운영 모델·시간 제한은 사용자 결정이 필요하다(SUPPORT_ANALYSIS_EVALUATION 6절). 같은 날 답변 내용 검사 v2(FR-106 일부), 행동 Queue 분리·문의 유형 필터(FR-002·008·117·119), 콘솔 역할별 브라우저 E2E(FR-010), Tool 실패·승인 만료의 Case 이관(FR-116 `TOOL_FAILURE`·`APPROVAL_EXPIRED`), 응답 기한 초과 표시(FR-103 일부), 운영 지표 API(FR-107)를 반영했다. 2026-09-29 법정 기한 판정 엔진(`legal`, AC-LEGAL 24건 단위 시험)을 추가하고, 기존 취소 흐름에 거절 사유 제한·환급 기한(L-17)·공휴일 달력을 적용했다(ADR-049). 반품·철회 판정의 Case 연결과 보류 4건은 MVP 1 후속(Java 120건·Python 21건·E2E 13개·고객/콘솔 UI E2E 통과). FR-106의 검색 적합성·정책 충돌 판단 기준은 사용자 결정이 필요하다. 원격 저장소는 `github.com/seung007/relayops`(비공개)다. 2026-10-05 CI/CD와 비공개 데모 서버 구성(ADR-050, `docs/DEPLOYMENT.md`)을 추가하고 로컬 Docker에서 배포·실패 시 되돌림·AI 장애 이관을 확인했다. 새 서버의 Docker 설치와 `.env` 생성도 CD가 처음 한 번 수행하므로 사용자 작업은 EC2 생성과 저장소 비밀값 3개(`EC2_HOST`·`EC2_SSH_KEY`·`DEMO_PASSWORD`)다. GitHub Actions는 같은 날 push로 동작을 시작했고 첫 실행에서 `gradlew` 실행 권한 누락(Java 작업 실패)과 문서 검사 스크립트의 빈 경로 결함(Node 작업 실패)을 고쳤다. 2026-10-06 CI #4와 Deploy #4(이미지 빌드·GHCR 업로드)가 통과했다. EC2 실배포는 사용자 결정으로 보류했다(남은 작업: EC2 생성과 비밀값 3개, DEPLOYMENT 2~4절). 데모 서버는 기본 인증 뒤의 비공개 환경으로 공개 배포 Gate(NFR-005)와 구분한다.

**MVP 2:** 2026-10-06 첫 조각(2-1, 종료 Case 고객 메시지 → 의견 조각·원문 구간 → 대상·속성·감정 신호 → 사람 교정)을 설계(ADR-051·CONTRACTS 9절)대로 세 스택에 구현했다. V14, Java `voc` 패키지와 API 8개, Python `/ai/voc/observations`(Local Baseline `voc-rules-v1`·Gemini), 콘솔 "고객 의견" 화면, 데모 스크립트 `npm run demo:voc`, 정답셋 30건과 평가 하네스 `app.evaluation.voc_observations`. Java 전체 136건·Python 34건·web 빌드·고객 의견 화면 E2E가 통과했고(독립 검토 지적 8건 반영 뒤 새로 받은 저장소 기준), 안전 기준 `M-41`~`M-43`은 회귀 시험으로 충족했다. Local Baseline 확인용 10건은 누락률 36.8%·과분리율 7.7%·감정 신호 일치 66.7%다(METRICS 3-5, 규칙은 고정). **MVP 2 다음 한 단계는 Gemini 정답셋 측정**(`--provider gemini --limit 10`을 날마다, 그다음 `--whole --only compound` 가설 비교)이고, 결과를 본 뒤 2-2(반복 문제 후보·사람 검토) 설계로 넘어간다. 2-2 설계 전에 품질 기준을 정해야 하므로 측정 없이 2-2를 시작하지 않는다.

그다음 근거 노드의 질문 관련성·답변 내용 검사(FR-106)를 진행한다. LangGraph 제거·자동 재생성·후속 MVP 확장은 이 작업의 선행 조건이 아니다.

검증 순서는 TEST-PLAN 4.2, 고객 역할 과업은 FORMATIVE_USABILITY_TEST 과업 7, 결과 해석은 METRICS 2-6을 따른다. 고객 미해결·무응답·AI 단독 처리 후 확인·사람 처리 후 해결·만족도를 구분하며 새 설문 UI를 추가하지 않는다.

현재 코드에는 다음이 들어 있다.

- Java: 상담 목록·사용자별 읽음·담당 배정·Queue·메시지 수정/소프트 삭제·만족도·운영시간 응답 목표. 취소 결정은 상담사 실행 확인·팀장 예외 승인으로 분리(ADR-038). 콘솔 상세의 상담 보조(`agentAssist`)와 공개 필드 전용 고객 응답(ADR-048)
- CS 유형 경로 표: Python `csType` 제안 → Java `config/cs-route-map.yaml` 판정(R4 → R3 → 표 → R1), `HUMAN_JUDGMENT_REQUIRED`, URGENT 우선순위. Java 경로 시험 통과
- Python: FastAPI, SQLite FTS 기반 RAG, Local Baseline·Gemini Provider, LangGraph 최대 1회 재검색. 근거 노드는 결과 존재 여부만 분기하며 질문 관련성·답변 내용 검사는 남음
- 통합: Java가 승인·시행 중 정책과 상담·주문 맥락을 Python에 전달하고 결과를 AX 게이트로 판정
- Next.js: 상담 목록·대화·업무 3분할 콘솔(업무 패널에 AI 상담 보조 영역·초안 넣기), 문의 접수·추가 회신·해결 확인·만족도 고객 화면, 모바일 작업 탭
- MVP 2-1 고객 의견: Java `voc`(수집·분석·원문 구간 판정·교정·사람 추가, V14 Trigger로 원문·기록 보호), Python `app/voc`(Local Baseline·Gemini, quote → 구간 계산), 콘솔 "고객 의견" 화면(원문 강조·교정·드래그 추가)

검증 완료는 Java 컴파일, Python 테스트 4개, Node 참조 회귀 41개, Next.js TypeScript 검사·프로덕션 빌드와 데스크톱·390px 브라우저 레이아웃이다. 문서 검사는 Python·Next.js·Playwright 생성 캐시를 입력에서 제외한다. Docker API가 응답하지 않아 신규 Flyway V4와 Java PostgreSQL 통합 테스트, 실제 서비스 E2E는 아직 통과로 기록하지 않는다. Gemini 실제 호출은 2026-10-04 평가 하네스로 6건만 기록했다.

## 5. 작업 종료 체크리스트

- 변경한 기능에 단위·통합 테스트가 있는가?
- 역할·책임·상태·Queue가 요구사항과 같은 의미인가?
- `npm run docs:all`과 해당 스택 테스트의 실제 결과를 CHANGELOG에 기록했는가?
- `IMPLEMENTATION_GAP_AUDIT.md`가 실제 지원 상태와 일치하는가?
