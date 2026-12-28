# RelayOps 데모 서버 배포 운영 문서

비공개 데모 서버를 준비·배포·되돌리는 절차다. 왜 이 구성을 골랐는지와 측정 결과는 [DECISIONS](DECISIONS.md) ADR-050을 따른다. 이 서버는 기본 인증 뒤의 검토자용이며 공개 배포 Gate(REQUIREMENTS NFR-005) 통과가 아니다.

## 1. 구성

```text
PR·push
  └─ CI (.github/workflows/ci.yml): Java 테스트·jar │ Python 테스트 │ web·customer 타입 검사·빌드 │ Node 참조 회귀·docs:check │ 배포 구성 검사
     (CI는 배포하지 않는다. main에 들어가도 서버는 바뀌지 않는다)

사람이 Actions → Release → Run workflow (커밋 SHA 40자리, deploy 여부)
  ├─ 그 커밋의 CI 결과가 모두 성공인지 확인
  ├─ 이미지 4개(ai·backend·web·customer) → GHCR (태그: 커밋 SHA 40자리만, latest 없음) → 실제 digest
  ├─ release.json: 코드 SHA·이미지 digest·모델 판·해시·DB 스키마 판 (작업 산출물 release-<SHA>)
  └─ deploy=true일 때만: production 환경 승인 → SSH → 서버 ~/relayops/deploy.sh releases/<SHA>.json
       → digest로 받기 → (스키마가 오르면) 직전 백업·읽어 보기 → 교체 → 상태 확인
       → 실패: 스키마 그대로 + 이전 성공 기록 있음이면 되돌림, 아니면 Java를 멈추고 복구 절차

서버 1대 (Docker Compose, deploy/compose.prod.yaml. x86·ARM 모두, 무료 안은 13장)
  인터넷 → Caddy :443 (자동 HTTPS·기본 인증) → web:3000 → backend:8080 → postgres:5432
  인터넷 → Caddy :443 customer.<이름> (자동 HTTPS·기본 인증) → customer:3001 (고객 화면 앱, ADR-055) → backend:8080
                                                          └→ ai:8000 (Local Baseline)
  관측 묶음(따로 올림, 14장): Prometheus가 backend:9464·ai:9465(관리 포트)를 긁고, Alloy가 Docker 로그를 Loki로,
  Java·Python이 span을 Zipkin으로 보냄. Grafana는 서버 안 127.0.0.1:3300만(SSH 터널). 바깥 포트 없음
```

외부에 열리는 포트는 Caddy의 80·443뿐이다. 고객 화면 앱은 `CUSTOMER_SITE_ADDRESS`(예 `customer.<IP>.sslip.io`)로 443에서 받고, 이름이 없을 때의 예전 입구 8081은 기본이 서버 안(127.0.0.1)만이다(`CUSTOMER_PORT_PUBLISH=8081`로 예전처럼 열 수 있음). 네트워크는 셋으로 나눈다: edge(Caddy·두 화면), app(두 화면·Java·Python, 바깥 연결 없음, 172.30.0.0/16), data(Java·PostgreSQL, 바깥 연결 없음). Python은 data 네트워크에 없고 DB 자격증명도 없다. Caddy(edge 172.31.0.10, app 172.30.0.10)와 두 화면 서버(app 172.30.0.20·.21)는 고정 주소이고, Java는 이 주소들에서 온 X-Forwarded-For만 믿어 로그인 실패 제한을 실제 접속자별로 센다. Caddy의 app 주소는 화면을 Vercel에 둘 때의 Java API 입구(16장)가 Java에 닿는 길이다. 한 장 구조와 선택 필요 항목은 설계서 6부 3장.

## 2. 서버 만들기 (AWS 콘솔, 한 번)

| 항목 | 값 |
|---|---|
| OS | Ubuntu 24.04 LTS |
| 메모리 | 2GB 이상. 대기 메모리 합계 약 434MiB(ADR-050 측정)에 Java 힙 증가·OS 여유를 더한 값. 준비 스크립트가 2GB 스왑을 추가한다 |
| 디스크 | 20GB 이상. 서버 이미지 6개(빌드 4개 + postgres·caddy)와 이전 버전 보관분. 약 2.3GB는 고객 화면 앱(ADR-055) 추가 전 5개 기준 측정값이며 6개 크기는 아직 재지 않았다 |
| 보안 그룹 | 22(SSH), 80, 443, 8081(고객 화면 앱) |
| 키 | 새 키 페어(.pem). 채팅·저장소에 붙여 넣지 않는다 |

요금·무료 사용 조건은 계정과 시점에 따라 다르므로 AWS 콘솔에서 확인한다. SSH 22번을 "내 IP"로만 열면 GitHub Actions가 접속하지 못한다. 키 인증만 허용되는 기본 설정을 유지하고 22번은 전체에 연다.

처음 한 번 서버에서 `deploy/server-setup.sh`(Docker·Compose 설치, 스왑, 배포 폴더)와 `deploy/bootstrap-env.sh`(`.env` 생성)를 직접 실행한다. 릴리스 작업은 서버를 준비하지 않는다(배포 대상이 정해지지 않은 상태에서 자동으로 서버를 바꾸지 않음).

## 3. 서버 비밀값 (`~/relayops/.env`)

`deploy/bootstrap-env.sh`가 처음 만들고, 이미 있으면 빠진 비밀값만 더한다. 저장소에는 `deploy/.env.example`만 있다. 실행 설정 `RELAYOPS_PROFILES`는 일부러 만들지 않는다(운영자가 정해 적기 전에는 compose가 시작하지 않음).

| 값 | 만드는 방법 |
|---|---|
| `RELAYOPS_DB_PASSWORD` | 서버에서 임의 생성(48자리 16진수). 밖으로 나가지 않는다 |
| `BASIC_AUTH_HASH` | 저장소 비밀값 `DEMO_PASSWORD`를 SSH 표준 입력으로 받아 Caddy가 해시. 원문은 서버에 저장하지 않는다 |
| `SITE_ADDRESS` | `EC2_HOST`가 IP면 `3-35-1-2.sslip.io` 형식, 도메인이면 그대로 |
| `RELAYOPS_AI_SERVICE_TOKEN`·`RELAYOPS_AUTH_KEY_HASH_SECRET`·`RELAYOPS_VISITOR_CODE_SECRET` | 서버에서 임의 생성. Java↔Python 토큰, 로그인 실패 키 해시, 비회원 확인 코드 HMAC |
| `RELAYOPS_PROFILES` | 운영자가 직접 적음(예: `f0,crm`). f0은 합성 시드 직원을 만든다 |
| `*_IMAGE` | `deploy.sh`가 릴리스 기록의 digest로 채움 |
| 파일 권한 | 600 |

비밀값은 `.env`나 DB 볼륨을 지우지 않고 `rotate-secret.sh`로 하나씩 바꾼다(데이터 보존). 바꾸기 전 `.env`를 `.env.bak-<UTC 시각>`(600)으로 남기고 그 줄만 바꾼다.

| 바꿀 것 | 서버에서 | 다시 뜨는 것 |
|---|---|---|
| 검토자 기본 인증 | `printf '%s' "$새비밀번호" \| bash rotate-secret.sh demo-password` (저장소 비밀값 `DEMO_PASSWORD`도 같은 값으로 고침) | caddy |
| 앱 DB 계정 | `bash rotate-secret.sh db-password`: DB에서 `ALTER ROLE`(값은 표준 입력) → `.env` → backend 순서 | backend |
| 합성 시험 직원 7명 | `bash rotate-secret.sh staff-password`: 새 값과 `RELAYOPS_F0_SEED_PASSWORD_SYNC=true`를 적음. backend가 시작할 때 시드 계정만 새 값으로 맞추고 그 계정의 기존 세션을 끊음 | backend |

DB 계정을 바꾸다 실패하면(ALTER 실패) `.env`는 그대로다. `.env`를 고친 뒤 backend가 뜨지 않으면 보관본으로 되돌리고 backend만 다시 띄운다.

직접 만들 때는 `.env.example`을 복사하고 `docker run --rm caddy:2-alpine caddy hash-password --plaintext '비밀번호'` 결과를 작은따옴표로 감싸 넣는다.

### 전체 서비스 복원 순서(2026-10-28 합성 재현에서 확인)

1. 원본 DB를 `pg_dump -Fc`로 받는다. 2. 새 환경에 같은 이미지(릴리스 digest)와 같은 `.env`(비밀값 재주입)를 두고 DB만 먼저 띄워 `pg_restore --no-owner`. 3. Python·Java를 띄운다(모델 묶음은 이미지에 함께 들어가므로 해시 검사로 확인). 4. **정책 색인은 Python 쪽 파일이라 복원되지 않는다.** 운영 관리자가 설정 화면에서 "지금 판 다시 만들기"(또는 `POST /api/console/crm/policy-index/rebuild`)로 새 판을 만들고 "색인 최신"을 확인한다. 5. 대표 업무(로그인·이동표·정책 검색·상담 목록·지난 실행 기록)를 확인한다. 실제 서버 밖 저장소에서 꺼내 복원한 적은 없다(로컬 모사까지만).

## 4. GitHub 설정

저장소 → Settings → Secrets and variables → Actions → New repository secret.

| 이름 | 값 |
|---|---|
| `SERVER_HOST` | 공인 IP (예전 이름 `EC2_HOST`도 받음) |
| `SERVER_SSH_KEY` | 개인 키 파일 전체 내용(메모장으로 열어 복사). 예전 이름 `EC2_SSH_KEY`도 받음 |
| `DEMO_PASSWORD` | 검토자에게 줄 비밀번호 |
| `SERVER_USER` | 선택. 생략하면 `ubuntu` (예전 이름 `EC2_USER`) |

Settings → Environments에 `production` 환경을 만들고 필요하면 승인자를 둔다(배포 작업이 이 환경을 거침). 변수 `VISITOR_ORGANIZATION_ID`(Variables)는 고객 화면 방문자 문의가 쓸 회사 번호이며 비우면 방문자 화면은 보내지 않고 안내만 한다.

이미지는 GHCR 비공개 패키지로 올라간다. 서버는 배포 작업마다 그 작업의 임시 토큰으로 로그인해 이미지를 받고 바로 로그아웃하므로 서버에 GitHub 토큰을 저장하지 않는다. deploy=true인데 `SERVER_HOST`·`SERVER_SSH_KEY`(또는 예전 이름)가 없으면 배포 작업은 실패로 끝난다(이미지·release.json은 만들어짐).

## 5. 배포

| 방법 | 절차 |
|---|---|
| 릴리스(Actions) | Actions → Release → Run workflow → 커밋 SHA 40자리, deploy 체크 여부. 자동 배포는 없다 |
| 수동(서버) | 릴리스 산출물 `release.json`을 `~/relayops/releases/<SHA>.json`에 두고 `./deploy.sh releases/<SHA>.json`. 먼저 `read:packages` 권한 토큰으로 `docker login ghcr.io`, 끝나면 `docker logout ghcr.io` |
| 릴리스 문턱 | 지정 SHA에서 실제로 돈 CI 워크플로(`ci.yml`) 실행 중 가장 최근 것(id가 가장 큰 것, 끝났는지와 상관없이)의 마지막 시도만 본다. 그 실행이 대기·진행 중(재실행 포함)이거나 실패·취소로 끝났으면 거절하고, 예전에 성공한 실행이 있어도 통과시키지 않는다. 끝남·성공이면 그 시도에서 필수 작업 7개(이름은 `ci.yml` 작업 이름과 같아야 함)가 각각 하나씩 끝남·성공이어야 한다. 건너뜀은 성공이 아니고, 릴리스 워크플로 자신의 검사나 다른 SHA의 실행은 근거로 쓰지 않는다(`deploy/release-ci-gate.sh`, 시험 `deploy/tests/release-ci-gate-test.sh`는 CI 배포 구성 검사에서 돈다) |

`deploy.sh` 순서(시험: `deploy/tests/deploy-scenarios.sh`, 격리된 로컬 Docker):

1. 이미지 받기. 실패하면 아무것도 바꾸지 않는다.
2. DB만 띄우고 상태를 판정한다: 기존 판(`EXISTING n`) / 표가 하나도 없는 새 DB(`EMPTY`, 최초 설치) / 불명(조회 실패, 실패한 마이그레이션 기록, 기록 없이 다른 표가 있음). 불명이면 바꾸지 않는다. 릴리스 판이 DB 판보다 낮으면 바꾸지 않는다(호환을 사람이 확인했을 때만 `ALLOW_OLDER_SCHEMA=<DB 판>`).
3. 판이 오르고 그 사이에 쓰기 중지 판(V44·V45·V46)이 있으면: Java를 멈추고 컨테이너 정지·DB 앱 연결 0을 확인 → 백업과 `pg_restore --list` → **마이그레이션 전용 실행**(`RELAYOPS_MIGRATE_ONLY=true`로 새 backend 이미지를 한 번 실행. Spring 앱·합성 시드·보정·작업자를 시작하지 않고 같은 이미지의 같은 마이그레이션 파일과 같은 DB 설정으로 Flyway만 적용) → 실제 판 확인 → 대사(아래 V44·V45·V46 대조 쿼리) → 맞을 때만 재기동. 대사가 틀리면 Java를 멈춘 채 끝난다.
4. 그 밖의 판 상승은 백업과 읽어 보기 뒤 앱 기동이 적용한다(V47~V50은 추가형이라 쓰기를 멈추지 않음).
5. 네 앱이 healthy이고 실제 스키마 판이 기록의 판과 같으면 성공. `releases/CURRENT`를 적고, 이 릴리스의 구성(비밀값 제외: compose·Caddyfile·deploy.sh·이미지 주소·스키마 판과 그 해시)을 `releases/<SHA>.config/`에 보관한다.
6. 실패하면 자동 되돌리기는 아래가 모두 맞을 때만 한다: 이번 배포에서 스키마가 바뀌지 않음, 이전 성공 기록과 그 구성 보관본이 있음, 보관본 해시 일치, 보관본 이미지 = 이전 기록 이미지, 이전 기록 스키마 판 = 지금 DB 판. 되돌릴 때는 보관본의 compose·Caddyfile로 띄우고, 상태 확인·실행 이미지 digest·스키마 판을 다시 확인한다. 하나라도 아니면 되돌리지 않고 Java를 멈춘 뒤 실제 정지를 확인해 "멈춤 확인" 또는 "멈춤 불명"을 남긴다.

이력은 서버의 `~/relayops/deploy-history.log`에 남는다.

정상 배포에도 약 13초 동안 502가 난다(ADR-050 측정). 시연 직전에는 배포하지 않는다.

### 기존 DB에 V44·V45를 처음 적용할 때 (원천 사건·사건 번호 경계)

V44는 지금 있는 주문·품목·결제·반품·상품 주기·흐름 설정을 회사마다 기준선 사건으로 한 번 적은 뒤 쓰기 트리거를 설치한다. 그 사이에 다른 쓰기가 들어오면 기준선에도 트리거에도 잡히지 않는 행이 생길 수 있으므로, 기존 DB에는 아래 순서로만 적용한다. 새 합성 DB 초기화 성공을 기존 DB 무중단 전환의 증거로 쓰지 않는다.

1. 쓰기 경로를 모두 멈춘다: backend(가져오기·취소 작업자·하루 실행·합성 예약 포함), 직접 SQL 작업.
2. 새 backend를 한 번 띄워 Flyway가 V44·V45를 적용하게 한 뒤 바로 멈추거나, 마이그레이션만 따로 실행한다.
3. 대조: `SELECT count(*) FROM orders o WHERE NOT EXISTS (SELECT 1 FROM crm_source_events e WHERE e.source_type='ORDER' AND e.order_id=o.id)`가 0, 품목·결제·반품도 같은 방식으로 0, `crm_tenant_cursors.committed_input_seq`가 회사별 사건·상품 주기·흐름 설정 번호 수와 같음.
4. 대조가 맞으면 쓰기 경로를 다시 켠다. 틀리면 쓰기를 켜지 않고 원인을 찾는다.

이미 적용된 V44·V45는 고치지 않는다. 바꿀 것이 생기면 새 마이그레이션을 쓴다.

### V46 (직원 확인 위험 근거·회복 근거 판·회차별 확인 토큰·대조군 공통 판정)

V46은 열 추가, 근거 판 이력 표 생성과 기존 진입의 판 1 행 채우기, 확인 토큰 유일 제약 교체(진입당 1개 → 진입·판당 1개)만 한다. 기존 토큰·확인 사건·진입 값은 바꾸지 않는다. 다만 판 이력을 채우는 동안 진입이 새로 생기면 그 진입의 판 1 행이 빠질 수 있으므로 V44·V45와 같은 순서(쓰기 중지 → 적용 → 대조 → 재기동)로 한다. 대조: `SELECT count(*) FROM crm_recovery_entries e WHERE NOT EXISTS (SELECT 1 FROM crm_recovery_basis_revisions r WHERE r.entry_id = e.id AND r.revision = e.basis_revision)`가 0. V46을 적용한 DB에서 V45 시점 앱을 다시 띄우면 토큰 발급의 `ON CONFLICT (organization_id, entry_id)`가 제약과 맞지 않아 실패하므로, V46 뒤 되돌리기는 앱만 되돌리지 않고 DB 복구 지점과 함께 판단한다.

### V47 (문구 A/B 실험·변형·판정, 흐름 기본 문구 판)

V47은 새 표 4개(`ab_experiments`·`ab_variants`·`ab_decisions`·`crm_flow_message_versions`)와 흐름 진입의 빈 칸 5개(문구·문구 판·실험·변형·표본 여부)만 더한다. 기존 행은 바꾸지 않으며, 문구 칸이 빈 기존 진입은 처음 문구로 보낸다. 쓰기를 멈추지 않고 적용해도 된다. V47 뒤 V46 시점 앱으로 되돌려도 새 칸은 비어 있거나 기본값이라 진입·발송이 실패하지 않는다(다만 진행 중 실험의 변형 문구는 처음 문구로 나감). 대조: `SELECT count(*) FROM crm_flow_enrollments WHERE ab_sample AND experiment_group <> 'TREATMENT'`가 0.

### V48 (상품 주기 조정 제안)

V48은 새 표 `crm_product_cycle_proposals` 하나만 더한다. 기존 표는 바꾸지 않으므로 쓰기를 멈추지 않고 적용해도 되고, V47 시점 앱으로 되돌려도 제안 표를 읽지 않을 뿐 실패하지 않는다. 대조: `SELECT count(*) FROM crm_product_cycle_proposals WHERE status = 'APPROVED' AND approved_version IS NULL`이 0.

### V49 (흐름 결과 판정 판)

V49는 새 표 `crm_enrollment_outcome_revisions` 하나만 더한다(추가만 되는 트리거). 첫 하루 흐름 실행이 닫힌 진입의 1판을 한꺼번에 만들므로 진입이 많은 회사는 그날 실행이 길어질 수 있다. V48 시점 앱으로 되돌려도 표를 읽지 않을 뿐 실패하지 않는다. 대조: `SELECT count(*) FROM crm_enrollment_outcome_revisions r JOIN crm_flow_enrollments e ON e.id = r.enrollment_id WHERE e.measure_end_at > r.computed_at`이 0(닫히기 전 판정 없음).

### V50 (비회원 방문자 세션·주문 확인 도전·주문 열람 권한)

V50은 새 표 3개만 더한다. 운영에서 코드를 검증하려면 `relayops.visitor.code-secret`(비밀값 저장소로 주입, 출력 금지)을 정해야 하며, 비워 두면 기동마다 새 값이라 재기동 전 도전은 통과하지 않는다. `relayops.visitor.fake-code-visible`은 합성 환경에서만 켠다(켜면 응답에 FAKE 코드가 실림). V49 시점 앱으로 되돌리면 방문자 주소가 사라질 뿐 기존 표는 그대로다. 대조: `SELECT count(*) FROM order_verification_challenges WHERE status = 'VERIFIED' AND order_id IS NULL`이 0.

### V53 (흐름 메시지 FAKE 시험 계약·재시도)

V53은 FAKE 대행사 기록 표 4개(`crm_fake_channel_behaviors`·`requests`·`accepts`·`results`)를 새로 만들고 `crm_message_attempts`에 빈 칸 3개(`provider_request_id`·`delivered_at`·`last_response`)와 예약 시각 부분 색인을 더한다. 기존 행을 고치지 않으므로 쓰기를 멈추지 않고 적용한다. 동작 변화: 실패한 흐름 메시지를 평가 때마다 바로 다시 보내던 것을 B-9 재시도(1·5·15분 ±20%, 최대 3회)로 바꾸고, 끝난 실패(`FAILED`)는 다시 보내지 않는다. 발송 스캔(`relayops.crm.flow-dispatch.scan-enabled`)은 기본 꺼짐이며, 꺼 두면 재시도는 다음 흐름 평가 때 시각이 지났으면 나간다. V52 시점 앱으로 되돌리면 새 표·칸을 쓰지 않을 뿐 실패하지 않지만, 그 앱은 FAILED를 다시 보내는 예전 동작으로 돌아간다. 대조: `SELECT count(*) FROM information_schema.tables WHERE table_name LIKE 'crm_fake_channel_%'`가 5(V31의 outcomes 포함).

### V52 (상담 목록 쪽 조회 색인)

V52는 색인 둘만 더한다: 상담 목록 기본 순서 식 색인 `conversations_org_list_order`와 메시지 판정·큐별 수 집계용 `messages_org_conversation_cover`(INCLUDE 칸 포함). 표·열·제약을 바꾸지 않으므로 쓰기를 멈추지 않고 적용한다. 색인을 만드는 동안 상담·메시지 쓰기가 기다린다. V51 시점 앱으로 되돌려도 색인을 쓰지 않을 뿐 실패하지 않는다. 대조: `SELECT count(*) FROM pg_indexes WHERE indexname IN ('conversations_org_list_order', 'messages_org_conversation_cover')`가 2.

### V51 (품목 주문 색인)

V51은 `order_items(organization_id, order_id, id)` 색인 하나만 더한다. 표·열·제약을 바꾸지 않으므로 쓰기를 멈추지 않고 적용한다. 색인을 만드는 동안 품목 쓰기가 잠깐 기다린다(합성 품목 107만 행에서 0.7초). V50 시점 앱으로 되돌려도 색인을 쓰지 않을 뿐 실패하지 않는다. 대조: `SELECT count(*) FROM pg_indexes WHERE indexname = 'order_items_org_order'`가 1.

## 6. 되돌리기

```bash
cd ~/relayops
tail deploy-history.log; ls releases/        # 이전 성공 릴리스 기록 확인
SKIP_PULL=1 ./deploy.sh releases/<이전SHA>.json   # 서버에 그 digest 이미지가 남아 있으면 받기 생략
```

태그·`latest`로 되돌리지 않는다. 이전 성공 기록이 없으면 되돌릴 대상이 없다고 본다. 이 방식의 첫 배포 전 릴리스에는 구성 보관본이 없으므로 그 릴리스로는 자동 되돌리기를 하지 않는다(수동으로 위 명령).

### 스키마가 바뀐 배포가 실패했을 때

`deploy.sh`는 이전 앱으로 자동 되돌리지 않고 Java를 멈춘다(쓰기·예약 실행·FAKE 발송이 멈춤). 새 스키마와 이전 앱의 호환을 확인하지 않았기 때문이다.

1. `deploy-history.log`에서 백업 파일 이름을 확인한다.
2. 원인을 고쳐 다시 릴리스할 수 있으면 새 SHA로 배포한다(같은 스키마라 백업은 다시 만들지 않음).
3. 이전 릴리스로 돌아가야 하면 DB를 백업으로 되돌린 뒤 이전 기록으로 배포한다: `$DC exec -T postgres pg_restore -U relayops -d relayops --clean --if-exists < backups/<파일>` → `./deploy.sh releases/<이전SHA>.json`.
4. 되돌린 뒤 하루 실행·발송은 외부 결과와 맞춰 본 뒤 사람이 다시 켠다(설계서 6부 1장 "백업·복구").

## 7. 확인과 로그

서버 명령은 PC에서 `ssh -i relayops.pem ubuntu@<공인IP>`로 접속하거나, AWS 콘솔 → 인스턴스 → 연결 → EC2 Instance Connect로 브라우저에서 실행한다.

```bash
cd ~/relayops
DC="docker compose -f compose.prod.yaml --env-file .env"
$DC ps                                   # 상태(healthy 여부)
$DC logs --tail 100 backend              # 서비스 로그
$DC exec backend curl -s localhost:8080/actuator/health   # {"status":"UP",...}
curl -s -o /dev/null -w '%{http_code}\n' https://<SITE_ADDRESS>/                     # 401
curl -s -o /dev/null -w '%{http_code}\n' -u demo:<비밀번호> https://<SITE_ADDRESS>/   # 200
```

## 8. 장애 시험 (AI 장애 시 사람 이관)

```bash
$DC stop ai
# 고객 화면에서 새 문의 접수 → 콘솔에서 Case가 진행 중, 이관 사유 PROVIDER_FAILURE인지 확인
$DC start ai
```

AI가 실패해도 고객 답변을 자동 발송하지 않고 사람에게 넘기는지(AX-ROUTE `PROVIDER_FAILURE`) 배포 구성에서 확인하는 시험이다.

## 9. 비용·주의

- 인스턴스를 중지하면 공인 IP가 바뀐다. 다시 켜면 `EC2_HOST`와 `.env`의 `SITE_ADDRESS`를 새 IP로 고친다. 고정하려면 탄력적 IP를 붙인다.
- 데이터는 시드된 합성 데이터만 쓴다(DOMAIN 9-6). 실제 고객 정보를 넣지 않는다.
- 서버 기본 AI는 Local Baseline이다. Gemini 키를 서버에 두는 것은 운영 모델·시간 제한·사용량 제한을 정한 뒤 결정한다.
- 기본 인증 비밀번호는 검토자에게만 따로 전달하고 저장소·이력서에 쓰지 않는다.

## 10. 로컬에서 같은 구성 확인

합성 환경 재현은 `deploy/compose.synthetic.yaml`과 점검 스크립트를 쓴다(이미지는 로컬에서만 만들고 올리지 않음, 다른 DB·볼륨은 건드리지 않음).

```bash
deploy/synthetic/local-repro.sh up      # jar → 이미지 → 기동 → 점검(로그인·회사·허용 기능·모델 묶음·서비스 토큰·Python의 DB·바깥 연결 차단·정책 색인·방문자 문의·접속자별 로그인 제한)
deploy/synthetic/local-repro.sh check   # 점검만
deploy/synthetic/local-repro.sh down    # 이 묶음의 컨테이너·볼륨만 지움
```

입구는 `http://127.0.0.1:18880`(직원)·`http://127.0.0.1:18881`(고객)이다. 비밀값은 `deploy/synthetic/.env`에 무작위로 한 번 만들어진다(저장소 제외).

## 11. PC 시연 모드와 검토자가 볼 순서

내일 같은 대면·원격 시연은 서버 대신 발표자 PC(Windows Docker Desktop)에서 띄운다. 실행·문제 해결은 루트 `README.md` "PC 시연 모드"가 기준이다. 요약:

```powershell
$env:DEMO_PASSWORD = "검토용-비밀번호"   # 검토자에게만 따로 알림
npm run demo:up                           # 끝나면 콘솔·고객 화면 주소(외부 주소 포함)와 시연 고객 번호 출력
npm run demo:down                         # 끝낼 때(데이터 유지). 처음부터: npm run demo:down -- --reset
```

- 구성: `deploy/compose.prod.yaml` 위에 `deploy/compose.demo.yaml`을 덧씌운다(서버용 파일은 그대로). 이미지는 PC에서 저장소 Dockerfile로 빌드하고, Java 서버는 `deploy/demo/backend.Dockerfile`이 이미지 안에서 jar를 만든다. 입구 caddy는 이 PC의 8088(콘솔)·8089(고객 화면)만 열고 기본 인증을 건다. 외부 주소는 Cloudflare 빠른 터널이 이 두 포트로 연결한다.
- 데이터: 처음 띄울 때 세계 v1(시드 20261006)을 만들어 CRM → COMMERCE → INTERACTION 순으로 수집하고, 고객 의견을 `world-gold`로 분석한 뒤 `synthetic_world = true`로 둔다. 상담 분석은 Local Baseline. 반영 대상별 받는 쪽은 합성 부서 이름으로 채운다.
- 비밀값: 기본 인증 비밀번호는 `DEMO_PASSWORD` 환경 변수로만 받고 저장·출력하지 않는다. DB 비밀번호·식별 해시 키는 처음 실행 때 무작위로 만들어 `data/demo/secrets.json`(저장소 밖)에 둔다.

### 검토자가 볼 순서 (미니 블렌더 불량 사례 I1, 역할별)

작업자는 콘솔 각 화면 위 "작업자" 목록에서 바꾼다. 날짜는 세계 v1 시연 시나리오(설계 v6 2부 B 데모 시나리오)를 따른다.

| 순서 | 작업자 | 화면 | 할 일 | 보이는 것 |
|---|---|---|---|---|
| 1 | 팀장 | 고객 의견 | 원천 목록에서 "미니 블렌더" 후기·반품 사유 열기 | 원문 강조 조각, 심각도·여정, 안전 표현 검토 |
| 2 | CS/CX 관리자 | 고객 확인 → 고객 360 | 미니 블렌더 후기를 쓴 고객 검색, 식별 충돌 검토 탭 | 원천 레코드·연결 근거, 같은 고객 결정(되돌릴 수 없다는 경고) |
| 3 | CS/CX 관리자 | 반복 문제 | 기준일 2026-03-01로 탐지 → "미니 블렌더" 후보 열기 → 결정 기준일 2026-03-02로 확정 | 규칙(반복), 원천 수·고객 수, 근거 원문 |
| 4 | 팀장 | 반복 문제 → 고객 가치 | 기준일 2026-03-01로 실행 | 세그먼트 분포, 고객별 공헌이익·RFM |
| 5 | CS/CX 관리자 | 반복 문제 → 미니 블렌더 | 영향 분석(기준일 2026-03-02, 재구매 유지·상담 비용, 지표 상품 반품률) → 제안 작성 → 승인 요청 | 두 고객군 비교와 고정 문구, "가설" 표시 |
| 6 | 기획자 / CS/CX 관리자 | 반복 문제 → 미니 블렌더 / 개선 과제 → 근거 자료 | 기획자: 근거 원문 보기, 외부 근거 등록. CS/CX 관리자: 내부 근거(내부 지표 `PRODUCT_RETURN_RATE`) 등록 → 5번 제안의 개정판에서 인용 근거로 고르기(**7번 승인 전에**. 승인된 제안은 고칠 수 없다) | 근거 원문이 가린 값, 외부 수치는 주장 글로만, 보고서 7칸에 인용 근거 |
| 7 | 팀장 | 반복 문제 → 미니 블렌더 → 제안 | (선택) "AI 초안 만들기"로 규칙 기반 초안 비교. 사람 작성 제안을 승인(승인 기준일 2026-04-05, 측정 시작 2026-05-01, 기간 56일, 주 상품·보조 물류, 상품 반품률) → 보고서 → 인쇄·PDF → 상품 전달 | 개선 보고서 8칸, "합성 데이터 시연 결과" 표시, AI 초안은 출처·검사 결과와 함께 |
| 8 | 팀장·담당(CS/CX 관리자) | 개선 과제 | 상품 전달함 확인, 과제 진행 중 → 측정 중 → 결과 기록(기준일 2026-07-31, 외부 요인·한계 입력) → 완료 | 기준 기간 2026-02-08~04-05와 측정 기간 2026-05-01~06-26의 상품 반품률(분자/분모), 고정 해석 문구 |
| 9 | 팀장 | 개선 과제 → 결과 보고 → 계보 / 반복 문제 → 계보 보기 | 결과에서 과제·제안·Issue·근거·원천·원천 레코드·주문까지 따라가기 | 결과 → … → 주문 사슬(기획자는 가린 발췌) |
| 10 | 팀장 | 고객 의견 → 개선 과제 → 평가 후보 | 고객 의견에서 조각 하나를 교정(값 바꾸기나 의견 아님. 심각도·여정 바꾸기는 평가 후보가 되지 않는다) → 평가 후보에서 그 원천 승인 → 평가셋 만들기(예: `demo-1`) → 내보내기 | 가린 원문과 현재 조각, 승인한 후보만 평가셋에 들어감, 하네스 입력 형식 JSON |
| 11 | 상담사 | 반복 문제 / 고객 확인 | 읽기만 되는지 확인 | 고객 가치·세그먼트·VIP 기준·영향 분석·계보가 보이지 않음 |
| 12 | 고객 | 고객 화면(8089) | 시연 고객 번호로 문의 → 콘솔 상담함에서 같은 Case 확인 | MVP 1 상담 흐름(접수 → AI 답변 → 해결 확인) |

위 3~9번(탐지 → 확정 → 가치 → 영향 분석 → 제안·승인 → 보고서·전달 → 결과 → 계보)은 `scripts/e2e-world-i1-ui.py`가 같은 날짜로 화면을 따라가며 확인한다(빈 원장 + world-gold AI에서 `--seed`).

## 12. 최종 실행 인계 (S6 후속, 배포 보류 중)

배포는 사용자 승인 전이다(main 병합·유료 서버·실제 배포 보류). 아래는 승인 뒤 그대로 따라 할 순서이며, 비밀값 원문은 어디에도 적지 않는다. "배포 준비 완료"(아래 1~3이 끝남)와 "실제 접속 성공"(5의 확인이 모두 통과)을 따로 기록한다.

1. 고정할 것: 병합 뒤 main의 커밋 SHA 40자리 → Release 실행 산출물 `release.json`의 이미지 digest 4개·모델 판·해시·스키마 판(지금 최신 V53). 배포 구성 판은 그 SHA의 `deploy/`(성공하면 서버 `releases/<SHA>.config/`에 해시와 함께 보관).
2. 필요한 이름(값은 각 보관소에만): 저장소 비밀값 `SERVER_HOST`·`SERVER_SSH_KEY`·`DEMO_PASSWORD`(·`SERVER_USER`, 예전 이름 `EC2_*`도 받음), 변수 `VISITOR_ORGANIZATION_ID`, 환경 `production`. 서버 `.env`: `RELAYOPS_DB_PASSWORD`·`RELAYOPS_IDENTITY_HASH_KEY`·`RELAYOPS_AI_SERVICE_TOKEN`·`RELAYOPS_AUTH_KEY_HASH_SECRET`·`RELAYOPS_VISITOR_CODE_SECRET`·`BASIC_AUTH_USER`·`BASIC_AUTH_HASH`·`SITE_ADDRESS`·`CUSTOMER_SITE_ADDRESS`·`GHCR_OWNER`·`RELAYOPS_PROFILES`(사람이 적음), 서버 밖 백업을 쓰면 `OFFSITE_S3_*` 다섯 개.
3. 실행: Actions → Release → SHA 40자리, deploy 체크 → 문턱(필수 CI 작업 7개)·이미지·`release.json` → `production` 승인 → 서버에서 `deploy.sh releases/<SHA>.json`. 서버에서 직접 할 때는 5장 수동 행.
4. 기존 DB에 V44~V46이 아직 없으면 `deploy.sh`가 쓰기를 멈추고 마이그레이션 전용 실행·대사를 한다. 대사가 틀리면 Java를 멈춘 채 끝나므로 `deploy-history.log`를 보고 5장 대조 쿼리로 원인을 찾는다.
5. 배포 뒤 확인 순서: `deploy-history.log` 마지막 줄 "배포 성공"과 스키마 판 → `docker compose ps` 앱 6개 healthy(관측을 켰으면 `docker compose -p relayops-obs … ps` 8개는 따로, 14장) → `https://<SITE_ADDRESS>` 기본 인증 → 직원 로그인(직책별 메뉴) → 회사 선택·고객 찾기·고객 기록 → 고객 화면(`https://<CUSTOMER_SITE_ADDRESS>`, 이름이 없으면 서버 안 `:8081`) 방문자 문의 → Python `/health`의 모델 판·해시가 `release.json`과 같음(서버 안에서 `docker compose exec ai python -c …`, 바깥에서는 열리지 않음) → 하루 실행은 사람이 켤 때까지 꺼 둠(설계서 6부 3장 "하루 실행 주체").
6. 복구: 같은 스키마 실패는 보관 구성이 맞을 때 자동 되돌림. 스키마가 바뀐 실패·불명은 Java를 멈추고 남긴 백업으로 6장 "스키마가 바뀐 배포가 실패했을 때"를 따른다. 복원 리허설 수치(합성 고객 10만 명, 백업 19초·복원 47초, 행 수·핵심 표 해시 차이 0)는 설계서 6부 1장 D8.

## 13. 무료 단일 VM (Oracle Always Free A1, 2026-10-28 R4 준비, 배포 보류 중)

비용 0원 지시에 맞춘 추천안이다(설계서 6부 3장 "무료 단일 VM 추천안"). 계정·무료 용량 확보는 사용자 작업이며 아직 확보되지 않았다. 이 장의 절차는 준비만 했고 실제 클라우드 자원을 만들거나 배포하지 않았다.

| 단계 | 누가 | 할 일 |
|---|---|---|
| 1 | 사용자 | Oracle Cloud 계정 만들기(무료 등록에 카드 확인을 요구할 수 있음). 홈 지역 선택(무료 A1은 홈 지역 기준이라는 안내가 있음, 계정 화면에서 확인) |
| 2 | 사용자 | 계산 → 인스턴스 만들기: 이미지 Ubuntu 24.04(aarch64), 모양 VM.Standard.A1.Flex, OCPU·메모리는 계정 화면의 Always Free 한도 안(전달문 기준 2 OCPU·12GB). 부트 볼륨 50GB 이상(무료 블록 저장 한도 안). SSH 공개 키 등록 |
| 3 | 사용자 | 네트워크(VCN) 보안 목록 들어오는 규칙: 22·80·443 TCP만. 8081·5432·8080·8000·3000·3001은 열지 않음 |
| 4 | 사용자 | 저장소 비밀값 `SERVER_HOST`(공인 IP)·`SERVER_SSH_KEY`·`DEMO_PASSWORD`, 필요하면 `SERVER_USER`(Ubuntu 이미지는 `ubuntu`) |
| 5 | 서버(SSH) | `bash server-setup.sh`: Docker·Compose, 스왑 2GB, Oracle 이미지의 호스트 iptables에 80·443 허용(다른 포트는 그대로 막힘) |
| 6 | 서버(SSH) | `printf '%s' "$DEMO_PASSWORD" \| bash bootstrap-env.sh <IP를-로-이은값>.sslip.io <GHCR_OWNER>` → `SITE_ADDRESS`와 `CUSTOMER_SITE_ADDRESS=customer.<같은 이름>`이 함께 들어감(두 입구 모두 자동 HTTPS). `.env`에 `RELAYOPS_PROFILES=f0,crm`을 직접 적음 |
| 7 | 사용자 | (서버 밖 백업) Object Storage 버킷 하나와 고객 비밀 키(S3 호환) 만들기. `.env`에 `OFFSITE_S3_ENDPOINT=https://<namespace>.compat.objectstorage.<region>.oraclecloud.com`·`OFFSITE_S3_REGION`·`OFFSITE_S3_BUCKET`·`OFFSITE_S3_ACCESS_KEY_ID`·`OFFSITE_S3_SECRET_ACCESS_KEY`(값은 서버에만) |
| 8 | 사람 | Actions → Release: SHA 40자리, platforms 기본값(`linux/amd64,linux/arm64`), deploy 체크 → `production` 승인. 배포 스크립트는 기록에 서버 구조(linux/arm64)가 없거나 받은 이미지 구조가 다르면 아무것도 바꾸지 않음 |
| 9 | 서버(SSH) | 서버 밖 백업 첫 실행 `./backup-offsite.sh` → 성공 줄 확인 → 하루 한 번 예약: `crontab -e`에 `17 3 * * * cd ~/relayops && ./backup-offsite.sh >> backup-offsite.log 2>&1` |
| 10 | 사람 | 확인: 5장 배포 뒤 확인 순서 + `curl -I https://<SITE_ADDRESS>`·`https://<CUSTOMER_SITE_ADDRESS>`가 401(기본 인증), 바깥에서 `:8081`·`:5432` 연결 안 됨, `docker volume ls`에 pgdata·aidata·caddydata, 재기동(`sudo reboot`) 뒤 같은 자료·인증서 |

시연 자료: `f0` 설정의 합성 시드(회사·직원)와 필요하면 작은 합성 고객(`docker compose exec -T postgres psql -U relayops -d relayops -v customers=2000 -v seed=0.42 -v chunk=100 < tools/perf-s6/seed.sql`, 측정용 큰 DB를 옮기지 않음). 유료 LLM은 쓰지 않는다(`AI_PROVIDER=local`).

복구:
- 같은 스키마 실패·스키마가 바뀐 실패는 6장과 12장 순서 그대로.
- 서버를 잃었을 때(회수·디스크 손상): 새 VM에서 1~6단계 → 같은 SHA로 Release(deploy 체크 해제) → 서버에서 `./backup-offsite.sh --list`·`--fetch <이름>` → DB만 띄워 `pg_restore`(12장 복원 절차, 예약·작업자 끈 채 기동 준비 확인) → `deploy.sh releases/<SHA>.json`.
- 서버 밖 백업 시험: `deploy/tests/backup-offsite-test.sh`(로컬 S3 호환 서버 moto로 백업 → 올림 → 내용 대조 → 목록 → 받기 → 다른 DB 복원 해시 일치, 비밀값 출력 없음, 이상한 이름·설정 누락 거절. 2026-10-28 7건 통과). rclone 공식 이미지를 쓰는 길은 이 작업 환경에서 Docker Hub 요청 한도로 받지 못해 서버의 rclone으로만 시험했다.

ARM 확인: 이 작업 환경(x86)에서 qemu 에뮬레이션으로 네 이미지를 arm64로 빌드·기동한 결과는 CHANGELOG "무료 단일 VM 준비" 항목. 에뮬레이션 속도는 실기 성능이 아니다.

## 14. 관측 묶음 (2026-10-28 R5, 배포 보류 중)

앱 묶음(`relayops`)과 따로 올리는 Compose 프로젝트 `relayops-obs`다(설계서 6부 3장 "관측"). 앱은 이 묶음 없이도 그대로 돈다. 바깥에 여는 포트는 없고 Grafana만 서버 안 `127.0.0.1:3300`에 열어 SSH 터널로 본다.

| 단계 | 누가 | 할 일 |
|---|---|---|
| 1 | 서버(SSH) | `.env`에 `OBS_ENABLED=1`, `OBS_GRAFANA_ADMIN_PASSWORD=<임의 32자>`, `OBS_PG_MONITOR_PASSWORD=<영숫자 16자 이상>`을 적음(값은 서버에만). 추적을 켜려면 `OBS_TRACING_ENABLED=true`(표본 비율 `OBS_TRACE_SAMPLING`, 기본 0.1) |
| 2 | 서버(SSH) | DB 지표 전용 계정: `./observability/monitor-role.sh`(pg_monitor 권한만, 이미 있으면 비밀번호만 맞춤) |
| 3 | 배포 | 다음 배포에서 `deploy.sh`가 앱 확인 뒤 관측 묶음을 올린다. 관측이 실패해도 앱 배포는 성공으로 두고 `관측 실패: …(앱은 정상)`을 따로 기록한다. 손으로는 `docker compose -p relayops-obs -f compose.observability.yaml --env-file .env up -d` |
| 4 | 사람 | 확인: `ssh -L 3300:127.0.0.1:3300 <서버>` → 브라우저 `http://127.0.0.1:3300`(관리자 로그인, 익명 접속은 로그인 화면으로). Alerting → 규칙 15개, Dashboards → RelayOps 3개. Prometheus 대상 상태는 대시보드 "수집 대상 상태" |
| 5 | 서버(SSH) | 알림 수신 확인: `docker exec relayops-obs-alert-receiver-1 tail /var/tmp/alerts.jsonl`. 바깥 채널(메일·Slack)은 정한 뒤 `OBS_ALERT_WEBHOOK_URL`로 바꿈 |
| 6 | 서버(SSH) | 서버 밖 백업 결과는 `backup-offsite.sh`가 `observability/textfile/relayops_backup.prom`에 남기고 node-exporter가 읽는다(따로 할 일 없음) |

규칙:
- 이미지는 태그+digest로 고정한다. Docker Hub가 막힌 곳은 `.env`의 `OBS_REGISTRY=mirror.gcr.io/`처럼 앞자리만 바꾼다(같은 digest만 받음).
- 지표는 Java 관리 포트 9464·Python 9465에서만 나온다. 업무 포트에 지표를 열거나 health·prometheus 밖의 관리 주소를 열면 Java가 시작하지 않는다. 앱 compose의 상태 확인도 관리 포트를 부른다.
- 보존: 지표 7일(최대 2GB), 로그 3일, Zipkin은 메모리(재기동하면 지워짐). 관측 볼륨 `relayops-obs_promdata`·`_lokidata`·`_grafanadata`·`_alertinbox`는 앱 백업 대상이 아니다(잃어도 앱 원장과 무관).
- 대시보드·알림 규칙은 저장소 파일이 원본이다(화면에서 고쳐도 저장되지 않음). 성공 릴리스의 구성 보관본(`releases/<SHA>.config/`)과 해시에 `compose.observability.yaml`·`observability/`가 함께 들어간다.
- 같은 서버가 죽으면 관측도 같이 멈춘다. 서버 밖의 살아 있음 확인은 아직 없다(설계서 6부 3장 선택 필요).

되돌리기: 관측 이전 이미지로 되돌려도 앱은 같은 상태 확인(관리 포트)으로 뜬다. 이때 backend 지표 주소가 없어 "앱 지표 수집 끊김" 알림이 울린다(예상된 동작). 관측 묶음만 내리려면 `docker compose -p relayops-obs -f compose.observability.yaml --env-file .env down`(볼륨은 남김), 다시 켜지 않게 `.env`의 `OBS_ENABLED`를 지운다.

검사: `deploy/tests/observability-config-test.sh`(CI 배포 구성 검사에 포함: digest 고정, 밖에 여는 포트, 수집 대상, 대시보드·규칙 형식, 앱 compose의 관리 포트). 실제 기동·수집·로그·추적·알림 발화/해소 실측 결과는 설계서 6부 3장 "관측"과 CHANGELOG.

## 15. 합성 데모 설정과 직원 시험 계정 (2026-10-28 N6, 배포 보류 중)

`f0,crm`만으로는 정책 검색·유형 그림자(SHADOW)의 Java→Python 경로가 열리지 않는다. 같은 `compose.prod.yaml`과 릴리스 digest 이미지로 아래 두 값만 `.env`에서 바꾸면 합성 데모가 된다. 덮어쓰는 compose 파일을 따로 두지 않아 `deploy.sh`의 보관·되돌리기가 그대로 맞는다.

| `.env` 값 | 일반(기본) | 합성 데모 |
|---|---|---|
| `RELAYOPS_PROFILES` | `f0,crm` | `f0,crm,crm-synthetic` |
| `RELAYOPS_SYNTHETIC_ACKNOWLEDGED` | `false` | `true` |
| `RELAYOPS_F0_SEED_PASSWORD` | 필수(서버에서 만든 값) | 같음 |

- compose가 늘 넘기는 값: 내부 AI 이름 `ai`, 예약 실행 꺼짐, 발송 스캔 꺼짐. 업무 시계 차이는 넣지 않는다(실제 시각). 값이 있으면 합성 설정이 아닌 실행이 시작을 거부하고, 시간 이동은 격리된 시험 환경에서만 쓴다.
- 합성 가드가 시작 때 확인하는 것: 확인 값 true, DB에 합성 회사(RelayOps Demo·F0 시험 회사 A·B)만 있음, Python 주소가 내부 이름·사설 주소, 서비스 토큰. 하나라도 어긋나면 Java가 시작하지 않는다. 실제 고객 DB에 합성 데모를 켜지 않는다.
- 열리는 주소(직원 세션): `POST /api/console/crm/policy-index/rebuild`(운영 관리자), `POST /api/console/crm/policy-search`(팀장·담당자), `POST /api/console/crm/type-shadow-runs`(운영 관리자). 모델 전체 단계는 SHADOW 그대로다. 합성 설정에서만 운영 관리자가 설정 화면 "상담 유형 모델 제안"에서 사유를 남기고 합성 회사 하나의 직원 화면 제안을 켤 수 있다(`/api/console/crm/ml/suggest-scope`, 설계서 부록 B-8 "첫 범위 빠진 연결"). 유료 LLM·실제 발송은 열지 않는다. 관리 포트·Python·DB는 밖에 열지 않는다.
- 직원 시험 계정: `bootstrap-env.sh`가 `RELAYOPS_F0_SEED_PASSWORD`를 무작위로 만든다(화면에 찍지 않음). 서버에서 `grep '^RELAYOPS_F0_SEED_PASSWORD=' ~/relayops/.env`로 읽어 검토자에게 기본 인증 비밀번호와 따로 전한다. 시드는 계정이 없을 때만 만들므로, 이미 시험용 기본값으로 만든 DB는 `bash rotate-secret.sh staff-password`로 시드 계정만 새 값으로 맞춘다(3장, DB·다른 계정은 그대로).

### 실행 확인(2026-10-28, 로컬 x86, 배포 아님)

| 항목 | 값 |
|---|---|
| 코드 | `feature/synthetic-demo-release`(시작 SHA 235a554, compose만 바뀜) |
| 이미지 | 같은 코드로 로컬 빌드(레지스트리 digest 아님): backend `sha256:c8a785ac…`, ai `sha256:40c6b848…` |
| DB 스키마 | Flyway 최고 판(`flyway_schema_history` 기준). 회사는 RelayOps Demo·F0 시험 회사 A·B뿐 |
| 모델 | `cstype-char_tfidf_lr-20261026-3845fdcf`, 단계 SHADOW |
| 정책 색인 판 | 재생성 결과 ACTIVATED(`pig-2-…-004`) |
| 실행 설정 | 합성 데모 `f0,crm,crm-synthetic` + 확인 true / 일반 `f0,crm` |

| 확인 | 결과 |
|---|---|
| 저장소의 시험용 기본 비밀번호로 로그인 | 401(서버에서 만든 값만 통과) |
| 합성 데모: 정책 색인 재생성 → 검색 | ACTIVATED, 근거 1건(`policy://…#chunk-1`), 관련성 기각 1건, 대표 검색 403 |
| 합성 데모: 유형 그림자 실행 | 예측 1건 SHADOW 저장(B1, 확신 낮아 기각 표시), 같은 원천 다시 부르지 않음(0건) |
| 일반 `f0,crm`로 같은 이미지·DB 재기동 | healthy. 허용 기능 없음, 두 주소 403 |
| 처음 시험에서 찾은 결함 | compose에 업무 시계 차이 `PT0S`를 넣었더니 `f0,crm` 재기동이 시작을 거부함(합성 설정 밖 차이 금지 규칙). 그 줄을 빼고 검사(`synthetic-demo-config-test.sh`)가 없음을 확인 |

아직 안 한 것: 레지스트리 digest 이미지로 같은 확인, 실제 ARM 서버에서 같은 확인, 입구(Caddy)·화면을 거친 브라우저 확인. 근거 원본은 반출 묶음의 `n6/`.


## 16. 화면을 Vercel에 둘 때 (공개 데모, 2026-10-28 준비, 배포 보류 중)

실제 CRM 두 앱을 Vercel에 올린다. 구조와 제약은 설계서 6부 3장 "화면을 Vercel에 둘 때". **지금 선택은 17장(사용자 PC + Quick Tunnel)이고, 이 장의 1~4단계(VM)는 나중에 고를 수 있는 길이다.** 두 길 모두 Vercel 설정 표와 외부 확인 순서는 이 장을 쓴다. Java API가 바깥에서 닿기 전에는 Vercel에 올려도 로그인·업무가 되지 않는다.

| 단계 | 누가 | 할 일 |
|---|---|---|
| 1 | 사용자 | 13장 1~4(계정·VM·보안 목록 22·80·443·저장소 비밀값) |
| 2 | 서버(SSH) | 13장 5~6, 15장 합성 데모 값(`RELAYOPS_PROFILES=f0,crm,crm-synthetic`, `RELAYOPS_SYNTHETIC_ACKNOWLEDGED=true`). `.env`에 `API_SITE_ADDRESS=api.<IP를-로-이은값>.sslip.io`와 `RELAYOPS_EDGE_SECRET=$(openssl rand -hex 32)` 추가(없으면 API 입구가 모두 404) |
| 3 | 사람 | 13장 8(Release·배포). 확인: 비밀값 없이 `curl -s -o /dev/null -w '%{http_code}' https://<API_SITE_ADDRESS>/api/console/me` → 404, 비밀값 머리글(`X-RelayOps-Edge`)을 붙이면 401, `…/actuator/health` → 404 |
| 4 | 서버(SSH) | 방문자 회사 번호 읽기: `docker compose -f compose.prod.yaml --env-file .env exec -T postgres psql -U relayops -d relayops -Atc "SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'"`(값을 2로 가정하지 않음) |
| 5 | 코워크 | Vercel 프로젝트 두 개 만들기(아래 표). 기존 계정 Hobby, 다른 프로젝트는 건드리지 않음 |
| 6 | 코워크 | 외부 확인(아래 순서) |

| Vercel 설정 | 직원 화면 | 고객·방문자 화면 |
|---|---|---|
| 저장소 | `seung007/relayops`(비공개, Vercel GitHub 앱에 이 저장소 접근 허용) | 같음 |
| Root Directory | `apps/web` | `apps/customer` |
| Framework | Next.js(자동) | Next.js(자동) |
| Install / Build | `npm ci` / `npm run build`(기본값과 같음) | 같음 |
| Node.js | 20.x 이상(Next 16) | 같음 |
| `RELAYOPS_BACKEND_URL` | 17장 터널 주소 `https://….trycloudflare.com` 또는 VM `https://<API_SITE_ADDRESS>`(끝에 `/` 없이, 경로 없이). 빌드 때 형식을 검사하므로 값을 바꾸면 두 앱 모두 다시 배포 | 같음 |
| `RELAYOPS_EDGE_SECRET` | PC·VM `.env`의 같은 이름 값(32자 이상). 서버 전용 환경 변수, `NEXT_PUBLIC` 붙이지 않음. 채팅·문서로 옮기지 않음 | 같음 |
| `NEXT_PUBLIC_VISITOR_ORGANIZATION_ID` | 쓰지 않음 | 4단계에서 읽은 숫자. 빌드 때 화면 코드에 들어감(공개 값) |
| 넣지 않는 값 | 비밀값 일체(DB·서비스 토큰·시드 비밀번호) | `ENABLE_TEST_CUSTOMER_SELECTOR`(넣으면 빌드 실패)·`DEMO_CUSTOMER_IDS` |

빌드 보호: Vercel 빌드(`VERCEL=1`)에서 `RELAYOPS_BACKEND_URL`이 `https://호스트` 꼴이 아니거나 `RELAYOPS_EDGE_SECRET`이 32자 미만이면 두 앱 모두 빌드가 실패한다. 고객 앱은 방문자 회사 번호가 숫자가 아닐 때, 시험 고객 선택기를 켰을 때도 실패한다. 검사는 빌드 때만 돌고 `next start`에서는 돌지 않는다. 로컬·Docker 빌드는 예전 그대로다.

외부 확인 순서(코워크, 비로그인 창과 휴대폰 폭):
1. 직원 화면 주소 → 로그인 화면. 합성 직원 계정으로 로그인(비밀번호는 PC·서버 `.env`의 `RELAYOPS_F0_SEED_PASSWORD`, 채팅·문서에 적지 않음). 응답 쿠키 `RELAYOPS_SESSION`이 Vercel 주소에 붙는지(Secure·HttpOnly·SameSite=Lax).
2. 회사 선택 → 내 업무·고객·상담 목록이 뜨는지. 다른 직책 계정(상담사)으로 권한 밖 화면이 막히는지.
3. 로그아웃 뒤 같은 화면을 새로 고치면 로그인으로 돌아가는지.
4. 고객 화면 주소 → 방문자 문의를 보내 접수 확인이 오는지(합성 회사, 실제 발송 없음). 직원 화면에서 그 문의가 보이는지.
5. 실패 기록: 로그인 뒤 401이 반복되면 Vercel이 `Set-Cookie`를 넘기지 않는 경우다(설계서 미확인 항목). 문의 접수가 끊기면 Vercel의 외부 전달 시간 제한을 의심한다. 둘 다 Vercel 설정만으로 숨기지 말고 그대로 적는다.

### 로컬 배포 경로 확인 (2026-10-28, Vercel·실제 서버 아님)

화면 서버를 `next build`(배포와 같은 빌드)·`next start`로 띄우고, `/backend/…` rewrites가 이 장의 Java API 입구(같은 `deploy/Caddyfile`, 합성 재현 묶음 네트워크에 붙인 시험 컨테이너)를 거쳐 Java에 닿는 길을 HTTP로 확인했다. 코드는 `deploy/vercel-crm`, Java 이미지는 합성 재현 묶음의 로컬 이미지(`8e68804` 코드). 방문자 회사 번호는 DB에서 읽은 값(이 DB에서 2).

| 확인 | 결과 |
|---|---|
| 입구 경로 제한 | `/api/console/me` 401, `/api/console/auth/csrf` 200, `/api/customer/…` 401, `/actuator/health`·`/actuator/prometheus`·`/` 404 |
| 응답 머리글 | `Cache-Control: no-cache, no-store, max-age=0, must-revalidate`, 세션 쿠키 `HttpOnly; SameSite=Lax`(화면 주소에 붙음) |
| 직원 화면 경로(15건 중) | CSRF·로그인·`/me`(OWNER)·상담 목록 200, CSRF 없는 쓰기 403, 상담사의 흐름 조정 검토 403, 로그아웃 뒤 `/me` 401, 없는 계정 401 |
| 고객 화면 경로 | 첫 화면 200, 방문자 문의 접수 201, 토큰으로 보기 200·토큰 없이 401, 고객 앱으로 직원 API 경로 404, 직원 화면 상담 목록에 그 문의가 보임 |
| Vercel 빌드 보호 | `VERCEL=1`에서 주소 없음·http 주소·방문자 회사 번호 없음·시험 고객 선택기 켬 네 경우 모두 빌드 실패 |

남은 확인: 실제 Vercel의 외부 전달(쿠키·시간 제한·캐시), 실제 HTTPS 입구, 브라우저 화면 걷기(이 확인은 HTTP 요청만). 위 표는 rewrites 시절 확인이다. 2026-10-29에 rewrites를 `proxy.ts`로 바꾸고 입구 비밀값·방문자 주소·`Secure`를 보강했고, 그 확인은 17장 끝 표.

## 17. 사용자 PC + Quick Tunnel로 Vercel 화면에 잇기 (2026-10-29, 지금 선택)

Java·PostgreSQL·Python·제한 입구는 사용자 PC에서 기존 합성 Compose(`deploy/compose.synthetic.yaml`, 묶음 이름 `relayops-synthetic`)로 돌리고, Cloudflare Quick Tunnel로 PC의 제한 입구 `127.0.0.1:18890` 하나만 바깥에 잇는다. 구조는 설계서 6부 3장 "화면을 Vercel에 둘 때".

```
브라우저 → Vercel 직원·고객 앱(/backend/…, proxy.ts가 입구 비밀값·방문자 주소를 붙임)
        → https://….trycloudflare.com → PC 127.0.0.1:18890(제한 입구: 비밀값 확인, /api/console·/api/customer만)
        → Java(컨테이너 또는 IntelliJ) → PostgreSQL·Python(PC 안)
```

### 17-1. 준비물과 스크립트

필요한 것: Windows 10/11, Docker Desktop(WSL2 엔진, Compose v2), Java 17(jar 빌드·IntelliJ 실행), Git. 터널을 쓸 때만 cloudflared(`winget install --id Cloudflare.cloudflared`, 설치는 사용자가 정함). 스크립트는 Windows PowerShell 5.1·PowerShell 7 모두를 대상으로 썼고, 실행 정책을 전역으로 바꾸지 않도록 `-ExecutionPolicy Bypass -File`로 한 번씩 부른다. 한글·공백이 든 경로는 작은따옴표로 감싼다.

| 스크립트(`deploy\pc\`) | 하는 일 | 바꾸는 것 |
|---|---|---|
| `preflight.ps1` | Docker·Compose·Java 17·포트 18880/18881/18890·디스크·브랜치와 SHA 확인 | 없음 |
| `start.ps1` | `.env`가 없으면 비밀값을 새로 만듦(있는 값은 그대로) → jar 빌드 → PostgreSQL·Python·Java → DB에서 방문자 회사 번호를 읽어 고객 화면 빌드에 넣음 → 두 화면·입구. `-SkipBuild` 다시 기동, `-IntelliJ` Java는 IntelliJ에서 | `deploy\synthetic\.env`, 컨테이너·볼륨 생성 |
| `stop.ps1` | 컨테이너만 내림 | DB·정책 색인 볼륨은 남음 |
| `reset.ps1` | `RESET-RELAYOPS-SYNTHETIC`를 직접 입력해야 `down -v`. 뛰다가 아메리카노 실제 문의가 있으면 먼저 멈추고 건수를 보인 뒤 저장소 밖 백업을 만들고(실패하면 중단) `DELETE-REAL-DDAIGA-INQUIRIES`까지 입력해야 진행. 확인하지 못하면 지우지 않음 | `relayops-synthetic` 볼륨만 지움 |
| `backup-db.ps1` | 실행 중인 DB를 `pg_dump -Fc`로 저장소 밖(`%USERPROFILE%\RelayOps-backups`, `-OutDir`로 바꿈, 저장소 안은 거부)에 남기고 SHA-256과 `.sha256` 파일을 만듦. `restore-db.ps1`의 짝 | 백업 파일 |
| `restore-db.ps1` | 받은 덤프의 SHA-256 확인 → DB 볼륨이 이미 있으면 멈춤 → 새 빈 DB에 `docker cp`·`pg_restore` | 새 DB 볼륨 |
| `tunnel.ps1` | cloudflared·기존 `~\.cloudflared\config.yml` 확인(있으면 시작하지 않고 바꾸지 않음) → 입구 응답 확인 → Quick Tunnel 시작 → 발급 주소 출력. `-CopySecret` 입구 비밀값을 클립보드에만 복사, `-Stop` 이 스크립트가 띄운 터널만 끝냄 | 임시 폴더의 pid·기록 파일 |
| `intellij-env.ps1` | IntelliJ용 `deploy\pc\intellij.env` 생성(저장소에 올리지 않음) | 그 파일 |

비밀값은 `deploy\synthetic\.env`(저장소 제외)에만 있고 스크립트는 값을 화면에 찍지 않는다. 외부 시연용 직원 비밀번호(`RELAYOPS_F0_SEED_PASSWORD`)도 PC에서 새로 만들고, `RELAYOPS_F0_SEED_PASSWORD_SYNC=true`라 기동 때 합성 시드 계정만 그 값으로 맞춘다(데이터는 그대로).

### 17-2. 받기와 첫 실행 (PowerShell, 저장소 루트)

```powershell
git fetch origin deploy/pc-tunnel
git switch deploy/pc-tunnel            # 처음이면 git switch -c deploy/pc-tunnel --track origin/deploy/pc-tunnel
git pull --ff-only origin deploy/pc-tunnel
# 바뀐 파일이 있어 전환이 막히면 지우지 말고 git stash push -m "pc-local" 뒤 다시 전환
powershell -ExecutionPolicy Bypass -File .\deploy\pc\preflight.ps1
# (선택) 받은 시연 DB를 쓸 때: start 전에 한 번
powershell -ExecutionPolicy Bypass -File .\deploy\pc\restore-db.ps1 -DumpPath 'C:\받은 파일\relayops-demo.dump' -Sha256 <manifest.json의 sha256>
powershell -ExecutionPolicy Bypass -File .\deploy\pc\start.ps1
```

시연 DB를 받지 않으면 Java가 빈 DB에 합성 회사·직원만 만든다. 고객 2,000명 시연 자료는 Git Bash·WSL에서 `bash deploy/synthetic/seed-demo.sh`(한 번만 넣고 다시 부르면 건너뜀)로 만들 수 있다. 받은 덤프에는 이미 들어 있다.

로컬 점검(이 PC 브라우저): 직원 화면 `http://127.0.0.1:18880` → 합성 직원으로 로그인(비밀번호는 모두 `.env`의 `RELAYOPS_F0_SEED_PASSWORD`) → 회사 선택(`F0 시험 회사 A`) → 고객·상담 목록. 고객 화면 `http://127.0.0.1:18881` → 방문자 문의 접수. 받은 덤프를 쓴 경우 시스템 운영 관리자로 정책 색인을 한 번 다시 만든다(색인은 덤프에 없음).

| 직책(화면 이름) | 계정 | 확인할 것 |
|---|---|---|
| 대표(OWNER) | `f0-owner@f0.relayops.test` | 회사 선택·고객 보기. 상담 답장은 403(쓰기 권한 없음) |
| 시스템 운영 관리자(ADMIN) | `f0-admin@f0.relayops.test` | 하루 상태 계산·회복 평가 실행, 정책 색인 다시 만들기 |
| CS 팀장(MANAGER) | `f0-manager@f0.relayops.test` | 상담 배정·답장·종결, 흐름 조정 제안 |
| CS·고객경험 담당자(AGENT) | `f0-agent@f0.relayops.test` | 배정받은 상담 답장, 흐름 조정 검토 403 |
| 마케팅 담당자(MARKETER) | `f0-marketer@f0.relayops.test` | 흐름 조정 효과 검토·결정 |
| 상품·서비스 기획 담당자(PLANNER) | `f0-planner@f0.relayops.test` | 권한 밖 화면이 막히는지(흐름 조정 403) |

멈춤과 다시 켜기: `stop.ps1` → `start.ps1 -SkipBuild`. 같은 자료가 남는다. 처음부터 다시 하려면 `reset.ps1`(확인 문구).

WSL2 메모: 저장소를 WSL 안(`\\wsl$\…`)에 두면 PowerShell 스크립트 대신 Linux 쪽에서 `bash deploy/synthetic/local-repro.sh up`을 쓴다(같은 Compose·같은 `.env`). Windows 경로의 저장소를 WSL에서 함께 열면 줄바꿈·권한이 섞이므로 한쪽만 쓴다.

### 17-3. IntelliJ에서 Java 실행 (선택)

Compose의 Java와 IntelliJ의 Java를 동시에 띄우지 않는다. `compose.pc-intellij.yaml`이 Java 컨테이너를 0개로 두고 DB(`127.0.0.1:55432`)·Python(`127.0.0.1:18000`)을 이 PC 안에만 연다.

1. `stop.ps1`로 컨테이너 Java를 내리고 `start.ps1 -IntelliJ`(DB·Python만 뜸) → `intellij-env.ps1`.
2. IntelliJ: `apps/backend`를 Gradle 프로젝트로 열고, Run Configuration → Spring Boot(또는 Application), main class `com.relayops.RelayOpsBackendApplication`, JDK 17, Environment variables 칸에서 `deploy\pc\intellij.env` 파일을 불러옴(EnvFile 플러그인이나 IntelliJ의 env 파일 불러오기). 직접 넣는 변수 이름: `SPRING_PROFILES_ACTIVE`, `RELAYOPS_DB_URL`, `RELAYOPS_DB_USERNAME`, `RELAYOPS_DB_PASSWORD`, `RELAYOPS_AI_BASE_URL`, `RELAYOPS_AI_SERVICE_TOKEN`, `RELAYOPS_CRM_SYNTHETIC_ACKNOWLEDGED`, `RELAYOPS_VISITOR_FAKE_CODE_VISIBLE`, `RELAYOPS_VISITOR_CODE_SECRET`, `RELAYOPS_AUTH_KEY_HASH_SECRET`, `RELAYOPS_F0_SEED_PASSWORD`, `RELAYOPS_F0_SEED_PASSWORD_SYNC`, `AI_PROVIDER`, `DDAIGA_SYNC_URL`, `DDAIGA_SYNC_SECRET`, `RELAYOPS_AUTH_TRUSTED_PROXIES`, `MANAGEMENT_SERVER_PORT`, `RELAYOPS_MANAGEMENT_EXPOSE`.
3. Java가 8080에서 뜬 뒤 `start.ps1 -IntelliJ`를 한 번 더 → 두 화면·입구가 `host.docker.internal:8080`으로 IntelliJ Java를 부름.
4. 돌아갈 때: IntelliJ Java를 끄고 `stop.ps1` → `start.ps1 -SkipBuild`.

`RELAYOPS_AUTH_TRUSTED_PROXIES`는 Docker 쪽 입구가 PC의 Java에 들어오는 주소여야 한다. Linux Docker에서는 `172.28.0.0/16`으로 확인했고, Docker Desktop(Windows)에서 들어오는 주소는 확인하지 못함 [미확인]. 로그인 실패 제한이 방문자별로 갈리지 않으면 Java 기록의 접속 주소를 보고 이 값을 맞춘다.

### 17-4. 터널과 Vercel 연결

```powershell
powershell -ExecutionPolicy Bypass -File .\deploy\pc\tunnel.ps1             # 발급 주소 https://….trycloudflare.com 출력
powershell -ExecutionPolicy Bypass -File .\deploy\pc\tunnel.ps1 -CopySecret # 입구 비밀값을 클립보드로(화면 표시 없음)
```

그다음은 코워크가 16장의 Vercel 설정 표대로 두 앱의 `RELAYOPS_BACKEND_URL`(발급 주소)·`RELAYOPS_EDGE_SECRET`(클립보드 값)·고객 앱 `NEXT_PUBLIC_VISITOR_ORGANIZATION_ID`(`start.ps1`이 출력한 번호)를 넣고 두 앱 모두 다시 배포한 뒤 16장의 외부 확인 순서를 따른다.

- 터널을 끄거나 PC를 재시작하면 주소가 바뀐다 → 두 앱 환경 변수 고치고 다시 배포.
- 터널은 18890만 잇는다. 18880·18881(로컬 화면)·DB·Python·관리 주소는 잇지 않는다. 성능은 터널로 재지 않는다.
- 쓰는 연결: 일반 HTTP 요청뿐(SSE·WebSocket 없음, 화면 코드 확인).
- 비밀값을 바꾸려면 `.env`의 `RELAYOPS_EDGE_SECRET`을 고치고 `start.ps1 -SkipBuild` → Vercel 두 앱 값도 같이 바꾸고 다시 배포.

### 17-5. 시연 DB 넘기기·받기

| 항목 | 내용 |
|---|---|
| 만드는 곳 | 원본(`relayops-s6-pgdata` 등 측정 볼륨)이 아닌 별도 작은 합성 DB(묶음 `relayops-demo`) |
| 넣은 자료 | 합성 회사 3곳·직원 11명, 회사 A 고객 2,000명(주문 2만여 건, 2024-10-28~2026-10-28), 대표 고객 1명의 상담 처리 기록, 하루 상태 계산·회복 평가 1회 |
| 덤프 전에 비운 것 | 로그인 세션·로그인 시도·방문자 세션·쓰지 않은 확인 토큰 |
| 덤프 | `pg_dump -Fc`를 컨테이너 안에서 만들고 `docker cp`로 꺼냄(PowerShell `>` 리다이렉트를 쓰지 않음: 바이너리 깨짐) |
| 함께 넘기는 것 | `relayops-demo.dump`, `manifest.json`(SHA-256·코드 SHA·PostgreSQL·Flyway 판·자료 기준 시각·규모·표별 행 수), `relayops-demo.dump.sha256` |
| 받는 쪽 | `restore-db.ps1`(위 17-2). 새 빈 볼륨에만 복원하고 기존 DB는 덮어쓰지 않음. 새 `.env` 비밀값·새 직원 비밀번호로 기동(옛 비밀번호는 401). 정책 색인은 기동 뒤 다시 만듦 |

### 17-6. 확인한 것과 못 한 것 (2026-10-29, 이 작업 환경 Linux Docker)

| 확인 | 결과 |
|---|---|
| 공개 경로 모의(`VERCEL=1`로 빌드한 두 화면 → 제한 입구 → Java, 실제 Vercel·터널 아님) | 16/16: 쿠키 Secure·HttpOnly·SameSite=Lax, `no-store`, 브라우저가 보낸 입구 머리글 덮어씀, 방문자 문의 201·직원 목록에 보임·직원 답장이 방문자에게 보임, CSRF 없는 쓰기 403, 대표 답장 403·CS 팀장 답장 200, 로그아웃 뒤 401, 방문자 A 실패 5회 뒤 429(위조 XFF·client-ip로도 429)·방문자 B 로그인 200, 로컬 HTTP의 위조 공개 표시는 Secure 없음 |
| 제한 입구 | 비밀값 없음·틀림 404, 맞아도 `/actuator/health` 404, API 401 |
| IntelliJ와 같은 구성(호스트 Java + 오버라이드) | 15/15, 기본 구성으로 되돌림 |
| 시연 DB 복원(새 빈 볼륨·새 비밀값) | 체크섬 일치, `pg_restore` 성공, Flyway 59, 표 9개 행 수가 원본과 같음, 옛 비밀번호 401·새 비밀번호 로그인·타임라인 유지·새 쓰기·방문자 201·정책 색인 재생성 8/8, 내렸다 올려도 자료 유지 |
| PowerShell 스크립트 | **실행하지 못함**(이 환경에 PowerShell 없음). 내용 검토만. 첫 실행 결과를 사용자가 확인 |
| 실제 Vercel·Quick Tunnel | **확인하지 못함**(코워크 담당) |

### 17-7. 뛰다가 아메리카노 실제 문의 연결 켜기 (2026-12-26, 운영자 결정, 설계서 2부 10장)

러닝화 사이트 "뛰다가 아메리카노"는 정의 밖 고객사라 사람 전용으로만 잇는다. Java가 3분마다 사이트에서 문의를 가져와 사람 전용 상담으로 넣고, 상담사의 공개 답과 분류 기록을 사이트로 돌려보낸다. 이 고객사에는 자동 메시지가 하나도 나가지 않고, AI는 로컬 분류기의 유형 제안만 기록한다. 연결은 PC로 나가는 요청뿐이라 터널·입구는 바꾸지 않는다.

켜는 순서(PowerShell, 저장소 루트):

1. 사이트 쪽: 사이트 서버에 `CONTACT_SYNC_SECRET`을 넣고 다시 배포한다(사이트 저장소 작업, 이 저장소 밖).
2. 이 PC에서 이 기능이 든 코드를 받고 `start.ps1`을 한 번 돌려 `.env`를 만든다. `.env`의 `RELAYOPS_F0_SEED_PASSWORD`가 저장소 기본값이면 Java가 연결을 시작하지 않는다(`start.ps1`이 만든 무작위 값이면 됨).
3. `notepad .\deploy\synthetic\.env`로 두 줄을 더한다(명령 기록에 남지 않게 편집기로). 값은 화면·저장소·대화에 붙이지 않는다.
   - `DDAIGA_SYNC_URL=https://<사이트 주소>` (끝의 `/`는 없어도 됨)
   - `DDAIGA_SYNC_SECRET=<사이트의 CONTACT_SYNC_SECRET과 같은 값>`
4. `powershell -ExecutionPolicy Bypass -File .\deploy\pc\start.ps1` (코드가 바뀌었으므로 처음은 빌드 포함). 끝 줄에 "뛰다가 아메리카노 연결: 켜짐"이 보이면 된다. 두 값이 다 있으면 스크립트가 `deploy/compose.ddaiga.yaml`을 스스로 더해 Java 하나에만 바깥으로 나가는 길을 붙인다. `docker compose`를 손으로 부르면 이 파일이 빠져 가져오기가 계속 `RETRY_TRANSPORT`가 되므로 스크립트로 띄운다.
5. 실제 문의를 볼 직원 소속을 넣는다(자동으로 넣지 않음). 이 계정 비밀번호를 아는 사람은 실제 문의를 읽을 수 있으므로 공개 시연에 나눠 준 계정이면 쓰지 않는다.

```powershell
docker exec relayops-synthetic-postgres-1 psql -U relayops -d relayops -c "INSERT INTO organization_members(organization_id, user_id, role) SELECT h.organization_id, u.id, 'MANAGER' FROM human_only_tenants h JOIN users u ON u.email_normalized = '<직원 이메일>' WHERE h.tenant_key = 'ddaiga-americano' ON CONFLICT DO NOTHING"
```

6. 3~4분 뒤 확인: 직원 화면에서 회사 "뛰다가 아메리카노"를 고르면 가져온 문의가 사람 전용 상담으로 보인다. 연결 이력은 아래로 본다(글 내용 없음).

```powershell
docker exec relayops-synthetic-postgres-1 psql -U relayops -d relayops -c "SELECT direction, result_code, count(*), max(created_at) FROM ddaiga_sync_log GROUP BY 1, 2 ORDER BY 4 DESC"
```

7. 측정: `Get-Content .\tools\ddaiga\metrics.sql | docker exec -i relayops-synthetic-postgres-1 psql -U relayops -d relayops` (가져온 문의, 첫 답까지 시간, 유형 제안 분포와 넘김 비율, 돌려보내기 성공률·재시도, 멈춤 뒤 몰려 들어온 문의).

멈춤과 풀기: 사이트가 401을 주면 두 방향, 400·404(가져오기)나 응답 모양이 약속과 다르면 가져오기를 멈추고 Java 기록에 남긴다. 답·분류 하나가 400·404를 받으면 그 항목만 멈춘다. 원인(비밀값·주소·사이트 쪽 오류)을 고친 뒤 사람이 푼다.

```powershell
docker exec relayops-synthetic-postgres-1 psql -U relayops -d relayops -c "UPDATE ddaiga_sync_state SET inbound_halted_reason = NULL, outbound_halted_reason = NULL, halted_at = NULL"
docker exec relayops-synthetic-postgres-1 psql -U relayops -d relayops -c "UPDATE ddaiga_outbound_replies SET stopped_reason = NULL, failed_attempts = 0, next_attempt_at = now() WHERE stopped_reason LIKE 'HTTP_%'; UPDATE ddaiga_outbound_labels SET stopped_reason = NULL, failed_attempts = 0, next_attempt_at = now() WHERE stopped_reason LIKE 'HTTP_%'"
```

끄기: `.env`에서 두 줄을 지우고 `start.ps1 -SkipBuild`. 받은 문의·상담·이력은 그대로 남는다.

실제 문의 보호:

| 항목 | 방법 |
|---|---|
| 백업 | `powershell -ExecutionPolicy Bypass -File .\deploy\pc\backup-db.ps1` → 저장소 밖 `%USERPROFILE%\RelayOps-backups\relayops-<시각>.dump`와 SHA-256. 복원은 `restore-db.ps1 -DumpPath <파일> -Sha256 <값>`(새 빈 볼륨에만) |
| 초기화 | `reset.ps1`과 `local-repro.sh reset`은 실제 문의가 있으면 멈추고, 백업을 먼저 만든 뒤 두 번째 문구를 받아야 지운다 |
| 지우기 | 이 고객사 자료를 지우는 보관·정리 작업은 만들지 않았다(운영자 결정: 지우지 않음) |
| 원문 | 문의 원문은 DB의 상담 메시지에만 있다. 연결 이력·Java 기록에는 번호·건수·결과 코드만. 백업 파일을 저장소 폴더에 두지 않는다 |
| 바깥 AI | 이 묶음의 Python은 `AI_PROVIDER: local` 고정이고 Java도 같은 값을 받는다. 누가 바깥 공급자로 바꾸면 Java가 이 고객사 글의 고객 의견·요약·초안 분석을 건너뛰고 이력에 `AI_SKIP`을 남긴다 |

확인한 것과 못 한 것(2026-12-26, 이 작업 환경 Linux):

| 확인 | 결과 |
|---|---|
| Java 통합 시험(가짜 사이트 서버, 실제 PostgreSQL) | `DdaigaSyncIntegrationTest` 통과: 같은 항목 두 번, 순서, 연결 거부·시간 초과·503 뒤 재시도, 401·400·404·응답 모양 틀림 멈춤, 답 고침·지움·종료, 분류 한 번, 자동 메시지 0건, 바깥 AI 설정에서 글이 나가지 않음, 주소 없음·기본 비밀번호면 꺼짐, 자기 스레드 타이머로 돎(스프링 예약 기능 없이), 측정 SQL이 지금 스키마에서 돎. `DdaigaDisabledByDefaultTest`: 주소가 없으면 워커 빈이 없고 받은 문의·이력 0 |
| Compose·스크립트 구성 | CI "배포 구성 검사" 단계를 이 작업 환경에서 그대로 돌려 통과(합성·운영 Compose 구성, 합성 데모 설정, 관측 구성, 스크립트 문법) |
| `local-repro.sh reset` 보호 | 지어낸 행 1건을 넣은 임시 DB에서: 멈춤·저장소 밖 백업(`pg_restore --list` 확인)·틀린 두 번째 문구면 볼륨 유지, 저장소 안 백업 위치 거부, 행이 없으면 원래 문구만 받음 |
| PowerShell 스크립트(`reset.ps1`·`backup-db.ps1`·`start.ps1`·`intellij-env.ps1`) | PowerShell 7 구문 분석 오류 0. **Windows에서 실행하지 못함** |
| 실제 사이트 연결 | **하지 않음**(운영자 PC에서 위 순서로) |

사이트 코드와 맞물려 돌리기(2026-12-28 더함): 사이트의 실제 코드와 이 묶음을 한 컴퓨터에서 이어 한 바퀴 돌린다. 실제 Supabase·Vercel 값과 실제 문의는 쓰지 않는다. CI에는 넣지 않는다.

```powershell
node tools/ddaiga/e2e/run.mjs
```

평소 묶음과 따로 이름 붙인 묶음(`relayops-ddaiga-e2e`)·볼륨·이미지·환경 파일로 돌고 끝나면 그것만 지운다. 포트와 네트워크 주소가 겹쳐서 평소 묶음이 떠 있으면 시작하지 않으니 `stop.ps1`로 먼저 내린다(자료는 남음). 선택은 파일 맨 위 주석에 있다.

| 확인(2026-12-28, 이 작업 환경 Linux, PowerShell 7) | 결과 |
|---|---|
| 맞물려 한 바퀴 | 사이트 `94c85d0`과 16걸음 통과. 그중 답 고치기·지우기는 직원 주소가 403이라 DB에 같은 변경을 넣어 사이트까지 가는 길만 봄 |
| `start.ps1 -SkipBuild` | 실제 Docker에서 끝까지 돎. 이미지 빌드 부분(`gradlew.bat`)과 Windows PowerShell 5.1은 **실행하지 못함** |
| 이때 찾아 고친 것 | ① PC 묶음의 Java가 바깥에 닿지 못함 ② `http` 주소의 사이트가 Java의 요청을 끊음(HTTP/2 업그레이드 머리글) ③ PC 스크립트가 `up -d`의 `-d`와 `down -v`의 `-v`를 삼킴(앞에서 멈춰 섬, 볼륨이 남음) |

## 18. Kubernetes 확장(kind, 2026-10-29, 포트폴리오용 분산 실행 검증)

구성과 이유는 설계서 6부 3장 "Kubernetes 확장 배치 계약", 파일은 `deploy/k8s/`. 기존 Compose(16·17장)와 따로 돈다: DB 사본·포트(입구 127.0.0.1:18892)·볼륨이 다르다. 두 환경을 동시에 켜도 되지만 같은 DB를 쓰지 않는다.

두 실행 방식은 함께 남긴다. 공개 시연의 기본은 PC·터널(17장)이고, Kubernetes는 분산 실행(복제본·작업자 분리·장애 복구·무중단 배포·자동 확장)을 보이는 별도 환경이다.

| 항목 | PC·터널(17장, 기본) | Kubernetes(이 장) |
|---|---|---|
| 셸 | Windows PowerShell | WSL2 Ubuntu bash |
| 시작 | `powershell -ExecutionPolicy Bypass -File .\deploy\pc\start.ps1`(다시 켤 때 `-SkipBuild`) | `bash deploy/k8s/scripts/start.sh`(처음은 18-2) |
| 멈춤 | `stop.ps1` | `bash deploy/k8s/scripts/stop.sh` |
| 입구(터널이 잇는 곳) | `127.0.0.1:18890` | `127.0.0.1:18892` |
| 로컬 화면 | `127.0.0.1:18880`(직원)·`18881`(고객) | 없음(Vercel 화면만) |
| 실행 | Compose 한 벌: Java 1개가 화면 요청과 긴 작업을 함께 처리 | Java API 2개 + 작업자(긴 작업 전담), 입구 2개, Python 1개 |
| 비밀값 파일 | `deploy\synthetic\.env` | `deploy/k8s/.env` |
| DB | Docker 볼륨(`relayops-synthetic` 묶음) | `relayops-k8s-postgres` 컨테이너 볼륨(별도 사본) |
| 시연 DB 복원 | `restore-db.ps1 -DumpPath … -Sha256 …` | `db.sh restore <덤프> <sha256>` |
| 초기화(지움) | `reset.ps1`(확인 문구) | `destroy.sh`(확인 문구, DB는 `--with-db`와 두 번째 확인) |

Vercel은 한 번에 한 입구만 가리킨다. 두 환경의 `RELAYOPS_EDGE_SECRET`은 따로 만들어지므로, 입구를 바꿀 때는 `RELAYOPS_BACKEND_URL`과 `RELAYOPS_EDGE_SECRET`을 함께 바꾸고 두 앱을 다시 배포한다.

### 18-1. 준비물

- Windows: Docker Desktop(WSL2 엔진). **명령은 WSL2 Ubuntu 셸에서** 저장소 폴더로 실행한다(kind·kubectl·bash 스크립트). Docker Desktop 설정 → Resources에서 WSL에 CPU 4개·메모리 10GB 이상, 디스크 여유 15GB 이상 권장(검증 환경: CPU 4·메모리 15GB에서 클러스터+앱+관측 실행).
- Docker Desktop의 Kubernetes 기능은 켜지 않는다(kind가 따로 만듦).
- `cluster-up.sh`는 kind보다 먼저 `kind` Docker 네트워크를 겹치지 않는 IPv4 대역(172.30.0.0/16부터 내려가며)으로 만든다. DB 컨테이너가 이 네트워크의 고정 주소를 쓰는데, kind가 직접 만든 네트워크는 Docker 판에 따라 대역이 자동 할당이라 고정 주소를 거절한다. 이미 `kind` 네트워크가 있으면 건드리지 않는다.
- 도구: `bash deploy/k8s/scripts/install-tools.sh`(kind v0.27.0·kubectl v1.32.2, SHA-256 확인 뒤 `~/.local/bin`에 설치). Java 17(이미지용 jar 빌드), Node 22(점검 스크립트).

### 18-2. 처음 한 번

```bash
git fetch origin feature/k8s-runtime && git switch feature/k8s-runtime   # 처음이면 git switch -c feature/k8s-runtime --track origin/feature/k8s-runtime
bash deploy/k8s/scripts/install-tools.sh && export PATH="$HOME/.local/bin:$PATH"
bash deploy/k8s/scripts/cluster-up.sh             # kind 3노드 + NetworkPolicy 강제 + metrics-server
bash deploy/k8s/scripts/secrets.sh                # deploy/k8s/.env(저장소 제외)에 비밀값 생성 → Secret
bash deploy/k8s/scripts/db.sh restore <relayops-demo.dump 경로> <sha256>   # 받은 시연 DB를 새 빈 볼륨에만(없으면 db.sh up = 빈 DB)
TAG=k8s-$(git rev-parse --short HEAD)
bash deploy/k8s/scripts/images.sh "$TAG"          # jar·이미지 빌드 → 노드에 적재(레지스트리 없음)
bash deploy/k8s/scripts/deploy.sh "$TAG"          # 마이그레이션 게이트 → 적용 → rollout·입구 확인 → 실패 시 복귀
bash deploy/k8s/scripts/verify-network-policy.sh  # 차단·허용을 실제 호출로
EDGE=$(grep ^RELAYOPS_EDGE_SECRET= deploy/k8s/.env | cut -d= -f2) F0_PASSWORD=$(grep ^RELAYOPS_F0_SEED_PASSWORD= deploy/k8s/.env | cut -d= -f2) node deploy/k8s/tests/smoke.mjs
```

- 시연 DB를 복원했으면 시스템 운영 관리자로 정책 색인을 한 번 다시 만든다(17장과 같음).
- 검증 환경처럼 CAP_SYS_RESOURCE가 없는 Docker에서만 `RELAYOPS_KIND_NO_NEGATIVE_OOM=1 bash deploy/k8s/scripts/cluster-up.sh`(시스템 Pod의 음수 OOM 점수를 0으로 바꾸는 runc 감싸개). Docker Desktop에서는 쓰지 않는다.
- `registry.k8s.io`가 막힌 곳은 metrics-server 이미지를 같은 이름으로 미리 받아 둔다(검증 환경은 Rancher 미러를 같은 이름으로 태그).
- `cluster-up.sh` 끝에 "metrics API 준비 안 됨"이 나오면 HPA가 CPU를 읽지 못한다. 검증 환경에서는 처음 만든 클러스터에서 API 서버의 집계 확인이 403으로 계속 실패했고(metrics-server에는 요청이 닿지 않음), 컨트롤 플레인의 API 서버 컨테이너를 한 번 재시작해 해소했다(`docker exec relayops-control-plane sh -c 'crictl stop $(crictl ps -q --name kube-apiserver)'`, kubelet이 다시 띄움). 원인은 확인하지 못함 [미확인].

### 18-3. 일상 명령

| 하려는 것 | 명령 | 자료 |
|---|---|---|
| 새 판 배포 | `bash deploy/k8s/scripts/images.sh <태그> && bash deploy/k8s/scripts/deploy.sh <태그>` | 유지 |
| Python만 다른 판 | `AI_TAG=<태그> bash deploy/k8s/scripts/deploy.sh <Java 태그>` | 유지 |
| 관측 켜기·끄기 | `bash deploy/k8s/scripts/obs.sh up` / `down`. Grafana `http://127.0.0.1:13300`(admin, 비밀번호는 `deploy/k8s/.env`의 `OBS_GRAFANA_ADMIN_PASSWORD`). Docker Hub 요청 제한이 걸리면 `OBS_REGISTRY=mirror.gcr.io/` | 유지 |
| 멈춤(자료 보존) | `bash deploy/k8s/scripts/stop.sh` → 노드·DB·관측 컨테이너만 멈춤 | PVC·DB 볼륨·관측 볼륨 유지 |
| 다시 켬 | `bash deploy/k8s/scripts/start.sh` | 같은 자료 |
| 터널(Vercel 연결) | `cloudflared tunnel --no-autoupdate --url http://127.0.0.1:18892` → 발급 주소를 Vercel 두 앱 `RELAYOPS_BACKEND_URL`에, `RELAYOPS_EDGE_SECRET`은 `deploy/k8s/.env` 값(17-4와 같은 절차) | — |
| 명시적 제거 | `bash deploy/k8s/scripts/destroy.sh`(확인 문구 `DELETE-RELAYOPS-K8S`, 클러스터·PVC만) / `--with-db`(두 번째 확인 문구, DB 볼륨까지) | 지움 |

잘못된 대상 방지: 모든 스크립트는 kube-context `kind-relayops`이고 API 서버가 127.0.0.1일 때만 적용하며, 이름공간은 `relayops` 하나다. 일반 멈춤·재시작은 볼륨을 지우지 않는다.

### 18-4. 배포·복귀 규칙

1. 노드에 이미지가 있는지 → 2. 마이그레이션 Job(같은 이미지, `RELAYOPS_MIGRATE_ONLY=true`)이 실패하면 앱은 그대로 두고 멈춤 → 3. 적용 → 4. ai·worker·api·gateway rollout과 입구 확인(비밀값 없음 404·있음 401) → 5. 실패하면: 이번 마이그레이션이 스키마 판을 올리지 않았을 때만 api·worker를 이전 ReplicaSet으로 되돌림. 판을 올렸으면 되돌리지 않고 멈춤(옛 코드와 새 스키마의 호환은 사람이 판단).

Deployment의 진행 실패 감지(progressDeadlineSeconds)는 자동 복귀가 아니다. 복귀는 이 스크립트가 판단해 명시적으로 한다.

GitHub Actions는 임시 kind에서 같은 스크립트로 통합 점검만 한다(필수 작업 "Kubernetes(kind) 통합 점검"). GitHub가 사용자 PC 클러스터에 배포하지는 않는다(self-hosted runner 없음).

### 18-5. 실측 결과 (2026-10-29, 이 작업 환경의 kind, 사용자 PC·Vercel 아님)

환경: kind 3노드(컨트롤 플레인 1·워커 2), Docker 29.9.2, 호스트 CPU 4·메모리 15.7GiB, 이미지 `k8s-49bb96f`(Java)·작업자 설정 615f965·노드 분산 8741d65. 시험 도구와 원 출력은 작업 공간 증거 폴더(저장소 밖). 같은 PC에서 부하를 냈으므로 처리량은 이 환경의 값이다.

| 항목 | 결과 | 판정 |
|---|---|---|
| K01 여러 API Pod·공유 세션 | API 2개가 다른 노드, 6직책 120회 같은 결과, 두 Pod가 60·60건 처리, Pod 삭제 중 같은 세션 60건 실패 0, 권한·회사 경계 그대로 | 통과 |
| K02 보안·정책 | 로그인 제한이 Pod를 넘어 공유(동시 8회 중 429 3건), 주소 위조 무시, CSRF·입구 비밀값·옛 머리글 차단, NetworkPolicy 허용·차단 12/12. 세션 쿠키 Secure는 forward-headers 고침(f72cd0b) 뒤 smoke 9/9 | 통과 |
| K03 작업자 장애·중복 방지 | 작업자 2개, 정정 21일: 기준 136초 → 얼림 → 실행권 만료 → 이어 가기 202 → 다른 작업자가 인수해 성공, 강제 종료도 같음. 날짜별 결과 해시·행 수·입력 경계 = 기준, 옛 실행자 쓰기 0, 중복 실행 행 0, 발송 0. 찾아 고친 결함 2개(잡기 잠금 49bb96f, 작업자 세션 쉬는 트랜잭션 120초 615f965). 시험 판정식 결함 3건은 기록으로 다시 판정 | 통과 |
| K04 Pod·노드 장애 | Pod 삭제: 14,213건 오류 0, 대체 준비 27초. 노드 비우기: 8,209건 중 연결 오류 8(0.1%). 노드 갑작스러운 중단: 72,777건 중 오류 8(0.01%), NotReady 감지 42초. 고치기 전(한 노드에 몰림) 같은 시험은 오류 85.7% → 분산 규칙 고침(8741d65) | 통과 |
| K05 무중단 배포·복귀 | 새 판 배포 중 오류 0(32,459·36,378건), 준비 실패 이미지 자동 복귀. 분산 변경 뒤 순차 재시작 다시: 32,797건 중 연결 오류 4(0.01%, 입구 교체 순간), 84초 | 통과 |
| K06 복제 비교 | 같은 요청 섞음 초당 40·120건에서 API 1개(상한 1코어)·2개(각 1코어)·1개(2코어) 모두 실패 0, p95 14~20ms. 이 요청률에서는 API 1개도 포화되지 않아(약 0.35코어) 복제 효과는 드러나지 않음. 세션 8개를 VU가 나눠 씀 | 측정함(포화 전 구간만) |
| K07 자동 확장 | 초당 150건 부하에서 46초 뒤 2→3, 부하 뒤 2로 돌아감(두 번 확인). 확장 중 부하 쪽은 초당 57.5건·p99 60초·실패 3%로 정체, 같은 부하를 확장 없이 걸면 실패 0·p95 24ms. 정체 중 API 요청 스레드·DB는 한가했고 새 Pod로의 연결은 준비 전에 이미 열림. 원인 확인 못 함 | 확장 동작 통과, 확장 중 처리량 **미해결** |
| K08 관측 | Pod·노드 이름표 지표, Pod별 요청률·CPU, Loki Pod별 로그, 넘겨 받은 실행을 잡은 작업자 로그, Zipkin 추적(Pod 주소), 작업자 수집 끊김 알림 발화 100초·해소 60초 | 통과 |

시험 중 무효로 버린 회차와 이유: K03 1·2회차(신호를 잘못된 프로세스에 보냄), K03 3·4회차(위 결함 두 개 발견), K06·K07 1회차(부하 도구의 동시 로그인이 429에 걸림, metrics API가 처음부터 동작하지 않음 — 18-2), K07 2회차(VU 150개가 세션 8개를 공유해 세션 행 잠금).
