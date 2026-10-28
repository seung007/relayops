# 멈춤: 컨테이너만 내린다. DB·정책 색인 볼륨은 남는다(다시 start.ps1 -SkipBuild 로 같은 자료).
. "$PSScriptRoot\common.ps1"
Invoke-Compose down
Write-Host '멈춤. 자료(볼륨)는 남아 있습니다. 초기화가 필요하면 reset.ps1(확인 문구 입력)을 따로 실행하세요.'
