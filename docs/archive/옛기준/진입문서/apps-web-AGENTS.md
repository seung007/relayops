# RelayOps Web — Next.js

## 이 스택의 한 줄 책임

**두 개의 화면.** 상담사 콘솔과 고객 화면. 판단 로직은 갖지 않고 Java API 결과를 표시한다.

## 작업 전 읽을 문서

1. `docs/CONTRACTS.md` — 3절(Next.js → Java API)이 이 스택의 명세다
2. `docs/REQUIREMENTS.md` — 화면 관련 FR과 `NFR-008` 접근성·반응형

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
    ├── contracts.ts  ★ CONTRACTS.md 7절 enum과 응답 타입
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

| 우선순위 | 화면 | 인수 조건 |
|---:|---|---|
| 1 | 고객 화면 | 문의 접수 → 처리 단계 → 답변 수신 → 해결 여부 선택 |
| 2 | 상담함 Queue | 행동 기준 6종 + 문의 유형 4종 조합 필터 |
| 3 | 상담 상세 3분할 | 목록 · 대화 · 업무. 모바일에서 전환 |
| 4 | 승인 화면 | 근거·정책 버전·변경될 거래 상태를 함께 표시 |
| 5 | **법정 기한 표시** | 철회 기한 남은 일수, 환급 기한 임박 경고 |
| 6 | 실행 이력·KPI | 실패 원인과 재실행 |

## 하지 않는 것

- 판단 로직, 상태 전이 규칙, 법정 기한 계산 → Java
- 문안 생성 → Python

## 기존 화면 활용법

`public/index.html` 과 `public/app.js` 에 상담사 콘솔과 고객 화면이 이미 있다.
**레이아웃과 상태 표시 규칙은 그대로 옮길 가치가 있다.**
특히 3분할 구조, 모바일 전환, `AI 자동 응답` 구분 표시, 고객에게 확정된 사실만 보여주는 규칙.

## 검증

```bash
npm run test:e2e
```

<!-- BEGIN:nextjs-agent-rules -->

# This is NOT the Next.js you know

This version has breaking changes — APIs, conventions, and file structure may all differ from your training data. Read the relevant guide in `node_modules/next/dist/docs/` (resolved from this file's directory; in monorepos the `next` package may not be visible from the repo root) before writing any code. Heed deprecation notices.

This block is written and re-added by `next dev` — verify at `node_modules/next/dist/server/lib/generate-agent-files.js`. Removing it from a diff only re-creates the uncommitted change; committing it with your work keeps the tree clean.

<!-- END:nextjs-agent-rules -->
