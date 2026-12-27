# 초기화: relayops-synthetic 묶음의 DB·정책 색인 볼륨을 지운다. 되돌릴 수 없으므로 확인 문구를 직접 입력해야 진행한다.
# 실제 고객사(뛰다가 아메리카노) 문의가 DB에 있으면 먼저 멈추고 건수를 보인 뒤, 저장소 밖으로 백업을 만들고(실패하면 중단)
# 따로 정한 두 번째 문구까지 입력해야 지운다(설계서 2부 10장 "실제 문의 보호", 배포 문서 17장). 확인하지 못하면 지우지 않는다.
. "$PSScriptRoot\common.ps1"
if ($script:Project -ne 'relayops-synthetic') { throw '이 스크립트는 평소 묶음(relayops-synthetic)에만 씁니다. RELAYOPS_PC_PROJECT 를 비우고 다시 실행하세요.' }
. "$PSScriptRoot\backup-db.ps1"

$volume = @(& docker volume ls -q --filter 'name=relayops-synthetic_synthetic-pgdata')
if ($volume.Count -gt 0) {
    $running = @(& docker ps -q --filter 'name=relayops-synthetic-postgres-1')
    if ($running.Count -eq 0) { Initialize-EnvFile; Invoke-Compose up -d postgres }
    $deadline = (Get-Date).AddSeconds(120)
    do { Start-Sleep -Seconds 2; & docker exec relayops-synthetic-postgres-1 pg_isready -U relayops -d relayops 2>$null | Out-Null } while ($LASTEXITCODE -ne 0 -and (Get-Date) -lt $deadline)
    $count = (& docker exec relayops-synthetic-postgres-1 psql -U relayops -d relayops -Atc "SELECT CASE WHEN to_regclass('public.ddaiga_inbound_items') IS NULL THEN 0 ELSE (SELECT count(*) FROM ddaiga_inbound_items) END" 2>$null | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or $count -notmatch '^\d+$') {
        Write-Host '실제 고객사 문의가 있는지 확인하지 못해 지우지 않습니다. DB를 띄워 다시 실행하거나, 배포 문서 17장의 수동 백업 뒤 직접 판단하세요.'
        exit 1
    }
    if ([int]$count -gt 0) {
        Write-Host "멈춤: 이 DB에 뛰다가 아메리카노 실제 문의가 $count 건 있습니다. 지우면 되돌릴 수 없습니다."
        Write-Host '먼저 저장소 밖으로 백업합니다.'
        try {
            $backup = Invoke-RelayOpsBackup (Join-Path $HOME 'RelayOps-backups')
        } catch {
            Write-Host "백업 실패로 초기화를 중단합니다: $($_.Exception.Message)"
            exit 1
        }
        $real = Read-Host "백업 위치: $backup. 그래도 실제 문의까지 지우려면 DELETE-REAL-DDAIGA-INQUIRIES 입력"
        if ($real -cne 'DELETE-REAL-DDAIGA-INQUIRIES') { Write-Host '취소(아무것도 지우지 않음)'; exit 1 }
    }
}

$answer = Read-Host 'relayops-synthetic 묶음의 DB·정책 색인 볼륨을 지웁니다(되돌릴 수 없음). 진행하려면 RESET-RELAYOPS-SYNTHETIC 입력'
if ($answer -cne 'RESET-RELAYOPS-SYNTHETIC') { Write-Host '취소'; exit 1 }
Invoke-Compose down -v
Write-Host '초기화함. 다른 DB·볼륨은 건드리지 않았습니다.'
