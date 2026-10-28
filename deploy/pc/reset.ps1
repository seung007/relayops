# 초기화: relayops-synthetic 묶음의 DB·정책 색인 볼륨을 지운다. 되돌릴 수 없으므로 확인 문구를 직접 입력해야 진행한다.
. "$PSScriptRoot\common.ps1"
$answer = Read-Host 'relayops-synthetic 묶음의 DB·정책 색인 볼륨을 지웁니다(되돌릴 수 없음). 진행하려면 RESET-RELAYOPS-SYNTHETIC 입력'
if ($answer -cne 'RESET-RELAYOPS-SYNTHETIC') { Write-Host '취소'; exit 1 }
Invoke-Compose down -v
Write-Host '초기화함. 다른 DB·볼륨은 건드리지 않았습니다.'
