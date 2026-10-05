#!/bin/bash
# 새 EC2(Ubuntu 24.04) 서버를 처음 한 번 준비한다. CD가 Docker 없는 서버를 만나면 SSH로 자동 실행한다.
# 수동 실행: bash server-setup.sh
# Docker·Compose 설치, 2GB 스왑(메모리 2GB 서버에서 세 서비스+DB 여유), 배포 폴더 생성. 여러 번 실행해도 안전하다.
set -euo pipefail
# 첫 부팅 직후에는 cloud-init·자동 업데이트가 apt를 잡고 있으므로 끝날 때까지 기다린다.
if command -v cloud-init >/dev/null; then sudo cloud-init status --wait >/dev/null || true; fi
APT="sudo apt-get -o DPkg::Lock::Timeout=600 -y -q"
for _ in 1 2 3; do $APT update && break; sleep 20; done
$APT install docker.io docker-compose-v2 openssl
sudo systemctl enable --now docker
sudo usermod -aG docker "$USER"
if ! swapon --show | grep -q /swapfile; then
  sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile
  sudo mkswap /swapfile && sudo swapon /swapfile
  grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab >/dev/null
fi
mkdir -p ~/relayops
echo "서버 준비 완료 (docker 그룹은 다음 SSH 접속부터 적용)"
