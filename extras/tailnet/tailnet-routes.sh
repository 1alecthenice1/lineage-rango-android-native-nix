#!/system/bin/sh
# tailnet0 (tun2socks' TUN) → routes for the tailnet ranges in table 7100, and a policy
# rule at priority 9000: before Android's VPN rules (~12000), so a VPN app's tunnel never
# swallows tailnet traffic; after the local table (0). Run by tun2socks (--tun-post-up)
# as tailnet_tun with CAP_NET_ADMIN. `tailnet-routes down` removes the rules.
T=7100
P=9000
DEV=tailnet0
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
  ;;
down)
  ip rule del to 100.64.0.0/10 lookup $T priority $P 2>/dev/null
  ip -6 rule del to fd7a:115c:a1e0::/48 lookup $T priority $P 2>/dev/null
  log -t tailnet "tailnet rules removed"
  ;;
*) echo "usage: tailnet-routes up|down" >&2; exit 2 ;;
esac
