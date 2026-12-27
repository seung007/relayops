# DB 백업(restore-db.ps1의 짝, 배포 문서 17장): 실행 중인 relayops-synthetic 묶음의 DB를 pg_dump 사용자 지정 형식(-Fc)으로 저장소 밖 폴더에 남긴다.
# 실제 고객사(뛰다가 아메리카노) 문의 원문이 들어 있을 수 있으므로 기본 저장 위치는 저장소 밖(사용자 폴더)이다. 저장소 안으로 옮기지 않는다.
#   .\deploy\pc\backup-db.ps1                      # %USERPROFILE%\RelayOps-backups\relayops-<시각>.dump
#   .\deploy\pc\backup-db.ps1 -OutDir 'D:\백업'
# 끝에 SHA-256을 찍고 같은 이름 .sha256 파일을 남긴다. 복원은 restore-db.ps1 -DumpPath <파일> -Sha256 <값>(새 빈 볼륨에만).
param([string]$OutDir = (Join-Path $HOME 'RelayOps-backups'))
. "$PSScriptRoot\common.ps1"
if ($script:Project -ne 'relayops-synthetic') { throw '이 스크립트는 평소 묶음(relayops-synthetic)에만 씁니다. RELAYOPS_PC_PROJECT 를 비우고 다시 실행하세요.' }

function Invoke-RelayOpsBackup([string]$Directory) {
    $repo = [System.IO.Path]::GetFullPath($script:Root).TrimEnd('\') + '\'
    $target = [System.IO.Path]::GetFullPath($Directory).TrimEnd('\') + '\'
    if ($target.StartsWith($repo, [System.StringComparison]::OrdinalIgnoreCase)) {
        throw '백업은 저장소 밖 폴더에만 남깁니다(실제 문의 원문이 저장소에 들어가지 않게). -OutDir 를 저장소 밖으로 주세요.'
    }
    $running = @(& docker ps -q --filter 'name=relayops-synthetic-postgres-1')
    if ($running.Count -eq 0) {
        Initialize-EnvFile
        Invoke-Compose up -d postgres
    }
    $deadline = (Get-Date).AddSeconds(120)
    do { Start-Sleep -Seconds 2; & docker exec relayops-synthetic-postgres-1 pg_isready -U relayops -d relayops 2>$null | Out-Null } while ($LASTEXITCODE -ne 0 -and (Get-Date) -lt $deadline)
    if ($LASTEXITCODE -ne 0) { throw 'DB가 응답하지 않아 백업하지 못했습니다.' }
    New-Item -ItemType Directory -Force -Path $Directory | Out-Null
    $stamp = (Get-Date).ToString('yyyyMMdd-HHmmss')
    $file = Join-Path $Directory "relayops-$stamp.dump"
    & docker exec relayops-synthetic-postgres-1 pg_dump -U relayops -d relayops -Fc -f /tmp/relayops-backup.dump
    if ($LASTEXITCODE -ne 0) { throw 'pg_dump 실패' }
    # 바이너리는 파이프·리다이렉트(>) 대신 docker cp로 옮긴다
    & docker cp 'relayops-synthetic-postgres-1:/tmp/relayops-backup.dump' $file
    if ($LASTEXITCODE -ne 0) { throw 'docker cp 실패' }
    & docker exec relayops-synthetic-postgres-1 rm -f /tmp/relayops-backup.dump | Out-Null
    $size = (Get-Item -LiteralPath $file).Length
    if ($size -lt 1024) { throw "백업 파일이 너무 작습니다($size 바이트). 백업을 믿을 수 없습니다." }
    $hash = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash
    [System.IO.File]::WriteAllText("$file.sha256", "$hash  relayops-$stamp.dump`n", (New-Object System.Text.UTF8Encoding $false))
    Write-Host "백업함: $file ($size 바이트)"
    Write-Host "SHA-256: $hash"
    return $file
}

if ($MyInvocation.InvocationName -ne '.') { Invoke-RelayOpsBackup $OutDir | Out-Null }
