#!/usr/bin/env bash
# Test build check of the phone's tailnet service (docs/tailnet.md, tests 1, 2, 4, 5). Run on the build host, phone on adb.
#   ./steps/tailnet-test.sh on|off     switch the service (debug prop, lost at reboot)
#   ./steps/tailnet-test.sh [check]    services, socket, tailnet0, routes + rule 9000,
#                                      SELinux denials, status, and a TCP connect from
#                                      the phone to the build host's sshd over the tailnet
set -uo pipefail
ok()  { printf '\033[32m✓ %s\033[0m\n' "$*"; }
bad() { printf '\033[31m✗ %s\033[0m\n' "$*"; fails=$((fails+1)); }
fails=0
adb get-state >/dev/null 2>&1 || { bad "phone not on adb"; exit 1; }
case "${1:-check}" in
  on)  adb shell setprop sys.rango.tailnet 1; sleep 4 ;;
  off) adb shell setprop sys.rango.tailnet 0; sleep 2; exec "$0" check ;;
esac
for s in tailscaled tailnet-tun; do
  st=$(adb shell getprop init.svc.$s | tr -d '\r')
  [ "$st" = running ] && ok "$s running" || bad "$s: ${st:-not defined}"
done
# a by-name link query is denied to the adb shell (netlink); listing all links is allowed
adb shell 'ip -br link' 2>/dev/null | grep -q '^tailnet0 ' && ok "tailnet0 exists" || bad "no tailnet0"
adb shell 'ip rule show' | grep -q "^9000:.*100.64.0.0/10.*lookup 7100" && ok "rule 9000 → table 7100 (v4)" || bad "no v4 rule 9000"
adb shell 'ip -6 rule show' | grep -q "^9000:.*fd7a:115c:a1e0::/48" && ok "rule 9000 (v6)" || bad "no v6 rule 9000"
vpn=$(adb shell 'ip rule show' | grep -cE "^1[23][0-9]{3}:.*uidrange")
echo "  VPN rules present: $vpn (VPN app $( [ "$vpn" -gt 0 ] && echo on || echo off))"
st=$(adb shell /system_ext/bin/tailscale --socket=/data/misc/tailscale-run/tailscaled.sock status 2>&1 | head -4)
echo "$st" | sed 's/^/  status: /'
den=$(adb logcat -d -b all | grep -E "avc:.*denied" | grep -E "tailscaled|tailnet_" | tail -5)
[ -z "$den" ] && ok "no SELinux denials for the tailnet domains" || { bad "SELinux denials:"; echo "$den" | cut -c1-240; }
host=$(tailscale ip -4 2>/dev/null | head -1)
if [ -n "$host" ]; then
  # adb shell is a normal client here: its traffic takes rule 9000 → tailnet0 → tailscaled
  if adb shell "echo | toybox nc -w 5 $host 22" 2>/dev/null | grep -q SSH; then ok "phone → the build host ($host:22) over the tailnet"
  else bad "phone → the build host ($host:22) failed"; fi
fi
[ $fails = 0 ] && ok "all checks passed" || echo "$fails check(s) failed"
