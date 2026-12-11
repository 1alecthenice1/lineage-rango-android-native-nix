#!/usr/bin/env bash
# After signing (build 29+): check the signed build, publish it to the build host's update server, tell the phone.
#   ./steps/after-sign.sh <signed dir>       e.g. ~/phone/rango/builds/2026-12-07-build29/signed
# = ./steps/flash.sh check (AVB chain, keys, firmware) → ./steps/publish-update.sh (Updater list +
#   OTA on the build host, tailnet only) → ntfy "Build N is in Updater". The phone then: Settings → System →
#   Updater → check → install; afterwards ./steps/update.sh verify <signed dir> + ./steps/eval-build.sh.
# Fallback without the tailnet: ./steps/update.sh local <signed dir> (USB).
set -uo pipefail
. "$(dirname "$0")/lib.sh"
d=$(realpath "${1:?usage: $0 <signed dir>}")
n=$(basename "$(dirname "$d")" | sed -n 's/.*-build\([0-9]*\)$/\1/p')
note() { command -v ntfy-send >/dev/null && ntfy-send -p "$1" -t package "$2" "$3" >/dev/null 2>&1 || true; echo "NOTIFY: $2 — $3"; }
./steps/flash.sh check "$d" || { note 4 "LineageOS build ${n:-?}: signed check failed" "flash.sh check found a problem — not published"; exit 1; }
./steps/publish-update.sh "$d" || { note 4 "LineageOS build ${n:-?}: publishing failed" "check passed, publish-update.sh failed — install over USB: steps/update.sh local"; exit 1; }
systemctl is-active --quiet rango-updates || echo "! the build host's rango-updates service is not running — the phone won't reach the list"
note 3 "LineageOS build ${n:-?} is in Updater" "Settings → System → Updater → check for updates. Afterwards: steps/update.sh verify + steps/eval-build.sh"
ok "build ${n:-?} published — install it from the phone's Updater"
