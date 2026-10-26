# RelayOps AX SaaS

> **옛 전제 · 대체 예정 (2026-10-22)** — 옛 소개 문구. 제품 정의는 `docs/DOMAIN.md` 1절(고객 관계를 고객 단위로 관리하는 B2B SaaS CRM)이 기준이고, 아래 범위는 이미 만든 MVP 1(첫 접점인 문의 처리)의 실행 범위.

채널톡 ALF의 공개된 이커머스 상담 업무 흐름을 참고해 좁게 재구성한 한국어 운영 SaaS입니다.
현재 범위는 `고객 상담 → 주문 조회 → 취소 승인 요청 → 승인/거절 → 주문·결제·출고 상태 반영 → 감사 기록`입니다.

채널톡의 브랜드, 비공개 API, 내부 구조를 복제하지 않습니다.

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

## Node 참조 구현 실행

Node.js 22.5 이상이 필요하며 외부 패키지 설치는 없습니다.

```powershell
cd channel-ops-ax
npm run dev
```

기본 주소는 `http://127.0.0.1:4173`입니다.

테스트:

```powershell
npm test
```

상담 분석 평가:

```powershell
npm run eval:ai
```

기본값은 규칙 기반 Local Baseline이다. 실제 Gemini 평가는 `AI_PROVIDER=gemini`, `GEMINI_API_KEY`를 서버 환경변수로 설정한 뒤 같은 명령을 실행한다. 실제 고객 데이터는 평가 입력에 사용하지 않는다.

데모 DB를 초기화하려면 서버를 종료한 뒤 `data/relayops.db`만 삭제하고 다시 실행합니다.

### Java 백엔드만 실행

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

## 현재 데이터 경계

- RDB 원본: 조직, 권한, 고객, 상품, 주문, 품목, 결제, 출고, 상담, 메시지, 정책 버전, 태스크 버전, 실행, 클레임, 승인, 감사, Outbox
- 현재 검색 기준선: 승인된 정책 청크를 검색하는 SQLite FTS와 출처 메타데이터
- 이후 Tool: 실시간 주문·결제·재고·배송 조회와 변경
- RAG 배제: 개인정보, 인증정보, 실시간 거래 상태, 폐기 정책

## 구현 원칙

- 외부 변경 작업은 멱등키로 중복 실행을 방지합니다.
- 금전 상태 변경 전에 사람 승인을 둡니다.
- 주문·품목·결제·출고 상태를 한 트랜잭션에서 변경합니다.
- 도메인 이벤트를 Outbox에 함께 기록해 Hook 자동화의 유실을 막습니다.
- AI 분석은 공통 계약 아래 Local Baseline과 Gemini Provider를 교체할 수 있으며, 거래 변경은 계속 사람 승인과 제한된 도구를 거칩니다.

상세 범위는 [요구사항 명세](docs/REQUIREMENTS.md), ERD는 [도메인 문서](docs/DOMAIN.md) 9-2절, 구현 순서는 [적합성 대조표](docs/IMPLEMENTATION_GAP_AUDIT.md) 6절에 있습니다.
