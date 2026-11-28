#!/usr/bin/env bash
# Log the phone's tailnet service in with a ONE-TIME auth key (docs/tailnet.md). Create it in the Tailscale admin console (Settings →
# Keys → one-off, not reusable, not ephemeral), then run this on the build host with the phone on
# adb. The key is read hidden, sent over adb into /data/misc/tailnet-key/authkey and
# used once by the phone's tailnet-login service, which deletes it.
set -euo pipefail
ok()   { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() { printf '\033[31m✗ %s\033[0m\n' "$*"; exit 1; }
adb get-state >/dev/null 2>&1 || fail "phone not on adb"
[ "$(adb shell getprop init.svc.tailscaled | tr -d '\r')" = running ] \
  || fail "tailscaled isn't running — first: adb shell setprop sys.rango.tailnet 1"
read -rsp "One-time auth key (hidden): " key; echo
[[ "$key" == tskey-auth-* ]] || fail "that doesn't look like an auth key (tskey-auth-…)"
printf '%s' "$key" | adb shell 'umask 027; cat > /data/misc/tailnet-key/authkey' || fail "copy to the phone"
unset key
adb shell setprop debug.rango.tailnet.login 0
adb shell setprop debug.rango.tailnet.login 1
for _ in $(seq 1 45); do
  sleep 2
  adb shell 'test -e /data/misc/tailnet-key/authkey' 2>/dev/null || break
done
adb shell 'test -e /data/misc/tailnet-key/authkey' 2>/dev/null && { adb shell rm -f /data/misc/tailnet-key/authkey; fail "login didn't run (key removed again) — adb logcat -s tailnet"; }
adb logcat -d -s tailnet | tail -3
adb shell /system_ext/bin/tailscale --socket=/data/misc/tailscale-run/tailscaled.sock status | head -5 && ok "logged in"
