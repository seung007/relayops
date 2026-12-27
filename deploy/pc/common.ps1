# RelayOps PC 실행 공통 함수(배포 문서 17장). 다른 스크립트가 . "$PSScriptRoot\common.ps1"로 불러 쓴다.
# Windows PowerShell 5.1·PowerShell 7 모두. 비밀값은 deploy\synthetic\.env에만 두고 화면에 찍지 않는다.
$ErrorActionPreference = 'Stop'
$script:Root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
# 평소 묶음과 섞이지 않게 따로 이름 붙여 돌릴 때만 두 값을 준다(맞물림 시험 tools/ddaiga/e2e). 없으면 평소 묶음 그대로다.
$script:Project = if ($env:RELAYOPS_PC_PROJECT) { $env:RELAYOPS_PC_PROJECT } else { 'relayops-synthetic' }
$script:EnvFile = if ($env:RELAYOPS_PC_ENV_FILE) { $env:RELAYOPS_PC_ENV_FILE } else { Join-Path $script:Root 'deploy\synthetic\.env' }
if ($env:RELAYOPS_PC_PROJECT -and -not $env:RELAYOPS_PC_ENV_FILE) { throw 'RELAYOPS_PC_PROJECT 를 쓰면 RELAYOPS_PC_ENV_FILE 도 따로 줘야 합니다(평소 .env 를 바꾸지 않게).' }
$script:ComposeFile = Join-Path $script:Root 'deploy\compose.synthetic.yaml'
$script:IntelliJCompose = Join-Path $script:Root 'deploy\compose.pc-intellij.yaml'
$script:DdaigaCompose = Join-Path $script:Root 'deploy\compose.ddaiga.yaml'

function New-Hex([int]$bytes) {
    $b = New-Object byte[] $bytes
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($b)
    $rng.Dispose()
    return -join ($b | ForEach-Object { $_.ToString('x2') })
}

function Read-EnvValue([string]$name) {
    if (-not (Test-Path -LiteralPath $script:EnvFile)) { return $null }
    foreach ($line in [System.IO.File]::ReadAllLines($script:EnvFile)) {
        if ($line.StartsWith("$name=")) { return $line.Substring($name.Length + 1) }
    }
    return $null
}

function Set-EnvValue([string]$name, [string]$value) {
    $lines = New-Object System.Collections.Generic.List[string]
    $found = $false
    if (Test-Path -LiteralPath $script:EnvFile) {
        foreach ($line in [System.IO.File]::ReadAllLines($script:EnvFile)) {
            if ($line.StartsWith("$name=")) { $lines.Add("$name=$value"); $found = $true } else { $lines.Add($line) }
        }
    }
    if (-not $found) { $lines.Add("$name=$value") }
    # BOM 없는 UTF-8, LF(Compose가 읽음)
    [System.IO.File]::WriteAllText($script:EnvFile, (($lines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding $false))
}

# 없을 때만 만든다. 있는 값은 바꾸지 않는다(기존 DB의 비밀번호·키가 그대로 맞도록).
function Initialize-EnvFile {
    $defaults = [ordered]@{
        'RELAYOPS_DB_PASSWORD'           = { New-Hex 16 }
        'RELAYOPS_AI_SERVICE_TOKEN'      = { New-Hex 24 }
        'RELAYOPS_VISITOR_CODE_SECRET'   = { New-Hex 32 }
        'RELAYOPS_AUTH_KEY_HASH_SECRET'  = { New-Hex 32 }
        'RELAYOPS_EDGE_SECRET'           = { New-Hex 32 }
        # 외부 시연용 합성 직원 비밀번호: 저장소의 기본값을 쓰지 않고 이 PC에서 새로 만든다. 시작할 때 시드 계정만 이 값으로 맞춘다.
        'RELAYOPS_F0_SEED_PASSWORD'      = { New-Hex 12 }
        'RELAYOPS_F0_SEED_PASSWORD_SYNC' = { 'true' }
    }
    foreach ($key in $defaults.Keys) {
        if ($null -eq (Read-EnvValue $key)) { Set-EnvValue $key (& $defaults[$key]) }
    }
}

# 단순 함수로 둔다. [Parameter()]를 붙이면 PowerShell 공통 매개변수가 생겨 docker에 갈 -d를 -Debug로, -v를 -Verbose로 삼킨다
# (up이 앞에서 멈춰 서고 down이 볼륨을 남김. 시험: deploy/tests/pc-compose-args-test.ps1).
function Invoke-Compose([switch]$IntelliJ) {
    $files = @('-f', $script:ComposeFile)
    if ($IntelliJ) { $files += @('-f', $script:IntelliJCompose) }
    # 뛰다가 아메리카노 연결을 켠 때만 Java에 바깥으로 나가는 네트워크를 더한다. IntelliJ로 돌리는 Java는 컨테이너가 아니라 필요 없다
    elseif ((Read-EnvValue 'DDAIGA_SYNC_URL') -and (Read-EnvValue 'DDAIGA_SYNC_SECRET')) { $files += @('-f', $script:DdaigaCompose) }
    & docker compose -p $script:Project @files --env-file $script:EnvFile @args
    if ($LASTEXITCODE -ne 0) { throw "docker compose $($args -join ' ') 실패(종료 코드 $LASTEXITCODE)" }
}

function Wait-Healthy([string]$container, [int]$seconds = 300) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        $state = (& docker inspect -f '{{.State.Health.Status}}' $container 2>$null)
        if ($state -eq 'healthy') { return }
        if ($state -eq 'unhealthy') { throw "$container 상태 unhealthy. docker logs $container 로 확인" }
        Start-Sleep -Seconds 3
    }
    throw "$container 가 $seconds 초 안에 준비되지 않음"
}

function Get-VisitorOrganizationId {
    $id = & docker exec "$($script:Project)-postgres-1" psql -U relayops -d relayops -Atc "SELECT id FROM organizations WHERE name = 'F0 시험 회사 A'" 2>$null
    if ($LASTEXITCODE -ne 0) { return $null }
    return ($id | Out-String).Trim()
}
