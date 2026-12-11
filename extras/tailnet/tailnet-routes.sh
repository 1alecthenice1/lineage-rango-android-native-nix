#!/system/bin/sh
# tailnet0 (tun2socks' TUN) → routes for the tailnet ranges in table 7100, and a policy
# rule at priority 9000: before Android's VPN rules (~12000), so a VPN app's tunnel never
# swallows tailnet traffic; after the local table (0). Run by tun2socks (--tun-post-up)
# as tailnet_tun with CAP_NET_ADMIN. `tailnet-routes down` removes the rules.
T=7100
P=9000
DEV=tailnet0
# LAN exemption (build 26): a VPN app swallowed tailscaled's packets to the LAN, so
# phone and computer at home met through a DERP relay instead of directly. tailscaled's
# WireGuard/disco UDP (source port 41641, its --port) to a private address jumps past the VPN
# rules (~13000) to Android's local-network rule (25000: the current network's on-link
# routes); off-link private addresses are refused (25001), so nothing falls through to the
# internet path. All other traffic — tailscaled's to the internet included — keeps the VPN.
IP=/system_ext/bin/tailnet-ip
[ -x "$IP" ] || IP=ip
TS_PORT=41641
LOCAL=25000      # netd RULE_PRIORITY_LOCAL_ROUTES (Android 17)
LAN4="10.0.0.0/8 172.16.0.0/12 192.168.0.0/16 169.254.0.0/16"
LAN6="fe80::/10 fc00::/7"
lan() {   # lan add|del — all three std fds on /dev/null: iproute2 7 probes the terminal (ioctl TIOCGWINSZ) on init's pipe → SELinux denial in tailnet_tun. Build 27 redirected only stdout/stderr and the denial stayed (path pipe: = stdin) → stdin too (build 28)
  for n in $LAN4; do
    $IP rule "$1" priority 12999 to "$n" ipproto udp sport $TS_PORT goto $LOCAL </dev/null >/dev/null 2>&1
    $IP rule "$1" priority 25001 to "$n" ipproto udp sport $TS_PORT unreachable </dev/null >/dev/null 2>&1
  done
  for n in $LAN6; do
    $IP -6 rule "$1" priority 12999 to "$n" ipproto udp sport $TS_PORT goto $LOCAL </dev/null >/dev/null 2>&1
    $IP -6 rule "$1" priority 25001 to "$n" ipproto udp sport $TS_PORT unreachable </dev/null >/dev/null 2>&1
  done
}
case "$1" in
up)
  ip link set "$DEV" up
  # local addresses for the source of app packets; tun2socks terminates every
  # connection itself, so these never leave the phone (198.18/15 + fd00::/8 = private)
  ip addr replace 198.18.71.1/32 dev "$DEV"
  ip -6 addr replace fd00:7100::1/128 dev "$DEV" 2>/dev/null
  ip route replace 100.64.0.0/10 dev "$DEV" table $T
  ip -6 route replace fd7a:115c:a1e0::/48 dev "$DEV" table $T
  ip rule del to 100.64.0.0/10 lookup $T priority $P 2>/dev/null
  ip rule add to 100.64.0.0/10 lookup $T priority $P
  ip -6 rule del to fd7a:115c:a1e0::/48 lookup $T priority $P 2>/dev/null
  ip -6 rule add to fd7a:115c:a1e0::/48 lookup $T priority $P
  log -t tailnet "tailnet0 up: 100.64.0.0/10 + fd7a:115c:a1e0::/48 → table $T, rule $P"
  lan del; lan add
  if $IP rule show priority 12999 | grep -q "sport $TS_PORT"; then
    log -t tailnet "LAN exemption: tailscaled UDP :$TS_PORT to private addresses → local network (rule 12999 → $LOCAL)"
  else
    log -t tailnet "LAN exemption NOT installed ($IP lacks ipproto/sport?)"
  fi
  ;;
down)
  ip rule del to 100.64.0.0/10 lookup $T priority $P 2>/dev/null
  ip -6 rule del to fd7a:115c:a1e0::/48 lookup $T priority $P 2>/dev/null
  lan del
  log -t tailnet "tailnet rules removed"
  ;;
*) echo "usage: tailnet-routes up|down" >&2; exit 2 ;;
esac
