# relayops-rules (Cowork mod)

저장소 규칙(`.claude/rules/`, ADR-059)을 Cowork 세션에 거는 mod. 원본은 저장소에 있고 `hooks/rules-data.mjs`·`hooks/rules-lib.mjs`는 `npm run rules:build`가 만드는 사본이다(직접 고치지 않음).

| 장치 | 하는 일 |
|---|---|
| 매 턴 핵심 | `prompt.compose`로 `00-core.md` 본문을 시스템 프롬프트에 붙임 |
| 단어 주입 | `prompt.submit`에서 요청 단어가 걸린 주제 규칙과 WORK_METHOD 1장 관련 줄을 모델만 보는 문맥으로 붙임. 같은 규칙 전문은 15번 요청마다 또는 압축 뒤 다시 |
| 저장 검문 | 사용자 PC의 결정 장부·설계·조사·책 경로에 쓰려는데 해당 규칙이 이번 창에 없으면 막고 규칙 전문을 돌려줌 |
| 저장 뒤 검사 | 쓴 문서에 `node scripts/rules-check.mjs file`을 돌려 결과를 문맥으로 붙임 |
| 답 끝 검사 | 답(SendUserMessage 포함)에 설계 단어가 있는데 설계 규칙이 없거나 9칸 흐름 검사가 실패하면 한 번 다시 검사하게 함. 본문 내부 번호는 알림만 |
| 상태 표시줄 | 지금 붙어 있는 규칙 |
| `/rules 설계·조사·책·상태` | 규칙 전문을 직접 불러옴 |
| 반론 검사관 | 서브에이전트 종류 `crm-adversary` 등록 |

설치: 이 폴더를 Cowork 세션의 mod 폴더에 복사하고 "Turn them on"을 누름. 규칙을 고친 뒤에는 `npm run rules:build` 후 다시 복사.
