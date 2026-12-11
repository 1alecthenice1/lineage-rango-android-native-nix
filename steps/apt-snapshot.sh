#!/usr/bin/env bash
# Pin the build container's Ubuntu snapshot to one that works with the pinned base image
# (2026-12-05: build 28's container failed with apt's "held broken packages").
#   ./steps/apt-snapshot.sh            check the current pin (date ≥ base image, install resolves)
#   ./steps/apt-snapshot.sh --bump     pin today's snapshot (checked first; Containerfile updated)
#   ./steps/apt-snapshot.sh 20261201   pin that day's snapshot (checked first)
# The check runs the Containerfile's apt sequence in the same base image for amd64 (QEMU via
# binfmt on the build host, like the signing container): ca-certificates installed from the snapshot, then
# the full package list SIMULATED (apt-get install -s) — resolution only, no big downloads.
# Writes ARG APT_SNAPSHOT and the "# base image created:" line that prebuild-check compares.
set -euo pipefail
ok()   { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() { printf '\033[31m✗ %s\033[0m\n' "$*"; exit 1; }
cd "$(dirname "$0")/.."
cf=vm/Containerfile
base=$(sed -n 's/^FROM \(.*@sha256:[0-9a-f]*\).*/\1/p' "$cf")
[ -n "$base" ] || fail "no pinned FROM …@sha256 in $cf"
cur=$(sed -n 's/^ARG APT_SNAPSHOT=\(.*\)/\1/p' "$cf")

# the base image's build date for the platform the VM builds on (amd64), from the registry
# (a local docker copy may be another architecture)
skopeo=$(nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." "nixpkgs#skopeo^out")/bin/skopeo
created=$("$skopeo" inspect --override-os linux --override-arch amd64 "docker://$(sed 's/:[^@/]*@/@/' <<<"$base")" \
          | python3 -c 'import json,sys; print(json.load(sys.stdin)["Created"][:10])') || fail "skopeo inspect $base"
ok "base image (amd64) built $created"

case "${1:-}" in
  "") want=$cur ;;
  --bump) want=$(date -u +%Y%m%dT000000Z) ;;
  [0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]) want="${1}T000000Z" ;;
  *) fail "usage: $0 [--bump | YYYYMMDD]" ;;
esac
[ -n "$want" ] || fail "no ARG APT_SNAPSHOT in $cf (the live mirror can't be pinned)"
[ "${want:0:8}" \> "$(echo "$created" | tr -d -)" ] || [ "${want:0:8}" = "$(echo "$created" | tr -d -)" ] \
  || fail "snapshot $want is older than the base image ($created): its packages would be downgrades — use --bump"

# the package list exactly as the Containerfile has it (comments and backslashes dropped)
pkgs=$(awk '/apt-get install \$snap -y --no-install-recommends/{on=1; next} on && /&& rm -rf/{exit} on' "$cf" \
       | sed 's/#.*//; s/\\//g' | tr -s ' \n' ' ')
[ -n "$pkgs" ] || fail "package list not found in $cf"
echo "checking snapshot $want ($(wc -w <<<"$pkgs") packages, amd64 under QEMU — a few minutes)…"
out=$(docker run --rm --pull always --platform linux/amd64 -v /nix/store:/nix/store:ro -v /run/binfmt:/run/binfmt:ro \
  "$base" bash -c '
    set -e
    export DEBIAN_FRONTEND=noninteractive
    snap="--snapshot $1"; first="-o Acquire::https::Verify-Peer=false"; shift
    apt-get update -qq $snap $first
    apt-get install -y -qq --no-install-recommends $snap $first ca-certificates >/dev/null
    apt-get update -qq $snap
    apt-get install -s $snap -y --no-install-recommends "$@" | tail -1' _ "$want" $pkgs 2>&1) \
  || { echo "$out" | tail -15; fail "snapshot $want does not resolve with this base image"; }
echo "  $(echo "$out" | tail -1)"
ok "snapshot $want resolves (simulated install of the full package list)"

stamp="# snapshot checked: $want against base $created (steps/apt-snapshot.sh)"
if [ "$want" != "$cur" ] || ! grep -qxF "$stamp" "$cf"; then
  sed -i "s/^ARG APT_SNAPSHOT=.*/ARG APT_SNAPSHOT=$want/; s/^# base image created: .*/# base image created: $created/" "$cf"
  if grep -q '^# snapshot checked: ' "$cf"; then sed -i "s|^# snapshot checked: .*|$stamp|" "$cf"
  else sed -i "s|^ARG APT_SNAPSHOT=.*|$stamp\n&|" "$cf"; fi
  ok "pinned in $cf — commit it (git add vm/Containerfile)"
else
  ok "pin unchanged ($want)"
fi
