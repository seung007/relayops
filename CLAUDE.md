# RelayOps Claude Code 작업 지침

@AGENTS.md

## 0. 고정 정의와 매 턴 규칙

> **RelayOps는 이커머스 팀이 고객과의 관계를 고객 단위로 관리하게 하는 B2B SaaS CRM이다.**

정의 원본·판단 규칙 셋·바꾸는 절차는 위에서 불러온 `AGENTS.md` "한 줄 정의" 절에 있다(ADR-058). 여기에 다시 적지 않는다.
매 턴 지키는 핵심 규칙은 `.claude/rules/00-core.md`(자동 적용)이고, 주제 규칙은 파일 경로·요청 단어·저장 검문으로 붙는다(ADR-059, 5절).

## 1. 세션을 시작할 때

1. 이 파일과 `AGENTS.md`(맨 위에서 불러옴), `.claude/rules/00-core.md`를 따른다.
2. `SessionStart` Hook이 주입한 `docs/AI_HANDOFF.md`에서 현재 단계와 다음 한 단계를 확인한다.
3. 문맥이 보이지 않으면 `docs/AI_HANDOFF.md`를 직접 읽는다.
4. 요청과 관련된 기준 문서의 필요한 절만 읽는다. 저장소 전체와 과거 조사 자료를 먼저 읽지 않는다.

문서 우선순위는 다음과 같다.

- 용어: `docs/UBIQUITOUS-LANGUAGE.md`
- 제품·도메인: `docs/DOMAIN.md`
- 문제 정의: `docs/PRODUCT_PLAN.md` 1절(문장은 그대로, 설계는 시스템 중심 — 결정사항 D13). 다루는 규칙은 `AGENTS.md` 한 줄 정의 절
- 설계 작업 규칙: `.claude/rules/design-decisions.md`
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

지금은 **설계 단계**다(2026-10-17 전체 재설계, 10-20 MVP 재정의, 10-22 "설계의 본질은 시스템" — 결정사항 D12~D15).

- 설계 순서: ① 입장별 상황 → ② 해결 흐름 9칸 → ③ 묶기 → ④ 성과 정의 → ⑤ MVP → 그 뒤 AI·백엔드·대용량·인프라. 형식과 판정 기준은 `.claude/rules/design-decisions.md`.
- 시범 대분류는 재구매·유지. 설계 새 판(v7 등)을 만들지 않고 결정 하나씩 기준 문서에 합친다.
- 구현은 설계 결정과 사용자 지시 뒤에 시작한다. 이미 구현된 MVP 1 흐름과 MVP 2 첫 조각(현재 상태는 `AI_HANDOFF.md`)은 새 결정 전까지 코드에서 바꾸지 않는다.
- 계속 유효한 안전 규칙: AI 확신도와 검색 성공만으로 자동 발송하지 않는다. 사람 요청·근거 부족·낮은 확신도·오류·최신 맥락 변경이 있으면 자동 처리를 멈춘다. 거래 상태를 바꾸는 업무는 사람 승인 아래 둔다.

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

## 5. Hook과 규칙의 역할

`.claude/settings.json`의 프로젝트 Hook은 Claude Code에서만 실행된다. Cowork에서는 같은 규칙을 mod(`tools/cowork-mod/relayops-rules/`)가 건다.

- `SessionStart`: 고정 정의와 `AI_HANDOFF.md`(구현 진행 기록 절만 빼고) 주입, 규칙 주입 기록 초기화
- `UserPromptSubmit`: 요청 단어로 주제 규칙과 `WORK_METHOD.md` 1장 관련 줄 주입(`scripts/rules-check.mjs prompt`)
- `PreToolUse`(Write·Edit): 저장할 문서의 9칸 흐름·결정 기록·근거 경로·본문 번호 검사, 실패하면 저장을 막음
- `PostToolUse`: Claude가 수정한 파일 경로를 `docs/AUTO_LOG.md`에 기록
- `Stop`: 문서 최신성 구조 검사. 재호출 중에는 반복 차단하지 않음
- 규칙 원본은 `.claude/rules/`. 고치면 `npm run rules:build`로 mod 사본을 다시 만든다(`docs:check`가 어긋남을 잡음)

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
