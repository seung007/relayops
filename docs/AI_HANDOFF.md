# RelayOps AI 인수인계

마지막 갱신: 2026-10-26 (야간 위임, 브랜치 `crm-overnight`)
현재 단계: **설계 확정(결정사항 D31~D38). F0 인수 보강은 `f0-auth`(3f45d37), 야간 위임 P1~P7 첫 조각들은 `crm-overnight`(F0에서 갈라짐)에 구현·시험함. 둘 다 main 병합 전, 사용자 검토 대기.**

## 0. 판단 근거

판단 근거는 아래뿐이다(결정사항 D38). 지금 코드는 "지금 이렇게 돼 있다"는 사실 확인에만 쓰고, 코드가 설계서와 다르면 설계서가 맞다.

| 문서 | 무엇 |
|---|---|
| `docs/design/RelayOps_설계서.md` | 설계 기준 한 파일. 맨 위 0-3·0-4에 지금 위치와 남은 질문 |
| `docs/design/재구매유지_흐름.md` | 고객 관계 흐름의 9칸 |
| `research/relayops-expansion/자료실/01_결정사항.md` | 결정과 이유 |
| `docs/DOMAIN.md` 1절, `docs/PRODUCT_PLAN.md` 1절 | 고정 정의, 본질·문제 |

옛 기준 문서는 `docs/archive/옛기준/`, 옛 산출물은 `Claude outputs/`, 옛 Node 구현은 루트 `src/`·`public/`·`server.mjs`. 모두 판단 근거가 아니고 훅이 읽기를 막는다.

## 1. 지금 상태

- 설계: 첫 한 바퀴 범위는 설계서 7부 1장과 흐름 파일 끝 "③ 묶기·④ 성과 정의" 절(결정사항 D37).
- 코드: 설계 재정비 전에 만든 상담·취소 승인 흐름과 고객 의견 분석 일부가 있다. 새 결정 전까지 바꾸지 않는다. 지금 코드 상태는 설계서 3부 10장.
- 직원 로그인(F0, `f0-auth` 브랜치): 기본 설정은 지금 시연 그대로(머리글 방식, 인증 주소 404). 검증 설정 `f0`에서만 인증 주소 5개와 상태 확인 주소를 열고 나머지는 401/403으로 막는다. 계약 차이·역할 이전 2단계·"관리자 여부" 18곳 목록은 설계서 3부 1장, 부록 B-4·B-7·B-8, 7부 3장.
- 문서 검사: PC의 docs:check 실패 원인은 PC에만 있는 미추적 자료 폴더를 소스로 분류하는 것이며, 후속 조치는 F0 준비 문서 6절 10번(F0 범위 밖, 별도 승인 전 하지 않음).
- 작업 규칙: 사용자의 의문·교정 말에 교정 신호 등급을 붙여 실수 기록을 자동으로 남긴다(`docs/WORK_METHOD.md` 1장 첫머리, 16~19번).

## 2. 남은 일

| 할 일 | 상태 |
|---|---|
| 상담 열람·이어받기 규칙(팀 상담 전체 열람, 사유를 남기는 이어받기, 고객 가치 숨김) | 사용자 동의, 결정 장부·설계서 기록 전 |
| 승인 대기 장치 5개(장면 검사 3개, 넘기기 전 다른 도구 확인, 답 끝 "반영 안 된 것" 한 줄) | 사용자 승인 대기 |
| 문서 용어 검사(`docs:lint`)의 용어 규칙이 옛 용어 사전에서 온 것 | 새 기준(설계서 부록 E)과 맞출지 사용자 확인 대기 |
| 다음 설계(역할·승인·사건·모듈·이전·인프라 그림) | 사용자가 Codex와 상의해 정함 |

## 3. 다음 한 단계

사용자가 ① `f0-auth`의 F0 인수 보강, ② `crm-overnight`의 P1~P7 결과를 따로 검토하고 병합 여부와 "사용자 확인 필요" 목록(CHANGELOG 야간 위임 절)을 정한다. 이어서 할 구현을 고르면 그 묶음의 남은 조각부터 진행한다(아래 "야간 위임" 절의 "아직 없음").

재개 명령: `git fetch origin crm-overnight && git checkout crm-overnight && cd apps/backend && ./gradlew test --no-daemon`(Java 17·Docker 필요), `cd apps/ai && uv sync --group dev && uv run pytest`, `cd apps/web && npm ci && npx tsc --noEmit`, `node scripts/docs-check.mjs && node scripts/docs-lint.mjs`. 업무 주소를 직접 띄우려면 백엔드를 `--spring.profiles.active=f0,crm`으로 실행.

## 4. 승인 경계

- 실제 결제·쇼핑몰·메시징 서비스에는 사용자 승인 없이 요청하지 않는다.
- AI 확신도와 검색 성공만으로 자동 발송하지 않는다. 거래 상태를 바꾸는 업무는 사람 승인 아래 둔다.
- 커밋은 지시가 있을 때만, push는 사용자가 한다. 파일은 지우지 않고 보관 폴더로 옮긴다.

## 구현 진행 기록

2026-10-26 이전 구현·시험 일지는 옛 인수인계와 함께 `docs/archive/옛기준/AI_HANDOFF_2026-10-26까지.md`로 옮겼다(판단 근거 아님). 새 구현 기록은 이 절에 날짜별로 남긴다.

### 2026-10-26 직원 로그인 F0 (`f0-auth`)

- 추가: 보안 의존성 3개, 기본 설정 보안 규칙 명시, 마이그레이션 V24(직원 로그인 칸·역할 CHECK·새 `CX_MANAGER` 차단·`auth_events`·`login_attempts`)·V25(Spring Session 공식 스키마), 인증 주소 5개, f0 허용 목록 필터, f0 합성 시드, f0에서 취소·유예 종결 작업자 미생성(`@Profile("!f0")`)과 AI 호출 차단(`AiCallGate`).
- 실행 환경(클라우드 작업 공간): `apt-get update` 후 `openjdk-17-jdk-headless` 설치, `dockerd` 시작, `postgres:17-alpine` 받음. Gradle 플러그인 서버는 200이라 `~/.gradle/init.d` 설정은 만들지 않음. Maven Central이 가끔 429를 줘서 다시 실행함.
- 기준선(d43e86f, 깨끗한 작업 트리): Java 28파일 208개 통과·실패 0. `docs-check` 통과, `docs-lint` 오류 0·경고 50.
- 시험 결과와 문서 검사 결과는 `docs/CHANGELOG.md` Unreleased "직원 로그인 F0".
- 남은 위험(첫 구현 시점): 새 `CX_MANAGER` 차단은 로그인 정보가 있는 직원과 역할 변경에만 걸림. 실패 제한은 동시 요청 몇 건이 함께 통과할 수 있음. 기동 때 도는 고객 의견 파생 축 채우기(`VocAxesBackfill`)는 f0에서도 돎(외부 호출 없음). → 앞의 둘은 아래 인수 보강에서 고침.

### 2026-10-26 F0 인수 보강 (`f0-auth`)

- 고침: V26 새 `CX_MANAGER` 소속 전면 금지(사용자 결정 A, 기존 9개 시험은 시험 전용 도우미로 옛 행 재현), V27 로그인 시도 예약 → 확정(동시 요청 경합 제거). 내용·시험 결과는 `docs/CHANGELOG.md` "직원 로그인 F0 인수 보강".
- 실행 환경: `openjdk-17-jdk-headless` 설치, `dockerd` 시작. Docker Hub가 429를 줘서 `postgres:17-alpine`은 `mirror.gcr.io/library/postgres:17-alpine`을 받아 같은 이름으로 태그. Maven Central이 429를 줘서 `~/.gradle/init.d/maven-mirror.gradle`(작업 공간 전용, Google Maven Central 미러)을 둠. `TESTCONTAINERS_RYUK_DISABLED=true`. 저장소 파일은 바꾸지 않음.
- 사용자 확인 필요: 예약이 한도를 채운 순간의 짧은 거절(2초 다시 판정 → 429·`Retry-After` 1~2초·실패 기록 없음). 설계서 부록 B-4.
- 남은 조건(기록만, 설계서 7부 3장 "직원 로그인 묶음 뒤 남은 조건"): `VocAxesBackfill`이 f0에서도 돎, 합성 시드 비밀번호·해시 키 기본값은 f0 검증 전용, 운영 계정 초기 비밀번호 변경은 운영 전환 전 조건, 프록시 IP는 프록시·부하 분산기 뒤 배치 전 해결 조건.
- 문서 검사: PC의 docs:check 실패 원인(미추적 자료 폴더를 소스로 분류)은 그대로이며 후속 조치는 F0 준비 문서 6절 10번(F0 범위 밖).

### 2026-10-26 야간 위임 (`crm-overnight`, F0 인수 보강 3f45d37에서 갈라짐)

- 진행: P1 고객 상태(상태·타임라인 API), P2 관계 위험(점수·구간·위험 API, 회복 진입·확인 작업·가져가기·FAKE 회복 메시지), P3 소모품 재구매 흐름(진입·2단계 FAKE 발송·결과·메시지→문의 연결), P4 회사별 정책 색인 격리, P6 화면 `/crm` 최소 연결·합성 부하·백업 복원 리허설, P5 상담 유형 모델 첫 학습·`/ai/classify`. 계약은 설계서 부록 B-8 새 절 3개와 5부 3장 "첫 구현".
- 업무 주소는 `spring.profiles.active=f0,crm`일 때만 열린다. 기본 설정(머리글 방식)과 `f0`만 켠 설정은 바뀌지 않음.
- P7: `portfolio/2026-10-26/`에 슬라이드 15장·화면 녹화(자막)·캡처. 음성은 작업 공간에서 만들지 못함(README에 이유).
- 아직 없음: P2 자동 예약(f0 예약 0 조건과 충돌, 사용자 확인)·대표 예산 승인 경로(금액 한도 미정)·과거 날짜 정정 실행, P3 개선 과제 연결(기존 개선 과제 권한 매핑 미정)·상담 화면 표시·고객 링크 토큰 연결(고객 문의 시작 주소를 f0에서 여는 단계와 함께), P4 관련성 판정·추출 계보·Java→Python 판 빌드 연결과 사용 중 판 고정 전달, P5 실제 Python 호출·그림자 실행 작업(f0 AI 호출 0 조건), P6 화면 녹화 갱신·시각 디자인·정기 작업자·관측, P7 음성·성과 화면 녹화.
- Python 실행: `cd apps/ai && uv sync --group dev && uv run pytest`. 모델 다시 학습: `uv run python -m app.cstype.train --out models/cstype --code-version <sha>`.

## 작업 종료 체크리스트

1. 변경 범위에 맞는 시험을 실행했나
2. `npm run docs:all`을 실행했나
3. 중요한 변경을 `docs/CHANGELOG.md`의 `Unreleased`에 적었나
4. 현재 상태나 다음 단계가 바뀌었으면 이 문서를 고쳤나
5. 설계 선택이 바뀌었으면 결정 장부와 설계서의 해당 절을 고쳤나
6. 이번 작업에서 받은 교정이 모두 `docs/WORK_METHOD.md` 1장에 있나
