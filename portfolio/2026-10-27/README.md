# 후속 구현 포트폴리오 산출물 (2026-10-27)

모든 화면·수치는 합성 데이터와 FAKE 실행으로 만든 결과예요. 실제 고객·실제 발송·실제 쿠폰·환불·결제·운영 성능이 아니에요.
2026-10-26 판(`../2026-10-26/`)은 그대로 두고, 그 뒤에 이은 기능 사이 연결과 브라우저 확인 결과만 여기에 둬요.

## 파일

| 파일 | 무엇 | 확인 |
|---|---|---|
| `RelayOps_후속구현_2026-10-27.pptx` | 슬라이드 15장(설계서 7부 2장 목차 순서) | python-pptx로 생성, LibreOffice로 PDF 변환해 한글 렌더 확인 |
| `crm-followup.mp4` | 후속 장면 녹화 48.7초(무음, 자막을 화면에 입힘) | Playwright 녹화 → ffmpeg, 장면 프레임 확인 |
| `crm-followup.srt` | 위 영상 자막(장면 시작 시각 자동 기록) | 같은 실행에서 생성 |
| `fu-manager-run.png` | CS 팀장: 하루 실행(같은 날 두 번째는 건너뜀) | 합성 DB `relayops-fu-e2e-db` |
| `fu-agent-compensation.png` | 상담 담당자: 확인 작업 가져가기 → 보상 요청(승인 대기) | 같음 |
| `fu-manager-compensation.png` | CS 팀장: 한도 미설정 거절 뒤 대표 한도 설정 → 승인 → 실행됨(FAKE) | 같음 |
| `fu-agent-type.png` | 상담 담당자: 상담 유형 직접 확정(그림자 단계라 제안 없음) | 같음 |
| `fu-owner-lineage.png` | 대표: 흐름 메시지 뒤 문의 → 반복 문제(확정) → 제안의 계보 | 같음 |
| `fu-customer-before.png`, `fu-customer-after.png` | 고객: FAKE 회복 메시지 링크로 연 확인 화면, 버튼으로 확인 | 고객 앱 `/recoveries/[id]` |
| `e2e/` | 합성 시드·초기화·과업(27항목)·녹화 스크립트와 과업 결과 `walk-result.txt` | 아래 재현 |

## 브라우저 과업 결과 (27항목 통과)

로그인 실패 문구, 빈 결과, 하루 실행과 같은 날 재실행, 동시 가져가기 409 문구, 보상 요청, 위임 한도 미설정 거절, 대표 한도 설정, 한도 안 승인과 FAKE 실행, 상담 유형 직접 확정, 메시지 연결·반복 문제 근거·확정·기획 제안·승인 요청(주소 호출), 과제 담당자 없는 승인 400, 대표 계보, 기획 담당자 계보 상담 가림, 기획 담당자 고객 조회 없음, 상담 담당자 근거 없는 고객 거부, 고객 화면의 토큰 주소 지움·확인·새로 고침 안내·변조 토큰.

과업 중 찾아 고친 화면 결함: ① 동시 변경 409 문구가 목록 새로 고침에 지워짐 ② 보상 요청 뒤 보상 목록이 바뀌지 않음 ③ 같은 페이지에서 `#` 뒤 토큰만 바뀌면 다시 읽지 않음.

화면으로 하지 않은 것: 개선 과제 승인 → 과제 → 결과 기록 → 완료(측정 기간이 과거여야 해서 `ImprovementLineageApiTest`로만 확인), 정책 검색(`LocalPythonIntegrationTest`로만), 과거 날짜 정정(`StateCorrectionApiTest`로만).

## 재현

```bash
# 1) 백엔드 jar
cd apps/backend && ./gradlew bootJar
# 2) 로컬 Python(유료 LLM 없음, 묶음 모델·SQLite 색인)
cd apps/ai && RELAYOPS_AI_INTERNAL_CREDENTIALS='fu-e2e-local-service-token-0001=*' RELAYOPS_POLICY_INDEX_PATH=/tmp/fu-index.db \
  uv run uvicorn app.main:app --host 127.0.0.1 --port 18000
# 3) 합성 DB·백엔드(f0,crm,crm-synthetic)·시드
portfolio/2026-10-27/e2e/reset.sh /tmp/relayops-fu-e2e
# 4) 화면(직원 13000, 고객 13001)
cd apps/web && RELAYOPS_BACKEND_URL=http://127.0.0.1:18081 npx next build && npx next start -p 13000 -H 127.0.0.1
cd apps/customer && RELAYOPS_BACKEND_URL=http://127.0.0.1:18081 npx next build && npx next start -p 13001 -H 127.0.0.1
# 5) 과업(시드가 알려 준 번호: 을 진입 2, 병 상담 5, 반복 문제 1, 메시지 시도 1)
NODE_PATH=$(npm root -g) node portfolio/2026-10-27/e2e/walk.js /tmp/relayops-fu-e2e 2 5 1 1
```

## 음성

만들지 않았어요. 10-26 판과 같은 이유(작업 공간에서 음성 서버 연결 실패)이며 우회하지 않았어요. 자막 문장을 사용자 PC에서 edge-tts로 읽혀 ffmpeg로 합치면 돼요.
