> **보관 · 대체됨(2026-10-26).** 이 문서 내용은 `docs/design/RelayOps_설계서.md`로 합쳤어요. 지금 기준은 설계서이고, 이 파일은 옛 기록으로만 둬요.

# RelayOps 세부 설계 결정본 v1

> **이 저장소 기준(2026-10-22):** 이 문서는 기록이에요. 이 문서보다 결정 장부(D27~D30 포함)와 [`RelayOps_세부설계_최종기준.md`](RelayOps_세부설계_최종기준.md)가 우선해요. v1에서 효력이 없는 부분은 최종 기준 11장에 있어요.

작성일: 2026-10-22 · 기준 시간대: Asia/Seoul · 상태: 설계 기준 v1, 구현·실측 전

> **정정:** 아래 원본 중 기존 사용자 결정 D17·D19·D20·D23을 대체한다고 적은 부분은 효력이 없다. 기존 결정이 우선하며, [v1 정정안](RelayOps_v1_정정안.md)의 교체 규칙을 먼저 적용한다. 기존 역할·상담 상태·모델 설정의 보존, 복귀 재현·작업 접근·통계 계산·합성 동의 조건도 정정안을 따른다. v1은 사용자 결정 변경 승인을 받은 문서가 아니다.

이 문서는 사용자가 요청한 전체 설계 지도를 유지하면서 남아 있던 선택을 추천안 하나로 결정한다. 구현 코드는 작성하지 않는다. 첨부한 최신 「전체 설계 지도」를 상위 요구 문서로 사용하며, 충돌하는 세부 정의는 이 문서가 우선한다. 기업의 공개 제품 구조에서 확인한 사실과 RelayOps에서 선택한 수치는 구분한다. 기존 저장소는 이 작업에서 직접 열람하지 않았으며, 기존 기능의 존재 여부는 첨부 문서의 조사 기록을 기준으로 한다.

## 0. 결정 요약과 범위

| 영역 | 결정 | 선택 이유 |
|---|---|---|
| 제품 | 고객 원장을 중심으로 상담 운영·관계 관리·측정·개선을 연결 | 원래 요구 전체 유지 |
| 기술 | 기존 Spring Boot·PostgreSQL·웹·AI 서비스 유지. 새 브로커·별도 작업 서버 없음 | 기존 구조에서 정합성·복구를 먼저 학습 |
| 직원 역할 | OWNER·ADMIN·MANAGER·MARKETER·AGENT 5종. CUSTOMER와 SYSTEM은 별도 행위자 유형 | 직원 권한과 고객·자동 작업을 구분 |
| 인증 | 이메일·비밀번호 + 서버 세션, 회사는 세션과 멤버십으로 확정 | 클라이언트의 회사·사용자 헤더 신뢰 제거 |
| 구매 횟수 | 유효 주문 건수. 구매 주기 계산에는 서로 다른 구매일 사용 | 주문 횟수와 구매일 수의 의미 분리 |
| 상태 | 가입만·복귀·이탈·주기 초과·신규·활성의 6개 배타 상태 | 미분류 제거, 복귀 이력 보존 |
| 주기 | 개인 구매일 간격 중앙값 → 상점 중앙값 → 60일. 하한 7일 | 극단적인 간격의 영향 완화, 신규 상점도 계산 가능 |
| 첫 흐름 | 소모품 하나의 재구매 리마인드, 최대 2회, 쿠폰 없음 | 선정·중단·발송·측정을 한 흐름에서 검증 |
| 위험 고객 연락 | 첫 단계에서는 사람 작업만. 자동 사과·보상은 하지 않음 | 상담이 필요한 상황을 판촉 발송과 구분 |
| 실험 | 고객 단위 고정 대조군 10%, 결과는 구매·문의·거부 각각 | 상품별 배정 충돌과 결과 누락 방지 |
| 재실행 | 정기·정정은 실행 목적, 재개는 같은 실행의 새 시도 | 실패 재개와 새 계산을 혼동하지 않음 |
| 실제 외부 발송 | 첫 구현은 FAKE 어댑터. 실제 채널은 계약·동의·멱등성 확인 후 활성화 | 미확인 연동을 완료로 취급하지 않음 |

숫자 60일·7일·10%·각종 시간 제한은 RelayOps의 초기 기본값이다. 업계 공통값이나 효과가 검증된 수치라는 주장을 하지 않는다. 변경은 설정·흐름의 새 버전으로 남긴다.

### 범위 보존

| 구현 묶음 | 포함 | 이 문서에서 정하는 깊이 |
|---|---|---|
| A: 첫 행동 고리 | 인증·회사 분리, 고객 조회, 동의, 상태, 소모품 흐름, 가짜 발송, 사람 작업, 결과 집계, 작업 기록 | 필드·제약·API·실패·검증까지 |
| B: 상담 운영 | 용량 기반 배정, 저장 뷰, 내부 메모·인수인계, 주의 표시, 승인·운영 보고 | 업무 규칙·권한·데이터 계약 확정 |
| C: AI와 개선 | 분류 비교, 요약·초안, 유사 문의, 주기 조정 제안, A/B | 적용 위치·평가·활성화 기준 확정 |
| D: 성능·운영 | 합성 부하, 배포·관측·복원, 필요 시 확장 | 측정 조건·목표·운영 경계 확정 |

묶음 순서는 전체 요구의 삭제를 뜻하지 않는다. 실제 구현 일정은 산정하지 않는다. 외부 채널 계약 체결·실발송·유료 모델 호출·서버 배포도 이번 설계 작업에 포함하지 않는다.

## 1. 고객·주문·시각의 공통 정의

1. `organization_id`는 고객사, `customer_id`는 그 고객사의 최종 고객이다. 회사가 다르면 같은 연락처여도 다른 고객이다. 주문·상담·이벤트·작업·집계까지 회사 식별자를 갖는다.
2. 시각은 UTC의 `timestamptz`, 업무 기준일은 회사 시간대의 `date`로 저장한다. 첫 버전 시간대는 Asia/Seoul로 고정한다. 날짜를 바꾸는 시연은 FAKE 환경의 Clock만 사용한다.
3. 유효 구매는 결제가 성공한 주문이다. 구매 기준 시각은 `paid_at`으로 통일한다. 배송 완료일은 별도 필드이며 구매일을 대신하지 않는다. 취소·전액 환불은 유효 구매에서 제외하고 부분 환불은 남긴다. 상품 단위 전액 반품은 해당 상품의 재구매 대상에서 제외한다.
4. `n`은 기준 시점까지 유효한 주문의 건수이다. 같은 날 주문 두 건이면 n=2이다. `purchase_dates`는 유효 구매일을 중복 제거한 목록이다. 두 건이 같은 날뿐이면 개인 간격은 없고 상점 주기로 대체한다.
5. 고객 생애 상태에는 모든 상품의 유효 주문을 사용하고, 소모품 흐름에는 대상 상품을 포함한 유효 주문·품목만 사용한다. 생애 상태의 주기와 상품 소모 주기는 서로 다른 값이다.
6. 이메일·전화번호가 같다는 이유만으로 무조건 병합하지 않는다. 같은 원천의 검증된 회원 ID를 우선하고 충돌은 검토 대상으로 둔다. 병합은 별칭·원래 소유자·판단자·근거를 보존하며 되돌릴 수 있게 한다.
7. 고객 요청에 대한 삭제·보관기간은 실제 개인정보 운영 전 별도 정책 입력이 필요한 배포 조건이다. 법정 보존기간을 이 문서에서 임의로 결정하지 않는다. 합성 데이터 시연은 데이터셋 단위 초기화를 허용한다.

## 2. 상태 규칙: 계산·복귀·정정

### 2.1 주기 계산

- 개인 주기: 기준 시점 이전 서로 다른 유효 구매일 사이 양의 일수 간격의 중앙값. 1개 간격도 초기 추정으로 사용하되 `cycle_sample_size`를 표시한다.
- 상점 주기: 최근 365일 내 서로 다른 구매일이 2개 이상인 고객 각각의 개인 중앙값을 구한 뒤, 그 값들의 중앙값을 사용한다. 한 고객의 주문량이 상점 주기를 지배하지 않도록 고객당 값 1개를 사용한다.
- 상점 추정 대상 고객이 30명 미만이면 회사 기본 주기 60일을 사용한다. 최종 주기는 일 단위 올림 후 `max(7, 추정값)`이다. 회사 기본값도 7일 이상이어야 한다.
- 주기 출처와 표본 수를 저장한다: PERSONAL / STORE / DEFAULT. 기존 코드의 상점 평균값과 다른 정의이며 의도적인 변경이다.
- `e=max(0, 기준일-마지막 유효 구매일)`이다. 미래 구매일 입력은 오류로 격리하고 e=0으로 조용히 보정하지 않는다.

### 2.2 배타 상태

아래 순서에서 처음 맞는 상태 하나만 채택한다. `c`는 위에서 구한 양의 주기, 이탈 배수는 2이다.

| 순서 | 상태 | 조건 |
|---|---|---|
| 1 | 가입만 | n=0. 이전 복귀 표시도 무효화 |
| 2 | 복귀 | 유효한 복귀 시작 주문이 있고, 시작일 ≤ 기준일 ≤ 종료일이며, 그 주문 이후 다른 유효 주문이 없음 |
| 3 | 이탈 | e > 2c |
| 4 | 주기 초과 | c < e ≤ 2c |
| 5 | 신규 | n=1 이고 0 ≤ e ≤ c |
| 6 | 활성 | n≥2 이고 0 ≤ e ≤ c |

구매 단계 축은 `min(n,3)`이며 0·1·2·3회 이상이다. 가입만을 포함한 이동표는 6×6이다. 관계 위험·고객 가치·동의는 생애 상태와 분리한다.

### 2.3 복귀

- 새 구매 직전 상태가 이탈이면 복귀를 시작한다. 하루에 주문 여러 건이 오면 `(paid_at, order_id)` 순서대로 평가한다. 배치가 하루 이상 누락되면 누락 기준일부터 순서대로 계산해서 이전 상태를 복구한다.
- `return_order_id`, `return_started_at`, `return_start_date`, `return_cycle_days`, `return_until`을 저장한다. 주기는 복귀 주문을 넣기 전 이력에서 구해 고정한다. 긴 휴면 후 주문 간격 때문에 복귀 기간이 갑자기 늘어나지 않게 한다.
- `return_until=return_start_date+return_cycle_days`이며 종료일을 포함한다. 10/22에 30일 주기로 복귀하면 11/21까지 복귀이다.
- 복귀 시작 주문보다 `(paid_at,order_id)`가 큰 다른 유효 주문이 생기면 같은 날짜여도 복귀를 종료하고 일반 규칙으로 계산한다. 복귀 시작 주문이 전액 환불되면 해당 기간부터 정정한다.
- 당일 이벤트가 계산 뒤 도착한 경우 화면에는 `calculated_at`을 표시한다. 실제 발송의 주문·상담·철회 검사는 최신 수집 사실을 사용하므로 다음 배치를 기다리지 않는다.

### 2.4 입력 고정과 정정

- 매 실행은 `basis_date`, `as_of_at`, `input_watermark`, `settings_version_id`를 고정한다. 고객 청크마다 다른 입력 범위를 사용하지 않는다. 계산 기준 시각 이후 사건은 다음 실행에 반영한다.
- CRM 판단에 필요한 주문·환불·상담·동의 변경을 최소 필드의 추가형 `crm_source_events`로 정규화한다. 기존 수집 원천은 그대로 두고 최초 가져오기 때 기초 이벤트를 만든다. 정정은 원본 이벤트 수정 대신 대체 이벤트와 원본 참조를 남긴다.
- 정정은 영향받는 가장 이른 기준일부터 오늘까지 날짜순으로 다시 계산한다. 과거 날짜의 `as_of_at`은 그 날짜의 원 실행 기준을 재사용하고, 새로 알려진 정정 사실을 새 watermark까지 읽는다. 전일 결과에 의존하는 복귀 정보도 함께 재계산한다.
- 원천 사실만 정정할 때는 해당 과거 실행의 설정 버전을 사용한다. 정책을 과거에 가정 적용하는 분석은 별도 SIMULATION으로 두고 운영 결과를 덮지 않는다.
- 최신 상태는 마지막 성공한 전체 실행만 발행한다. 청크 처리 중에는 이전 상태를 제공한다. 청크 결과는 해당 run의 임시 결과 테이블에 저장하고 완료 후 활성 run 포인터를 교체한다.
- 정정이 성공하면 이동표·일별 집계의 활성 버전을 바꾼다. 과거 발송·대조군·진입 스냅숏은 수정하지 않는다. 과거 판촉을 재실행하지 않는다. 이미 진행 중인 발송은 최신 안전 검사를 계속 수행한다.
- 정정 범위가 30일을 넘으면 ADMIN 작업으로 전환한다. 승인 전에는 정정 대기 상태와 영향 범위를 표시한다. 이 제한은 비용 제어 정책이며 사실을 폐기하는 정책이 아니다.

## 3. 상담 운영·배정·기록

### 3.1 상태와 배정

상담의 논리 상태는 NEW → QUEUED → IN_PROGRESS → WAITING_CUSTOMER / WAITING_INTERNAL → RESOLVED → CLOSED이다. 재문의는 CLOSED에서 직접 수정하지 않고 연관된 새 상담 또는 RESOLVED의 재개로 기록한다. 기존 상태명이 다르면 이 논리 상태와 매핑하며 기존 기록은 보존한다.

- 일반 문의는 GENERAL, 환불·취소는 ORDER_SUPPORT, 주의 고객은 SPECIALIST 팀에 넣는다. AI의 부서 추천은 제안이며 검토 전 팀을 변경하지 않는다.
- 응대 가능 상태이고 용량이 남은 팀원 중 열린 담당 상담 수가 가장 적은 사람을 고른다. 동률이면 마지막 배정이 오래된 사람, 다시 동률이면 member_id 오름차순이다. 기본 용량은 5건, MANAGER가 1~20건으로 조정한다.
- 용량은 IN_PROGRESS·WAITING_CUSTOMER·WAITING_INTERNAL의 담당 건수를 모두 센다. 단순히 보류로 바꿔 용량 제한을 우회하지 않게 한다. 응답 기한과 용량 정책은 회사 설정으로 조정 가능하다.
- 해당 상담을 잠그고 멤버 용량 행을 원자적으로 예약한다. 담당자 지정과 용량 증가를 같은 트랜잭션에서 처리한다. 담당 종료·재배정 때 반납한다.
- 가능한 사람이 없으면 QUEUED를 유지한다. 팀장이 보이고, 담당자 온라인·용량 반환 이벤트 및 1분 주기로 재평가한다. 퇴근만으로 진행 상담을 무조건 다른 사람에게 넘기지 않고 인계 대기 작업을 만든다.
- 수동 재배정은 MANAGER 권한·사유 필수다. AGENT는 임의로 다른 상담을 가져올 수 없다. 주의 고객은 지정 SPECIALIST만 배정하며 보호 대상 상담사에게 재배정하지 않는다.
- 운영 기본시간은 평일 09:00~18:00, 첫 응답 목표는 운영시간 기준 30분이다. 이는 법정 기한이 아닌 내부 목표다. 공휴일 달력 연동 전에는 회사 휴무일 입력을 사용한다. 기한 10분 전 알림을 만든다.

### 3.2 기록과 주의 표시

- 내부 메모는 기존 상담 메시지의 내부 표시를 재사용한다. 작성자·수정 시각·이전 본문 이력을 보존한다. 고객용 API에서는 반환하지 않는다.
- 인수인계는 내부 메모의 `HANDOFF` 유형과 구조화된 사유·요청사항·지금까지 처리·주의사항·근거 링크로 저장한다. 별도 사람 작업은 담당자·기한·완료를 관리하고 해당 메모를 참조한다.
- 주의 표시는 MANAGER만 등록·해제한다. 행동 사유 코드·근거 상담·설명·보호 대상 상담사·검토 예정일이 필수다. 30일마다 재검토 작업을 만든다. AI 감정만으로 표시하지 않는다.
- 주의 표시가 있어도 주문·환불 등 권리 처리 기준은 달라지지 않는다. 자동 판촉·자동 사과·자동 보상·자동 답변만 제한하며 전문 담당자가 처리한다.
- 환불·취소·보상은 기존 결정 규칙과 승인 절차를 재사용한다. 새 금액·기한을 임의로 법적 기준으로 쓰지 않는다. 금액 한도 미설정 시 자동 금전 실행은 0원, 사람 승인으로 넘긴다.

### 3.3 저장된 뷰

첫 상담 운영 묶음은 환불·승인 대기·주의 고객 3개 뷰를 제공한다. 뷰는 유형·상태·팀·담당자·기간·승인·주의 표시의 허용 조건만 조합한다. 임의 SQL은 받지 않는다. 권한은 뷰 실행 때 다시 적용한다.

| 뷰 | 조건 | 정렬 | 필드 |
|---|---|---|---|
| 환불 | 환불/반품 유형, 종료 아님 | 기한 NULL LAST, created_at, id | 사유·상태·담당·대기·승인 |
| 승인 대기 | 미결정 승인 있음 | expires_at,id | 요청 금액·요청자·근거 |
| 주의 고객 | 활성 주의 표시, 열린 상담 | updated_at DESC,id DESC | 사유·전담자·지침 |

뷰 공유는 PERSONAL 또는 TEAM이다. AGENT는 개인 뷰만 작성하고 MANAGER는 팀 뷰를 관리한다. 기본 페이지는 50, 최대 100, 정렬값+id의 키셋 커서를 사용한다.

## 4. 인증·권한·회사 분리

### 4.1 인증 결정

- 첫 버전은 초대된 직원만 로그인한다. 공개 회원가입·비밀번호 복구 메일·외부 SSO는 만들지 않는다. 시연 계정은 초기화 시드로 제공하며 운영 전 초기 비밀번호 변경을 요구한다.
- Spring Security의 비밀번호 인코더로 Argon2id 해시를 저장한다. 직접 해시·세션 암호화를 구현하지 않는다. 로그인 실패는 계정과 IP 각각 15분 내 5회부터 15분 제한하고 성공·실패를 감사 기록에 남긴다.
- Spring Session JDBC의 서버 세션을 사용한다. HttpOnly·SameSite=Lax 쿠키, HTTPS에서 Secure, 유휴 30분·절대 8시간 만료, 로그인 시 세션 ID 교체, 로그아웃 시 폐기한다. 변경 요청에 CSRF 토큰을 요구한다.
- 로그인 후 멤버십이 하나이면 자동 선택, 여러 개이면 소속 회사 목록에서 선택한다. 선택값은 서버가 검증해 세션에 기록한다. 회사 전환 시 권한·세션 컨텍스트를 갱신한다.
- `X-Organization-Id`·`X-Actor-Id`는 권한 근거로 받지 않는다. 인증된 서비스 통합만 별도 서비스 자격증명에 귀속된 회사로 수집 API를 호출한다.
- 고객용 화면은 직원 세션과 분리한다. 시연은 특정 회사·고객에 귀속된 만료 토큰을 사용하고 고객 ID 쿼리만으로 접근하지 못한다. 실제 고객 로그인은 쇼핑몰의 검증된 고객 세션 연동 후 활성화한다.
- 다른 회사의 리소스 ID는 404, 같은 회사지만 역할 권한 부족은 403이다. 회사는 모든 조회·수정·집계·다운로드에서 적용하며 외래키도 회사 범위를 검증한다.

### 4.2 권한 확정

| 기능·정보 | AGENT | MANAGER | MARKETER | OWNER | ADMIN |
|---|---|---|---|---|---|
| 고객·상담 조회 | 본인 담당/참여 상담에 연결된 고객 | 회사 전체 | 마케팅용 고객 정보·비민감 타임라인 | 회사 전체 | 회사 전체 |
| 상담 원문·내부 메모 | 담당/참여 범위 | 전체 | 비식별 주제·요약만 | 전체 | 전체 |
| 업무 주문·환불 금액 | 담당 고객 | 전체 | 주문 조회 | 전체 | 전체 |
| 고객 가치·공헌이익 | 숨김 | 숨김 | 조회 | 조회 | 조회 |
| 승인 요청 | 본인 요청 작성·조회 | 타인의 요청 승인·거절 | 판촉 예산 요청 | 예산·예외 승인 | 승인 권한 별도 부여 없으면 불가 |
| 배정·주의 표시 | 담당 결과 기록 | 배정·표시·해제 | 판촉 제외 여부만 | 조회 | 조회 |
| 관계 위험 | 담당 고객의 사실·작업 | 점수·근거 | 비식별 근거 코드 | 전체 | 전체 |
| 흐름·상품 주기 | 담당 고객의 발송 이력 | 문의 관련 이력 | 작성·켜기·멈춤 | 조회·예산 승인 | 운영 중지·기술 설정 |
| 역할·멤버 관리 | 없음 | 없음 | 없음 | 관리 | 제한된 운영 역할 관리 |
| 작업·복구 | 없음 | 상담 작업 | 흐름 작업 | 조회 | 실행·복원·전역 발송 중지 |

- 요청자 본인의 승인 요청은 본인이 승인하지 못한다. 단독 시연에서는 서로 다른 테스트 계정을 사용한다. 실제 1인 회사는 금전 자동 실행 없이 쇼핑몰 관리자에서 수동 처리한 결과를 기록한다.
- ADMIN은 OWNER를 만들거나 자신의 역할을 상향하지 못한다. 마지막 OWNER를 제거하지 못한다. 권한·설정·승인은 변경자·이유·전후 값을 남긴다.
- 고객 API에는 내부 메모·관계 위험·주의 표시·가치 정보·실험군을 절대 반환하지 않는다. 직원 API도 필드를 서버에서 투영한다. 화면에서만 숨기지 않는다.
- 원시 주문 금액을 볼 수 있는 사람이 합계를 추정할 가능성까지 차단한다고 주장하지 않는다. 차단 대상은 시스템이 제공하는 가치 집계와 그 정보의 상담 결정 참조이다.

## 5. 관계 위험·동의·실행 직전 공통 검사

### 5.1 관계 위험

최근 90일의 미해결 선택·7일 내 동일 문제 재문의·해결 확인 없는 종료·사람이 확인한 고위험 의견을 센다. `(회사,고객,원천 사건,신호 종류)`로 중복 제거하고 2점 이상이면 위험이다. AI 신호는 검토 후보이며 직접 점수에 넣지 않는다. 위험 진입 시 RECOVERY_REVIEW 작업 1개를 만들고 기존 미완료 작업이 있으면 근거만 추가한다. 위험 해소 뒤에도 작업은 담당자가 처리 결과를 남겨 닫는다.

### 5.2 동의

- 채널×목적의 사건을 저장하고 현재값을 투영한다. UNKNOWN은 광고 발송 불가다. 동의 증거는 원천·원천 ID·발생 시각·수집 시각·증빙 참조를 포함한다.
- 같은 원천은 제공된 원천 버전/순서를 우선한다. 원천 간에는 원천 발생 시각을 비교하고 같은 시각이면 철회를 우선한다. 정확한 시각·증빙이 없는 동의는 UNKNOWN이다. 어느 출처든 미해결 철회가 있으면 보수적으로 차단하며, 이후 명시적 재동의 증거가 있어야 해제한다.
- 원천에 revision이 없으면 수신 어댑터가 정규화 본문의 해시로 중복 키를 만든다. 이것을 사건의 시간 순서를 증명하는 버전으로 사용하지 않는다. 순서를 확인할 수 없는 충돌 동의는 UNKNOWN으로 검토한다.
- 철회는 일일 상태 배치와 분리해 수신 트랜잭션에서 적용한다. 고객 발송 게이트 행을 잠그고 동의 버전 증가·대기 메시지 취소를 함께 처리한다. 이미 외부 대행사가 접수한 메시지는 취소 가능 여부를 기록하되 회수 보장을 하지 않는다.
- 보장 기준은 서버가 유효 철회를 접수·커밋한 이후 새 발송 승인을 내리지 않는 것이다. 원천에서 철회했으나 미수집인 기간과 대행사 접수 뒤 구간은 별도로 측정한다.

### 5.3 공통 검사 순서

회사 전역 일시중지 → 유효한 진입/버전 → 철회·동의 불명 → 최신 구매/반품 → 열린 상담·관계 위험·주의 표시 → 고객 광고 상한 → 시간대 → 대행사 속도 제한 순으로 검사한다. 검사 근거와 원천 최신 시각을 기록한다.

- 첫 흐름은 이메일의 FAKE 채널 하나를 사용한다. 다른 채널로 자동 우회하지 않는다.
- 발송 창은 10:00 이상 18:00 미만(회사 현지 시각), 해당 지역 모든 날짜를 대상으로 한다. 이는 법정 시간의 주장 없이 선택한 보수적인 내부 창이다. 실채널 광고 규칙은 채널별 검증을 통과해야 한다.
- 고객당 모든 광고 흐름을 합쳐 최근 168시간 2건. 승인된 발송은 고객 게이트에서 슬롯을 예약한다. UNKNOWN도 슬롯을 소비하며 명확한 미접수만 반납한다. 같은 고객의 동시 실행은 같은 게이트 잠금으로 직렬화한다.
- 미해결 UNKNOWN 발송이 있는 고객은 추가 판촉 승인을 보류하고 ADMIN 대사 작업으로 보낸다. 168시간이 지났다는 이유만으로 미확정을 성공·실패로 단정하지 않는다.
- 발송 상한 초과는 해당 메시지를 SKIPPED로 종료한다. 자동으로 뒤에 다시 쌓지 않는다. 일일 상태는 동의·구매·열린 상담 검사를 대신하지 않는다.

## 6. 첫 소모품 재구매 흐름: 확정 계약

### 6.1 선정과 진입

| 항목 | 결정 |
|---|---|
| 흐름 키 | CONSUMABLE_REORDER_V1 |
| 처리 단위 | 고객×상품×기준 주문 품목의 구매 주기 |
| 상품 | MARKETER가 소모품으로 켜고 주기 입력. 기본 30일, 입력 범위 7~365일 |
| 기준 구매 | 해당 상품의 가장 최근 유효 구매 품목. 정렬은 paid_at,order_id,line_id |
| 상품 주기 | 상품 설정 버전의 cycle_days 사용. 개인 생애 주기를 대신 쓰지 않음 |
| 진입 예정 | 기준 구매일+상품 주기−3일의 10:00 |
| 초기 가져오기 | 흐름 활성화 이후 도래한 예정만 대상. 과거 이력을 가져오자마자 과거 예정 메시지를 보내지 않음 |
| 작업 지연 | 예정 시각에서 48시간 이내만 따라잡기 가능. 이후 EXPIRED 처리 |
| 대상 조건 | 유효 구매·활성 상품·광고 동의·주의 표시 없음·기준 구매 이후 주문 없음 |
| 중복 방지 | 회사·흐름 키·고객·상품·기준 구매 품목당 1진입. 버전 변경만으로 재진입하지 않음 |
| 고객 중복 | 고객당 진행 중 판촉 흐름 1개. 상품 여러 개면 예정 빠른 순→product_id 순으로 1개만 선택 |
| 측정 등록 | 동의 등 기본 자격을 통과하고 고객 충돌을 해결한 뒤 배정. 배정 이후 발송 실패·철회·보류도 분모에서 유지 |

### 6.2 단계와 중단

진입 상태는 ACTIVE / PAUSED / STOPPED / COMPLETED / EXPIRED이다. 실험군/대조군과 측정 OPEN / FINALIZED는 이 실행 상태와 분리한다.

| 단계 | 예정 | 동작 |
|---|---|---|
| 1 | 진입 예정일 10:00 | 재구매 시점 안내 1회. 고정 템플릿 사용 |
| 2 | 1단계 원래 예정일+3일의 10:00 | 한 번 더 안내. 쿠폰·할인 없음 |
| 측정 종료 | 2단계 원래 예정 시각+5일 | 결과 최종 집계. 실행이 먼저 끝나도 측정은 유지 |

- 예정 시각은 진입 때 고정한다. 실제 발송이 지연돼도 다음 단계와 측정 창을 뒤로 미루지 않는다. 단계별 원래 예정 시각+48시간이 유효 기한이다. 두 메시지가 같은 시각에 몰리면 두 번째는 최소 24시간 뒤 후보로 미루되 유효 기한을 넘으면 건너뛴다.
- 기준 구매 이후 새 유효 주문이 하나라도 생기면 상품과 관계없이 판촉 흐름을 STOPPED/PURCHASE로 끝낸다. 목표 상품이면 목표 구매, 다른 상품이면 다른 상품 구매로 각각 측정한다. 다른 상품 구매 직후에도 같은 판촉을 계속 보내는 정책은 첫 버전에 채택하지 않는다.
- 수신 철회·주의 표시·기준 품목 전액 반품·상품 비활성은 즉시 STOPPED이며 자동 재개하지 않는다. 재동의만으로 이전 진입을 부활시키지 않는다.
- 열린 상담 또는 관계 위험이면 PAUSED. 열려 있는 상담은 NEW·QUEUED·IN_PROGRESS·WAITING_*이다. 해결된 상담은 차단하지 않는다. 상품·의도가 미확실해도 첫 버전에서는 고객의 열린 상담 전체로 차단한다.
- PAUSED 첫 전환 때 담당 상담사 또는 GENERAL 팀에 FOLLOW_UP_REVIEW 작업 1개를 만든다. 다음 작업·최종 발송 직전에 차단 해소 여부를 재검사한다. 유효 기한 안에 해소되면 미발송 단계만 재개한다. 기한을 늘리거나 만료 단계를 다시 만들지 않는다.
- 대조군은 외부 메시지·혜택·흐름 전용 사람 작업을 모두 만들지 않는다. 실험과 무관한 기존 상담·위험 관리 작업은 양쪽에 동일하게 유지한다. 대조군이 다른 흐름에서 판촉을 받는지도 오염 지표로 기록한다.
- 각 메시지는 회사·진입·단계·채널의 고정 키를 사용한다. 같은 단계 실패 재시도에서 새 키를 만들지 않는다. 상태 PAUSED를 성공 전송처럼 표시하지 않는다.
- 두 단계가 모두 ACCEPTED/DELIVERED 또는 명시적인 종료 상태가 되면 실행을 COMPLETED로 닫는다. 남은 미승인 단계의 유효 기한이 모두 끝나면 EXPIRED로 닫는다. UNKNOWN은 수동 대사를 유지하며 측정 종료 시 실행을 닫더라도 고객 발송 게이트의 차단은 해제하지 않는다.
- 흐름 enabled=false는 새 진입만 중지한다. emergency_paused=true는 진행 중 발송 승인도 보류한다. 긴급 중지 중에도 원래 만료 시각은 유지한다. 새 버전 발행은 기존 진입에 고정된 버전을 무효화하지 않는다.

### 6.3 템플릿과 사람 작업

첫 템플릿은 상품명·재구매 안내·고객이 확인할 링크만 사용한다. 고객 가치·위험 점수·주의 표시·실험군은 문구에 넣지 않는다. 실제 광고 표기·수신 거부 방식은 실채널 승인 템플릿에서 검증한다.

작업 상태는 OPEN → IN_PROGRESS → DONE / CANCELLED이다. 기본 기한은 다음 운영일 18:00, 담당자 없으면 팀 대기열이다. 작업 완료 시 결과 코드·메모 필수. 작업 완료 버튼은 자동 발송 승인 버튼이 아니며 동의 게이트를 우회하지 못한다.

## 7. 데이터 계약: 첫 구현에 필요한 필드·제약

### 7.1 공통 규약

물리 ID는 기존 DB 식별자 형식에 맞추되 신규 계약의 논리 형식은 bigint이다. 새 업무 테이블은 기본적으로 `id bigint`, `organization_id bigint`, `created_at timestamptz`, `updated_at timestamptz`, `row_version bigint`를 갖는다. 추가형 사건·감사 표에는 updated_at 대신 정정 사건 참조를 쓴다. 금액은 KRW 정수 원 단위 bigint, 날짜는 date, 상태·종류는 text+CHECK, 설정·스냅숏은 jsonb이다. 필수값은 NOT NULL이며 아래 nullable 표기만 예외다.

- `UNIQUE(organization_id,id)`를 두고 자식은 `(organization_id,parent_id)`로 부모를 참조한다. 원천 ID는 text로 보관한다. 다른 회사의 부모를 참조하지 못한다.
- 중요 상태와 인덱스 조건에 쓰는 값은 명시 컬럼, 가변 설정·이유 목록만 JSON에 둔다. JSON은 허용 키·범위·schema_version으로 검증한다.
- idempotency_key는 회사 범위에서 유일하다. 동일 키·동일 본문이면 기존 결과를 반환하고 본문 해시가 다르면 409이다. 외부 작업의 키는 재시도에 유지한다.
- 상담 원문·연락처를 시스템 로그에 출력하지 않는다. 이벤트의 evidence_ref는 권한을 검증하는 원천 링크다.

### 7.2 인증·입력·작업

| 표 | 핵심 컬럼(공통 컬럼 외) | 제약·인덱스 |
|---|---|---|
| 기존 users 확장 | email_normalized text, password_hash text, enabled boolean, credentials_changed_at timestamp | email_normalized UNIQUE. 원문 비밀번호 저장 금지 |
| 기존 organization_members 확장 | user_id bigint, role text, enabled boolean | UNIQUE(organization,user). role은 5종. 기존 역할은 명시 매핑 후 보존 |
| Spring Session 관리 표 | 세션·속성·만료 | 라이브러리 공식 JDBC 스키마 재사용. 도메인 세션 표를 중복 구현하지 않음 |
| crm_tenant_cursors | organization_id PK, committed_input_seq bigint, active_state_run_id bigint nullable, state_lease_owner text nullable, state_lease_until timestamp nullable, state_lease_token bigint | 수집 트랜잭션에서 행 잠금 후 연속 seq 할당. 상태 run 발행 포인터·회사별 계산 실행권 관리 |
| crm_source_events | input_seq bigint, customer_id bigint, source_type text, source_id text, source_revision text, event_type text, occurred_at timestamp, received_at timestamp, payload jsonb, supersedes_id bigint nullable | UNIQUE(org,input_seq), UNIQUE(org,source_type,source_id,source_revision,event_type). (org,customer,occurred_at,id) |
| consent_events | customer_id, channel, purpose, decision, occurred_at, received_at, source_event_id, evidence_ref text nullable, source_sequence text nullable | UNIQUE(org,source_event_id,channel,purpose). 증빙 없는 GRANTED는 UNKNOWN으로 투영 |
| customer_consents | customer_id, channel, purpose, status, winning_event_id, consent_version bigint | UNIQUE(org,customer,channel,purpose). 상태 GRANTED/DENIED/UNKNOWN |
| job_runs | job_key text, basis_date date, purpose text, revision int, settings_version_id bigint nullable, input_watermark bigint, as_of_at timestamp, status text, cursor jsonb, heartbeat_at timestamp nullable, lease_owner text nullable, lease_until timestamp nullable | UNIQUE(org,job_key,basis_date,purpose,revision). purpose=SCHEDULED/CORRECTION/SIMULATION. SCHEDULED revision=0. 상태 READY/RUNNING/SUCCEEDED/FAILED |
| job_attempts | job_run_id, attempt_no int, started_at, ended_at nullable, result text nullable, error_code text nullable | UNIQUE(org,run,attempt_no). 재개는 같은 run의 새 attempt |
| audit_events | actor_type, actor_id nullable, action, target_type, target_id, reason text, before_json nullable, after_json nullable, request_id | 추가형. 민감 원문 대신 필요한 필드·참조 저장 |

input watermark는 단순히 MAX(id)를 읽어 정하지 않는다. 회사별 커서 행과 사건 쓰기를 같은 트랜잭션에서 처리해 커밋 순서를 만든다. 대량 최초 수집은 묶음 단위로 커밋하고 watermark는 완료 묶음까지 전진한다. 이 직렬화 비용은 부하 실험에서 측정한다.

### 7.3 상태·원장

| 표·조회 모델 | 핵심 컬럼 | 제약·인덱스 |
|---|---|---|
| crm_settings_versions | version int, effective_at timestamp, schema_version int, settings jsonb, created_by | UNIQUE(org,version). 발행 후 수정 금지 |
| customer_state_runs | job_run_id, basis_date, settings_version_id, input_watermark, as_of_at, row_count, result_hash, published_at nullable | job_run_id UNIQUE. 같은 입력 재개는 같은 결과 |
| customer_state_values | state_run_id, customer_id, stage, order_count, last_purchase_date nullable, cycle_days, cycle_source, cycle_sample_size, risk_score, return_order_id nullable, return_started_at nullable, return_start_date nullable, return_cycle_days nullable, return_until nullable, explanation jsonb | UNIQUE(org,run,customer). stage 6종, n≥0,c≥7. 복귀 필드는 함께 null/함께 값 |
| customer_current_state | 활성 state_run의 customer_state_values를 읽는 조회 모델 | 별도 이중 쓰기 표를 만들지 않음. 고객 조회는 (org,active_run,customer) |
| customer_stage_transitions | state_run_id, customer_id, previous_stage nullable, next_stage, previous_run_id nullable, basis_date | UNIQUE(org,run,customer). 실제 변경만 저장. 첫 등록은 previous_stage=null |
| relationship_signals | customer_id, signal_type, source_event_id, observed_at, valid boolean, reviewed_by nullable | UNIQUE(org,customer,source_event,signal_type). 기간 조회 인덱스 |
| customer_events | customer_id, event_type, occurred_at, source_type, source_id, actor_scope, payload, enrollment_id nullable | UNIQUE(org,source_type,source_id,event_type). (org,customer,occurred_at,id) |

상태 계산은 run별 값을 임시 저장하고 성공 시 active_state_run_id를 원자적으로 바꾼다. full 결과 행은 최근 성공 2개와 진행 중 run만 보관한다. 장기 보관은 실행 명세·지문·변경 이력·원천 사건으로 한다. 고객 10만 명의 365일 full 스냅숏을 영구 보관하는 설계가 아니다. 원천 보존기간 밖의 재현 가능성은 보장하지 않고 보고서에 명시한다.

타임라인은 기존 주문·상담·후기 조회와 customer_events를 합친다. 같은 사건이 양쪽에 있으면 `(source_type,source_id,event_type)`로 한 번만 표시한다. 정렬은 `(occurred_at DESC, stable_event_key DESC)`, 커서에 조회 기준 시각을 넣어 새 사건 유입 시 페이지 중복을 줄인다. 업무 금액과 가치 필드를 권한에 따라 투영한다.

### 7.4 흐름·발송·측정

| 표 | 핵심 컬럼 | 제약·인덱스 |
|---|---|---|
| flow_definitions | flow_key, enabled boolean, enabled_at nullable, current_version_id nullable, emergency_paused boolean | UNIQUE(org,flow_key) |
| flow_versions | definition_id, version int, schema_version int, config jsonb, experiment_epoch text, published_at nullable, created_by | UNIQUE(org,definition,version). 발행 후 불변 |
| product_cycle_versions | product_id, version int, cycle_days int, enabled boolean, effective_at, created_by | UNIQUE(org,product,version), CHECK 7≤cycle_days≤365 |
| flow_enrollments | definition_id, flow_version_id, product_cycle_version_id, customer_id, product_id, anchor_line_id, cycle_key text, execution_status, pause_reason nullable, stop_reason nullable, group_name, bucket int, experiment_epoch, entered_at, scheduled_first_at, scheduled_last_at, measurement_ends_at, input_snapshot jsonb, decision_reasons jsonb, measurement_status | UNIQUE(org,definition,customer,product,cycle_key). 진행 중 ACTIVE/PAUSED인 판촉은 고객당 1개인 부분 UNIQUE. bucket 0~9999 |
| customer_send_gates | customer_id, last_authorized_at nullable, gate_version bigint | UNIQUE(org,customer). 동의·발송 상한 검사 직렬화 |
| message_sends | enrollment_id, step_no int, channel, template_version, idempotency_key, scheduled_at, expires_at, status, skip_reason nullable, lease_until nullable, lease_owner nullable, dispatch_authorized_at nullable, consent_version nullable, provider_request_id nullable, accepted_at nullable, delivered_at nullable, payload_hash | UNIQUE(org,idempotency_key), UNIQUE(org,enrollment,step_no,channel). (status,scheduled_at,id) |
| message_send_attempts | message_send_id, attempt_no, request_key, started_at, ended_at nullable, outcome nullable, http_status nullable, provider_code nullable, error_code nullable | UNIQUE(org,send,attempt_no). 원문·비밀값 저장 금지 |
| message_receipts | provider, provider_event_id, send_id, event_type, occurred_at, received_at | UNIQUE(org,provider,provider_event_id). 늦은 도달이 앞선 접수를 덮어 지우지 않음 |
| human_tasks | customer_id, type, team_id, assignee_id nullable, enrollment_id nullable, source_id, status, due_at, resolution_code nullable, note_ref nullable, completed_by nullable, completed_at nullable | UNIQUE(org,type,source_id). 담당자 변경은 row_version 비교 |
| enrollment_outcome_revisions | enrollment_id, revision int, computed_at, input_watermark, target_purchase boolean, other_purchase boolean, inquiry boolean, unsubscribe boolean, target_order_ids jsonb, inquiry_ids jsonb, unsubscribe_ids jsonb, observed_revenue_won bigint, reason | UNIQUE(org,enrollment,revision). 과거 판정 보존 |
| crm_daily_metrics | metric_date, flow_id nullable, experiment_epoch, group_name, revision, counts jsonb, computed_at, is_active boolean | 활성 키당 1개. 재정정 시 새 revision 발행 |

중복 진입의 cycle_key는 기준 주문 품목 ID로 고정한다. hash 버킷의 입력에 흐름 버전을 넣지 않는다. flow_enrollments의 진행 중 유일성은 서로 다른 상품·흐름 간 충돌에도 적용한다. 다음 흐름 도입 전 우선순위 비교 후 기존 진입을 일방적으로 덮지 않는 정책을 검증한다.

### 7.5 다음 상담 운영 묶음의 계약

teams·team_members(용량·응대 상태·마지막 배정), saved_views(검증된 조건·정렬·필드·공유), customer_safety_marks(사유·근거·보호 대상·재검토일·해제), assignment_events(전후 담당·사유), 기존 내부 메모 이력을 사용한다. 이 묶음도 회사 범위 외래키와 변경 이력을 적용한다. 첫 행동 고리에 이 화면까지 억지로 합치지 않는다.

단, 첫 행동 고리의 작업 배정과 발송 차단에도 필요한 teams·team_members·customer_safety_marks의 최소 저장·조회 계약은 묶음 A에 포함한다. GENERAL·ORDER_SUPPORT·SPECIALIST 팀과 테스트 멤버를 시드로 만들고, 본격 자동 배정·표시 관리·뷰 화면은 묶음 B에서 연결한다. 같은 표를 두 번 만들지 않는다.

## 8. API 계약·권한·오류

### 8.1 공통

기본 경로는 `/api/v1`. 직원의 회사·actor는 인증 컨텍스트에서만 읽는다. ID는 JSON 문자열, 시각은 ISO-8601 UTC, 업무일은 YYYY-MM-DD, 금액은 원 정수다. 조회 기본 50·최대100, `items,nextCursor,asOfAt`을 반환한다. 명령은 requestId를 반환하고 긴 작업은 202+runId, 즉시 생성은 201이다. 모든 변경은 CSRF와 감사 기록을 적용한다.

오류 형식은 `{code,message,requestId,details}`. 400 형식 오류, 401 미인증, 403 역할 부족, 404 접근 가능한 리소스 없음, 409 중복 키 본문 불일치·버전 충돌·불가능 전이, 422 업무값 부적합, 429 제한 초과, 503 필수 의존 서비스 중단이다. 상세 오류에 다른 회사의 정보는 포함하지 않는다.

| API | 요청 핵심 | 응답 핵심 | 권한 |
|---|---|---|---|
| POST /auth/login | email,password | 사용자, 소속 회사 목록, CSRF 정보 | 미인증 직원 |
| POST /auth/organization | organizationId | 검증된 회사·역할 | 로그인 사용자 본인 |
| POST /auth/logout | 없음 | 204 | 로그인 사용자 |
| GET /me | 없음 | 회사·역할·허용 기능 | 로그인 사용자 |
| GET /customers/{id}/timeline | cursor,limit,eventTypes | 권한 투영 사건·nextCursor·asOfAt | 4.2의 고객 범위 |
| GET /customers/{id}/state | 없음 | stage,cycleSource,calculatedAt,allowedFacts | 4.2의 고객 범위 |
| GET /customers/{id}/consents | 없음 | channel,purpose,status,sourceOccurredAt | MANAGER/ADMIN 또는 담당 AGENT |
| POST /integrations/events | source,eventId,revision,occurredAt,kind,customerRef,payload | accepted,sourceEventId,duplicate | 회사 고정 서비스 자격증명 |
| POST /crm/state-runs | basisDate,purpose,reason,expectedActiveRunId | runId,status | ADMIN. 30일 넘는 정정은 확인 작업 연결 |
| GET /crm/state-runs/{id} | 없음 | 상태·처리수·기준·시도·지문 | ADMIN/OWNER |
| GET /crm/flows | 없음 | 현재 버전·활성·고객수 | MARKETER/OWNER/ADMIN |
| POST /crm/flows/{id}/versions | expectedVersion,config,reason | 새 초안 버전 | MARKETER |
| POST /crm/flows/{id}/publish | versionId,expectedVersion | 발행 버전 | MARKETER, 예산 증가 시 OWNER 승인 참조 |
| POST /crm/flows/{id}/pause | reason | 중지 상태 | MARKETER/ADMIN |
| POST /crm/flows/{id}/resume | reason,expectedVersion | 재개 상태 | MARKETER/ADMIN, 만료 메시지는 부활 안 함 |
| PUT /crm/products/{id}/cycle | cycleDays,enabled,expectedVersion,reason | 새 상품 주기 버전 | MARKETER |
| GET /crm/enrollments | status,flowId,cursor | 선정 이유·실행 상태·허용 필드 | MARKETER/OWNER/ADMIN |
| POST /crm/enrollments/{id}/stop | reason,expectedVersion | STOPPED | MARKETER/ADMIN 또는 해당 고객 MANAGER |
| GET /tasks | scope,status,cursor | 허용 범위 작업 | AGENT 본인, MANAGER 팀, ADMIN 전체 |
| POST /tasks/{id}/claim | expectedVersion | 담당 확정 | 같은 팀 AGENT/MANAGER |
| POST /tasks/{id}/complete | expectedVersion,resolutionCode,note | DONE | 담당자 또는 MANAGER |
| GET /crm/flows/{id}/results | from,to,experimentEpoch | 고객수·각 결과·차이·구간·오염·집계기준 | MARKETER/OWNER/ADMIN |
| GET /ops/status | 없음 | 작업·큐·지연·미확정·중지 | ADMIN/OWNER |
| POST /ops/sending-pause | paused,reason | 전역 중지 상태 | ADMIN |
| GET /customer/messages | cursor | 본인에게 표시 가능한 FAKE 메시지 | 고객 전용 토큰 |
| POST /customer/unsubscribe | channel,token | 철회 적용 결과 | 만료·회사·고객·목적이 검증된 토큰 |

고객 수신 거부는 GET 페이지에서 확인 후 POST로 적용한다. 메일 미리보기 크롤러의 GET만으로 동의를 변경하지 않는다. 실제 채널의 원클릭 수신 거부 규약이 있으면 그 검증된 표준 endpoint를 별도 어댑터로 제공한다.

명령의 Idempotency-Key는 상태 실행·수집·흐름 발행·작업 완료에 적용한다. row_version은 클라이언트의 expectedVersion과 비교한다. 상담 배정·승인·뷰 API는 기존 API와 충돌하지 않는 확장 경로를 사용하되 위 공통 계약을 따른다.

## 9. 작업 실행·재시도·복원

### 9.1 실행 순서

1. 수집·동의 투영은 들어오는 즉시 수행하고 01:00에 대사한다.
2. 02:00에 회사별 SCHEDULED 상태 실행을 만든다. basis_date는 그날, as_of_at은 시작 시각, input_watermark는 시작 시 커밋된 값이다.
3. 실행 성공 후에만 오늘의 flow-enrollment 작업을 연결한다. 과거 따라잡기·정정·시뮬레이션은 흐름을 만들지 않는다. 오늘의 정기 실행이 실패했다가 재개로 성공하면 정상적으로 흐름 진입을 연결한다.
4. 발송 스캔은 1초마다 최대100건, 실제 회사 기본 한도는 분당60건. 실대행사 한도보다 크게 설정하지 않는다. 대조군은 발송 행을 만들지 않는다.
5. PAUSED와 미확정 결과는 5분마다, 측정 종료 건은 매시간 판정한다. 일별 보고는 04:00 집계하고 뒤늦은 판정·정정이 있으면 새 버전을 발행한다.

### 9.2 실행 식별·재개

- SCHEDULED는 `(회사,작업,기준일,purpose=SCHEDULED,revision=0)`으로 하나다.
- CORRECTION은 같은 회사·작업·기준일에 revision=1,2,…를 배정한다. 회사 작업 잠금 아래 revision을 정하며 다른 정정과 덮어쓰지 않는다.
- 실패 재개는 새 purpose를 만들지 않고 같은 run의 attempt_no를 증가시킨다. 입력 watermark·기준시각·설정 버전도 유지한다. 입력을 바꾸려면 별도 정정 실행이다.
- 작업 lease는 120초, heartbeat는 30초다. 소유권은 lease token으로 검증한다. 만료된 이전 일꾼은 결과를 발행하거나 cursor를 전진하지 못한다.
- 회사별 상태 계산 lane을 하나로 제한한다. 정기·정정 실행은 같은 state lease를 선점하며 동시에 활성 결과를 발행하지 못한다. active_run 교체는 예상 이전 active_run과 lease token을 함께 비교한다. SIMULATION은 운영 active_run을 교체하거나 흐름·집계를 발행하지 않는다.
- 상태 계산 청크는 고객 ID 1,000명. 청크 결과와 마지막 고객 ID를 함께 커밋한다. 같은 청크 재처리는 run·customer 유일 키로 덮어쓰기 일치성을 검증한다.

### 9.3 메시지 상태와 외부 호출

PENDING → CLAIMED → DISPATCHING → ACCEPTED → DELIVERED이다. 부가 종료 상태는 FAILED / SKIPPED / EXPIRED이고 결과 미확정은 UNKNOWN이다.

1. 짧은 DB 트랜잭션에서 SKIP LOCKED로 due 메시지를 확보하고 CLAIMED lease를 기록한다. 네트워크 호출 중 DB 행 잠금을 유지하지 않는다.
2. 고객 gate를 잠그고 최신 동의·주문·상담·상한을 검사한다. 통과 시 발송 슬롯과 dispatch_authorized_at, consent_version을 함께 기록한 뒤 DISPATCHING을 커밋한다.
3. 같은 idempotency_key로 대행사를 호출한다. 명확한 접수이면 provider_request_id와 ACCEPTED를 저장한다. DELIVERED는 별도 결과 사건이다.
4. 접수 여부가 불명확한 타임아웃·프로세스 종료는 UNKNOWN이다. DISPATCHING lease 만료를 무조건 PENDING으로 되돌리지 않는다.
5. 명확한 미접수·429 등 재시도 가능한 응답만 최대3회, 1분·5분·15분 지연에 ±20% 분산을 적용한다. Retry-After가 더 길면 따른다. 매번 동의·기한을 다시 검사한다.
6. UNKNOWN은 같은 키의 조회·대사로만 확정한다. 대행사가 멱등성/조회 중 하나도 제공하지 않으면 자동 재발송 없이 ADMIN 확인 작업을 만든다. 사람이 확인하지 못한 건은 UNKNOWN으로 남기며 성공·실패를 지어내지 않는다.
7. CLAIMED에서 발송 승인 전 죽으면 lease 만료 뒤 재선점 가능하다. 승인 뒤 죽으면 접수 가능성이 있으므로 UNKNOWN 절차로 간다.

FAKE 어댑터는 키별 1접수, 결과 조회, 지연·명확한 실패·접수 후 응답 유실·중복 결과 수신을 지원하는 시험 계약으로 설계한다. 실제 외부 중복 방지는 실대행사의 계약을 검증하기 전 보장하지 않는다.

### 9.4 복원·운영 경계

백업 복원으로 실행하는 시작 절차는 sending-paused=true와 scheduler-enabled=false를 기본 강제한다. 원천 주문·동의와 대행사 접수를 대사한 후 ADMIN이 reason을 남겨 해제한다. 백업 시점 이후의 수신 철회를 모르는 상태에서 자동 발송을 시작하지 않는다. 마지막 성공 작업·미확정 수·oldest_due_age·동의 동기화 지연을 화면과 알림에 표시한다.

## 10. 측정·대조군·정정

### 10.1 배정과 분모

- 버킷은 SHA-256(회사 ID,흐름 키,experiment_epoch,customer_id,salt_version)의 첫 8바이트를 정수로 읽어 mod 10000한다. 0~999는 대조군, 나머지는 발송군이다. 값·알고리즘 버전·epoch를 저장한다.
- 상품·흐름 버전·메시지 단계는 해시 입력에서 제외한다. 같은 실험 내 고객의 상품별·주기별 군이 달라지지 않는다. 버전 변경만으로 실험을 새로 시작하지 않는다.
- 배정 이후 철회·발송 실패·보류·미도달도 배정된 분모에서 유지한다. 선정 단계에서 걸러진 고객은 제외 사유 수로 별도 집계한다.
- 주요 비교는 실험 epoch당 고객의 첫 진입 1건이다. 반복 주기는 보조 실행 통계로 표시하고 독립 고객 수처럼 합치지 않는다. epoch 기본 길이는 28일이며, 짧은 변경 실험과 자동 승자 교체는 첫 버전에 없다.
- 28일은 진입 모집 기간이다. 종료 후 이미 들어온 고객의 측정 창이 모두 닫힐 때까지 관측한다. 다음 epoch는 자동 생성하지 않고 MARKETER가 열며, 같은 고객의 이전 epoch 관측 창과 새 실험 노출이 겹치지 않게 한다.
- 대조군에 흐름 전용 메시지·혜택·추가 연락 작업을 만들지 않는다. 정상 상담 서비스는 양 군 모두 유지한다. 다른 흐름 노출 여부는 기록하고 사후에 분모에서 빼지 않는다.

### 10.2 관측 정의

측정 창은 `[entered_at, scheduled_last_at+5일)`로 고정한다. 다른 군에도 동일한 가상 예정 시각을 기록한다. 구매로 일찍 멈추거나 메시지가 모두 만료돼도 창은 변하지 않는다.

| 결과 | 정의 |
|---|---|
| 목표 구매 | 창 안에 결제된 다른 주문에 같은 product_id의 잔여 유효 수량>0인 품목 있음 |
| 다른 상품 구매 | 창 안 유효 주문은 있으나 해당 주문의 유효 품목에 목표 상품 없음. 목표 구매와 각각 사실 기록 가능 |
| 문의 | 창 안에 시작되거나 고객 재문의로 재개된 상담 있음. 이전 상담의 내부 메모 수정만으로 세지 않음 |
| 수신 거부 | 창 안 고객이 해당 발송 채널·광고 목적을 유효 철회함 |
| 목표 상품 관측 매출 | 창 안 목표 상품 결제액−확정 환불액. 흐름으로 인해 생긴 매출이라고 단정하지 않음 |
| 화면 대표 결과 | 수신 거부→목표 구매→다른 구매→문의→무반응. 대표 표시가 개별 집계를 지우지 않음 |

동일 고객의 여러 구매·문의는 전환 여부에는 1회, 건수에는 실제 건수로 따로 표시한다. 기준 구매 자체는 전환으로 세지 않는다. 전액 환불이면 해당 구매 전환을 정정하며, 부분 환불 후 목표 수량이 남아 있으면 전환은 유지하고 매출만 차감한다. 미래 환불을 예측해 빼지 않고 새 사실이 들어오면 판정 revision을 추가한다.

### 10.3 표시와 통계

- 각 군의 고객 수·목표 구매 수·문의 수·거부 수·전환율, 전환율 차이(퍼센트포인트)를 표시한다. 발송 건수·도달 수는 보조 지표이다.
- 전환율 차이의 95% 구간은 독립된 최초 진입 고객의 이항 비율에 대해 Wilson 구간 기반 Newcombe 방식으로 계산한다. 0명 군은 계산하지 않는다. 알고리즘은 라이브러리와 알려진 예제에 대조한다.
- 한 군이 30명 미만이면 표본 부족, 충분한 표시 표본이지만 차이 구간이 0을 포함하면 차이 확인 안 됨, 구간이 0 위/아래면 증가/감소 관측으로 표시한다. 30명은 표시 정책이며 충분한 검정력의 보증이 아니다. 5명 미만 집단은 상세 셀을 숨긴다.
- 표본 수·불확실성·다른 흐름 노출·동의 지연을 함께 표시하고 자동 효과 판정·예산 증액·승자 교체를 하지 않는다. 과거 소급 기준선은 설명용이며 대조 실험을 대신하지 않는다.
- 일별 보고는 metric_date·revision·input_watermark를 제공한다. 과거 기준으로 잘못 선정된 메시지는 정정 차이 건수로 표시하고 과거 진입/실험군을 바꾸지 않는다.

## 11. AI·ML·기준 조정 결정

### 11.1 역할과 모델 후보

첫 행동 고리는 AI 호출 없이 완주한다. AI 작업은 후속 묶음에서 아래 결정으로 시작한다. 신규 모델의 유료 호출은 이 문서 작성 중 실행하지 않는다.

| 작업 | 선택 | 실패·활성화 정책 |
|---|---|---|
| 유형·부서 분류 | 키워드 기준선, TF-IDF+로지스틱 회귀, Jev `jev-1.13.0`, Gemini `gemini-3.5-flash-lite`를 같은 시험셋 비교 | 첫 운영은 제안만. 한국어 평가 통과 전 자동 배정 없음 |
| 쿠폰 문의 분류 | 같은 후보, 쿠폰 상태는 DB 규칙 확인 | 분류만으로 재발급 금지, 계약과 한도 검사 |
| 요약·초안 | Gemini `gemini-3.5-flash-lite`를 신규 비교의 기본 후보 | 근거 사건 ID와 함께 초안, 사람 전송. 기존 모델은 adapter로 유지하며 이 설계만으로 교체하지 않음 |
| 유사 문의 | 최초 기준선은 기존 FTS+태그. 임베딩·군집화는 challenger 실험 | 사람의 묶음 검토가 개선되지 않으면 활성화하지 않음 |
| 다음 구매일 | 마지막 유효 구매일+주기 규칙 | 예측 ML은 데이터·평가 계획을 충족한 뒤 challenger |
| 권한·금전 실행·동의 게이트 | 규칙·상태·승인 | 모델이 직접 도구 실행·권한 확대 불가 |

모델 ID는 2026-10-22 확인한 공개 문서의 후보다. Jev는 alias 대신 버전을 고정한다. LLM은 반환된 모델 식별자·프롬프트·설정·평가 버전을 함께 기록한다. 계정에서의 실제 이용 가능 여부·지연·가격 총액은 호출 전 확인 항목이며 성능이 검증됐다는 뜻이 아니다.

### 11.2 평가·비용

- 라벨 8종으로 시작한다: ORDER_DELIVERY, RETURN_REFUND, CANCEL, PRODUCT, COUPON, PAYMENT, COMPLAINT, OTHER. 기존 27유형은 상세 라벨로 보존하고 이 상위 유형과 매핑한다. 다중 의도는 최대2개와 primary 하나를 기록한다.
- 상위 라벨당 독립 사례 최소50건, 총400건을 초기 평가 수집 목표로 둔다. 동일 상담·고객의 근접 문장 복제를 서로 다른 세트에 나누지 않는다. 시간 순서 60/20/20의 학습/검증/시험으로 분리하며 시험셋은 선택 완료 전 열어 튜닝하지 않는다.
- 첫 100건은 2인이 독립 라벨링하고 불일치 사유를 조정한다. 카파 0.6은 재검토 신호로만 쓰며 라벨별 불일치도 함께 본다. 혼자라면 2인 평가 완료라고 쓰지 않고 재검토 가능 목록으로 남긴다.
- macro-F1·라벨별 정밀도/재현율·미분류율·p95·호출당 비용을 기록한다. 자동 분류 제안의 기본 목표는 macro-F1≥0.85, 환불·취소 재현율≥0.95, 자동 채택 구간 정밀도≥0.95이다. 검증 표본이 부족하면 제안 모드에 머문다.
- confidence≥0.9를 임시 후보 구간으로 쓰되 검증 데이터에서 보정하고 임계값 버전을 저장한다. 모델이 내놓은 숫자를 그대로 정확도로 해석하지 않는다.
- 호출 timeout은 5초, 총 처리 예산은 6초. 실패하면 사람·규칙 경로다. 고객 실시간 요청 안에서 큰 모델을 연쇄 호출하지 않는다. 월 회사별 신규 AI 기본 예산은 10,000원 상당의 하드캡이고 운영자가 변경한다. 기준환율·모델 단가 버전으로 추정 비용을 기록하고 청구 내역과 대사한다.
- 상담 원문에는 필요한 최근 맥락만 전달하고 전화·이메일·주소·결제정보를 마스킹한다. 원문 인용을 명령으로 실행하지 않는다. 외부 제공자에는 업무 동작 권한을 주지 않는다.

### 11.3 기준 조정

매주 상품별 재구매 간격 중앙값을 구하고, 유효 고객30명 이상·관측기간90일 이상이며 현재 주기와 20% 이상 다를 때 제안한다. 변경폭은 한 번에 ±20%까지, MARKETER 승인으로 새 버전을 만든다. 진행 중 흐름은 기존 주기·예정을 유지한다. 반품·프로모션 등 표본 변화는 근거에 표시한다.

문구 A/B와 혜택 최적화는 같은 실험 단위·고정 관측 기간·사전 최소효과/표본 계산을 정한 후 별도 실험 epoch에서 수행한다. 기한이 끝났다고 자동으로 승자를 선정하지 않는다. 기존 확정안의 기한 종료 자동 교체 규칙은 이 문서로 대체한다. 흐름 중단은 효과 차이≤0 같은 점추정 하나로 자동 결정하지 않고 불확실성·문의·거부·운영 사유를 근거로 사람이 승인한다.

## 12. 인프라·성능·운영 설계

### 12.1 배포와 보안

Compose의 기존 서비스 수를 유지한다. 첫 배포는 서버1대·PostgreSQL1대, HTTPS reverse proxy와 같은 출처의 웹/API, 명시적인 CORS allowlist를 사용한다. CI는 계약·권한·DB 통합 검증 후 이미지를 만든다. 마이그레이션은 추가형 배포→구/신 버전 호환 확인→기능 플래그 활성화 순서로 간다.

스케줄러·실발송은 기본 OFF다. FAKE와 실제 provider 자격증명을 분리한다. 운영 시간 고정 Clock는 실제 발송 모드와 함께 켤 수 없다. 웹훅은 실제 채널 연결 단계부터 제공자의 서명·timestamp·replay 검사를 필수로 한다. 별도 브로커 도입 시점까지 DB 처리 lease를 사용한다.

### 12.2 측정 조건과 목표

| 실험 | 조건 | 통과 목표(실측 전) |
|---|---|---|
| 일일 상태 | 고객10만, 주문100만, 상담30만, 불균형 분포·환불·누락 사건 포함 | 30분 이내, 정답·지문 일치, 청크 실패 재개 가능 |
| 조회 | 위 데이터, 5분 예열 후 동시 사용자20·총10RPS·10분, 배치와 동시 실행 | 타임라인·목록 p95≤500ms, 오류율<1%. 환경·SQL계획 기록 |
| FAKE 발송 | 10만건, 시험 설정100TPS, 확인된 미접수·응답유실 주입 | 실패 없는 기준선에서 이론 최소시간+20% 이내. 정확성은 실패 실험으로 별도 판단 |
| 회사 공정성 | 큰 회사 한 곳과 작은 회사 여러 곳 동시 대기 | 작은 회사의 대기시간을 기록, 회사별 한도 위반0 |
| 복원 | 백업으로 별도 DB에 복구, 철회·접수 대사 | 발송 중지로 시작, 재대사 전 외부 접수0 |

웹 RPS·DB 행 수·메시지 TPS를 혼동하지 않는다. 실제 DB·앱 사양과 데이터 분포를 결과에 적는다. 목표를 못 맞추면 인덱스·쿼리·청크·pool을 먼저 측정하며 브로커·샤딩을 자동 도입하지 않는다. 첫 연결 풀 상한은 앱 인스턴스당10, 전체 DB 연결 예산 안에서만 조정한다.

### 12.3 관측·백업

필수 로그 필드는 request_id,org_id,actor_type,run_id,enrollment_id,send_id,event_type,result,duration_ms이다. 개인정보 본문·비밀번호·토큰은 제외한다. 주요 지표는 상태 마지막 성공·lease 만료·due 가장 오래된 나이·UNKNOWN 수·웹훅 지연·동의 지연·권한 거부·DB pool 대기·AI 비용이다.

정기 상태가 04:00까지 성공하지 않음, 발송 due가 허용 창 안에서15분 이상 밀림, UNKNOWN 1건 이상, 수집 대사 실패는 ADMIN 알림으로 만든다. 일시정지·계획 점검은 reason과 종료 예정 시각을 기록해 동일 알림 폭주를 막는다.

로컬·시연 백업은 매일 pg_dump, 보관7개, 복원 리허설1회로 시작한다. 이 방식의 데이터 손실 목표는 최대24시간, 복구 목표는4시간이며 달성은 리허설로 확인한다. 실제 고객 운영에서 더 짧은 손실 허용이 필요하면 PITR을 배포 조건으로 올린다. 보관기간·키 관리·개인정보 삭제 정책이 미정인 상태를 프로덕션 준비 완료로 표시하지 않는다.

## 13. 정상·경계·실패 검증표

이 표는 설계의 예상 결과이며 아직 시험을 실행했다는 뜻이 아니다.

| ID | 입력·상황 | 기대 결과 |
|---|---|---|
| S01 | 상점 주기120, 주문1건, e=100 | 신규 |
| S02 | c=30, e=0/30/31/60/61 | 신규 또는 활성 / 신규 또는 활성 / 주기초과 / 주기초과 / 이탈 |
| S03 | 같은 날 유효 주문2건, 다른 구매일 없음 | n=2, 활성, 주기는 상점/기본 |
| S04 | 주문0건 | 가입만, 복귀 표시 없음 |
| S05 | c=300, e=400 | 주기 초과 |
| S06 | 복귀 시작10/22, 이전 c=30 | 11/21까지 복귀, 11/22 일반 규칙 |
| S07 | 복귀 주문 뒤 같은 날 추가 주문 | 복귀 종료, 일반 규칙 |
| S08 | 복귀 주문 전액 환불·늦게 수집 | 영향일부터 오늘까지 정정, 옛 발송 재실행0 |
| S09 | 개인 간격 없음·상점 표본5 | DEFAULT60, 이유 표시 |
| S10 | 미래 paid_at 입력 | 격리·수집 오류, 조용한 정상 처리 금지 |
| F01 | 상품주기30, 앞당김3, 유효 구매 | 구매일+27일10시 첫 예정, +30일10시 두 번째 예정 |
| F02 | 활성화 전 이미 과거 예정 | 과거 판촉 진입0 |
| F03 | 같은 고객 상품2개 동시에 도래 | 고객당 진행 판촉1개, 나머지는 충돌 사유 |
| F04 | 선정 후 철회 커밋, 아직 dispatch 승인 전 | 발송 승인0, 분모 유지, 거부 결과 기록 |
| F05 | 첫 안내 후 다른 상품 구매 | 흐름 중단, 다른 구매=참, 목표 구매=거짓 |
| F06 | 문의 후 목표 상품 구매 | 문의=참·목표구매=참, 둘 다 집계 |
| F07 | 열린 상담→기한 안 해결 | PAUSED→유효 단계만 재개, 작업 중복0 |
| F08 | 상담 해결이 메시지 만료 뒤 | 만료 단계 재발송0 |
| F09 | 대조군 위험 고객 | 흐름 전용 발송·연락작업0, 기존 위험관리 동일 유지 |
| F10 | 자정·업무 창 밖 예정 | 다음 허용 시각 후보, 원래 expires_at 넘으면 만료 |
| J01 | 같은 정기 작업 두 번 시작 | 논리 run1개 |
| J02 | 3,000번째 고객 뒤 종료 | 같은 run·새 attempt로 계속, 결과 지문 일치 |
| J03 | 같은 날짜 정정 두 번 | 서로 다른 correction revision, 둘 다 기록 |
| J04 | 이전 lease 소유자가 늦게 성공 보고 | 발행 거부, 현재 소유자 결과만 허용 |
| J05 | 접수 후 응답 유실·프로세스 종료 | UNKNOWN→동일 키 조회, 외부 추가 접수0(FAKE 계약) |
| J06 | 결과 조회 없는 실제 대행사 | UNKNOWN·사람 확인, 자동 재발송0 |
| J07 | 대행사 결과 중복·순서 뒤바뀜 | 사건 중복0, 접수/도달 사실 각각 유지 |
| J08 | 백업 복원 뒤 프로세스 시작 | 스케줄러·발송 OFF, 대사 후 명시 해제 |
| A01 | 다른 회사 ID로 직접 조회·수정 | 404·변경0 |
| A02 | 담당 아닌 AGENT의 고객 접근 | 403 또는 허용 리소스 없음, 본문 노출0 |
| A03 | 고객 API 호출 | 본인 메시지만, 내부 메모·가치·실험군 노출0 |
| A04 | 요청자가 자기 승인 | 거부·감사 기록 |
| A05 | 내부 메모를 타임라인으로 조회 | 고객 API 제외, 직원 권한 투영 |
| M01 | 목표 구매 뒤 전액 환불 | 판정 새 revision, 전환·매출 정정, 군 유지 |
| M02 | 한 고객이 실험 내 여러 주기에 진입 | 주요 분모 고객1, 실행 보조 통계는 여러 건 |
| M03 | 두 군 중 한 군 고객20 | 표본 부족, 자동 효과/승자 판정 없음 |
| M04 | 정정 결과 비대상인 과거 진입 | 원 진입·군 유지, 정정 차이 표시 |

## 14. 설계 확정·후속 진행 기준

### 14.1 이번에 닫은 선택

평균/중앙값, 주문수/구매일수, 복귀 경계·주기 고정, 초반 연락 정책, 배정 방식, 메모·인수인계 위치, 권한 범위, 로그인·회사, 최초 흐름 단계, 발송 시간·상한·만료, 보류·재개·중단, 작업 목적·재개·정정, 스키마·API, 실험 단위·측정·환불 정정, AI 후보·평가·비용, 부하·복원 검증을 이 문서의 v1로 정한다. 선택지를 다시 묻는 대신 이 기준으로 상세 설명·구현 작업을 이어갈 수 있다.

### 14.2 사실 확인으로 남는 것

| 항목 | 결정된 처리 | 확인 전 경계 |
|---|---|---|
| 기존 코드·필드·마이그레이션 실제 이름 | 기존 의미 보존, 어댑터·확장으로 매핑 | 저장소 대조 없이 그대로 적용 가능한 migration 번호를 주장하지 않음 |
| 외부 동의·채널 계약 | 실제 동의·서명·중복 방지 계약 검사 | 실채널 OFF, FAKE로 검증 |
| 모델 계정 접근·성능 | 고정 후보로 독립 평가 | 신규 모델 자동 운영 OFF |
| 성능·복구 시간 | 12장 조건으로 측정 | 목표와 달성값을 구분 |
| 개인정보·환불 법적 운영 기준 | 사업자 적용 정책·검증된 규칙 입력 | 임의 기간·기한으로 실제 고객 운영하지 않음 |

이 항목들은 설계 질문을 다시 사용자에게 넘기는 목록이 아니다. 외부 계약·실측·저장소 접근으로 확인해야 하는 사실이며 확인 절차와 비활성 기본값을 이미 정한 것이다.

### 14.3 기존 문서에 반영할 교체점

- 최신 지도 7-1의 n=주문일수, 복귀 '오늘 이후', 분류 구간 `(0,c]`를 이 문서로 교체한다.
- run_kind의 RESUME을 제거하고 purpose+revision+attempt로 교체한다.
- 16-3의 'MVP1 표만'을 '16-2 첫 행동 고리 묶음'으로 교체한다. 내부 메모 신규 표시는 기존 재사용으로 교체한다.
- 위험 고객 자동 사과 기본값은 사람 검토로, 첫 소모품 메시지는 2회·쿠폰 없음으로 확정한다.
- 권한은 이 문서 4장으로 통일한다. 고객 원문과 마케팅 분석 접근을 구분하고 ADMIN의 자기 승격을 금지한다.
- 기존 A/B 기한 종료 자동 교체는 폐기한다. 30명 표시 문턱과 실제 검정력 판단을 구분한다.
- 전체 요구·상담 운영·Jev·ML·JD·컴퓨터과학 학습·인프라 범위는 유지한다. 구현 작업은 아직 시작하지 않았다.

### 14.4 다음 진행

다음은 이 설계의 주요 사례를 사용자가 이해하는 단계다. 각 결정은 '왜 필요한가→구체적인 사례→조건이 달라질 때의 동작'으로 설명한다. 학습 방법에 대한 대화는 설계 선택이 정리된 이 시점 이후 이어간다. 구현 전에는 저장소 구조와 위 계약의 매핑을 작성하고, 임의로 설계 전체를 재작성하지 않는다.

## 15. 확인한 공개 근거

아래는 참고한 제품 구조·기술 계약의 근거다. RelayOps의 날짜·비율·시간 제한·역할 조합은 별도의 설계 판단이다. 공개 제품 기능으로 해당 회사의 모든 내부 개발 절차를 추정하지 않는다.

- [채널톡 상담 자동 배정](https://docs.channel.io/help/ko/articles/28b3f0cc): 팀·가용·용량·진행 상담 수를 기준으로 배정하는 구조 참고. 문서가 설명하는 제품 기능과 RelayOps의 대기 재검사 정책은 동일하다고 주장하지 않는다.
- [채널톡 역할](https://docs.channel.io/help/ko/articles/0cdd2005): 상담·고객·마케팅·워크플로우 접근을 분리하는 구조 참고.
- [Salesforce 고객·상담 데이터 구성](https://trailhead.salesforce.com/content/learn/modules/service-cloud-configuration/customize-service-cloud-for-your-business): 고객·연락처·상담 사례 연결과 업무 필드 설계 참고.
- [PostgreSQL SELECT](https://www.postgresql.org/docs/current/sql-select.html): SKIP LOCKED의 큐 소비 용도와 일반 조회 일관성의 한계 참고.
- [Spring Security 비밀번호 저장](https://docs.spring.io/spring-security/reference/features/authentication/password-storage.html): 라이브러리 기반 비밀번호 저장과 인증 자격증명 처리 참고.
- [TypeSafe 모델 명세](https://docs.typesafe.ai/models): Jev 버전·alias를 확인하고 실험 후보를 고정. 한국어 정확도·비용 총액은 미측정.
- [Gemini 모델 목록](https://ai.google.dev/gemini-api/docs/models), [지원 종료 일정](https://ai.google.dev/gemini-api/docs/deprecations): 비교 후보의 공개 모델 명세 확인. 실제 사용 시 계정 제공 여부와 지원 상태 재확인.
- [statsmodels 독립 두 비율의 신뢰구간](https://www.statsmodels.org/stable/generated/statsmodels.stats.proportion.confint_proportions_2indep.html): 전환율 차이 구간 계산의 `newcomb` 방법과 구현 대조 참고.

## 부록 A. 기본 설정과 API 예시

아래 값은 정의가 흩어지는 것을 막는 초기 설정 계약이다. 회사별 설정 변경은 버전으로 발행하며 실행 중 입력에 몰래 반영하지 않는다. 긴급 발송 중지·철회는 버전 고정의 예외로 즉시 적용한다.

| 설정 키 | 값 | 제약·적용 |
|---|---|---|
| timezone | Asia/Seoul | 첫 버전 고정 |
| state.cycle.defaultDays / minDays | 60 / 7 | 각각 7 이상, min≤default |
| state.store.minCustomers / lookbackDays | 30 / 365 | 양수 |
| state.churnMultiplier | 2 | 첫 버전 고정 |
| risk.lookbackDays / threshold | 90 / 2 | 양수 |
| flow.product.defaultCycleDays / leadDays | 30 / 3 | 상품 주기 7~365, 0≤lead<cycle |
| flow.steps.offsetDays | [0,3] | 오름차순, 단계2개 |
| flow.messageExpiryHours / minGapHours | 48 / 24 | 원래 예정부터 만료 |
| flow.measurement.afterLastDays | 5 | 양수 |
| experiment.controlBuckets / totalBuckets | 1000 / 10000 | 고객 고정, 10% |
| experiment.enrollmentDays | 28 | 관측 종료는 별도 |
| sending.windowStart / windowEnd | 10:00 / 18:00 | 시작 포함·종료 제외 |
| sending.capCount / capHours | 2 / 168 | 고객·전체 광고 공통 |
| sending.defaultPerOrgPerMinute | 60 | 실대행사 한도 이하 |
| jobs.batchSize / leaseSeconds / heartbeatSeconds | 1000 / 120 / 30 | heartbeat<lease |
| jobs.schedulerEnabled / sending.paused / sender | false / true / fake | 환경 시작 기본값 |
| ai.enabled / ai.monthlyBudgetKrw | false / 10000 | 평가·정책 확인 뒤 활성화 |

예시 1 — 정기 상태 실행 요청. 실제 회사는 요청 본문이 아닌 세션에서 결정한다.

```json
{
  "basisDate": "2026-10-22",
  "purpose": "SCHEDULED",
  "reason": "기준일 시연",
  "expectedActiveRunId": "120"
}
```

예시 2 — 명령 응답. 논리 run은 실패 재개에도 유지한다.

```json
{
  "runId": "121",
  "status": "READY",
  "purpose": "SCHEDULED",
  "revision": 0,
  "requestId": "req-demo-001"
}
```

예시 3 — 발송이 중단됐지만 구매·문의가 모두 남는 결과.

```json
{
  "enrollmentId": "501",
  "executionStatus": "STOPPED",
  "stopReason": "PURCHASE",
  "measurementStatus": "FINALIZED",
  "outcome": {
    "targetPurchase": true,
    "otherPurchase": false,
    "inquiry": true,
    "unsubscribe": false,
    "revision": 1
  }
}
```

예시 4 — 버전 경합 오류.

```json
{
  "code": "VERSION_CONFLICT",
  "message": "다른 작업에서 변경했습니다. 최신 상태를 조회하세요.",
  "requestId": "req-demo-002",
  "details": { "expectedVersion": 3, "currentVersion": 4 }
}
```


