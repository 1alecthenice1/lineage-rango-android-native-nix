#!/system/bin/sh
# One-shot login with a one-time Tailscale auth key (docs/tailnet.md). The key is pushed from the build host over adb to
# /data/misc/tailnet-key/authkey (steps/tailnet-login.sh there), used once, deleted.
# Started by: setprop debug.rango.tailnet.login 1 (while the service runs).
#
# `tailnet-login prefs` (service tailnet-prefs, at every tailnet start): shields up — no
# incoming tailnet connections. In userspace mode tailscaled hands a peer's connection to
# the phone's own 127.0.0.1:<port>, so every tailnet device reached every local-only
# listener, incl. the SOCKS proxy on 1055 = a relay into whatever LAN the phone is on
# (found 2026-11-27 with an app-based tailscaled port's patches as the hint: the build
# host → phone:1055 → the home router). The phone only dials out; replies to its own connections still pass.
K=/data/misc/tailnet-key/authkey
S=/data/misc/tailscale-run/tailscaled.sock
if [ "$1" = prefs ]; then
  i=0
  while [ ! -S "$S" ] && [ $i -lt 30 ]; do sleep 1; i=$((i+1)); done
  /system_ext/bin/tailscale --socket="$S" set --shields-up=true
  rc=$?
  log -t tailnet "prefs: shields up (no incoming tailnet connections), exit $rc"
  exit $rc
fi
if [ ! -s "$K" ]; then
  log -t tailnet "login: no key at $K"
  exit 1
fi
/system_ext/bin/tailscale --socket="$S" up --auth-key="file:$K" --hostname=rango \
  --accept-dns=false --shields-up --timeout=90s
rc=$?
rm -f "$K"
log -t tailnet "login: tailscale up exited $rc; key file removed"
exit $rc
