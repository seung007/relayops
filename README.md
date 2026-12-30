# RelayOps

AI 기반 고객 문의 분류·응대 자동화 백엔드입니다. 설계와 검증은 혼자 했고, 구현은 AI 코딩 도구로 했습니다.

AI에게는 100건 중 95건 이상 맞힐 수 있는 문의만 맡깁니다. 그 아래는 넘긴 사유와 요약을 붙여 상담사에게 보내서, 상담사가 처음부터 다시 묻지 않게 합니다. 분류 시험에서는 상담사에게 넘어가는 문의가 91.7%에서 49.3%로 줄었고, 줄어든 비율로 치면 46%입니다.

실제 고객사는 없습니다. 합성 데이터와 가짜 외부 시스템으로 시험했습니다.

## 문의 한 건이 지나는 5단계

| 단계 | 하는 일 | 지금 상태 |
|---|---|---|
| 1 접수 | 문의와 할 일을 한 트랜잭션으로 저장하고 바로 응답 | 구현 |
| 2 AI 상담 | 유형 분류, 정책 근거 검색, 근거 판정. 확신도가 회사 설정(기본 0.70)보다 낮으면 넘김 | 구현. 새 분류 모델의 서비스 연결은 설계 |
| 3 이관 | 넘긴 사유, AI 분석 요약, 영업시간 기준 처리 기한을 붙여 상담사에게 | 구현 |
| 4 해결 | 환불은 같은 요청 번호로 한 번만 | 발송 쪽 구현, 환불 쪽 설계 |
| 5 종결 | 고객 답이 없으면 11시간 뒤 확인, 1시간 더 없으면 닫기 | 설계 |

AI는 유형, 근거, 요약까지만 냅니다. 자동 답변과 환불은 업무 서버 규칙이 정합니다.

## 확인한 것

| 무엇 | 결과 | 조건 |
|---|---|---|
| AI가 끝낸 문의 | 8.3% → 50.7%, 맡긴 문의 정답률 96.8% | 합성 문의 6,720건, 시험 1,120건, 한 번 실행, 서비스 연결 전. 재현 코드 정리 중 |
| 분류기 비교 | 키워드 규칙부터 임베딩 모델까지 9가지 중 multilingual-e5-small + SVM 선택. 한 건 약 6~9ms | 같은 시험 1,120건. 재현 코드 정리 중 |
| 문의 10배 몰림 | 분석까지 최대 시간 281초 → 47초, 처리량 2.2배, 빠진 할 일 0건 | kind 한 대(CPU 2개, 7GB), 초당 5건 → 50건 3분, 문의 9,899건, 2번 실행 |
| 워커 이어받기 | 결과를 모르는 요청 1,664건을 같은 번호로 다시 물어 번호당 1건 | 가짜 발송 대행사, 결과 미상 주입 |

AI 서버를 1개에서 3개로 늘려도 처리량은 분당 1,170에서 1,188로 거의 그대로였습니다. 워커가 AI 응답을 기다리느라 CPU를 쓰지 않아서, CPU 기준 확장으로는 늘지 않았던 겁니다. 워커를 3개로 늘려 풀었습니다.

시험 도구: `tools/observability/k6-cs-burst.js`, `cs-burst-report.sql`

출발값 8.3%를 낸 비교 5가지와 "95% 이상 맞히는 문턱" 규칙은 `apps/ai/app/cstype/train.py`에 있습니다.
이 문턱은 분류 시험에서 쓰는 기준이고, 지금 서비스가 상담사에게 넘길 때 쓰는 확신도 기준은 회사 설정값(기본 0.70)입니다.

## 구조

- Spring Boot 업무 서버 2개 고정. 접수, 판정, 이관
- 대기열 워커 1~3개. `SELECT ... FOR UPDATE SKIP LOCKED`로 할 일을 꺼내고, 실행권으로 늦게 깨어난 워커의 쓰기를 막음
- FastAPI AI 서버 1~3개. 분류, 가드레일
- PostgreSQL. 상담, 메시지, 할 일. 메시지 시스템을 따로 두지 않고 할 일을 DB 표에 둠
- Next.js 화면 (Vercel)
- 관측: Prometheus, Alloy, Loki, Zipkin, Grafana

설계만 한 것은 대기 건수 기준 워커 자동 확장(KEDA), 대기 DB, Jenkins 배포, 외부 LLM 요약, 가짜 결제 대행사, 자동 배정입니다.

## 실행

PostgreSQL과 세 프로세스를 이 순서로 띄웁니다.

```powershell
# 1. PostgreSQL
cd apps/backend
docker compose up -d postgres

# 2. Python AI
cd ../ai
uv sync
uv run uvicorn app.main:app --reload --port 8000

# 3. Java API (새 터미널)
cd apps/backend
$env:RELAYOPS_AI_ENABLED='true'
.\gradlew.bat bootRun

# 4. Next.js (새 터미널)
cd apps/web
npm install
npm run dev
```

화면은 `http://127.0.0.1:3000`에서 열립니다. 기본 AI는 로컬 규칙이라 키 없이 돌아갑니다. Gemini 연동도 만들어 두었지만 운영 경로에서는 쓰지 않습니다. 써 보려면 Python 프로세스에 `AI_PROVIDER=gemini`와 `GEMINI_API_KEY`를 넣으면 됩니다.

검증:

```powershell
cd apps/backend
.\gradlew.bat test

cd ../ai
uv run pytest -q

cd ../web
npm run build
```

## 6분 몰림 시험 다시 돌리기

평소 1분, 평소의 10배로 3분, 회복 2분 순서로 문의를 넣습니다. 접수 실패율이 0.1%를 넘으면 실패로 봅니다.

```powershell
k6 run -e BASE=http://127.0.0.1:18892 -e EDGE=<입구 비밀값> -e ORG=<회사 id> -e RATE=5 tools/observability/k6-cs-burst.js
```

끝난 뒤 `tools/observability/cs-burst-report.sql`로 처리되지 않고 남은 할 일 수를 셉니다.

## 스택

Java · Spring Boot · PostgreSQL · Python · FastAPI · Kubernetes(kind) · Next.js
