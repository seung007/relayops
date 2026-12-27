# deploy/pc/common.ps1의 Invoke-Compose가 docker에 넘기는 인자를 가짜 docker로 본다(Docker 없이 몇 초).
#   pwsh -NoProfile -File deploy/tests/pc-compose-args-test.ps1
# 막는 것: -d·-v를 PowerShell이 삼켜 up이 앞에서 멈춰 서거나 down이 볼륨을 남기는 것, 연결이 꺼진 묶음에 바깥 네트워크가 붙는 것.
$ErrorActionPreference = 'Stop'
# 이름을 $envFile로 두지 않는다. PowerShell은 대소문자를 가리지 않아 common.ps1의 $script:EnvFile(평소 .env)과 같은 변수가 된다
$testValues = [IO.Path]::GetTempFileName()
$env:RELAYOPS_PC_PROJECT = $null; $env:RELAYOPS_PC_ENV_FILE = $testValues
$failed = 0
function Assert-That([bool]$ok, [string]$what) { if ($ok) { Write-Host "통과  $what" } else { Write-Host "실패  $what"; $script:failed++ } }
try {
    . (Join-Path $PSScriptRoot '../pc/common.ps1')
    function docker { $script:seen = $args -join ' '; $global:LASTEXITCODE = 0 }

    Invoke-Compose up -d postgres
    Assert-That $seen.EndsWith(' up -d postgres') "up -d 가 그대로 넘어감"
    Assert-That $seen.StartsWith('compose -p relayops-synthetic ') '값을 안 주면 평소 묶음 이름'
    Assert-That (-not $seen.Contains('compose.ddaiga.yaml')) '연결 값이 없으면 바깥 네트워크 파일이 안 붙음'
    Invoke-Compose down -v
    Assert-That $seen.EndsWith(' down -v') 'down -v 가 그대로 넘어감'

    Set-Content -LiteralPath $testValues -Value 'DDAIGA_SYNC_URL=http://example.invalid'
    Invoke-Compose up -d
    Assert-That (-not $seen.Contains('compose.ddaiga.yaml')) '연결 값이 하나만 있으면 안 붙음'
    Add-Content -LiteralPath $testValues -Value 'DDAIGA_SYNC_SECRET=test-only'
    Invoke-Compose up -d
    Assert-That $seen.Contains('compose.ddaiga.yaml') '두 값이 다 있으면 붙음'
    Invoke-Compose -IntelliJ up -d
    Assert-That ($seen.Contains('compose.pc-intellij.yaml') -and -not $seen.Contains('compose.ddaiga.yaml') -and $seen.EndsWith(' up -d')) 'IntelliJ 구성에는 안 붙음'

    $env:RELAYOPS_PC_PROJECT = 'other'; $env:RELAYOPS_PC_ENV_FILE = $null
    $refused = $false
    try { . (Join-Path $PSScriptRoot '../pc/common.ps1') } catch { $refused = $true }
    Assert-That $refused '묶음 이름만 따로 주면 거절함(평소 .env를 지킴)'
} finally {
    $env:RELAYOPS_PC_PROJECT = $null; $env:RELAYOPS_PC_ENV_FILE = $null
    Remove-Item -LiteralPath $testValues -Force
}
if ($failed) { exit 1 }
