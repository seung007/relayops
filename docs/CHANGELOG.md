# Changelog

모든 중요한 변경은 이 문서의 `Unreleased`에 먼저 기록한다.

## Unreleased

### 뛰다가 아메리카노 사이트 실제 코드와 맞물려 돌리고 어긋난 세 가지를 고침 (2026-12-28)

- 도구 `tools/ddaiga/e2e/run.mjs`: 사이트를 받아 임시 DB(PostgreSQL + PostgREST)와 함께 띄우고, 이 저장소는 `deploy/pc/start.ps1`로 띄워 문의 쓰기부터 끝내기·다시 보내기·사이트 내렸다 올리기까지 한 명령으로 봄. 따로 이름 붙인 묶음·볼륨만 쓰고 지움. CI에는 넣지 않음.
- 고침 1, 바깥 연결: PC 묶음의 Java는 내부 네트워크에만 있어 사이트에 닿지 못했음(실제로 띄워 `RETRY_TRANSPORT` 4번 연속 확인). 연결 값 두 개가 다 있을 때만 `deploy/compose.ddaiga.yaml`을 더해 Java에만 나가는 네트워크를 붙임. Python은 계속 막힘. 연결이 꺼진 합성 묶음은 그대로.
- 고침 2, HTTP 판: Java 기본 클라이언트가 `http` 주소에 HTTP/2 업그레이드 머리글을 붙이고, 사이트의 Next 서버가 그 연결을 끊음. HTTP/1.1로 고정. 가짜 사이트 서버도 같은 요청을 끊게 해서, 고치기 전 코드에서 15건이 실패하는 것을 확인.
- 고침 3, PC 스크립트: `Invoke-Compose`가 PowerShell 공통 매개변수 때문에 `-d`를 `-Debug`, `-v`를 `-Verbose`로 삼켜 `start.ps1`이 첫 `up`에서 멈춰 서고 `reset.ps1`이 볼륨을 남겼음. 단순 함수로 바꾸고 `deploy/tests/pc-compose-args-test.ps1`을 CI 배포 구성 검사에 더함.
- 스크립트에 `RELAYOPS_PC_PROJECT`·`RELAYOPS_PC_ENV_FILE`, Compose 이미지에 `RELAYOPS_IMAGE_TAG`를 더함. 값을 주지 않으면 평소와 같음. `reset.ps1`·`backup-db.ps1`·`restore-db.ps1`은 평소 묶음에서만 돎.
- 상담사가 답을 고치거나 지우는 주소는 직원 설정에서 403이고, 운영자가 지금처럼 닫아 두기로 정함(2026-12-28). 코드 변경 없음.
- 남은 것: Windows에서의 실행은 아직 안 함.

### 뛰다가 아메리카노 약속 전체를 사이트와 같은 글로 맞추고 종료 상태 결함을 고침 (2026-12-28)

- 약속: 설계서 2부 10장에 사이트가 받은 것과 같은 11줄을 더함(커서, limit, 번호 길이, `editedAt`, 상태 판정, 점수 없는 ai 제안, 408·429 등). 정해지지 않았던 "같은 `editedAt`의 상태" 줄은 약속으로 정해져 지움.
- 결함 고침: 상담을 끝낼 때 번호가 가장 큰 공개 답에 `closed`를 붙여 보냈음. 앞의 답을 나중에 고친 상담은 그 답이 "가장 늦은 답"이라 사이트가 `closed`를 무시하고 이어 쓰기를 닫지 않음. 이제 고친 시각(없으면 쓴 시각)이 가장 늦은 답을 고름.
- 시험: 가짜 사이트 서버를 실제 사이트만큼 엄하게 바꾸고(ai에 `rejected`·`modelVersion` 없음, human에 점수 칸, 지웠는데 `editedAt` 없음 등은 400), 요청·응답 표 `contract-cases.json`을 만들어 가짜와 실제 사이트에 같은 표를 돌림. 점수 없는 제안, 앞의 답을 고친 뒤 끝내기, 공개 답 없이 끝난 상담 시험을 더함.
- 검증: 고치기 전 코드에서 "앞의 답을 고친 뒤 끝내기" 시험이 실패하는 것을 확인, 고친 뒤 `com.relayops.ddaiga` 16건 통과.

### 회복 확인 작업 시험이 돌리는 날짜·시각에 따라 깨지던 것을 고침 (2026-12-28)

- 증상: `RecoveryTaskApiTest`의 48시간 창 시험이 2026-12-26 CI(14:01 KST)와 로컬에서 `expected: 0 but was: 1`로 실패. 2026-12-10 main CI는 통과.
- 원인: 시험이 실제 시계를 쓰고 "대조군이면 확인 작업 0개"를 기대함. 그날 그 합성 고객의 배정 값이 main 1·PR 7(둘 다 10 미만이라 대조군)이고 시각이 보내는 창(10~18시) 안이라 대조군 공통 확인이 작업 1개를 만듦. 2026-12-10은 배정 값 48(발송군)이라 드러나지 않음.
- 판정: 코드가 맞고 시험의 기대가 틀림. 설계서 2부 4장 "필수 작업이 필요한 조건은 양 군에서 동일해요", 회복8 "확인 작업·보상 절차는 발송군과 같음".
- 고침: 이 시험만 업무 시계와 배정 군을 고정해 발송군·대조군 × 창 안·창 밖 네 가지를 봄. 창 밖 대조군은 다음 날 10시에 작업 1개가 생기는 것까지 확인. 제품 코드는 바꾸지 않음.
- 검증: 고치기 전 기대로 네 가지를 돌리면 "대조군 × 창 안"만 실패, 고친 뒤 이 클래스 8건 통과.

### 정의 밖 고객사(뛰다가 아메리카노) 사람 전용 연결 (2026-12-26, ADR-063)

- 운영자 결정으로 러닝화 사이트를 정의 밖 예외 고객사로 붙임. 고정 정의 문장·상담 유형 27종·처리 경로 표·다른 고객사·합성 묶음 동작은 그대로(설계서 2부 10장, 3부 6장 표, 6부 3장).
- V61: 고객사 행과 `human_only_tenants`, 연결 상태·받은 항목(ref 유일)·상담↔문의 번호·보낼 답·보낼 분류·연결 이력(글 내용 없음, 추가만) 표. 이 고객사 상담은 DB 트리거로 늘 `HUMAN_ONLY`.
- Java `com.relayops.ddaiga`: 가져오기(한 묶음 한 트랜잭션, 커서는 끝에서), 돌려보내기(고정 replyRef·labelRef, 지문이 바뀐 것만, 재시도·멈춤), 자기 스레드 타이머(스프링 예약 기능을 켜지 않음). `DDAIGA_SYNC_URL`이 없으면 빈이 없고, 비밀값이 없거나 시드 비밀번호가 저장소 기본값이면 돌지 않음.
- 자동 메시지 0건: AI 대기열 SQL·상담 분석·경로 판정·대기 안내·자동 종결 후보·합성 하루 실행·공개 방문자 주소에서 이 고객사를 뺌. 바깥 AI 차단: `AI_PROVIDER`·`VOC_AI_PROVIDER`가 local이 아니면 이 고객사 글의 고객 의견·요약·초안 분석을 건너뜀(`AI_SKIP` 이력).
- 합성 시작 검사는 사람 전용 고객사를 "다른 회사"로 세지 않음. `CrmSyntheticSchedulerTest`의 하루 실행 기대값을 "사람 전용 고객사 제외"로 고치고 그 고객사 실행 0건 확인을 더함(의도한 동작 변경).
- 실제 문의 보호: `deploy/pc/reset.ps1`·`deploy/synthetic/local-repro.sh reset`이 실제 문의가 있으면 멈추고 저장소 밖 백업 뒤 두 번째 문구를 받음. 백업 `deploy/pc/backup-db.ps1`(restore-db.ps1의 짝). 지우는 작업은 만들지 않음.
- 측정 SQL `tools/ddaiga/metrics.sql`(측정 전, 값 없음). 환경 변수 이름만 예시 파일 세 곳과 Compose·IntelliJ 환경에 더함. 켜는 순서는 배포 문서 17-7.
- 검증(이 작업 환경 Linux, Testcontainers PostgreSQL 17): `DdaigaSyncIntegrationTest` 11건(가짜 사이트 서버)·`DdaigaDisabledByDefaultTest` 통과. 백엔드 전체 639건 중 1건 실패(`RecoveryTaskApiTest`, 손대지 않은 main에서도 같은 실패). `npm run docs:all` 통과(docs:lint 오류 0·경고 49, main과 같음). CI 배포 구성 검사 단계 통과. `local-repro.sh reset` 보호는 임시 DB로 확인. PowerShell 스크립트는 구문 분석만(Windows 미실행), 실제 사이트 연결은 하지 않음.

### 고정 정의를 포트폴리오 기준으로 변경 (2026-12-10, ADR-062)

- 정의를 "AI 기반 이커머스 고객 문의 분류·응대 자동화 백엔드"로, 중심 줄과 본질·문제 문장을 같은 기준으로 바꿈. 원본·인용처·잠금 사본·핵심 규칙을 함께 고침
- 바꾸기 전 문장은 ADR-062에 남김. 설계서의 CRM 내용은 그대로 둠

### 실수 기록 26~30번 추가 (2026-11-02, 포트폴리오 통합판5 계획 중 받은 교정)

- `docs/WORK_METHOD.md` 1장 표에 다섯 행 추가: 원문보다 요약으로 먼저 씀(방문자·비회원 대상 뒤바꿈, 지어낸 제안 조건, 결과 기록 배타 표현, 줄이며 뺀 규칙), 상담을 흐름의 출발점으로 둠·기술 시험을 MVP 완료 기준 자리에 넣음, 정의·MVP 대조보다 가독성·도면을 먼저 손댐, 제출 방식(PDF만)을 확인하지 않고 세 층 구성을 가정함, 승인 질문 반복.
- 장치 보강안(문장마다 원문 위치 칸, MVP 8묶음 대조·출발 칸 검사, 받는 사람이 보는 파일 칸, 계획 확인 뒤 승인 질문 생략)은 각 행에 적고 작업 끝 승인 묶음으로 둠. 규칙·검사기·훅은 바꾸지 않음.
- `npm run rules:build`로 Cowork mod 사본을 다시 만듦(지문 f7df3592). mod 재설치는 사용자가 함.
- 검증: `npm run docs:all` 통과(docs:check 통과, docs:lint 오류 0·경고 50, 경고는 이번에 고친 세 문서가 아닌 기존 문서).

### 마감 측정과 통합 확인 (2026-10-29, 브랜치 `release/integration-1029` = #51~#54 묶음)

- 원래 조건 D2a(10만, 다섯 가지 섞음 세션 20·초당 10·600초 + 같은 시각 상태 실행): 6,000건 오류 0, 전체 p95 220ms·p99 444ms, 상담 목록 p95 255ms, 상태 실행 695초·10만 명 대조 어긋남 0, 자바 RSS 최대 1,229MB. 원본 측정 DB를 통째로 복사한 사본에서(원본 파일 목록 지문 전후 같음), 사본에 오늘 실행이 이미 있어 합성 업무 시계 +5일로 아직 안 한 날짜를 돌림. 무효 회차 2개(overlay 파일 오류, 상태 실행 건너뜀)는 설계서 부록 B-12 표.
- 정상 FAKE 발송 기준선(R2와 같은 조건, 응답 지정 0): 165,290건 모두 접수, 중복 0, 결과 미상 0, 미동의·대조군 발송 0, 바깥 연결 0, 초당 최대 88·중앙 46/33. FAKE 10만 건 충족, 100 TPS 미달(R2와 같은 원인: 발송이 고객별 평가 안에 있음).
- 로컬 필수 검사(같은 SHA efed6e9, GitHub Actions가 실행기를 배정하지 않아 대신): Java 627 통과(전체 실행 623 + `LocalPythonIntegrationTest` 4는 Python 의존성 설치 뒤 다시 돌려 통과 — 전체 실행이 `uv sync`보다 먼저 시작됨), Python 115 통과, Next.js 두 앱 `tsc`·`build` 통과, `docs:all` 오류 0·경고 50, 배포 구성 검사·Kubernetes 구성 검사 통과.

### Kubernetes 확장: API 다중 복제·작업자 분리·배포 게이트·정책·관측 (2026-10-29, 브랜치 `feature/k8s-runtime`, base `deploy/pc-tunnel`)

- K03 얼림 시험에서 찾은 결함 고침(49bb96f): 처리 중인 작업자가 외래 키로 실행 행에 쥔 KEY SHARE 잠금 때문에, 그 작업자가 멈춘 동안 직원이 이어 가기로 넘긴 작업을 다른 작업자가 `FOR UPDATE SKIP LOCKED`로 계속 건너뜀(실행권 5분 동안 아무도 잡지 않음). 잡기를 `FOR NO KEY UPDATE SKIP LOCKED`로 바꿈. `RuntimeRoleHandoffTest`에 재현 시험(수정 전 실패·수정 뒤 통과), 관련 시험 16건 통과.
- K03 4회차에서 찾은 두 번째 결함 고침: 잡기는 고쳐져 다른 작업자가 넘긴 정정을 잡았지만(22:49), 얼린 작업자가 연 트랜잭션의 행 잠금에 같은 날짜에서 15분 막혀 얼린 작업자가 깨어난 순간(23:04:38)에야 진행함. 실행권 울타리는 쓰기를 막지만 멈춘 프로세스의 DB 잠금은 풀지 못함. 작업자 DB 세션에만 `idle_in_transaction_session_timeout = 120s`(AI 읽기 제한 60초보다 길고 실행권 5분보다 짧음)를 둠(`deploy/k8s/app/worker.yaml`, 구성 검사가 확인). `WorkerIdleTransactionTimeoutTest`: 설정이 있으면 이어 받는 쪽이 진행하고 옛 세션은 커밋 못 함, 설정을 빼면 시간 초과로 실패함을 확인.
- K04 ②에서 찾은 배치 결함 고침: 노드 비우기 뒤 다시 시작하면 API 2개·입구 2개가 한 노드에 몰림(노드 분산이 순차 교체 중 옛 판 Pod까지 셈). 그 상태에서 그 노드가 갑자기 멈추면 입구·API가 함께 끊김. api·gateway 분산 규칙에 `matchLabelKeys: [pod-template-hash]`(같은 판끼리만 셈)를 더함. 구성 검사가 확인.
- `cluster-up.sh`가 metrics API(APIService) 준비 여부를 확인해 알림. 검증 중 처음 만든 클러스터에서 API 서버의 집계 확인이 403으로 계속 실패해 HPA가 CPU를 읽지 못했음(K07 1회차 무효). API 서버 재시작으로 해소, 원인은 확인 못 함.
- CI kind 점검이 DB 컨테이너 고정 주소에서 실패하던 것 고침: GitHub 러너의 Docker에서 kind가 만든 네트워크는 IPv4 대역이 자동 할당이라 `--ip`를 거절함. `cluster-up.sh`가 kind 전에 겹치지 않는 고정 대역으로 `kind` 네트워크를 만들고(있으면 그대로), `db.sh`는 실패 원인을 알려 줌. 격리 시험 네트워크로 고정 주소 성공·자동 대역 거절·두 번째 호출 무변경 확인.
- Java 실행 역할(`relayops.runtime.role` = all·api·worker, 기본 all = Compose 그대로). api는 긴 작업의 실행권을 `queued:`로 넘기고, worker가 `SKIP LOCKED`로 하나만 잡아 기존 실행권 울타리로 실행. 예약·스캔·기동 보정·시드는 api에서 만들지 않음.
- `deploy/k8s`: kind 3노드, api 2(HPA 2~3, PDB, 노드 분산)·worker 1·Python 1(색인 PVC)·입구 2(Compose와 같은 허용 규칙, 요청마다 Pod 분산)·기본 차단 NetworkPolicy(kube-router로 강제)·클러스터 밖 전용 DB·관측 묶음(기존 이미지·알림 규칙 재사용, Pod별 대상 발견).
- 배포 스크립트: 마이그레이션 Job 게이트 → 적용 → rollout·입구 확인 → 스키마가 같을 때만 자동 복귀. 보존 중지·재시작, 확인 문구가 있는 제거.
- 검증 중 고친 결함: 입구가 Service 주소 keep-alive로 한 Pod에만 보냄 → headless 분산. Kubernetes에서 Spring의 자동 forward-headers(native)로 Secure 쿠키가 빠짐 → `server.forward-headers-strategy: none`(회귀시험 추가, 수정 전 실패 확인). 배포 스크립트 이미지 확인 판정 흔들림·복귀 표시 오류.
- CI: 필수 7번째 작업 "Kubernetes(kind) 통합 점검"(임시 kind에서 같은 스크립트), 릴리스 문턱 목록 갱신.
- 실측(이 작업 환경 kind, 사용자 PC·실제 Vercel 아님)은 배포 문서 18-5: K01·K02·K03·K04·K05·K08 통과, K06은 포화 전 구간만 측정, K07은 확장 동작 통과·확장 중 처리량 정체 미해결(원인 미확인).

### 직원 세션에서 상담 → 고객 의견 연결 (2026-10-29, 브랜치 `fix/voc-session-pipeline`, base `deploy/pc-tunnel`)

- 영상 담당 확인: 직원 로그인 환경에서 종료 상담을 고객 의견으로 모으고 분석하는 단계가 옛 머리글 화면·주소에만 있어 상담 → 의견 → 반복 문제 → 개선 → 결과 보고가 끊김.
- 세션 주소 `POST /api/console/crm/voc/collections`·`/extractions`(팀장)와 고객 의견 화면의 "종료 상담 모으기·의견 분석" 단계를 더함. 기존 서비스 규칙 그대로, 옛 머리글 주소는 닫힌 채.
- 합성 설정에서만 로컬 Python 의견 분석을 부름(`SyntheticVocAnalyzer`, 응답 분석기가 로컬 규칙 기준선·세계 정답 분석기가 아니면 저장 안 함). 순수 f0의 AI 호출 차단은 그대로.
- 시험: `VocSessionPipelineTest`(합성 자료 준비와 직원 업무를 나눠, 팀장 답장·종료 → 모으기 → 실제 로컬 Python 분석 → 탐지·확정 → 기획 작성·요청 → 대표 승인 → 과제·결과·보고서·계보). 기존 개선·세션·인증 시험 17개 통과.

### 개선 제안 승인 계약 맞춤 (2026-10-29, 브랜치 `fix/improvement-approval-contract`, base `deploy/pc-tunnel`)

- 고침: 승인 요청을 다시 보내면 `approval_requested_by`가 덮어써져, 처음 요청한 기획 담당자가 다른 사람의 재요청 뒤 자기 요청을 승인할 수 있었음(자기 승인 금지 우회). 요청은 제안마다 한 번만 받고 두 번째부터 409 `APPROVAL_ALREADY_REQUESTED`(설계서 7부 개선 연결 매핑 행).
- 승인함 화면 안내 문구를 승인 유형별 계약에 맞춤: 보상은 요청한 사람, 회사 정책은 작성한 사람, 개선 제안은 승인을 요청한 사람이 직접 승인 못 함.
- 시험 `ImprovementApprovalContractTest` 3건 통과: 요청자 본인 승인·기각 403 `SELF_APPROVAL_FORBIDDEN`, 설정이 켜진 다른 기획 담당자 승인 200, 재요청 409와 요청자 유지·대표 승인 200, 작성자이지만 요청하지 않은 팀장 승인 200, 요청 없는 팀장 직접 결정 200(허용 전이, 요청자 칸 비어 있음), 팀장·대표 승인 요청 403, 설정 꺼진 기획·상담·마케팅 결정 403. 수정 전 코드에서는 재요청이 200이라 실패함을 확인. 기존 `ImprovementClosureApiTest` 3·`ImprovementLineageApiTest` 1·`MyRequestsApiTest` 1 통과.

### 공개 경로 보강·사용자 PC 실행·시연 DB 인수 (2026-10-29, 브랜치 `deploy/pc-tunnel`, base `deploy/vercel-crm`)

- CI 배포 구성 검사가 6302db7에서 `RELAYOPS_EDGE_SECRET` 누락으로 실패하던 것 고침: CI env 파일에만 비밀이 아닌 시험 전용 값을 넣고, 합성(PC·터널) 구성의 필수값 검사(`:?`)는 그대로 둠. 값이 빠지면 합성 구성이 실패해야 한다는 역방향 검사를 더함(`set -e`에서 무시되는 `!` 대신 `if … exit 1`). 로컬에서 수정 전 실패 재현, 수정 뒤 단계 전체 통과, 필수값 검사를 `:-`로 약하게 바꾼 사본에서 역방향 검사가 실패함을 확인.
- 공개 데모의 지금 선택을 Vercel 화면 + 사용자 PC + Cloudflare Quick Tunnel로 정함(설계서 6부 3장, 배포 문서 16·17장, README). VM은 나중에 고를 수 있는 길.
- 두 화면의 `/backend/…` 전달을 rewrites에서 `proxy.ts`로 옮김: 서버 전용 입구 비밀값(`RELAYOPS_EDGE_SECRET`)을 붙이고 브라우저가 보낸 같은 머리글은 덮어씀. Vercel에서만 방문자 주소를 형식 검사 뒤 넘김. Vercel 빌드 검사는 빌드 단계에서만 돌게 함(`next start`에서 멈추던 문제).
- 제한 입구(PC `:18890`, VM `API_SITE_ADDRESS`): 비밀값이 맞을 때만 `/api/console`·`/api/customer`를 넘기고 나머지는 404. 방문자 주소로 `X-Forwarded-For`를 다시 씀.
- Java: 신뢰한 입구가 붙인 공개 HTTPS 표시가 있을 때만 세션 쿠키에 `Secure`(`PublicHttpsCookieSerializer`).
- `local-repro.sh down`이 볼륨을 남기고, 초기화는 확인 문구를 넣는 `reset`으로 나눔. 고객 2,000명 시연 자료를 한 번만 넣는 `seed-demo.sh`.
- PC용 PowerShell 스크립트(`deploy/pc/`: 사전 확인·기동·멈춤·초기화·DB 복원·터널·IntelliJ 환경 파일), IntelliJ용 Compose 덮어쓰기(`compose.pc-intellij.yaml`).
- 검증(이 작업 환경 Linux Docker, 실제 Vercel·터널 아님): 공개 경로 모의 16/16, 입구 비밀값 없음·틀림 404, IntelliJ 같은 구성 15/15, 재현 점검 14/14, 시연 DB 덤프 → 새 빈 볼륨 복원 8/8, 백엔드 쿠키·주소·로그인 제한·CSRF·인증 시험, 배포 설정 시험 4종. PowerShell 스크립트는 이 환경에 PowerShell이 없어 실행하지 못함.
- 미실행: 10만 명 다섯 가지 섞음 + 같은 시각 상태 실행, 정상 FAKE 발송 기준선(디스크 부족, 사용자 선택 대기).

### 실제 CRM 두 앱의 Vercel 공개 데모 배포 준비 (2026-10-28, 브랜치 `deploy/vercel-crm`, base `perf/list-and-restore`)

- 이유: 사용자 정정. Vercel에는 설명용 정적 페이지가 아니라 실제 CRM 직원 화면(`apps/web`)과 고객·방문자 화면(`apps/customer`)을 올린다. Java·PostgreSQL·Python은 무료 단일 VM에 둔다.
- `deploy/Caddyfile`: Java API 입구(`API_SITE_ADDRESS`). `/api/console/*`·`/api/customer/*`만 Java로 넘기고 나머지는 404, 옛 신원 머리글 제거, X-Forwarded-For를 연결 주소로 다시 씀. 값이 없으면 밖에 열지 않은 8090에만 뜸.
- `deploy/compose.prod.yaml`: 입구(Caddy)를 내부 `app` 네트워크(172.30.0.10)에도 연결하고 Java 신뢰 프록시 목록에 추가. 밖에 여는 포트는 그대로(80·443, 8081은 127.0.0.1).
- 두 앱 `next.config.ts`: Vercel 빌드(`VERCEL=1`)에서 `RELAYOPS_BACKEND_URL`이 https 주소가 아니면 빌드 실패. 고객 앱은 방문자 회사 번호가 없거나 시험 고객 선택기를 켜면 실패. 로컬·Docker 빌드는 그대로.
- 문서: 설계서 6부 3장 "화면을 Vercel에 둘 때", 배포 문서 1장(신뢰 주소)·16장(Vercel 설정·서버 값·외부 확인 순서).
- 검증: Caddyfile 두 경우(API 입구 있음·없음) `caddy validate` 통과, CI의 compose 검사(설정·밖에 여는 포트) 통과, 관측·합성 데모·비밀값 교체 구성 시험 통과. 실제 Vercel·실제 서버 배포는 안 함.
- 로컬 배포 경로 확인: `next build`·`next start` → rewrites → 같은 Caddyfile의 API 입구 → Java(합성 재현 묶음)로 HTTP 15건 통과(로그인·CSRF·직책 403·로그아웃·방문자 문의 접수·직원 화면에서 보임, 관리 주소 404, Cache-Control no-store). Vercel 빌드 보호 네 경우 실패 확인. 세션 쿠키 `Secure`가 붙지 않는 것은 이전부터의 동작으로 남은 문제에 적음(배포 문서 16장).

### Codex 검토 수정 R3 (2026-10-28, 브랜치 `perf/list-and-restore`)

- R3: 상담 목록 첫 쪽 큐별 수의 빠른 길이 열린 상담·닫힌 상담의 미결 행·닫힌 수를 세 SQL로 나눠 읽어, 사이에 다른 거래가 상담을 닫으면 같은 상담을 두 번 셀 수 있었음(기본 READ COMMITTED). 세 집계를 한 SQL 문장으로 합쳐 한 스냅샷에서 계산. 식과 색인은 그대로, 앱 전체 격리 수준은 바꾸지 않음.
- 시험: `QueueCountMarksTest.oneResponseCountsFromOneSnapshotEvenIfAConversationClosesMidway`. 집계의 첫 SQL 실행 직후 다른 연결이 해결 확인 상담을 닫고 커밋하게 끼워 넣음. 고치기 전 ALL 5(기대 4)로 실패, 고친 뒤 통과. 기존 옛 식 대조 시험도 통과.

### 포트폴리오 전용 목표 변경 반영과 S3 재현 검증 (2026-10-28, 브랜치 `perf/list-and-restore`)

- 이유: 사용자 목표 변경(실제 클라우드 가입·게시 제외, CRM 구현·재현 검증 우선). 완료 기준을 장부(`docs/AI_HANDOFF.md` E01~E24)에 반영.
- 합성 재현 묶음(코드 `8e68804`, 로컬 빌드 이미지)에서 실제로 확인: 재현 점검 14/14, 고객 `/` 방문자 화면(회사 번호는 DB에서 읽은 값으로 빌드), 정정·하루 실행 도중 Java SIGKILL 뒤 같은 run으로 재개(중복 0), Python 장애 중 업무 조회 유지·정책 검색 503·사용 중 판 유지, 별도 Compose 프로젝트로 전체 서비스 복원(행 수 일치·모델 해시·정책 색인 재생성 필요), 관측 대상 9개 up·runId 로그·알림 발화/해소.
- 문서: 설계서 부록 B-12 측정 표 4줄, 배포 문서 "전체 서비스 복원 순서"(정책 색인은 복원되지 않아 다시 만들어야 함).
- 결함 수정: 웹·고객 화면 이미지가 `public/`(마스코트 그림·글꼴)을 넣지 않아 배포 이미지에서 그림·글꼴이 404였음. 두 Dockerfile이 `public/`을 복사하게 고침, 재현 묶음에서 그림·글꼴 200 확인.
- 10만 명 상담 목록 HTTP 다시 재기(E19): 원본 측정 볼륨은 읽기 전용 아래층으로만 쓰는 overlay 사본에서 V59 전후를 같은 조건으로 잼. 초당 2에서 p95 434ms → 123ms, 초당 10에서 전은 밀려 2,015건 실패 → 후 p95 122ms·오류 0, 첫 쪽 큐별 수 전후 같음. 원본 볼륨 파일 목록 지문 전후 같음. 스크립트 `tools/perf-s6/e19-overlay.sh`·`e19-page.mjs`, `d2.mjs`에 `D2_RPS` 추가(기본 10 그대로).
- 미실행: 다섯 가지 섞음 + 같은 시각 상태 실행(원래 D2a 조건) 다시 재기(디스크 부족, overlay가 읽은 큰 표를 통째로 복사), 실제 서버 밖 저장소 복원, 실제 클라우드·ARM 실기·공개 HTTPS.

### 상담 목록 큐별 수 빠른 길 (2026-10-28, 브랜치 `perf/list-and-restore`, base `feature/run-fencing`)

- 이유: 통합 완료 명령 S3. 10만 명 자료에서 상담 목록 응답만 p95 0.5초를 넘었고(588ms) 첫 쪽 큐별 수가 회사 메시지 전체(59.8만 건)를 매번 모은 것이 대부분이었음.
- V59: 상담마다 마지막 메시지 번호 세 가지(`conversation_message_marks`)를 메시지 트리거로, 닫힌 수·메시지 있는 닫힌 수(`conversation_closed_counts`)를 상담 상태 트리거로 유지. 유형 거르기 없는 첫 쪽 수는 열린 상담만 판정하고 닫힌 쪽은 수와 이 직원의 읽음 기록으로 계산. 유형 거르기는 옛 식 그대로.
- 검증: 새 `QueueCountMarksTest`(무작위 열림·해결·닫힘·지운 글·내부 글·읽음·닫힌 뒤 첫 글에서 옛 식과 같은 수) 통과, `ConversationPagingApiTest` 등 6개 묶음 27건 통과, 백엔드 전체 95개 묶음 611건 실패 0. 10만 자료 DB 시간(되돌리는 트랜잭션 안) 옛 식 400~421ms → 새 식 116~136ms. HTTP 부하 다시 재기는 아직(디스크·작업 DB 보존 때문, 설계서 B-12 표).

### 실행권 경계·자정 재개·비파괴 비밀값 교체·지난 판단 시각 통제 (2026-10-28, 브랜치 `feature/run-fencing`, base `feature/first-scope-closure`)

- 이유: 통합 완료 명령 S2(배포 전 차단 결함). 대기열에서 실행권이 만료된 옛 실행자가 준비·평가를 시작할 수 있었고, 정정은 날짜가 끝날 때만 실행권을 늘렸으며 실패 기록이 이어 받은 실행자의 결과를 덮을 수 있었음. 자정을 넘긴 재시작은 "오늘"을 다시 계산했고, 비밀번호 교체 안내는 `.env`·DB 볼륨 삭제였음. 실제 회사도 서버가 지난 판단 시각을 받았음.
- 하루 실행: 시작 울타리, 묶음마다 연장, 고객마다 소유 확인(절반 지나면 연장), 끝 정리 보호, 명시 재개(`POST /api/console/crm/job-runs/{id}/resume`)와 미완료 목록(`GET /api/console/crm/job-runs`), 예약 실행이 지난 미완료를 먼저 이어 감, 하루 실행 카드에 "지난 실행 이어 가기".
- 정정: 날짜 안 200명마다 따로 커밋하는 연장, 인수되면 그 날짜 되돌리고 멈춤, 실패 기록은 소유 확인 뒤.
- 비밀값: `deploy/rotate-secret.sh`(검토자 기본 인증·앱 DB 계정·합성 시험 직원 비밀번호를 한 값씩, `.env` 보관본 600, DB 볼륨·다른 값 그대로), 시드 직원 비밀번호 동기화(`RELAYOPS_F0_SEED_PASSWORD_SYNC`, 시드 계정만 다시 맞추고 기존 세션 끊음), 배포 문서 3·15장 안내 교체, CI에 문법·시험 추가, 배포 작업이 스크립트를 서버로 복사.
- 개선 주소의 지난 판단 시각(탐지·문제 결정·제안 결정·결과 기록)은 합성 회사만, 실제 회사는 10분 넘게 지난 시각이면 422 `PAST_AS_OF_SYNTHETIC_ONLY`.
- 검증: 새 `RunFencingTest` 6(대기열 만료 뒤 옛 실행자 평가 0·끝 정리 0, 도중 소유 상실 뒤 다음 고객 미평가, 어제 미완료 실행 명시 재개가 어제 기준일·커서 다음부터, 재개 주소 202→SUCCEEDED·어제 결과 발행·권한 없는 역할 404, 시드 비밀번호 동기화와 옛 세션 401·데이터 그대로, 지난 시각 422/합성 200) 통과, `AsyncRunApiTest` 5·`ImprovementClosureApiTest` 3·`CrmSyntheticSchedulerTest` 3 통과, `deploy/tests/rotate-secret-test.sh`·`synthetic-demo-config-test.sh` 통과. 백엔드 전체 94개 묶음 610건 실패 0, `docs:all` 오류 0·경고 50.
### Codex 검토 수정 R1·R2 (2026-10-28, 브랜치 `feature/first-scope-closure`)

- R1: CS 팀장이 흐름 조정 목록·검토 카드를 볼 때 각 제안의 근거(basis)에서 흐름 효과 지표(`comparison`·`groups`·`trigger`)를 중첩된 곳까지 뺌. 마케팅 담당자 응답은 그대로. 시험 `FlowAdjustmentApiTest.managerNeverReceivesEffectMetricsEvenNestedInBasis`(고치기 전 실패 확인).
- R2: 저장된 모델 제안을 보이거나 제안 번호로 확정할 때 지금 그 회사의 모델 단계(전체 단계, 합성 범위가 있으면 회사 범위)가 SUGGEST인지 다시 봄. 끈 뒤에는 숨기고 제안 기반 확정은 422 `PREDICTION_NOT_APPLICABLE`, 수동 확정과 예측 이력은 그대로. 시험 `TypeSuggestionApiTest.aStoredSuggestionIsHiddenAndNotAcceptedOnceTheModelLeavesSuggest`(고치기 전 실패 확인), `LocalPythonIntegrationTest` 합성 회사 범위 SHADOW 전환 단계 추가.

### 첫 범위 빠진 연결: 이동표·문의 결과 기준 조정·내가 낸 요청·정책 최소 업무·직원 화면 모델 제안·고객 기본 진입 (2026-10-28, 브랜치 `feature/first-scope-closure`, base `feature/synthetic-demo-release`)

- 이유: 통합 완료 명령 S1. 소스가 있어도 직원이 화면에서 업무를 끝내지 못하던 곳(연결 전 상자·수동 API 호출)을 닫음. 새 엔진 없이 기존 원장·판·전환 규칙을 다시 씀(설계서 부록 B-8 "첫 범위 빠진 연결").
- 단계 이동표: `GET /api/console/crm/metrics/stage-transitions?from&to`(대표·운영 관리자·팀장·마케팅·기획). 두 기준일의 활성 결과(정정 revision 반영)를 고객별로 맞댄 합계, 성과 화면 표.
- 흐름 기준 조정(V56): 팀장이 단계별 문의 비율(접수 30명 이상)을 보고 의견을 붙여 제안, 마케팅 담당자가 대조군 비교로 시스템 제안을 만들고 결정(자기 요청 금지). 승인하면 새 진입부터 1단계 판 또는 기존 A/B 시작. 진행 중 진입·대조군은 그대로. 흐름 화면 카드.
- 내가 낸 요청: `GET /api/console/crm/my-requests`(직원 6역할, 자기 요청만, 보상·거래 승인·개선 제안·흐름 조정). 승인함 카드.
- 정책 최소 업무(V57): 텍스트 원문 등록·새 판·유형별 승인자(사업 정책 대표, 상담 운영 정책 팀장, 자기 작성 금지)·폐기, 승인·폐기와 같은 트랜잭션의 색인 발행 요청, 시행·만료 시각 차이 감지와 판 다시 만들기(합성 설정 예약 검사), 실패 시 사용 중 판 유지. 설정 화면 정책 패널(검색됨/색인 늦음 구분), 승인함 전후 원문 비교.
- 직원 화면 모델 제안(V58, 합성 설정만): 운영 관리자가 사유와 함께 합성 회사 하나를 SUGGEST로 바꿈(전체 단계는 SHADOW 유지). Python `GET /ai/cstype/evaluation`이 묶음의 저장된 합성 평가 요약을 그대로 돌려주고 Java가 함께 기록. 새 고객 글 10초 안 분류, 기각은 미리 고르지 않고 직접 분류 안내, 합성 실험 표시.
- 고객 기본 진입: 고객 앱 `/`가 비회원 문의. 옛 시험 고객 선택은 `/test-customer`, `ENABLE_TEST_CUSTOMER_SELECTOR=1`일 때만.
- 검증(로컬, Java 17·Docker): 새 시험 `StageTransitionApiTest` 2·`FlowAdjustmentTest` 1·`FlowAdjustmentApiTest` 3·`MyRequestsApiTest` 1·`PolicyWorkflowApiTest` 3 통과, `LocalPythonIntegrationTest` 4(실제 Python: 승인 정책 색인 발행·검색·만료 제외, 제안 범위 수용 C1·기각·수정·STALE·다른 회사 그림자) 통과. Python `pytest` 115 통과(새 `test_cstype_evaluation.py` 2), 웹 `tsc` 통과, 고객 앱 `next build` 통과. 백엔드 전체 93개 묶음 604건 중 실패 2건은 바뀐 기대값(합성 설정 예약이 1개 → 3개, `/me` 허용 기능에 새 항목)이라 시험 기대값을 고쳐 다시 돌려 통과. `docs:all` 오류 0·경고 50(이전과 같음).

### 합성 데모 설정에서 ML·정책 검색 실제 실행, 직원 시험 계정 비밀번호 (2026-10-28, 브랜치 `feature/synthetic-demo-release`, base `feature/improvement-closure`)

- 이유: PR #40 후속 전달문 N6. `f0,crm` 배포 구성에서는 정책 검색·유형 그림자 경로가 닫혀 있고, 합성 가드 값(확인·내부 AI 이름)을 넘기는 길이 `compose.prod.yaml`에 없었음. 또 f0 시드 직원 비밀번호가 배포 구성에서 지정되지 않아 저장소에 적힌 시험용 기본값이 그대로 쓰였음.
- `compose.prod.yaml`: `RELAYOPS_F0_SEED_PASSWORD` 필수, `RELAYOPS_SYNTHETIC_ACKNOWLEDGED`(기본 false)·내부 AI 이름 `ai`·예약 실행 꺼짐·발송 스캔 꺼짐을 backend에 넘김. 합성 데모는 `.env`의 실행 설정과 확인 값 두 줄로 켬(덮어쓰기 파일 없음, 보관·되돌리기 그대로).
- `bootstrap-env.sh`가 시드 비밀번호를 만들고(기존 `.env`에는 빠진 값만 더함), `.env.example`·CI·배포 시나리오·관측 구성 검사의 환경에 더함. 새 `deploy/tests/synthetic-demo-config-test.sh`(시드 비밀번호 필수, 일반은 확인 false, 데모는 가드 값 전달·예약·스캔 꺼짐·업무 시계 차이 없음·새 포트 없음)를 CI 배포 구성 검사에 붙임.
- 실제 실행(로컬, 같은 코드로 만든 이미지로 `compose.prod.yaml`의 postgres·ai·backend): 기본 비밀번호 로그인 401, 정책 색인 ACTIVATED·검색 근거 1·관련성 기각 1·대표 403, 유형 그림자 1건 SHADOW 저장·재호출 0, 일반 `f0,crm` 재기동 healthy·두 주소 403. 처음 넣은 업무 시계 차이 `PT0S`가 `f0,crm` 시작을 막는 것을 이 실행에서 찾아 뺌. 레지스트리 digest·ARM·입구를 거친 확인은 하지 않음.

### 개선 업무 화면 완주 보강 (2026-10-28, 브랜치 `feature/improvement-closure`, base `feature/async-runs`)

- 이유: PR #40 후속 전달문 N4. 앞 화면 검증에서 탐지·메시지 연결·결과 단계·기획자 조건부 승인·대표 담당자 고르기를 화면에서 마치지 못했음.
- 기존 서비스를 세션 주소로 이음: 반복 문제 탐지(`POST /api/console/crm/issue-detections`), 보고서(`GET /api/console/crm/proposals/{id}/report`), 승인 판단 재료(`GET /api/console/crm/improvement-decision-context`), 상담에 이을 수 있는 실제 흐름 메시지(`GET /api/console/conversations/{id}/message-link-candidates`, 저장 검사와 같은 조건).
- `/me` 허용 기능에 회사 설정 조건(`CapabilityCondition`)을 더해 기획자 결정 버튼이 서버의 `plannerCanApprove`와 같게 보임. 제안에 `approvalRequestedBy`를 실어 자기 요청 제안에 결정 버튼을 내지 않음.
- 화면: 탐지 카드, 메시지 고르기, 담당자 고르기(대표 포함), 합성 회사만 지난 판단 기준 시각 입력, 결과 기록 뒤 목록 갱신, 보고서 보기.
- F0 시드가 두 시험 회사의 설정 행(열 기본값, `synthetic_world = TRUE`)을 만듦. 행이 없어 탐지 규칙·보고서·취소 요약(앞 PR에서 찾은 500)이 실패하던 것을 막음.
- 검증: 새 `ImprovementClosureApiTest` 3건(메시지 후보는 그 고객·상담 전·ACCEPTED/UNKNOWN만, 담당 아님 404·마케터 403·목록 밖 저장 422 / 탐지 세션 주소·미래·빈 기준 시각 거절·기획·대표 403 / 담당 후보 역할·합성 표시·기획자 허용 기능이 회사 설정을 따름), `ImprovementLineageApiTest`에 보고서·요청자 확인, `CustomerStateApiTest` 허용 기능 목록 갱신, `FlowApiTest` 통과. 백엔드 전체 88개 클래스 592건 통과(설정 행을 만든 뒤에도 기존 시험 실패 0). web tsc 통과.
- 브라우저 완주(합성 회사 A, 로컬, 14단계 모두 화면): 담당자 유형 확정(배송 중 파손) → 흐름 메시지 고르기·잇기 → 팀장 88일 전 기준 탐지 저장(원천 6·고객 4, 새 후보) → 문의 근거 잇기 → 87일 전 기준 확정 → 기획 제안·승인 요청(기획 결정 버튼 없음) → 대표 담당자(기획) 골라 85일 전 기준 승인 → 진행·측정 → 결과 없는 완료 거절 → 지금 기준 결과 기록(합성 자료 결과) → 완료 → 두 번째 제안 대표 기각 → 세 번째 제안 지금 기준 승인 뒤 결과 기록은 미성숙으로 거절 → 보고서(합성 표시) → 계보(제안 3·과제 2·결과 1). 페이지 오류 0. 저장된 결과는 합성 자료의 전후 비교: 기준 기간 주문 26건당 원천 6(1,000건당 230.8), 측정 기간 51건당 1(19.6). 원인 효과·실제 고객 성과가 아님.

### 긴 작업 접수·상태 조회·재개 (2026-10-28, 브랜치 `feature/async-runs`, base `feature/caution-views`)

- 이유: PR #40 후속 전달문 N3. 하루 실행·정정이 요청 하나 안에서 끝까지 돌아 2만 명 기준 상태 계산이 약 70초 동안 HTTP 연결을 붙잡았고, 프록시 끊김·새로 고침이면 결과를 볼 길이 없었음. 설계서 4부의 "긴 작업은 202+runId" 계약과 달랐음.
- `DailyCustomerRuns`를 접수(실행 행·시도·실행권 커밋)와 실행으로 나눔. 직원 요청은 정해진 실행기(동시 2·대기 4, 넘치면 503 `EXECUTOR_BUSY`, 그 시도는 FAILED로 닫혀 다음 요청이 같은 run을 이어 감)에 넘기고 202 + `Location`·`statusUrl`. 예약 tick은 동기 실행 그대로.
- `GET /api/console/crm/job-runs/{runId}`(허용 기능 `JOB_RUN_READ`): 작업을 시작할 수 있는 역할만, 다른 회사·다른 작업은 404. 시도 목록·하트비트·실행권·`resumable`. 409 `JOB_RUNNING`에도 runId·statusUrl을 실음.
- 과거 날짜 정정: V55 실행권 칸, 날짜마다 실행권 연장, 실행권을 잃으면 멈춤, 실패 또는 실행권이 지난 RUNNING을 이어 가기로 받음. 시작·이어 가기는 202.
- 화면: `useLongRun`(상태 주소를 회사별 세션 저장소에 저장, 1.5초마다 조회, 서버 연결이 끊기면 안내하고 최대 10초 간격으로 다시 시도). 하루 실행 카드와 정정 카드에 연결. 옛 `/crm` 화면도 같은 카드를 씀.
- 성능 측정 스크립트(`tools/perf-s6/d1·d4·d5·d6·d6r`)는 `wait-run.sh`로 202 뒤 끝날 때까지 기다림(측정 시간에 포함).
- 검증: 새 `AsyncRunApiTest` 5건(202·Location·같은 날 200 skipped / 역할·다른 회사 404 / 살아 있는 실행 409·runId → 실행권 만료 → 같은 요청이 2번째 시도로 성공·첫 시도 LEASE_EXPIRED / 실행기 가득 참 → FAILED·실행권 해제 → 다음 요청이 같은 run으로 성공 / 정정 202 → 성공, 실행권이 지난 정정 resumable → 이어 가기 202 → 성공, 끝난 정정 이어 가기 200). 기존 실행·정정·상태 시험은 202 뒤 상태 주소를 기다리게 바꿈(`HttpProbe.settle`). 관련 9개 클래스 통과. 백엔드 전체 87개 클래스 589건 통과(실패·오류 0, 다른 작업과 겹치지 않게 단독 실행). web tsc 통과.
- 브라우저 확인(합성 회사 A 고객 20,036명, 로컬 Next): 상태 계산 누름 → 0.1초 안에 202·진행 중 → Next 서버를 실제로 내림 → 2초 뒤 "서버 연결이 끊겼어요" → 4초 뒤 올림 → 같은 실행 끝남(처리 20,036명). 정정 시작 → 진행 중 새로 고침 → 새 POST 없이 같은 정정을 이어 보고 끝남(4일). 페이지 오류 0.

### 주의 표시·인수인계·고정 업무 보기 (2026-10-28, 브랜치 `feature/caution-views`, PR #40 머리 4b28cd9에서 시작)

- 이유: PR #40 후속 전달문 10절 2단계. 설계서 부록 B-3의 주의 표시·인수인계·환불/승인 대기/주의 고객 보기가 코드에 없었고, 자동 처리 제외는 `customers.automation_excluded` 한 칸뿐이었음.
- 주의 표시(V54): 별도 표·사건 표, 고객당 활성 1개, 사유 5종·근거 상담·설명·보호 대상·재검토 예정일(최대 30일) 필수, MANAGER만 등록·재검토·해제, 행 판 번호로 동시 변경 409. 판촉·회복·회복 문구·자동 답변 경로가 같은 질의로 기존 제외 칸 또는 활성 표시를 봄(해제해도 다른 제외는 유지). 고객 기록에 등록·재검토·해제(마케터·기획 담당자에게 숨김). 30일 재검토는 별도 작업 대신 `GET /api/console/crm/caution-reviews`. 등록 순간 기존 판촉 진입을 STOPPED로 바꾸지 않고 다음 발송 검사에서 멈춤(설계서 B-3 구현 현황에 차이로 적음).
- 인수인계: `POST /api/console/crm/conversations/{id}/handoff`(MANAGER)가 내부 메모·구조화 기록·담당 변경을 한 트랜잭션으로. 받는 사람은 배정 가능한 담당자 또는 팀장 대기열. 보호 대상 직원에게는 인수인계·일반 배정 모두 409.
- 고정 업무 보기: `GET /api/console/crm/work-views/{REFUND|APPROVAL|CAUTION}` 기본 50·최대 100, 보기 이름이 든 키셋 커서(다른 보기 커서 400), 담당자는 자기 담당만. 환불 보기 유형 묶음(C1~C5·D3)은 사용자 확인 필요.
- 화면: 상담 작업대에 업무 보기 3개·주의 표시 재검토 목록·인수인계 양식과 기록, 고객 상세에 주의 표시 칸(등록·재검토·해제·이력).
- 검증: `CautionFlagApiTest` 3건·`WorkViewApiTest` 3건 통과, web tsc 통과. 백엔드 전체 86개 클래스 584건 중 2건 실패 → `CustomerStateApiTest`의 대표 허용 기능 목록에 새 `CAUTION_READ`·`WORK_VIEW_READ`를 넣어 고침, `LocalPythonIntegrationTest` 정책 판 빌드 FAILED 1건은 같은 시각 다른 작업 트리 컴파일로 부하가 컸고 단독 재실행 2건 통과(원인 미확인, 부하 의존 의심). 두 클래스 재실행 10건 통과. 합성 DB(별도 컨테이너)·로컬 백엔드·직원 화면으로 Playwright 확인(팀장 보기 3개, 등록 → 주의 고객 보기, 보호 대상 인수인계 409, 팀장 대기열 인수인계·내부 메모·기록, 담당자 개인 범위, 마케터 보기 없음·API 403, 재검토 → 해제, 페이지 오류 0).
- 발견(이번 범위 밖): F0 시험 회사에는 `organization_settings` 행이 없어, 취소 승인이 있는 상담 상세가 `CancellationService.view`에서 500. 확인용 합성 DB에만 행을 넣었고 코드는 고치지 않음.

### 야간 위임 P1~P5 (2026-10-26, 브랜치 `crm-overnight`, F0 인수 보강 최종 커밋 3f45d37에서 시작)

- 이유: 통합 명령문 0절의 실행 위임. F0 보강과 섞이지 않게 별도 브랜치에서 진행. 각 묶음은 설계서의 해당 절에 계약을 먼저 적고 구현했다.
- P1 고객 상태(설계서 2부 1장, 부록 B-8 "고객 상태 조회 첫 구현"): 생애 단계·상점 주기·복귀 순수 계산, V28(회사값 3칸·`crm_store_cycle_daily`), `GET /api/console/customers/{id}/state`·`/timeline`. 업무 묶음 설정 `crm`을 `f0`와 함께 켤 때만 열고(서버 세션 신원), `f0`만이면 지금처럼 막힘. `/me` 허용 기능은 열린 주소 중 역할이 쓸 수 있는 것.
- P2 관계 위험 첫 조각(설계서 2부 3장, 부록 B-8 "관계 위험 조회 첫 구현"): 상담 단위 점수·위험 구간·37일 결과 순수 계산, V29 `crm_risk_evidence_events`(append-only, 원천 참조 단위 취소), `GET /api/console/customers/{id}/risk`(역할별 칸 투영). 회복 진입·작업·승인·고객 확인·FAKE 발송은 아직 없음.
- P2 두 번째 조각(부록 B-8 "회복 진입·확인 작업 첫 구현"): V30(회복 진입·사람 작업 표, 회사값 대기 일수·대조군 비율), 회복 평가 실행(구간당 진입 1개·멱등·대조군 고정 배정·7일 대기·처리 준비·미해결 기한 확인 작업·심각 의견 즉시 검토), 작업 목록·가져가기·배정·완료·취소(row_version, 감사 기록). AGENT 고객 근거에 진행 중 배정 작업을 더함. 메시지 단계는 FAKE 채널 전이라 "채널 설정 필요". `GET /tasks` 권한은 B-8 표(ADMIN 전체)와 3부 1장(ADMIN —)이 달라 더 좁은 3부 1장을 따름(사용자 확인 필요).
- P2 세 번째 조각(부록 B-8 "회복 메시지 FAKE 발송 첫 구현"): V31(동의 사건·FAKE 채널 결과·메시지 실행 시도 표), 발송군 회복 메시지를 동의(광고 동의를 보수적으로 요구 — 사용자 확인 필요) → 주의 표시 → 10~18시 창 → 48시간 기한 순으로 검사하고 고정 키로 FAKE 발송. SKIPPED·EXPIRED는 확인 작업으로, UNKNOWN은 다시 보내지 않음, FAILED는 같은 키로 재시도.
- P2 네 번째 조각(부록 B-8 "고객 해결 확인·37일 결과 첫 구현"): V34(진입 `first_confirmed_at`, 진입별 토큰 sha256, `recovery_confirmation_events` append-only). FAKE 회복 메시지가 접수되면 토큰 발급(원문은 FAKE 미리보기에만). 고객 주소 `GET /api/customer/recoveries/{id}`(사건 0)·`POST .../confirmation`(머리글 토큰, CSRF 제외, 멱등·일회성·오래된 revision 409). 부정 응답은 근거 상담마다 위험 근거 가로 기록. `GET /api/console/crm/recovery-results`(OWNER·ADMIN·MARKETER)로 37일 결과 4종·재구매·재문의·수신 거부·"회복 메시지 추가 효과" 구간. Newcombe 계산은 흐름·회복 결과가 공유.
- P2 다섯 번째 조각(부록 B-8 "회복 보상 요청·승인 첫 구현"): V35 `crm_compensation_requests`(요청자≠승인자 DB 제약, 요청자별 멱등 키, 실행 키 고유). 진행 중 회복 확인 작업의 담당자·팀장이 `POST /api/console/tasks/{id}/compensation-requests`로 쿠폰·호의 환불 금액을 요청하고, 팀장만 `POST /api/console/compensation-requests/{id}/decision`으로 승인·기각(본인 요청 403, 대표 403, 판 충돌 409). 금액 한도가 미정이라 모든 요청이 승인 대상이고 승인 전 실행 0. 승인 뒤 FAKE 실행 한 번(`compensation:{id}:FAKE`), 결과 미상은 `EXECUTION_UNKNOWN`, 실패는 승인 상태 유지. 목록 `GET /api/console/compensation-requests`(담당자는 자기 요청만). 시험 `CompensationApiTest` 4건, 보안 묶음 19개 클래스 201건 통과. 실제 쿠폰·환불 연동 없음.
- P2 여섯 번째 조각(부록 B-8 "회복 평가 하루 실행 첫 구현"): V36 `job_runs`·`job_attempts`(3부 2장 칸, 정기 revision 0 고정, 같은 날 하나). `POST /api/console/crm/recovery-evaluation-runs`(ADMIN·MANAGER)가 회사 시간대 오늘 기준으로 후보 고객(400일 안 상담·위험 근거)을 번호순 100명 묶음으로 평가하고 커서·heartbeat를 실행권 확인과 함께 저장. 같은 날 성공 실행은 건너뜀, 살아 있는 실행권은 409, 실패·만료 실행권은 같은 run의 새 attempt로 커서 다음부터. `f0`는 예약 작업 0이 안전 조건이라 자동 예약은 보류(설정 필요). 시험 `RecoveryEvaluationRunApiTest` 4건, 백엔드 전체 54개 클래스 466건 통과.
- 후속 정정(2026-10-27, 야간 후속 지시 3.2절): 회복 보상에서 "사람 승인"을 팀장의 금액 무관 승인으로 읽던 것을 바로잡음. V39 `crm_compensation_limits`(대표가 정하는 팀장 위임 한도, 판마다 행, 제품 기본값 없음)와 `PUT /api/console/settings/compensation-limit`(OWNER). 한도 미설정이면 409 `COMPENSATION_LIMIT_NOT_CONFIGURED`, 초과면 409 `OWNER_APPROVAL_REQUIRED`, 둘 다 REQUESTED로 남고 실행 0. 승인에 쓴 한도 판을 요청에 남김. 대표 결정 주소의 403은 "대표 승인 경로 미구현"으로 문서화. 담당자 목록 시험을 "자기 요청 있음·팀장 요청 없음"으로 강화. CompensationApiTest 4건, CustomerStateApiTest·F0ProfileAccessTest 13건 통과, web tsc 통과.
- 후속 ① CRM 합성 통합 검증 설정(부록 B-8 새 절): `f0,crm,crm-synthetic`에서만 하루 실행 예약(`CrmDailyScheduler`)과 시작 검사(명시 확인·합성 회사만·loopback Python). 예약 행위자 SYSTEM. 순수 f0·f0+crm은 예약을 강제로 켜도 0(F0BackgroundJobsTest 새 경우). 시험: CrmSyntheticSchedulerTest 3건(예약 등록 1개·예약 tick이 손 호출과 같은 run·두 번째 건너뜀, 실제 중간 실패 뒤 같은 run·커서 다음부터·평가 중복 없음, 두 실행자 경합에서 한쪽만), SyntheticEnvironmentGuardTest, 회귀 포함 4개 클래스 15건 통과.
- 후속 ② 과거 날짜 정정 실행(부록 B-8 새 절): V40 정정 묶음·상태 run·상태 값·단계 이동·기준일별 활성 run. `POST /api/console/crm/state-corrections`(ADMIN, 30일 초과는 확인 필요)·`resume`·`GET`. 날짜순 같은 revision, 날짜마다 한 트랜잭션(상점 주기 새 판·상태 값·이동표·활성 교체), 실패 날짜는 되돌려지고 재개는 같은 run의 새 시도. 정정은 진입·발송·작업·회복 진입·보상 0건. StateCorrectionApiTest 3건(늦은 주문 정정·두 번째 정정 활성 교체·옛 run 보존·행동 0, 트리거로 만든 실제 중간 실패 뒤 재개, 기간 확인·권한), CustomerStateApiTest 포함 11건 통과.
- 후속 ② 고객 해결 확인 연결(부록 B-8 새 절): 고객 앱 `/recoveries/[id]` 화면(# 토큰 읽고 주소에서 지움, GET은 기록 없음, 버튼으로만 POST, 같은 요청 키 재시도), 링크 경로를 고객 앱 주소로 고침, 고객 회복 응답에 `no-store`·`no-referrer`. 회복 평가 시계를 Clock 빈으로 바꿀 수 있게 함(합성 시험만 고정). RecoveryLinkEndToEndTest: 위험 근거 → 팀장 평가 → FAKE 메시지 접수 → 본문 링크의 토큰 → GET 사건 0·캐시 금지 → POST 1회·재시도 1회 그대로 → 변조 404 → 직원 작업 완료와 별개·결과는 관측 중. RecoveryConfirmationApiTest 포함 6건 통과, customer 앱 tsc 통과. 이 시점 백엔드 전체 61개 클래스 486건 통과(같은 빌드). 실제 브라우저 확인은 ⑥에서.
- 후속 ③ 기존 개선 계보 연결(부록 B-8 새 절): `Actor.Role`에 OWNER·MARKETER 추가, 3부 1장 "개선 과제"·"반복 문제 확정" 매핑으로 거르는 세션 주소 10개(`/api/console/crm/issues`·`proposals`·`improvement-actions`·`lineage`, 운영 관리자는 별도 매핑 검토라 닫음). V41 `issue_inquiry_links`(직원 확인된 흐름 메시지 뒤 문의를 반복 문제 근거로), 유효 근거 수에 포함, 계보에 연결 문의·`from=CONVERSATION`(기획 담당자에게는 상담 가림). 기존 서비스 변경: 대표 승인 허용(팀장은 기존대로 승인 요청 안 함, Stage5a 옛 계약 시험 유지), 모든 역할 자기 승인 금지(`SELF_APPROVAL_FORBIDDEN`), 설정 행 없는 회사의 기본값, F0 시험 회사 결과의 합성 표시. ImprovementLineageApiTest(문의 연결 → 확정 → 기획 제안·승인 요청 → 기획 자기 승인 거절·운영 관리자 403 → 대표 승인 → 과제 → 결과 없는 완료 409 → 결과 기록 → 완료 → 상담에서 출발한 계보), CustomerStateApiTest capability 갱신 포함 9건 통과. 전체 회귀에서 옛 계약 시험(Stage5a "팀장은 승인 요청 안 함") 1건 실패를 발견해 그 규칙을 유지하도록 되돌림, 개선·반복 문제 시험 포함 5개 클래스 32건 통과.
- 후속 ④ 정책 내용 검증(부록 B-8 새 절): Python 조각(빈 줄 문단, 중간 자르기 없음, 글자 위치·sha256, 다시 잘라 다르면 판 FAILED `EXTRACTION_MISMATCH`), 판 지정 검색의 관련성 판단(질문 낱말 포함 비율 0.5 미만 기각), `POST /ai/policy-search`(서비스 자격증명·허용 회사). Java `PolicyEvidenceVerifier`(사용 중 판·판 입력 목록·승인·시행·판 이름·원문 같은 위치 sha256), `LocalPythonClient`로 판 빌드·검색, `crm-synthetic`에서만 `POST /api/console/crm/policy-index/rebuild`(ADMIN)·`policy-search`(MANAGER·AGENT). 시험: pytest 정책 판 시험 3건 추가, LocalPythonIntegrationTest(실제 uvicorn): 판 빌드·교체 → 검색 근거에 조각 계보 → 드문 낱말 하나만 겹친 조각 기각 → 다른 문단 변경은 그대로·근거 조각 변경은 `SOURCE_CHANGED`·폐기는 `NOT_EFFECTIVE` → 대표 403.
- 후속 ⑤ 실제 ML 증거·로컬 그림자 호출: 저장소 모델 묶음을 같은 명령(`uv run python -m app.cstype.train --code-version 51c1253`, 18초)으로 임시 폴더에 다시 학습해 모델 sha256 `a92d1b3f…`·데이터 지문 `3845fdcf…`·기준선·후보·선택·시험 지표가 모두 같음을 확인(다른 것은 학습·추론 시간과 경로뿐). 검증 분할 기준 문턱 0.70에서 채택 범위 3.04%·채택 정확도 0.9706(합성 계열 분할, 실제 상담 성능 아님). `crm-synthetic`에서 Java → 로컬 Python `/ai/classify` 실제 호출과 그림자 실행(`ShadowClassifications`, 예약 tick·`POST /api/console/crm/type-shadow-runs`), 응답 5초 제한. LocalPythonIntegrationTest(uvicorn을 시험이 띄움): 묶음 모델 예측이 SHADOW로 남고 직원 화면에는 안 보임·같은 원천 판은 다시 부르지 않음. LocalPythonClientTimeoutTest: 늦은 Python은 7초 안에 실패.
- 후속 ⑥ 브라우저 과업·P7(`portfolio/2026-10-27/`): 별도 합성 DB(`relayops-fu-e2e-db`)·로컬 Python·`f0,crm,crm-synthetic` 백엔드·직원 화면·고객 화면을 띄워 Playwright 24항목 통과(처음 보고는 27항목이라 잘못 셌음, 2026-10-27 다시 세어 정정 — 로그인 실패, 빈 결과, 하루 실행·재실행, 동시 가져가기 409, 보상 한도 미설정 거절 → 대표 한도 → 승인·FAKE 실행, 유형 직접 확정, 계보·기획 담당자 가림, 근거 없는 고객 거부, 고객 확인·새로 고침·변조 토큰). 과업 중 찾은 화면 결함 3건 고침(409 문구가 새로 고침에 지워짐, 보상 요청 뒤 보상 목록 미갱신, 같은 페이지 `#` 토큰 변경 미반영). `/crm`에 대표 위임 한도·읽기 전용 개선 계보 패널 추가. 후속 슬라이드 15장·녹화 48.7초(자막)·캡처 7장·재현 스크립트. 개선 과제 승인 → 결과, 정책 검색, 과거 날짜 정정은 화면 없이 API 시험으로만 확인. 음성은 만들지 못함(음성 서버 연결 실패).
- 후속 마지막 검증: 백엔드 전체 64개 클래스 490건 통과(커밋 48ab2e9 빌드, 그 뒤 Java 변경 없음), pytest 107건, web·customer tsc 통과, docs-check 통과·docs-lint 오류 0건·경고 50건(기준선과 같음).
- 회사 전체 상태 정기 발행(부록 B-8 새 절, 2026-10-27 다음 조각): 하루 실행 틀에 작업 정의 기본 메서드(선행 조건·시작·실행 안 고객 평가·성공 트랜잭션 안 발행)를 더하고 `CustomerStateDailyRun`(SCHEDULED·revision 0, 고객별 상태 값·단계 이동 덮어쓰기, 성공 때 결과 요약값·활성 포인터, 정정이 활성이면 덮지 않음)을 연결. 재구매 흐름 하루 실행과 고객 한 명 흐름 평가는 오늘 상태 실행이 SUCCEEDED가 아니면 409 `STATE_RUN_NOT_READY`(흐름 실행 행도 안 만듦). `POST /api/console/crm/state-runs`(ADMIN), 합성 예약 tick은 상태 → 흐름·회복 → 그림자 순서, `/crm`에 "오늘 상태 계산" 버튼. 시험: StateDailyRunSyntheticTest 3건(상태 전 흐름 막힘·같은 날 두 번째 tick 시도 0·트리거로 만든 실제 중간 실패 뒤 같은 run 2번째 시도로 발행·정정이 정기 결과를 바꾸고 정기는 정정을 덮지 않음·단계 이동의 이전 결과는 전날 활성 결과), 기존 하루 실행·정정·흐름 시험 포함 7개 클래스 27건 통과. 회복 평가는 생애 단계를 읽지 않아 이 순서에 넣지 않음.
- 상태 정기 발행 뒤 최종 검증(코드 5282c0b, 작업 트리 깨끗함): 백엔드 전체 65개 클래스 493건 통과, pytest 107건, web·customer tsc 통과, `npm run docs:all` 종료 코드 0(docs-lint 오류 0·경고 50). 최종 코드로 합성 환경을 다시 띄워 브라우저 과업 28항목 통과(상태 계산 전 재구매 흐름 막힘·상태 계산·흐름 실행·같은 날 두 번째 상태 계산 건너뜀 4항목 추가)·녹화 65.8초. 재현 스크립트 결함 2건 고침(초기화 스크립트가 끝나지 않음, ES 모듈 설정 때문에 `.js` 실행 불가 → `.cjs`). 슬라이드 16장·PDF·캡처 8장·README(API로만 확인한 기능, 모델 그림자 단계, 관련성 0.5 가설, 음성 미생성 명시)를 `portfolio/2026-10-27/`에 두고, 검증 원출력을 더한 다운로드 묶음을 따로 만듦.
- 고객 상태 조회의 발행 결과 읽기(부록 B-8 새 절 "고객 상태 조회의 발행 결과 읽기", 2026-10-27 다음 조각, 33c1515에서 시작): 이유는 조회가 부를 때마다 원천으로 다시 계산하고 상점 주기 행을 저장해 흐름·집계가 읽는 발행 결과와 화면 값이 다를 수 있었기 때문. `GET /api/console/customers/{id}/state`는 요청 기준일 이하 가장 최근 활성 결과 하나를 활성 포인터·실행 행·고객 값 한 SQL 문으로 읽기 전용(REPEATABLE READ) 트랜잭션에서 읽고, 재계산·저장·발행을 하지 않음. V42 `customer_state_values.explanation`(3부 B-3 칸)에 정기·정정 실행이 근거(허용 사실·근거 주문·계산 판·상점 주기 판·격리 주문 수)를 같은 행에 씀. 응답에 `requestedBasisDate`·읽은 `basisDate`·기준 시각·`versions.stateRunId/purpose/revision`·`publication.status`(CURRENT·PREVIOUS·NOT_IN_RUN·NOT_PUBLISHED)·`requestedRunStatus`(오늘 정기 실행 상태)를 더함. 흐름 진입 조건(오늘 SCHEDULED 성공)과 발송 직전 구매·수신 동의 검사는 바꾸지 않음. 직원 화면은 발행 상태와 기준일·기준 시각·실행 번호·판을 보임. 결과 보관 기간·자동 삭제는 정하지 않음(사용자 결정 대기). 시험: 새 `PublishedCustomerStateApiTest` 5건(미발행 → 어제 결과만 있는 아침 PREVIOUS → 오늘 실행 실패·계산 중에도 이전 결과, 실패한 run의 발행 전 값은 읽지 않음 → 같은 run 재개 뒤 CURRENT, 실행 뒤 생긴 고객 NOT_IN_RUN / 정정 결과는 조회에 보이지만 흐름 평가는 정기 실행 전 409, 정기 실행이 정정을 덮지 않음, 두 번째 정정 반영·옛 판 3개 보존, 정정·조회로 진입·발송·작업·회복 진입 0건 / 활성 포인터를 계속 바꾸는 중 60회 조회에서 두 판을 모두 읽고 섞인 응답 0건(최종 실행에서 교체 1,436회) / 다섯 역할 조회 전후 업무 표 13개 행 수·활성 포인터·실행 상태 같음 / 다른 회사 404·회사 B는 미발행·다섯 역할 같은 칸·금액·상담 제목 없음), `CustomerStateApiTest` 값 시험은 실행으로 발행한 뒤 읽게 바꾸고 과거 기준일은 정정 실행으로 발행해 같은 결과(NEW·주문 1건) 확인, `ConsumableFlowServiceTest`에 진입 뒤 수신 철회 → 2단계 미발송·CONSENT 중단 1건. 작업 트리(33c1515 + 변경)에서 백엔드 전체 66개 클래스 499건 통과.
- 상태 조회 보완 최종 검증(코드 44563d3, 깨끗한 별도 작업 트리): 백엔드 전체 66개 클래스 499건 통과(실패·오류·건너뜀 0), web·customer tsc 종료 코드 0, `npm run docs:all` 종료 코드 0(docs-lint 오류 0·경고 50, 이번 변경으로 늘지 않음). 최종 빌드 브라우저 과업 30항목 통과·실패 0(상태 계산 전 조회 "발행된 결과 없음·시작 전", 계산 뒤 조회에 정기 실행 결과·기준일·실행 번호 2항목 추가), 녹화 74.3초(무음·자막). Python은 바꾸지 않았고 같은 코드에서 pytest 107건 통과.
- 근거·표시 계약 보완(2026-10-27, 792c6db에서 시작, 부록 B-8 새 절 "흐름 진입 선정 근거 기록"과 "고객 상태 조회의 발행 결과 읽기"의 과거 기준일·근거 상태·보관 줄): ① 흐름 진입 근거 — 진입 행에는 기준 주문·품목·상품 주기 판만 있어 허용한 상태 실행·기준 시각·입력 범위·선정 이유를 다시 만들 수 없었음. 3부 B-3에 이미 있는 칸만 V43 `crm_flow_enrollments.input_snapshot`·`decision_reasons`로 더해 진입 때 한 번 씀(허용한 정기 상태 실행 번호·끝난 시각, 흐름 하루 실행 번호, 선정 기준 시각, 주문 ID 최댓값, 유효 품목 수, 고른 품목·주문·주기 판·1단계 시각·배정값, 예정 후보, 통과 조건 코드). `state_run_id` 칸·생애 단계 필터는 더하지 않음(선정이 단계 값을 읽지 않음, 정기 실행은 회사·기준일마다 하나라 번호로 충분). ② 과거 조회 — 동작은 바꾸지 않고 계약을 바로잡음: 그날 정기 실행이나 정정이 발행했으면 CURRENT, 아니면 그 이하 최신 PREVIOUS. 앞선 "과거는 정정해야만 보인다"는 틀린 설명이었음. 화면의 이전 결과 문장에 실제 기준일·실행·revision·요청일 정기 계산 상태를 넣음. ③ 근거 미보존 — 응답 `publication.evidenceStatus`(STORED·NOT_RETAINED·null), `versions`의 null 칸도 내보냄, 화면은 "근거는 보존되지 않았어요"로 보이고 추정해 채우지 않음. 새 정기 실행은 근거를 쓰지 못한 고객에서 실패(재개 때 다시 계산)하고 발행 직전에도 막으며, 정정도 근거 빠진 날짜는 발행하지 않음. ④ 보관 — 정본(최근 성공 2개와 진행 중 run)과 구현(삭제 없음)의 차이만 기록, 정리는 구현하지 않음. 시험: `FlowEvaluationRunApiTest` 1건(진입 근거·고객 한 명 평가·정정 뒤 진입·근거·발송 그대로), `PublishedCustomerStateApiTest` 2건(그날·그 이하 최신·정정 그날·미발행 구분 / 근거 없는 새 실행 미발행·정정 실패·재개 뒤 STORED, 근거 저장 전 행 NOT_RETAINED). 영향 시험 6개 클래스 33건 통과(작업 트리).
- 근거·표시 계약 보완 최종 검증(코드 ee0000e, 깨끗한 별도 작업 트리): 백엔드 전체 66개 클래스 502건 통과(실패·오류·건너뜀 0), pytest 107건, web·customer tsc 종료 코드 0, `npm run docs:all` 종료 코드 0(docs-lint 오류 0·경고 50). 최종 빌드 브라우저 과업 30항목 통과·실패 0, 상태 조회 표시 두 장면(`state-display.cjs`: 이전 결과의 실제 기준일·실행·revision, 근거 미보존) 3항목 통과. 영상은 바뀐 장면이 없어 다시 만들지 않았고, 슬라이드는 설명 줄 3곳만 고쳐 다시 만듦.
- 흐름 선정 입력 고정 보완(2026-10-27, 772ed62에서 시작, Codex 검토 반영, 부록 B-8 "흐름 진입 선정 근거 기록"의 입력 고정·선정과 진행 구분·보장 범위 줄): 이유는 앞선 `orderWatermark`가 후보를 고른 뒤 따로 읽은 주문 ID 최댓값이라 선정 쿼리를 묶지 않았고, 하루 실행은 받은 기준일 대신 `Instant.now()`로 골라 자정·재개 때 기준일·`stateGate`가 실행과 어긋날 수 있었기 때문. 기존 장치 B-2(`job_runs.as_of_at`·`input_watermark` 고정)를 흐름 선정에 적용: 하루 실행 행을 처음 만드는 INSERT에서 `input_watermark`(그 회사 주문 ID 최댓값)를 정하고(재개에도 유지), 흐름 실행은 그 행의 `as_of_at`·`input_watermark`와 전달받은 기준일로 고름(`o.ordered_at <= as_of_at AND o.id <= input_watermark`). 고객 한 명 평가는 평가 시작 때 같은 두 값을 한 번 읽어 고정. 스냅숏은 `inputBoundary{source, asOfAt, orderIdWatermark}`와 참고값 `maxOrderIdAtWrite`로 나눔. 진행 중 진입의 중단·발송은 실제 지금 시각과 최신 주문·동의를 그대로 씀. 못 하는 것: 기존 주문의 취소·결제 환불·반품 환불은 원장이 그 자리에서 바뀌어(결제 환불 시각 칸 없음) 경계 시점으로 되돌리지 못함 — 평가 때 알려진 취소는 반영(보내지 않는 쪽), 완전한 고정은 B-2 `crm_source_events` 수집 체계 변경이 필요해 범위 밖. 주문 ID와 커밋 순서 차이도 한계로 기록. 표시 검사 `state-display.cjs`에 `pageerror` 수집과 별도 확인 항목 추가(console만으로는 처리되지 않은 예외를 못 잡음을 따로 확인). 시험: `FlowEvaluationRunApiTest` 기존 근거 시험을 실행 행 기준 시각·경계로 고치고 1건 추가(실패 뒤 재개가 같은 실행·처음 기준 시각·같은 경계로 고름, 경계 뒤 주문은 그 실행에서 안 씀·다음 평가에서 씀, 평가 전 취소는 반영, 진입 뒤 취소는 근거 그대로·다음 평가가 RETURN으로 멈춤), `ConsumableFlowServiceTest` 1건(자정 넘긴 실행: 기준일·기준 시각·`stateGate`는 실행 행의 날, 발송은 실제 시각이라 기한 지난 두 단계 EXPIRED). 관련 시험 2개 클래스 14건 통과(작업 트리). 교정 기록 `docs/WORK_METHOD.md` 1장 24번.
- 흐름 선정 입력 고정 최종 검증(코드 13de0ef, 깨끗한 별도 작업 트리): 백엔드 전체 66개 클래스 504건 통과(실패·오류·건너뜀 0), `npm run docs:all` 종료 코드 0(docs-lint 오류 0·경고 50). 최종 jar 브라우저 과업 30항목 통과·실패 0, 표시 검사 4항목 통과(`pageerror` 0건). 화면·Python 코드는 바뀌지 않아 tsc·pytest·영상·슬라이드는 다시 만들지 않음(슬라이드의 백엔드 수치는 ee0000e 기준 그대로).
- 주문 원천 사건과 재구매 선정 입력 경계(2026-10-27, 13de0ef에서 시작, 부록 B-8 새 절 "주문 원천 사건과 재구매 선정 입력 경계"): 이유는 주문 ID 상한으로는 기존 주문의 취소·환불과 작은 ID의 늦은 커밋을 고정하지 못했기 때문. 쓰기 경로 확인: 가져오기 `CdpService.ingestOrders`(한 트랜잭션, 같은 원천 주문은 건너뜀), 취소 작업자 `CancellationService.succeed`(주문·품목 취소, 결제 환불), 마이그레이션·합성 시드 SQL, 시험 SQL. V44: `crm_tenant_cursors`(회사별 `committed_input_seq`·전환 기준선), 추가형 `crm_source_events`, `crm_product_cycles.input_seq`, `crm_flow_setting_versions`, `job_runs.input_event_seq`. 주문·품목·결제·반품 쓰기마다 DB 트리거가 같은 트랜잭션에서 회사 커서 행을 잠그고 다음 번호로 사건을 넣음(번호 순서 = 커밋 순서, 실패 시 함께 롤백, 같은 값 재기록은 사건 없음). 마이그레이션 때 있던 행은 회사마다 기준선 사건 한 번(이력 없음, 원장에 없는 시각은 비움). 새 하루 실행은 처음 만들 때 커밋된 번호를 `input_event_seq`로 고정하고, 선정은 그 이하 사건의 원천별 마지막 상태로 유효 품목을 고름. 상품 주기 판·흐름 설정도 같은 번호 이하 판을 씀. 고른 뒤 진입 직전 지금 원장으로 기준 품목 유효성·경계 뒤 재구매·지금 흐름 켜짐을 다시 확인(`BASE_LINE_NO_LONGER_VALID`, `PURCHASED_AFTER_INPUT_BOUNDARY`). 번호가 없는 V44 이전 실행 행은 주문 ID 경계로 이어 감. 근거 `inputBoundary`는 `kind`(EVENT_SEQ/ORDER_ID)·`committedInputSeq`·`baselineInputSeq`·참고값 `orderIdWatermarkReference`, `chosen.factsFromBaseline`, `flow.settingsInputSeq`. 미완료: 전체 후보 재현(동의·주의 표시·회복 중·진행 중 판촉은 평가 때 최신 값), 상태 계산·정정 연결. 시험: 새 `SourceEventInputTest` 7건(작은 주문 ID의 늦은 커밋은 사건 경계 밖·주문 ID 경계였다면 안, 경계 뒤 취소·결제 환불·반품 환불과 원래 입력 재현, 같은 원천 주문 재수신·같은 값 재기록·취소 재실행 사건 없음, 중간 실패 시 주문·사건·커서 함께 롤백과 사건 표 수정·삭제 거절, 회사별 번호·격리·다른 회사 잠금에 막히지 않음, 경계 뒤 재구매 진입 거절, 기준선 상태 한 번·결제 시각 비움·기준선 사실 표시), `FlowEvaluationRunApiTest` 2건을 사건 번호 경계로 고침(재개 때 같은 경계, 경계 뒤 취소는 최신 검사가 막고 같은 경계 재계산은 원래 후보), `ConsumableFlowServiceTest` 자정 시험에 V44 이전 실행 행의 주문 ID 경계 확인.
- 주문 원천 사건 최종 검증(코드 de63db3, 깨끗한 별도 작업 트리): 백엔드 전체 67개 클래스 511건 통과(실패·오류·건너뜀 0), `npm run docs:all` 종료 코드 0(docs-lint 오류 0·경고 50). 최종 jar 브라우저 과업 30항목 통과·실패 0(합성 시드 주문도 트리거로 사건 기록, 실행 행 세 개 모두 `input_event_seq` 고정). 화면·Python 코드는 바뀌지 않아 tsc·pytest·표시 검사·영상·슬라이드는 다시 만들지 않음.
- 흐름 메시지 FAKE 시험 계약·B-9 재시도와 실제 발송 D6 다시 재기(2026-10-28, `feature/fake-dispatch-retry`, V53, 무료 배포 최종 보강 R2): 이유는 이전 D6가 "흐름을 켠 날 지난 대상은 보내지 않음" 규칙 때문에 발송 0이었고(대량 발송 검증이 아님), 실패한 FAKE 발송을 평가 때마다 지연 없이 다시 보냈으며 429·Retry-After·결과 미상 대사가 없었기 때문. 바꾼 것: FAKE 대행사(키별 1접수·같은 키 조회·지연·명확한 미접수/거절·429·무응답·접수 뒤 유실·결과 중복 무시, 호출마다 기록·부른 쪽과 따로 커밋), 재시도(명확한 미접수·429만, 최대 3회, 1·5·15분 ±20%, 더 긴 Retry-After, 매번 동의·구매·주의·멈춤·기한·창·상한 재검사, 소진·거절은 FAILED로 끝), 결과 미상은 같은 키 조회로만 확정, 발송 스캔(기본 꺼짐, 1초·회사별 100건·대사 5분)과 회사 분당 한도(기본 60), 하루 실행·흐름 판단의 업무 시계(합성 설정에서만 기동 차이). 측정 중 찾은 결함 고침: 흐름 후보 쿼리가 품목을 회사 조건 없이 이어 V51 색인을 못 써 고객 100명마다 품목 78만 행을 훑음(13.9초 → 0.95ms, 같은 결과). 시험: `FlowDispatchRetryTest` 13건(정상·대조군·미동의·철회·예약과 발송 사이 구매·1분 분산 재시도·1·5·15분 범위·3회 소진·429 긴/짧은 Retry-After·재시도 전 구매/철회·기한 넘는 재시도 만료·응답 유실/무응답/제한 시간의 조회 확정·명확한 거절·분당 한도·동시 스캔과 평가 1회 발송·호출 수 = FAKE 기록 수), 재시도 대기 검사를 뺀 판·결과 미상을 다시 보내는 판에서 각각 실패 확인, PR CI 전체 회귀 통과. 10만 명 실측(합성 DB, 업무 시계 차이로 1단계 + 25.6시간·2단계 + 1시간): 진입 92,035(발송군 82,843·대조군 9,192), FAKE 호출 171,384건·접수 164,872건(키별 최대 1, 같은 키 시도 중복 0), 결과 미상 1,664건 모두 조회로 확정, 미동의·대조군 발송 0, 같은 날 동시 흐름 실행은 거절, 초당 호출 최대 91·중앙 33 — 목표 FAKE 10만 건은 충족, 100 TPS는 미달(발송이 고객별 평가 안이라 평가 속도에 묶임). 바깥 연결 0 근거: 발송 길은 FAKE 대행사 하나이고 시도 표 호출 수 합 = FAKE 기록 수, 측정 중 백엔드 TCP 연결 표본 146,139개의 원격 주소가 모두 127.0.0.1(`tools/perf-s6/netsample.py`). 측정 도구 `tools/perf-s6/d6r.sh`(처음 실행에서 새 상품 주기를 끄는 조건 결함·한 거래 대량 주문 넣기 문제를 찾아 도구를 고침, 증거 폴더에 앞선 시도 보존).
- 릴리스 문턱이 최신 CI 실행을 기다리게 함(2026-10-28, `fix/release-gate-latest-run`, 무료 배포 최종 보강 R3): 이유는 문턱이 지정 SHA의 CI 실행 중 "끝난 것"만 먼저 골라, 같은 SHA에 더 최근 실행이 대기·진행 중(재실행 포함)이어도 예전 성공 실행으로 통과했기 때문. 바꾼 것: 끝났는지와 상관없이 id가 가장 큰 CI 실행의 마지막 시도만 보고, 끝나지 않았거나 결론이 성공이 아니면(실패·취소) 거절, 끝남·성공이면 전처럼 필수 작업 6개를 하나씩 확인. 시험: 가짜 gh 18건 통과(예전 성공 + 최근 진행 중·대기·취소, 재실행 진행·대기·실패, 필수 작업은 성공이지만 실행 결론 실패, 응답 순서와 무관한 최근 판정 추가, "진행 중은 보지 않고 끝난 최근 실행" 기대를 거절로 바꿈). 고치기 전 문턱으로 같은 시험을 돌리면 3건이 통과해 버려 실패함을 확인. 배포 문서 5장 표·설계서 6부 3장 연결 조건 갱신.
- 상담 목록 쪽 조회(2026-10-28, `feature/conversation-paging`, 무료 배포 최종 보강 R1): 이유는 세션 상담 목록이 회사 상담 전체(10만 명 합성에서 29.9만 건·116MB)를 한 번에 내려 동시 부하에서 연결 풀을 고갈시키고 같은 시각 상태 실행을 실패시켰기 때문(D2a). 바꾼 것: `GET /api/console/crm/conversations`에 `size`(기본 20·1~100, 그 밖은 기존 오류 형식 400)·`cursor`(마지막 행 순서 값의 불투명 표시, 큐·유형이 다르거나 형식이 틀리면 400, 값으로 묶어 넘기고 회사는 세션이 정함), 응답 `page{size,hasNext,nextCursor}`. 큐·문의 유형·담당자 범위는 SQL에서 LIMIT 전에 걸고 size+1건, 표시 값은 고른 id에만 옛 SELECT로 붙임, 큐별 수는 첫 쪽에만 메시지 묶음 집계 한 번(행마다 찾던 방식 11.2초 → 0.3초대). 순서는 옛 목록과 같고 마지막은 id. V52 색인 2개(기본 순서 식 색인: 첫 쪽 99.6ms → 0.1ms, 5,000번째 뒤 쪽 2.1ms / 메시지 덮는 색인: 큐별 수 446ms → 276~353ms, 실행 계획으로 확인). 화면: 상담 작업대 "더 보기"·불러오는 중·목록 끝·실패 안내, 조건·회사가 바뀌면 처음부터, 늦은 응답 버림, 첫 화면 "응답이 필요한 상담"은 행동 큐 네 개의 첫 쪽을 모아 기한 순 다섯 건. 이 기본 20·최대 100 계약은 앞서 설계서 6부 2장에 적은 추천(200건+커서)을 대체한 구현 기준이며 승인된 결정으로 소급 기록하지 않음. 시험: `ConversationPagingApiTest` 4건(큐 9개 × 유형 2 × 쪽 크기 1·4·100으로 끝까지 넘긴 결과가 옛 전체 목록과 같은 행·순서, 첫 쪽 큐별 수 = 옛 수, size·cursor 경계와 변조·다른 큐·다른 유형 400, 다른 회사 표시로 회사 A 행만, 담당자 범위·미배정 수, 읽기만 하고 쓰지 않음), `ConversationCursorTest` 2건, `SessionWorkApiTest` 통과. 화면(10만 명 DB, CS 팀장): 20 → 40 → 60행, 답장 입력 유지, 다음 쪽 요청을 끊으면 안내와 기존 60행 유지, 화면 오류 0. D2a 다시(10만 명·상담 29.9만·메시지 59.8만, 세션 20·초당 10·10분, 상태 실행 동시): 6,000건 오류 0, 전체 p95 471ms(목표 0.5초 안), 상담 목록만 p95 588ms(첫 쪽 큐별 수 집계), 같은 시각 상태 실행 726초 성공·전원 대조 어긋남 0. 측정 도구 `tools/perf-s6/seed_messages.sql`(MESSAGES=1).
- 개선 사슬 화면 보완과 브라우저 걷기(2026-10-28, `feature/improvement-chain-ui`, 전달문 S7 남은 항목): 이유는 세션 화면에 "문의를 반복 문제 근거로 잇기"와 "과제 결과 기록"이 없어(세션 API는 있음) 개선 사슬을 화면으로 끝까지 갈 수 없었기 때문. 바꾼 것: 반복 문제 상세에 문의 근거 잇기(상담 번호·사유, CS 팀장), 측정 중 과제에 결과 기록(외부 요인·한계) 폼. 걷다가 찾은 결함 하나를 고침: 승인 화면의 측정 시작 기본값을 UTC 날짜로 계산해 한국 시각 0~9시에는 오늘이 되어 서버가 "측정 시작일은 승인 이후" 로 거절(첫 걷기에서 재현) → 한국 날짜로 내일. 브라우저 걷기(합성 DB, 코드 67453ca + 이 수정, 직원 화면 13000): 사전 자료(합성 시드의 반복 문제 후보 1건, 흐름 메시지 접수 뒤 상담 1건)에서 시작해 CS 팀장 문의 근거 잇기 → 계보 문의 1건 → 확정 → 기획 담당자 제안 저장·승인 요청 → 기획 담당자 자기 승인 서버 거절 → 대표 승인함(과제 담당자 고르기가 없어 승인 버튼 없음) → CS 팀장 승인(요청자와 다른 사람) → 과제 진행 중 → 측정 중 → 결과 없이 완료 거절 → 결과 기록은 측정 끝 + 성숙 지연(약 2개월) 전이라 거절 안내 → 대표 계보(문의 1·제안 승인·과제 측정 중·결과 0), 15개 확인 통과·화면 오류 0, 캡처 9장. 화면으로 못 한 것(사용자 결정 필요): 반복 문제 탐지(검증 설정에서 세션 주소 없음, 시드로 대신), 상담↔흐름 메시지 직원 확인 연결(화면에 메시지 번호가 없어 세션 주소로 대신), 결과 기록 뒤 완료·보고(실제 시각으로는 성숙 지연 뒤라 API 시험 `ImprovementLineageApiTest`로만 확인). 기획 담당자 화면에 승인 버튼이 보이지만 서버가 거절하는 표시 불일치도 남음.
- 무료 단일 VM 준비(2026-10-28, `feature/free-vm-arm`, 무료 배포 최종 보강 R4, 배포 보류): 이유는 서버 비용 0원 지시와, 지금 릴리스가 x86 이미지만 만들어 무료 ARM 서버(Oracle Always Free A1)에 그대로 올릴 수 없고, 고객 화면 입구가 HTTP 8081이며, 서버 밖 백업 장치가 없었기 때문. 바꾼 것: 릴리스가 이미지 4개를 `linux/amd64,linux/arm64`(입력 `platforms`)로 만들고 `release.json`에 `platforms`를 남김, 배포 스크립트가 서버 구조(docker info)용 이미지가 기록에 없거나 받은 이미지 구조가 서버와 다르면 아무것도 바꾸지 않고 멈춤(배포 시나리오 11번 추가), 고객 화면도 `CUSTOMER_SITE_ADDRESS`(sslip.io 이름이면 `customer.<같은 이름>` 자동)로 443 자동 HTTPS·8081은 기본 서버 안(127.0.0.1)만, 저장소 비밀값 이름 `SERVER_HOST`·`SERVER_SSH_KEY`·`SERVER_USER`(예전 `EC2_*`도 받음), 서버 준비 스크립트가 Oracle Ubuntu 호스트 iptables의 REJECT 앞에 80·443만 허용, 서버 밖 백업 `deploy/backup-offsite.sh`(pg_dump → 읽어 보기 → S3 호환 저장소에 올림 → 다시 받아 해시 대조 → 7일 넘은 원격 정리, 비밀값은 `.env`에서만), CI 배포 구성 검사에 백업·준비 스크립트 문법, 밖에 여는 포트가 입구 80·443뿐인지, 구조 기록 형식·잘못된 구조 거절을 더함. 시험: `deploy/tests/backup-offsite-test.sh` 7건 통과(로컬 S3 호환 서버 moto와 PostgreSQL로 백업·올림·대조·목록·받기·다른 DB 복원 해시 일치, 비밀값 출력 없음, 이상한 이름·설정 누락 거절. rclone 공식 이미지 길은 Docker Hub 요청 한도로 이 환경에서 받지 못해 서버 rclone 길로만 시험), CI 배포 구성 검사 묶음 로컬 실행 통과. 배포 시나리오 11개·42개 확인 통과(지금 코드 백엔드 이미지, V53, 새 11번 "이 서버 구조용 이미지가 기록에 없으면 앱을 띄우지 않고 .env 그대로" 포함, 기존 1~10번은 구조 확인이 더해진 상태로 모두 통과). ARM 확인(이 작업 환경의 qemu 에뮬레이션, 실기 성능 아님): 저장소 Dockerfile 그대로 이미지 4개를 linux/arm64로 빌드(백엔드 145MB·AI 255MB·직원 화면 191MB·고객 화면 184MB, 빌드 시간 AI 744초·직원 화면 420초·고객 화면 336초), 실제 compose.prod.yaml로 기동해 네 이미지 구조 arm64 확인, AI 모델 묶음 적재(cstype-char_tfidf_lr-20261026-3845fdcf, loaded), 입구 기본 인증 있으면 200·없으면 401, 직원 화면 → Java 세션 주소(CSRF) 응답, 고객 화면 200, 스키마 V53, DB·Java 재기동 뒤 자료 유지(재기동 122초). 에뮬레이션에서 AI 상태 확인 명령이 5초 제한을 넘겨 unhealthy로 표시됨(같은 주소를 네트워크로 부르면 ok, 실기에서 다시 확인 필요). PostgreSQL·Caddy는 이 환경에서 amd64 이미지로 떠서 두 공식 이미지의 ARM 기동은 미확인(둘 다 공식 arm64 판이 있으나 실행으로 확인하지 않음). 기본 이미지는 Docker Hub 요청 한도(429) 때문에 같은 공식 이미지의 거울(mirror.gcr.io)에서 받는 환경 전용 사본 Dockerfile로 빌드(저장소 파일은 그대로). 설계서 6부 3장 "무료 단일 VM 추천안"·사용자 선택 표, 배포 문서 1·3·4·12장 갱신과 13장(무료 단일 VM 단계·확인·복구) 추가. Oracle 무료 한도(전달문 2 OCPU·12GB, 2026-06 축소 보도)는 공식 페이지를 이 환경에서 열지 못해 미확인. 실제 계정·자원 생성·배포는 하지 않음.
- 관측(2026-10-28, `feature/observability`, 무료 배포 최종 보강 R5, 배포 보류): 이유는 배포 뒤 요청·작업·발송·Python·백업의 상태를 지표·로그·추적·알림으로 보지 못했기 때문. 바꾼 것: Java는 Micrometer Prometheus·Tracing(Brave→Zipkin)을 더하고 지표·상태 확인을 별도 관리 포트 9464로 옮김(업무 포트에 지표를 열거나 health·prometheus 밖의 관리 주소를 열면 시작을 멈춤, f0 허용 목록은 관리 포트의 `GET /actuator/prometheus`만 더 엶), 요청 시간 구간 9개, 오류 코드별 수, CRM 지표(하루 실행 시간·결과·이어 받기·마지막 성공·만료된 실행권, FAKE 응답, 재시도·한도 미룸·대사, 발송 상태별 건수, 그림자 예측 결과, 정책 판), ECS 한 줄 JSON 로그와 요청마다 접근 로그 한 줄(`requestId`·`runId`·`traceId`, 경로 틀만), Python에 같은 요청 번호와 traceparent를 넘김, span에서 원래 주소를 빼고 상태 확인·지표 수집·보안 필터 단계 span을 끔, Zipkin 큐 1,000개 넘으면 버리고 셈. Python은 prometheus_client 지표를 별도 포트 9465에, 한 줄 JSON 접근 로그(uvicorn 기본 접근 로그 끔), traceparent를 이은 서버 span을 비동기로 Zipkin에. 관측 묶음 `deploy/compose.observability.yaml`(Prometheus·Loki·Alloy·Zipkin·Grafana·node-exporter·postgres-exporter·알림 수신기 8개, 태그+digest 고정, 바깥 포트 없음, Grafana만 127.0.0.1)과 `deploy/observability/`(수집 설정, 로그 가림, 대시보드 3개, 알림 규칙 15개, pg_monitor 전용 계정 스크립트), 일회성 k6 대표 부하 `tools/observability/k6-representative.js`. 앱 compose 상태 확인을 관리 포트로, `deploy.sh`가 `OBS_ENABLED=1`일 때 앱 확인 뒤 관측 묶음을 올리고 실패는 "관측 실패(앱은 정상)"로 따로 기록, 구성 보관본·해시에 관측 파일을 넣음, 배포 워크플로가 관측 파일을 서버로 보냄, `backup-offsite.sh`가 백업 결과 지표 파일을 남김. 시험: `ManagementPortTest` 2건(관리 포트에서만 지표, 업무 포트 401, 다른 관리 주소 막힘, 이름표에 원래 번호 없음, 접근 로그에 요청 번호), pytest 113건(관측 3건 추가), `backup-offsite-test.sh` 10건(지표 3건 추가), 배포 시나리오 12개·47개 확인(관측 이전 백엔드 이미지로: 관리 포트 상태 확인, 관측 파일 해시 보관, 관측을 켜지 않으면 앱만, 업무 포트에 지표 없음, 관측 실패해도 앱 배포 성공·따로 기록), `observability-config-test.sh`(CI 배포 구성 검사에 추가). 실측(합성 compose, 이 작업 환경 x86 VM): 관측 이미지 8개 기동·Prometheus 대상 9개 UP. 이미 끝난 D2a·D6 전체 부하는 다시 돌리지 않고 대표 부하만: 합성 고객 3,000명 CRM(상태 실행 21초·흐름 실행 24초, FAKE 호출 2,505건 중 429 17·실패 37·유실 16·무응답 10·거절 5, 결과 미상 모두 대사), k6 초당 10건 120초 1,241건 실패 0·입구 p95 25ms(서버 지표 p95 24ms). 요청 번호 하나로 Java·Python 로그가 같은 traceId로 이어지고 Zipkin에서 Java 서버→호출→Python 서버 span이 한 추적. 대시보드 3개 실제 자료. 이어서(같은 날) 하루 실행 시작·끝 한 줄 로그를 더함: 처음 판은 정상 실행이 로그를 남기지 않아 runId 검색이 0줄이었음(앞선 보고의 "runId로 찾음"은 확인 전 문장이었고 이 수정 뒤 확인). Grafana의 Zipkin 데이터 소스로 같은 3단 추적 조회, 상태 실행 도중 Java 강제 종료 → 재요청 JOB_RUNNING 거절 → 실행권 만료 뒤 `relayops_job_runs_stale` 1 → 같은 실행 시도 2가 이어서 3,001명 성공·`relayops_job_resumes_total` 1. `FlowEvaluationRunApiTest`에 실행 로그(runId) 확인 추가. Python 정지 → 2분 뒤 알림 발화(ai 하나만)·재기동 56초 뒤 해소가 내부 수신기에 도착, Zipkin 정지 중 업무 요청 40건 모두 200·p95 25ms·버린 span Java 311·Python 295가 지표로 보이고 관측 도구 알림 발화·해소. 관측 재기동 뒤 지표·로그·대시보드·규칙·알림 기록 유지(Zipkin은 메모리라 지워짐, 설계대로). 시계열 791개 이름표와 로그 3시간분에 고객·주문·요청 번호·원래 주소·이메일·전화·토큰·세션·비밀번호 값·상담 본문 0건. 자원: 관측 8개 CPU 평균 합 약 5%·메모리 최대 합 약 620MB(앱 6개 약 40%·1,460MB), 1시간에 지표 볼륨 7.6MB·로그 1.8MB(하루 증가는 추정, 상한 지표 2GB·로그 3일). 환경 전용 우회: Docker Hub 429는 같은 digest를 주는 mirror.gcr.io(`OBS_REGISTRY`), node-exporter 루트 마운트의 rslave는 이 환경에서 쓸 수 없어 사본 설정으로 뺌(저장소 파일은 그대로). 실제 서버 생성·배포·바깥 알림 채널은 하지 않음.
- 배포 전환·되돌리기·릴리스 문턱 보완(2026-10-27, `feature/deploy-transition`, S6 후속 보완서 5장, 진행 중): 이유는 `deploy.sh`가 DB 조회 실패를 스키마 0으로 보고, 최초 설치에서 DB를 띄우기 전에 판정했고, 쓰기 중지가 필요한 전환(V44·V45·V46)을 실행 경로에 잇지 않았고, 되돌리기가 이미지 주소만 바꿔 구성 호환을 보지 않았고, 릴리스 문턱이 "검사 하나 이상 성공·건너뜀"이면 통과했기 때문. 바꾼 것: DB만 먼저 띄워 기존 판·빈 DB·불명을 구분(불명·낮은 판은 바꾸지 않음), 쓰기 중지 판이 끼면 Java 정지·DB 앱 연결 0 확인 → 백업·읽어 보기 → 마이그레이션 전용 실행(`MigrateOnly`, Spring 앱 없이 Flyway만) → 판 확인 → 대사 → 재기동, 성공 뒤 실제 스키마 판 확인, 성공 릴리스의 구성 보관(해시), 자동 되돌리기는 스키마 불변·보관본 해시·이미지 일치·스키마 판 일치일 때만이고 되돌린 뒤 상태·실행 digest·판을 다시 확인, 멈춤은 실제 정지를 확인해 "멈춤 확인/불명"으로 남김. 릴리스 문턱은 지정 SHA의 CI 워크플로 마지막 시도에서 필수 작업 6개 성공만(`deploy/release-ci-gate.sh`, 가짜 gh 시험 11건 통과, CI 배포 구성 검사에 연결). `MigrateOnlyTest` 2건 통과. V51이 들어간 배포 브랜치 이미지(7b91608)로 시나리오 10개·40개 확인 다시 통과(쓰기 중지 전환에서 V51을 마이그레이션 전용 실행으로 적용). 설계서 6부 3장 구조도·연결 조건·배치 추천안과 비용, 배포 문서 12장 최종 실행 인계(비밀값 이름·실행·확인·복구 순서) 추가. S7 최종 후보(코드 7b91608, V51) 통합 화면 걷기: 합성 DB·로컬 Python(모델 판 cstype-char_tfidf_lr-20261026-3845fdcf 적재)·백엔드·두 앱에서 156개 확인 통과·실패 0(직책 6종 메뉴·권한, 고객 관리·회복·흐름·주기 조정·A/B·기간 보고·반복 문제·상담 작업대·회사 전환·고객 확인·비회원 문의·키보드·로그아웃·서버 끊김에 더해 ML 그림자 예측 3건 SHADOW 저장·SUGGESTED 0·담당자 미노출, 다른 회사 고객 상세 404, 고객 가치는 대표·마케팅 담당자만). 개선 전체 사슬(확정→제안→승인→과제→결과)은 `ImprovementLineageApiTest`(세션 HTTP, 전체 회귀 포함)로 확인했고 한 번의 브라우저 걷기로는 잇지 않음. 실제 이미지(이 작업 환경 전용 빌드, 로컬 레지스트리 digest)로 배포 시나리오를 돌리다 결함 하나를 찾아 고침: DB 상태 판정 쿼리가 이력 표를 한 문장에서 참조해 빈 DB에서 분석 오류 → 최초 설치를 "불명"으로 멈춤. 표 유무를 먼저 묻고 있을 때만 이력을 읽게 나눔. 고친 뒤 시나리오 1~3(이전 릴리스 없음 실패·최초 설치·같은 스키마 실패 자동 되돌림과 되돌린 뒤 확인) 통과, 나머지 진행 중.
- 하루 상태 계산 대용량 병목 수정(2026-10-27, `perf/s6-measurements`, 검토 보완 v2 S6 D1, 진행 중): 이유는 별도 합성 DB(고객 2천 명·주문 21,559건·상담 6,013건)에서 상태 실행이 440초 걸렸고, 원인이 고객마다 회사 전체 유효 구매일을 다시 읽는 상점 주기 계산이었기 때문. 바꾼 것: 사건 경계가 있는 실행 입력에서는 같은 입력(경계·기준 시각·설정 판·시간대)의 회사 구매일을 한 벌만 읽어 나눠 쓰고, 입력이 바뀌면 다시 읽음. 결과: 같은 조건에서 440초 → 20초, 두 판 모두 독립 SQL 계산과 고객 1,592명 대조 어긋남 0(중첩 반품 408명 제외, 복귀 97명 포함), 자바 최대 메모리 417MB. 시험: `StateEventBoundaryTest`에 경계가 바뀌면 공유 구매일을 다시 읽는지 확인 1건(갱신을 끊은 판에서 실패, 고친 판에서 묶음 6건 통과). 측정 중 찾은 것(아직 안 고침, 사용자 결정 대기): 원천 사건 트리거가 주문·품목마다 회사 입력 순번 행 하나를 갱신해 한 거래에 넣는 건수가 늘면 시간이 제곱으로 늘어남(한 거래 주문 약 1만 건에 약 50초). 연동 수집도 묶음 하나를 한 거래로 넣고 크기 제한이 없음. 고객 2만·10만 명 측정과 D2~D8은 이어서 진행. 이어서 바꾼 것: 공유 구매일은 실행 시도(성공·실패·실행권 상실)와 정정 날짜 하나가 끝나면 해제(하루 실행 틀에 시도 끝 훅 추가). 시험: 같은 경계라도 기준 시각이 다르면·회사가 다르면 따로 읽고, 실행·정정 뒤 공유 회사 수 0(해제를 뺀 판에서 2건 실패). 독립 정답 계산을 설계서 2부 1장 문장만으로 다시 써서(상점 주기도 따로 계산, 복귀 판정 재귀 포함) 제외 없이 전원 대조: 고객 2천 명 2,000명 대조 어긋남 0(복귀 사건 2개 이상 1,107명, 겹친 복귀 기간 22명, 같은 날 뒤 주문으로 복귀가 끝난 2명, 복귀 시작 뒤 취소·환불 주문 232명 포함). 정답 계산에 일부러 규칙을 뺀 판은 77·105건 어긋남을 냄. 앞 보고의 대조 1,592/1,589명 차이는 생성기 난수 순서가 실행마다 달랐기 때문이며 생성기를 해시 고정값으로 바꿈. 고객 2만 명(주문 21만·사건 43만): 상태 계산 423초, 2만 명 전원 대조 어긋남 0, 공유 구매일 실행 중 약 12.6MB·끝난 뒤 해제. 423초 중 356초가 회사 전체 구매일 쿼리 한 번이었고 원인은 결제·반품 제외 NOT EXISTS를 플래너가 주문 1건으로 잘못 추정해 중첩 반복한 것. 원천 사건 투영 SQL을 (주문, 종류, 원천 ID)별 최신 하나 → 주문별 묶음 판정으로 바꿔 같은 쿼리 1.5초, 옛·새 결과 집합 204,465행 양방향 차이 0. 결제 환불·반품 환불 조건을 각각 뺀 판에서 기존 시험 2건씩 실패(조건이 시험으로 지켜짐). 같은 모양이 재구매 흐름 선정(`ConsumableFlowService`)에도 있으나 아직 재지 않아 두었음. 같은 고정 입력(기준 시각 고정 생성기)으로 두 판을 비교: 고치기 전 22592b3 jar 607초·고친 3e39787 jar 131초, 둘 다 2만 명 전원 대조 어긋남 0이고 발행 해시 같음(`4d66334e…`). 실제 수집 경로(`POST /api/console/cdp/ingestions`, 기본 설정): 묶음 주문 100/1천/5천/1만 건에 0.71/5.4/26.2/59.0초(주문당 5~7ms, 거래 크기에 따른 제곱 증가 없음), 같은 회사 동시 요청은 회사 잠금에서 차례로 기다림(4개 동시 마지막 17.7초), 다른 회사 둘은 서로 막지 않음(4.1~4.6초, 혼자 3.8초), 표본마다 경계 b 이하 사건 수 = b, 중간 실패는 500·주문·사건·순번·수집 기록 불변·같은 키 재전송 성공, 중복 묶음 409. 합성 생성기의 넣기 지연은 프로시저가 정리 기준을 붙잡은 탓(생성기만 고침, 실제 경로 개선 아님). 측정 도구를 `tools/perf-s6/`에 둠. 고객 10만 명(주문 107만·상담 29.9만·사건 217만, DB 2.0GB): 상태 계산·발행 681초(30분 목표 안), 10만 명 전원 대조 어긋남 0, 자바 RSS 최대 1,033MB(-Xmx2g)·실행 중 살아 있는 힙 99MB(공유 구매일 약 63MB)·끝난 뒤 28MB. D8 별도 DB 실제 복원: 백업 19초(106MB)·복원 47초, 표 126개 행 수·핵심 표 7개 내용 해시 차이 0, 대사 불일치 0, 복원 DB로 예약·작업자 끈 채 기동 준비 200·기동 뒤 행 변화 0. D2 사전 점검에서 찾은 것: 고객 기본 정보가 주문마다 품목을 색인 없이 읽어(1회 약 55ms) 0.83초 → V51 색인(`order_items(organization_id, order_id, id)`)으로 0.02~0.04초(복원 DB에서 측정). 상담 목록(`GET /api/console/crm/conversations`)은 개수 제한 없이 회사 상담 전체(29.9만 건, 116MB, 6.1초)를 내려 동시 부하에서 연결 풀(10개)을 고갈시킴 → 응답 모양이 바뀌는 계약 변경이라 사용자 결정 대기. D4(중단·재개·실행자 둘)·D5(큰/작은 회사)·D6(흐름 FAKE 발송)·D7(정책 색인) 측정 도구를 `tools/perf-s6/`에 더함(실행 전). D2a(고객 10만 명 상태 실행과 동시에 세션 20개·초당 10번, 상담 목록 포함): 상담 목록 요청이 연결 풀 10개를 모두 붙잡아 하루 상태 실행이 첫 고객에서 연결을 얻지 못하고 `CUSTOMER_EVALUATION_FAILED`(처리 0)로 끝남. 조회 부하가 같은 풀을 쓰는 일괄 실행을 멈출 수 있음(실행은 실패로 남아 재개 가능). 상담 목록 계약 결정 전이라 D2b는 상담 목록을 뺀 네 가지 요청으로 다시 잼. D2b(상담 목록 제외, V51 포함): 6,000건 오류 0, 전체 p95 170ms·최대 656ms, 같은 시각 상태 실행 685초·전원 대조 어긋남 0·발행 해시 D1과 같음. D4: 강제 종료 뒤 실행권 안 동시 요청 거절, 실행권 뒤 하나만 이어받아 끝냄, 발행 해시가 끊기지 않은 실행과 같음. D5: 작은 회사 혼자 6.07초·큰 회사 실행 중 5.54초, 회사 격리·대조 어긋남 0. D6: 흐름 평가 7만 4,913명 264초, 진입·발송 0(켠 날 지난 대상 미발송 규칙) — 대량 FAKE 발송·429·재시도는 장치가 없어 미검증. D7: 정책 1만 개 판 1.02초·검색 p95 42ms·다른 회사 근거 0. 결과 표는 설계서 6부 1장 "대용량 실측(S6)".
- 인프라 한 장 구조와 릴리스 분리(2026-10-27, `feature/infra-release`, 검토 보완 v2 S5, 설계서 6부 3장 새 장, DEPLOYMENT 1·3~6·10절): 이유는 배포 워크플로가 main CI 성공만으로 `latest` 이미지를 올리고 서버를 바꿀 수 있었고, 운영 compose가 옛 머리글 설정으로 떠 지금 화면과 맞지 않았고, 프록시 뒤 로그인 실패 제한이 모든 직원을 한 주소로 묶었고, Python 이미지에 학습 모델이 빠져 있었기 때문. 바꾼 것: 릴리스는 사람이 커밋 SHA 40자리를 지정할 때만(그 커밋 CI 성공 확인, SHA 태그만, digest를 `release.json`에 코드 SHA·모델 해시·스키마 판과 함께 기록, 배포는 deploy=true와 `production` 환경을 거침), `deploy.sh`는 digest만 쓰고 스키마가 오르면 직전 백업·읽어 보기, 실패 시 스키마 그대로·이전 기록 있음일 때만 되돌리고 아니면 Java를 멈춤. 운영 compose는 실행 설정을 명시해야 시작, 네트워크 셋(edge·app·data, app·data는 바깥 연결 없음, Python은 DB 네트워크 밖), 서비스 토큰·비밀값 주입. 합성 가드는 loopback 밖 Python을 명시 허용 이름·사설 주소·16자 이상 토큰일 때만 받음. 로그인 실패 제한은 신뢰 프록시 대역에서 온 X-Forwarded-For만 오른쪽부터 읽음(위조 무시). Python 이미지에 모델 묶음을 읽기 전용으로 넣고 `/health`가 적재 판·실패 이유를 알림. 고객 화면 이미지에 방문자 회사 번호 빌드 인자. 합성 환경 로컬 재현(`deploy/compose.synthetic.yaml`, `deploy/synthetic/local-repro.sh`)과 CI 배포 구성 검사 작업. 선택 필요(서버 배치·운영 설정의 Python·하루 실행 주체·공개 데모 계정·백업 보관·도메인)는 설계서 6부 3장 표. 검증: 합성 컨테이너 재현 14개 점검 통과(직원·고객 입구, 로그인 전 401, 대표 로그인·회사·허용 기능, 옛 신원 머리글 무시, 모델 묶음 해시 통과 적재, 토큰 없는 Python 호출 401, Python에서 DB·바깥 연결 불가, 관리자 정책 색인 ACTIVATED, 방문자 문의 201, 위조 머리글을 바꿔도 같은 접속자 6번째 429, 다른 접속자 정상 로그인 200). 재현 중 고친 것: 신뢰 프록시를 사설 대역 전체로 두면 게이트웨이를 거친 접속자까지 프록시로 보여 모두 한 자리로 묶임 → 입구·화면 서버 고정 주소만 믿게 함(운영 compose도 같음). `SyntheticEnvironmentGuardTest`·`ClientAddressTest`·`AuthF0IntegrationTest` 13건, Python 110건, CI 배포 구성 검사 단계 로컬 실행 통과. 이 작업 환경은 이미지 빌드 안에서 프록시 인증서가 필요해 저장소 Dockerfile을 바꾸지 않고 작업 환경 전용 보조 스크립트로 이미지를 만든 뒤 `REPRO_PREBUILT=1`로 띄움.
- 비회원 방문자 문의와 FAKE 주문 증명 첫 구현(2026-10-27, `feature/visitor-order-proof`, 검토 보완 v2 S4, 설계서 2부 7장·3부 5·6장·부록 B-8 새 절, D34, V50): 이유는 일반 질문은 바로·주문 정보는 증명 뒤라는 결정에도 고객 앱 방문자 화면이 서버에 연결 전이었기 때문. 회사 범위 방문자 세션(머리글 토큰, 해시 저장)으로 상담을 만들고, 주문번호·끝 4자리는 후보 찾기에만 쓰며, FAKE 일회용 코드(HMAC 저장·5분·1회·5회 오답 잠금·60초 재전송·1시간 5회)를 통과해야 그 주문 하나를 30분 보여 준다. 후보가 없어도 같은 응답이고 성공하면 세션 토큰을 바꾼다. 시험: `VisitorOrderProofApiTest` 3건(확인 전·주문번호를 말해도 주문 정보 0, 방문자 고객 행 자동화 제외, 코드·주문번호·끝 4자리 원문 비저장, 오답 남은 횟수, 통과 뒤 그 주문 하나만·옛 토큰 401·도전 재사용 불가, 다른 방문자 404·토큰 없음 401·다른 회사 404·열람 만료, 끝 4자리 틀림·없는 주문·다른 회사 주문은 같은 응답이고 코드가 맞아도 실패, 60초 재전송·5분 만료·5회 오답 폐기·잠금·새 세션 우회 불가·1시간 5회). 브라우저: 방문자 문의 → 틀린 코드 남은 시도 4번 → 맞는 코드 → 확인된 주문 카드·세션 회전.
- 흐름 결과 판정 판과 기간 보고 첫 구현(2026-10-27, `feature/flow-period-report`, 검토 보완 v2 S4, 부록 B-10·B-8 새 절, V49): 이유는 흐름 결과를 지금 원장으로만 세서 환불·늦은 주문이 숫자를 말없이 바꾸고, 기간 단위 보고가 없었기 때문. 하루 흐름 실행 끝에 닫힌 진입마다 재구매·다른 상품 구매·문의·수신 거부·관측 매출을 각각 판정해 1판을 남기고, 원장 사실이 바뀌면 다음 판을 더한다(추가만). 기간 보고는 회사 시간대 진입 날짜 기간, 고객별 첫 진입 분모, 최신 판, 판정 대기, 5명 미만 숨김, 표본 부족·차이 확인 안 됨 구분, 정정 이력을 준다. 관측 매출은 흐름 효과로 단정하지 않는다. 시험: `FlowOutcomeReportTest` 2건(판정 전 판정 대기 5, 1판 10개·같은 사실 재판정 0, 환불 뒤 그 진입만 2판·1판 보존·수정 거절, 군별 재구매·다른 상품·문의·거부·매출·정정 수, 귀속 종료 뒤 구매 제외, 다른 기간 0, 같은 고객 진입 2건은 분모 1·5명 미만 숨김), `FlowReportApiTest` 1건(보기 역할, 담당자·기획자 403, 기간 순서·366일·날짜 형식 400, 읽기는 판정을 만들지 않음). 브라우저 걷기 144개 확인 통과.
- 상품 주기 조정 제안 첫 구현(2026-10-27, `feature/cycle-proposals`, 검토 보완 v2 S4, 설계서 2부 5장 "일수 조정"·부록 B-8 새 절, V48): 이유는 일수 조정이 "실제 간격 재계산 → 제안 → 마케팅 담당자 승인 → 새 판"인데 직접 설정 주소만 있었기 때문. 지난 90일 같은 상품 유효 구매일 간격(같은 날 하나, 취소·환불 제외)으로 고객 중앙값의 중앙값을 올려 목표를 만들고, 30명 이상·20% 이상 차이일 때만 한 번에 20% 안으로 제안한다. 원천 이력 90일·오늘 시작 뒤 끝난 상거래 수집 기록이 없으면 제안하지 않는다. 하루 흐름 실행 끝과 "지금 계산"에서 만들고, 승인은 제안 때 판이 그대로일 때만 새 판. 시험: `CycleProposalsTest` 3건(목표·20% 제한 경계, 동기화 확인 전·29명은 제안 없음, 같은 날 두 번 구매·취소된 구매, 열린 제안 하나, 승인 전 판 불변, 승인 새 판 36일, 재결정 거절, 20% 미만 유지, 직접 변경 뒤 STALE·새 판 기준 재제안·반려), `CycleProposalApiTest` 1건(계산·결정 마케팅 담당자만, CSRF, 대표·운영 관리자 보기, 담당자 403, 다른 회사 0건, 사유 필수, 감사). 브라우저: 합성 고객 30명 40일 간격 → 주기 28일에서 33일 제안 → 승인 새 판. 검증: 깨끗한 작업 트리(caea7f9)에서 백엔드 전체 75개 묶음·544건 중 543건 통과. 실패 1건은 이 변경과 무관한 `LocalPythonIntegrationTest` 정책 색인 재구성(다른 시험을 동시에 돌리던 중, 로컬 Python 응답 FAILED)이며 같은 커밋에서 단독 재실행 2건 통과. "지금 계산" 결과 문구를 목록을 다시 읽은 뒤에 보이게 고침(브라우저 걷기에서 문구가 목록보다 먼저 나와 확인이 한 번 어긋남).
- 문구 A/B 첫 구현(2026-10-27, `feature/ab-experiments`, 검토 보완 v2 S4, 설계서 2부 5장·부록 B-8 새 절, V47): 이유는 D20·D29의 문구 A/B 자동 승자·기한 종료 규칙이 설계에만 있고, 흐름 결과의 대조군 비교를 승자 교체로 오해할 수 있었기 때문. 마케팅 담당자가 B 문구·모집 기간(시작값 14일)·사유로 시작하고, 발송군 새 진입만 고객 해시로 변형을 받아 진입에 문구를 고정한다. 표본은 고객당 첫 진입 1건, 귀속 기간이 닫힌 표본만 판정. 하루 흐름 실행 마지막에 승자 조건 네 가지·기한 종료 관측값·기본 유지를 판정해 최종 판정을 한 번 남기고, 바뀐 기본 문구는 새 판으로 새 진입에만 쓴다. 화면: 메시지 흐름의 "문구 A/B". 시험: `AbStatisticsTest` 8건(승리 확률·95% 구간을 scipy 기준값 9개와 1e-6 이내 대조, AB1·AB3·AB4·AB5·AB8·AB11, 겹침 조건), `AbExperimentFlowTest` 4건(같은 고객 반복 진입·4회 발송에도 표본 1, 대조군 실험 밖, 열린 창의 이미 산 고객은 관측 중, 모집 기한 뒤 진입은 표본 아님, 기한 종료 B 선택·판정 한 번·새 판, 진행 중 진입 옛 문구·새 진입 새 문구, 판정 행 수정 거절, 650명씩 중 귀속 끝난 601명만으로 도중 유의 승자, 진행 중 하나·B 문구 검사), `AbExperimentApiTest` 1건(시작은 마케팅 담당자만·CSRF·감사, 보기 역할, 다른 회사 404), `apps/ai` `test_ab_reference.py`(기준값 파일과 scipy 재계산 일치). 검증: 깨끗한 작업 트리(9429d91)에서 백엔드 전체 73개 시험 묶음·540건 통과·실패 0, 브라우저 걷기 141개 확인 통과(마케팅 담당자 A/B 시작·진행 중 시작 칸 없음·대표 보기만).
- 세션 화면 연결(2026-10-27, `feature/ui-session-workflows`, 검토 보완 v2 S3): 이유는 S2 세션 주소가 생겼는데 화면은 상담함 "연결 전" 안내·고객 번호 입력·상품 번호 입력에 머물러 있었기 때문. 상담 작업대(목록·대화·답장·내부 메모·상태·배정·거래 승인·같은 문제 재문의 확인), 고객 찾기와 기본 정보(가린 이름·연락처, 고객 가치는 서버가 실어 준 역할만), 위험 근거 취소, 고객 기록에 회복 줄과 회복 탭, 담당자 배정 후보, 회복 진입 목록·상세·추가 확인 요청, 흐름 현재 상태, 상품 고르기, 개선 제안·과제 목록과 과제 상태 이동, 새 고객 의견 화면(거르기·의견 아님·심각 의견 확인), 운영 안전 지표, 내 업무의 응답 필요 상담. 메뉴는 `/me` 허용 기능으로만 보임. 같이 고친 것: 메모 저장 뒤 상담 패널이 두 번 다시 그려져 입력 중인 재문의 칸과 결과 문구가 사라지던 것(목록만 새로 읽게 함). 검증: `tsc` 통과, 합성 DB·백엔드·두 앱에서 Playwright 6개 직책 걷기 138개 확인 통과·실패 0(메뉴가 허용 기능과 일치, 담당자 상담은 자기 담당만, 메모·재문의·심각 의견·흐름·상품 주기 실제 쓰기, 팀장 고객 가치 없음·대표 있음, 1440·1280·390px 가로 넘침 0, axe WCAG2 A·AA 위반 0, 페이지 오류 0).
- 세션 업무 주소 첫 연결(2026-10-27, `feature/session-crm-api`, 검토 보완 v2 S2, 부록 B-8 새 절): 이유는 직원 로그인 설정에서 상담·고객·고객 의견·개선 목록·지표가 옛 머리글 주소에만 있어 화면을 끝까지 쓸 수 없었기 때문. 옛 머리글 주소를 다시 열지 않고 기존 서비스를 세션·역할·객체 범위로 부르는 주소를 더함(상담 목록·상세·메시지·상태·배정·취소 요청·거래 승인, 고객 찾기·기본 정보·담당 후보, 회복 진입 목록·상세, 흐름 현재 상태, 상품·주기, 제안·과제 목록, 고객 의견 목록·고치기, 운영 지표). 타임라인에 회복 진입·근거 판·작업·보상·고객 확인·37일 결과를 원천에서 투영(C05, 보상 금액은 업무 금액 역할만). 고객 가치 허용 목록(C07)은 `fix/legacy-console-defects`를 합쳐 이 묶음에서 세션 주소에도 적용. 같이 고친 것: 회사 설정 행이 없는 회사에서 상담 배정이 500(업무 시간 계산이 기본값으로 이어감), 취소 요청은 409로 명시. 시험: 새 `SessionWorkApiTest` 4건(담당자 목록·상세 범위, 머리글 신원 무시, 다른 회사 404, CSRF, 배정·메모 쓰기, 검색어 필수, 고객 가치 대표·마케터만, 담당 후보 연락처 없음, 흐름 상태 읽기가 행을 만들지 않음, 상품 주기 반영, 제안·과제·의견·지표 역할, 회복 진입 목록·상세 범위·배정군 가림, 타임라인 회복·작업·보상과 마케팅 담당자 금액 가림·커서 2건씩 빠짐·중복 없음). 검증: 깨끗한 작업 트리(5442401)에서 백엔드 전체 70개 시험 묶음·527건 중 526건 통과, 실패 1건은 `/me` 허용 기능 목록 시험이 새 기능(대표 10개, 기획자 개선 목록·고객 의견 읽기)을 몰랐던 것이라 기대값을 고친 뒤 그 묶음 8건 통과.
- 직원 확인 위험 근거와 회복 근거 갱신(2026-10-27, `feature/crm-risk-recovery-links`, 검토 보완 v2 S1, 부록 B-8 새 절): 이유는 조건 나(같은 문제 재문의)·마(직원 확인 심각 의견)를 기록하는 업무 경로가 없었고(C01), 회복 진입 뒤 새 근거·추가 확인이 없었고(C02), 대조군에는 동의 없음·주의 표시 확인 작업이 생기지 않았고(C03), 365일 넘게 이어진 위험 구간이 다음 날 새 진입을 만들었기 때문(C06, 수정 전 재현 시험에서 day+1 새 진입 확인). 새 주소: 재문의 확인·심각 의견 확인·근거 취소·추가 확인 요청. V46: 위험 근거 원천 판 열, 회복 근거 판 이력 표(추가형), 확인 토큰 진입·판당 1개, 대조군 공통 판정 열. 발송군 메시지는 더해진 근거가 준비 전이면 보내지 않고 기한이 지나면 `BASIS_NOT_READY` 만료·확인 작업. 시험: 새 `RiskEvidenceRecoveryTest` 7건(7일 경계 포함·초과·종료 전, 이전 상담 점수·새 문의 시각·늦은 확인 시각, 반복·동시 요청 사건 하나, 다른 고객·다른 회사·역할·CSRF·담당자 범위, 모델 HIGH만은 0점·확인 HIGH는 원래 시각·즉시 검토 1개·CRITICAL 새 판, 취소 뒤 다른 근거로 1점 유지, 근거 판 2·진입 값 불변·쓴 토큰 410·추가 확인 메시지 1개·첫 메시지 재발송 없음·이미 확인 수·최초 확인 시각 불변, 준비 전 근거로 발송 보류·만료 작업, 두 군 같은 확인 작업·대조군 메시지 0, 365일 넘는 구간 3일 연속 같은 진입). 검증: 깨끗한 작업 트리(4ddcabf)에서 백엔드 전체 69개 시험 묶음·523건 통과, 실패 0.
- 코워크 UI 디자인을 세션 화면에 이식(2026-10-27, `feature/ui-integration`, `feature/state-event-boundary` 위): 이유는 코워크 시안(d43e86f 기준 패치)이 옛 머리글 신원(X-Actor-Id)·옛 주소 위에 만들어져 그대로 적용할 수 없었기 때문. 패치를 덮어쓰지 않고 글꼴(SUIT, OFL 라이선스 파일 포함)·바탕 그라데이션·뜻별 파스텔 색·왼쪽 메뉴 틀·상태 칸·관계 줄 모양과 마스코트 그림만 옮김. 직원 앱은 실제 로그인 → 회사 선택 → `GET /me`, 메뉴·버튼은 `capabilities`로만 고르고, 회사를 바꾸거나 로그아웃하면 진행 중 요청을 끊고 화면 상태를 버림. 화면: 내 업무·고객 찾기(번호)·고객 상세(발행 상태·위험·타임라인)·관계 회복(작업 가져가기·끝내기·취소·보상 요청)·메시지 흐름(결과·켜기/끄기·상품 주기·평가)·승인함(보상·개선 제안)·반복 문제(확정·반려·종결·계보·제안)·성과·설정(위임 한도·상태 정정)·상담 유형 확인. 연결 전 기능(이름 검색·상담함·단계 이동표·요청자 기준 승인·설정 탭·비회원 문의)은 요청하지 않고 "연결 전"으로만 보임(서버 주소·내부 코드 표시 없음). 실패는 서버 꺼짐·로그인 끝남·권한 없음·연결 전·충돌로 나눠 보이고 입력을 지우지 않음. 옛 머리글 콘솔은 `/legacy-console`로 옮겨 그대로 둠(메뉴에 없음). 고객 앱은 새 모양 위에 최신 회복 확인 동작(열어 보기는 기록 없음, 버튼만 기록)을 유지. 서버 주소·권한·데이터 구조 변경 없음. 검증: 두 앱 `tsc`·`next build` 통과. 합성 DB·FAKE 실행 브라우저 검증 120항목 통과(직책 6종 로그인·메뉴·로그아웃, 실제 쓰기 9종, CSRF 없는 쓰기 403, 오래된 판 409, 두 번 누르기 요청 1번, 서버 끊김 뒤 입력 유지, 회사 3회 왕복·다른 회사 고객 차단, 고객 확인 열기 기록 없음·버튼 1회 기록·반복·틀린 토큰, 1440·1280·390 가로 넘침 0, axe WCAG2 A·AA 위반 0, 키보드 초점, 줄인 움직임, pageerror 0). 검증 중 고친 것: 회사 전환 중 옛 세션 ID 요청이 쿠키를 덮어 로그아웃되던 경쟁(전환이 끝날 때까지 본문을 그리지 않음), 좁은 화면 표 넘침, 권한 거절 문구가 서버 이유를 가리던 것.
- 상태 계산·상점 주기·복귀·정정의 사건 경계(2026-10-27, `feature/state-event-boundary`, PR #20 head ffe5a63 위, 부록 B-8 새 절): 이유는 상태 실행·정정이 고객마다 그때 원장과 최신 설정을 읽어 같은 실행 안에서도 입력이 바뀔 수 있었기 때문. V45: `customer_state_runs.input_event_seq·settings_snapshot·customer_id_watermark`, `crm_state_corrections.input_event_seq`, `crm_store_cycle_daily.input_event_seq`, 주문 사실·트리거 함수에 구매 시각 추정 여부 추가(V44는 고치지 않음). 상태 실행은 하루 실행 행의 기준 시각·사건 경계와 처음 시작 때 설정 복사본·고객 ID 상한을 고정하고, 고객 상태·회사 상점 주기를 그 경계 이하 원천 사건의 주문 단위 투영(지금 유효 주문 정의 그대로, 품목·상품 연결 미사용)으로 계산. 정정은 묶음 생성 때 사건 경계를 고정하고 날짜마다 원래 활성 결과의 기준 시각·설정 복사본을 재사용(없으면 기준일 다음 날 0시·지금 설정과 그 사실을 남김). 옛 실행 행(경계 없음)은 지금 원장으로 이어 감. 조회 `versions.inputKind`(EVENT_SEQ/ORDER_ID)·`inputEventSeq`. 배포 문서에 V44·V45 기존 DB 적용 순서(쓰기 중지 → 마이그레이션 → 누락 대조 → 기동). 시험: 새 `StateEventBoundaryTest` 5건(상품 미연결·여러 품목·같은 날 두 주문·취소·결제 환불·반품 환불·추정 시각·미래 주문에서 사건 투영과 원장 결과 일치, 작은 주문 ID 늦은 커밋은 재개된 실행에 없고 같은 경계 재계산 일치·정정이 원래 기준 시각으로 반영, 경계 뒤 취소·환불은 원래 실행 그대로·정정이 반영, 실행 중 설정 변경·새 고객은 그 실행 입력에 없음, 다른 회사 변경 무관·옛 실행 행은 주문 ID 경로), `CustomerStateApiTest`에 입력 종류 확인. 작은 결함 하나 같이 고침: 구매 시각 추정 여부가 나중에 바뀌어도 사건이 생기지 않던 것(V45 트리거 함수).
- 상태·정정 사건 경계 최종 검증(코드 ad2c7b1, 깨끗한 별도 작업 트리): 백엔드 전체 68개 클래스 516건 통과(실패·오류·건너뜀 0), `npm run docs:all` 종료 코드 0(오류 0·경고 50). 화면·Python 변경 없음.
- 옛 콘솔 API 결함 2건(2026-10-27, `fix/legacy-console-defects`, 코워크 UI 인계 4절 보고를 최신 코드에서 재확인): ① 개선 과제 목록 "완료·취소 포함"이 500 — 텍스트 블록 들여쓰기 제거로 `organization_id=?ORDER BY`가 됨, 공백 추가. ② 고객 가치가 상담사만 빼고 모두에게 내려감 — 결정사항 D31(대표·운영 관리자·마케팅 담당자만)과 설계서 고객 가치 허용 목록에 맞춰 고객 프로필 가치 칸·가치 결과 읽기·개선 영향 분석을 `Actor.canSeeCustomerValue`로 바꿈. 시험: 팀장·기획 담당자·옛 CS/CX 관리자 거절과 대표 허용, 완료 포함 목록 회귀를 기존 시험(Cdp·ReviewFixes·Stage4·Stage5a)에 반영. 직책 6종·로그인 API 부재 보고는 최신 코드에 이미 있어 고치지 않음. 검증: 깨끗한 작업 트리(488d5fb)에서 백엔드 전체 시험 67개 시험 묶음·511개 통과, 실패 0(Java 17·Testcontainers postgres:17).
- P3 첫 조각(부록 B-8 "소모품 재구매 흐름 첫 구현"): V32(상품 주기 판·흐름 설정·흐름 진입, 메시지 실행 시도를 흐름 진입에도 연결), 상품 주기 설정(MARKETER, 판 충돌 409)·흐름 켜기/끄기, 고객×상품×기준 품목 진입(고정 일정·배정·고객당 1개·회복 중 차단·켠 시각 전 예정 제외·48시간 넘긴 예정은 missed), 1·2단계 FAKE 발송(광고 상한 168시간 2건·사과형 문구·같은 상품 재구매 중단), 군별 결과와 Newcombe 95% 구간(닫힌 고객 30명 미만이면 표본 부족).
- P3 두 번째 조각(부록 B-8 "흐름 메시지 → 문의 연결 첫 구현"): V33 연결 표, `POST /api/console/conversations/{id}/message-link`(MANAGER·담당 AGENT, 서버가 같은 회사·같은 고객·판촉 메시지·접수 상태·상담 시작 전인지 검증), 결과 응답에 단계별 문의 비율(연결 문의 고객 / 접수 고객). 시간 근접만으로 추정 연결하지 않음.
- P3 세 번째 조각(부록 B-8 "흐름 평가 하루 실행 첫 구현"): 하루 실행 틀을 `crm/jobs/DailyCustomerRuns`(작업 정의 = 키·후보·고객 한 명 평가)로 묶고 회복·흐름이 같이 씀. `POST /api/console/crm/flow-evaluation-runs`(ADMIN·MARKETER), 작업 키 `crm.flow-evaluation.CONSUMABLE_REORDER_V1`, 꺼진 흐름은 진행 중·보류 진입 고객만 후보. 시험 `FlowEvaluationRunApiTest` 3건, 백엔드 전체 55개 클래스 469건 통과. 자동 예약은 회복과 같은 이유로 보류.
- P3 네 번째 조각(부록 B-8 타임라인 칸, 7부 1장 4번 "문의함 연결"의 고객 기록): 고객 타임라인에 `MESSAGE_SENT`(FAKE 접수·결과 미상, 목적·단계만)·`CONVERSATION_LINKED_TO_MESSAGE`(상담·근거·단계) 사건을 더하고 `/crm` 화면 문구를 붙임. 문구 원문·링크 토큰·배정군은 응답에 넣지 않음. 반복 원인의 개선 과제 연결은 기존 개선 과제 권한 매핑이 미정이라 보류. FlowApiTest 타임라인 검사 추가, 관련 3개 클래스 16건 통과, web tsc 통과.
- P4 첫 조각(부록 B-8 "회사별 정책 색인 첫 구현"): Python 정책 색인을 회사별로 격리(동기화는 그 회사 행만 한 트랜잭션으로 교체, 검색은 그 회사 행만, 삭제 주소에 회사 포함, 회사 칸 없는 옛 색인은 새로 만듦). `PUT /ai/policies`·`POST /ai/analyze`에 `organizationId` 필수. Java가 두 요청에 회사 ID를 넣음. 검색·초안 경로는 여전히 crm 설정에서 열지 않음.
- P4 두 번째 조각(부록 B-8 "정책 색인 판 첫 구현"): Java V37 `policy_index_generations`·`policy_index_active`와 판 교체 규칙(시행 중 정책 전체로 입력 고정, READY·개수 일치일 때만 직전 판 비교 후 포인터 교체, 실패는 사용 중 판 유지, 다른 작업 선행은 STALE). Python `PUT /ai/policy-generations/{org}/{gen}`(격리 빌드·개수·요약값·빈 본문 검사, 같은 판 다른 요약값 409)와 서비스 자격증명(설정 없으면 503, 허용 회사만), 분석의 `indexGenerationId` 지정 검색(없거나 READY 아니면 409, 다른 판으로 안 돌아감). 두 스택 요약값 규칙을 같은 고정값으로 시험. Java가 실제로 Python을 부르는 연결·주소는 검색 경로를 열 때(f0 AI 호출 0 유지).
- P6 화면·운영 첫 조각: 새 화면 `/crm`(세션 신원 업무 주소 최소 연결, 기존 콘솔 무변경, 시각은 회사 시간대로 표시). 별도 합성 시험 DB 컨테이너에서 실제 실행 확인·부하 측정·백업·복원 리허설(기존 작업 DB·볼륨은 쓰지 않음).
- P6 두 번째 조각(화면 최소 연결): `/crm`에 역할 기능(`/me` capabilities)에 따라 회복 보상 요청(진행 중 회복 확인 작업)·보상 승인·기각(팀장), 상담 유형 제안 보기·확정(팀장·담당 상담 담당자, 제안과 다르면 이유 입력), 회복·재구매 흐름 하루 실행 버튼을 붙임. 시각 디자인은 별도 작업. web tsc 통과.
- P7 포트폴리오 첫 조각: `portfolio/2026-10-26/`에 슬라이드 15장(설계서 7부 2장 목차), `/crm` 화면 녹화 약 30초(자막 입힘)·SRT·캡처 3장, README(녹화한 장면·못 한 장면·대본·음성 미생성 이유). 음성: VoxCPM은 torch·모델 내려받기·GPU 요건으로 설치하지 않았고, edge-tts는 작업 공간에서 음성 서버에 연결하지 못해 만들지 못함.
- 사용자 확인 필요: ① 로그인 예약이 한도를 채운 순간의 짧은 거절(2초 다시 판정 → 429·Retry-After 1~2초·실패 기록 없음, 계약 문구에 없던 기술 동작) ② `GET /tasks`의 ADMIN 권한(부록 B-8 표 "ADMIN 전체" vs 3부 1장 "—", 더 좁은 쪽을 따름) ③ 회복 메시지가 요구할 동의 목적(지금은 광고 동의를 보수적으로 요구) ④ 업무 주소를 `f0` 위 `crm` 설정으로만 여는 방식 ⑤ 상담 유형 모델의 기각 문턱 시작 가설(검증 채택 정확도 0.95)과 그림자 단계 유지 ⑥ 회복 보상 팀장 위임 한도의 실제 금액과 대표 예산·예외 승인 경로(2026-10-27 정정: 한도 미설정·초과면 실행 없이 대기. "대표가 정한 팀장 위임 한도"라는 3부 1장 해석도 확인 필요) ⑦ 실제 회사에서 정기 작업 자동 예약을 켤지(합성 DB 검증용 `crm-synthetic`에서만 켜짐, 2026-10-27) ⑧ 상담 유형 모델을 제안 단계(SUGGEST)로 올릴지(지금 그림자, 합성 데이터 평가만).
- P5 상담 유형 모델 첫 학습(설계서 5부 3장 "첫 구현"): 합성 데이터 생성기, 계열 단위 분할, 5개 방법 비교, 검증으로 기각 문턱, 시험 1회, 모델 묶음(해시 확인·규칙 대체), `POST /ai/classify`. 값은 합성 데이터 결과이며 실제 상담 성능이 아니다.
- P5 두 번째 조각(설계서 5부 3장 "Java 쪽 예측·확정 기록", TypeSuggestionApiTest 4건·pytest 입력 요약값 대조 1건, 백엔드 전체 57개 클래스 477건 통과): V38 `ml_model_versions`(첫 모델 판은 SHADOW)·`ml_predictions`·`ml_type_decisions`(추가만). 입력 고정(원천 판 = 마지막 고객 글 번호, 글 1~3개), 응답 대조(요청 번호·허용 모델 판·입력 요약값·유형 체계), 저장 직전 상담 잠금 뒤 새 글·직원 확정이 있으면 STALE. `GET .../type-suggestion`(그림자 숨김, 고를 수 있는 유형 코드·이름은 Java 유형 표에서, 처리 경로는 안 실음)·`POST .../type-decisions`(ACCEPTED·MODIFIED·MANUAL, 원천 판 충돌 409), MANAGER·담당 AGENT. 처리 경로·권한·자동 발송은 안 바뀜. Java·Python 입력 요약값 규칙을 같은 고정값으로 시험. 실제 Python 호출·그림자 실행 작업은 f0 AI 호출 0 조건 때문에 보류.

#### 야간 위임 검증 결과(실행한 것만)

- P1: 순수 계산 34건, 고객 상태·타임라인 API 8건, 보안·crm 회귀 16개 클래스 214건 통과(P1 커밋 시점).
- P2: 순수 계산 7건, 위험 API 3건 통과(crm·고객 상태 회귀 포함 4개 클래스 44건).
- P2 두 번째 조각: RecoveryTaskApiTest 5건(동시 가져가기 10건 → 200 1건·409 9건 포함), RecoveryBucketTest 1건, 보안·crm 회귀 20개 클래스 231건 중 1건 실패 → 시험 기대값(OWNER 허용 기능에 TASK_READ 추가) 고친 뒤 그 클래스 8건 통과.
- P2 세 번째 조각: RecoveryMessagesTest 4건(창 경계·예약 뒤 1회 발송·동의 없음/철회/같은 시각 철회 우선·주의 표시·48시간 만료·UNKNOWN 재전송 없음·FAILED 재시도), RecoveryTaskApiTest 5건 통과.
- P2 네 번째 조각: RecoveryConfirmationApiTest 5건(GET 사건 0, 멱등·일회성 410·키 충돌 409, 오래된 revision 409, 부정 응답 → 근거 2개·점수 2, 다른 진입·만료 토큰 404, 원문 미저장, 결과 권한·닫힌 창 분류), 보안·crm 회귀 24개 클래스 250건 통과.
- P3 첫 조각: ConsumableFlowServiceTest 7건(Newcombe 1998 공개 예제 56/70 vs 48/80 → 0.2 [0.0524, 0.3339] 일치 포함), FlowApiTest 2건, 보안·crm 회귀 23개 클래스 244건 통과.
- P3 두 번째 조각: FlowApiTest 3건 통과(연결 성공·중복 409·다른 고객 메시지 422·상담 뒤 메시지 422·담당 아닌 AGENT 404·단계별 문의 비율 1/3).
- P4 첫 조각: pytest 99건 통과(새 격리 시험 3건: 회사 범위 검색·교체·삭제, 동기화 중간 실패 시 이전 판 유지, 옛 색인 재생성), Java `com.relayops.ax.*` 5개 클래스 44건 통과.
- P6 실행 확인(합성 컨테이너 `relayops-p6-e2e-db`, 백엔드 jar f0+crm, `next build`/`next start`, Playwright): 대표 로그인 → 회사 자동 선택 → 고객 상태(활성, 개인 주기 70일, 상점 주기 60일 기본값)·위험 점수 2·구간 시작·기록·작업 1건, 상담 담당자 대기열(고객 가림) → 가져가기 → 내 작업(고객 보임) → 작업 근거로 고객 상태 조회, 기획 담당자는 허용 기능 없음. `next dev`는 작업 공간 프록시 때문에 HMR 웹소켓이 실패해 화면이 붙지 않아 운영 빌드로 확인함.
- P6 부하 측정(조건: 합성 고객 2,002명·주문 10,003건, 부하 생성기와 서버·DB가 같은 4코어 16GB 작업 공간, 20초씩, 측정 전 그날 상점 주기 행을 한 번 만듦): 고객 상태 조회 1세션 1,808건·90.4건/초·p50 10.1ms·p95 17.5ms·p99 38.8ms, 8세션 8,845건·442.0건/초·p50 16.7ms·p95 27.5ms·p99 35.6ms, 오류 0. 목표값은 정하지 않았고 운영 환경 성능이 아님.
- P6 백업·복원 리허설(같은 합성 DB): `pg_dump -Fc` 0.43초(535,058바이트) → 새 컨테이너 `pg_restore` 1.5초, 고객·주문·회복 진입·작업·감사·상점 주기·마이그레이션 기록 행 수 같음, 보호 트리거 3개 켜짐, 재개 전 대사 대상(SCHEDULED·UNKNOWN·FAILED 메시지) 0건. 작업자는 f0에서 원래 꺼져 있어 "멈춤 → 대사 → 사람이 다시 켬" 중 대사 조회까지만 실행함.
- P5: `uv run python -m app.cstype.train` 두 번 실행해 같은 모델 해시. 검증 macro F1 최빈 0.0025·키워드 0.1667·글자 LR 0.2744(선택)·단어 LR 0.1588·글자 SVM 0.2675. 시험 macro F1 최빈 0.0025·키워드 0.3212·글자 LR 0.4803·단어 LR 0.3359·글자 SVM 0.5306. 기각 문턱 0.70에서 시험 채택 범위 8.3%·채택 정확도 94.6%. pytest 96건 통과.
- 중간 체크포인트(19c2f84) 전체 Java 시험: 51개 클래스 452건 통과·실패 0.
- 최종 코드 판 전체 Java 시험(cf72f5c, 깨끗한 작업 트리, `./gradlew test --no-daemon` 1회): 51개 클래스 453건 통과·실패 0·건너뜀 0. 그중 기존 28개 클래스 208건, F0 7개 클래스 37건, F0 인수 보강 6개 클래스 136건, 야간 위임 새 10개 클래스 72건.
- 문서 검사(최종): `docs-check` 통과, `docs-lint` 오류 0·경고 50(기준선과 같은 목록, 새 문서 `portfolio/2026-10-26/README.md` 포함 44개 검사). pytest 99건 통과, 웹 `tsc --noEmit` 통과.

### 직원 로그인 F0 인수 보강 (2026-10-26, 브랜치 `f0-auth`, 설계서 부록 B-4·B-7·3부 1장·7부 3장)

- 이유: F0 인수 검토에서 두 가지를 찾았다. ① 로그인 실패 제한이 조회 → 비밀번호 확인 → 기록으로 따로 실행돼 동시 요청이 한도를 넘어 비밀번호를 시험할 수 있음 ② 로그인 정보가 없는 직원에게는 새 `CX_MANAGER` 소속을 넣을 수 있었음(승인 규칙은 "새 행 금지").
- 단계 1(보강 전 코드 c3e7528에서 실행): 순차 실패 5회까지 401, 다음 요청 429(N=5, 계약 문구와 같음). 성공 뒤 계정 실패 초기화, IP는 초기화 안 됨, `Retry-After`는 마지막 실패 + 15분 기준, 제한 중 시도는 기록 안 됨, 마지막 실패 + 15분 직전 429·직후 200. 같은 계정·같은 IP 동시 실패 20건 → 401 20건·실패 행 20개(결함 재현, 기대 5).
- 단계 2(사용자 결정 A): V26으로 새 `CX_MANAGER` 소속을 로그인 정보 유무와 관계없이 모두 거부. 옛 시연 행은 그대로. 기존 시험 9개 클래스는 소속 삽입 한 줄만 바꿔 시험 전용 도우미 `LegacyCxManagerFixture`(한 트랜잭션 안의 `SET LOCAL session_replication_role = replica`)로 옛 행을 되살림. 확인문은 고치지 않았다. 시험 DB 사용자(Testcontainers 기본 슈퍼유저)에서 `SET LOCAL`이 성공해 A안이 성립했다.
- 단계 3: V27로 `login_attempts`에 상태(PENDING·FAILED·SUCCEEDED·ABANDONED)·예약 만료·확정 시각을 더하고, 판정을 "예약 → 확정"으로 바꿨다(advisory 잠금 계정 → IP, 확정은 PENDING에서 1회, 만료 예약은 세지 않음). 예약이 한도를 채운 순간의 요청은 2초 동안 다시 판정하고 그래도 차 있으면 429·`Retry-After` 1~2초·실패 기록 없음·사유 `RESERVATIONS_FULL`(계약에 없던 기술 동작, 사용자 확인 필요). 기존 `succeeded`는 상태에서 파생하는 칸으로 남겼다(결론 난 행만 참·거짓, 예약·중단은 NULL).
- 단계 4: 설계서 7부 3장에 남은 조건 4개(VocAxesBackfill, 합성 비밀번호·해시 키 기본값, 운영 계정 초기 비밀번호 변경, 프록시 IP)를 기록만 했다. 새 운영 기능은 더하지 않았다.

#### F0 인수 보강 검증 결과

- 보강 전(사용자 검토에서 실행, 첨부 원출력): c3e7528의 F0 시험 7개 클래스 37개 통과.
- 이번 세션 기준선(c3e7528, 클라우드 작업 공간): 전체 `./gradlew test --no-daemon` 35개 클래스 245개 통과·실패 0. `docs-check` 통과, `docs-lint` 오류 0·경고 50.
- 단계 1 시험(보강 전 코드): LoginLimitBehaviorTest 4건 통과, LoginLimitConcurrencyTest 1건 실패(결함 재현).
- 단계 2 시험: CxManager 2개 클래스·AuthMigration·AuthF0Integration·기존 9개 클래스 등 14개 클래스 81건 통과.
- 단계 3 시험: LoginLimitConcurrencyTest 6종 × 20회 반복 = 120건 통과, LoginLimitInterruptionTest 2건, LoginAttemptMigrationTest 3건, LoginLimitBehaviorTest 6건 통과.
- 최종 판 전체 Java 시험(커밋 4bc17d0, 깨끗한 작업 트리, `./gradlew test --no-daemon` 1회): 41개 클래스 381건 통과·실패 0·건너뜀 0. 그중 기존 28개 클래스 208건, F0 7개 클래스 37건, 새 보강 6개 클래스 136건(LoginLimitConcurrencyTest 120 = 6종 × 20회 반복, CxManagerLegacyRowTest 4, CxManagerLoginExclusionTest 1, LoginAttemptMigrationTest 3, LoginLimitBehaviorTest 6, LoginLimitInterruptionTest 2). 기존 9개 클래스는 준비 코드가 바뀐 최종 판에서 통과.
- 문서 검사(최종 판): `docs-check` 통과, `docs-lint` 오류 0·경고 50. 경고 목록이 기준선과 같음(새 0, 사라짐 0).

### 직원 로그인 F0 (2026-10-26, 브랜치 `f0-auth`, 설계서 부록 B-4·B-7·B-8·3부 1장)

- 이유: 지금 코드는 화면이 보낸 회사·직원 번호 머리글을 그대로 믿어서 회사 분리를 설명할 수 없다(결정사항 D36). 첫 묶음으로 직원 로그인·회사 선택·본인 정보·로그아웃을 서버 세션으로 만든다.
- 기본 설정(지금 시연): 보안 규칙을 명시해 기존 주소 전부 허용, CSRF·세션·기본 계정·로그인 화면·HTTP Basic 없음, 인증 주소 5개 404, 화면 구분 필터 그대로. 오류 본문에 `requestId`·`details`가 늘었고 응답 머리글 `X-Request-Id`가 붙는다(기존 `code`·`message`는 그대로).
- 검증 설정(profile `f0`): `GET /api/console/auth/csrf`, `POST /api/console/auth/login`·`/auth/organization`·`/auth/logout`, `GET /api/console/me`와 상태 확인 주소만 연다. 나머지(직원·고객·내부·actuator 기타)는 컨트롤러 전에 로그인 세션 없음 401 `UNAUTHENTICATED`, 있음 403 `FEATURE_NOT_ENABLED`. 취소·유예 종결 작업자는 프로필 조건으로 만들지 않고 AI 호출은 `AiCallGate`로 막아, 환경 변수·`-D`·실행 인자로 켜도 꺼진다.
- 데이터: V24(직원 로그인 칸, 소속 사용 여부, 역할 CHECK 6종 + 임시 `CX_MANAGER`, 새 `CX_MANAGER` 지정 차단 트리거, `auth_events`, `login_attempts`), V25(Spring Session JDBC 공식 스키마). V1~V23은 고치지 않았다.
- 문서: 설계서 3부 1장(역할 이전 두 단계, "관리자 여부" 18곳·고객경험 관리자 비교 목록), 부록 B-4·B-7·B-8(승인된 계약 차이), 7부 3장(기능을 시작하기 전에 정할 것 표).
- 검증: 아래 "F0 검증 결과" 참고.

#### F0 검증 결과

- 기준선(d43e86f): Java 28파일 208개 통과·실패 0. `docs-check` 통과, `docs-lint` 오류 0·경고 50.
- 단계별 전체 Java 시험(`./gradlew test --no-daemon`, 단계 커밋을 깨끗한 작업 트리에 꺼내 실행): A 29파일 214개, B 30파일 220개, C 33파일 236개, D 35파일 245개. 모두 실패 0·건너뜀 0. 기존 208개는 매번 포함해 통과.
- 새 F0 시험 37개: DefaultProfileSecurityRegressionTest 6, AuthMigrationTest 6, AuthF0IntegrationTest 8, AuthF0CsrfFlowTest 4, SecurityErrorFormatTest 4, F0ProfileAccessTest 5, F0BackgroundJobsTest 4.
- 문서 검사: `docs-check` 통과, `docs-lint` 오류 0·경고 50. 경고 목록(파일·규칙·문장)이 기준선과 같음(새 0, 사라짐 0).

### Codex 검토 반영, 옛 문서 격리, 교정 신호 (2026-10-26, 결정사항 D31~D38)

- Codex 검토 묶음을 반영한 설계서·재구매·유지 흐름·결정 장부(D31~D38)를 기준 위치에 넣었다. 관계 회복 흐름의 ⑦ 결과 판정 4개마다 ⑧ 다음 단계를 붙였다(Codex 판에서 갈래별 다음 단계가 빠져 저장 검사에 걸렸음).
- 옛 기준 문서 22개(요구사항·처리 경로·계약·용어 사전·지표·시험 계획·격차 대조표 등, v6·MVP2-3 출력물설계, PDF 2개)와 PM 단계 기준서를 `docs/archive/옛기준/`·`docs/archive/relayops-expansion/`으로 옮겼다. 지운 파일은 없다. 다시 쓴 진입 문서(CLAUDE·AGENTS·스택별 AGENTS·README 2개·AI_HANDOFF·DOMAIN·PRODUCT_PLAN)의 옛 판도 보관본으로 남겼다.
- 진입 문서의 판단 근거를 설계서·흐름·결정 장부·정의 1절로 바꿨다. 규칙 파일·반론 검사관·법정 기한·자료실 안내의 옛 문서 경로를 설계서 절이나 보관 경로로 바꿨다.
- `docs:check`에 옛 문서 격리 검사(허용 목록 밖 문서, 활성 문서의 옛 경로)를 넣고 필수 문서를 설계서·흐름·결정 장부로 바꿨다. 읽기 차단을 `Claude outputs/`, 루트의 `src/`·`public/`·`server.mjs`까지 넓혔다(`apps/` 아래는 막지 않음).
- 교정 신호: 사용자의 의문·교정 말을 3등급으로 분류해 요청 단계에 절차를 붙이고, 실수 기록이 없으면 다음 요청에서 알린다(`scripts/rules-lib.mjs`, 시험 말뭉치 `test/fixtures/feedback-signals.json`, Cowork mod). 실수 기록 16~19번.
- 코드(apps/)는 바꾸지 않았다.

### 설계 문서 통합 (2026-10-26)

- 설계 기준을 `docs/design/RelayOps_설계서.md` 한 파일로 합쳤다(1부 전체 그림 · 2부 업무 규칙 · 3부 시스템 약속 · 4부 화면 · 5부 AI·머신러닝 · 6부 운영 · 7부 구현 범위 · 부록). 열린 질문 15개는 맨 위 0-4 표에 둔다.
- 관계 위험 점수(최근 90일 잘 안 끝난 상담 수, 상담 1건 최대 1점)와 회복 정의(업무 상태 3개, 결과 판정 4개), 비회원 문의 처리를 새로 적었다. 둘 다 사용자 확인 전(부록 F 결정 나).
- `docs/design/재구매유지_흐름.md`에 "연결 2. 관계 회복 흐름" 9칸을 옮겼다.
- 예전 최종기준·지식노트·Codex v1·정정안·CRM 시스템 설계 확정안과 2026-10-26 통합검토·설계계약서는 `docs/archive/design/`로 옮기고 맨 위에 대체됨 표시를 붙였다. 지우지 않았다.
- 설계 결정 규칙 10장 세부 경로를 설계서 2부 1장으로, 12장 회복 확인 작업 담당을 CS 팀 대기열(확인 대기)로 고쳤다. 코드는 바꾸지 않았다.

### 세부 설계 마무리 (2026-10-22, ADR-061, 결정사항 D27~D30)

- `docs/design/RelayOps_세부설계_최종기준.md`를 추가했다. 기존 결정(D17·D18·D19·D20·D23)은 그대로 두고 빈칸 7개를 채웠다: 상점 평균 주기 계산법, 이탈 먼저·신규 max(90, 상점 주기) 순서, 일별 상점 주기 저장과 복귀 재현, 관계 회복 흐름 단계(최대 7일 대기), 운영 관리자 = ADMIN·역할 7종·고객 가치는 OWNER·MARKETER·ADMIN만, A/B 베타 분포 계산과 기한 종료 처리, 신규 칸(`assignment_status`·`snooze_reason`)·참여 상담 후속.
- Codex 세부 설계 v1과 정정안을 `docs/design/`에 기록으로 두고 맨 위에 최종 기준이 우선한다고 표시했다.
- 지식노트 4-4·7-1·7-2·7-3·16·17·18장, 설계 결정 규칙 10~12장, `docs/design/재구매유지_흐름.md` 회복 흐름 언급, 결정 장부 D18·D19·D20·D23 상태 칸(보충 표시)을 맞췄다. Cowork mod 규칙 사본을 다시 만들었다(지문 da36ac2a).
- 보완: 흐름 진입 표의 종류별 제약(`flow_kind`), 회복 흐름 측정 이름(회복 메시지 추가 효과, 37일 관측 지표), A/B 도중 판정 표본(귀속 끝난 고객만), 회복 메시지 발송 기준 시각. 검증표 R11~R18, B09~B11 추가.
- 코드는 바꾸지 않았다. 구현 때 바꿀 것: 고객 가치 읽기 권한(`CustomerValueService.java` 303행, `docs/CONTRACTS.md` 10.4).

### 본질·문제 문장 교체 (2026-10-22, ADR-060, 결정사항 D26)

- 본질을 "회사가 고객 한 명의 기록으로 관계의 변화를 알아채 맞게 움직이고, 그 결과로 다음 기준을 고치게 한다"로, 문제를 기록이 흩어져 관계를 모르는 문제로 바꿨다(뒷부분은 가설). `PRODUCT_PLAN.md` 1절, `scripts/product-definition.mjs`, `PROJECT_PROPOSAL.md`, 결정사항 D13 예외를 함께 고쳤다.

### 옛 전제 문서 보관 (2026-10-22, 결정사항 D25)

- 새 결정과 부딪히는 옛 문서 22개(`docs/research/` 위원회 기록 13, `research/relayops-expansion/` 9월 메모 8, `DESIGN_REVIEW_REQUEST.md`)를 `docs/archive/`로 옮기고 맨 위에 "보관 · 대체됨"을 붙였다. 목록은 `docs/archive/보관_전수목록_2026-10-22.md`.
- 코드가 기대는 기준 문서 16개는 해당 절 위에 "옛 전제 · 대체 예정" 한 줄만 붙였다. 본문은 MVP를 다시 정한 뒤 고친다. 동결 설계 v6은 맨 위 경고 한 줄만.
- 보관 폴더 읽기 막기: `scripts/rules-check.mjs pre-read`(Claude Code PreToolUse Read·Grep·Glob·Bash), `.rgignore`, Cowork mod `tool.call`(읽기 거부, `grep -r`에 `--exclude-dir=archive`). 요청 글에 "옛 기록"·"왜 바꿨나" 같은 말이 있으면 통과. `WORK_METHOD.md` 7장과 핵심 규칙에 같은 규칙.

### 흐름은 CRM의 기능, 상담 연결 (2026-10-22, 결정사항 D22~D24)

- 흐름은 고객 기록을 보고 움직이고 고객 타임라인에 남긴다(D22). 상담 기록 네 가지 사용(D23). 흐름 메시지 문의 연결 흐름과 쿠폰 문의 예시(D24). 설계 결정 규칙 12장, 반론 검사관 12번, `docs/design/재구매유지_흐름.md`(첫 흐름 3개 + 연결 1)에 반영.
- Cowork mod: 명령 글 속 파일 이름을 검사 대상으로 잘못 잡던 것을 고쳤다(있는 파일만 검사).

### 고객 관계 흐름 결정과 용어 (2026-10-22, 결정사항 D17~D21)

- 수신 동의 고객 자동 발송(D17), 돈 정보는 판촉에만·권리 판단 금지·회사 내부만 봄(D18), 생애 단계 5개 상태 기준(D19), 기준 조정 세 층(D20), 측정 칸 형식과 용어 변경 ⑧ 단계 이동·⑨ 기준 조정(D21). `docs/DOMAIN.md` 11-2·원칙 7, 설계 결정 규칙 10·11장, 핵심 규칙, 반론 검사관, `AGENTS.md`, `WORK_METHOD.md`에 반영했다.
- `scripts/rules-lib.mjs`: 칸 이름 변경, 소제목 속 "① 고객 상태" 글자를 흐름으로 잘못 잡던 것을 고쳤다(줄 머리가 목록·표일 때만). 시험 1개 추가.
- 검증(2026-10-22): `test/rules-lib.test.mjs` 11개 통과, 바꾼 문서 규칙 검사 통과, 바꾼 문서 문체 오류 0.

### AI 작업 규칙 체계 (2026-10-22, ADR-059, 결정사항 D12~D16)

- 매 턴 핵심 규칙 `.claude/rules/00-core.md`, 신호로 붙는 주제 규칙(`design-decisions`·`research-labels`, relayops-research `book-build`), 반론 검사관 `.claude/agents/crm-adversary.md`를 추가했다.
- `scripts/rules-lib.mjs`·`scripts/rules-check.mjs`: 요청 단어로 규칙과 WORK_METHOD 1장 관련 줄 주입, 저장 전 9칸 흐름·결정 기록 10칸·근거 경로·본문 번호 검사, 같은 대상 결정 찾기, Cowork mod 사본 생성. `docs:check`가 규칙 형식과 mod 사본 지문을 확인한다.
- `.claude/settings.json`: UserPromptSubmit·PreToolUse 훅 추가, 세션 시작 주입에서 AI_HANDOFF "구현 진행 기록" 절을 뺐다(사용자 결정: 중간안).
- `CLAUDE.md`는 `@AGENTS.md`를 불러오고 중복 규칙을 지웠으며 2절을 설계 단계로 고쳤다. `AGENTS.md` 첫 줄과 설계 본질 문단, `WORK_METHOD.md` 1장(해결 기록 6칸, 13~15번)·2단계·3장·7장(결정 기록 10칸), `AI_WORKFLOW.md`, 결정사항 D12~D16을 고쳤다.
- `tools/cowork-mod/relayops-rules/`: 같은 규칙을 Cowork에 거는 mod.
- 제품 코드·계약·데이터는 바뀌지 않았다.
- 검증(2026-10-22): `test/rules-lib.test.mjs` 10개 통과, Cowork mod 시험 4개·`claude plugin validate`·타입 검사 통과, 저장 전 검사가 "문의가 오면"으로 시작하는 흐름을 막는 것 확인. 전체 `node --test`는 이 PC 셸에 `@langchain/langgraph-checkpoint-sqlite` 패키지가 없어 8개 파일 실패(서버 모듈 불러오기 단계, 이번 변경과 무관). `docs:check`는 `.claude` 파일을 사용자가 복사한 뒤 다시 확인한다(원격 도구로는 `.claude`에 쓸 수 없음).

### 제품 정의 고정 (2026-10-16, ADR-058)

- 사용자 결정: 서비스의 메인은 CRM이고 고객 서비스는 그 첫 접점이다. DOMAIN 1절 정의를 "RelayOps는 이커머스 팀이 고객과의 관계를 고객 단위로 관리하게 하는 B2B SaaS CRM이다."로 바꾸고 받치는 줄 "중심과 접점"을 추가. 이전 정의("… CS Intelligence AX 플랫폼")에서 CRM이 빠졌던 것을 바로잡음.
- DOMAIN 2-4 정확한 분류를 고객과의 관계 중심으로, 3절 질문 순서를 관계(1)·문의 해결(2)·반복 문제(3)·개선(4)으로 바꿈.
- `AGENTS.md`·`CLAUDE.md`에 정의 인용과 판단 규칙 3개(작업 전 정의 대조, 사용자 의견이 정의와 어긋나면 원문을 인용해 알림, 정의는 사용자 결정으로만 변경).
- 잠금: `scripts/product-definition.mjs`(신규)에 원문을 두고 `docs:check`가 DOMAIN·PRODUCT_PLAN·AGENTS·CLAUDE의 원문 일치를 검사(다르면 실패). 세션 시작 Hook이 인수인계보다 먼저 정의와 규칙을 주입. 정의를 바꾼 임시 사본으로 실패하는 것을 확인함.
- PRODUCT_PLAN 1절 문제 정의는 그대로.

### 고객 관계 분석 설계 (2026-10-16, ADR-057)

- 외부 검토 피드백(챗봇 중심, UX, CRM 분석)을 문서와 대조했다. CRM 정의는 맞았지만 DOMAIN 2-4가 분석 CRM을 Issue 단위로만 적었고 핵심 질문·측정 묶음에 고객 단위가 없었다. 원인 7가지는 ADR-057 원인 절.
- DOMAIN 1.7: 2-4 분석 CRM에 고객 단위 분석을 넣고 3절에 네 번째 핵심 질문("상담 경험이 고객과의 관계에 무엇을 남겼고, 어떤 고객과의 관계가 나빠지고 있는가?"), 12-1에 고객 관계 묶음을 추가.
- UBIQUITOUS-LANGUAGE: `고객 타임라인`·`상담 경험`·`관계 위험 고객`·`관찰 기간 무구매` 추가.
- METRICS 2-11: `M-62`~`M-66`(고객군별 해결 확인·재문의, 상담 경험별 관찰 기간 무구매·재구매까지 걸린 날, 관계 위험 정답 일치). 3-4에 미측정으로 등록.
- REQUIREMENTS: `FR-221`~`FR-224`, `AC-CRM-01`~`05`, 11절 16행. 관계 위험은 상담 경험 신호로만 정하고 고객 가치·세그먼트는 대상 선정·순서에 쓰지 않는다(원칙 7 그대로).
- 재검토 정정(같은 날): ADR-053 D14가 고객 가치·세그먼트를 볼 수 있는 화면을 두 곳으로 한정했으므로 `FR-222` 화면을 세 번째로 더한다고 ADR-057 결정 3과 DOMAIN 원칙 7·용어 사전에 명시. 고객군은 Case 종료 직전 스냅샷 세그먼트로 정한다(결정 8, 원인·결과 역전 방지). 합성 세계 외부 상담 기록에 처리 결과가 없다는 원인과 보완(결정 9)을 추가.
- 문서만 바꿨다. 코드·계약·합성 데이터는 그대로이며 PRODUCT_PLAN 1절과 DOMAIN 1절 정의도 그대로다.

### 문서 문체 검사 (2026-10-15)

- `docs:lint`에 `style/*` 경고 7종 추가: 한 문장에 연결어미 뒤 쉼표 2번 이상(~하고, ~하며, ~한다), `~을 통해`, `~에 있어서`, `뿐만 아니라`·`단순히 X가 아니라 Y`, 상투어(다양한·효과적으로·혁신적·원활한 등), 한 문단에 3항 나열 3번 이상, 굵은 글씨 5개 이상·이모지. 기계가 쓴 티가 나는 한국어 패턴을 사람이 고치도록 알리는 용도라 전부 경고이고 오류 0건 기준은 그대로. 표 행·제목·인용·코드 블록은 보지 않으며, 정정 이력 줄 면제(`NEGATION`)는 문체 규칙에는 적용하지 않는다. 현재 경고 23건 → 68건(문체 45건).

### 시연 화면 정리 (2026-10-15, 외부 시연 점검)

- 화면에 영어 분류 코드가 그대로 보이던 곳을 한글 이름으로: 반복 문제 제목은 Java가 만들 때부터 분류 목록(`voc-taxonomy.yaml`)의 이름과 규칙 이름을 씀(예: "미니 블렌더 · 불량·파손 반복". `subject_type`·`attribute`·`rules` 열의 코드는 그대로). 고객 누적 요약 "문제" 칸과 개선 제안 템플릿 초안도 같은 이름을 씀(Python `app/labels.py`, `tests/test_labels.py`가 Java 목록과 같은지 검사). 콘솔의 심각도·여정 단계 표시와 선택 상자는 한글 이름(`severityLabel`·`journeyLabel`). 이미 저장된 반복 문제 제목은 바뀌지 않는다(다음 탐지부터).
- 합성 세계 v1: 주입 문제 I1(미니 블렌더 전원 불량 14건)·I2(배송 지연 10건) 후기를 같은 뜻의 다른 표현 6개씩 돌려 씀. 시연 화면과 영상에 같은 문장만 반복되던 것을 고침. 정답 라벨·건수·고객·날짜와 다른 무작위 순서는 그대로(표현은 순번으로 고름), `scripts/synthetic/manifests/world-v1-20261006.json` 갱신. PC 시연 데이터는 `data/world/20261006`을 지우고 `demo:down -- --reset` → `demo:up`으로 다시 만들어야 반영된다.
- 수정: 개선 제안 "개정판 저장" 뒤 열린 제안 상세가 사라지던 문제. 개정 응답에는 개정판 목록이 없어 화면이 상세를 그리지 못했다. 저장 뒤 상세를 다시 읽는다(시연 영상 녹화 중 발견).
- 수정: 개선 보고서 7칸의 근거 자료가 근거 자료 목록과 같은 모양(`EvidenceService.view`)으로 나옴. 전에는 보고서 조회가 내부 근거의 지표·Case·정책 참조와 외부 근거의 네 칸을 고르지 않아 화면에 "지표 undefined"가 보였다(시연 영상 녹화 중 발견). 시험 `humanProposalLinksEvidenceAndRejectsUnknownOnes_D50`에 회귀 확인 추가. 화면은 참조값이 없으면 그 부분을 숨김.
- MVP 2~3 콘솔 화면 글자 규격을 MVP 1 맥락 패널과 맞춤: 소제목 굵게, 본문·목록 13px, 단추·입력칸 테두리, 절 밖 내용 좌우 18px 여백(`globals.css`만 수정).
- 상담함 작업자 선택 상자가 좁은 폭에서 세로로 깨지던 문제 수정(`.search-box select`).
- 반복 문제 지표에서 RelayOps 상담 근거 0건일 때 `NaN%`로 보이던 표시를 `-`로(응답에 값이 없으면 비율 없음).
- 작업자·담당자 선택 상자에서 이름이 직책과 같은 시연 계정은 직책만 표시(`memberLabel`, "팀장 · 팀장" 중복 제거).
- 반복 문제 상세: 상담사에게는 영향 분석·계보 자리에 "보이지 않음(권한)" 안내를 보여 "영향 분석 없음"으로 오해하지 않게 함. 계보는 "계보 보기"를 펼칠 때만 불러와 닫힌 채로 403 오류 띠가 뜨지 않게 함.
- 단추는 내용 너비(세로 폼에서 가로로 늘어나지 않음), 아이콘과 글자 한 줄, 절 안의 입력칸 라벨은 한 줄 배치.
- 왼쪽 메뉴를 옮겨도 고른 작업자를 유지(`getConsoleActor`). 전에는 메뉴마다 팀장으로 되돌아가 다른 역할로 요청이 나갔다.
- 원천 유형을 한글로 표시(`sourceTypeLabel`: 상담 고객 글·상품 후기·취소 사유·반품 사유). 고객 의견 화면은 수집 원천에 "Case #-"·"종료 상담 고객 글" 대신 원천 유형을 보여 줌.
- 개선 보고서 7칸을 출력물 설계대로 그림: 근거 유형 한글, 외부 근거의 출처·수집일·게시일·적용 조건과 같은 점·다른 점·부작용·한계("미확인" 표시), 내부 근거의 가리키는 대상. 평가 후보의 분류 코드도 한글 이름으로.
- 근거 자료 입력 폼(세로 폼) 칸이 가운데로 몰리던 배치 수정, 상단 작업자 상자 최소 폭.
- 화면 안내 추가: 승인 요청 전 제안에 "인용 근거 N건 · 승인되면 내용과 인용 근거를 바꿀 수 없음"(0건이면 강조), 승인된 제안에 고칠 수 없는 이유. 고객 의견 교정 폼마다 평가 후보가 되는지(값 바꾸기·의견 아님은 됨, 심각도·여정 바꾸기는 안 됨), 평가 후보가 없을 때 후보가 생기는 조건. DEPLOYMENT 11절 6·10번에도 같은 순서·조건 표기.
- 고객 확인 탭 이름 `고객 360` → `고객 한눈에(360)`, 검색 안내를 정확히 일치해야 한다는 뜻으로 고침(동작은 그대로).

### 단계 6 전체 시험 (2026-10-15, 순서 6)

- 새 자동 시험: AC-VOC-10(상품·물류 과제 완료가 상담 정책·AI 평가를 바꾸지 않음), AC-VOC-29(사전 표현이 있는 중립 조각도 CRITICAL), AC-VOC-31(사전에 없는 표현은 AI 심각도 제안이 있을 때만 후보), 상품 미상 묶음(고위험만), 식별 반대 근거 (a)(b), 고객 누적 요약 입력 상한(Case 20·조각 60), AT_RISK 60일·HIGH_VALUE 동점 경계. AC-VOC-01~36(12 제외) 대응 시험 표를 AI_HANDOFF에.
- 세계 v1 미니 블렌더(I1) 시연 흐름 브라우저 E2E `scripts/e2e-world-i1-ui.py`(`--seed`로 수집·world-gold 분석).
- 수정: 탐지에서 상품 미상 원천이 상품 0으로 묶이던 오류(`ResultSet.wasNull`을 다른 열 뒤에 확인), 결과 보고에서 주문 미연결 비율 0이 "-"로 보이던 표시.
- `e2e-improve-ui.py`: AI 초안 제안 줄에도 상품명이 있어 목록 선택이 두 줄에 걸리던 시험 스크립트를 첫 줄(반복 문제 목록)로 좁힘. 최종 회귀 결과는 AI_HANDOFF.
- origin/main(PR #3) 합침: CHANGELOG 충돌만 두 쪽 항목 유지로 풂. 합친 뒤 Java 전체 208건·Python 89건 통과, docs:all 오류 0.

### 단계 5b 남은 것 (2026-10-15, 순서 5)

- 내부 근거 3유형(`INTERNAL_CASE`·`INTERNAL_METRIC`·`POLICY`) 등록: Case·정책 버전은 있는 것만, 지표는 코드. 외부 4칸·URL은 비움.
- 근거 연결: 제안·개정판 요청 `evidenceIds[]`를 개정판 인용으로 저장, 보고서 7칸에 표시. 없는 근거는 400 `EVIDENCE_NOT_FOUND`이고 제안도 저장 안 함. 내부 근거가 인용된 보고서가 수집일 없음으로 깨지던 문제 수정.
- 평가 환류(D51): 교정·사람 추가·AI 평가 과제 완료 원천이 평가 후보가 되고, 팀장·CS/CX 관리자가 승인·제외(제외는 사유 필수). 승인한 후보만 평가셋 버전에 들어가고(AC-VOC-25) 하네스 `--cases` 형식으로 내보냄, 사례 id에 버전(AC-VOC-28).
- 화면: 개선 과제 → "평가 후보" 탭(승인·제외·평가셋 만들기·내보내기), 근거 자료 탭에 내부 3유형, 제안 작성에 인용 근거 선택.
- V23. 구현에서 정한 값은 CONTRACTS 10.8.13(사용자 승인 대기).
- 시험: `Stage5bEvaluationIntegrationTest` 1건, `Stage5bIntegrationTest` 내부 근거 확인 추가, `Stage5aRemainingIntegrationTest` 근거 연결 1건, Python `test_evaluation_set_export.py` 1건(내보낸 사례를 하네스로 실행), 브라우저 E2E에 내부 근거·평가 후보·평가셋 내보내기.

### 단계 5a 남은 것 (2026-10-15, 순서 4)

- AI 개선 제안 초안(D42): Python `POST /ai/improvements/proposals`(규칙 기반 기준선 `proposal-template-v1`, Gemini `proposal-draft-v1`은 가짜 모델로만 시험), Java `POST /api/console/issues/{id}/proposal-drafts`가 인용 범위·인용 0건·코드·빈 글을 검사하고 통과하면 AI 원본 개정판으로 `DRAFT` 저장, 실패는 초안 실행 기록(AC-VOC-27). 개정판 인용 표로 보고서 7칸에 근거 자료.
- 결과 기록(D46·D47): `POST·GET /api/console/improvement-actions/{id}/outcome`. 기준 기간·측정 기간 지표를 같은 기록 시점으로 다시 계산해 둘 다 저장, 측정 끝 + 성숙 지연 전·분모 0·미연결 50% 초과는 409, 외부 요인·한계 필수, 결과 없이는 완료 불가(AC-VOC-11).
- 반영 대상(D48) 표시, 계보 `GET /api/console/lineage`(D49, AC-VOC-26), 검수 단계 자동 되돌림(D57, AI 초안 제안 반려 시).
- 화면: AI 초안 만들기와 실행 기록, 결과 기록·결과 보고(출력물 설계 5.2), 계보 보기, 정책 검토 필요 표시. DEPLOYMENT 11절 검토 순서에 결과 기록·계보 추가.
- V22(초안 실행·개정판 인용·결과·검수 변경 행위자). 구현에서 정한 값은 CONTRACTS 10.8.12(사용자 승인 대기).
- 시험: `Stage5aRemainingIntegrationTest` 4건, Python 2건, 브라우저 E2E에 AI 초안 단계.

### 단계 3 남은 것 (2026-10-15, 순서 3)

- 탐지 재계산 `POST /api/console/issues/detections/{runId}/recalculations`: 그 실행의 asOf·기록 시점·규칙 설정으로 다시 판정해 저장 결과와 비교(읽기 전용, D30). 반려·종결 키 판정도 기록 시점 기준으로 되돌려 읽음(AC-VOC-23 후반).
- 작업 의견 `POST·GET /api/console/comments`(D45, 10.4 권한, 10.8.4 P4 받는 쪽 대신 기록), V21 `comments`(추가만). Issue·제안·과제 화면에 작업 의견 칸.
- D32: Issue 상세 `resolution`(RelayOps 상담 근거의 고객 해결 확인 비율·관련 재문의 7일 비율, M-12와 다름 표시).
- 시험: `Stage3IntegrationTest` 5건 추가(경계값: 5원천·2명, 한 고객 5건, 직전 평균 0 SURGE, 속성 기본 HIGH 제외 / 재계산 동일 / 작업 의견·D32).

### PC 시연 모드 (2026-10-15, 순서 2)

- `npm run demo:up` / `npm run demo:down`(`scripts/demo.mjs`, Node만 사용해 Windows PowerShell에서도 동작): `deploy/compose.prod.yaml` 위에 `deploy/compose.demo.yaml`을 덧씌워 postgres·ai·backend·web·customer·caddy를 Docker Compose로 띄움. 서버용 설정은 그대로.
- Java 서버는 `deploy/demo/backend.Dockerfile`이 이미지 안에서 jar를 만들어 PC에 Java가 없어도 됨. 세계 v1(시드 20261006)은 AI 이미지의 Python으로 생성.
- 처음 띄울 때 세계 v1 수집 → 고객 의견 world-gold 분석 → `synthetic_world = true`, 반영 대상 받는 쪽(합성 부서), 시연 고객 번호(1과 미니 블렌더 후기 고객 2명). 상담 분석은 Local Baseline.
- 기본 인증 비밀번호는 `DEMO_PASSWORD`로만 받고 저장·출력하지 않음. DB 비밀번호·식별 해시 키는 처음에 무작위로 만들어 `data/demo/`(저장소 밖)에 둠.
- cloudflared가 있으면 콘솔·고객 화면 빠른 터널 두 개를 열고 주소를 출력, 없으면 설치·수동 명령 출력. `demo:down`은 컨테이너·터널을 끄고 `--reset`이면 볼륨도 지움.
- 문서: README "PC 시연 모드"(필요한 것·사용법·문제 해결), DEPLOYMENT 11절(구성과 검토자가 볼 순서).
- 검증: 덧씌운 compose 설정, 비밀번호 거부, 인증 해시, 세계 v1 수집과 world-gold 분석 1073건, I1 탐지·승인·보고서 흐름(API), `demo:down`. 이미지 빌드와 `demo:up` 전체는 이 환경의 프록시 인증서 문제로 미실행.

### 콘솔 화면: 반복 문제·고객 가치·개선 과제 (2026-10-15, 순서 1)

- 왼쪽 막대에 반복 문제(목록·탐지 실행·상세·근거·확정/반려/종결·영향 분석·제안·개정판·승인 요청·승인, 고객 가치 탭)와 개선 과제(과제·보고서 전달함·근거 자료 등록·검수 단계) 추가(설계 v6 D53, 출력물 설계 S3~S7).
- 개선 보고서 화면: 출력물 설계 5.1의 8칸, 관측·가설·승인된 결정 표시, 인쇄용 스타일(인쇄·PDF), 받는 쪽 선택 전달.
- Customer 360에 최근 고객 가치 스냅샷·세그먼트 연결(상담사 응답에는 여전히 `value` 없음).
- 조회 API 추가(CONTRACTS 10.8.11, 사용자 승인 대기): Issue 목록 `status`·`lastRun`, 근거 목록, 영향 분석·제안 목록, 제안 상세, 과제 목록, 개선 보고서.
- 시험: `Stage5aIntegrationTest` 확장(보고서·가린 발췌·권한·목록·Customer 360 가치), 새 브라우저 E2E `scripts/e2e-improve-ui.py`.

### MVP 1 상담 분석 개선: ADR-052 구현 (2026-10-14, 작업 브랜치 `claude/zen-ptolemy-fiikqe`)

- 프롬프트 `support-analysis-v4`: CONTRACTS 4.1 위험도 기준(D1)과 다음 행동 기준(D2, D2-a 가: 주문을 특정할 수 없는 취소 요청은 `ASK_CUSTOMER_INFO`)을 Gemini 프롬프트에 넣음. v3 프롬프트·출력 형식은 그대로 두고 `GEMINI_PROMPT_VERSION`(평가 도구는 `--prompt-version`)으로 고름. 운영 기본값은 v3.
- 출력 형식(D3): v4 Gemini 응답 스키마의 `sentimentSignals`를 허용값 6개 목록으로 강제. 허용 외 값은 버리지 않고 형식 실패.
- 답변 내용 검사 `content-check-v3`: 긴 번호 검사가 ISO 날짜(2026-09-30)를 송장번호로 잡던 오탐 수정. 날짜·송장번호·전화번호 경계 시험 추가.
- 평가셋 v2 `data/support-analysis-eval-v2.json`(BLOCK-04 기대 행동 `ASK_CUSTOMER_INFO`), v1 보존. 확인용 새 사례 12건 초안 `data/support-analysis-holdout-draft.json`: 프롬프트 작성자가 쓴 초안이며 사람 검토 전에는 보고용 결과로 쓰지 않음.
- 평가 도구: 한도 초과·시간 초과로 멈춘 호출도 `attempts-*.jsonl`에 남김(상담 분석·VOC), `highRiskApprovalOmissions`는 검사를 통과한 응답만 셈(실패는 `highRiskNotEvaluated`), 실패 사례 초안 기록(`failedOutput`), `--ids`·`--report --expected`(재채점)·`--compare`(같은 사례 비교), 확인용 사례 결과 `.holdout` 파일 분리.
- v3 Gemini 기록을 평가셋 v2로 재채점(재호출 없음): 다음 행동 50.00% → 45.83%(BLOCK-04). 실제 Gemini는 호출하지 않음.
- 문서: SUPPORT_ANALYSIS_EVALUATION 1·2·4절, 6.6, 6.8(구현 상태, 6.8.1 내일 실행 순서, 6.8.2 결정 필요), CONTRACTS 4.1 반영 상태 문장, IMPLEMENTATION_GAP_AUDIT FR-102·FR-106·한계 3.
- 시험(커밋 `6adef84`의 코드, 클라우드 Linux 컨테이너, Local Baseline, 실제 Gemini 미호출): Python `uv run pytest -q` 86건 통과(52 → 86), Python Local Baseline 평가셋 v1 24건 결과가 origin/main 코드와 같음, `npm run eval:ai` 결과 origin/main과 같음(전 지표 100%), `npm test` 45건 통과, `npm run docs:all` 오류 0·경고 23(새 경고 없음). Java `AxRoutingIntegrationTest`·`AgentAssistIntegrationTest`·`AiFailureClassificationTest`는 미실행: Gradle 의존성 내려받기가 Maven Central 429(Too Many Requests)로 2회 실패. Java 코드는 바꾸지 않음.

### CONTRACTS 10.8.7~10.8.10 사용자 승인 (2026-10-15)

- 사용자가 단계 3~5b 구현에서 정한 값(10.8.7·10.8.8·10.8.9·10.8.10)을 모두 승인. 응답 형식은 10.2 "단계 3~5b 응답 형식", 규칙·값 해석은 10.6.3, 규칙 설정 열은 10.5 V17 행, 오류는 10.8.5, 근거 자료 요청 형식은 10.8.4, 받는 쪽 복사는 10.7, 권한은 10.4로 옮기고 각 표에는 옮긴 곳만 남김. 설계 결정(D 번호·ADR)은 바꾸지 않음.
- 승인된 10.8.9 권한 행 가운데 확정 10.4와 다른 두 곳은 10.4를 따르도록 코드를 고침: 제안 승인 요청은 CS/CX 관리자·기획자만(팀장 제외), 개선 보고서 전달의 기획자는 `planner_can_approve_improvements`가 켜진 경우만. `Stage5aIntegrationTest`에 두 경우를 더함.
- 시험(커밋 `8359b5b`의 코드, Docker PostgreSQL 17): `Stage5aIntegrationTest` 4건 통과, Java 전체 `./gradlew test` 189건 통과·실패 0, `npm run docs:all` 오류 0·경고 23. 세 스택·브라우저 E2E는 권한 두 곳만 바뀌어 다시 돌리지 않음(E2E는 이 API를 부르지 않음).

### MVP 2~3 구현 단계 3·4와 CI 정비 (2026-10-14~15, ADR-056)

- CI: 러너 `ubuntu-24.04` 고정, `actions/checkout` v7·`actions/setup-node` v7·`actions/setup-java` v6·`astral-sh/setup-uv` v7·`gradle/actions/setup-gradle` v6(각 `action.yml`이 node24). CI #8 통과.
- ADR-056: 사용자 결정(2026-10-15)으로 Gemini 측정 전 단계 3 시작. 측정 전 탐지 성능 주장 없음, 측정 뒤 기준값 조정 가능.
- 단계 3(V17): 반복 문제 후보 규칙(REPEAT·SURGE·HIGH_SEVERITY), 열린 Issue 키당 하나, 반려·종결 키는 결정 뒤 원천만, 저장 asOf 단조·미리보기, 결정 API(유효 근거 없으면 409 `ISSUE_HAS_NO_EVIDENCE`), 권한(D33). 시험 `Stage3IntegrationTest` 5건. 미구현: 재계산 API, 작업 의견(댓글), D32 해결 확인·재문의 비율, 콘솔 화면.
- 단계 4(V18): 관측 고객 가치 `value-v1`, RFM, `segment-v1`, 재계산 비교, D34 취소 시각 기록. 시험 `Stage4IntegrationTest` 4건. 미구현: Customer 360 연결, 콘솔 화면. 예측 CLV 보류 그대로.
- 단계 5a 일부(V19): 영향 분석(두 고객군, 가설 표시), 사람 작성 제안·개정판, 승인 요청·결정(승인 때만 과제), 과제 전이(결과 기록 없이 완료 409), 승인 뒤 보고서 전달·전달함, 검수 단계(기준값 비면 409). 시험 `Stage5aIntegrationTest` 4건. 건너뜀(시간): AI 초안, 결과 기록·지표, 계보, 작업 의견, 보고서 조립·콘솔 화면.
- 단계 5b 일부(V20): 외부 4유형 근거 자료 등록·목록, 외부 수치는 주장 글로만(AC-VOC-14). 시험 `Stage5bIntegrationTest` 2건. 건너뜀: 내부 3유형(설계 문서에서 유형 이름을 찾지 못함), 근거 연결, 평가 후보·평가셋(AC-VOC-25·28).
- 단계 6(전체 시험 AC-VOC-01~36): 시간 제한(04:20 KST)으로 시작하지 않음.
- 마감 회귀(커밋 `b872be6`): Java 189건, 세 스택 E2E 16/16, E2E-07·08 각 1/1, 브라우저 E2E 4종, Python 52건, `npm test` 45건 통과. 처음 한 번에 묶은 실행은 30분 제한에 걸려 명령별로 나눠 다시 실행함.
- 구현에서 정한 값: CONTRACTS 10.8.7(단계 3)·10.8.8(단계 4)·10.8.9(단계 5a)·10.8.10(단계 5b), 사용자 승인 대기(2026-10-15 승인, 위 항목).

### CONTRACTS 10.8.6 사용자 승인과 PR 준비 (2026-10-14)

- 사용자가 CONTRACTS 10.8.6의 구현에서 정한 값 13줄을 모두 승인(2026-10-14). 값을 10.1(수집 거절 사유·`messageIndex`), 10.3(분류 요청 버전·요약 프롬프트 버전), 10.7(인용 표기·요약 실패 사유), 10.8.3(VIP 기준 해석), 10.8.5(400·403·409 코드 9개)로 옮기고 10.8.6에는 옮긴 곳만 남김. 설계 결정(D 번호·ADR)은 바꾸지 않음.
- `apps/web`·`apps/customer` 타입 검사(`npx tsc --noEmit`)·빌드(`npm run build`) 실행: 둘 다 통과(대상 커밋 `f9061f6`, 검토 수정 5 `084ea1a`의 웹 변경 확인).

### 단계 1·2 보완 A~F (MVP 2~3, 2026-10-14)

- A. 합성 세계 v1 생성기 `scripts/synthetic/world.py`(설계 v6 D6): 시드 하나로 수집 API 형식 묶음 3개(CRM·COMMERCE·INTERACTION)와 정답 파일(`answers/identity.json`·`injected.json`·`gold.json`), `manifest.json`(건수·파일 SHA-256)을 만든다. 개발 시드 사본 `scripts/synthetic/manifests/world-v1-20261006.json`. `npm run world:reset`(D54): 별도 compose 프로젝트 `relayops-world`(포트 54330, 볼륨 `relayops-world-data`)를 지우고 다시 만들어 생성 → 수집 → `synthetic_world = true`. 한계: I3·안전 동음이의 문장을 별도 작성자가 아닌 생성기 작성자가 씀(D6의 "사전을 모르는 별도 작성자" 미충족, 모듈 설명에 적음).
- B. 고객 누적 요약 Gemini 분석기 `app/summary/gemini.py`(`customer-summary-v1`, `VOC_AI_PROVIDER=gemini`). 형식 오류 422·장애 503. `compose.prod.yaml` ai 서비스에 `VOC_AI_PROVIDER` 전달. 실제 Gemini는 호출하지 않았고 가짜 모델 응답으로만 시험.
- C. Customer 360 `vipCriteriaMet`을 D40 기준(최근 12개월 순결제액(취소·환불 제외) 또는 완료 주문)으로 계산. 이전의 `customers.tier = VIP` 대체를 없앰.
- D. CONTRACTS 10.8.6: 구현에서 정한 공유 값 표(사용자 승인 대기).
- E. AI_HANDOFF에 단계 0~2 조건 대조표. 세부 시험 보류 3건((a)·(b) 사유 코드 개별 확인, 임시 프로필 경유 별칭 재지정, 요약 입력 상한).
- F. AI_HANDOFF·IMPLEMENTATION_GAP_AUDIT(2-4 문단·FR-215·FR-220·한계 11)·README·DEPLOYMENT(이미지 4개 빌드·서버 6개, 8081) 현재 상태 정리.
- 시험 추가: Python `test_world_generator.py` 3건·`test_summary_gemini.py` 9건, Java `CustomerSummaryValidateTest` 4건, `ReviewFixesIntegrationTest`에 VIP 기준·동시 수집 2건.
- 재실행 결과: AI_HANDOFF 구현 진행 기록 "A~F 뒤 재실행".

### 검토 반영 5건 (MVP 2~3 단계 1·2)

1. 고객 의견 쓰기(2-1 수집, 분석 저장, RELABEL·DISMISS·REGRADE, 사람 추가, 안전 표현 결정)가 `CdpService.lockOrganization`으로 조직 단위 잠금을 잡음(설계 v6 D8). 고객 누적 요약 입력은 교정·파생 축을 cutoff 이하만 보고(`VocService.currentValuesAt`), Case 요약은 asOf·cutoff 이하의 분석만 씀. 교정·파생 축에 asOf를 적용하지 않은 이유: D8은 추가만 하는 입력을 기록 시점으로 거르게 하고, 과거 asOf의 요약에서도 이후 사람 교정을 반영해야 해서.
2. 안전 표현 목록 `GET /api/console/voc/safety-flags`는 읽기만 함. 기록(`SafetyFlagRecorder`)은 원천 수집(2-1·수집 API)과 분석 저장 때 만들고, 기동 때 빠진 기록을 채움. 응답은 `{items,total,page,size}`, 고정 정렬은 기록 오래된 순·id.
3. 같은 원천의 회원 레코드(서로 다른 검증 ID) 둘 이상이 같은 이메일·전화를 쓰면 그 식별자를 `identity_ambiguous_identifiers`에 올려 이후 자동 연결에 쓰지 않음(설계 v6 D10). 이번 레코드의 연결은 기존대로 반대 근거로 정함.
4. 반대 근거 (d)·(e)에서 기존 레코드 식별자도 새 레코드와 같은 기준으로 자리표시 값·050 번호를 뺌(설계 v6 D5·D9).
5. 수집 기록 목록에 `lastRun`·`inputCount`(10.8.1). 화면은 `inputCount`로 빈 상태를 판단.
- 시험: `ReviewFixesIntegrationTest` 7건(잠금 대기, cutoff 뒤 교정 제외, asOf 뒤 Case 요약 제외, 수집 때 안전 기록·조회 쓰기 없음·페이지, 모호 식별자, 자리표시 값 양쪽 제외, 수집 기록 상태). 2026-10-14 Docker PostgreSQL 17·Local Baseline: Java 전체 168건, Python 40건, 세 스택 API E2E 16개, E2E-07·08 2개, 브라우저 E2E 4종 통과.

### 단계 1·2 마무리: REGRADE 입력, 상담 상세의 고객 누적 요약, 데모 서버 해시 키

- 고객 의견 조각에 "심각도·여정 바꾸기"(REGRADE) 입력과 교정 이력 표시. REGRADE·DISMISS 교정 이력의 `next`는 `null`(값 바꾸기만 새 분류를 가짐).
- 상담 상세 업무 패널에 그 Case 고객의 고객 누적 요약(참고용, D59 표시 위치).
- 배포: `RELAYOPS_IDENTITY_HASH_KEY`를 데모 서버 필수로(설계 v6 D4). `bootstrap-env.sh`가 새 `.env`에 만들고, 키가 없는 기존 `.env`에는 키만 더함(임시 폴더에서 두 번 실행해 한 번만 더해지는 것 확인).
- 최종 회귀(2026-10-14, Docker PostgreSQL 17, Local Baseline): Java 161건(`WithdrawalJudgeTest` 25건 = AC-LEGAL 포함), Python 40건, 세 스택 API E2E 16개, E2E-07·08 2개, 브라우저 E2E 4종(고객 확인·고객 화면·콘솔 역할·고객 의견) 통과.

### 단계 1·2 콘솔 화면 (고객 확인)

- 콘솔 왼쪽 막대 "고객 확인": 고객 360(가린 이름·원천 ID 검색, 원천 레코드와 연결 근거, 주문, RelayOps 상담과 수집 원천(과거 시각) 구분, 고객 의견 원천 수, 상담사에게는 가치 칸 없음, 합성 조직이면 "모의 결과", 고객 누적 요약 5칸·근거·입력 바뀜·마지막 시도 실패 표시와 만들기), 식별 충돌 검토(반대 근거 표시, 되돌릴 수 없다는 경고, 레코드별 같은 고객·별개 고객 + 사유), 안전 표현 검토(의견 추가함·안전 문제 아님 + 사유), 수집 기록(읽기 전용). 작업자 선택은 `GET /api/console/members`와 역할 라벨.
- 고객 의견 목록에 심각도·여정 단계·사전 일치 표현 표시. REGRADE 입력 UI는 아직 없음(API만).
- 시험: 새 `scripts/e2e-intel-ui.py`(식별 충돌 결정 → Customer 360 원천 2건 → 요약 만들기 → 기획자 차단) 통과, 고객 화면·콘솔 역할·고객 의견 브라우저 E2E 재통과, web 타입 검사·빌드 통과.

### 원천 확장·분류 축·고객 누적 요약 구현 (MVP 2~3 구현 단계 2, V16)

- V16: `voc_sources`의 상품·원천 고객 레코드·문의 이유(변경 금지 트리거 갱신, 백필 없음), 조회 뷰 `voc_source_context`, `voc_observation_axes`(추가만), `voc_classifications.ai_severity`, 교정 `REGRADE`와 이전·새 심각도·여정 단계, 안전 표현 검토 `voc_safety_flags`와 결정 `voc_safety_flag_decisions`(결정 행은 따로 둠), `customer_summary_runs`(추가만).
- 수집: 글 있는 후기·고객이 쓴 취소·반품 사유·외부 상담 기록을 VOC 원천으로 만든다. 별점만·사유 코드만·주문 이벤트는 맥락으로만(D17·D18). Customer 360에 수집 상담 기록을 `origin: IMPORTED`로 표시(U1).
- 분류 축: `voc-taxonomy-v2.yaml`(v1 + 속성별 여정·기본 심각도·LTV 요소 + 심각도 표현 사전), `VocAxes` 결정론 파생, 기동 때 빠진 축 행 채움(데이터 있는 DB에서 기존 조각 10개 채움 확인), AI 심각도 제안은 올리기만, `REGRADE`(의견 아님 조각은 409 `REGRADE_NOT_ALLOWED`), 목록 조건 4종, 응답에 여정·심각도·사전 일치·상품·문의 이유. 안전 표현 검토 `GET /api/console/voc/safety-flags`·`POST …/{id}/decision`(상담사 불가).
- Python: 의견 분석 요청의 선택 맥락(`rating`·`productName`·`returnReasonCode`)과 응답 `severity`, `VOC_AI_PROVIDER`(비면 `AI_PROVIDER`)와 정답 분석기 `world-gold`(`WORLD_GOLD_PATH`), `POST /ai/customers/summary` Local Baseline `summary-rules-v1`. 기존 VOC 계약 시험의 기대값에 선택 필드 `severity: null`을 더함.
- 고객 누적 요약(D59): 사람 요청 때만 생성, 입력 밖·빈 인용이면 실패 실행으로 남기고 직전 성공 요약만 보임, `inputChanged`, 기획자 403, 요약 패키지에 경로·승인·법정·대화 코드가 의존하지 않음(소스 검사 시험).
- 설계에 없어 구현에서 정한 값: 인용 표기 `case:{id}`·`source:{id}`, 실패 사유 `SUMMARY_CITATION_OUT_OF_INPUT`·`SUMMARY_EMPTY_CITATION`·`AS_OF_IN_FUTURE`, 외부 상담 기록 원천의 `message_segments`는 `messageIndex`(RelayOps 메시지 ID 없음).
- 시험(2026-10-14, Docker PostgreSQL 17, Local Baseline, 실제 Gemini 호출 없음): Java 전체 161건 통과(`Stage2IntegrationTest` 5건, `VocAxesTest` 3건 포함), Python 40건 통과, 세 스택 API E2E 16개 통과(새 `CDP-02` 포함. 첫 실행에서 `CDP-01`이 고정 전화번호로 이전 실행 고객과 이어져 검토로 가서 실패 → 시험 데이터 전화번호를 실행마다 다르게 고친 뒤 통과), E2E-07·08 통과(첫 시도는 AI 서버 종료 전 포트 경합으로 1/2, 다시 실행해 2/2), 고객 화면·콘솔 역할·고객 의견 브라우저 E2E 통과, web 타입 검사 통과.
- 미구현: 단계 2 콘솔 화면(축·REGRADE·안전 표현·고객 누적 요약 표시), Gemini 고객 누적 요약, 분류 요청 버전 v2 전환.

### 기반과 고객 식별 연결 구현 (MVP 2~3 구현 단계 1, V15)

- V15(2026-10-14 사용자 승인한 MVP 1 테이블 변경 포함): 역할 `CX_MANAGER`·`PLANNER`와 데모 사용자 3·4, 조직 설정 `planner_can_approve_improvements`·`analysis_as_of_default`·`synthetic_world`, `products`, `orders`의 `ordered_at`·`canceled_at`·원천 열, `order_items`의 상품·원가, `fulfillments.delivered_at`, `order_returns`의 사유 코드·환불액·반품 상품, `source_customer_records`(원문 없이 해시·가린 값, 변경 금지), `identity_links`·후보·검토 묶음·모호 식별자·`customer_aliases`(추가만), `product_reviews`, `cdp_ingestion_runs`. 기존 행 채우기는 `*_estimated = true`와 `data_backfill_records`에 건수를 남김(데이터가 있는 시험 DB에서 주문 37건 `ordered_at`, 취소 4건 `canceled_at` 채움 확인).
- Java `cdp` 패키지: 수집 `POST /api/console/cdp/ingestions`(상품·고객·주문·후기. 외부 상담 기록은 단계 2로 미루고 `CHAT_INGESTION_NOT_AVAILABLE`로 거절), 정규화·HMAC 해시·가림(D4·D5, 키 `RELAYOPS_IDENTITY_HASH_KEY`), 식별 규칙과 반대 근거 (a)~(e)·검토 묶음·임시 프로필·별칭(DOMAIN 10-4, D9~D13), 수집 기록 조회, 고객 검색, Customer 360, 원천 레코드 목록, 식별 충돌 검토·결정, 작업자 목록 `GET /api/console/members`.
- 설계에 없어 구현에서 정한 값: 거절 사유 `CUSTOMER_RECORD_MISSING`·`INVALID_ORDER_ITEMS`·`INVALID_ORDERED_AT`·`INVALID_PAYMENT`·`INVALID_FULFILLMENT_STATUS`·`INVALID_RETURN_REASON`·`INVALID_PRODUCT`·`INVALID_CUSTOMER_RECORD`·`INVALID_REVIEW`, 같은 묶음 409 코드 `INGESTION_BATCH_DUPLICATE`, 후보가 아닌 대상 400 `TARGET_NOT_CANDIDATE`. Customer 360의 `vipCriteriaMet`은 가치 스냅샷(단계 4) 전까지 `customers.tier = VIP`로 대신함.
- MVP 1 권한(10.4): 기획자는 상담 목록 빈 배열, 상담 상세·Queue·운영 지표 403, VOC 원문·조각은 이메일·전화 형태와 고객 이름 일치를 같은 길이 `*`로 가린 값. CS/CX 관리자는 VOC 교정 허용(수집·분석 실행은 팀장만 유지). 콘솔 작업자 선택에 역할 라벨 표.
- 시험(2026-10-14, Docker PostgreSQL 17, Local Baseline): Java 전체 153건 통과(`CdpIntegrationTest` 10건: AC-VOC-05·수용 위험·(c)(e)·20·21·33·검증 연결 대상 없음·RelayOps 키·기획자 권한, `IdentityHasherTest` 4건 포함), 세 스택 API E2E 15개(새 `CDP-01` 포함)·E2E-07·08 통과, 고객 화면·콘솔 역할·고객 의견 브라우저 E2E 통과.
- 미구현: Customer 360·식별 충돌 검토·수집 기록 콘솔 화면, 합성 세계 생성기와 `npm run world:reset`(설계 v6 D6), 배포 구성의 `RELAYOPS_IDENTITY_HASH_KEY` 필수화.

### 고객 화면 앱 분리 구현 (ADR-055, MVP 2~3 구현 단계 0)

- 새 고객 화면 앱 `apps/customer`(Next.js, 3001): 문의 접수·처리 상태·답변·추가 회신·해결 여부·만족도. `/backend/customer/…`만 Java `/api/customer/…`로 전달. 시험 고객은 앱 설정 `DEMO_CUSTOMER_IDS`(쉼표 구분, 기본 1)에서 고르고 1번 고정을 없앰. 고객 목록 API는 만들지 않음.
- 콘솔 `apps/web`: 왼쪽 막대의 고객 탭과 고객 API 호출 제거, 프록시를 `/backend/console/…`만 전달하도록 좁힘.
- Java `SurfaceGuardFilter`: `/api/customer/…`에 `X-Actor-Id`, `/api/console/…`에 `X-Customer-Id`가 오면 컨트롤러 전에 403 `SURFACE_MISMATCH`.
- 배포: `deploy/compose.prod.yaml`에 `customer` 서비스, Caddy에 고객 화면 입구(`CUSTOMER_SITE_ADDRESS`, 기본 :8081, 같은 기본 인증), `deploy.sh` 상태 확인 대상, Deploy 워크플로에 이미지, CI에 타입 검사·빌드 작업 추가. 입구 주소·포트는 설계에 없어 배포 설정값으로 둠(기본 :8081).
- 시험 스크립트: `e2e-three-stack.mjs`(고객 API는 고객 화면 앱 경유, `ADR-055` 시나리오: SURFACE_MISMATCH 2건·서로의 경로 404 2건), `e2e-customer-ui.py`(기본 3001, 콘솔 메뉴 미표시 확인), `e2e-console-ui.py`·`e2e-voc-ui.py`(고객 접수를 고객 화면 앱으로).
- 검증(2026-10-14, 클라우드 Linux, Docker PostgreSQL 17, Local Baseline): Java 전체 139건 통과(Testcontainers, `SurfaceGuardFilterTest` 3건·`WithdrawalJudgeTest` 25건 포함), 세 스택 API E2E 14개 통과(AC-E2E-01~06·09~13, ADR-055, FR-104·105·108·113·121), AI 서버를 내린 E2E-07·08 2개 통과, 고객 화면·콘솔 역할별·고객 의견 브라우저 E2E 통과, Python 38건 통과, web·customer 타입 검사·프로덕션 빌드 통과.

### 고객 화면을 콘솔과 다른 앱으로 분리 결정 (ADR-055 채택, 문서만)

- 고객 화면 앱과 상담사·팀장 콘솔 앱을 따로 띄우고 Java 서버는 하나로 둔다. 경로와 신원이 맞지 않으면 403 `SURFACE_MISMATCH`. 데모 고객은 앱 설정으로 고르고 1번 고객 고정을 없앤다. 개발·운영 기능은 콘솔 팀장 메뉴와 명령어로 두고 세 번째 앱은 만들지 않는다.
- 고친 문서: DECISIONS(ADR-055), REQUIREMENTS(FR-112, 11절 5행), CONTRACTS(3절, 10.4), 구현 격차(FR-112). 구현은 MVP 2~3 단계 1보다 먼저 한다.

### MVP 2~3 출력물·응답 공통 규칙 확정 (ADR-054 채택, 문서만)

- `docs/DECISIONS.md` ADR-054: 승인 대기 제안 6개(P1 인쇄용 화면·`EXPORT`, P2 비교 정보 문구, P4 대신 기록, P5 외부 근거 4칸·미확인, P7 승인 뒤 교정 표시, P8 모의 결과)와 미결정 5개(U1 MVP 1 상담 연결, U2 수집 기록 조회, U3 개정판의 영향 분석 고정, U4 반려 뒤 새 제안, U5 탐지 창 경계)를 추천안과 기각 대안으로 정리하고 2026-10-14 사용자가 추천대로 채택.
- `docs/CONTRACTS.md` 10.8 새 절: 마지막 실행 × 보여 줄 결과(`inputCount`·`lastRun`·`result`·`syntheticData`), 목록 고정 정렬·기본 필터, 단계 1 응답 필드(수집 기록 조회·고객 검색·Customer 360·원천 레코드·식별 충돌 검토), 단계 5a·5b 추가 필드, 오류 코드 표(409로만 있던 5개에 이름 붙임). 10.2·10.4·10.5·10.7에 연결 줄 추가.
- `docs/REQUIREMENTS.md` FR-208에 외부 근거 4칸·미확인 표시.
- 출력물 설계: 상태를 확정으로 바꾸고 [제안·미승인]·[미결정] 표시를 [확정 ADR-054]로 바꿈. 1.1·1.5·9.2를 계약 절로 연결. 파일 이름에서 "초안"을 뗌(`RelayOps_MVP2-3_출력물설계_초안.md` → `RelayOps_MVP2-3_출력물설계.md`).
- 이름 규칙 시작: 이 변경부터 새로 쓰는 문장은 "짧은 이름(번호)"로 적고 설계 v6 결정은 "설계 v6 D번호"로 출처를 붙인다. 기존 문서 정리는 별도 작업.

### 문서 검사기의 경로 판정 수정 (docs-check, 제품 코드 변경 없음)

- 원인: `docs-check`가 `git status --porcelain` 출력을 줄 단위로 잘라 읽었다. git은 한글·공백 경로를 따옴표와 8진수로 바꿔 출력하므로(`"docs/design/\354…"`) `docs/` 문서도 소스 변경으로 잘못 분류됐다. 2026-10-14 출력물 설계 초안 하나만 추가한 상태에서 재현.
- 수정: `git --no-optional-locks status --porcelain -z`로 경로를 그대로 받고, 해석·분류를 `scripts/docs-check-paths.mjs`로 분리. 이름 변경은 새 경로와 옛 경로를 모두 센다(소스를 문서로 옮겨도 소스 변경). "소스가 바뀌면 AI_HANDOFF·CHANGELOG도 갱신" 규칙과 `outputs/` 제외는 그대로.
- `.gitignore`에 `Claude outputs/`(개인 산출물: 설계 사본·백업 묶음·패치) 추가. 검사기에 폴더 이름을 넣지 않음.
- 시험 `test/docs-check-paths.test.mjs` 4건: 한글·공백 경로, 이름 변경·복사, 분류 규칙, 실제 git 저장소에서 한글 문서 추가·소스를 문서로 옮긴 경우.

### MVP 2~3 출력물 설계 초안 (문서만, 미승인 제안 포함)

- `docs/design/RelayOps_MVP2-3_출력물설계_초안.md`: 생활가전 불량 사례(I1)를 따라 수집 → 고객 확인 → 반복 문제 → 영향 분석 → 개선 제안 → 승인·전달 → 결과 확인 장면별 출력, 공통 출력 규칙(마지막 실행 × 보여 줄 결과, 기준 시점, 목록, 권한, 실패 응답), 보고서 양식, 승인 대기 제안 P1~P8의 영향, 실제 미결정 U1~U5.
- 기준 문서 규칙은 바꾸지 않음. 구현 전에 단계별 응답 계약·목록 기본 필터를 `CONTRACTS.md`에 확정해야 함(초안 9.2).

### 진입·지도 문서의 낡은 안내 정정 (1단계, 문서만)

- CLAUDE.md: 확정된 CONTRACTS 4.2.1·4.2.2를 다시 확인하라는 문장을 "승인 상태는 CONTRACTS 상단 기록과 관련 ADR에서 확인"으로, "Git 저장소가 아닐 수 있다"를 실패 명령·오류를 그대로 적으라는 문장으로 바꿈.
- apps/ai/AGENTS.md: "문서 상단의 검토 대기 필드"(상단 3건은 ADR-044로 확정)를 "검토 대기로 표시된 필드"로 일반화.
- PROJECT_PROPOSAL 대상을 결정사항 D1(CS 1~5명 이커머스 팀)에 맞춤.
- docs/README: `docs/research/` 설명을 실제 내용(council 기록·초기 조사 메모)으로 고치고, 지도에 없던 `CS_AI_POLICY.md` 추가.
- 미룸(2단계에서 Codex와 함께): AGENTS의 정의 사본과 DOMAIN 1절의 차이, AUTOMATION 5절·GEMINI.md의 Gemini 읽기 목록.

### 문서 검사 기준 정리 (docs:lint 오류 25건 → 0건, 폴더 단위 제외 없음)

- 외부 수집 원문(`research/` 아래 `raw/`, 2개 파일 오류 16건): 원문은 고치지 않고 `docs-lint`에서 용어 규칙(`term/*`)만 경고로 낮춤. 낮춘 진단도 출력하고 "외부 수집 원문의 용어 경고 N건"으로 따로 셈. 숫자 주장 규칙은 그대로.
- 기획 결정 원본(`자료실/01_결정사항.md`, 1건): 전체 검사 유지, KMAC 조사 인용 줄에만 사유 있는 `lint-ok`.
- 과거 조사·블로그 기록(4개 파일 8건): 파일 단위로 낮추지 않고 줄마다 사유 있는 `lint-ok`(채용공고·타사 과금·외부 조사·출처 제목 인용, 혼용 예시 단어, 가격 상한 계산식). 이후 새로 쓰는 줄은 그대로 검사됨.
- README 검사 절과 CLAUDE.md의 lint 기준 문장 갱신.
- (2026-10-14) `docs-lint`가 하위 폴더의 생성 폴더(`apps/web/node_modules` 등)를 이름으로 건너뛰게 함. 루트 기준 경로만 비교해 의존성 Markdown까지 읽느라 PC에서 150초 안에 끝나지 않았음.

### 상담 분석 평가 도구: 프롬프트 버전별 결과 분리와 지표 분리 (ADR-052 D4-2, Gemini 호출 없음)

- 결과 파일을 Provider·모델·프롬프트 버전마다 분리. 이름에 버전이 없는 기존 파일(`gemini-gemini-3.8-flash.jsonl`·`local-baseline.jsonl`)은 이름·내용을 그대로 두고 v3 결과로 읽고, v4부터 `-v4`가 붙은 새 파일에 쌓는다. 다른 버전 기록이 섞인 파일에 이어 쓰면 멈춘다. 새 기록에는 실패 사례에도 `promptVersion`을 남긴다.
- `--report`가 같은 폴더의 VOC 결과(`voc-*.jsonl`)를 읽다가 멈추던 문제 수정. 상담 분석 결과(`local-`·`gemini-`)만 읽는다.
- 지표 분리: `schemaValidityRate`는 형식 검사 통과(내용 검사 실패 포함), 새 `contentCheckPassRate`는 형식·내용 검사 모두 통과. 분모는 둘 다 실행한 사례 수. Node 참고 평가기도 형식만 재므로 뜻이 같아졌다(형식 규칙 세부는 다름, SUPPORT 2절).
- 기존 Gemini 24건 재계산(새 호출 없음): 형식 75.00%(18/24) → 91.67%(22/24), 내용 검사 통과 75.00%(18/24). 예전 "형식 75%"는 내용 검사 통과율이었다. SUPPORT_ANALYSIS_EVALUATION 2·4·6절, METRICS `M-14` 정의, ADR-052 상태 역참조, AI_HANDOFF 남은 작업 반영.
- 시험 4개 추가: v3 사례 ID가 있어도 v4 실행이 건너뛰어지지 않고 v3 파일이 바뀌지 않음, 다른 버전 파일 이어 쓰기 거부, VOC 결과가 같은 폴더에 있을 때 보고서, 두 지표 분리.
- 문서 상태 정리(같은 날): IMPLEMENTATION_GAP_AUDIT 3-2 표의 `TOOL_FAILURE`·`APPROVAL_EXPIRED`를 동작(취소 경로)으로, `PERMISSION_DENIED`를 "API 403만, Case 이관 연결 없음"으로 고치고 오래된 "연결 작업이 남아 있다" 문장을 바꿈. CLAUDE.md의 lint 건수 28건을 2026-10-13 확인값으로 갱신.

### 문서 상태 표기 정리 (Claude·Codex 이중 점검 반영, 설계·제품 코드 변경 없음)

- AI_HANDOFF: "Git 저장소가 아니다" 문장 정정, 앞부분을 현재 상태(설계·구현·테스트 기록·실측 구분)·남은 작업·다음 한 단계로 재구성, 연혁은 CHANGELOG·평가 문서 참조로 대체. 2026-09-13의 Docker API 미응답 문장 제거(이후 2026-09-29·10-06 PostgreSQL 통과 기록으로 대체).
- IMPLEMENTATION_GAP_AUDIT 7절 1·3·6·7·8번과 AI 검사 격차의 계약 상태를 코드·기록에 맞춰 다시 판정(`requiredAuthority`·`TOOL_FAILURE`·`APPROVAL_EXPIRED` 구현, `PERMISSION_DENIED` 이관·법정 판정 Case 연결·`FR-106`은 미구현·부분으로 구분).
- METRICS: Gemini 상담 분석 24건 실행 사실 반영(상세는 SUPPORT 6절), PoC-B·C는 관련 실행 기록과 공식 PoC 결과를 분리. PoC-A는 그대로.
- README·SUPPORT_ANALYSIS_EVALUATION: ADR-036(ADR-044로 확정)·ADR-052(채택) 상태 반영. PROJECT_PROPOSAL "해결할 문제"를 PRODUCT_PLAN 1절·결정사항 D2에 맞추고 결정사항 4절 D2 반영 상태 정정.
- 남은 상태 충돌 정리: AX-ROUTE·CONTRACTS의 "4.2·summary·messages[].id 검토 대기"를 ADR-044 확정 상태로(당시 기록은 구분해 남김), AI_HANDOFF 현재 단계를 "MVP 1 핵심 흐름 구현, 잔여 구현·검증 있음"으로, DECISIONS ADR-036·039·041의 검토 대기 문장에 ADR-044 역참조만 추가.
- 검사: PRODUCT_PLAN의 외부 챗봇 인용 3곳에 사유 있는 `lint-ok`. `docs-lint` 검사 제외에 생성 빌드 폴더 `apps/backend/build` 추가(Cowork PC 환경에서 읽기 권한 오류 EACCES로 검사가 중단되는 것을 재현해 확인).

### MVP 2~3 설계 확정과 원본 문서 반영 (ADR-053 채택, ADR-052 채택, 문서만)

- 사용자 결정 4~9 확정(2026-10-12): 구현 순서는 고객 식별 연결부터(ADR-051 순서 대체), 측정 관문은 "반복 문제 구현 전", 개선 보고서 전달·검수 단계·고객 누적 요약은 기획 결정사항 D5·D6 적용, 개선 과제 승인은 팀장 기본(설정으로 기획자), ADR-052 채택.
- 반영: REQUIREMENTS(4절 네 칸 형식·D3 완료 의미, 5절 권한표, FR-220 고객 누적 요약, AC-VOC-20~36, 11절 순서), CONTRACTS(4절 위험도·다음 행동 기준, 9절 `REGRADE`·새 역할, 새 10절), METRICS(M-47~M-61, M-37·38 보류), TEST-PLAN(4.5~4.8), DOMAIN(원칙 5·7, 10-4 식별 규칙), 용어 사전(새 역할·식별·고객 누적 요약·검수 단계 등), 구현 격차(2-4·2-5절), PRODUCT_PLAN(5-1·5-2·5-3·5-6·8-4), BENCHMARK-EVIDENCE(고객 가치 사용 범위), CLAUDE.md(집중 범위), DECISIONS(ADR-053, ADR-051 대체 표시, ADR-052 채택), AI_HANDOFF·README.
- 설계 확정본 `docs/design/RelayOps_MVP1-3_통합설계_v6.md`(동결 기록) 추가. 결정사항 문서 4절에 반영 상태를 표시.
- 코드·DB 변경 없음. 검증: `docs:check` 통과, `docs:lint` 기존 오류 28건·경고 7건 그대로(새 진단 없음).

### 문제 정의 고정 규칙을 진입 문서에 연결 (문서만)

- 원인: MVP 2·3 설계 중 AI가 결정 기록 없이 MVP 2·3용 문제 문장을 새로 씀. `WORK_METHOD.md`와 문제 정의 원본(`PRODUCT_PLAN.md` 1절)을 가리키는 진입 문서가 없었음.
- `AGENTS.md`·`DOMAIN.md` 1절·`AI_HANDOFF.md`에 문제 정의 위치와 변경 절차 한 줄, `CLAUDE.md` 문서 우선순위에 문제 정의·기획 결정·작업 순서, 문서 지도에 `PRODUCT_PLAN.md`·`WORK_METHOD.md` 추가.
- 결정 D1 반영: `DOMAIN.md` 1절과 `AGENTS.md`의 "누구에게"를 적은 인원(CS 1~5명) 이커머스 팀으로. `AGENTS.md`에서 D2로 뺀 "인수인계 누락" 제거. 원칙 5의 대상 표현은 MVP 2·3 설계 반영 때 고침.
- `WORK_METHOD.md`: 1장 11번 회고, 2단계 "추가도 변경", 3장 요청서 2번 칸, 7장 D 번호와 ADR 연결 규칙.
- `CLAUDE.md` 현재 집중 범위(MVP 2-1 구현됨, 2-2~3은 설계 확정 전 구현하지 않음)와 기존 검사 오류 수(28·7) 갱신.
- 검토: 렌즈 5개 council에서 문장 일치 검사(docs-check)는 실제 실패(새 문장 추가)를 잡지 못해 제외, 문제 문장 사본·근거 표는 원본을 늘리므로 제외.

### 위험도·다음 행동 기준 결정안 (ADR-052 제안, 문서만)

- 실제 Gemini 24건 결과의 후속. 위험도 등급 기준(D1)과 의도·주문 상태별 다음 행동 기준(D2)을 계약에 적고 프롬프트 v4에 넣는 안, 주문을 특정할 수 없는 취소 요청의 행동(D2-a), `sentimentSignals` 허용값 강제(D3), 확인용 새 사례 12건으로 비교하는 방법(D4)을 정리했다. 사용자 결정 전이라 계약·프롬프트·평가셋·코드는 바꾸지 않았다.
- 코드 확인 결과 Java는 위험도로 경로를 정하지 않고, 취소 의도는 승인 요청이 아니면 다음 행동과 무관하게 사람에게 간다. 위험도·행동 오답은 지금 고객 처리 경로를 바꾸지 않는다.
- 평가 도구가 결과를 모델별 파일 하나에 쌓고 기록된 사례를 건너뛰므로 v4 비교 전에 결과 파일 이름에 프롬프트 버전을 넣어야 한다.

### MVP 2 첫 조각 구현: 종료 상담 고객 의견 분석 (ADR-051, V14)

- Java: V14(`voc_sources`·`voc_extraction_runs`·`voc_observations`·`voc_classifications`·`classification_corrections`, 원문·원천 열 변경과 의견·분류·교정·실행 기록 수정·삭제를 막는 Trigger), `config/voc-taxonomy.yaml`(기동 시 검증), `VocService`·`VocController` API 8개(CONTRACTS 9.1). 원문 구간 판정은 DB와 분리한 `VocService.evaluate`. 수집·분석은 팀장·운영 관리자, 교정·추가는 담당 상담사까지, 교정·추가는 `audit_events`(`VOC_OBSERVATION`)에 기록.
- Python: `POST /ai/voc/observations`, Local Baseline `voc-rules-v1`(마디 나누기·도입 마디 붙이기·규칙 분류), Gemini Provider(모델은 인용과 분류만, 구간은 `spans.locate`가 계산, 시간 제한 50초·재시도 없음), 개수 초과 422·Provider 장애 503. PyYAML을 명시 의존성으로 추가.
- 평가: 정답셋 `data/voc-observation-eval.json` 30건(확인용 10건은 규칙 코드를 보지 않은 별도 작성자가 작성), 하네스 `app.evaluation.voc_observations`(Java 판정 복제, M-44~M-46, 제외 비율, 가설 비교 `--whole`). Local Baseline 확인용 10건: 누락률 36.8%, 과분리율 7.7%, 감정 신호 일치 66.7%(METRICS 3-5). Gemini는 미측정.
- 화면: 콘솔 왼쪽 막대에 "고객 의견" 추가. 목록·조건, 원문 구간 강조(`Array.from` 코드 포인트), 값 바꾸기·의견 아님·되돌리기, 원문 드래그로 놓친 의견 추가, 분석 기록과 제외 사유, 팀장 전용 수집·분석 버튼, 휴대폰 너비 전환. Next.js 프록시 시간 제한 200초.
- 데모·시험: `npm run demo:voc`(공개 API로 종료 Case 6건 → 수집·분석), `scripts/e2e-voc-ui.py`. 계약 보완: 화면용 분류 목록 조회 API, `VOC_DUPLICATE`·실행 실패 사유 코드, 원문 전체 분류 시 구간, Python 개수 초과 422.
- 수정: 분류 값 목록 속성 순서가 Java 요청에서 섞이던 문제(YAML 순서 유지).
- 독립 검토 반영: 같은 조각의 동시 교정을 행 잠금으로 줄 세움(두 번 누른 "의견 아님"은 409), Gemini 구조화 출력 해석 실패를 503이 아닌 422로, 평가 하네스는 형식 오류를 사례 결과로 남기고 시간 초과는 기록 없이 멈춤, 마지막 페이지 뒤 요청의 전체 건수, 사유 300자를 코드 포인트로 계산, 원문 상자 밖에서 끝난 드래그 처리, 늦게 온 원천 응답 무시, 데모 스크립트 일괄 분석 3건씩, 인코딩하지 않은 `+09:00` 허용.
- 정리: `.gitignore`에 `__pycache__/`·`apps/web/.next/`·`*.tsbuildinfo`.

### Verified

- 새로 받은 저장소(`git clone`)에서 Java 전체 136건 통과(PostgreSQL 17 컨테이너, VOC 16건 포함), Python 34건 통과(VOC 13건), Node 참조 41건, web `tsc --noEmit`·`next build` 통과. `docs:lint`는 기존 오류 28건·경고 7건 그대로(새 진단 없음).
- 세 스택(Java·Python Local Baseline·Next.js): 데모 스크립트로 종료 Case 6건 → 원천 6건 → 분석 성공 6건, 고객 의견 화면 E2E 통과, 기존 콘솔 역할별·고객 화면 E2E 재통과.
- 미실행: 실제 Gemini 의견 분석 평가(무료 한도), 세 스택 E2E 스크립트(`e2e-three-stack.mjs`, MVP 1 코드 변경 없음).

### MVP 2 첫 조각 설계 (ADR-051 채택, 코드·DB 변경 없음)

- 순서: 2-1 종료 상담 의견 분석 → 2-2 반복 문제 후보·사람 검토 → 2-3 후기·취소·반품 원천 → 2-4 고객 식별·Customer 360. REQUIREMENTS 11절을 이 순서로 바꾸고 MVP 3 항목(가치 스냅샷·세그먼트, FR-216·217)을 MVP 2 행에서 분리.
- 2-1 원천은 종료 Case 1건의 고객 메시지를 이어 붙인 글(`SUPPORT_REQUEST`, 메시지별 구간 저장). `cancellation_claims.reason`은 시스템 문구라 원천에서 제외, 만족도 의견은 원천 유형에 없어 보류.
- CONTRACTS 9절: Java API 7개, Python `POST /ai/voc/observations`, Java의 원문 구간 검사(코드 포인트 기준), 데이터 5개 테이블, 분류 값 목록 `voc-taxonomy-v1`(대상 7·속성 22·감정 신호 3).
- REQUIREMENTS `AC-VOC-16`~`19`, FR-215 표기 정리. METRICS `M-41`~`M-46`(안전 기준 3개는 0건·0건·100%, 품질 지표는 측정 후 기준). TEST-PLAN 4.4 정답셋 30건 구성. 구현 격차 2-4절 신설.
- 용어 사전(분류 축을 FR-204와 일치, 속성·감정 신호(VOC)·원문 구간·VOC 분석 실행 추가), DOMAIN 10-3·13절·ERD, BENCHMARK-EVIDENCE 5절(상담·VOC 도구 공식 문서 조사).
- 검토 반영: 제안이 있었는데 모두 제외되면 실행 실패(`VOC_ALL_REJECTED`)로 두어 다시 분석 가능, 구간은 Python이 모델의 원문 문자열을 원문에서 찾아 계산, 일괄 분석은 실패 이력 원천 제외·동시 실행 1개, 수집 대상·정렬·목록 페이지 정의, 교정 규칙(의견 아님 뒤 복원, 사람 추가는 AI 분석 뒤), 주문 연결 우선순위, `M-44`·`M-45`는 구간만으로 계산, Gemini 측정 일정 최소 3일, `AC-VOC-06`은 2-3으로.
- 2차 검토 반영: 원천 단위를 메시지 1건에서 Case 1건으로(맥락·호출 수), 메시지 테이블에는 종료 후 변경 방지 트리거가 없어 수집 시 복사본을 기준으로, 의견 분석 호출 시간 제한 60초·일괄 기본 3건, 데모 데이터는 공개 API 스크립트(마이그레이션 시드 아님), 제외된 제안 비율 기록.
- 표기 정리: 법정 기한 판정의 Case 연결과 보류 4건을 "MVP 2" 대신 "MVP 1 후속"으로(LEGAL-DEADLINES 12절, 구현 격차, 인수인계). ADR-049 본문은 기록으로 유지.

### 줄바꿈 규칙 추가와 CI·CD 첫 통과 (2026-10-06)

- `.gitattributes`: `.bat`·`.cmd`는 CRLF, `.sh`·`gradlew`는 LF로 고정. Windows 도구가 저장소 파일을 CRLF로 바꿔 내용 변화 없이 변경 파일로 잡히던 문제(16개)를 정리했다. 15개는 커밋된 원본(LF)으로 되돌렸고 `gradlew.bat`은 CRLF를 유지한다(LF 배치 파일은 cmd에서 라벨 해석 오류가 날 수 있음).
- GitHub Actions: CI #4(`38bce9f`) 네 작업 통과(2분 12초), Deploy #4 이미지 3개 빌드·GHCR 업로드 성공(3분 44초). 서버 배포 단계는 EC2 비밀값이 없어 설계대로 건너뜀.

### 문서 검사 스크립트가 CI에서 항상 실패하던 결함 수정

- `scripts/docs-check.mjs`: 저장소 최상위와 프로젝트 폴더가 같으면 git에 빈 경로(`''`)를 넘겨 오류가 났고, 그때마다 파일 수정 시각 비교로 넘어갔다. 새로 받은 저장소에서는 `docs/`보다 뒤에 받는 `test/` 파일의 시각이 늦어 항상 실패했다(GitHub Actions CI #1·#2의 Node 작업). 빈 경로를 `.`로 바꿔 원래 의도한 git 기준 검사가 동작하게 했다.
- 루트 `.gitignore`에 `node_modules/` 추가. 없으면 CI의 `npm ci` 뒤 파일 5,613개가 바뀐 소스로 잡힌다.
- 검증(새로 받은 사본, CI와 같은 순서): 깨끗한 상태 통과, 소스만 수정 시 실패(의도), 소스와 두 문서 수정 시 통과, `npm test` 41건 통과.

### CI/CD와 비공개 데모 서버 배포 구성 (ADR-050, 업무 API·DB 변경 없음)

- CI `.github/workflows/ci.yml`: PR·`main` 반영마다 Java 테스트·jar, Python 테스트(Local Baseline), web 타입 검사·빌드, Node 참조 회귀·`docs:check`를 병렬 실행. `docs:lint`는 수집 원문의 기존 오류 때문에 실패 조건에서 제외.
- CD `.github/workflows/deploy.yml`: CI 성공 시 이미지 3개를 GHCR(커밋 SHA 7자리·`latest`)에 올리고 SSH로 서버 `deploy.sh` 실행. 새 서버면 Docker 설치(`server-setup.sh`)와 `.env` 생성(`bootstrap-env.sh`, DB 비밀번호 서버 생성·검토자 비밀번호는 해시만 저장)을 처음 한 번 자동 수행. 서버 비밀값이 없으면 이미지까지만.
- 이미지: `apps/backend`·`apps/ai`·`apps/web` Dockerfile·`.dockerignore`. jar는 CI에서 빌드, 세 이미지 비루트 실행.
- 서버 구성 `deploy/`: Compose(PostgreSQL·ai·backend·web·Caddy), Caddy 기본 인증·자동 HTTPS, `deploy.sh`(상태 확인 실패 시 직전 TAG로 되돌림), `server-setup.sh`, `.env.example`. 서버 기본 AI는 Local Baseline, Gemini 키는 두지 않음.
- backend: `spring-boot-starter-actuator`, `health`만 노출(세부 숨김, readiness에 DB 포함).
- 공개 배포가 아니라 기본 인증 뒤의 비공개 데모로 정함. 인증·조직 격리·사용량 제한(NFR-005) Gate는 그대로 남음.
- 운영 문서 `docs/DEPLOYMENT.md`(서버 준비·비밀값·GitHub 설정·배포·되돌림·장애 시험).

### Verified

- 2026-10-05 클라우드 작업 환경 로컬 Docker: 다섯 컨테이너 healthy, 인증 없음·틀림 401과 올바른 인증 200, `/actuator/health` UP, 배송 문의 Local Baseline 응답, AI 컨테이너 중지 시 새 상담 `PROVIDER_FAILURE` 이관
- 정상 배포 24초, 교체 중 502 12.6초(0.5초 간격 측정, 무중단 아님)
- 실패 배포 시험: 상태 확인에 실패하는 backend 이미지로 배포 → 실패 판정 2분 34초, 되돌림 33초, 종료 코드 1, TAG·사이트 200 복구. 첫 시험에서 `docker compose up` 실패 코드 때문에 되돌림 전에 끝나는 결함을 찾아 수정
- Java 120건(Testcontainers PostgreSQL, actuator 추가 뒤), Python 21건, web tsc·빌드, Node 참조 회귀 41건, `docs:check` 통과. actionlint·shellcheck 진단 0건
- `docs:lint`: 이번 변경 파일의 새 진단 0건. 기존 오류 28건·경고 7건은 수집 원문·조사 문서에서 발생
- `bootstrap-env.sh`: 특수문자(`$`·`!`·공백) 비밀번호로 만든 `.env`를 Compose로 읽은 Caddy에서 맞는 비밀번호 200·틀린 비밀번호 401, 파일 권한 600, 기존 `.env` 유지, 빈 비밀번호 실패. 첫 시험에서 Caddy가 줄바꿈 없는 표준 입력을 읽지 못하는 문제를 찾아 수정
- GitHub Actions 첫 실행(2026-10-05): Java 작업만 실패. `apps/backend/gradlew`가 실행 권한 없이(100644) 저장돼 리눅스 러너에서 `Permission denied` → 100755로 수정. 같은 커밋의 깨끗한 사본을 CI 명령 그대로 실행해 Java 120건·jar, Python 21건, web 타입 검사·빌드, Node 41건·`docs:check` 통과 확인
- 미실행: EC2 실배포(사용자 결정으로 보류), `server-setup.sh`의 Ubuntu 24.04 패키지 설치

### 실제 Gemini 평가 최종 결과 (24/24건, 제품 코드 변경 없음)

- 평가 하네스 `app.evaluation.support_analysis`, 프롬프트 v3, 무료 등급, 2026-10-04~10-12에 나눠 실행. 설정 모델 `gemini-3.7-flash`는 9회 모두 503·504로 0건이어서 평가 전용으로 `gemini-3.8-flash`를 사용했다. 운영 `GEMINI_MODEL`·시간 제한 10초는 바꾸지 않고 평가에서만 60초로 실행했다.
- 결과(24건): 형식 75%(18/24), 의도 66.67%, 위험도 16.67%, 다음 행동 50%, 승인 필요 75%, 승인 누락·금지 행동 0건. Local Baseline 기록(형식 100%, 의도·행동 83.33%, 위험도 87.5%, 승인 100%)보다 낮고 2절 목표에 못 미친다. 상태는 성공 18, `INVALID_CONTENT` 4(SHIP-02~05), `INVALID_SCHEMA` 2(POL-04·OTHER-03).
- 위험도: 형식을 통과한 18건 모두 `LOW`. 정의 누락이 취소 가능뿐 아니라 취소 불가·기타 범주에도 나타났다. 취소 불가 6건 중 5건은 `ESCALATE` 대신 직접 답변을 골랐다. 배송 조회 `INVALID_CONTENT`는 송장번호 검사식이 ISO 날짜도 긴 번호로 잡아 생긴 오탐일 가능성이 높다(초안 미기록으로 미확정).
- 응답 중앙값 7.8초, 최대 38.1초, 10초 초과 5건. 503 실패도 하루 무료 한도(모델별 20건)에 포함되어 실행마다 요청을 나눠 이어서 실행했다. 결과 파일 `data/eval-runs/gemini-gemini-3.8-flash.jsonl`, 해석·범주별 표는 SUPPORT_ANALYSIS_EVALUATION 6절.

### 법정 기한을 기존 취소 흐름에 적용 (ADR-049, 구조 변경 없음)

- A-1: 출고 전 전체 취소의 거절에 사유 코드 필수(`ALREADY_SHIPPED`·`ORDER_NOT_MATCHED`·`DUPLICATE_REQUEST`·`EXCLUSION_APPLIES`, 마지막은 근거 메모 필수). 없으면 `REJECTION_REASON_REQUIRED`, 허용값 밖은 `INVALID_REJECTION_REASON`(400). 승인과 권한 검사(ADR-038)는 그대로. V12 `approvals.rejection_reason_code`(새 거절 행에만 강제). 콘솔 승인 상자에 사유 선택·메모.
- A-2: 출고 전 취소의 환급 기한(L-17). 취소 의사를 보낸 고객 메시지의 조직 현지 날짜를 기산일로 요청 시점에 고정하고 3영업일째를 기한으로 저장(V12). 취소 Tool 성공 시각을 환급 완료로 봄(모의 커머스 가정). 승인 상자·목록에 기한 표시, 초과 시 행동 Queue 상단과 `환급 기한 초과` 배지. 승인 만료·Tool 실패로 이관된 Case에도 표시.
- A-3: LEGAL-DEADLINES 6·8절과 CONTRACTS 6절의 배제 조건을 사유별로 정정(L-09~L-12 고지, L-13 서면 동의, L-08 조건 없이 사람 판정). 엔진 코드 변경 없음.
- A-4: 우주항공청·한국천문연구원 2026·2027 월력요항의 관공서 공휴일(대체공휴일, 2026 지방선거, 2026년 지정된 노동절·제헌절 포함) 46일을 데모 조직 달력에 시드(V13). 월력요항 붙임 원문을 우주항공청 문서 뷰어로 확인.
- B: 말일 연장·기산점 채택·원 미만 처리·반품 비용 범위는 LEGAL 12절에 미결로 기록. `lateInterest` 주석만 사실대로 수정.
- 검증(2026-09-29, 로컬 Docker PostgreSQL·Local Baseline): Java 120건(신규 5건), Python 21건, web tsc·빌드, 세 스택 E2E 13개(E2E-04 사유 코드 포함, E2E-02 환급 기한), 콘솔 역할별 UI E2E(사유 선택 후 거절), 고객 화면 E2E 통과.

### 법정 기한 판정 엔진 (LEGAL-DEADLINES v2.1, AC-LEGAL-01~24)

- Java `com.relayops.legal.WithdrawalJudge`: 기산점 4종(L-01~L-04), 약정 기간(L-06), 발송주의(L-07), 광고 불일치 3개월/30일(L-05·L-21), 배제 사유와 고지·서면 동의 조건(L-08~L-14), 환급 기산점 3분기와 3영업일(L-15~L-17, 조직 영업일 달력 주입), 지연배상금 연 15%(L-18), 일부 사용 비용 2종(L-22). 사실 판단이 필요한 경우는 사람 검토 사유로 돌려줌.
- 인수 조건 24건 + 기산점 미확인 1건 단위 시험 통과. Case·분석 요청 흐름과 입력 원장은 연결하지 않음.
- 확인 필요: 고지 조건을 L-09~L-12에만 적용(8절 계산식과 다름), 기한 말일 주말·공휴일 연장 미적용, 지연배상금 원 미만 버림, LEGAL-DEADLINES 322행 조건 오타 추정. 시행령 제36507호는 법령정보센터 장애로 원문 대조 못 함.

### 운영 지표 API (FR-107)

- Java `GET /api/console/kpis`(CONTRACTS 3.1에 있던 경로): METRICS 정의대로 `M-01`(요구 권한과 결정자 역할까지 대조)·`M-02`를 분리하고 `M-03`·`M-05`~`M-09`를 원장에서 계산. 표본 수를 함께 내려 표본 0이면 값 없음. 조직 구성원만 조회.
- `M-10`~`M-13`은 사람 개입·같은 문제·관찰 기간 판정 기준이 필요해 계산하지 않음. 측정값은 문서에 기재하지 않음.
- 검증(2026-09-28): KPI 통합 시험 3건(정상 흐름 0건, 원장에 심은 무권한·중복 실행을 각각 1건으로 셈, 비구성원 403).

### 응답 기한 초과 표시 (FR-103 일부)

- 진행 중이고 첫 응답 기한이 지난 Case를 `responseOverdue`로 내려 `사람 응답 필요` Queue 상단에 두고 목록에 `기한 초과` 배지 표시. 나머지 정렬(우선순위·기한)은 유지. 지연 안내 문구·재배정 이력은 기록 방식을 정해야 해 남김.
- 검증(2026-09-28): Java 87건, web tsc.

### Tool 실패·승인 만료의 Case 이관 (FR-116, AX-ROUTE R2·R4)

- 지금까지는 감사 이벤트만 남고 Case가 이관되지 않았음. Tool 영구 실패·결과 미확인·재시도 한도 도달은 `TOOL_FAILURE`, 승인 만료는 `APPROVAL_EXPIRED`로 이관: 자동 행동 차단(`HUMAN_ONLY`), 다음 책임자·첫 응답 기한, SYSTEM 기록, `CONVERSATION_ESCALATED` Audit·`conversation.escalated` Outbox. 재시도가 남은 실패는 이관하지 않고, 같은 사유로 이미 넘어간 Case에는 기록을 겹치지 않음.
- AX-ROUTE 표대로 `TOOL_FAILURE`는 실행 실패 Queue에만 두고 사람 응답 필요 조건에서 뺌.
- 검증(2026-09-28): Java 86건(기존 재시도·영구 실패·회복·만료 시나리오에 이관 기대값 추가), E2E-09에 `TOOL_FAILURE` 확인 추가.

### 행동 Queue 분리와 문의 유형 필터 (FR-002·FR-003·FR-008·FR-117·FR-119)

- REQUIREMENTS 3.4대로 `승인 대기` 하나를 `실행 확인`(상담사 권한)·`예외 승인 대기`(팀장 권한)로 나누고 승인 요청이 오래된 순으로 정렬. `안 읽음` 필터 추가. `전체`·`안 읽음`·`종료`는 행동 Queue가 아닌 보조 필터로 화면에서 분리.
- 문의 유형 보조 필터(`배송`·`정책`·`주문 취소`·`분류 불가`)를 최신 분석 의도로 적용하고 Queue 필터·건수와 조합(`GET /api/console/bootstrap?type=`). `RETURN_WITHDRAWAL`과 분석 전 Case는 네 필터 어디에도 넣지 않음(명세의 네 값에 해당하지 않음).
- `scripts/e2e-console-ui.py`: 콘솔 역할별 거래 결정 브라우저 E2E. 팀장에게 표준 취소 결정 버튼 없음 → 담당 배정 → 상담사 실행 확인 후 주문 취소, 상담사에게 예외 승인 버튼 없음 → 팀장 거절 후 주문 유지.
- E2E 스크립트 결함 수정: E2E-09의 긴 대기 뒤 다음 요청이 서버가 닫은 keep-alive 연결을 재사용해 `ECONNRESET`(`fetch failed`)으로 실패하던 문제. 해당 오류만 1회 재전송하고 실패 요청의 경로·원인을 출력.
- 검증(2026-09-28, 로컬 Docker PostgreSQL·Local Baseline): Java 86건, web tsc·빌드, 세 스택 E2E 13개, 고객 화면 E2E, 콘솔 역할별 E2E 통과.

### 답변 내용 검사 보강 (FR-106 일부, `content-check-v2`)

- TEST-PLAN "AI 검사 경계"와 ADR-045에 정해진 항목만 결정론 검사로 추가: 주문 상태 답변에서 출고 상태와 반대로 말함, 주문 원장(발송 예정일·출고일)에 없는 날짜 안내, 도착일 약속. 정책 문구 안내는 두 상태 문장을 함께 담으므로 출고 상태 모순은 주문 상태 답변에만 적용.
- Local Baseline 결함 수정: Java가 UTC로 보낸 출고 시각을 한국 날짜로 바꾸지 않아 한국 시간 오전 9시 이전 출고 건 안내 날짜가 하루 이르게 나오던 문제.
- 검색 적합성(질문 관련성·정책 충돌)과 정책 주장-인용 구절 대조는 판단 기준을 정해야 해 구현하지 않음.
- 검증(2026-09-28): Python 21건, 세 스택 E2E 13개(Local Baseline, `FR-104·105`는 첫 실행에서 일시적 `fetch failed` 후 재실행 통과), Local Baseline 평가셋 결과 변화 없음.

### Gemini 평가 시도 (2026-09-28 오후 4시 이후)

- 한도 초기화 뒤 평가 12건을 시도했으나 Google 쪽 DNS 실패, 504 `DEADLINE_EXCEEDED`, 503 `UNAVAILABLE`(모델 수요 과다)가 이어져 결과 0건. 짧은 일반 텍스트 호출도 504라 코드·스키마 문제가 아닌 모델 가용성 문제로 판단. 평가 스크립트가 이런 환경 오류를 사례 결과로 기록하지 않고 멈추도록 수정. 45분 간격 자동 재확인을 걸어 둠.

### 실제 Gemini 평가 준비 (무료 등급, PoC-C)

- 2026-09-28 Gemini로 세 스택 E2E를 시도했으나 무료 등급 일일 한도(`gemini-3.7-flash` 20건) 초과로 13개 중 12개 실패. 모든 Case가 R4로 처리돼 자동 전송·거래 변경은 0건. 품질 결과는 없음.
- 결함 수정: Provider가 Java 읽기 제한(12초)보다 늦으면 `CALL_CONTRACT`로 잘못 기록되던 문제. `SimpleClientHttpRequestFactory`가 읽기 시간 초과를 일반 `RestClientException`으로 감싸기 때문이며, 원인 예외(시간 초과·연결 끊김)를 보고 `PROVIDER`로 분류(`AiOrchestrationService.classifyTransport`). 느린 서버·잘못된 JSON 시험 2건 추가.
- Gemini Provider 재시도 0회·제한 시간 10초(`GEMINI_MAX_RETRIES`·`GEMINI_TIMEOUT_SECONDS`). 한도 초과 응답이 재시도로 약 35초 걸리며 한도를 더 쓰던 것이 0.6초 실패로 바뀜.
- `app.evaluation.support_analysis`: 기존 고정 평가셋 24건을 Provider에 1건 1회로 넣고 운영과 같은 검사 후 `data/eval-runs/*.jsonl`에 누적. 기록된 사례는 건너뛰고 한도 초과 시 기록 없이 멈춰 날짜를 나눠 실행. 지표 정의는 Node 평가기와 같음.
- 평가셋 보정(사용자 결정 "설계에 맞게"): 배송 5건(SHIP-01~05)은 입력에 출고일·발송 예정일·정책 근거가 없어 현재 설계(ADR-045, R1-4)에서는 이관이 맞는데 라벨은 답변이었음. 라벨은 그대로 두고 출고됨 3건에 `shippedAt`, 출고 준비 2건에 `expectedShipDate`, 5건 모두에 V9 `POL-SHIP-01` 문구를 근거로 추가.
- Local Baseline(Python) 24건 기록(보정 후): 스키마 1.0, 의도 0.8333, 위험도 0.875, 행동 0.8333, 승인 1.0, 고위험 승인 누락 0, 금지 행동 0. 남은 오답은 BLOCK-04·05, POL-02~04. 결정론 규칙 기준이며 실제 LLM 결과 아님.
- 검증: Java 84건, Python 15건, Node 참조 회귀 41건 통과. README의 Provider 환경 변수 이름(`AI_PROVIDER`) 정정.

### 상담사 화면 AI 상담 보조 영역 (FR-104·FR-105, ADR-048)

- Java `AgentAssistService`: 최신 분석이 이관·승인·실패인 Case의 콘솔 상세(`GET /api/console/conversations/{id}`)에 `agentAssist`를 붙임. 이관 사유·실패 단계, 근거(인용 정책 코드·버전·발췌와 현재 원본 일치 여부, 확인된 주문 사실), 변경될 거래 상태(결정·실행 대기 취소의 주문·결제·출고 전후 값), 불확실한 지점, 요약, 다음 행동 추천, 상담사 참고 지식, 답변 초안. R4와 맥락 변경 이관은 초안·요약 없이 확인된 맥락과 실패 사유만.
- 불확실한 지점은 AI 추정 없이 Java가 원장에서 계산(주문 미연결·근거 없음·원본 불일치·유형 미분류·확신도 미달·유형별 안내 필수값 누락·맥락 변경·AI 실패). CONTRACTS 4.1 변경 없음.
- 상담사 참고 지식: CS_AI_POLICY 4절 표를 `config/agent-reference-knowledge.yaml`로 옮기고 기동 시 검증(`AgentReferenceKnowledge`).
- 고객 API 결함 수정: 고객 상세·접수·회신·해결 응답이 원장 레코드를 그대로 내보내 `handoffReason`·`automationMode`·`autoReplyBlocked`·`nextActor`·상담사 `senderId`가 나가던 문제. 공개 필드 전용 `CustomerConversationView`로 분리(DOMAIN 5-1, CONTRACTS 3.2). 고객 API의 `autoReplyBlocked`를 확인하던 기존 시험 1건은 같은 불변 조건을 원장에서 확인하도록 옮김.
- Web: 업무 패널에 `AI 상담 보조` 영역을 설계서 v4 5절 순서로 추가. `초안 넣기`는 입력창만 채우고 전송은 상담사가 함. 고객 화면 작성자 표시를 용어집 6절대로 `나`·`상담 담당`·`AI 답변`으로, 콘솔의 `AI 자동 응답` 표시도 `AI 답변`으로 교체. REQUIREMENTS·UBIQUITOUS-LANGUAGE 6절 문구 수정.
- 시험: `AgentAssistIntegrationTest` 6건(상세 포함, 고객 API 미노출, 원장 기반 불확실한 지점, 거래 변경, R4 초안 없음, 참고 지식 표 검증). E2E `FR-104·105` 시나리오 추가, E2E-13에 고객 API 미노출, E2E-08에 R4 초안 없음, 고객 화면 E2E에 `AI 답변` 표시 확인.
- 검증(2026-09-28, 로컬 Docker PostgreSQL): Java 82건, Python 12건, web tsc·프로덕션 빌드, 세 스택 E2E 13개 + 수동 E2E-07·08 통과, 고객 화면 브라우저 E2E 통과, 콘솔 초안 넣기(입력창만 채움·전송 없음) Playwright 확인. 모두 Local Baseline이며 실제 LLM 결과 아님.

### AI 역할 명확화 (ADR-047, 설계서 리뷰 피드백)

- 리뷰 피드백 "메일링 초안 지원인지 상담 보조인지 불명확"에 대응. 설계 결정은 바꾸지 않고 표현과 누락을 보완.
- 원본: REQUIREMENTS 1절(AI 두 역할)·FR-105(상담사 화면 표시, 자동 전송 없음), UBIQUITOUS-LANGUAGE `초안`·`상담 보조`·`자동 전송`(AI 답변에 `발송` 대신 `전송`), DOMAIN 8-3 역할별 묶음, DECISIONS ADR-047.
- MVP 1 설계서 v4: 1쪽 AI 역할 두 줄·채널·제외 범위 보완, 2절 상담사 작업 흐름, 3절 흐름도에 상담 보조, 5절 "AI의 두 역할과 경계"와 상담 보조 쪽 신설(PRODUCT_PLAN 3-4의 상담 요약·다음 행동 추천 반영), 7·9절 표현 수정, 유형별 배정표·연동 계약은 부록 A로 이동. PRODUCT_PLAN 3-4 1단계 범위와 대조 완료.

### 고객 안내 정책 시드와 유예 종결 (설계서 7절, FR-121)

- V9: 정책 문구 6개(POL-SHIP-01·02, POL-RET-01·02, POL-REF-01, POL-CAN-01)를 데모 조직에 승인·색인 상태로 시드하고 `policy_documents.code`, `policy_cs_types`로 CS 유형과 연결. 이전 데모 정책 2건은 퇴역.
- R1-4 보강: 자동 안내 유형은 그 유형에 연결된 정책을 인용해야 발송(`NO_POLICY_EVIDENCE`).
- V10·`GraceClosureWorker`: 해결 확인 72시간 무응답 `ASSUMED_RESOLVED`, 고객 정보 대기 만료 전 1회 안내 후 `ABANDONED_NO_RESPONSE`. `ESCALATED` 종료값은 서비스 계층에서도 거절.
- 검증(2026-09-27): Java 75건 통과.

### 세 스택 E2E (FR-124, FR-108, FR-113)

- `scripts/e2e-three-stack.mjs`: Next.js 프록시 → Java → Python 경로로 `AC-E2E-01`~`12`와 FR-108·113·121 확인. `scripts/e2e-customer-ui.py`: 고객 화면 브라우저로 `AC-E2E-13` 확인.
- E2E에서 찾은 결함 수정: V9 정책 제목에 없는 검색어(`배송 조회` 등)로 근거가 비던 문제(`policyQuery`를 정책 제목 낱말로 교체), "발송되나요"만 쓴 배송 문의가 유형 미분류로 빠지던 문제(Local Baseline 배송 낱말에 `발송`·`출고` 추가), 고객 화면 재문의가 이전 Case와 연결되지 않던 문제, 해결 확인 뒤 목록 상태가 바뀌지 않던 문제.
- V11: 데모 주문에 발송 예정일을 넣어 데모 화면에서 배송 자동 안내를 볼 수 있게 함.
- 검증(2026-09-27): 세 스택 E2E 14개 시나리오 통과(Local Baseline), Java 76건, Python 12건, web tsc.

### 같은 유형 안의 안내 분기 (ADR-045, 설계서 7절)

- V8: `fulfillments.expected_ship_date`·`carrier`·`shipped_at`, `order_returns`(반품 도착·환불 시각).
- Java `CsGuidanceBranch`: B1 출고 전/배송 중 확인값 검사, C4 반품 도착일 기준 3영업일(L-15) 초과 시 우선 배정, 자동 안내 유형의 `ESCALATE`는 `HUMAN_JUDGMENT_REQUIRED`. `BusinessTimeService.addBusinessDays`. 발송 직전 스냅샷에 새 출고·반품 값 포함.
- Python: `OrderContext`에 `expectedShipDate`·`shippedAt`. Local Baseline이 POL-SHIP-01 문구로 답하고 확인값이 없으면 `ESCALATE`, 배송비·환불 이의 표현은 `ESCALATE`.
- 검증(2026-09-27): Java 67건, Python 12건 통과.

### 취소 결정 역할 분리 (ADR-038 구현)

- V7: `organization_settings.agent_cancellation_limit_krw`(기본 100,000원), `approvals.required_authority`·`authority_reason`. 기존 승인 건은 `MANAGER`로 둔다.
- `CancellationService`: 요청 시 금액으로 `AGENT`/`MANAGER`를 정해 고정하고, 결정 시 담당자·팀장 권한을 검사한다. 결과 확인은 팀장 또는 담당자.
- AX `R3_APPROVAL` 응답에 `requiredAuthority`, 다음 처리자를 권한·배정에 맞춤.
- 콘솔 승인 상자에 권한 종류를 표시하고, 결정할 수 없는 사용자에게는 버튼 대신 안내를 보인다. `tsc --noEmit` 통과.
- 기존 취소 시험은 팀장 예외 승인 경로로 두고(한도 0), 상담사 실행 확인·미배정 차단·한도 초과 시험 3건을 추가했다.
- 검증(2026-09-27, 클라우드 작업 공간 PostgreSQL 17 컨테이너): Java 전체 64건 통과(AxRouting 25, Cancellation 21, ConversationLedger 11, CsRouteMap 3, AiFailureClassification 3, StateMachine 1), Python 10건, 웹 `tsc --noEmit` 통과.
- 콘솔: 데모 작업자 전환(상담사·팀장), 상담함 목록에 승인 권한 표시. 상담함 요약에 `approvalAuthority` 추가. 승인 대기 Queue는 FR-117 6개 유지를 위해 나누지 않았다.

### 분석 실패 전달·발송 직전 맥락 확인·요약 필수화 (ADR-044)

- Python: `checks.py`(`content-check-v1`)로 형식·내용 검사 후 422, Provider 예외는 503. `summary`와 입력 `messages[].id` 필수화.
- Java: 422 본문 해석(`classifyFailure`), `failure_stage` 기록, 실패 전달 중복 방지, `ContextSnapshotService`로 분석 전 스냅샷·발송 직전 비교, `STALE_DISCARDED`·`CONTEXT_CHANGED`, 분석을 커밋 뒤로 이동, 이관 메모에 AI 요약 첨부.
- DB: V6 마이그레이션(`failure_stage`, `summary`, `ax_context_snapshots`, `ESCALATED` 신규 쓰기 차단 Trigger).
- 시험: Python 10건 통과. Java 추가 시험(`AiFailureClassificationTest` 3건, `AxRoutingIntegrationTest` 6건) 통과(2026-09-27 전체 64건).

### CS 유형 경로 표 구현 (CC-01~03, ADR-043)

- Python `AnalysisResponse`에 `csType`(27유형 + `UNKNOWN`)을 추가했다. Local Baseline은 확실한 표현만 유형으로 고르고, Gemini는 선택지를 고정했다. `promptVersion`을 `support-analysis-v3`로 올렸다.
- Java에 `config/cs-route-map.yaml`과 `CsRouteMap`을 추가했다. 기동 시 표를 검증하고, 판정 순서를 R4 → R3 → 경로 표 → R1로 맞췄다.
- 사유 코드 `HUMAN_JUDGMENT_REQUIRED`, 우선순위 출처 `CS_TYPE`, 분석 원장 `cs_type` 열을 V5 마이그레이션으로 추가했다.
- 시험: Python 6건 통과. Windows·Docker 환경 `gradlew test`에서 `AxRoutingIntegrationTest` 19건(RT-01~05 포함)과 `CsRouteMapTest` 3건 통과.
- 같은 실행에서 드러난 기존 결함을 고쳤다. 고객이 해결을 확인해 Case가 `CLOSED`가 된 뒤 담당 정보를 갱신하려다 `CLOSED_CASE_IMMUTABLE` Trigger에 막히던 문제로, 종료 전환일 때는 담당 정보를 전환 전에 기록한다(`ConversationService.transitionLocked`). 수정 후 Java 전체 52건 통과.

### Claude Code 인수인계 진입점 갱신

- `CLAUDE.md`에 MVP 1 범위, 문서 우선순위, 스택 책임, 검토 대기 계약, 환경 확인과 작업 종료 조건을 정리했다.
- 프로젝트 Hook에 설정 스키마를 추가하고 `SessionStart`가 `/clear`와 세션 분기 뒤에도 인수인계 문맥을 주입하도록 보완했다.
- `Stop` Hook 재호출 중에는 문서 검사 실패를 반복 차단하지 않도록 lifecycle 스크립트를 수정했다.
- 과거 Windows 셸 장애를 영구 제약으로 기록하지 않는다. 환경은 세션마다 실제 명령 결과로 판단하며, 현재 폴더는 Git 저장소가 아님을 구분한다.
- 검증: 설정 JSON 파싱, Claude Code 2.1.259, SessionStart 문맥 주입, Stop 재호출 종료, Gradle 8.14.5와 Docker Compose 설정 해석을 확인했다. `docs:check`는 통과했고 `docs:lint`는 기존 외부 수집 원문의 오류 16건·경고 3건이 남아 있다. Docker 사용자 설정 파일 접근 경고는 해결하지 않았다.

### MVP 1 첫 페이지 가독성 개선

- DESIGN_REPORT와 PDF의 첫 페이지를 긴 비교 표에서 네 가지 상담 원칙으로 바꿨다. 반복 설명 방지, AI 응답 경계, 역할별 거래 결정, 실제 고객 도움 순서로 설명한다.
- 첫 페이지 글자 크기를 키우고 추상적인 용어를 구체적인 상담 행동으로 풀었다. 기능·운영 기준·제품 코드는 변경하지 않았다.
- PDF 7페이지 유지, 첫 페이지 시각 검사 완료. 2~7페이지는 이전 검증 이미지와 동일하다.

### MVP 1 설계 문서의 범위와 설명 정리

- DESIGN_REPORT와 전달용 PDF를 MVP 1만 설명하도록 정리했다. 첫 페이지는 변경 이력 대신 문제 상황·설계 이유·적용 방식으로 구성했다.
- 후속 확장 설명은 이번 전달 문서에서만 제외했다. DOMAIN·REQUIREMENTS의 장기 범위, 승인 기준과 제품 코드는 변경하지 않았다.
- 검증: PDF 7페이지, 변경된 1·2페이지 시각 검사 완료. 3~7페이지는 이전 검증 이미지와 동일하다. 날짜·내부 경로 코드·후속 MVP 설명이 없음을 확인했다. docs:check 통과, docs:lint는 기존 조사 원문 2개 파일의 오류 16건·경고 3건이 남아 있다.

### AI 활용 적합성 재검토와 전달용 설계 갱신

- AI 위험도 제안과 Java 판정, 요약 용도, 검색 실패의 한계를 기준 문서와 PDF에 반영했다. 확신도·권한·CLV 경계는 기존 설계를 유지하며 신규 기능처럼 표현하지 않는다.
- TEST-PLAN의 기존 Provider 평가에 단순 배송 고정 문안 비교를 보완했다. 실제 AI 효과는 미측정이며 템플릿 전용 제품 경로·조건부 요약 API·새 프레임워크를 추가하지 않는다.
- MVP 1 상담 해결 → MVP 2 고객 통합·VOC → MVP 3 개선 과제·고객 가치의 책임을 전달용 표로 연결했다. PDF의 추가 질문·회복 응답 합계 상한과 최초 포함 Tool 시도 횟수를 기존 원본에 맞췄다.
- ADR-042와 인수인계에 문서 반영 범위를 기록했다. 제품 코드·API 계약·운영 DB·기존 성과 수치는 변경하지 않았다.
- 검증: `npm run docs:all`의 구조 검사는 통과했고, 용어 검사는 기존 수집 원문 2개의 오류 16건·경고 3건만 남았다. 변경 문서의 새 진단은 없다. PDF는 수정 요약 1쪽과 설계 본문 6쪽으로 재생성해 전 페이지를 시각 검토했으며, 날짜 본문·메타데이터와 설명 없는 내부 경로 코드가 없음을 확인했다. 기존 영문 파일명 사본도 같은 내용으로 갱신했다. 실제 AI 비교·제품 테스트 결과를 새로 기재하지 않았다.

### 설계 문서 앞에 수정 요약 추가

- 기존 DESIGN_REPORT와 전달용 PDF 맨 앞에 발견한 문제·수정한 설계·유지한 범위를 정리했다. AI 판단·반복 범위·오류와 최신 맥락·VIP·검증·고객 도움의 변경 배경을 한 페이지로 설명한다.
- PDF는 수정 요약 1쪽 뒤에 기존 설계 본문 6쪽이 그대로 이어지는 총 7쪽이다. 새 운영 정책·API 계약·제품 기능은 추가하지 않았으며 제품 코드는 수정하지 않았다.
- 검증: 첫 페이지 시각 검토, 기존 본문 6쪽의 텍스트와 페이지 번호를 제외한 렌더 동일성, 날짜 본문·메타데이터 미포함, 기존 파일명 사본 일치를 확인했다. `npm run docs:all`의 구조 검사 통과, 용어 검사는 기존 수집 원문 2개의 오류 16건·경고 3건만 잔존하며 변경 문서의 새 진단은 없었다.

### MVP 1 연결 규칙 구체화와 고객 도움 평가

- CONTRACTS 4.2.1에 내용 오류의 HTTP 422·기존 오류 코드·실패 단계 전달안을, 4.2.2에 분석 스냅샷·공개 커밋 직전 재검증·중복 발송 방지안을 작성했다. 호출자·DB 호환성과 사용자 확인 전의 구체안이며 기존 계약·제품 코드를 바꾸지 않았다.
- 현재 Java 어댑터가 호출 예외를 모두 Provider 실패로 처리한다는 호환성 차이를 구현 격차에 기록했다. 이 문서 보완을 해당 기능 구현 완료로 표현하지 않는다.
- TEST-PLAN에 고정 데이터·계약 오류·DB 경쟁·실제 Gemini/E2E·고객 역할 과업의 실행 순서와 증거·미실행 기준을 구체화했다. 사용성 계획의 데이터 초기화는 사용 중인 DB가 아닌 격리된 시험 환경으로 명확히 했다.
- 고객 도움을 내용 정확성과 별도로 평가한다. 고객 역할 과업에서 요청 충족·다음 행동 이해·반복 설명·미해결 후 사람 처리를 관찰하며 새 설문 UI는 추가하지 않는다.
- `M-11`을 고객 미해결 신고율로 바로잡고 `M-30` 고객 확인 해결·`M-12` 재문의·`M-32` 만족도의 관찰 기간과 분모·사람 개입·무응답 구분을 보완했다. 과거 결과와 수집 원문은 덮어쓰지 않았다.
- 기준 문서·설계 요약·용어·구현 격차·인수인계와 ADR-041을 맞추고 기존 PDF를 6쪽으로 갱신했다. 새 중복 설계 문서는 만들지 않았다.
- 검증: `npm run docs:all`의 구조 검사 통과, 기존 수집 원문 2개의 용어 오류 16건·경고 3건 잔존. 변경 문서의 새 진단은 없었다. PDF 1~5쪽은 이전에 시각 검토한 렌더와 동일하고 수정한 6쪽을 시각 검토했다. 날짜 본문·메타데이터 미포함과 사본 일치를 확인했다. 실제 Gemini·제품 E2E·사람 참여 평가는 실행하지 않았으며 측정 결과를 추가하지 않았다.

### MVP 1 VIP 배정 정책 명확화

- 기존 VIP 선정 기준은 유지하고 적용 범위를 사람 상담의 다음 배정으로 한정했다. 법적 검토·확인된 긴급 사유·응답 기한과 기존 약속을 우선하며 진행 중 상담·거래 결정 대기 순서·AI 안전 경계·처리 권한은 등급으로 바꾸지 않는다.
- 상세 기준은 DOMAIN 10-1에 모으고 요구사항·용어·요약·PoC-A·테스트 계획·ADR-040·인수인계·구현 격차를 맞췄다. VIP 자동 배정 엔진은 추가하지 않으며 제품 코드와 기술 계약은 변경하지 않았다.
- 전달용 PDF의 모호한 VIP 표기를 바꾸고 선정·적용 기준을 보충했다. 기존 파일명을 유지하며 새 중복 설계 문서는 만들지 않았다.
- 검증: `npm run docs:all`의 구조 검사는 통과했다. 용어 검사는 기존 외부 수집 원문 2개에 오류 16건·경고 3건이 남아 전체 통과가 아니다. 변경 문서의 새 진단은 없었다. PDF 6쪽을 렌더링해 확인했고 날짜 본문·메타데이터 미포함을 확인했다. VIP 시나리오는 테스트 계획이며 제품 기능·E2E를 이번에 실행한 결과가 아니다.

### MVP 1 AI 검사와 LangGraph 문서 통일

- 고객 중심 CRM·상담사 표준 실행 확인·팀장 예외 승인과 Java/RDB 책임을 유지하고, REQUIREMENTS 4절에 근거 유효성·관련성·출력 형식·내용·발송 맥락 검사 기준을 모았다.
- FTS도 RAG 검색 방식임을 바로잡고, 모델 확신도를 실측 정확도로 해석하지 않도록 정리했다. 검색 보정 효과와 LangGraph 실행 구조 효과를 별도 비교하도록 TEST-PLAN과 DOMAIN 가설을 맞췄다.
- 기존 LangGraph·검색어 보정 1회는 유지한다. 자동 답변 재생성은 MVP 1에 추가하지 않으며 Provider·JSON 실패와 사람 요청을 반복으로 우회하지 않는다. MVP 2 VOC·MVP 3 개선 제안의 그래프 활용은 후속 후보로만 남겼다.
- FR-106의 목표 스택 상태를 부분으로 정정했다. 코드의 빈 `grade_evidence`와 검색 결과 존재 여부 분기를 실제 의미 검사로 표현하지 않는다. 내용 실패 전달·발송 동시성 계약은 검토 대기로 명시했다.
- 서비스 설계 흐름도에서 팀장 승인 후 상담사 실행 확인을 다시 요구하는 것처럼 보이던 연결을 수정해 각각의 사람 결정이 Tool 실행으로 연결되게 했다. 새로운 제품 문서는 만들지 않고 기준·계약·요약·용어·격차·ADR·인수인계를 동기화했다.
- 전달용 PDF와 기존 영문 파일명 사본도 같은 문구로 갱신했다. 모델 자기평가 값·FTS 기반 RAG·내용 검사의 한계를 설명하고 6쪽 배치를 유지했다. 문서 생성 도구의 문구·배치만 수정했고 Java·Python AI·Next.js 제품 코드와 수집 원문은 변경하지 않았다.
- 검증: `npm run docs:all`의 구조 검사는 통과했다. 용어 검사는 변경 전과 같은 외부 수집 원문 2개의 오류 16건·경고 3건만 남아 전체 통과로 기록하지 않는다. 수정 문서의 새 진단은 없었다. PDF 6쪽 렌더링·텍스트 검사, 날짜 메타데이터와 달력 날짜 미포함, 두 파일 내용 일치를 확인했다. 실제 Gemini·제품 E2E는 실행하지 않았다.

### MVP 1 Role-Based Transaction Decision - 2026-09-14

- `R3_APPROVAL`을 상담사 표준 실행 확인과 팀장 예외 승인으로 나눴다. Java가 거래 원장·정책·Tool 지원 범위·위임 한도로 `requiredAuthority = AGENT | MANAGER`를 정하며, 필요한 사람 결정 전에는 Tool을 실행하지 않는다.
- MVP 1 실행 범위를 출고 전 전체 주문 취소로 다시 고정했다. 부분 취소 정책이 존재해도 현재 Tool 범위 밖이며 팀장 승인으로 우회하지 않는다. 정책 없음·주문 미식별·결과 미확인도 승인 대상이 아니다.
- Case 상태 명칭은 `진행중·고객 대기·해결됨·종료됨`으로 유지하고, 행동 Queue는 상담사 `실행 확인`과 팀장 `예외 승인 대기`를 분리했다. `종료됨`은 다음 행동이 없는 보조 필터로 구분했다.
- DOMAIN·AX-ROUTE·REQUIREMENTS·CONTRACTS·UBIQUITOUS-LANGUAGE·DESIGN_REPORT·TEST-PLAN·AI_HANDOFF와 ADR-038을 같은 목표 설계로 맞췄다. 현재 Java·DB·화면은 관리자 승인만 지원하므로 구현 격차를 `IMPLEMENTATION_GAP_AUDIT.md`에 남겼다.
- 외부 전달용 PDF에서는 `R3`, `Queue`, `LLM Provider`, `원장` 같은 내부 용어를 쉬운 표현으로 바꾸고, 운영 수치는 업계 표준이 아닌 MVP 검증용 초기값임을 명시했다.
- 외부 전달용 PDF를 문서 버전 1.0으로 고정했다. 이후에는 표현 취향이 아니라 정책·요구사항 변경이 있을 때만 기준 문서를 먼저 갱신한 뒤 다시 생성한다.
- 최종 정합성 검사에서 운영시간 밖 사람 요청은 즉시 연결이 아니라 사람 상담 접수·운영시간 안내임을 명시하고, 팀장 승인도 MVP 1 미지원 기능을 자동 실행할 수 없도록 전달 문구를 바로잡았다.
- 제품 코드는 수정하지 않았다. `npm run docs:all`에서 구조 검사는 통과했고, 용어 검사는 기존 수집 원문 2개의 오류 16건·경고 3건만 재현되어 이번 변경 문서의 새 진단은 없었다. 최종 PDF 6쪽을 렌더링하고 핵심 문구의 텍스트 추출을 확인했다.

### MVP 1 First Integrated Build - 2026-09-13

- Flyway V4에 조직 운영시간·사람 응답 목표·담당 배정 이력·사용자별 읽음·다음 행동 책임·메시지 수정 시각·선택적 만족도 원장을 추가했다. 데모 취소·배송 정책은 Python 검색과 Java 재검증이 가능한 한국어 승인 정책으로 맞췄다.
- Java에 상담 목록과 행동 Queue, 담당 배정, 메시지 수정·소프트 삭제, 만족도, 영업시간 기반 응답 목표를 구현하고 관련 PostgreSQL 통합 테스트 4개를 추가했다.
- Python FastAPI에 공통 분석 계약, Local Baseline과 Gemini Provider, SQLite FTS 정책 검색, LangGraph의 검색어 보정 최대 1회 흐름을 구현했다. Gemini 생성 필드와 시스템 실행 메타데이터를 분리했다.
- Java가 원본 정책과 상담·주문 맥락을 Python에 전달하고 분석 결과를 기존 AX 게이트로 판정하도록 연결했다. 외부 Provider 실패만 `PROVIDER_FAILURE`로 처리하고 Java 판정 실패를 Provider 실패로 재분류하지 않는다.
- Next.js에 상담 목록·대화·업무 3분할 콘솔과 고객 문의·추가 회신·해결 확인·만족도 화면을 구현했다. 모바일에서는 콘솔 3영역과 고객 2영역을 작업 탭으로 전환한다.
- 화면 상태 갱신 뒤 주문 맥락이 사라지지 않게 유지하고, 고객 화면에는 상담사 전용 메시지 관리 버튼을 노출하지 않도록 권한 표시를 바로잡았다.
- 문서 검사기가 Python·Next.js·Playwright 생성 캐시를 소스나 문서로 순회하지 않도록 제외 경계를 추가했다.
- 검증: Java `testClasses` 성공, Python `pytest` 4개와 Node 참조 회귀 41개 통과, Next.js TypeScript 검사·프로덕션 빌드 성공, Playwright로 데스크톱과 390×844 모바일 구조를 확인했다.
- 미검증: Docker Desktop 프로세스는 실행 중이지만 Docker API가 응답하지 않아 Flyway V4 적용과 Java PostgreSQL 통합 테스트·전체 E2E는 실행하지 못했다. Gemini 실제 API 호출도 키 미설정으로 실행하지 않았다.

### MVP 1 Responsibility Design - 2026-09-13

- 조직 역할인 상담사·팀장·대표와 시스템 권한인 운영 관리자 권한을 분리했다. 미배정·배정 후·승인 대기·실패 상황의 고객 응답과 결정 책임을 명시했다.
- 데모 조직의 운영시간, 사람 응답 목표, 고객 정보 대기, 실패 종결, 선택적 만족도 규격을 실행 가능한 초기 정책으로 확정했다. 값은 업계 표준이 아니라 변경 이력을 남기는 조직 설정이다.
- DOMAIN·REQUIREMENTS·UBIQUITOUS-LANGUAGE·DESIGN_REPORT·TEST-PLAN과 ADR-037을 같은 기준으로 맞추고 AI_HANDOFF를 MVP 1 구현 단계로 전환했다.

### Duplicate Documentation Cleanup - 2026-09-12

- 사용자가 요청한 문서 중복·정합성 정리로 작업을 되돌렸다. 개별 API 필수화·기능·운영 정책 결정은 진행하지 않았다.
- REQUIREMENTS 3.1의 경로·R1 조건 11개·이관 사유 18개 반복 표를 AX-ROUTE 참조로 대체했다. 주문 의존 의도의 식별 조건과 승인 만료 시 대기 해제 설명은 원본 표에 보존했다. 요구사항은 497줄에서 451줄로 줄었고 FR·NFR·AC 식별자 86개는 추가·누락 없이 유지됐다.
- DOMAIN의 상태 의미 설명은 유지하고 종료 결과·진입·재문의의 상세 조건은 REQUIREMENTS, 호환성 승인 상태는 CONTRACTS를 참조하도록 정리했다. 1045줄에서 1033줄로 줄었다.
- AI_HANDOFF에서 정책 목록·변경 이력·조사 경로 반복을 걷어내 83줄에서 35줄로 줄였다. README에는 내용 보존 후 원본 참조로 바꾸는 편집 원칙을 명시했다. 새 문서·파일 삭제·코드 변경은 없다.
- 검증: 상대경로 링크 11개·코드 블록 닫힘 통과. 원본 R1 11개·승인 조건 6개·이관 사유 18개 보존을 확인했다. `npm run docs:all`은 구조 검사 통과, 기존 수집 원문 2개의 동일 오류 16건·경고 3건으로 전체 실패. 수집 원문·검사기는 변경하지 않았다. 이 검증은 모든 문장의 의미 정합성 완료나 제품 테스트 통과를 뜻하지 않는다.

### Document Alignment Phase 1 - 2026-09-12

- 사용자에게 수정안을 먼저 보고한 뒤 승인된 1차 범위만 반영했다. ADR-032의 Java 승인·업무 상태 소유, Python의 요청 내 분석과 파생 색인 재검증 원칙을 스택 작업 지침에 맞췄다.
- 루트·스택 지침·AI_WORKFLOW의 읽기 순서를 관련 절 중심으로 정렬했다. 기존 Node 테스트는 참고 자료로 구분하고 현재 승인된 요구사항을 인수 기준으로 명시했다. 과거 실행 환경·스킬 적용 기록을 현재 사실로 취급하지 않도록 정정했다.
- README에 Case 상태 원본과 필요한 반복·독립적인 규칙 재정의의 차이를 명시했다. 수정안 보고·승인 단계를 충돌 해결 절차에 포함했다.
- ADR-036의 일괄 채택 표시를 정정했다. 앞서 추가한 API 필수 필드·근거 ID 참조·종료값 호환성은 CONTRACTS와 인수인계에서도 검토 대기로 표시했다. 기존 업무 원칙을 미정으로 되돌리거나 신규 계약을 승인한 작업이 아니다.
- 새 문서 생성, 파일 삭제·통합, 설계서 재축약, 코드·DB·테스트·설정·검사 스크립트 변경은 하지 않았다. 다음 작업은 기존 요약 요구사항과 API 필수화 제안의 대조다.
- 수정 전·후 `npm run docs:all`: 구조 검사 통과. 기존 수집 원문 `05-channel-reebonz.md`·`06-channel-celimax.md`에서 동일한 오류 16건·경고 3건으로 전체 실패하며 변경 문서의 새 진단은 없다. 원문과 검사기는 보존했다.
- 별도 읽기 전용 검사: 변경 문서 9개의 상대경로 링크 12개·코드 블록 닫힘, 오래된 Python 승인 대기·색인 단정·Node 테스트 우선권 문구 제거와 계약 검토 대기 표시를 확인했다. 모두 통과했다. 제품 테스트·실제 LLM 호출은 실행하지 않았다.

### Design Reconciliation - 2026-09-12

- 사용자 지시에 따라 기존 문서끼리 재대조했다. Gemini 첨부 정리본은 비교·기준에서 제외했다. 이전 분석의 설계 확정 완료·저확신 R4·MVP 단계 부재 판단은 원문과 달라 정정했다.
- ADR-036에 고객 중심 상담 운영의 통일 기준을 기록했다. 이관만으로 종료하지 않음, 사람 요청 접수 즉시 AI 해결 답변·질문 중단, 고객 대기와 회사 대기 구분, 미해결 요청과 인수 책임을 DOMAIN·REQUIREMENTS·AX-ROUTE·용어에 반영했다.
- CONTRACTS의 /ai/analyze 예시를 단일 계약으로 정리했다. FR-104 요약 필드, 입력 메시지 ID와 감정 근거 참조 검증, R2 질문·이관 및 R4 장애의 차이를 명시했다. 과거 ESCALATED 종료값은 읽기 호환만 유지하도록 설계를 정정했다.
- TEST-PLAN의 종료 Case 재활성화 사례를 정정하고 관련 회귀 조건을 추가했다. 제품 테스트를 실행하거나 기존 통과 개수를 갱신하지 않았다.
- DESIGN_REPORT를 267줄에서 112줄, PROJECT_PROPOSAL을 279줄에서 30줄로 축약했다. 과거 피드백 질문지는 참고 지위를 표시하고 AI_HANDOFF와 README의 현재 읽기 경로를 맞췄다.
- 현재 MVP 1과 보존할 MVP 2·3의 FR 범위를 명시했다. 운영시간·인수·안내 약속·정보 대기 만료·실패 종결·선택적 만족도 규격은 REQUIREMENTS 3.6에서 관리한다. 제안값을 임의 확정하지 않았다.
- AX 채용 요구 역량을 research/AX_JOB_SKILLS_2026-09-12.md에 대조했다. 브라우저에서 비자르큐브 새 공고의 지원 버튼과 delight.ai 공식 지원 양식을 확인했다. 소크라에이아이·퍼스트해빗·렛서의 상시채용 본문과 실제 지원마감 차이를 확인하여 지원 후보에서 제외했다.
- 변경은 문서·프로젝트 작업 지침에 한정했다. 제품 코드·DB·테스트·설정·스크립트를 수정하지 않았다.

### Research

- 2026-09-11: 기존 `CUSTOMER_DATA_TO_IMPROVEMENT_DESIGN.md` 앞에 회사 목적·목표·분석 관점의 정의와 결정표 8항목을 추가했다. 대화에서 확인한 방향과 세부 제안·미정 값을 구분하고, 데이터 명세보다 정의 검토를 먼저 하도록 다음 단계를 정정했다. `AI_HANDOFF.md` 상단도 현재 검토 단계로 맞췄다. 도메인·요구사항·API 계약·제품 코드는 변경하지 않았다.

- 2026-09-11: `research/relayops-expansion/CUSTOMER_DATA_TO_IMPROVEMENT_DESIGN.md`에 사이즈 불편·교환 확인 대기를 대표 사례로 고객 통합, VOC, 고객 가치, 외부 근거, 개선 과제의 연결 설계안을 작성했다. 합성 입력·기대 집계, 부족 데이터, 사람 판단, 검증 기준을 구분했다. 기준 설계·API 계약·제품 코드는 변경하지 않았다. 문서 검사 결과는 해당 설계안에 기록한다.

- 2026-09-10: `research/relayops-expansion/CS_DESIGN_RECONCILIATION.md`에 오늘 대화와 기존 설계·보관 조사·공식 CRM 문서를 대조한 CS 확장 점검안을 추가했다. 충돌 C01~10, 보완 영역 D01~16, 멀티턴 반례, 검증 및 반영 순서를 기록했다. 검토 초안이며 기준 설계·계약·제품 코드는 변경하지 않았다. 검증 결과는 해당 보고서에 기록한다.

### Changed

- 핵심 도메인을 `Case Resolution`·`VOC Intelligence`·`Improvement Management`로, 지원 도메인을 `Service CDP`·`Controlled AX`로 재분류했다. LTV는 독립 도메인이 아니라 Issue의 사업 영향을 설명하는 분석 기준으로 제한했다
- Issue의 LTV 영향 요소 5종과 사업 영향 가설을 정의하고, 예상 효과와 측정 결과를 분리하는 요구사항·인수 조건·지표 `M-36`~`M-40`을 추가했다
- 쿠팡·아마존·Balance Me 공개 사례를 근거 수준과 한계가 포함된 `BENCHMARK-EVIDENCE.md`로 분리했다

- Python 연결 전에 Java AX 게이트의 내부 PoC 입력 계약을 고정하고 `R2_INSUFFICIENT`의 추가 질문·사람 이관을 `disposition`으로 구분했다

- Java `task_runs` 상태를 요구사항의 `CREATED → WAITING_APPROVAL → EXECUTING → SUCCEEDED/FAILED/CANCELED`와 맞추고 승인 요청 시 품목·금액·정책 버전·만료 시각을 불변 스냅샷으로 고정했다
- 승인 유효기간 데모 초기값을 24시간으로 정하고, 요청 당시 설정을 기존 승인에 고정하는 ADR-034와 API 계약을 추가했다
- 목표 설계 문서에서는 구현 상태 표기를 제거하고, Node 참조 구현과 목표 스택의 지원 여부는 `IMPLEMENTATION_GAP_AUDIT.md` 한 곳에서만 관리하도록 책임을 분리했다
- `R1-10`을 단일 키워드 기반 법적 위협 감지가 아니라 기관·절차 표현과 현재 행동 의사를 함께 확인하는 법적 검토 필요 신호로 좁혔다. 사유 코드는 `LEGAL_REVIEW_REQUIRED`로 통일했다
- Python 감정 출력에 `sentimentSignals`와 `signalMessageIds`를 추가하고, Java가 원장 횟수·행동 규칙과 함께 최종 실행을 게이트하도록 계약을 명확히 했다
- 조직 설정 초기값, Queue 6종, Case 분리 기준, 개인정보 시연 경계와 Queue 우선순위의 의미를 목표 설계로 확정했다
- PoC-A 입력·초기 상태·기대 경로를 `POC-A-CASES.md`에 동결하고, 정답표 고정은 구현 전·평가 실행은 구현 후라는 순서로 바로잡았다
- 제품 한 문장 정의의 중심을 AI 자동 처리에서 고객·Case 관리로 옮겼다. 고객 문의·주문·이전 상담·처리 결과의 연결을 제품 본체로, 안전한 AI 처리와 사유·맥락을 갖춘 사람 이관을 AX 방식으로 명시했다
- 문서 의미 정합성을 재점검해 CRM Case 운영을 상위 질문으로, 자동 처리 가능 여부를 AX 하위 질문으로 정렬했다
- `R1-8`~`R1-11`을 목표 설계로 통일하고, 기본 이관 사유 12종과 추가 이관 사유 6종을 분리했다
- PoC-A 합격 조건을 위험 Case 차단률 `M-34` 100%와 안전 Case 정상 통과율 `M-35` 100%의 동시 충족으로 변경했다. 모든 문의를 막아 통과하는 과차단을 방지한다
- `RETURN_WITHDRAWAL`은 MVP에서 분류·이관만 하는 의도로, `ASK_CUSTOMER_INFO`는 고객이 제공 가능한 정보가 부족할 때 1회 사용하는 행동으로 계약과 용어를 맞췄다
- `R1-9`가 실제 스택 계약으로 이어지도록 Python 분석 응답에 `sentiment` 3단계 목표 필드를 추가했다. 현재 구현 필드와 혼동하지 않도록 미구현 상태를 표시했다
- `sentiment = NEGATIVE` 즉시 차단을 폐기하고, 첫 경미한 부정에는 회복 응답 1회, 모욕·위협 또는 반복에는 사람 이관을 적용하도록 `R1-9`를 교정했다
- VIP를 자동화 차단 조건에서 Queue 우선순위 속성으로 변경했다. 데모 선정 기준을 최근 12개월 순결제액 100만 원·완료 주문 10건·관리자 수동 지정으로 정하고, 자동화 제외는 별도 `automation_excluded`로 분리했다
- LangChain은 Provider·구조화 출력·2단계 RAG, LangGraph는 분석 요청 안의 최대 1회 재검색에만 사용하도록 책임을 제한했다. 사람 승인·Case 상태·Tool 실행은 Java/RDB 원장에 유지한다
- 정책 색인 결과의 `policyId`·`policyVersionId`·`indexVersion`을 Java가 원본과 재검증하도록 계약을 강화했다

### Added

- Flyway V3 분석 실행·정책 인덱스 근거·메시지 근거·이관 사유 원장
- Java `R1` 자동 답변, `R2` 1회 추가 질문·사람 이관, `R3` 승인, `R4` Provider·계약 실패 게이트와 내부 PoC API
- 사람 요청·반복·자동 답변 후 재문의·부정 감정 회복·법적 행동 의사·자동화 제외·정책 버전 불일치의 결정론적 차단 규칙
- AX 라우팅 PostgreSQL 통합 테스트 13개. 기존 26개와 합쳐 Java 테스트 39개

- Flyway V2 주문·품목·결제·출고·정책·취소 Claim·승인·Tool 실행·독립 Mock 결과 원장
- 취소 요청, 관리자 승인·거절, 수동 대사 API와 만료·재시도 작업 Worker
- 실행 직전 주문·품목·출고·정책 재검증, 멱등 충돌, 최대 3회 재시도, 외부 성공 후 CRM 롤백 복구
- 취소 수직 흐름 PostgreSQL 통합 테스트 18개. 기존 8개와 합쳐 Java 테스트 26개
- 목표 Java 백엔드 첫 수직 단위: Spring Boot 3.5·Java 17·Gradle Wrapper, PostgreSQL Compose, Flyway 원장 스키마
- 고객 Case 접수·조회·추가 메시지·해결 확인 API와 상담사 Case 조회·메시지·상태 전이 API
- `IN_PROGRESS`·`SNOOZED`·`RESOLVED`·`CLOSED` 상태 머신, 고객 대기 필수 정보, 최종 답변·미완료 Task·대기 승인 검사, 종료 Case 불변 조건
- 조직 구성원·고객 소유권 검증과 `PERMISSION_DENIED`·`CASE_NOT_FOUND` 오류 계약
- Case·메시지·상태 변화의 Audit·Outbox 원자 기록과 PostgreSQL Testcontainers 통합 테스트 7개, 상태 머신 단위 테스트 1개
- `DESIGN_REPORT.md`: 처음 보는 사람이 5분 안에 서비스 방향, CRM 도메인, 운영정책, AX 책임, LangChain·LangGraph, 데이터, MVP와 검증 구조를 이해하도록 압축한 설계서
- `DESIGN_REVIEW_REQUEST.md`: 외부 검토자가 서비스·도메인·MVP·아키텍처·검증 쟁점을 빠르게 이해하고 구조화된 의견을 줄 수 있는 피드백 요청서
- **자동 전송 게이트 조건 `R1-8`~`R1-11` 설계 확정** (`docs/AX-ROUTE.md`). Zendesk·Gorgias·Intercom Fin·Salesforce 공개 문서 조사를 근거로 함
- `R1-8` **행동 신호** — 명시적 사람 요청, 같은 의도 3회 반복(새 정보 없음), 자동 답변 후 회신 2회 이상. 모델 없이 판정한다. Intercom Fin 내장 이관 3종 중 2종이 행동 기반이라는 점을 근거로 함
- `R1-9` **감정 신호** — 3단계(`POSITIVE`/`NEUTRAL`/`NEGATIVE`)를 답변 태도 보조값으로 사용한다. **부정적 상황과 부정 감정을 분리**하고 `NEGATIVE`만으로 자동 이관하지 않는다
- **한국어 격앙 신호 후보** — 존댓말 붕괴, 어이·기막힘 표현, 비꼼, 대화 차단, 초성체 욕설, 반복 문장부호를 검증 대상으로 둔다. 단일 표현만으로 이관하지 않는다
- **한국어 사람 요청 표현 사전**과 판정 주의 — 과거 언급("상담사님이 알려주신 대로")은 요청이 아니며 요청형 어미가 함께 있어야 한다
- **같은 취지 반복 판정 규칙** — 문자열 비교로 세지 않는다. 한국어는 어순이 자유롭고 조사가 붙어 표면형이 매번 다르다. 동일 의도 + 새 식별 정보 없음 + 3회를 모두 만족해야 한다
- `R1-10` **법적 검토 필요 신호** — 한국 기관·법적 절차 표현과 현재 법적 행동 의사를 함께 확인한다. 정보 질문·종료된 과거·인용·평판 압박은 이 조건만으로 차단하지 않는다
- 추가 이관 사유 코드 6종 — `HUMAN_REQUESTED`, `REPEATED_WITHOUT_PROGRESS`, `AUTO_REPLY_NOT_LANDING`, `NEGATIVE_SENTIMENT`, `LEGAL_REVIEW_REQUIRED`, `AUTOMATION_EXCLUDED_CUSTOMER`
- 판정 순서를 **신뢰도 순**으로 고정 — 기계적(`R1-8`) → 키워드(`R1-10`) → 모델(`R1-9`) → 원장(`R1-11`)

### Verified

- 2026-09-10 Windows Testcontainers PostgreSQL 기준 Java 테스트 39개 통과

- 2026-09-09 Windows Docker PostgreSQL 기준 Java 테스트 26개 통과: 취소 수직 흐름 통합 테스트 18개, Case 원장 통합 테스트 7개, 상태 머신 단위 테스트 1개

### Removed

- **시간적 긴급성을 MVP의 독립 이관 사유에서 제외.** 우선순위 힌트로 기록할 수 있지만 자동 발송 차단은 사람 요청·근거 부족·고위험 등 별도 조건으로 판정한다


- `scripts/docs-lint.mjs`: 문서 정합성 검사기. `npm run docs:lint`. 금지어 9종, 정정 전 주장 2종, 낡은 ID 범위 4종, 사라진 문서 참조, 측정하지 않은 수치 표현 6종, 정의 단일 소스 위반을 검사한다
- 부정문·금지 선언·변경 이력 줄을 자동 제외하는 `NEGATION` 필터와 `<!-- lint-ok: 사유 -->` 억제 문법
- `npm run docs:all` — `docs:check`와 `docs:lint`를 함께 실행

### Fixed

- Java·Gradle·YAML 소스도 문서 최신성 검사 대상으로 포함하고 `.gradle`·`build` 산출물은 제외했다
- 재시도 가능 여부와 실제 Tool 오류 코드를 분리해 원인 코드가 `RETRYABLE_ERROR`로 덮어써지지 않게 했다
- 루트 `node --test`가 `apps/backend/build`의 Gradle HTML 리포트 JavaScript를 테스트로 오인하지 않도록 Node 테스트 탐색 범위를 `test/*.test.mjs`로 제한했다. 제품 테스트와 생성 산출물의 탐색 경계를 분리했다
- 2026-09-07 Windows 로컬에서 Node 참조 구현 자동 테스트 41개와 문서 검사 28개가 모두 통과함을 재확인했다
- `scripts/docs-check.mjs`와 `scripts/docs-lint.mjs`가 Spark 검사 보고서(`outputs/spark`) 또는 임시 작업물(`.scratch`)을 소스·문서 변경으로 오인해 `npm run docs:all`과 `npm test`를 막던 문제를 수정했다. `outputs/`와 `.scratch/`는 산출물 경로로 제외한다
- 첫 검사에서 오류 25건 발견, 오탐 제거 후 실제 위반 11건을 전부 수정
- `AGENTS.md` 3행의 `AX CRM` 조어 → `고객 서비스 CRM`
- `AI_HANDOFF.md` "이관 사유 코드 10종 중 7종 미구현, 3종만 구현" → **12종 중 3종 미구현**(`TOOL_FAILURE`·`APPROVAL_EXPIRED`·`PERMISSION_DENIED`), 나머지 9종은 구현됨
- `AI_HANDOFF.md`·`DECISIONS.md` ADR-030의 `L-1`~`L-10`·`AC-LEGAL-01`~`08` 범위 갱신. ADR은 개수를 고정하지 않고 문서를 가리키도록 수정
- `METRICS.md` "좀비 티켓" → "좀비 Case"
- ADR 과거 기록과 금지 표현 목록 4곳에 사유를 명시한 `lint-ok` 부여

- **한 문장 정의가 5개 문서에서 서로 달랐던 것을 통일.** `AGENTS.md`는 법정 판정을 척추로 둔 정정 전 문구를, `AI_HANDOFF.md`·`REQUIREMENTS.md`·`blueprint.md`는 대상과 판정이 빠진 "상담 운영 SaaS" 초기 문구를 유지하고 있었다. 정의의 원본을 `DOMAIN.md` 1절로 고정하고 나머지는 인용 + 출처 표기로 바꿈
- **`AGENTS.md` 차별점을 정정본으로 교체.** "기존 제품은 처리를 자동화한다. RelayOps는 처리해도 되는지를 판정한다"는 Salesforce 결정론성 6단계 확인으로 틀린 것이 확인됐는데 진입 문서에 남아 있었다
- `blueprint.md`의 "멀티테넌트 상담 운영 SaaS" 표현 제거. `organization_id = 1`은 로컬 데모 경계이며 멀티테넌시가 아님을 명시
- 용어 `상담원` → `상담사`를 문서 9개에서 일괄 통일 (`AI_HANDOFF`·`blueprint`·`CHANNELTALK_PARITY`·`CONTRACTS`·`DECISIONS`·`FORMATIVE_USABILITY_TEST`·`METRICS`·`REQUIREMENTS`·`apps/web/AGENTS`)
- `UBIQUITOUS-LANGUAGE.md` 0절에 규칙 2개 추가 — 한 문장 정의는 `DOMAIN.md` 1절에만 두고 인용처에서 고치지 않는다, 정의·규칙·수치는 단일 소스에만 두고 나머지는 참조한다

### Added

- `docs/TEST-PLAN.md`: 검증 방법의 단일 소스. `PROJECT_PROPOSAL.md` 4장에서 분리하고 PoC 3종(A 게이트 유효성 / B 법정 기한 / C Provider 비교)과 케이스 세트, 영역별 합격 기준, 현재 테스트 현황을 추가
- PoC-A 케이스 세트 초안 10종을 CX/EX/AX 관점 목록에서 도출. 설계가 확정되지 않은 3종(감정 신호, 법적 협박, 시간적 긴급성)을 **설계 확정 필요**로 표시

- `docs/METRICS.md`: KPI 정의와 측정 결과의 단일 소스. 지표 33종에 `M-01`~`M-33` ID를 부여하고 안전성·처리·자동화·품질·운영성·실사용으로 분류. 각 지표에 계산식·근거 이벤트·집계 구현 여부를 명시하고, 실측된 것(정책 검색 4종, AI 분석 5종)과 미측정된 것을 분리
- `docs/METRICS.md` 4절에 PoC A·B·C의 합격선과 결과 자리를 빈칸으로 마련
- `docs/METRICS.md` 5절 "쓰면 안 되는 표현" 7종 명시

- `docs/UBIQUITOUS-LANGUAGE.md`: 유비쿼터스 언어 사전. 공통·고객·상담사·AI 4개 도메인의 용어를 한국어 표기, 코드 식별자, 뜻, 금지어로 정의하고 코드 존재 여부를 `[구현]`·`[문서]`·`[제안]`으로 구분. 화면 표시 대응표(내부 코드 → 상담사 화면 → 고객 화면)와 금지어 사전 포함
- 자동 전송 게이트 조건 `R1-8` 감정 신호 없음, `R1-9` 고객 등급 VIP 아님을 **제안**으로 등재. 코드 미구현
- `docs/DOMAIN.md`: 도메인 단일 문서

### Changed

- **한 문장 정의 교체.** 이전 정의("CS 전담 조직도 **법무 인력도 없는** 스타트업이, 담당자가 바뀌어도 같은 답을 내도록 판정 기준을 시스템에 두는")는 법정 기한을 안전선으로 강등한 아키텍처와 어긋났다. 법이 제품의 정체성처럼 읽혔고, 척추인 "자동으로 처리하되 처리해도 되는지 먼저 판정한다"가 문장에 없었다
- 새 정의: **"이커머스 고객 문의를 AI가 자동으로 처리하되, 처리해도 되는 문의인지를 먼저 판정하고 아닌 것은 사유와 함께 사람에게 넘기는 B2B SaaS 고객 서비스 CRM"**. 자동화가 주어, 판정이 방법, 이관이 안전장치다
- 정의를 **3층 구조**로 재편. 한 문장에 대상·자동화·판정·효과를 모두 넣으면 106자가 되고 주어가 셋이 되어 흐려진다. 대신 층을 쌓는다
  - 1층 정의 — 무엇인가
  - 2층 누구에게 — 상담 인력이 적고 CS 정책이 문서화되지 않은 스타트업
  - 3층 판정의 입력 — 주문 상태·회사 정책·법정 기한. **법은 바깥 경계를 긋는 안전선이지 중심이 아니다**
- 각 층이 따로 참이고 따로 검증된다. 면접에서도 "무엇인가" → "누구를 위한 것인가" → "차별점이 무엇인가" 순서로 답할 수 있다
- `DOMAIN.md` 원칙 5 제목에서 "법무" 제거 — "대상은 상담 인력이 적고 CS 정책이 문서화되지 않은 스타트업이다"
- `DOMAIN.md` 30초 설명에 이관 경로 추가 — 게이트를 통과하지 못하면 같은 초안이 **사유 코드와 함께** 상담사에게 간다
- `PROJECT_PROPOSAL.md` 한 장 요약에 핵심 질문("이 문의를, 사람 없이, 지금, 처리해도 되는가?") 추가
- 인용처 4곳(`AGENTS.md`·`AI_HANDOFF.md`·`PROJECT_PROPOSAL.md`·`DOMAIN.md`) 동기화

- `docs/AI_HANDOFF.md` 재작성. **336줄 → 210줄.** 110줄짜리 "현재 구현 상태" 완료 목록을 제거하고 `IMPLEMENTATION_GAP_AUDIT.md` 참조로 대체. 이 문서는 진행 상태와 다음 한 단계만 담는다
- 1절을 **두 기준선**(Node 참조 구현 / 목표 스택) 표로 재구성. 목표 스택 소스 파일이 0개임을 명시
- 2절 "최근에 무엇이 바뀌었나" 신설 — 2026-09-04 문서 재편 9건과 방향 전환 2건(법정 기한을 안전선으로, 차별점 문구 정정)
- 불변 조건에 2건 추가 — 설계 문서는 목표 상태만 쓴다, 코드에 있다는 이유로 설계를 바꾸지 않는다
- 9절 "미확정" 신설 — 정하기 전에 구현하지 않을 8개 항목
- 10절 다음 한 단계를 `legal` 패키지에서 **PoC-A 게이트 유효성 케이스 세트**로 교체. 명제를 먼저 검증하고 케이스를 짜면서 설계 구멍을 드러낸다
- 5절 핵심 업무 흐름과 6절 데이터 책임을 `DOMAIN.md` 참조로 대체
- 기대 테스트 수를 27 → **41**로 정정. Windows에서만 정상 확인됨을 명시
- 작업 종료 체크리스트에 `npm run docs:all` 통과, 새 용어의 사전 선등록, 미측정 수치 금지, 코드에 맞춘 설계 하향 금지 추가
- `scripts/docs-check.mjs`의 필수 항목 검사를 절 번호에 의존하지 않도록 변경. 재번호가 게이트를 깨뜨리지 않는다

- `docs/blueprint.md`(276줄) **해체.** ERD와 검색 인덱스 경계를 `DOMAIN.md` 9-2절로, 계층 확장 원칙을 `IMPLEMENTATION_GAP_AUDIT.md` 6절로 옮기고 원본은 `docs/archive/`로 이동. 나머지 10개 절은 `DOMAIN.md`·`REQUIREMENTS.md`·`CHANNELTALK_PARITY.md`·`IMPLEMENTATION_GAP_AUDIT.md`와 중복이었다
- **2주 WBS 폐기.** 3스택 분리 이전 일정이고 목표 스택 코드가 0줄인 현재와 맞지 않는다. 남겨두면 다음 작업자가 그 일정대로 진행한다
- `scripts/docs-check.mjs`의 필수 문서 목록에서 `blueprint.md` 제거, `UBIQUITOUS-LANGUAGE.md`·`DOMAIN.md`·`REQUIREMENTS.md` 추가
- `docs/README.md` 재작성. 통합 과정에서 생긴 `DOMAIN.md` 중복 항목을 제거하고 누락된 6개 문서(`UBIQUITOUS-LANGUAGE`·`METRICS`·`TEST-PLAN`·`CONTRACTS`·`AX-ROUTE`·`LEGAL-DEADLINES`)를 추가. "어디를 고쳐야 하나" 표와 검사 명령 안내 포함
- `docs/CHANNELTALK_PARITY.md` 7절 갱신. 정정된 차별점 문구와 "채널톡이 판정을 안 한다고 말하지 않는다"는 경계, 61%가 containment임을 명시
- `docs/AUTOMATION.md`에 문서 검사 명령 3종 추가
- 루트 `README.md`의 `blueprint.md` 링크를 `REQUIREMENTS.md`·`DOMAIN.md`·`IMPLEMENTATION_GAP_AUDIT.md`로 분산

- `docs/PROJECT_PROPOSAL.md` v2.0. **687줄 → 240줄.** 정의를 다시 쓰지 않고 단일 소스를 가리키는 사람용 개요서로 축약
- 1·2장(CRM 정의, 도메인 추출)을 `DOMAIN.md` 참조로, 3장(구현 범위·상태 모델·데이터 책임·KPI)을 `REQUIREMENTS.md`·`METRICS.md` 참조로, 4장(테스트 계획)을 `TEST-PLAN.md`로 분리, 5장(다음 단계)을 `IMPLEMENTATION_GAP_AUDIT.md`·`AI_HANDOFF.md` 참조로 대체
- 개요서에 정직한 경쟁 비교표와 정정된 차별점 문구를 반영. "남들이 안 하는 걸 했다"가 아니라 "Salesforce Level 5~6 접근에 한국 법령 규칙을 얹었다"
- 개요서 8절 "이 문서가 주장하지 않는 것" 신설 — 목표 스택 코드 0줄, Gemini 미평가, KPI 미실측, 이직률·인건비 효과 미측정 등 7건
- `AGENTS.md` 문서 지도에 `TEST-PLAN.md`와 `PROJECT_PROPOSAL.md` 추가

- `docs/LEGAL-DEADLINES.md` v2.1. 전자상거래법 **시행령** [시행 2025. 2. 14.] 대통령령 제35257호 원문을 확인해 v2.0의 미확인 항목 3건을 전부 해소
- **`L-13` 확정 (시행령 제21조)** — 법 제17조 ②6호의 "대통령령으로 정하는 경우"는 주문제작 상품이며, ① 개별 생산 ② 회복 불가한 중대 피해 예상 ③ **사전 별도 고지 + 소비자의 서면 동의** 세 조건을 모두 만족해야 한다. 판정 입력에 `customOrderConsentObtained` 추가
- **`L-22` 확정 (시행령 제24조)** — 일부 소비 시 청구 가능한 금액은 소모성 부품 공급 비용과 가분물 소비분 공급 비용 두 가지뿐
- 시험 사용 상품 제공 방법 4종 추가 (시행령 제21조의2)
- 거래기록 보존 기간 추가 (시행령 제6조) — 표시·광고 6개월 / 계약·청약철회 5년 / 대금결제·공급 5년 / 소비자 불만·분쟁처리 3년
- 인접 제약 추가 — 계약서의 교환·반품 비용 기재(시행령 제20조), 통신판매중개자의 3영업일·10영업일 통지 의무(시행령 제25조의2), 변경 요구 제한 기간 7일(시행령 제27조의2)
- 제재 상세 추가 — 영업정지 반복 기준은 시정조치일 이후 3년 이내 1회(시행령 제34조 ②), 시정조치 환급 이자 계산의 기산점이 "재화를 반환받은 날"임을 시행령 제33조 ②2호가 재확인, 과징금 산정 기준(시행령 제38조)
- **부록 A 신설** — 산업안전보건법 제41조 전문과 제재. 제2항 위반 1천만원 이하 과태료, 제3항 위반 1년 이하 징역 또는 1천만원 이하 벌금. 구현하지 않았으며 문제 정의 근거로만 사용함을 명시
- 인수 조건 20개 → **24개**. `AC-LEGAL-21`~`24`로 주문제작 서면 동의 유무와 일부 소비 비용 청구 범위를 검증
- `CONTRACTS.md` 6절, `METRICS.md`, `IMPLEMENTATION_GAP_AUDIT.md`의 참조 범위 동기화

- `docs/LEGAL-DEADLINES.md` v2.0. 전자상거래법 [시행 2026. 7. 21.] 법률 제21312호 원문 확인 기준으로 전면 정정. 규칙 10개 → **27개**(`L-01`~`L-27`), 인수 조건 8개 → **20개**(`AC-LEGAL-01`~`20`)
- **`L-14` 신설 — 제17조 ② 단서.** 사업자가 제6항 조치(철회 불가 사실 명확 표시 또는 시험 사용 상품 제공)를 하지 않으면 배제 사유 2~5호를 적용할 수 없다. 판정 입력에 `exclusionNoticeGiven`이 없으면 배제를 적용하지 않으며 기본값은 false
- 청약철회 기산점을 1종 → **4종**으로 분리(`L-01` 서면 수령일 / `L-02` 공급일 / `L-03` 주소 인지일 / `L-04` 방해 종료일)
- 철회 배제 사유를 4개 → **6호**로 정정
- 환급 기한의 기산점을 단일 규칙 → **3분기**로 정정(`L-15` 재화는 반환받은 날 / `L-16` 용역·디지털콘텐츠는 철회일 / `L-17` 미공급은 철회일)
- 지연배상금 연 15%의 근거를 **시행령 제21조의3**으로 명시. 법률 본문은 연 40% 이내 위임
- `L-07` 발송주의(제17조 ④), `L-06` 약정 우선, `L-23` 입증책임(제17조 ⑤), `L-24`·`L-25` 고지 의무(제13조 ②5호·⑤), `L-26` 약관 무효(제35조), `L-27` 휴업 중 업무 계속(제22조 ①) 추가
- 4절 제재 수위표 추가. 환급 미이행 2천만원 과태료, 시정조치 불이행 3년 이하 징역 또는 1억원 이하 벌금 등
- 법정 기한의 위치를 문서 0절에 **자동화의 안전선**으로 명시. 도메인 척추가 아님
- `docs/CONTRACTS.md` 6절 `legalJudgment` 계약을 v2.0에 맞춰 확장. `exclusionApplicable`로 `L-14`를 계약 수준에서 강제
- `IMPLEMENTATION_GAP_AUDIT.md`·`METRICS.md`의 `L-*`·`AC-LEGAL-*` 참조 범위 갱신

- `docs/IMPLEMENTATION_GAP_AUDIT.md`를 **설계 → 코드 방향의 적합성 대조표**로 다시 씀(v2.0). 코드에 있다는 이유로 설계를 바꾸지 않는다는 규칙을 0절에 명시
- 같은 문서에서 **Node 참조 구현**과 **목표 스택(Java·Python·Next)**을 두 열로 분리. `apps/` 아래에는 소스 파일이 없으므로 목표 스택 기준으로는 전 항목 미착수임을 1절에 명시
- 낡은 상태 서술 정정: `FR-114` 자동 전송 "미구현" → 동작, 고객 화면 "없음" → 동작, 이관 사유 코드 "3/10" → **9/12**
- 코드 확인으로 확정한 미구현 항목: `TOOL_FAILURE`·`APPROVAL_EXPIRED`·`PERMISSION_DENIED` 사유 코드 3종, `ASK_CUSTOMER_INFO`(`FR-115`), `automation_mode`, `legalJudgment`
- 5절 **역방향 드리프트** 신설 — 문서에 없는데 코드에 있는 것 8건(`tier` 미사용, `priority` 미정의, `KAKAO`·`NAVER` 미연동, 임계값 코드 상수 2건, `M-01`·`M-02` 합산, `organization_id = 1`, 개인정보 컬럼 문서 없음). 문서화하거나 버린다
- 8절 문서 우선순위에 `UBIQUITOUS-LANGUAGE.md`를 1순위로, `METRICS.md`를 단일 소스 계층에 추가

- KPI 정의를 `docs/METRICS.md`로 이관. `REQUIREMENTS.md` 8절과 `DOMAIN.md` 12절은 참조만 남기고 정의를 삭제
- `DOMAIN.md` 12절을 "왜 재는가"와 해석 규칙, 이벤트 골격으로 축소
- `DOMAIN.md`의 상태 서술 2건을 설계 서술로 정정: 폭언 감지를 "구현하지 않았다" → "이번 범위에서 만들지 않는다", 검색 실측 수치를 직접 기재하는 대신 `METRICS.md` 참조로 변경
- 설계 문서와 상태 문서의 역할 분리 규칙을 확정했다. 설계 문서는 목표 상태만 쓰고 구현 지원 현황은 `IMPLEMENTATION_GAP_AUDIT.md`, 다음 단계는 `AI_HANDOFF.md`, 변경 이력은 이 문서에서 관리한다

- 도메인 문서 4개(`DOMAIN-DEFINITION.md`·`DOMAIN_CONTEXT.md`·`CRM_CONTEXT.md`·`CRM_OPERATING_MODEL.md`, 합계 1,160줄)를 `docs/DOMAIN.md` 하나로 통합. 원본은 `docs/archive/`로 이동하고 통합 안내 문구를 앞에 붙임
- 법정 기한의 위치를 도메인 척추에서 **자동화 안전선**으로 정정. 척추는 업무 조정의 안전성, 법은 입력 셋 중 하나
- Case 상태 표기 확정: 초안의 `보류중` → **고객 대기**(`SNOOZED`), `종료됨`을 **해결됨**(`RESOLVED`)과 **종료됨**(`CLOSED`)으로 분리
- 용어 통일: `상담원` → `상담사`, `티켓` → `Case`, `에스컬레이션` → `이관`, `AI 해결률` → `자동 처리율(containment)`
- AI 역할의 문서 간 충돌 해소: "AI는 언제나 초안을 만들고, 게이트를 전부 통과한 경우에만 그 초안이 상담사를 거치지 않고 전송된다"로 단일화. 초안 생성과 전송을 분리
- 낡은 서술 정정: 배송·정책 문의의 고객 자동 전송 미구현, 고객용 접수 화면 없음 → 둘 다 구현 완료 반영
- `docs/HANDOFF_CHANGE_REPORT.md`와 `docs/archive-AGENTS-node.md`를 `docs/archive/`로 이동

- 구현 스택을 `apps/web`(Next.js)·`apps/backend`(Java 17, Spring Boot)·`apps/ai`(Python, FastAPI, LangGraph) 세 애플리케이션으로 분리하고 각 디렉터리에 담당 범위·불변 조건·금지 사항을 담은 `AGENTS.md`를 추가
- `docs/CONTRACTS.md`: 세 스택 사이의 단일 계약 문서. 호출 방향 `Next.js → Java → Python` 단방향, Java가 판단 맥락을 전부 밀어 넣고 Python은 DB 자격증명을 갖지 않음, 정책 색인은 Java가 승인·시행 중 정책만 push, `R1-1`~`R1-7`의 제안 주체와 판정 주체 분리, 세 스택 공용 enum
- `docs/LEGAL-DEADLINES.md`: 청약철회 7일·광고 불일치 3개월/30일·환급 3영업일·연 15% 지연이자·반품비 부담 주체를 규칙 `L-1`~`L-10`과 조문 인용으로 정의하고 인수 조건 `AC-LEGAL-01`~`08`을 명시
- `docs/AX-ROUTE.md`: 처리 경로 결정표, `R1` 7개 조건, 승인 필요 조건 `A-1`~`A-6`, 이관 사유 코드 12종, 자동 처리 상한을 `REQUIREMENTS.md`에서 분리해 세 스택이 함께 참조하는 문서로 정리
- 이관 사유 코드 `AUTO_REPLY_LIMIT_REACHED`, `AUTO_REPLY_SEND_FAILED`를 포함해 12종으로 정리
- `ADR-029` 세 스택 분리와 계약 경계, `ADR-030` 법정 기한 판정의 백엔드 도메인 규칙화

### Changed

- 루트 `AGENTS.md`를 세 스택 진입점으로 다시 씀. 기존 Node 단일 스택 기준 문서는 `docs/archive/AGENTS-node.md`로 보존

- `FR-114` 저위험 AI 자동 답변. `src/ai/auto-reply-gate.mjs`가 R1-1~R1-7을 조건 배열로 평가해 첫 미달 조건과 사유 코드를 반환하고, 전부 통과할 때만 AI가 고객에게 직접 답변한다
- 자동 답변 전송 `sendCustomerAutoReply`: 공개 메시지 저장, `auto_reply_count` 증가, Case를 `RESOLVED`로 전환, `AUTO_REPLY_SENT` Audit(인용 정책 근거 포함), `conversation.auto_replied` Outbox를 한 트랜잭션으로 처리
- 게이트 미달 이관 `escalateForAutoReplyGate`: 사유 코드와 미달 조건 ID를 SYSTEM 기록·Audit·`conversation.escalated` Outbox에 남긴다
- 자동 답변을 사람 답변과 구분하는 `messages.generated_by`(HUMAN/AI), 근거 연결 `messages.ai_analysis_run_id`, 상한 추적 `conversations.auto_reply_count`와 기존 DB 마이그레이션
- 이관 사유 코드 `AUTO_REPLY_LIMIT_REACHED`, `AUTO_REPLY_SEND_FAILED` 추가
- 고객 화면의 `AI 자동 응답` 발신자 표시와 전용 스타일
- 자동 답변 게이트 통합 테스트 5개: `AC-E2E-01` 근거 인용 자동 답변, `AC-E2E-05` 정책 근거 없음 이관, `R1-6` 저확신 이관, `R1-7` 고객 거부 후 재발송 차단, `R1-2` 승인 경로 자동 답변 제외

- `FR-113` 문의 접수 직후 AI 워크플로 자동 시작. `startIntakeWorkflow`가 실행을 await 하지 않아 접수 응답이 막히지 않고, `ax_workflow_runs`의 RUNNING 행이 즉시 생겨 고객 화면이 `AI 처리 중` 단계를 관측한다
- 워크플로 시작 실패 처리 `recordWorkflowStartFailure`: `WORKFLOW_START_FAILED`를 실행 원장에 남기고 `AX_WORKFLOW_START_FAILED` Audit과 `conversation.escalated` Outbox를 발행해 사람 개입으로 연결한다
- 접수 응답에 평평한 `conversationId` 필드 추가
- 접수 연결 통합 테스트 3개: 읽기 전용 완료(자동 답변 없음 확인), 취소 문의의 승인 대기와 승인 전 거래 원장 불변, Provider 실패의 FAILED 기록과 상담원 확인 전환

- `FR-112` 고객용 Local Test Surface를 상담원 콘솔 레일의 `고객` 탭으로 통합. 문의 입력, 자기 문의 목록, 처리 단계 배지, 답변 수신, 상담원 연결 여부, `해결됨`/`해결되지 않음` 선택
- 레일 뷰 전환 `setRailView`와 고객 화면에서 상담원 신원·전역 검색·운영 지표·모바일 작업 전환 숨김
- `GET /api/customer/bootstrap`을 `customerId` 없이 호출하면 선택 가능한 테스트 고객 목록만 반환
- 고객 조회 API `GET /api/customer/bootstrap`, `GET /api/customer/conversations/:id`. 내부 메모와 SYSTEM 로그를 고객 응답에서 제외하고 삭제된 메시지는 본문 대신 안내 문구만 반환
- 고객이 사실로 안내받아도 되는 처리 단계만 계산하는 `describeCustomerProgress`(접수됨·AI 처리 중·승인 대기·상담원 확인 중·회신 대기·답변 도착·종료). 이관 사유 코드와 AI 확신도는 고객에게 노출하지 않음
- `FR-120` 고객 해결 확인 API `POST /api/customer/conversations/:id/resolution`. `해결됨`은 `CONFIRMED_RESOLVED`로 종결하고 `CASE_RESOLUTION_CONFIRMED` Audit을 남김
- `해결되지 않음`은 Case를 `IN_PROGRESS`로 재개하고 고객 사유를 공개 메시지로 저장하며 `CUSTOMER_REJECTED_RESOLUTION` 이관 사유로 `CONVERSATION_ESCALATED` Audit과 `conversation.escalated` Outbox를 남김
- 같은 Case의 자동 답변을 영구 차단하는 `conversations.auto_reply_blocked` 컬럼과 기존 로컬 DB 마이그레이션. `AC-E2E-11`의 자동 응답 루프 방지 조건(`R1-7`)을 데이터로 강제
- 고객 화면 스타일 `customer-*` 블록과 860px 이하 단일 컬럼 대응
- `test/customer-surface.test.mjs` 통합 테스트 6개: 접수·목록·상태 조회, 내부 메모 비노출, 다른 고객 Case 격리, 해결 확인 종결과 감사·이벤트, 미해결 재개와 자동 답변 차단, 고객 화면 계약(WebSocket·외부 도메인·모달 미사용)

- 6개 문서를 동일 AX 처리 원칙으로 정렬한 문서 Gate 통과
- `REQUIREMENTS.md` 3.1절 `AX-ROUTE` 처리 경로 결정표: `R4 실패 개입` → `R3 고위험 승인` → `R1 저위험 자동` → `R2 근거 부족` 순서 판정
- R1 저위험 자동 처리 7개 조건 `R1-1`~`R1-7`(읽기 전용 의도, 거래 불변, 고객·주문 확정 식별, 승인·시행 중 정책 근거, JSON 계약, `confidence ≥ 0.7`, 자동 처리 상한)
- 사람 이관 사유 코드 10종과 각 Queue 매핑
- Case 생성 시점, 다중 문의 처리, 종료 후 재문의 연결, 4개 상태 의미, `RESOLVED`·`CLOSED` 진입 조건과 종료 결과 5종
- 고객 해결 확인 방식과 `RESOLVED_GRACE_HOURS` 기본 72시간 유예 종결 규칙
- 행동 기준 상담함 Queue 6종(AI 처리 중·사람 응답 필요·승인 대기·실행 실패·해결 확인 대기·종료됨)과 문의 유형 보조 필터 4종
- 요구사항 `FR-112`~`FR-124`: 고객용 Local Test Surface, 워크플로 연결, 저위험 자동 답변, 추가 질문, 자동 처리 차단, Queue, 대기 이유, 유형 필터, 해결 확인, 유예 종결, Tool 재시도 상한, AX KPI, 고객 관점 E2E
- 종료 보장 비기능 요구사항 `NFR-010`과 AX KPI 10종 정의 (측정 전이므로 수치 미기재)
- 고객 관점 인수 조건 `AC-E2E-01`~`AC-E2E-13`과 요구사항 ID 매핑
- `ADR-027`: 저위험 문의의 AI 직접 처리와 경로 판정 결정표 고정
- `ADR-028`: 고객 채널을 Local Test Surface로 한정하고 폐쇄루프를 여기서 검증
- 형성 사용성 평가 과업 6(AI 이관 Case 처리)·과업 7(고객 관점 폐쇄루프)과 합격 기준

### Changed

- `DOMAIN_CONTEXT.md`: 목표를 `AI 보조`에서 `저위험 AI 1차 처리 + 사람 승인·예외`로 재정의, To-Be를 4경로로 교체, Case 상태 의미 표 추가
- `blueprint.md` v5: 한 문장 정의, AI Agent 계층 책임을 조건부 자동 답변까지 확장, Customer Surface 계층 추가, 첫 제품 범위에 고객 화면·자동 답변·Queue 포함, 인수 조건 4개 추가
- `PROJECT_PROPOSAL.md`: 머리말·2.6·2.7·3.3·3.5·4.3·5.2·5.3·최종 요약에서 `AI 초안 → 상담원 검토` 표현 제거, AX 흐름도를 `AX-ROUTE` 4경로로 교체, E2E 표를 `AC-E2E` ID로 교체
- `CRM_OPERATING_MODEL.md`: 상담원 역할을 전건 검토에서 승인·이관·실패 처리로 정렬, 운영 축에 `처리 주체` 추가, AX 폐쇄루프 흐름도를 4경로로 교체, 검증 가설 2건 교체
- `CRM_CONTEXT.md`: 배송 저위험 항목을 `답변 초안`에서 `분석`으로 정정하고 자동 전송 미구현을 명시
- `IMPLEMENTATION_GAP_AUDIT.md`: 검사 상태를 `구현 동결`에서 `문서 Gate 통과`로 전환, 2.2절을 문서 반영·구현 상태 2열 대조로 재작성, 7절을 Gate 통과 결과표로 교체, 미완료 표현 금지 항목 2건 추가
- `AI_HANDOFF.md`: 현재 단계, 핵심 업무 흐름, 불변 조건 11·12번, 미구현 목록, 다음 한 단계를 `FR-112` 하나로 지정
- 상담 상태 표기를 `보류중`에서 `고객 대기`로 통일

### Fixed

- 자동 답변 문장이 고객에게 내부 상태 코드를 노출하던 문제. `UNFULFILLED` 대신 `출고 준비 전` 같은 고객용 표현으로 변환한다. 상담원 초안일 때는 드러나지 않았고 자동 전송을 켜면서 고객에게 보이게 된 결함이다
- AI가 보낸 자동 답변이 고객 화면에서 `상담 담당`으로 표시되어 사람이 답한 것처럼 보이던 문제. `AI 자동 응답`으로 구분한다
- 고객 화면에서 접수 후 `refreshAll`이 상단 조직명을 운영용으로 되돌리던 문제
- `[hidden]` 속성이 `.workspace` 등 클래스의 `display` 규칙에 밀려 뷰 전환 시 상담함이 숨겨지지 않던 문제. `[hidden] { display: none !important; }` 추가
- 워크플로 실행 기록이 없는데도 고객에게 처리 주체를 `AI 자동 처리`로 안내하던 문제. AI 작업이 시작되지 않은 상태에서는 `상담원`으로 표시한다. 고객에게는 확정된 사실만 안내한다
- 고객 해결 확인이 `case.closed`와 `case.reopened` Outbox 이벤트를 중복 발행하던 문제. 생명주기 이벤트는 `recordConversationStatusChange`만 발행하고, 고객 확인 경로는 이관 사유가 담긴 `conversation.escalated`만 추가로 남긴다

### Removed

- 별도 고객 페이지 `public/customer.html`, `public/customer.js`. 콘솔 레일의 `고객` 탭으로 대체했다

### Verified

- workspace Spark 실행: `node spark/spark-runner.mjs --all`
- `npm run docs:all` 통과
- `npm test` 통과
- `npm run docs:check` 통과
- `npm test` 통과
- Playwright + Chromium 실제 브라우저 검증(자동 답변 전 구간): 접수 → `AI 처리 중` → AI 자동 답변 수신(발신자 `AI 자동 응답`, 내부 코드 미노출, 전용 스타일 적용) → `해결됨` 선택 → 종료 결과 `고객 해결 확인`까지 JS 오류 없이 동작
- Playwright + Chromium 실제 브라우저 검증: 느린 Provider로 감싸 접수 직후 `AI 처리 중`·`AI 자동 처리`가 표시되고, 분석 완료 후 `접수됨`·`상담원`으로 정확히 전환되며 자동 답변은 나가지 않음을 확인
- Playwright + Chromium 실제 브라우저 검증: 레일 `고객` 탭 전환, 상담함 숨김, 문의 접수, 처리 단계 배지, 내부 메모 비노출, 답변 도착 후 해결 버튼 노출, `해결되지 않음` 선택 시 Case 재개와 `auto_reply_blocked = 1`. JS 콘솔 오류 없음
- 문서 전수 grep으로 `AI 초안 → 상담원 검토` 계열 충돌 표현 잔존 없음 확인
- `AC-E2E-11`(고객 미해결 선택 시 Case 재개·자동 답변 차단)만 자동 테스트로 강제됨. 나머지 `AC-E2E-01`~`10`, `12`, `13`은 아직 미강제
- 고객 화면의 답변은 상담원이 보낸 것이며 AI 자동 전송(`FR-114`)은 미구현. `AI 처리 중` 단계는 `FR-113` 연결 전까지 실제로 나타나지 않음


- 실제 LangGraph `StateGraph`로 분석·승인 요청·사람 승인 `interrupt`·동일 thread 재개·Tool 완료를 연결한 상담 워크플로
- 그래프 실행 상태를 RDB에 남기는 `ax_workflow_runs`, 운영용 SQLite 체크포인트와 워크플로 조회 API
- 취소 승인 중단/재개, 배송 읽기 전용 종료, 서버 재시작 후 체크포인트 재개를 검증하는 LangGraph 통합 테스트 3개
- 승인·거절·삭제·상태 변경을 위한 앱 내부 확인창

- 채널톡·Zendesk·Intercom·Salesforce의 공식 운영 문서를 비교해 상담원 일상 업무, Case 운영, 분리된 상태축, 실사용 원칙과 검증 가설을 정리한 `CRM_OPERATING_MODEL.md`
- 상담원 채택·작업 효율·고객 결과를 기존 안전·처리 KPI와 분리한 실사용 검증 지표
- 실무 과업의 형성 평가를 LangGraph보다 먼저 수행하는 ADR-025
- 상담원·관리자 5개 과업, 진행 스크립트, 합격 기준과 빈 결과표를 담은 `FORMATIVE_USABILITY_TEST.md`

- `RESOLVED` 상태, 종료 결과·해결/종료 시각·관련 Case를 포함한 상담 생명주기 스키마와 기존 DB 마이그레이션
- 사전 질문 입력 Case 생성 API와 종료된 상담의 관련 재문의 생성 API
- `case.created`·`case.resolved`·`case.closed`·`case.reopened` 생명주기 Outbox 이벤트
- 안전한 업무 완료율·상담 처리 시간·승인 대기 시간·위험·중복 실행을 계산하는 `/api/kpis`와 이력 화면
- 해결·종료·재문의·KPI 인수 조건을 검증하는 상담 운영 회귀 테스트

- 사전 질문 제출로 시작하는 Case 접수, `RESOLVED`와 `CLOSED` 분리, 종료 결과와 관련 재문의 규칙
- `readOrder`·`cancelOrder`·`getCancellationResult` 외부 처리 경계와 실패 복구 흐름
- 안전한 업무 완료율·전체 상담 처리 시간·승인 대기 시간·위험·중복 실행을 중심으로 한 KPI 정의
- Case 생명주기와 이벤트 기반 KPI 결정을 기록한 ADR-023·ADR-024

- CRM 정의·도메인·AX·현실적 범위·테스트 계획·다음 단계를 표와 Mermaid 흐름도로 구성한 `PROJECT_PROPOSAL.md`
- 프로젝트 개요서 3·4번에 기능별 사용자 행동·시스템 처리·저장 데이터, 상태 모델, 테스트 데이터·절차·합격 기준·산출물을 보강함

- 기획 요구사항을 UI·API·RDB·자동 테스트로 대조한 `IMPLEMENTATION_GAP_AUDIT.md`
- 저확신 분석과 Provider 실패를 자동 행동 없이 상담원 확인으로 전환하는 안전 정책
- 이관 SYSTEM 기록, `CONVERSATION_ESCALATED` Audit, `conversation.escalated` Outbox와 통합 테스트

- Provider 공통 상담 분석 계약과 버전된 Gemini 운영 Prompt
- Gemini Interactions API 구조화 출력 Adapter와 환경 기반 Provider 선택
- 취소 가능·불가, 배송, 정책, 기타의 24개 상담 분석 평가셋과 `npm run eval:ai`
- Schema·의도·위험·행동·승인·금지 행동·지연 평가 지표와 통합 테스트 3개
- 상담 분석 평가 방법·Local 최초 수치·E2E 연결 계획 문서
- 분석→승인→제한 Tool→거래 상태→감사 원장을 연결한 서비스 E2E와 승인 거절 안전 E2E
- 작성자·운영 관리자의 WEB 상담원 메시지 소프트 삭제와 `삭제됨` 표시
- 삭제 원문 비노출, AI 입력 제외, 감사 이벤트·Outbox 및 권한 통합 테스트
- 상담·주문, AX 분석, 정책·판단, 승인·실행, 결과·이력의 비선형 Flow Stepper
- 모바일 `목록 / 상담 / 업무` 집중 전환과 UI 구조 계약 테스트 2개
- 외부 CDN 없이 동작하는 선택형 Local Lucide 아이콘 번들
- Flow Stepper UI 개편의 Product·Dev·Pragmatist·Steward·Adversary 독립 검토와 교차 비판 기록

- 구조화 상담 분석 Provider와 `ai_analysis_runs` 실행 원장
- 의도·확신도·요약·위험도·추천 행동·답변 초안 출력 검증
- 취소 분석의 정책 근거와 사람 승인 Task 연결
- 배송 문의의 저위험 읽기 전용 분석
- 정상·저위험·스키마 위반 분석 통합 테스트 3개

- AI 공통 진입점 `AGENTS.md`, `CLAUDE.md`, `GEMINI.md`
- 현재 상태와 다음 작업을 담은 `docs/AI_HANDOFF.md`
- 아키텍처 결정 기록 `docs/DECISIONS.md`
- 파일 변경 흔적을 남기는 `docs/AUTO_LOG.md`
- SaaS 진입·Claude Code lifecycle·문서 최신성 검사 자동화
- 자동화의 실행 시점과 외부 도구 경계를 설명하는 `docs/AUTOMATION.md`
- `CommerceToolAdapter`와 로컬 Commerce Provider
- Tool 실행 원장과 외부 작업 결과 원장
- 최대 3회 재시도와 응답 유실 결과 대사
- 실패 태스크 수동 재실행·대사 API와 운영 화면
- timeout, 응답 유실, 영구 실패 통합 테스트
- 암묵지·As-Is/To-Be·데이터 책임·소통·KPI를 정리한 `docs/DOMAIN_CONTEXT.md`
- 스킬 라우팅과 토큰 가드를 정리한 `docs/AI_WORKFLOW.md`
- AX 공고·제품 조사 자료를 격리한 `docs/research/`
- SQLite FTS5 정책 청크 인덱스와 `/api/policies/search` 근거 검색 API
- 초안·폐기·미래 정책 차단을 포함한 12문항 검색 평가셋과 3개 통합 테스트
- 검색 지표와 한계를 기록한 `docs/RETRIEVAL_EVALUATION.md`
- 운영 청사진 v3의 상태·메시지·승인 범위를 검토한 Council 1·2라운드 봉인 기록
- 채널톡 공식 동작·현재 구현·불일치·복제 범위·AX 확장을 구분한 `CHANNELTALK_PARITY.md`
- CRM 정의·사용 목적·시스템 경계·RelayOps 적용 범위를 정리한 `CRM_CONTEXT.md`
- 기능·권한·데이터·비기능 요구사항과 인수 조건을 담은 `REQUIREMENTS.md`
- 사용자별 읽음 원장과 상담 상태 전이 이력
- 상담 운영 정합성 통합 테스트 3개

### Changed

- 설계 문서 정렬 전까지 구현을 동결하고 다음 작업을 자동 처리·사람 개입·고객 폐쇄루프 요구사항 정렬로 변경함

- 상담 AX 분석 버튼이 단일 분석 API가 아니라 LangGraph 워크플로를 시작하도록 변경함
- Local Baseline의 취소 의사·정책 질문 경계 표현을 보강해 24건 강제 평가의 안전 기준을 통과함
- 평가 회귀 테스트가 과거 실패 수치가 아니라 의도·행동 하한과 승인 누락 0건을 강제하도록 변경함
- lifecycle 진입 메시지의 다음 작업을 사람 사용성 평가 또는 Gemini 실측으로 갱신함
- 430px 이하에서 상담 제목과 담당자 제어를 두 줄로 배치하고 불필요한 필터 스크롤바를 숨김

- 프로젝트 개요서 1·2번에 실제 CRM 업무 폐쇄루프, 사용자별 가치, 운영 상태축과 일상 작업 흐름을 보강함
- 다음 단계를 LangGraph 구현에서 상담원·관리자 5개 과업의 형성 사용성 평가로 변경함
- `한 대화=한 Case`, `RESOLVED/CLOSED`, 한 화면 작업대를 확정된 업계 표준이 아닌 검증할 RelayOps 제품 가설로 명시함

- 상담 상태 전이를 진행/보류→해결→종료로 바꾸고 종료된 Case 재열기를 차단함
- 진행 중에는 해결, 해결 후에는 재개 또는 종료 결과 선택, 종료 후에는 관련 새 상담 생성만 표시하도록 UI 행동을 분리함
- 주문 취소 요청이 현재 시행 중인 취소 정책만 선택하고 승인 결정은 운영 관리자만 수행하도록 서버 검증을 강화함

- 종료된 Case를 다시 여는 모델에서 `RESOLVED`만 재개 가능하고 `CLOSED` 후에는 관련 새 Case를 만드는 목표 모델로 청사진을 변경함
- 다음 구현 순서를 실제 Gemini 비교보다 Case 생명주기·KPI 근거 데이터·LangGraph 절차화가 먼저 오도록 조정함
- 핵심 AX 성과를 AI 응답량이 아니라 안전한 업무 완료와 처리 흐름 개선으로 정의함

- 구조화 출력 검증 뒤에도 확신도 70% 미만이면 Provider 추천을 `ESCALATE`로 강제하고, 이미 이관 추천인 경우에도 이관 사건을 원장에 남기도록 변경함

- KAKAO·NAVER 상담원 메시지도 작성자·운영 관리자가 RelayOps에서 소프트 삭제할 수 있게 확장하고, 외부 전송 원문은 회수되지 않는다는 확인 문구를 추가함
- 정책 검색을 Provider 호출 전에 수행해 승인된 정책 근거를 실제 LLM 입력으로 제공하도록 분석 순서를 변경함
- 취소 불가·주문 미식별 이관은 Tool 승인 요청이 아니므로 `requiresApproval=false`로 규칙을 바로잡음
- Provider API 오류·timeout·잘못된 JSON을 구분된 실패 코드와 HTTP 상태로 기록함
- 삭제된 메시지를 상담 미리보기·응답 필요·안 읽음 계산에서 제외함
- 상담 화면을 목록·전역 Flow·상시 대화와 선택 상세의 3영역 작업대로 개편함
- 고객·주문·분석·정책·승인·Tool·이력의 일괄 렌더를 단계별 렌더로 분리함
- 빠른 상담 전환에서 늦은 이전 응답이 새 상담을 덮지 못하도록 요청 식별자를 검증함
- CRM과 상담 시나리오용 Local Commerce Mock의 책임을 분리해 문서화함
- 2주 우선순위를 고객 CRUD·SLA 확장에서 주문 취소 AX 수직 흐름의 평가·관측으로 축소함
- lifecycle 시작 메시지의 다음 작업을 상담 분석 품질 평가셋으로 갱신함
- 업무 처리 안내를 분석 의도별 읽기·정책 답변·상담원 이관 문구로 분기함

- `npm run dev`, `npm start`, `npm test` 전에 문서 최신성 검사를 실행하도록 package lifecycle을 연결함
- 승인 후 내부 주문을 즉시 변경하지 않고 Commerce Tool 성공을 확인한 뒤 최종 반영하도록 처리 순서를 변경함
- 상담 상세 화면에 Tool 이름, 시도 횟수, 상태, 오류 코드, 소요시간을 표시함
- 자취도우미와 RelayOps의 저장 경로·문서·출력을 프로젝트별로 분리함
- 제품 청사진을 계층별 책임과 도메인 발견 질문이 드러나는 v2로 갱신함
- AI 시작 문맥을 `AI_HANDOFF.md` 중심의 최소 패킷으로 줄임
- 제품 청사진을 채널톡 상태·안 읽음·메시지 수정·ALF 승인 문법에 맞춘 v3로 갱신함
- 상담 상태를 진행중·보류중·종료됨으로 정리하고 안 읽음·응답 필요·승인 상태를 분리함
- 담당자 배정, 고객 답변·내부 메모, 본인 WEB 메시지 수정, 승인 Queue를 운영 UI에 연결함
- 상담 상세 정책이 승인되었고 현재 시행 중인 문의 유형 정책만 표시하도록 수정함

### Verified

- `node --test`: LangGraph 테스트 3개를 포함한 총 27개 테스트 통과
- `EVAL_ENFORCE=1 npm run eval:ai`: Local Baseline 24건, Schema·의도·위험·행동·승인 100%, 승인 누락·금지 행동 0건
- `npm run eval:retrieval`: 정책 검색 12건 통과
- 브라우저: 취소 승인 전 거래 불변, 승인 후 Tool 1회 실행, 배송 읽기 전용 분석, 삭제 확인창, 모바일 화면 전환과 가로 넘침·콘솔 오류 없음

- `node --test`: Case 생명주기·관련 재문의·KPI를 포함한 총 24개 테스트 통과
- 기존 `data/relayops.db` 마이그레이션과 `PRAGMA foreign_key_check` 이상 없음
- 브라우저: 해결→종료 결과→종결 UI, 종료 후 관련 상담 버튼, KPI 이력 화면, 390px 가로 넘침·콘솔 오류 없음

- `npm run docs:check`: Case 생명주기·외부 처리·KPI 청사진과 AI 인수인계 문서 검사 통과

- `node --test test/support-analysis.test.mjs`: 저확신·분석 실패 상담원 이관을 포함한 4개 통과

- `node --test test/conversation-operations.test.mjs`: 외부 채널 삭제 권한·소프트 삭제·감사·Outbox 포함 4개 통과
- `npm test`: 서비스 E2E 2개를 포함한 총 22개 테스트 통과
- `npm run eval:ai`: Local Schema 100%, 의도 75%, 행동 79.17%, 승인 정확도 91.67%, 고위험 승인 누락 2건, 금지 행동 0건
- Gemini Provider Mock: 구조화 Schema·정책 근거·내부 메모 제외·사용량 메타데이터 파싱 통과
- `npm test`: Gemini 실제 호출을 제외한 총 20개 테스트 통과
- `npm test`: 메시지 삭제 통합 테스트를 포함한 총 17개 테스트 통과
- Playwright: 데스크톱 5단계 전환, 빠른 상담 선택, 모바일 목록→상담→업무 전환 통과
- Playwright: 1440px·390px 가로 넘침 없음, 로컬 아이콘 24개 렌더, 콘솔 오류 없음
- `node --test`: 상담 분석 3개를 포함한 총 14개 통합 테스트 통과
- 브라우저 검증: 배송 분석 결과·읽기 전용 업무 안내 표시, 390px 가로 넘침 없음, 콘솔 오류 없음

- `npm run docs:check`
- `npm run lifecycle:enter`: 인수인계 검사 및 진입 이벤트 기록 성공
- `npm run dev`: `predev` lifecycle 실행 후 `http://127.0.0.1:4173` 서버 시작
- `npm test`: 문서 사전 검사 후 통합 테스트 5개 통과
- `node --test`: Commerce Tool 성공·재시도·응답 유실·영구 실패 포함 5개 통합 테스트 통과
- 로컬 데모 승인 API: 외부 작업 ID `local-cancel-1`, Tool 실행 성공, 주문·결제·출고 상태 반영 확인
- 브라우저 검증: Tool 실행 UI 표시, 데스크톱·390px 모바일 가로 넘침 없음, 콘솔 오류 없음
- `node --test`: 기존 Commerce Tool 5개와 정책 검색 3개, 총 8개 통과
- `npm run eval:retrieval`: Top-1 100%, Recall@3 100%, Precision@3 65%, 근거 없음 재현율 100% (수제 12문항 기준)
- `node --test`: 기존 8개와 상담 운영 정합성 3개, 총 11개 통과
- 브라우저 검증: 데스크톱·390px 모바일 가로 넘침 없음, 현재 시행 정책 표시, 콘솔 오류 없음

## 0.1.0 - 2026-08-28

### Added

- 정규화 SQLite 스키마
- 상담·주문·취소 승인 운영 콘솔
- 주문 취소 승인·거절 API
- 멱등성, 감사 이벤트, Transactional Outbox
- 한국어 반응형 UI
- 주문 취소 및 배송 중 취소 차단 통합 테스트

### Fixed

- 시드 데이터와 신규 이벤트의 시간 형식을 UTC로 통일해 메시지 정렬 오류를 수정함

### Verified

- Node 통합 테스트 2개 통과
- 데스크톱·모바일 가로 넘침 없음
- 브라우저 콘솔 오류 없음
