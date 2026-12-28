# 기본 실행: PostgreSQL → Python → Java → 두 화면 → 입구·PC 공개 입구(게이트웨이 127.0.0.1:18890)를 Compose로 띄운다.
#   .\deploy\pc\start.ps1             # 처음: jar·이미지 빌드 후 기동
#   .\deploy\pc\start.ps1 -SkipBuild  # 이미 만든 이미지로 다시 기동(자료는 볼륨에 남아 있음)
#   .\deploy\pc\start.ps1 -IntelliJ   # Java는 IntelliJ에서 따로 실행(컨테이너 Java는 띄우지 않음, 배포 문서 17장)
# 뛰다가 아메리카노(정의 밖 사람 전용 고객사) 실제 문의 연결은 deploy\synthetic\.env 에 DDAIGA_SYNC_URL·DDAIGA_SYNC_SECRET 두 줄이 있을 때만 켜진다.
# 켜는 순서·직원 소속 SQL·멈춤 풀기·백업(backup-db.ps1)은 배포 문서 17-7. 끝에 켜짐/꺼짐만 보이고 값은 찍지 않는다.
param([switch]$SkipBuild, [switch]$IntelliJ)
. "$PSScriptRoot\common.ps1"
Initialize-EnvFile
$build = @()
if (-not $SkipBuild) {
    $build = @('--build')
    Push-Location (Join-Path $script:Root 'apps\backend')
    try { & .\gradlew.bat bootJar --no-daemon -q; if ($LASTEXITCODE -ne 0) { throw 'jar 빌드 실패' } } finally { Pop-Location }
}
if ($IntelliJ) {
    Invoke-Compose -IntelliJ up -d @build postgres ai
    Write-Host 'PostgreSQL 127.0.0.1:55432, Python 127.0.0.1:18000. 이제 IntelliJ에서 Java를 실행한 뒤 이 명령을 한 번 더 실행하면 화면·게이트웨이가 뜹니다.'
    $org = Get-VisitorOrganizationId
    if (-not $org) { return }
    Set-EnvValue 'VISITOR_ORGANIZATION_ID' $org
    Invoke-Compose -IntelliJ up -d @build web customer caddy
} else {
    Invoke-Compose up -d @build postgres ai backend
    Wait-Healthy "$($script:Project)-backend-1" 600
    $org = Get-VisitorOrganizationId
    if (-not $org) { throw '합성 회사 A 번호를 DB에서 읽지 못함' }
    $prev = Read-EnvValue 'VISITOR_ORGANIZATION_ID'
    Set-EnvValue 'VISITOR_ORGANIZATION_ID' $org
    if ($SkipBuild -and $prev -ne $org) { $build = @('--build') }   # 고객 화면은 회사 번호를 빌드 때 넣으므로 바뀌면 다시 빌드
    Invoke-Compose up -d @build web customer caddy
}
Write-Host ''
Write-Host "직원 화면  http://127.0.0.1:18880   고객 화면 http://127.0.0.1:18881   PC 공개 입구(터널 대상) http://127.0.0.1:18890"
Write-Host "방문자 회사 번호(Vercel 고객 앱 NEXT_PUBLIC_VISITOR_ORGANIZATION_ID): $org"
Write-Host '합성 직원 비밀번호는 deploy\synthetic\.env 의 RELAYOPS_F0_SEED_PASSWORD (화면에 표시하지 않음)'
if ((Read-EnvValue 'DDAIGA_SYNC_URL') -and (Read-EnvValue 'DDAIGA_SYNC_SECRET')) {
    Write-Host '뛰다가 아메리카노 연결: 켜짐(3분마다 문의 가져오기, 사람 전용·자동 메시지 없음). 확인과 멈춤 풀기는 배포 문서 17-7'
} else {
    Write-Host '뛰다가 아메리카노 연결: 꺼짐(.env 에 두 값이 없음)'
}
