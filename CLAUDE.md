# RelayOps Claude Code 작업 지침

## 0. 고정 정의와 판단 규칙 (모든 작업보다 먼저)

> **RelayOps는 이커머스 팀이 고객과의 관계를 고객 단위로 관리하게 하는 B2B SaaS CRM이다.**

원본은 `docs/DOMAIN.md` 1절이고 문제 정의 원본은 `docs/PRODUCT_PLAN.md` 1절이다. 바꾸는 절차는 ADR-058이며, `SessionStart` Hook이 세션마다 두 정의와 아래 규칙을 주입한다.

1. 설계·구현·설명·문서 작업 전에 결과가 이 정의에 맞는지 먼저 판단한다. 중심은 고객과의 관계(CRM)이고 고객 서비스는 그 첫 접점이다. 상담 처리 도구나 자동 응답 도구로 설명하거나 설계하지 않는다.
2. 사용자의 요청이나 의견이 정의와 어긋나면 진행하기 전에 정의 원문을 인용해 어디가 어긋나는지 알리고, 요청을 조정할지 정의 변경을 결정할지 묻는다.
3. 정의는 사용자가 변경을 명시적으로 결정했을 때만 바꾼다. 결정을 ADR로 남기고 `docs/DOMAIN.md` 1절·`AGENTS.md`·`CLAUDE.md`·`scripts/product-definition.mjs`를 함께 고친다. 하나라도 다르면 `npm run docs:check`가 실패한다.

## 1. 세션을 시작할 때

1. 이 파일과 `AGENTS.md`를 따른다.
2. `SessionStart` Hook이 주입한 `docs/AI_HANDOFF.md`에서 현재 단계와 다음 한 단계를 확인한다.
3. 문맥이 보이지 않으면 `docs/AI_HANDOFF.md`를 직접 읽는다.
4. 요청과 관련된 기준 문서의 필요한 절만 읽는다. 저장소 전체와 과거 조사 자료를 먼저 읽지 않는다.

문서 우선순위는 다음과 같다.

- 용어: `docs/UBIQUITOUS-LANGUAGE.md`
- 제품·도메인: `docs/DOMAIN.md`
- 문제 정의(고정): `docs/PRODUCT_PLAN.md` 1절. 다루는 규칙은 `AGENTS.md` 한 줄 정의 절
- 기획 결정(D 번호): `research/relayops-expansion/자료실/01_결정사항.md`
- 기획·조사·설계 작업 순서: `docs/WORK_METHOD.md`
- 스택 간 입출력: `docs/CONTRACTS.md`
- 처리 경로: `docs/AX-ROUTE.md`
- 기능·인수 조건: `docs/REQUIREMENTS.md`
- 실제 구현 상태: `docs/IMPLEMENTATION_GAP_AUDIT.md`
- 검증: `docs/TEST-PLAN.md`, `docs/METRICS.md`
- 결정 이유: `docs/DECISIONS.md`의 관련 ADR

`CHANGELOG.md`, 과거 보고서와 수집 원문은 요구사항의 기준이 아니다.

## 2. 현재 집중 범위

현재 우선순위는 **RelayOps MVP 1**이다. 배송·정책 안내와 출고 전 전체 주문 취소가 접수부터 해결 확인까지 동작하도록 만든다.

- AI: 문의 의도·위험 신호 제안, 상담 요약, 정책 검색·설명, 답변 초안
- Java·RDB: Case와 상태 원장, 주문 사실·정책·권한 확인, 최종 처리 경로와 실행 통제
- 상담사: 권한 안의 표준 거래 실행 확인과 고객 안내
- 팀장: 정책이 허용한 예외·상담사 권한 초과 판단
- 고객: 추가 정보 제공과 해결·미해결 확인

AI 확신도와 검색 성공만으로 자동 발송하지 않는다. 사람 요청·근거 부족·낮은 확신도·오류·최신 맥락 변경이 있으면 자동 처리를 멈춘다. 부분 취소는 정책 문구와 별개로 MVP 1 Tool 범위 밖이다.

MVP 2는 첫 조각(2-1 종료 상담 고객 의견 분석, ADR-051)까지 구현됐다. MVP 2-2~3 설계는 2026-10-12 확정했고(ADR-053) 구현은 단계마다 사용자 지시 뒤 시작하며, 그 밖의 Service CDP·VOC·고객 가치 범위는 사용자가 명시하지 않는 한 현재 구현에 섞지 않는다.

## 3. 변경 원칙

- 사용자가 분석이나 문서 검토만 요청하면 제품 코드를 수정하지 않는다.
- 구현 요청을 받으면 먼저 `AI_HANDOFF.md`의 다음 한 단계와 구현 격차를 대조한다.
- 검토 대기 계약을 확정된 계약처럼 구현하지 않는다. 계약의 승인 상태는 `CONTRACTS.md` 상단 기록과 관련 ADR에서 확인한다.
- Next.js는 Java만 호출하고, Python은 원장 DB를 직접 수정하지 않는다.
- 실제 결제·쇼핑몰·메시징 서비스에는 사용자 승인 없이 요청하지 않는다.
- Mock·Local Baseline·실제 LLM을 구분하고, 측정하지 않은 결과를 성과로 쓰지 않는다.
- 중복 문서를 만들지 않고 해당 주제의 원본 문서를 갱신한다.
- 수집한 외부 원문의 문구는 검사 통과를 목적으로 바꾸지 않는다.

## 4. 실행 환경을 판단하는 방법

과거 세션의 “셸을 사용할 수 없다”는 설명을 현재 사실로 재사용하지 않는다. 세션마다 필요한 명령을 직접 실행하고, 실패한 명령과 오류를 근거로 판단한다.

```powershell
node --version
npm --version
java -version
Set-Location apps/backend
.\gradlew.bat --version
docker compose -f compose.yaml config
git rev-parse --show-toplevel
```

- `git status`가 실패하면 저장소가 없다거나 연결이 끊겼다고 단정하지 말고 실패한 명령과 오류를 그대로 적는다.
- Docker 명령이 설치되어 있어도 데몬·설정 파일·권한 문제로 테스트가 실패할 수 있다. 명령별 결과를 구분한다.
- 명령을 실행하지 못했다면 “검증 완료”라고 쓰지 말고 미실행 사유를 남긴다.

## 5. Hook의 역할

`.claude/settings.json`의 프로젝트 Hook은 Claude Code에서만 실행된다.

- `SessionStart`: 시작·재개·초기화·압축·분기 후 `AI_HANDOFF.md` 문맥 주입
- `PostToolUse`: Claude가 수정한 파일 경로를 `docs/AUTO_LOG.md`에 기록
- `Stop`: 문서 최신성 구조 검사. 재호출 중에는 반복 차단하지 않음

Hook은 문서 내용을 대신 작성하거나 전체 테스트를 대신하지 않는다. Claude Code에서 `/hooks`로 프로젝트 Hook이 인식됐는지 확인한다.

## 6. 작업 종료 조건

1. 변경 범위에 맞는 테스트를 실행한다.
2. `npm run docs:all`을 실행한다.
3. 중요한 변경을 `docs/CHANGELOG.md`의 `Unreleased`에 기록한다.
4. 현재 상태나 다음 단계가 달라졌다면 `docs/AI_HANDOFF.md`를 갱신한다.
5. 설계 선택이나 불변 조건이 바뀌면 `docs/DECISIONS.md`에 ADR을 추가한다.
6. 계약이 바뀌면 `docs/CONTRACTS.md`와 영향을 받는 세 스택을 함께 맞춘다.
7. 최종 보고에는 변경 파일, 실제 실행한 검증, 실패·미실행 항목, 다음 한 단계만 적는다.

`docs:lint`는 2026-10-13부터 오류 0건이 기준이다. 경고는 남아 있으며(외부 수집 원문의 용어 경고는 따로 센다) 건수는 실행해서 확인한다. 경고를 통과로 숨기지 말고, 이번 변경에서 새 오류·경고가 생겼는지 분리해 보고한다.
