# 사전 확인: Docker·Compose·Java 17·포트·디스크·저장소 작업 트리. 아무것도 바꾸지 않는다.
. "$PSScriptRoot\common.ps1"
$ok = $true
function Report([string]$name, [bool]$pass, [string]$detail) {
    if ($pass) { Write-Host ("OK  {0} {1}" -f $name, $detail) } else { Write-Host ("NG  {0} {1}" -f $name, $detail); $script:ok = $false }
}
$dockerVersion = (& docker version --format '{{.Server.Version}}' 2>$null)
Report 'Docker 엔진' ($LASTEXITCODE -eq 0) "$dockerVersion"
$composeVersion = (& docker compose version --short 2>$null)
Report 'Docker Compose v2' ($LASTEXITCODE -eq 0) "$composeVersion"
$javaLine = (& java -version 2>&1 | Select-Object -First 1 | Out-String).Trim()
Report 'Java 17(호스트에서 jar 빌드·IntelliJ 실행)' ($javaLine -match '"17\.') $javaLine
foreach ($port in 18880, 18881, 18890) {
    $busy = $false
    try { $busy = @(Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue).Count -gt 0 } catch { }
    $owner = (& docker ps --filter "publish=$port" --format '{{.Names}}' 2>$null)
    Report "포트 $port" ((-not $busy) -or ($owner -like 'relayops-synthetic-*')) $(if ($owner) { "(사용 중: $owner)" } else { '' })
}
$drive = (Get-Item -LiteralPath $script:Root).PSDrive
$freeGb = [math]::Round($drive.Free / 1GB, 1)
Report '디스크 여유(이미지 빌드에 5GB 이상 권장)' ($freeGb -ge 5) "$freeGb GB"
$dirty = @(& git -C $script:Root status --porcelain).Count
$branch = (& git -C $script:Root rev-parse --abbrev-ref HEAD)
$sha = (& git -C $script:Root rev-parse HEAD)
Report '저장소' $true "브랜치 $branch, SHA $sha, 바뀐 파일 $dirty 개"
Report '환경 파일(deploy\synthetic\.env)' $true $(if (Test-Path -LiteralPath $script:EnvFile) { '있음(값은 표시하지 않음)' } else { '없음 → start.ps1이 만듦' })
if (-not $ok) { Write-Host '위 NG 항목을 먼저 해결하세요.'; exit 1 }
