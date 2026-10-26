# RelayOps Web — Next.js

## 이 스택의 한 줄 책임

**두 개의 화면.** 상담사 콘솔과 고객 화면. 판단 로직은 갖지 않고 Java API 결과를 표시한다.

## 작업 전 읽을 문서

루트 지침과 `docs/AI_HANDOFF.md`를 읽은 뒤, 아래 문서에서 작업에 관련된 절만 확인한다. 판단 근거는 이것뿐이다(결정 D38).

1. `docs/design/RelayOps_설계서.md` — 4부(화면 20개 약속·시각 기준·예외 상태)와 3부 5장(서버 주소)이 이 스택의 약속
2. `docs/design/재구매유지_흐름.md` — 고객 관계 흐름의 9칸(해당 흐름을 구현할 때)
3. `research/relayops-expansion/자료실/01_결정사항.md` — 결정과 이유

지금 동작은 코드가 사실이다. 코드가 설계서와 다르면 설계서가 맞다. 보관 문서(`docs/archive/`)와 옛 Node 구현은 읽지 않는다.

## 기술 선택

| 항목 | 선택 | 이유 |
|---|---|---|
| 프레임워크 | Next.js (App Router) | — |
| 언어 | TypeScript | 계약 타입을 컴파일 시점에 강제 |
| 스타일 | Tailwind | — |
| 데이터 | Server Component + fetch, 폴링 갱신 | WebSocket 만들지 않는다 |
| 테스트 | Playwright | 화면 계약과 E2E |

## 구조

```
app/
├── console/          상담사 콘솔
│   ├── page.tsx      상담함 (Queue 6종 + 유형 필터 4종)
│   └── [id]/         상담 상세 (3분할: 목록·대화·업무)
├── customer/         고객 화면
│   ├── page.tsx      문의 접수 + 내 문의 목록
│   └── [id]/         문의 상세 + 해결 여부 선택
└── lib/
    ├── contracts.ts  ★ 서버 주소 약속(설계서 3부 5장)의 enum과 응답 타입
    └── api.ts        Java API 클라이언트
```

## 반드시 지킬 불변 조건

1. **Python을 직접 호출하지 않는다.** Java API만 쓴다.
2. **상태 전이 규칙을 프런트에서 판정하지 않는다.** 버튼 노출 여부도 서버가 준 플래그를 따른다.
3. **고객 화면에 내부 정보를 표시하지 않는다.** 내부 메모·SYSTEM 로그·확신도·이관 사유 코드.
4. **AI가 보낸 답변을 사람이 보낸 것처럼 표시하지 않는다.** `generatedBy` 로 구분한다.
5. WebSocket을 만들지 않는다. 폴링으로 충분하다.
6. 390px 이상에서 기능이 겹치거나 잘리지 않는다.

## 담당 기능

무엇을 어떤 순서로 만들지는 설계서 4부 1장 "첫 화면 범위"와 7부 1장을 따른다. 화면은 직책별 첫 화면에서 고객 기록(이유 카드·타임라인)으로 이어지고, 상담 작업대는 그중 하나다.

## 하지 않는 것

- 판단 로직, 상태 전이 규칙, 법정 기한 계산 → Java
- 문안 생성 → Python

## 검증

```bash
npm run test:e2e
```

<!-- BEGIN:nextjs-agent-rules -->

# This is NOT the Next.js you know

This version has breaking changes — APIs, conventions, and file structure may all differ from your training data. Read the relevant guide in `node_modules/next/dist/docs/` (resolved from this file's directory; in monorepos the `next` package may not be visible from the repo root) before writing any code. Heed deprecation notices.

This block is written and re-added by `next dev` — verify at `node_modules/next/dist/server/lib/generate-agent-files.js`. Removing it from a diff only re-creates the uncommitted change; committing it with your work keeps the tree clean.

<!-- END:nextjs-agent-rules -->
