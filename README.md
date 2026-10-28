# RelayOps

> **RelayOps는 이커머스 팀이 고객과의 관계를 고객 단위로 관리하게 하는 B2B SaaS CRM이다.**

주문·메시지·후기·반품·상담 기록을 한 고객의 타임라인으로 잇고, 고객이 지금 어느 단계인지와 관계가 나빠지고 있는지를 계산해, 재구매 안내나 관계 회복 같은 흐름을 움직입니다. 문의 응대는 이 관계 기록의 첫 접점이고, 이미 만든 상담 자동 답변은 보조 기능입니다. 돈과 고객 권리가 걸린 결정은 사람이 승인합니다.

## 문서

| 문서 | 내용 |
|---|---|
| [설계서](docs/design/RelayOps_설계서.md) | 설계 기준 한 파일. 전체 그림, 업무 규칙, 시스템 약속, 화면, AI·머신러닝, 운영, 구현 범위 |
| [재구매·유지 흐름](docs/design/재구매유지_흐름.md) | 고객 관계 흐름의 9칸 |
| [결정 장부](research/relayops-expansion/자료실/01_결정사항.md) | 사용자가 정한 결정과 이유 |
| [문서 지도](docs/README.md) | 나머지 문서 목록 |

옛 기준 문서(문의 처리 중심이던 시기의 요구사항·계약·용어 사전 등)는 `docs/archive/옛기준/`에 보관했고 판단 근거로 쓰지 않습니다(결정사항 D38).

## 지금 상태

설계는 확정됐고 구현 전입니다. 아래 실행 방법은 설계 재정비 전에 만든 코드(상담 → 주문 조회 → 취소 승인 → 상태 반영 → 감사 기록)를 띄우는 방법입니다. 지금 코드의 상태는 설계서 3부 10장에 있습니다.

## 목표 스택 MVP 1 실행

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

## 공개 데모: Vercel 화면 + 사용자 PC (2026-10-29 지금 선택)

실제 CRM 두 앱(`apps/web`·`apps/customer`)은 Vercel에 두고, Java·PostgreSQL·Python은 사용자 PC에서 합성 Compose로 돌려 Cloudflare Quick Tunnel로 PC의 제한 입구 하나만 잇는다. 무료 단일 VM은 나중에 고를 수 있는 길로 남긴다.

```powershell
powershell -ExecutionPolicy Bypass -File .\deploy\pc\preflight.ps1
powershell -ExecutionPolicy Bypass -File .\deploy\pc\start.ps1    # 직원 18880 · 고객 18881 · 공개 입구 18890(이 PC 안)
powershell -ExecutionPolicy Bypass -File .\deploy\pc\tunnel.ps1   # 터널 주소 → Vercel 두 앱 RELAYOPS_BACKEND_URL
powershell -ExecutionPolicy Bypass -File .\deploy\pc\stop.ps1     # 자료는 남음
```

시연 DB 복원·IntelliJ 실행·Vercel 환경 변수·확인 순서는 `docs/DEPLOYMENT.md` 16·17장. 아래 PC 시연 모드는 옛 머리글 방식 시연이다.

## PC 시연 모드 (Windows Docker Desktop)

검토자에게 사이트를 보여 줄 때 쓴다. PC에 Java·Python(uv)을 깔지 않고 Docker Compose로 전부 띄운다(postgres·ai·backend·web·customer·기본 인증 caddy). 데이터는 합성 세계 v1(시드 20261006)뿐이다.

필요한 것: Docker Desktop(Compose v2.24 이상, 실행 중), Node 22, 선택: cloudflared(외부 주소)

```powershell
# 저장소 루트에서. 비밀번호는 검토자에게 따로 알려 준다(파일·로그에 남지 않음)
$env:DEMO_PASSWORD = "검토용-비밀번호"
npm run demo:up          # 처음에는 이미지 빌드·세계 v1 생성·수집·의견 분석까지 10~20분
npm run demo:down        # 컨테이너·터널 끄기(데이터는 남음)
npm run demo:down -- --reset   # 데이터까지 지우고 처음부터
```

- 끝나면 콘솔(이 PC `http://127.0.0.1:8088`)과 고객 화면(`http://127.0.0.1:8089`) 주소, cloudflared가 있으면 외부 주소 두 개(`https://….trycloudflare.com`), 시연 고객 번호를 출력한다. 기본 인증 사용자는 `demo`.
- 역할은 콘솔 각 화면 위 "작업자" 목록에서 고른다: 팀장(1)·상담사(2)·CS/CX 관리자(3)·기획자(4).
- 외부 주소 없이 이 PC에서만: `npm run demo:up -- --no-tunnel`. cloudflared 설치: `winget install Cloudflare.cloudflared`.
- 상담 분석은 Local Baseline, 고객 의견 분석은 세계 v1 정답 분석기(`world-gold`). 실제 Gemini를 부르지 않는다.
- 검토자가 볼 화면 순서는 `docs/DEPLOYMENT.md` 11절.

문제 해결

| 증상 | 확인 |
|---|---|
| `DEMO_PASSWORD가 없어 시작하지 않습니다` | 같은 PowerShell 창에서 `$env:DEMO_PASSWORD = "…"` 뒤 다시 실행 |
| `docker compose를 찾지 못했습니다` | Docker Desktop을 켜고 `docker compose version`이 2.24 이상인지 확인 |
| 8088·8089 포트 사용 중 | `$env:DEMO_CONSOLE_PORT = "9088"; $env:DEMO_CUSTOMER_PORT = "9089"` 뒤 다시 실행 |
| 이미지 빌드 중 네트워크 오류 | 회사망 프록시면 Docker Desktop 설정의 프록시를 확인하고 다시 실행(이미 받은 단계는 재사용) |
| 외부 주소가 안 나옴 | `cloudflared --version` 확인. 없으면 위 설치 명령, 있으면 출력된 수동 명령으로 직접 연다 |
| 화면이 비어 있음 | `docker compose -p relayops-demo logs backend` 확인. 처음부터: `npm run demo:down -- --reset` 뒤 `npm run demo:up` |

## CI/CD와 데모 서버

- CI: PR과 `main` 반영마다 GitHub Actions가 Java·Python·web 검사와 Node 참조 회귀를 병렬로 실행합니다(`.github/workflows/ci.yml`).
- CD: CI가 통과하면 이미지 3개를 GHCR에 올리고 EC2 1대의 Docker Compose 구성(`deploy/`)으로 배포합니다. 상태 확인에 실패하면 직전 버전으로 자동 되돌립니다.
- 데모 서버는 기본 인증 뒤의 비공개 환경입니다. 절차는 `docs/DEPLOYMENT.md`, 구성 선택 이유와 측정은 `docs/DECISIONS.md` ADR-050에 있습니다.

## Java 백엔드만 실행


IntelliJ에서 `apps/backend`를 Gradle 프로젝트로 열거나 다음 명령으로 실행합니다.

```powershell
cd apps/backend
docker compose up -d
.\gradlew.bat bootRun
```

Docker Compose 플러그인 대신 독립 실행 파일을 사용한다면 `docker-compose up -d`를 실행합니다. 백엔드 기본 주소는 `http://127.0.0.1:8080`입니다.

PostgreSQL 통합 테스트:

```powershell
.\gradlew.bat test
```

## 구현 원칙

- 외부 변경 작업은 멱등키로 중복 실행을 막습니다.
- 금전 상태 변경 전에 사람 승인을 둡니다.
- 주문·품목·결제·출고 상태를 한 트랜잭션에서 바꿉니다.
- 도메인 이벤트를 Outbox에 함께 기록해 후속 처리의 유실을 막습니다.
- AI 분석은 Local Baseline과 Gemini를 바꿔 쓸 수 있고, 거래 변경은 사람 승인과 제한된 도구를 거칩니다.

다른 회사 제품의 브랜드, 비공개 API, 내부 구조를 복제하지 않습니다. 루트의 `src/`·`public/`·`server.mjs`는 옛 Node 참고 구현이라 판단 근거가 아닙니다.
