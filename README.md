# RelayOps

AI 기반 고객 문의 분류·응대 자동화 백엔드. 1인 설계와 검증, 구현은 AI 코딩 도구.

AI에게는 100건 중 95건 이상 맞힐 수 있는 문의만 맡기고, 그 아래는 넘긴 사유와 요약을 붙여 상담사에게 보냅니다. 분류 시험에서 상담사에게 넘어가는 문의는 91.7%에서 49.3%로 줄었습니다. 줄어든 비율로 치면 46%입니다.

실제 고객사 없이 합성 데이터와 가짜 외부 시스템으로 시험했습니다.

## 문의 한 건이 지나는 5단계

| 단계 | 하는 일 | 지금 상태 |
|---|---|---|
| 1 접수 | 문의와 할 일을 한 트랜잭션으로 저장하고 바로 응답 | 구현 |
| 2 AI 상담 | 유형 분류, 정책 근거 검색, 근거 판정. 확신도 0.65 미만이면 넘김 | 구현. 새 분류 모델의 서비스 연결은 설계 |
| 3 이관 | 넘긴 사유, AI 분석 요약, 영업시간 기준 처리 기한을 붙여 상담사에게 | 구현 |
| 4 해결 | 환불은 같은 요청 번호로 한 번만 | 발송 쪽 구현. 환불 쪽은 설계 |
| 5 종결 | 고객 답이 없으면 11시간 뒤 확인, 1시간 더 없으면 닫기 | 설계 |

AI는 유형, 근거, 요약까지만 냅니다. 자동 답변과 환불은 업무 서버 규칙이 정합니다.

## 확인한 것

| 무엇 | 결과 | 조건 |
|---|---|---|
| AI가 끝낸 문의 | 8.3% → 50.7%, 맡긴 문의 정답률 96.8% | 합성 문의 6,720건, 시험 1,120건, 한 번 실행, 서비스 연결 전 |
| 분류기 비교 | 키워드 규칙부터 임베딩 모델까지 9가지 중 multilingual-e5-small + SVM 선택. 한 건 약 6~9ms | 같은 시험 1,120건 |
| 문의 10배 몰림 | 분석까지 최대 시간 281초 → 47초, 처리량 2.2배, 빠진 할 일 0건 | kind 한 대(CPU 2개, 7GB), 초당 5건 → 50건 3분, 문의 9,899건, 2번 실행 |
| 워커 이어받기 | 결과를 모르는 요청 1,664건을 같은 번호로 다시 물어 번호당 1건 | 가짜 발송 대행사, 결과 미상 주입 |

AI 서버를 1개에서 3개로 늘려도 처리량은 분당 1,170에서 1,188로 거의 같았습니다. 워커가 AI 응답을 기다리느라 CPU를 쓰지 않아 CPU 기준 확장이 늘지 않은 것이었고, 워커를 3개로 늘려 풀었습니다.

시험 도구: `tools/observability/k6-cs-burst.js`, `cs-burst-report.sql`

분류기 9가지 비교(e5-small + SVM 포함)는 재현 코드를 정리하는 중입니다. 지금 저장소에는 그 이전 단계인 비교 5가지와 "95% 이상 맞히는 문턱" 규칙이 `apps/ai/app/cstype/train.py`에 있고, 8.3%가 이 단계의 결과입니다.

## 구조

- Spring Boot 업무 서버 2개 고정. 접수, 판정, 이관
- 대기열 워커 1~3개. `SELECT ... FOR UPDATE SKIP LOCKED`로 할 일을 꺼내고, 실행권으로 늦게 깨어난 워커의 쓰기를 막음
- FastAPI AI 서버 1~3개. 분류, 가드레일
- PostgreSQL. 상담, 메시지, 할 일. 메시지 시스템을 따로 두지 않고 할 일을 DB 표에 둠
- Next.js 화면 (Vercel)
- 관측: Prometheus, Alloy, Loki, Zipkin, Grafana

설계만 한 것: 대기 건수 기준 워커 자동 확장(KEDA), 대기 DB, Jenkins 배포, 외부 LLM 요약, 가짜 결제 대행사, 자동 배정

## 실행

세 프로세스와 PostgreSQL을 다음 순서로 실행합니다.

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

Next.js 기본 주소는 `http://127.0.0.1:3000`입니다. 로컬 규칙 기준선은 별도 키 없이 동작합니다. Gemini를 사용하려면 Python 프로세스에 `AI_PROVIDER=gemini`와 `GEMINI_API_KEY`를 설정합니다. 무료 등급 평가 방법은 `apps/ai/app/evaluation/support_analysis.py` 상단 설명을 따릅니다.

검증:

```powershell
cd apps/backend
.\gradlew.bat test

cd ../ai
uv run pytest -q

cd ../web
npm run build
```

## 스택

Java · Spring Boot · PostgreSQL · Python · FastAPI · Kubernetes(kind) · Next.js
