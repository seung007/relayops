# RelayOps AI 인수인계

마지막 갱신: 2026-10-16 (ADR-058 제품 정의를 CRM 중심으로 고정·잠금, ADR-057 고객 관계 분석 설계 문서 반영)
현재 단계: **MVP 1 핵심 흐름 구현, 잔여 구현·검증 있음 + MVP 2~3 구현 단계 0~2 구현, 단계 3·4 API·DB와 콘솔 화면, 단계 5a·5b 일부(V19·V20)와 콘솔 화면. ADR-056으로 Gemini 측정 전 단계 3을 시작했고 측정 전이라 탐지 성능을 주장하지 않는다. 단계 6은 시작 전. Gemini 확인용 측정은 남아 있다.**

설계 문서 통합(2026-10-26): **설계 기준은 `docs/design/RelayOps_설계서.md` 한 파일.** 맨 위 0-4 열린 질문 표에서 남은 결정을 이어 가요. 흐름 9칸은 `docs/design/재구매유지_흐름.md`, 결정 기록은 `research/relayops-expansion/자료실/01_결정사항.md`. 예전 최종기준·지식노트·Codex v1·정정안·확정안·통합검토·설계계약서는 `docs/archive/design/`로 옮김(대체됨 표시). v6·MVP2-3 출력물설계는 그대로. 구현은 아직 안 함. 다음: 사용자 검토 → 열린 질문 결정 → 구현·PPT·시연 영상.

세부 설계 마무리(2026-10-22, ADR-061, 결정사항 D27~D30): 구현 전 설계 기준은 `docs/design/RelayOps_세부설계_최종기준.md`. 적용 순서는 결정 장부 → 최종 기준 → Codex v1(`docs/design/RelayOps_세부설계_결정본_v1.md`) 중 부딪히지 않는 상세 → 지식노트(`docs/design/전체설계지도_지식노트.md`). 구현은 아직 안 함. 다음: 사용자가 최종 기준을 사례로 이해한 뒤 첫 구현 묶음(지식노트 16-2) 시작 지시를 기다림.

옛 전제 문서 보관(2026-10-22, 결정사항 D25): `docs/archive/`는 옛 전제 문서라 읽지 않는다(훅이 막음). "옛 전제 · 대체 예정" 표시가 붙은 절은 설계 기준으로 쓰지 않는다. 본질·문제 문장은 새로 정함(ADR-060, 결정사항 D26). 다음: MVP 기준 승인 → 재구매·유지 두 번째 묶음.

설계 재정비(2026-10-22): **지금은 설계 단계다.** 설계 순서 ① 입장별 상황 → ② 해결 흐름 9칸 → ③ 묶기 → ④ 성과 정의 → ⑤ MVP → 그 뒤 기술(결정사항 D12~D15). 시범은 재구매·유지 18개 상황. 틀 1장과 18개 목록, 첫 흐름 3개 초안까지 함. 상태·발송·돈 정보·기준 조정 기준(결정사항 D17~D21)과 흐름은 CRM의 기능·상담 연결(D22~D24)을 정함. 첫 흐름 3개와 쿠폰 문의 연결 흐름을 `docs/design/재구매유지_흐름.md`에 씀. 다음 한 단계: 둘째 묶음(늦은 재구매, 30일 미재구매, 충성 고객 객단가)을 같은 형식으로. 작업 규칙은 ADR-059(`.claude/rules/`). 아래 구현 기록은 설계 재정비 전 상태다.

## 구현 진행 기록 (작업 브랜치 `claude/exciting-mendel-08utyf`, 검토 전 main에 합치지 않음)

사용자 지시(2026-10-14): 단계 0(ADR-055) → 단계 1(V15) → 단계 2(V16)까지 진행하고 멈춘다. 단계 3은 Gemini 측정 뒤 사용자 지시로 시작한다. 기준 커밋 `57b9c41`(origin/main). 이전 브랜치 커밋 `3ffa1a7`·`d9b282f`·`968f279`·`af66701`은 합치지 않았다.

| 단계 | 상태 | 실행한 시험(당시 기록) | 미실행 시험과 사유 | 남은 일 |
|---|---|---|---|---|
| 0 고객 화면 앱 분리 | 구현·인수 조건 통과 | Java 전체 139건, 세 스택 API E2E 14개 + E2E-07·08, 고객 화면·콘솔 역할·고객 의견 브라우저 E2E, Python 38건, web·customer 타입 검사·빌드 (CHANGELOG) | 배포 이미지 실제 빌드(이 환경의 Docker 빌드는 프록시 인증서 문제로 과거 실패, CI Deploy에서 확인 필요) | 없음 |
| 1 기반과 고객 연결 (V15) | 구현·인수 조건 통과, 세부 시험 보류 2건(대조표) | Java 전체 153건, 세 스택 API E2E 15개+E2E-07·08, 브라우저 E2E 3종, 데이터 있는 DB에 V15 적용 확인. 2026-10-14 보완: 생성기 결정론 3건, `world:reset` 1회 실행, 동시 수집 시험 | 대조표의 보류 항목 | 정순·역순 수집 비교 기록(M-47)은 단계 6 `evaluate-world.py` |
| 2 원천 확장·분류 축·고객 누적 요약 (V16) | 구현·인수 조건 통과, 세부 시험 보류 1건(대조표) | Java 전체 161건, Python 40건, 세 스택 API E2E 16개+E2E-07·08, 브라우저 E2E 4종, V16 적용 확인. 2026-10-14 보완: Gemini 요약 가짜 응답 시험 9건, Java 요약 저장 검사 4건 | 실제 Gemini(지시로 호출하지 않음) | 분류 요청 버전 v2 전환(CONTRACTS 10.8.6), Gemini 요약 품질 측정 |

**2026-10-14 A~F 뒤 재실행** (대상 커밋 `48e0533`, 클라우드 Linux 컨테이너, Java 17.0.20, Node 22.22.0, Python 3.13.16, Docker 29.8.2·PostgreSQL 17, Local Baseline, 실제 Gemini 미호출):

| 명령 | 결과 |
|---|---|
| `apps/backend`: `./gradlew test` (Testcontainers `postgres:17-alpine`) | 174건 통과, 실패 0 |
| `apps/ai`: `uv run pytest -q` | 52건 통과 |
| `node scripts/e2e-three-stack.mjs` | 16개 중 16개 통과 |
| `node scripts/e2e-three-stack.mjs --only E2E-07`, `--only E2E-08` (AI 서버 내린 상태) | 각 1개 중 1개 통과 |
| `uv run --with playwright==1.56.0 python scripts/e2e-{customer,console,voc,intel}-ui.py` | 4종 통과 |
| `npm run world:reset` (시드 20261006, 커밋 `4d83b5c` 시점) | 수집 고객 260·524·109, 주문 3767, 후기 860, VOC 원천 953+120, `synthetic_world = true` |
| `npm run docs:all` | 통과. lint 오류 0, 경고 23(외부 수집 원문 16), 이번 변경으로 새 경고 없음 |
| `npm test` | 45건 통과 |
| `apps/web`·`apps/customer`: `npx tsc --noEmit`, `npm run build` (2026-10-14 추가 실행, 대상 커밋 `f9061f6`. 검토 수정 5 `084ea1a`의 `customer-intel-view.tsx`·`lib/api.ts` 변경 확인용) | 두 앱 모두 타입 검사 오류 0, 빌드 성공 |
| 미실행 | 배포 이미지 빌드(위 사유, CI Deploy에서 확인) |

**CONTRACTS 10.8.7~10.8.10 사용자 승인(2026-10-15).** 단계 3~5b 구현에서 정한 값을 해당 절(10.2·10.4·10.5·10.6.3·10.7·10.8.4·10.8.5)로 옮겼다. 확정 10.4와 다르던 권한 두 곳(제안 승인 요청에서 팀장 제외, 보고서 전달의 기획자는 설정 시만)은 10.4에 맞춰 코드를 고쳤다. 설계 결정은 바꾸지 않았다.

### 2026-10-15 밤 작업 기록 (PR #2, 사용자 지시: 콘솔 화면 → PC 시연 모드 → 단계 3·5a·5b 남은 것 → 단계 6)

| 순서 | 상태 | 실행한 시험 | 미실행·건너뜀 |
|---|---|---|---|
| 1 콘솔 화면 | 완료 | 웹·고객 앱 타입 검사·빌드, Python 52건, 세 스택 E2E 16/16, E2E-07·08 각 1/1, 브라우저 E2E 5종(새 `e2e-improve-ui.py` 포함), Java 전체 189건(커밋 `bba3791`), docs:all 오류 0 | 평가 후보 화면(5b 평가 환류 미구현이라 순서 5에서) |
| 2 PC 시연 모드 | 완료(이미지 빌드 검증만 미실행) | `docker compose … config`로 덧씌우기 확인(공개 포트 8088·8089 두 개만, 127.0.0.1), `DEMO_PASSWORD` 없으면 시작 거부, caddy 해시 생성, 세계 v1 수집 + world-gold 의견 분석 1073건 성공(35초) + 2026-03-01 탐지에서 미니 블렌더(PRODUCT·DEFECT) 후보 1건 + DEPLOYMENT 11절 날짜대로 확정·가치·영향 분석·제안·승인·보고서까지 API로 확인(기준 기간 2026-02-08~04-05), 시연 고객 번호 쿼리(1,5,17), `demo:down`·`--reset` 실행 | **미실행**: 이미지 빌드와 `demo:up` 전체 실행. 이 환경의 Docker 빌드가 프록시 인증서 문제(pypi 인증서 검증 실패)로 실패하고, 처음 두 번은 BuildKit 저장소 오류. 외부 터널은 지시대로 제외 |
| 3 단계 3 남은 것 | 완료 | `Stage3IntegrationTest` 10건(재계산·작업 의견·D32·경계값 4건 추가), Java 전체 194건(커밋 `cb67da6`), web 타입 검사, docs:all | E2E는 순서 4 끝에 함께(규칙). 상품 미상 묶음 시험은 아직 보류 |
| 4 단계 5a 남은 것 | 완료(M-59 기준 되돌림·결과 보고 전달 제외) | `Stage5aRemainingIntegrationTest` 4건·`Stage5aIntegrationTest` 4건, Python 54건, web 타입 검사·빌드, 세 스택 E2E 16/16, E2E-08 1/1, 브라우저 E2E 5종(AI 초안 단계 포함), E2E-07은 회귀 스크립트에서 AI 서버 종료 대기 명령(`ss`)이 없어 포트 경합으로 실패 → 같은 코드로 단독 재실행 1/1 통과. Java 전체는 아래 | M-59 집계 기준 되돌림(M-59 정의 확인 시간 부족), 결과 보고 전달 |
| 5 단계 5b 남은 것 | 완료 | `Stage5bEvaluationIntegrationTest` 1건·`Stage5bIntegrationTest` 2건·`Stage5aRemainingIntegrationTest` 5건, Java 전체(순서 4 커밋 `4efa78b` 기준) 198건, Python 평가셋 내보내기 1건, web 타입 검사·빌드, 브라우저 E2E `e2e-improve-ui.py`(평가 후보 승인·평가셋 내보내기 포함) 통과. 순서 5 Java 전체·Python 전체는 아래 회귀 | `evidence_links` 표 대신 개정판 인용 표 사용(10.8.13) |
| 6 전체 시험 | 완료(아래 최종 회귀) | 새 시험: AC-VOC-10·29·31, 상품 미상 묶음, 식별 (a)(b), 요약 입력 상한, AT_RISK 60일·HIGH_VALUE 동점 경계, 세계 v1 I1 브라우저 E2E `e2e-world-i1-ui.py`(탐지 2026-03-01 → 확정 → 가치 → 영향 분석 → 승인 2026-04-05 → 전달 → 결과 2026-07-31 → 계보) 통과. 시험 중 찾은 오류 2건 수정(상품 미상 원천이 상품 0으로 묶임, 결과 보고의 미연결 비율 0이 "-"로 보임) | 별칭 재지정 시험(공개 경로 없음), `M-52`·`M-47` 집계 도구 `evaluate-world.py`(미구현) |

**AC-VOC-01~36 자동 시험 대응 (AC-VOC-12는 결정 2로 보류, 2026-10-15)**

| AC | 시험 |
|---|---|
| 01·02·04 | `Stage2IntegrationTest.reviewSourceIsCreatedOnce_AC_VOC_01_andSplitAndCorrected_AC_VOC_02_04` |
| 03 | `fourSourceTypesAreIngestedAndEventsOnlyAreContext_AC_VOC_03` |
| 05 | `sharedEmailWithDifferentPhonesGoesToReview_AC_VOC_05` |
| 06·23 | `productKeyRepeatNeedsFiveSourcesAndThreeCustomers_AC_VOC_06_andOneOpenIssuePerKey_AC_VOC_23`, `recalculationOfPastRunIgnoresLaterCorrections_AC_VOC_23` |
| 07 | `criticalExpressionMakesHighSeverityCandidateFromOneSource_AC_VOC_07` |
| 08 | `confirmWithoutValidEvidenceIsRejectedAndLeavesNoReason_AC_VOC_08` |
| 09·13·32 | `flowFromConfirmedIssueToApprovedActionAndDelivery_AC_VOC_09_13_32` |
| 10 | `productAndLogisticsActionChangesNothingInSupportPolicyOrAiEvaluation_AC_VOC_10` |
| 11 | `actionTransitionsAndCompletionNeedsOutcome_D44_AC_VOC_11`, `outcomeRecomputesBothPeriodsAndUnlocksCompletion_D46_D47_AC_VOC_11_andLineage_AC_VOC_26`, `notMeasurableWhenDenominatorIsZero_D47` |
| 14 | `externalNumberStaysAsClaimOnly_AC_VOC_14` |
| 15 | `routingApprovalLegalAndConversationCodeDoNotDependOnValue_AC_VOC_15` |
| 16 | `VocIntegrationTest.compoundTextSplitsIntoSeparateObservationsAndBadSpansAreDropped` |
| 17 | `VocIntegrationTest.correctionKeepsAiOriginalAndHistoryAndBlocksReanalysis` |
| 18 | `VocIntegrationTest.agentCorrectsOnlyObservationsOfAssignedCases`, 브라우저 `e2e-voc-ui.py` |
| 19 | `VocIntegrationTest.collectsClosedCasesOnlyOnceFromCustomerMessages` |
| 20 | `sameCustomerDecisionAddsAliasOnlyAndProfileShowsBoth_AC_VOC_20` |
| 21 | `reingestingOrShufflingBatchCreatesNothingAndKeepsIdentity_AC_VOC_21` |
| 22 | `recalculationIsIdenticalUntilLedgerChanges_AC_VOC_22` |
| 24 | `plannerCannotReadCasesOrKpisButSeesMembers_AC_VOC_24`, 기획자 가린 근거는 `lineage(… 4 …).masked`·평가 후보 가린 원문 시험 |
| 25·28 | `correctedSourceBecomesCandidateAndOnlyApprovedOnesEnterAVersion_AC_VOC_25_28`, Python `test_evaluation_set_export.py` |
| 26 | 위 11의 결과 시험 후반, 브라우저 `e2e-world-i1-ui.py` |
| 27 | `aiDraftIsCheckedBeforeSaving_AC_VOC_27` |
| 29·30·31 | `dictionaryExpressionInNeutralObservationStillBecomesCritical_AC_VOC_29`, `severityDerivationRegradeInteractionAndSafetyFlags`, `nonDictionarySafetyIssueIsCandidateOnlyWhenAiSuggestsSeverity_AC_VOC_31` |
| 33 | `returnWithRefundButNoReceivedAtIsRejectedAlone_AC_VOC_33` |
| 34·35·36 | `customerSummaryOnlyStoresCitationsInsideInput_AC_VOC_34_35_36`, `routingApprovalLegalAndConversationCodeDoNotDependOnSummary_AC_VOC_35`, `reviewStageIsFixedWhileThresholdsAreEmpty_AC_VOC_36` |

**최종 회귀 (2026-10-15, 커밋 `77be926` + E2E 스크립트 수정, 클라우드 Linux, Docker PostgreSQL 17, Local Baseline·world-gold, 실제 Gemini 미호출)**

| 명령 | 결과 |
|---|---|
| `apps/backend`: `./gradlew test` | 208건 통과, 실패 0 |
| `apps/ai`: `uv run pytest -q` | 55건 통과 |
| web·customer `tsc --noEmit`·`npm run build` | 통과 |
| `node scripts/e2e-three-stack.mjs` | 16개 중 16개 통과 |
| `--only E2E-07`, `--only E2E-08`(AI 서버 내린 상태) | 각 1개 중 1개 통과 |
| 브라우저 E2E `e2e-{customer,console,voc,intel}-ui.py` | 4종 통과 |
| 브라우저 E2E `e2e-improve-ui.py` | 묶음 실행에서 1회 실패(AI 초안 제안 줄에도 상품명이 있어 목록 선택이 두 줄에 걸림, 시험 스크립트 문제) → `.first`로 고친 뒤 새 원장·같은 원장에서 각 1회 통과 |
| 브라우저 E2E `e2e-world-i1-ui.py --seed`(world-gold) | 통과 |
| `npm run docs:all` | 오류 0, 경고 23(외부 수집 원문 16), 이번 변경으로 새 경고 없음 |

서버·PostgreSQL 컨테이너는 시험 뒤 종료. 이미지 빌드·`demo:up` 전체 실행은 순서 2와 같은 사유(프록시 인증서)로 미실행.

**origin/main(PR #3 상담 분석 개선, `bb67362`) 합친 뒤 (2026-10-15, 합침 커밋 `1e711f2`)**: 충돌은 `docs/CHANGELOG.md` 한 곳(두 쪽 항목 모두 유지). PR #3의 상담 분석 파일은 main과 같음. Java 전체 208건 통과·실패 0, Python 89건 통과(PR #3 86건 + 이 브랜치 3건), `npm run docs:all` 오류 0·경고 23(새 경고 없음). 세 스택·브라우저 E2E는 다시 돌리지 않음(지시 범위 밖).


### 단계 3·4 진행 기록과 조건 대조표 (2026-10-15 사용자 지시, REQUIREMENTS 11절 11·12행, TEST-PLAN 4.5 단계 3·4)

| 단계 | 상태 | 실행한 시험 | 미실행·건너뜀 |
|---|---|---|---|
| CI 정비 | 완료 | GitHub CI #8(새 액션 버전) 통과 | 없음 |
| 3 반복 문제 (V17) | API·DB 구현 | `Stage3IntegrationTest` 5건, Java 전체 179건(커밋 `2745831`), Python 52건 | 재계산 API·작업 의견(댓글)·D32 해결 확인·재문의 비율·콘솔 화면: 시간 제한으로 건너뜀. 시험 코드(`spike_rules.py`) 분포 비교 미실행 |
| 4 고객 가치 (V18) | API·DB 구현 | `Stage4IntegrationTest` 4건, Java 전체 183건(커밋 `a6e0a1a`) | Customer 360 스냅샷 연결·콘솔 화면 건너뜀 |
| 5a 개선 흐름 (V19) | 일부 구현 | `Stage5aIntegrationTest` 4건, Java 전체 187건·Python 52건·세 스택 E2E 16/16·E2E-07·08 각 1/1·브라우저 E2E 4종 통과(커밋 `26a345c`, 클라우드 Linux, Docker PostgreSQL 17, Local Baseline) | 건너뜀(시간 제한): AI 초안·결과 기록·지표·계보·작업 의견·보고서 조립·콘솔 화면 |
| 5b 근거·평가 환류 (V20) | 외부 근거 자료만 | `Stage5bIntegrationTest` 2건, 최종 회귀는 아래 | 건너뜀: 내부 3유형(유형 이름 미확인), 근거 연결, 평가 후보·평가셋(AC-VOC-25·28) |
| 6 전체 시험 | 시작 안 함 | — | 시간 제한(04:20 KST) |

**2026-10-15 마감 회귀** (대상 커밋 `b872be6`, 코드는 `1d30d50`과 같음. 클라우드 Linux 컨테이너, Docker PostgreSQL 17, Local Baseline, 실제 Gemini 미호출): Java 전체 `./gradlew test` 189건 통과·실패 0(`1d30d50`). 처음 묶어 돌린 E2E는 서버 기동 출력이 파이프에 물려(백그라운드 서버가 파이프를 계속 잡음) 30분 제한으로 중단됐고, 다시 명령별로 나눠 각각 timeout을 붙여 실행함:

| 명령 | 결과 |
|---|---|
| `stack.sh up`(출력은 파일, timeout 600초) | 기동, Flyway v20 |
| `node scripts/e2e-three-stack.mjs`(timeout 600초) | 16개 중 16개 통과 |
| `--only E2E-07`, `--only E2E-08`(AI 서버 내린 상태, 각 timeout 300초) | 각 1개 중 1개 통과 |
| 브라우저 E2E `e2e-{customer,console,voc,intel}-ui.py`(각 timeout 300초) | 4종 통과 |
| `uv run pytest -q`(timeout 300초) | 52건 통과 |
| `npm test`(timeout 300초) | 45건 통과 |

서버와 PostgreSQL 컨테이너는 시험 뒤 종료.

| 단계 | 조건(출처) | 구현됨 | 시험됨 | 보류·이유 |
|---|---|---|---|---|
| 3 | `AC-VOC-06` 여러 원천 반복 → 근거 연결 후보 | REPEAT 상품 키 56일 5원천·3고객 | `productKeyRepeatNeedsFiveSourcesAndThreeCustomers_AC_VOC_06_…`(4건 미달·5건 후보) | — |
| 3 | `AC-VOC-07` 고위험 1건 | HIGH_SEVERITY CRITICAL 1원천 | `criticalExpressionMakesHighSeverityCandidateFromOneSource_AC_VOC_07` | — |
| 3 | `AC-VOC-08` 근거 없는 확정 거절 | 409 `ISSUE_HAS_NO_EVIDENCE`, 이력 없음 | `confirmWithoutValidEvidenceIsRejectedAndLeavesNoReason_AC_VOC_08` | — |
| 3 | `AC-VOC-23` 두 번 탐지, 열린 Issue 키당 하나 | 열린 키 유일 인덱스, 새 근거만 연결, 재계산 API | AC-VOC-06 시험 후반, `recalculationOfPastRunIgnoresLaterCorrections_AC_VOC_23` | — |
| 3 | 규칙 경계값(4건·2명, 한 고객 5건, 직전 평균 0) | REPEAT·SURGE | 4건 미달, `repeatNeedsThreeCustomersNotJustFiveSources`, `surgeWithZeroPriorAverageUsesCountAndCustomersOnly` | — |
| 3 | 상품 미상 묶음 고위험만, 원천 수 단위 | 구현. 2026-10-15 시험 중 상품 미상 원천이 상품 0으로 묶이던 `wasNull` 순서 오류를 찾아 고침 | `productUnknownGroupFiresOnlyHighSeverityCountedBySources` | — |
| 3 | 반려·종결 뒤 재탐지 | 결정 뒤 원천만 | `permissionsTransitionsAndRejectedKeyUsesOnlyLaterSources_D30_D31_D33` | — |
| 3 | 올린 심각도만 세는 고위험(속성 기본 HIGH 2건은 후보 아님) | 구현 | `attributeDefaultHighAloneIsNotHighSeverity` | — |
| 3 | `AC-VOC-29`~`31` 안전 표현과 심각도 | CRITICAL 사전 → 후보(단계 2 파생 + 단계 3 규칙) | 29 `dictionaryExpressionInNeutralObservationStillBecomesCritical_AC_VOC_29`, 30 `severityDerivationRegradeInteractionAndSafetyFlags`(놓친 사전 표현이 검토 목록에), 31 `nonDictionarySafetyIssueIsCandidateOnlyWhenAiSuggestsSeverity_AC_VOC_31` | 31의 `M-52` 미탐 집계는 평가 도구 `evaluate-world.py`(미구현) |
| 3 | 평소 대비 기준(D29) | 포아송 | `usualRateThresholdFollowsPoisson_D29`(설계 예 7건) | — |
| 4 | `AC-VOC-22` 재계산 동일·입력 변경 | 재계산 API | `recalculationIsIdenticalUntilLedgerChanges_AC_VOC_22` | — |
| 4 | `AC-VOC-15` 권리 판정 독립 | 패키지 분리 | `routingApprovalLegalAndConversationCodeDoNotDependOnValue_AC_VOC_15` | — |
| 4 | 가치 손계산 대조(취소·환불·회수 가정) | D35 | `observedValueFollowsD35_andSegmentsFollowD39` | — |
| 4 | RFM 동점, 세그먼트 경계 | D36·D39 | `rfmScoreUsesMinimumRankForTies_D36`, 세그먼트 3종, `atRiskStartsAfterSixtyDaysWhenTwiceMedianGapIsShorter_D39`, `highValueIncludesTiesAtTheTwentyPercentCut_D39` | — |
| 5a | `AC-VOC-09` 승인 없는 과제 0 | 승인 때만 과제 | `flowFromConfirmedIssueToApprovedActionAndDelivery_…`, `rejectedProposalCreatesNoActionAndCanBeSuperseded_U4` | — |
| 5a | `AC-VOC-13` 두 고객군·가설 표시 | 영향 분석 | 위 시험(가설·요소·고객 수) | — |
| 5a | `AC-VOC-27` AI 초안 인용 검사 | 인용 범위·인용 0건·코드·빈 글 검사, 실패는 초안 실행 기록 | `aiDraftIsCheckedBeforeSaving_AC_VOC_27` | — |
| 5a | `AC-VOC-11` 결과 필수값·분모 0 | 결과 기록·지표·성숙 지연, 완료 409 | `actionTransitionsAndCompletionNeedsOutcome_D44_AC_VOC_11`, `outcomeRecomputesBothPeriodsAndUnlocksCompletion_…`, `notMeasurableWhenDenominatorIsZero_D47` | — |
| 5a | `AC-VOC-10` 반영 대상 | 주·보조 대상 기록, 자동 변경 없음, 완료 뒤 표시(D48) | `productAndLogisticsActionChangesNothingInSupportPolicyOrAiEvaluation_AC_VOC_10`, 정책 검토 표시는 결과 기록 시험 | — |
| 5a | `AC-VOC-26` 계보 | 계보 API·화면 | `outcomeRecomputesBothPeriodsAndUnlocksCompletion_…_andLineage_AC_VOC_26`, 브라우저 `e2e-world-i1-ui.py` | — |
| 5a | `AC-VOC-32` 승인 뒤 전달 | 409·전달함 | 위 흐름 시험 | — |
| 5a | `AC-VOC-36` 뒷부분 검수 단계 | 기준값 비면 409 | `reviewStageIsFixedWhileThresholdsAreEmpty_AC_VOC_36` | 자동 되돌림은 미구현 |
| 5b | `AC-VOC-14` 외부 수치 비복사 | 주장 글만, 연결 열 없음 | `externalNumberStaysAsClaimOnly_AC_VOC_14` | — |
| 5b | `AC-VOC-25` 승인 전 평가셋 없음 | 승인 전 `NO_APPROVED_CANDIDATES`, 승인한 1건만 버전에 | `correctedSourceBecomesCandidateAndOnlyApprovedOnesEnterAVersion_AC_VOC_25_28` | — |
| 5b | `AC-VOC-28` 평가셋 내보내기 | 하네스 형식, id `label:candidateId`, 가린 원문 | 같은 시험 + Python `test_evaluation_set_export.py` | — |

### 단계 0~2 조건 대조표 (REQUIREMENTS 11절 5·8·9행, TEST-PLAN 4.5 단계 1·2)

"시험됨"은 자동 시험 이름 또는 E2E 항목. "보류"는 구현은 있으나 그 조건만 따로 보는 시험이 없거나 다른 단계 범위인 것.

| 단계 | 조건(출처) | 구현됨 | 시험됨 | 보류·이유 |
|---|---|---|---|---|
| 0 | 고객 화면과 콘솔은 다른 앱, 서버는 하나(11절 5행, ADR-055) | `apps/customer`(3001), `apps/web`(3000), Java 하나 | 세 스택 E2E `ADR-055`, 고객 화면 브라우저 E2E | — |
| 0 | 화면 신원 혼용 거절(ADR-055) | `SurfaceGuardFilter` 403 `SURFACE_MISMATCH` | `SurfaceGuardFilterTest` | — |
| 0 | 배포 이미지 4개 빌드 | `compose.prod.yaml`·Deploy 워크플로 | — | 미실행: 이 환경 Docker 빌드 프록시 인증서 문제, CI Deploy에서 확인 필요 |
| 1 | 합성 원천의 식별·충돌 검토·Customer 360 재현(11절 8행) | `world.py`·`npm run world:reset` | 생성기 결정론 3건(`test_world_generator.py`), `world:reset` 1회(시드 20261006: 수집 고객 레코드 893, 검토 묶음 43, 모호 식별자 11) | 정답(`answers/identity.json`) 대비 정확도(M-47)는 단계 6 `evaluate-world.py` |
| 1 | `AC-VOC-05`(수용 위험 예외 포함) | 검토 묶음·이메일 일치 전화 없음 자동 연결 | `CdpIntegrationTest` `sharedEmailWithDifferentPhonesGoesToReview_AC_VOC_05`, `emailMatchWithMissingPhoneLinksAutomaticallyAsAcceptedRisk` | — |
| 1 | `AC-VOC-20` | 같은 고객 결정은 별칭만 | `sameCustomerDecisionAddsAliasOnlyAndProfileShowsBoth_AC_VOC_20` | — |
| 1 | `AC-VOC-21`, 수집 멱등·순서 무관 | 같은 묶음 409, 순서 무관 처리 | `reingestingOrShufflingBatchCreatesNothingAndKeepsIdentity_AC_VOC_21` | — |
| 1 | 동시 수집(4.5) | 조직 단위 advisory 잠금(D8·D13) | `ReviewFixesIntegrationTest.concurrentIngestionOfSamePersonCreatesOneCustomer`(3라운드, 2026-10-14 추가) | — |
| 1 | `AC-VOC-33` 반품 도착일 거절 | 레코드별 `RETURN_RECEIVED_AT_REQUIRED` | `returnWithRefundButNoReceivedAtIsRejectedAlone_AC_VOC_33` | — |
| 1 | `AC-VOC-24` 권한 부분 | 기획자 상담·지표 403, 상담사에 가치 없음 | `plannerCannotReadCasesOrKpisButSeesMembers_AC_VOC_24`, AC-VOC-20 시험의 권한 확인 | — |
| 1 | 정규화 경계값 | `IdentityHasher` | `IdentityHasherTest` 4건 | — |
| 1 | 반대 근거 (a)~(d)(4.5) | (a)~(e) 모두 | (a)·(b) `emailAndPhonePointingToDifferentCustomersIsReasonB_thenSharedPhoneIsReasonA`, (c)·(e) `sameCrmMembersAreNotMerged_reasonC_and_phoneOnlyWithDifferentEmail_reasonE`, (d)·(e) 자리표시 제외 `placeholderValuesAreIgnoredOnBothSidesOfReasonsDAndE` | — |
| 1 | 검토 묶음·모호 식별자 | D9·D10 | AC-VOC-05 시험, `identifierSharedByTwoVerifiedIdsBecomesAmbiguous` | — |
| 1 | 별칭 재지정(4.5) | 임시 프로필을 가리키던 별칭도 새 기준 고객을 가리키게 행 추가(D11) | 별칭 1단계(AC-VOC-20)만 | **보류**: 공개 API로 임시 프로필을 가리키는 별칭을 만들 경로가 없음(같은 고객 후보는 검토 대기 연결을 빼고 찾음). 방어 코드라 시험은 DB 직접 삽입이 필요해 두지 않음 |
| 1 | 고유 키 연결 | RelayOps 키 검증 연결(D12), 대상 없음 거절 | `interactionRecordWithRelayOpsKeyLinksToExistingCustomer_D12`, `verifiedLinkTargetMissingIsRejected` | — |
| 1 | 원천 역순 수집의 결과 기록(4.5) | 순서 무관 처리 | AC-VOC-21 시험(뒤섞은 순서 같은 결과) | 정순·역순 M-47 비교 기록은 단계 6(4.6) |
| 1 | 연결 근거 표시 | Customer 360 `sourceRecords`·`linkRule` | `CdpIntegrationTest` 프로필 확인, `e2e-intel-ui.py` "원천 레코드와 연결 근거", 세 스택 `CDP-01` | — |
| 1 | MVP 1 회귀 전체(11절 8행) | — | Java 전체(`AC-LEGAL-01`~`24`의 `WithdrawalJudgeTest`·`CancellationLegalIntegrationTest` 포함), 세 스택 E2E `E2E-01`~`13`(`E2E-03·10` 한 항목, `E2E-07`·`08`은 AI 서버 바꿔 따로), 콘솔 역할 브라우저 E2E | — |
| 1 | Python 생성기 결정론, `VOC_AI_PROVIDER` 분리(4.5) | `world.py`, `build_voc_provider`·`build_summary_provider` | `test_world_generator.py` 3건, `test_summary_and_gold.py`(world-gold), `test_summary_gemini.py`(설정별 분석기) | — |
| 2 | 원천 4종 수집, `AC-VOC-03`(11절 9행) | 후기·취소 사유·반품 사유·외부 상담 기록 | `fourSourceTypesAreIngestedAndEventsOnlyAreContext_AC_VOC_03` | — |
| 2 | 후기 원천 `AC-VOC-01`·`02`·`04` | 원천당 1회, 분리·교정 | `reviewSourceIsCreatedOnce_AC_VOC_01_andSplitAndCorrected_AC_VOC_02_04` | — |
| 2 | 파생 축·사전 제외 규칙 | `VocAxes`, `voc_observation_axes` | `VocAxesTest` 3건, `severityDerivationRegradeInteractionAndSafetyFlags` | — |
| 2 | `REGRADE`와 의견 아님 상호작용 | 409 `REGRADE_NOT_ALLOWED` | `severityDerivationRegradeInteractionAndSafetyFlags` | — |
| 2 | 안전 표현 검토 | 수집 때 기록, 목록 읽기 전용, 결정 | 위 시험, `safetyFlagsAreRecordedAtIngestionAndListIsReadOnly` | — |
| 2 | 고객 누적 요약 입력 상한(Case 20·조각 60) | `MAX_CASES`·`MAX_OBSERVATIONS` | `summaryInputIsCappedAtTwentyCasesAndSixtyObservationsNewestFirst` | — |
| 2 | 인용 범위 검사, `AC-VOC-34`·`35`·`36` 앞부분(`inputChanged`) | 입력 밖·빈 인용 저장 거부 | `customerSummaryOnlyStoresCitationsInsideInput_AC_VOC_34_35_36`, `CustomerSummaryValidateTest` 4건 | — |
| 2 | 요약 권한·패키지 의존 | 기획자 403, 경로·승인·법정·대화 패키지 비의존 | 위 시험(기획자 403), `routingApprovalLegalAndConversationCodeDoNotDependOnSummary_AC_VOC_35` | — |
| 2 | 요약 입력의 cutoff·asOf(검토 반영) | `currentValuesAt(cutoff)`, Case 요약 시각 제한 | `currentValuesAtIgnoresCorrectionsAfterCutoff`, `caseSummaryAfterAsOfIsNotUsed` | — |
| 2 | Python 맥락·`severity` | 요청 선택 맥락, 응답 `severity` | Java가 보내는 맥락(`productName`·`rating`)은 Stage2 시험, Python 응답 `severity`는 `test_voc.py` | — |
| 2 | Python 요약 계약·Local Baseline | `summary-rules-v1`, Gemini `customer-summary-v1` | `test_summary_and_gold.py`, `test_summary_gemini.py` 9건(가짜 모델) | 실제 Gemini 미호출(지시) |

### 2026-10-15 PC 시연 모드 외부 점검 (main, 커밋 `d9635de`·`ff593e4` 뒤)

**시연 영상·데이터 마무리(2026-10-15 오후):** 세계 v1의 I1·I2 후기를 같은 뜻 다른 표현 6개로 바꿨고(manifest 갱신, PC는 `data/world/20261006` 삭제 뒤 reset 필요), 개정판 저장 뒤 제안 상세가 사라지던 화면 문제를 고쳤다. 시연 영상은 5편을 제목 장면과 함께 한 편(약 2분 52초)으로 합쳤고, 저장소에는 넣지 않았다(PC `Claude outputs\시연영상`). 영어 분류 코드가 보이던 반복 문제 제목·누적 요약·초안·심각도 표시를 한글 이름으로 바꿨다. 클라우드 Linux(Docker PostgreSQL 17)에서 Java 208건 통과·실패 0, Python 91건 통과(이름 대조 시험 2건 포함), 콘솔 타입 검사·빌드 통과, 5편 녹화가 전체 흐름 시험을 겸했다.

PC에서 `demo:up`으로 띄운 콘솔·고객 화면을 Cloudflare 빠른 터널 주소로 열어 DEPLOYMENT 11절 1~12번을 화면에서 따라갔다(Local Baseline·world-gold, 실제 Gemini 미호출). 모두 동작했고, 화면 문제만 고쳤다: 글자 규격·단추·여백, 작업자 이름 중복, `NaN%`, 메뉴를 옮기면 작업자가 팀장으로 되돌아가던 문제, 원천 유형·분류·근거 유형 코드가 영어로 보이던 곳, 보고서 7칸의 외부 근거 네 칸·"미확인", 상담사에게 영향 분석·계보가 "없음"처럼 보이던 것, 근거 자료 폼 배치, 승인 전 근거 인용과 평가 후보 조건 안내, 보고서 7칸의 근거 응답 모양(내부 근거 지표가 "undefined"로 보이던 것, 서버 수정). 시연 영상 5편은 PR #4(`docs/demo/`). 실행한 검사: web 타입 검사(`npm run lint`), `docs:all`. 미실행: Java·Python·E2E 시험(이번 변경은 web 화면과 문서뿐), 수정분 이미지 빌드는 `demo:down -- --reset` 뒤 `demo:up`에서 확인 예정.

## 0. 현재 상태

설계 확정·구현·테스트 통과·실측을 나눠 적는다. 테스트 수는 아래 날짜에 기록된 실행 결과이며 이 문서를 고칠 때 다시 실행한 값이 아니다. 구현 지원 현황의 원본은 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md), 측정 결과의 원본은 [METRICS](METRICS.md)와 각 평가 문서다.

| 구분 | 설계 | 구현 | 테스트 통과 기록 | 실측 |
|---|---|---|---|---|
| MVP 1 | 확정. 상담 분석 평가 기준 ADR-052 채택(2026-10-12) | 대부분 구현. 답변 내용 검사(FR-106) 부분 구현. 법정 기한은 판정 엔진과 취소 흐름의 거절 사유·환급 기한(ADR-049)까지이며 반품·청약철회 판정의 Case 연결은 미구현 | 2026-09-29 로컬 Docker PostgreSQL·Local Baseline: Java 120건, Python 21건, 세 스택 E2E 13개, 고객 화면·콘솔 역할별 UI E2E (CHANGELOG "법정 기한을 기존 취소 흐름에 적용") | 실제 Gemini 상담 분석 24건 1회, 프롬프트 v3 ([SUPPORT_ANALYSIS_EVALUATION](SUPPORT_ANALYSIS_EVALUATION.md) 6절). ADR-052 기준 재평가는 아직 |
| MVP 2-1 | 확정(ADR-051) | 구현(V14, Java `voc`, Python `app/voc`, 콘솔 "고객 의견") | 2026-10-06 새로 받은 저장소: Java 136건(VOC 16건 포함, PostgreSQL 17 컨테이너), Python 34건, Node 참조 41건, web 타입 검사·빌드, 고객 의견 화면 E2E (CHANGELOG "MVP 2 첫 조각 구현"). 같은 날 세 스택 E2E 스크립트는 미실행 | Local Baseline만(METRICS 3-5). Gemini 측정 미실행 |
| 화면 분리(ADR-055) | 확정(2026-10-14) | 구현(작업 브랜치): 고객 화면 앱 `apps/customer`, Java `SurfaceGuardFilter` | 위 구현 진행 기록 단계 0 | — |
| MVP 2~3 단계 1·2 (2-3·2-4 일부, FR-201·204·205·213~215·220) | 확정(ADR-053·054) | 구현(작업 브랜치): V15·V16, `cdp`·`summary` 패키지, 콘솔 "고객 확인" 화면, 2026-10-14 검토 반영 5건과 A~F 보완(합성 세계 생성기·`world:reset`, Gemini 요약 분석기, VIP 기준 D40) | 위 구현 진행 기록의 "A~F 뒤 재실행"(대상 커밋·명령·건수) | Local Baseline만. Gemini 측정 미실행 |
| MVP 2~3 단계 3~6, MVP 3 | 확정(ADR-053, 2026-10-12) | 없음. FR-217 예측 CLV는 보류 | — | — |
| CI/CD | ADR-050 | CI·Deploy 워크플로 | 2026-10-06 CI #4 네 작업 통과, Deploy #4 이미지 업로드까지 성공 | EC2 실배포는 사용자 결정으로 보류 |

## 1. 남은 작업

> **옛 전제 · 대체 예정 (2026-10-22)** — 아래 구현 항목은 설계 단계 동안 보류. '남은 설계 결정 없음'은 MVP 재정의(D12)로 대체됨.

- **MVP 1 상담 분석:** ADR-052 구현은 2026-10-14 작업 브랜치 `claude/zen-ptolemy-fiikqe`(PR #3, main 미반영)에 했다: 프롬프트 v4(운영 기본값 v3), `sentimentSignals` 허용값 강제, 평가셋 v2, 확인용 새 사례 12건 초안(사람 검토 전 보고용 아님), `content-check-v3`(ISO 날짜 오탐), 평가 도구 보완(멈춘 시도 기록·승인 누락 집계·`--ids`·재채점·비교). 다음 한 단계는 사용자 승인 뒤 Gemini v4 재측정(SUPPORT_ANALYSIS_EVALUATION 6.8.1 묶음 1부터). 결정 필요 5건은 6.8.2. 운영 모델·시간 제한은 아직 결정하지 않았다
- **MVP 1 법정 기한:** 판정 엔진의 Case·분석 흐름 연결, 반품·청약철회 판정의 Case 연결과 보류 4건, LEGAL-DEADLINES 12절 미결 항목
- **MVP 2 측정:** 고객 의견 분석 Gemini 정답셋 측정. 반복 문제(단계 3) 구현 전까지 끝낸다. **측정 없이 반복 문제 구현을 시작하지 않는다**
- **MVP 2~3 구현:** 단계 0~2는 작업 브랜치에서 완료(검토 반영 포함, main 미반영). 남은 것은 단계 3~6(ADR-053, 구현 격차 2-4·2-5절)과 단계 1·2의 작은 일(분류 요청 버전 v2 전환, 대조표의 세부 시험 보류 3건, 합성 세계 생성기의 고위험 문장을 사전을 모르는 별도 작성자 문장으로 교체(D6)). 전체 설계와 결정 D1~D59 근거는 `docs/design/RelayOps_MVP1-3_통합설계_v6.md`(동결 기록, 기준은 원본 문서)
- **MVP 2~3 설계 마무리(2026-10-14):** 출력물 설계(`docs/design/RelayOps_MVP2-3_출력물설계.md`)·응답 공통 규칙(ADR-054, `CONTRACTS.md` 10.8)까지 확정해 남은 설계 결정은 없다. 남은 문서 작업은 번호에 짧은 이름을 붙이는 정리(검토용 목록 확인과 설계 v6 결정 표에 두 칸 추가 승인 대기)
- **운영:** EC2 생성과 저장소 비밀값 3개(`EC2_HOST`·`EC2_SSH_KEY`·`DEMO_PASSWORD`, DEPLOYMENT 2~4절)

## 2. 다음 한 단계

> **옛 전제 · 대체 예정 (2026-10-22)** — 지금 다음 한 단계는 맨 위 '설계 재정비' 줄. 아래 문단은 그 전 기록.

**고정 정의(ADR-058).** RelayOps는 이커머스 팀이 고객과의 관계를 고객 단위로 관리하게 하는 B2B SaaS CRM이다. 고객 서비스는 그 첫 접점이다. 모든 판단은 이 정의를 기준으로 하며 정의는 `docs:check`가 잠근다.

**2026-10-16 추가(ADR-057).** 외부 검토에서 "챗봇 중심, UX 부족, CRM 분석 필요" 피드백을 받았다. 분석 CRM에 고객 단위 분석(고객 타임라인, 고객군별 상담 경험, 상담 경험 뒤 재구매, 관계 위험 고객)을 넣기로 하고 DOMAIN·용어 사전·METRICS 2-11·REQUIREMENTS `FR-221`~`FR-224`까지 설계 문서만 고쳤다. 다음은 검토자 회신을 확인한 뒤 합성 세계에 관계 효과를 주입하고 정답 파일을 만드는 것(ADR-057 결정 6·7)이다. 미정 3건은 ADR-057 미정 절에 있다. <!-- lint-ok: 외부 검토자 피드백 원문 인용 -->

PR #1·#3·#2는 main에 합쳐졌다. 지금은 PC 시연 모드로 외부 검토를 받는 중이다: `demo:down -- --reset` → `demo:up`으로 처음 상태를 만들고 DEPLOYMENT 11절 순서로 보여 준다. 시연 뒤 순서는 Gemini 측정 1차(SHIP-03·SHIP-05·POL-04·OTHER-03·BLOCK-01·BLOCK-04, 사용자 "Gemini 측정 승인" 뒤) → CONTRACTS 10.8.11~10.8.13 사용자 승인 → 번호 짧은 이름 목록 승인 → 남은 구현(evaluate-world.py, 결과 보고 전달, 분류 요청 v2, M-59 되돌림). 아래 1절의 "main 미반영" 표기는 합치기 전 기록이다.

## 3. 읽는 순서와 실행 환경

루트 `AGENTS.md` → 이 문서 → [문서 지도](README.md)의 해당 주제 원본과 관련 절만 읽는다. 문제 정의는 `PRODUCT_PLAN.md` 1절로 고정이다. 고치거나 새 문제 문장을 더하지 않고, 필요하면 결정 기록 형식으로 사용자에게 제안한다(`AGENTS.md` 한 줄 정의 절). 전체 문서·과거 조사·코드를 매번 기본 입력으로 넣지 않는다.

Claude Code 진입 규칙은 루트 `CLAUDE.md`에 있다. 실행 환경은 세션마다 명령으로 직접 확인하고, 과거 세션의 셸·Docker 장애를 현재 제약으로 재사용하지 않는다. 이 프로젝트 폴더는 Git 저장소다(원격 `github.com/seung007/relayops`, 비공개). 명령이 실패하면 실패한 명령과 오류를 근거로 적는다.

검증 순서는 TEST-PLAN 4.2, 고객 역할 과업은 FORMATIVE_USABILITY_TEST 과업 7, 결과 해석은 METRICS 2-6을 따른다. 고객 미해결·무응답·AI 단독 처리 후 확인·사람 처리 후 해결·만족도를 구분하며 새 설문 UI를 추가하지 않는다.

## 4. 확정한 구현 기준

- 조직 역할은 고객·상담사·팀장·대표·AI로 설명하고, 운영 관리자 권한은 팀장이 사용하는 시스템 권한으로 구분한다.
- 미배정은 팀장, 배정 후에는 상담사가 고객 응답과 Case 진행을 책임진다. 표준 전체 취소는 담당 상담사가 실행 확인하고, 정책이 허용한 예외·권한 초과만 팀장이 승인한다. 결정 대기 중에도 담당 상담사가 고객 안내를 책임진다.
- 운영시간·응답 목표·고객 정보 대기·실패 종결·선택적 만족도는 `REQUIREMENTS.md` 3.6과 `DOMAIN.md` 10-2에 고정했다.
- MVP 2·3의 Service CDP·VOC·고객 가치는 보존하지만 MVP 1 구현 완료를 대신하지 않는다.

상세 변경·검증 기록은 [CHANGELOG](CHANGELOG.md), 실제 구현 지원 여부는 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md)를 따른다. 기록을 구현 지시로 해석하지 않는다.

## 5. 승인 경계

ADR-036에서 검토 대기로 남겼던 API 필수 필드·근거 참조·종료값 호환성 제안 3건과 CONTRACTS 4.2.1·4.2.2(내용 오류 전달·발송 직전 맥락 확인)는 2026-09-23 ADR-044로 확정·반영됐다. 역할별 거래 결정은 `requiredAuthority = AGENT | MANAGER` 목표 계약과 ADR-038을 따른다. 고객 도움 평가와 기존 KPI 해석 정정은 ADR-041을 따른다. 문서 승인은 제품 코드 변경 승인이 아니다.

수집 원문·과거 기록을 검사 통과를 위해 고치지 않는다. 구현할 때는 관련 테스트와 구현 격차를 같은 작업에서 갱신한다.

## 6. 기억할 결정 (상세는 DECISIONS)

- ADR-039: AI 검사·LangGraph 설명 통일. 근거 검사와 실제 Gemini 품질 검증을 완료로 취급하지 않는다
- ADR-040·DOMAIN 10-1: VIP는 사람 상담의 다음 배정에만 우선 고려하며 긴급·응답 기한·진행 중 상담·거래 결정 순서를 보호한다
- ADR-042: 위험도 제안·Java 판정, 요약 용도, RAG 검색 실패의 한계와 단계별 AI 역할. 단순 배송 고정 문안 비교는 평가 계획이며 새 제품 경로가 아니다
- 전달용 DESIGN_REPORT와 PDF는 MVP 1만 설명한다. 후속 확장을 전달 문서에서 뺀 것이며 DOMAIN·REQUIREMENTS의 장기 범위를 줄인 것이 아니다

## 7. 현재 코드 구성

현재 코드에는 다음이 들어 있다.

- Java: 상담 목록·사용자별 읽음·담당 배정·Queue·메시지 수정/소프트 삭제·만족도·운영시간 응답 목표. 취소 결정은 상담사 실행 확인·팀장 예외 승인으로 분리(ADR-038). 콘솔 상세의 상담 보조(`agentAssist`)와 공개 필드 전용 고객 응답(ADR-048)
- CS 유형 경로 표: Python `csType` 제안 → Java `config/cs-route-map.yaml` 판정(R4 → R3 → 표 → R1), `HUMAN_JUDGMENT_REQUIRED`, URGENT 우선순위. Java 경로 시험 통과
- Python: FastAPI, SQLite FTS 기반 RAG, Local Baseline·Gemini Provider, LangGraph 최대 1회 재검색. 근거 노드는 결과 존재 여부만 분기하며 질문 관련성·답변 내용 검사는 남음
- 통합: Java가 승인·시행 중 정책과 상담·주문 맥락을 Python에 전달하고 결과를 AX 게이트로 판정
- Next.js: 상담 목록·대화·업무 3분할 콘솔(업무 패널에 AI 상담 보조 영역·초안 넣기), 문의 접수·추가 회신·해결 확인·만족도 고객 화면, 모바일 작업 탭
- MVP 2-1 고객 의견: Java `voc`(수집·분석·원문 구간 판정·교정·사람 추가, V14 Trigger로 원문·기록 보호), Python `app/voc`(Local Baseline·Gemini, quote → 구간 계산), 콘솔 "고객 의견" 화면(원문 강조·교정·드래그 추가)

상세 변경·검증 연혁은 [CHANGELOG](CHANGELOG.md), 실제 구현 지원 여부는 [구현 격차](IMPLEMENTATION_GAP_AUDIT.md)를 따른다. 기록을 구현 지시로 해석하지 않는다.

## 8. 작업 종료 체크리스트

- 변경한 기능에 단위·통합 테스트가 있는가?
- 역할·책임·상태·Queue가 요구사항과 같은 의미인가?
- `npm run docs:all`과 해당 스택 테스트의 실제 결과를 CHANGELOG에 기록했는가?
- `IMPLEMENTATION_GAP_AUDIT.md`가 실제 지원 상태와 일치하는가?
