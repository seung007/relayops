# 후속 구현 포트폴리오 산출물 (2026-10-27)

모든 화면·수치는 합성 데이터와 FAKE 실행으로 만든 결과예요. 실제 고객·실제 발송·실제 쿠폰·환불·결제·운영 성능이 아니에요.
2026-10-26 판(`../2026-10-26/`)은 그대로 두고, 그 뒤에 이은 기능 사이 연결과 브라우저 확인 결과만 여기에 둬요.
검증 원출력은 코드 커밋 `ee0000e`(흐름 진입 근거·과거 조회·근거 미보존 보완) 기준이에요. 영상은 `44563d3`에서 녹화했고, 그 장면(발행 전 조회·오늘 결과 조회)의 화면 문구는 `ee0000e`에서 바뀌지 않아 다시 녹화하지 않았어요. 바뀐 표시 두 장면은 캡처(`fu-state-previous.png`, `fu-state-not-retained.png`)로 남겼어요.

## 꼭 알아 둘 것

| 항목 | 상태 |
|---|---|
| API로만 확인한 기능(화면 없음) | 개선 과제 승인 → 과제 → 결과 기록 → 완료(`ImprovementLineageApiTest`), 정책 검색과 Java 최종 검사(`LocalPythonIntegrationTest`), 과거 날짜 정정(`StateCorrectionApiTest`), 상태 조회의 계산 중·실패 뒤 이전 결과·정정 반영·활성 결과 교체 중 일관성·조회로 업무 상태가 안 바뀜(`PublishedCustomerStateApiTest`). 화면에서는 발행 전 조회와 오늘 정기 결과 조회만 확인 |
| 상담 유형 모델 | 그림자 단계. 예측은 기록만 하고 직원 화면에 보이지 않아요. 합성 데이터 평가만 있고 실제 상담 성능은 재지 않았어요. 제안 단계로 올릴지는 사용자 확인 대기 |
| 정책 관련성 문턱 0.5 | 시작 가설이에요. 질문 낱말이 조각에 들어 있는 비율이며, 실제 질문·정답 조항으로 재서 정한 값이 아니에요 |
| 음성 | 만들지 않았어요. 작업 공간에서 음성 서버(`speech.platform.bing.com`)에 연결하지 못했고 우회하지 않았어요. 영상은 무음에 자막을 입혔어요 |
| 승인 대기 | 팀장 위임 한도의 실제 금액·대표 예산·예외 승인 경로, 실제 회사 정기 예약 켜기, 모델 제안 단계 승격 |
| 상태 조회의 과거 날짜 | 그날 정기 실행이 성공했거나 정정이 그날을 발행했으면 그날 결과(`CURRENT`), 없으면 그 이하 가장 최근 결과(`PREVIOUS`, 실제 기준일·실행·revision을 함께 보임) 또는 발행 결과 없음. 조회는 계산하지 않아요. 직원 화면에는 기준일 입력이 없어 과거 날짜 조회는 API로만 확인했어요(`PublishedCustomerStateApiTest`). 앞선 보고의 "과거는 정정해야만 보인다"는 정기 실행이 쌓은 과거 결과를 빠뜨린 설명이라 바로잡았어요 |
| 근거 미보존 | 근거 저장(V42) 전에 만든 결과는 "근거가 보존되지 않았어요"로 보이고, 지금 기록으로 추정해 채우지 않아요. 새 실행은 근거를 쓰지 못하면 발행하지 않아요 |
| 흐름 진입 근거 | 진입마다 허용한 정기 상태 실행·선정 기준 시각·주문 범위·품목·상품 주기 판·통과 조건을 진입 행(`input_snapshot`·`decision_reasons`)에 남겨요. 화면 표시는 없고 API 시험·DB로 확인했어요 |
| 결과 보관 | 정본은 상태 결과 행을 최근 성공 2개와 진행 중 실행만 보관하라고 적었지만, 지금 구현은 삭제 없이 모두 보관해요. 정리 방식은 사용자 결정 대기 |

## 파일

| 파일 | 무엇 | 확인 |
|---|---|---|
| `RelayOps_후속구현_2026-10-27.pptx`, `.pdf` | 슬라이드 16장(설계서 7부 2장 목차 순서) | python-pptx로 생성, LibreOffice로 PDF 변환해 한글 렌더 확인 |
| `crm-followup.mp4` | 후속 장면 녹화 74.3초(무음, 자막을 화면에 입힘). 상태 조회 장면 2개 포함 | Playwright 녹화 → ffmpeg, 장면 프레임 확인 |
| `crm-followup.srt` | 위 영상 자막(장면 시작 시각 자동 기록) | 같은 실행에서 생성 |
| `fu-admin-state-run.png` | 운영 관리자: 오늘 상태 계산(정기 발행) 성공 뒤 고객 상태 조회 — 발행된 결과·기준일·기준 시각·실행 번호(정기) | 합성 DB `relayops-fu-e2e-db` |
| `fu-manager-run.png` | CS 팀장: 회복 하루 실행(같은 날 두 번째는 건너뜀) | 같음 |
| `fu-agent-compensation.png` | 상담 담당자: 확인 작업 가져가기 → 보상 요청(승인 대기) | 같음 |
| `fu-manager-compensation.png` | CS 팀장: 한도 미설정 거절 뒤 대표 한도 설정 → 승인 → 실행됨(FAKE) | 같음 |
| `fu-agent-type.png` | 상담 담당자: 상담 유형 직접 확정(그림자 단계라 제안 없음) | 같음 |
| `fu-owner-lineage.png` | 대표: 흐름 메시지 뒤 문의 → 반복 문제(확정) → 제안의 계보 | 같음 |
| `fu-state-previous.png`, `fu-state-not-retained.png` | 운영 관리자 고객 상태 조회: 오늘 결과가 없어 이전 결과(실제 기준일·실행·revision)를 보일 때, 근거 저장 전 결과의 "근거 미보존" 표시. 시험용으로 DB를 바꿔 만든 장면(`e2e/state-display.cjs`) | 합성 DB `relayops-fu-e2e-db` |
| `fu-customer-before.png`, `fu-customer-after.png` | 고객: FAKE 회복 메시지 링크로 연 확인 화면, 버튼으로 확인 | 고객 앱 `/recoveries/[id]` |
| `e2e/` | 합성 시드·초기화·과업(30항목)·녹화 스크립트와 과업 결과 `walk-result.txt` | 아래 재현 |

## 브라우저 과업 결과 (최종 코드, 30항목 통과·실패 0)

로그인 실패 문구, 오늘 상태 계산 전 재구매 흐름 막힘, 상태 계산 전 고객 조회는 "발행된 결과 없음·시작 전"(단계 값 없음) → 운영 관리자 상태 계산 → 같은 고객 조회에 정기 실행 결과·기준일·실행 번호 → 흐름 실행 → 같은 날 두 번째 상태 계산 건너뜀, 빈 결과, 회복 하루 실행과 재실행, 동시 가져가기 409 문구, 보상 요청, 위임 한도 미설정 거절, 대표 한도 설정, 한도 안 승인과 FAKE 실행, 상담 유형 직접 확정, 메시지 연결·반복 문제 근거·확정·기획 제안·승인 요청(주소 호출), 과제 담당자 없는 승인 400, 대표 계보, 기획 담당자 계보 상담 가림, 기획 담당자 고객 조회 없음, 상담 담당자 근거 없는 고객 거부, 고객 화면의 토큰 주소 지움·확인·새로 고침 안내·변조 토큰.

첫 판(코드 3e1215e)은 24항목이었고, 처음 보고에서 27항목이라고 잘못 셌어요. `walk-result.txt`의 OK 줄로 다시 세어 바로잡았어요. 상태 순서 4항목(5282c0b, 28항목)과 상태 조회 2항목(44563d3, 30항목)을 더했어요.

과업 중 찾아 고친 화면 결함: ① 동시 변경 409 문구가 목록 새로 고침에 지워짐 ② 보상 요청 뒤 보상 목록이 바뀌지 않음 ③ 같은 페이지에서 `#` 뒤 토큰만 바뀌면 다시 읽지 않음. 재현 스크립트 결함: 초기화 스크립트가 백그라운드 백엔드에 표준 출력을 물려 끝나지 않음, 저장소의 ES 모듈 설정 때문에 `.js` 스크립트가 실행되지 않음(→ `.cjs`).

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
# 5) 과업(시드가 알려 준 번호: 을 진입 2, 병 상담 5, 반복 문제 1, 메시지 시도 1, 갑 고객 2). 녹화는 reset.sh를 다시 돌린 뒤 record.cjs(같은 인자)
NODE_PATH=$(npm root -g) node portfolio/2026-10-27/e2e/walk.cjs /tmp/relayops-fu-e2e 2 5 1 1 2
# 6) 상태 조회 표시 두 장면(이전 결과·근거 미보존): reset.sh를 다시 돌린 뒤 갑 고객 번호로
NODE_PATH=$(npm root -g) node portfolio/2026-10-27/e2e/state-display.cjs /tmp/relayops-fu-e2e 2
```
