# AI 및 SaaS Lifecycle 자동화

마지막 갱신: 2026-08-28

## 1. 목적

- SaaS 개발을 시작할 때 최신 인수인계 문서가 있는지 자동 확인한다.
- AI가 파일을 수정하면 변경 흔적을 남긴다.
- AI가 종료하기 전에 코드와 문서가 함께 갱신됐는지 검사한다.
- 다른 AI가 이전 대화 없이도 현재 상태부터 이어서 작업하게 한다.

## 2. Plugin Life 확인 결과

`Plugin Life`라는 이름의 공식 설치형 자동화 제품은 확인하지 못했다.
검색에서 확인된 Life of Arjav의 Claude Code Setup Guide는 플러그인·Skills·MCP·Hooks를 프로젝트 성격에 맞게 구성하는 방법을 설명한다.

- [Life of Arjav Claude Code Setup Guide](https://arjavjain.org/posts/the-claude-code-setup-guide)
- [Claude Code 공식 Hooks 가이드](https://code.claude.com/docs/en/hooks-guide)

따라서 이 프로젝트는 출처가 불명확한 실행 파일을 설치하지 않고 같은 목적의 lifecycle을 저장소 안에 구현한다.

## 3. 자동 실행 지점

| 시점 | 실행 | 결과 |
|---|---|---|
| `npm run dev` 직전 | `predev` | 문서 검사, `saas.enter` 기록 |
| `npm start` 직전 | `prestart` | 문서 검사, `saas.enter` 기록 |
| `npm test` 직전 | `pretest` | 문서 최신성 검사 |
| Claude Code 세션 시작·재개·압축 후 | `SessionStart` | `AI_HANDOFF.md` 문맥 주입 |
| Claude Code가 파일 수정 후 | `PostToolUse` | `AUTO_LOG.md`에 파일 경로 기록 |
| Claude Code 작업 종료 전 | `Stop` | 문서가 오래됐으면 종료 차단 |

## 4. 구성 파일

- `.claude/settings.json`: Claude Code 프로젝트 Hook
- `scripts/ai-lifecycle.mjs`: 이벤트 처리와 런타임 로그
- `scripts/docs-check.mjs`: 필수 문서와 코드·문서 동기화 검사
- `docs/AUTO_LOG.md`: 파일 변경 자동 기록
- `data/runtime/lifecycle.ndjson`: 로컬 실행 이벤트, Git 제외

## 5. AI별 동작

### Codex 및 AGENTS.md를 지원하는 AI

프로젝트 진입 시 `AGENTS.md`의 문서 읽기 순서와 완료 조건을 따른다.

### Claude Code

`.claude/settings.json`의 lifecycle Hook이 자동 실행된다. `/hooks`에서 프로젝트 Hook을 확인할 수 있다.

### Gemini CLI

`GEMINI.md`에서 `AGENTS.md`와 `AI_HANDOFF.md`로 연결된다.

### 그 외 AI

다음 문장만 전달하면 된다.

> 프로젝트 루트의 AGENTS.md부터 읽고, 문서에 정의된 작업 시작 순서와 변경 완료 조건을 따르세요.

## 6. 수동 검증

```powershell
npm run lifecycle:enter
npm run docs:check
npm test
```

문서 검사가 실패하면 코드만 바꾸고 `AI_HANDOFF.md` 또는 `CHANGELOG.md`를 갱신하지 않은 상태인지 먼저 확인한다.

## 7. 보안 경계

- Hook은 외부 네트워크로 데이터를 보내지 않는다.
- API 키와 환경변수 값을 로그에 기록하지 않는다.
- 런타임 이벤트는 `data/runtime/`에만 저장하고 Git에 포함하지 않는다.
- 실제 외부 서비스에 작업을 실행하는 Hook은 사용자 승인과 별도 Adapter 설계 전까지 추가하지 않는다.

## 8. 문서 검사

| 명령 | 검사 대상 |
|---|---|
| `npm run docs:check` | 필수 문서 존재와 최신성. `predev`·`pretest`에서 자동 실행 |
| `npm run docs:lint` | 용어·정의 단일 소스·낡은 ID·금지 표현 |
| `npm run docs:all` | 위 둘 |

`docs:lint`는 아직 자동 실행 지점에 연결되어 있지 않다. 변경 완료 조건으로 수동 실행한다.
정당한 예외는 해당 줄 끝에 `<!-- lint-ok: 사유 -->`를 붙인다.
