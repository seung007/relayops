# 선택: IntelliJ에서 Java를 실행할 때 쓸 환경 파일(deploy\pc\intellij.env, 저장소에 올리지 않음)을 만든다. 값은 화면에 찍지 않는다.
# IntelliJ 실행 설정의 환경 변수 칸에서 이 .env 파일을 불러오세요(배포 문서 17장).
. "$PSScriptRoot\common.ps1"
Initialize-EnvFile
$out = Join-Path $PSScriptRoot 'intellij.env'
$pairs = [ordered]@{
    'SPRING_PROFILES_ACTIVE'                 = 'f0,crm,crm-synthetic'
    'RELAYOPS_DB_URL'                        = 'jdbc:postgresql://127.0.0.1:55432/relayops'
    'RELAYOPS_DB_USERNAME'                   = 'relayops'
    'RELAYOPS_DB_PASSWORD'                   = (Read-EnvValue 'RELAYOPS_DB_PASSWORD')
    'RELAYOPS_AI_BASE_URL'                   = 'http://127.0.0.1:18000'
    'RELAYOPS_AI_SERVICE_TOKEN'              = (Read-EnvValue 'RELAYOPS_AI_SERVICE_TOKEN')
    'RELAYOPS_CRM_SYNTHETIC_ACKNOWLEDGED'    = 'true'
    'RELAYOPS_VISITOR_FAKE_CODE_VISIBLE'     = 'true'
    'RELAYOPS_VISITOR_CODE_SECRET'           = (Read-EnvValue 'RELAYOPS_VISITOR_CODE_SECRET')
    'RELAYOPS_AUTH_KEY_HASH_SECRET'          = (Read-EnvValue 'RELAYOPS_AUTH_KEY_HASH_SECRET')
    'RELAYOPS_F0_SEED_PASSWORD'              = (Read-EnvValue 'RELAYOPS_F0_SEED_PASSWORD')
    'RELAYOPS_F0_SEED_PASSWORD_SYNC'         = (Read-EnvValue 'RELAYOPS_F0_SEED_PASSWORD_SYNC')
    'AI_PROVIDER'                            = 'local'
    'DDAIGA_SYNC_URL'                        = (Read-EnvValue 'DDAIGA_SYNC_URL')
    'DDAIGA_SYNC_SECRET'                     = (Read-EnvValue 'DDAIGA_SYNC_SECRET')
    # 입구·화면 서버가 Docker 쪽에서 이 PC의 Java로 들어오는 주소. Docker Desktop에서 다르면 Java 기록의 접속 주소를 보고 맞춘다.
    'RELAYOPS_AUTH_TRUSTED_PROXIES'          = '172.28.0.0/16,127.0.0.1'
    'MANAGEMENT_SERVER_PORT'                 = '9464'
    'RELAYOPS_MANAGEMENT_EXPOSE'             = 'health'
}
$text = ($pairs.Keys | ForEach-Object { "$_=$($pairs[$_])" }) -join "`n"
[System.IO.File]::WriteAllText($out, $text + "`n", (New-Object System.Text.UTF8Encoding $false))
Write-Host "만듦: $out (값은 표시하지 않음, 저장소에 올리지 않음)"
