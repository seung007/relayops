# Cloudflare Quick Tunnel(무료, 계정 없음): PC 공개 입구 127.0.0.1:18890 하나만 바깥에 잇는다. DB·Python·관리 주소·관측 도구는 잇지 않는다.
#   .\deploy\pc\tunnel.ps1               # 시작, 발급된 https 주소를 보여 줌(창을 닫거나 -Stop 하면 끊김)
#   .\deploy\pc\tunnel.ps1 -CopySecret   # Vercel에 넣을 RELAYOPS_EDGE_SECRET을 화면에 찍지 않고 클립보드에만 복사
#   .\deploy\pc\tunnel.ps1 -Stop         # 이 스크립트가 띄운 터널만 끝냄
param([switch]$CopySecret, [switch]$Stop)
. "$PSScriptRoot\common.ps1"
$pidFile = Join-Path $env:TEMP 'relayops-quick-tunnel.pid'
$logFile = Join-Path $env:TEMP 'relayops-quick-tunnel.log'
if ($CopySecret) {
    $secret = Read-EnvValue 'RELAYOPS_EDGE_SECRET'
    if (-not $secret) { throw 'deploy\synthetic\.env에 RELAYOPS_EDGE_SECRET이 없음. start.ps1을 먼저 실행' }
    Set-Clipboard -Value $secret
    Write-Host 'RELAYOPS_EDGE_SECRET을 클립보드에 복사함(표시하지 않음). Vercel 두 앱의 서버 환경 변수에 붙여 넣으세요.'
    return
}
if ($Stop) {
    if (Test-Path -LiteralPath $pidFile) { Stop-Process -Id ([int](Get-Content -LiteralPath $pidFile)) -ErrorAction SilentlyContinue; Remove-Item -LiteralPath $pidFile; Write-Host '터널 끝냄. 다시 시작하면 주소가 바뀝니다.' } else { Write-Host '이 스크립트가 띄운 터널이 없음' }
    return
}
if (-not (Get-Command cloudflared -ErrorAction SilentlyContinue)) {
    throw 'cloudflared가 없음. 설치 예: winget install --id Cloudflare.cloudflared (설치는 사용자가 결정)'
}
foreach ($cfg in @("$env:USERPROFILE\.cloudflared\config.yml", "$env:USERPROFILE\.cloudflared\config.yaml")) {
    if (Test-Path -LiteralPath $cfg) { throw "$cfg 가 있으면 Quick Tunnel이 그 설정을 따를 수 있어 시작하지 않습니다. 기존 터널 설정은 이 스크립트가 바꾸지 않습니다." }
}
try { Invoke-WebRequest -UseBasicParsing -Uri 'http://127.0.0.1:18890/' -TimeoutSec 5 | Out-Null } catch {
    if (-not $_.Exception.Response -or [int]$_.Exception.Response.StatusCode -ne 404) { throw 'PC 공개 입구(127.0.0.1:18890)가 응답하지 않음. start.ps1을 먼저 실행' }
}
if (Test-Path -LiteralPath $logFile) { Remove-Item -LiteralPath $logFile }
$proc = Start-Process -FilePath 'cloudflared' -ArgumentList @('tunnel', '--no-autoupdate', '--url', 'http://127.0.0.1:18890') -RedirectStandardError $logFile -WindowStyle Hidden -PassThru
Set-Content -LiteralPath $pidFile -Value $proc.Id
$url = $null
for ($i = 0; $i -lt 60 -and -not $url; $i++) {
    Start-Sleep -Seconds 1
    if (Test-Path -LiteralPath $logFile) { $m = Select-String -LiteralPath $logFile -Pattern 'https://[a-z0-9-]+\.trycloudflare\.com' | Select-Object -First 1; if ($m) { $url = $m.Matches[0].Value } }
}
if (-not $url) { throw "터널 주소를 받지 못함. 기록: $logFile" }
Write-Host "터널 주소: $url"
Write-Host '다음(코워크): Vercel 두 앱의 RELAYOPS_BACKEND_URL을 이 주소로 바꾸고 두 앱 모두 다시 배포. 이 PC나 터널을 끄면 공개 화면의 기능이 멈추고, 다시 켜면 주소가 바뀝니다.'
