# 블로그 도표 자료

## Figma (FigJam) 보드
https://www.figma.com/board/aDfHBkOrcgErAC5SVXg9Vy

보드에 있는 다이어그램 4개
| 이름 | 내용 |
|---|---|
| CRM CS 설계 판단 순서 | 6단계 판단 + 각 단계에서 기각한 선택지 |
| MVP 1·2·3 분할 기준 | 데이터가 자라는 순서 |
| AI 분류 파이프라인 | LLM 분류 → 코드 집계 → 사람 검수 → LLM 해석 |
| 문의 처리 경로 R1~R4 | 문의 한 건의 판단 흐름 (블로그 신규) |

FigJam에서 정리 후 내보내기: 프레임 선택 → 우측 Export → PNG 2x

## 파일 구성
- `*.png` : 티스토리 바로 업로드용 (150dpi)
- `svg/*.svg` : Figma 가져오기용 (도형·텍스트 편집 가능, 폰트 Noto Sans KR)
- `도표_SVG_피그마용.zip` : 위 SVG 묶음

## 도표 목록
| 파일 | 내용 | 출처 수치 |
|---|---|---|
| 01_customer_problem | 챗봇 결과 + 반복 설명 불만 | KMAC 49.5%/93.8%, Zendesk 81%/74% |
| 02_funnel | 1,332 → 630 → 27유형 → 4경로 | KCA 표준 상담 답변 |
| 03_category | 대분류 5개 | D 231 / C 205 / A 78 / B 62 / E 54 = 630 |
| 04_impact | 상위 8유형 | D2 86, C2 71, D3 63, C3 60 |
| 05_routes | 4경로 배정 | 21 / 133 / 272 / 204 = 630 |
| 06_decision_flow | 판단 순서 6단계 | — |
| 07_mvp | MVP 1·2·3 | — |
| 08_ai_pipeline | AI 사용 범위 | — |
