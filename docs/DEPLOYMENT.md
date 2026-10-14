# RelayOps 데모 서버 배포 운영 문서

비공개 데모 서버를 준비·배포·되돌리는 절차다. 왜 이 구성을 골랐는지와 측정 결과는 [DECISIONS](DECISIONS.md) ADR-050을 따른다. 이 서버는 기본 인증 뒤의 검토자용이며 공개 배포 Gate(REQUIREMENTS NFR-005) 통과가 아니다.

## 1. 구성

```text
GitHub push(main)
  └─ CI (.github/workflows/ci.yml): Java 테스트·jar │ Python 테스트 │ web·customer 타입 검사·빌드 │ Node 참조 회귀·docs:check
       └─ 성공 시 Deploy (.github/workflows/deploy.yml)
            ├─ 이미지 4개(ai·backend·web·customer) 빌드 → GHCR (태그: 커밋 SHA 7자리, latest)
            └─ SSH → 서버 ~/relayops/deploy.sh <TAG> → 상태 확인 → 실패 시 직전 TAG로 되돌림

EC2 1대 (Docker Compose, deploy/compose.prod.yaml)
  인터넷 → Caddy :443 (자동 HTTPS·기본 인증) → web:3000 → backend:8080 → postgres:5432
  인터넷 → Caddy :8081 (기본 인증) → customer:3001 (고객 화면 앱, ADR-055) → backend:8080
                                                          └→ ai:8000 (Local Baseline)
```

외부에 열리는 포트는 Caddy의 80·443과 고객 화면 앱용 8081뿐이다. backend·ai·PostgreSQL은 Compose 내부 네트워크에서만 접근한다.

## 2. 서버 만들기 (AWS 콘솔, 한 번)

| 항목 | 값 |
|---|---|
| OS | Ubuntu 24.04 LTS |
| 메모리 | 2GB 이상. 대기 메모리 합계 약 434MiB(ADR-050 측정)에 Java 힙 증가·OS 여유를 더한 값. 준비 스크립트가 2GB 스왑을 추가한다 |
| 디스크 | 20GB 이상. 서버 이미지 6개(빌드 4개 + postgres·caddy)와 이전 버전 보관분. 약 2.3GB는 고객 화면 앱(ADR-055) 추가 전 5개 기준 측정값이며 6개 크기는 아직 재지 않았다 |
| 보안 그룹 | 22(SSH), 80, 443, 8081(고객 화면 앱) |
| 키 | 새 키 페어(.pem). 채팅·저장소에 붙여 넣지 않는다 |

요금·무료 사용 조건은 계정과 시점에 따라 다르므로 AWS 콘솔에서 확인한다. SSH 22번을 "내 IP"로만 열면 GitHub Actions가 접속하지 못한다. 키 인증만 허용되는 기본 설정을 유지하고 22번은 전체에 연다.

서버에 직접 접속할 필요는 없다. 첫 배포 때 CD가 Docker가 없는 것을 보고 `deploy/server-setup.sh`(Docker·Compose 설치, 스왑, 배포 폴더)를 실행하고, `.env`가 없으면 `deploy/bootstrap-env.sh`로 만든다.

## 3. 서버 비밀값 (`~/relayops/.env`)

첫 배포 때 자동으로 만들어지고 이후 배포는 건드리지 않는다. 저장소에는 `deploy/.env.example`만 있다.

| 값 | 만드는 방법 |
|---|---|
| `RELAYOPS_DB_PASSWORD` | 서버에서 임의 생성(48자리 16진수). 밖으로 나가지 않는다 |
| `BASIC_AUTH_HASH` | 저장소 비밀값 `DEMO_PASSWORD`를 SSH 표준 입력으로 받아 Caddy가 해시. 원문은 서버에 저장하지 않는다 |
| `SITE_ADDRESS` | `EC2_HOST`가 IP면 `3-35-1-2.sslip.io` 형식, 도메인이면 그대로 |
| 파일 권한 | 600 |

비밀번호를 바꾸려면 `DEMO_PASSWORD`를 고치고 서버의 `.env`를 지운 뒤 다시 배포한다. 이때 DB 비밀번호도 새로 만들어지므로 `docker volume rm relayops_pgdata`로 데모 DB도 함께 지운다(시드로 다시 생성됨).

직접 만들 때는 `.env.example`을 복사하고 `docker run --rm caddy:2-alpine caddy hash-password --plaintext '비밀번호'` 결과를 작은따옴표로 감싸 넣는다.

## 4. GitHub 설정

저장소 → Settings → Secrets and variables → Actions → New repository secret.

| 이름 | 값 |
|---|---|
| `EC2_HOST` | 공인 IP |
| `EC2_SSH_KEY` | `.pem` 파일 전체 내용(메모장으로 열어 복사) |
| `DEMO_PASSWORD` | 검토자에게 줄 비밀번호 |
| `EC2_USER` | 선택. 생략하면 `ubuntu` |

이미지는 GHCR 비공개 패키지로 올라간다. 서버는 배포 작업마다 그 작업의 임시 토큰으로 로그인해 이미지를 받고 바로 로그아웃하므로 서버에 GitHub 토큰을 저장하지 않는다. `EC2_HOST`·`EC2_SSH_KEY`가 없으면 Deploy는 이미지 푸시까지만 하고 서버 배포를 건너뛴다.

## 5. 배포

| 방법 | 절차 |
|---|---|
| 자동 | `main`에 push → CI 통과 → Deploy가 이어서 실행 |
| 수동(Actions) | Actions → Deploy → Run workflow |
| 수동(서버) | `cd ~/relayops && ./deploy.sh <TAG>`. 먼저 `read:packages` 권한 토큰으로 `docker login ghcr.io`, 끝나면 `docker logout ghcr.io` |

`deploy.sh`는 ai·backend·web·customer가 모두 healthy가 되면 성공으로 끝난다. Docker가 unhealthy로 판정하거나 4분 안에 준비되지 않으면 직전 TAG로 되돌리고 실패 코드로 끝나 Actions에 실패로 표시된다. 이력은 서버의 `~/relayops/deploy-history.log`에 남는다.

정상 배포에도 약 13초 동안 502가 난다(ADR-050 측정). 시연 직전에는 배포하지 않는다.

## 6. 되돌리기

```bash
cd ~/relayops
tail deploy-history.log          # 이전 성공 TAG 확인
SKIP_PULL=1 ./deploy.sh <이전TAG>  # 서버에 이미지가 남아 있으면 받기 생략
```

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

```bash
cd apps/backend && ./gradlew bootJar && cd ../../deploy
cp .env.example .env    # 값을 채우고 TAG=local
docker compose -f compose.prod.yaml --env-file .env build   # image 이름(TAG 포함)으로 태그된다
docker compose -f compose.prod.yaml --env-file .env up -d
```

`SITE_ADDRESS`를 비우면 `http://localhost`(HTTP)로 열린다.
