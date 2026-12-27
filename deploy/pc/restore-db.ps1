# 시연 DB 복원: 받은 relayops-demo.dump를 SHA-256으로 확인한 뒤 새 빈 DB 볼륨에만 복원한다. 기존 DB가 있으면 덮어쓰지 않고 멈춘다.
#   .\deploy\pc\restore-db.ps1 -DumpPath 'C:\받은 파일\relayops-demo.dump' -Sha256 881d9f3b...(manifest.json의 값)
param([Parameter(Mandatory = $true)][string]$DumpPath, [Parameter(Mandatory = $true)][string]$Sha256)
. "$PSScriptRoot\common.ps1"
if ($script:Project -ne 'relayops-synthetic') { throw '이 스크립트는 평소 묶음(relayops-synthetic)에만 씁니다. RELAYOPS_PC_PROJECT 를 비우고 다시 실행하세요.' }
$full = (Resolve-Path -LiteralPath $DumpPath).Path
$actual = (Get-FileHash -LiteralPath $full -Algorithm SHA256).Hash
if ($actual -ine $Sha256) { throw "SHA-256 불일치(받은 파일 $actual). 파일을 다시 받으세요." }
Write-Host "SHA-256 일치: $actual"
$existing = @(& docker volume ls -q --filter 'name=relayops-synthetic_synthetic-pgdata')
if ($existing.Count -gt 0) {
    throw '이미 relayops-synthetic DB 볼륨이 있어 덮어쓰지 않습니다. 지금 자료가 필요 없으면 reset.ps1(확인 문구)로 지운 뒤 다시 실행하세요.'
}
Initialize-EnvFile
Invoke-Compose up -d postgres
$deadline = (Get-Date).AddSeconds(120)
do { Start-Sleep -Seconds 2; & docker exec relayops-synthetic-postgres-1 pg_isready -U relayops -d relayops 2>$null | Out-Null } while ($LASTEXITCODE -ne 0 -and (Get-Date) -lt $deadline)
Start-Sleep -Seconds 3
$tables = (& docker exec relayops-synthetic-postgres-1 psql -U relayops -d relayops -Atc "SELECT count(*) FROM pg_tables WHERE schemaname = 'public'" | Out-String).Trim()
if ($tables -ne '0') { throw "새 DB가 비어 있지 않음(표 $tables 개). 복원하지 않습니다." }
# 바이너리는 파이프·리다이렉트(>) 대신 docker cp로 옮긴다
& docker cp $full 'relayops-synthetic-postgres-1:/tmp/relayops-demo.dump'
if ($LASTEXITCODE -ne 0) { throw 'docker cp 실패' }
& docker exec relayops-synthetic-postgres-1 pg_restore -U relayops -d relayops --no-owner --exit-on-error /tmp/relayops-demo.dump
if ($LASTEXITCODE -ne 0) { throw 'pg_restore 실패' }
& docker exec relayops-synthetic-postgres-1 rm -f /tmp/relayops-demo.dump | Out-Null
$flyway = (& docker exec relayops-synthetic-postgres-1 psql -U relayops -d relayops -Atc "SELECT count(*) || ' / ' || max(version::int) FROM flyway_schema_history" | Out-String).Trim()
$customers = (& docker exec relayops-synthetic-postgres-1 psql -U relayops -d relayops -Atc "SELECT count(*) FROM customers" | Out-String).Trim()
Write-Host "복원함: Flyway 기록/최고 판 $flyway, 고객 $customers 명. 이제 .\deploy\pc\start.ps1 을 실행하세요(새 비밀값·새 직원 비밀번호로 기동)."
Write-Host '정책 색인은 DB에 없으므로 기동 뒤 시스템 운영 관리자로 설정 화면의 정책 색인 다시 만들기를 한 번 누르세요.'
