#!/bin/bash
# 비파괴 비밀값 교체 검사(실제 docker를 부르지 않음): 바꾼 키만 달라지고 다른 줄·순서는 그대로, .env 보관본은 600,
# DB 볼륨 삭제·down·.env 삭제를 부르지 않고, DB 비밀번호는 명령줄이 아니라 표준 입력으로 ALTER ROLE에 감.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir -p "$T/bin" "$T/srv"
cp "$ROOT/deploy/rotate-secret.sh" "$T/srv/"
cat > "$T/bin/docker" <<'SHIM'
#!/bin/bash
echo "docker $*" >> "$CALLS"
input=$(timeout 2 cat 2>/dev/null || true)
[ -n "$input" ] && printf '%s\n' "$input" >> "$STDIN_LOG"
case "$*" in *"caddy hash-password"*) echo '$2a$14$abcdefghijklmnopqrstuv0123456789ABCDEFGHIJKLMNOPQRSTU' ;; esac
exit 0
SHIM
chmod +x "$T/bin/docker"
export PATH="$T/bin:$PATH" CALLS="$T/calls" STDIN_LOG="$T/stdin"
cd "$T/srv"
printf '%s\n' "RELAYOPS_DB_PASSWORD=old-db" "BASIC_AUTH_USER=demo" "BASIC_AUTH_HASH='\$2a\$14\$old'" "RELAYOPS_F0_SEED_PASSWORD=old-seed" "SITE_ADDRESS=x.sslip.io" > .env
chmod 600 .env
cp .env original

printf '%s' 'new-demo' | bash rotate-secret.sh demo-password >/dev/null
grep -q "^BASIC_AUTH_HASH='\$2a\$14\$abcdefghij" .env
diff <(grep -v '^BASIC_AUTH_HASH=' original) <(grep -v '^BASIC_AUTH_HASH=' .env)
grep -q "up -d --no-deps --force-recreate caddy" "$CALLS"
echo "demo-password OK"

bash rotate-secret.sh db-password >/dev/null
NEW_DB=$(grep '^RELAYOPS_DB_PASSWORD=' .env | cut -d= -f2)
[ "$NEW_DB" != old-db ] && [ ${#NEW_DB} -eq 48 ]
grep -q "ALTER ROLE relayops PASSWORD '$NEW_DB';" "$STDIN_LOG"
! grep -q "$NEW_DB" "$CALLS"   # 명령줄에 비밀번호가 없음
grep -q "exec -T postgres psql" "$CALLS" && grep -q "force-recreate backend" "$CALLS"
echo "db-password OK"

bash rotate-secret.sh staff-password >/dev/null
[ "$(grep '^RELAYOPS_F0_SEED_PASSWORD=' .env | cut -d= -f2)" != old-seed ]
grep -q '^RELAYOPS_F0_SEED_PASSWORD_SYNC=true$' .env
grep -q '^SITE_ADDRESS=x.sslip.io$' .env && grep -q '^BASIC_AUTH_USER=demo$' .env
echo "staff-password OK"

! grep -Eq "volume rm|compose .* down|rm .*\.env" "$CALLS"
[ "$(stat -c %a .env)" = 600 ]
for b in .env.bak-*; do [ "$(stat -c %a "$b")" = 600 ]; done
[ "$(ls .env.bak-* | wc -l)" -ge 1 ]
echo "비파괴 비밀값 교체 검사 통과"
