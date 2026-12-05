# Tailnet for every app — Tailscale as a system service

Goal: **every app** on the phone (browser, KDE Connect, a terminal, …) reaches the
tailnet (100.64.0.0/10, fd7a:115c:a1e0::/48) **while another VPN app keeps Android's
single VPN slot**. Without this, only programs that speak SOCKS reach the tailnet
(through a SOCKS-only Tailscale app), and the official Tailscale app can't run next to
another VPN.

## Facts (checked on a Pixel 10 Pro Fold, Android 17 / LineageOS 24)

- Kernel TUN works: `/dev/tun` (system:vpn 0660).
- Android routes each app's traffic with **policy rules per network**, not the main
  table: rule 20000 sends unmarked traffic to the local-network table first, then the
  default network's table (one per Wi-Fi / mobile network). With a VPN up, Android
  inserts its VPN rules **before** that (≈12000–13000), so tailnet traffic must be
  routed by a rule numbered **below** those, or the VPN tunnel takes it.
- A locked bootloader with our own keys = no root: every experiment with a system
  service needs a ROM build.
- tailscaled's Linux router in kernel-TUN mode marks its own WireGuard packets with
  fwmark 0x80000 and routes them through the **main** table (else: unreachable).
  Android's main table has no default route, and Android itself uses fwmark bits
  0x10000–0xc0000 (network id + permission bits) — kernel-TUN mode would cut itself off.
- tailscaled in **userspace-networking** mode (no TUN, its own TCP/IP stack) uses plain
  sockets: as a system daemon its traffic follows Android's normal rules, on Wi-Fi and
  mobile alike. It offers a SOCKS5 server, and forwards incoming tailnet connections to
  127.0.0.1 on the same port (apps on the phone are reachable from the tailnet).

## Options considered

- **A — tailscaled with a kernel TUN.** Needs a helper keeping a rule for its fwmark
  → the *current* default network's table in sync with network changes, plus answers
  for the fwmark overlap. Most moving parts; rejected.
- **B — keep a SOCKS-only Tailscale app, add a system TUN in front of it.** Simple
  routing, but depends on an unofficial app staying alive; incoming connections stop
  at that app.
- **C — official tailscaled (userspace mode) as a system service + the same TUN front.**
  Chosen.

## C as built (`extras/tailnet/`, `extras/sepolicy/private/tailnet.te`)

1. **`tailscaled`** — the official arm64 static binary, version pinned and checked by
   sha256 at build time (`steps/tailnet-fetch.sh`). Init service as user `system`,
   `--tun=userspace-networking --socks5-server=127.0.0.1:1055`, state in
   `/data/misc/tailscale`, LocalAPI socket in `/data/misc/tailscale-run/` (system +
   shell only — **no app can control it**).
2. **`tailnet-tun`** — `tun2socks` (pinned) owns the TUN `tailnet0` and forwards to the
   SOCKS5 port; `tailnet-routes` puts the tailnet ranges into their own table and adds
   **`ip rule … priority 9000`** for them (before the VPN rules, after the local table).
   Capabilities: NET_ADMIN only.
3. **SELinux**: two small domains; AOSP's neverallows checked (daemons may not open
   shell-owned files → the auth key goes through a dedicated drop-box directory).
4. **Login with a one-time auth key**: typed on the computer (never stored), pushed over
   adb into `/data/misc/tailnet-key/`, then a one-shot service runs
   `tailscale up --auth-key=file:…` and deletes it (`steps/tailnet-login.sh`).
5. **Off by default**: the property `sys.rango.tailnet` isn't persistent, so every
   reboot starts with the tailnet off and a broken service can't hurt the phone. It is
   set by adb (`adb shell setprop sys.rango.tailnet 1`) and, from build 20, by the
   **Tailnet tile** (`extras/TailnetSwitch`): tap = on/off, long-press = auto-start
   Never / Always / on chosen Wi-Fi networks + mobile data (a tap holds until the
   network changes). The tile app runs as the **system user** (platform key, like
   Settings) because Android's base policy forbids every privileged app to set
   properties (`neverallow priv_app_all property_type set` — build 19's first attempt).

## Status

- Build 19 (2026-11-26): login with a one-time key works (node `rango`), tailscaled
  reaches the build host directly over the LAN both ways; **tun2socks loops**: it sets tailnet0's
  MTU through an AF_UNIX datagram socket, whose ioctls weren't allowed → fixed for
  build 20 (`allowxperm tailnet_tun self:unix_dgram_socket`).

DNS: MagicDNS (100.100.100.100) is reachable through the TUN for programs that read
`/etc/resolv.conf`; Android apps use tailnet IPs for now.

## Tests (`steps/tailnet-test.sh`, phone on adb)

1. tailscaled logs in and stays online across Wi-Fi ↔ mobile, with the other VPN on and
   off.
2. `tailnet0` + rule 9000: a connection from the phone to a tailnet host's SSH port.
3. Inbound: a tailnet host → a port on the phone.
4. No SELinux denials for the tailnet domains.
5. A VPN's "block connections without VPN" (lockdown): Android adds a prohibit rule for
   non-VPN traffic; rule 9000 comes earlier, so the tailnet stays reachable — a
   deliberate exception (the VPN's leak protection covers internet traffic, not the
   tailnet).

## Risks

- The pinned tailscaled ages between ROM builds (security updates need a build).
- Each finding costs a ROM build (no root to prototype).
- **Fixed in build 21: tailnet peers reached the phone's localhost.** In userspace mode
  tailscaled hands an incoming connection to the phone's own `127.0.0.1:<port>`, so every
  tailnet device reached every local-only listener — incl. the SOCKS proxy on 1055, a relay
  into whatever LAN the phone is on (tested 2026-11-27: the build host → phone:1055 → the home router
  answered). Build 21 sets **shields up** at every start (`tailnet-prefs`); the phone only
  dials out. Found by comparing with an app-based tailscaled port
  (which instead patches tailscaled with a loopback guard).

## Compared with an app-based tailscaled port (2026-11-27)

The app port runs tailscaled inside an app, so most of its ~30 tailscaled patches work around
app limits that a root init service doesn't have: no netlink (its netmon polls every 10 min
and the app wakes it — ours has `netlink_route_socket`), the VPN slot (ours routes with
rule 9000 next to any VPN app), Android hostinfo, battery/Doze. What applied to us: the
loopback exposure above. Noted, not needed yet: SOCKS5 auth (our proxy is loopback-only,
like theirs by default), a DNS fallback for public names (we only resolve tailnet names
through the proxy; `Health` is empty), a throw route when a mobile carrier hands out
100.64.0.0/10 addresses (CGNAT — rule 9000 would then capture traffic to that carrier
subnet; not seen on this SIM).

## LAN exemption past a VPN app (build 26)

With a VPN app connected (LAN connections allowed), the phone and a computer on the
same Wi-Fi still met only through a DERP relay (~230 ms): tailscaled runs as the system user,
Android applies the VPN to that user, and the VPN app's routing table is a plain default route
into its tunnel — the computer's direct-path probes reached the phone, the replies went into
the tunnel. Android exempts a VPN app's own sockets with `protect()`; tailscaled is not that
app, so `tailnet-routes` adds two rules instead:

| priority | rule | effect |
|---|---|---|
| 12999 | to 10/8, 172.16/12, 192.168/16, 169.254/16, fe80::/10, fc00::/7, `ipproto udp sport 41641` → `goto 25000` | tailscaled's WireGuard/disco UDP to a private address skips the VPN rules (~13000) and reaches Android's local-network rule (25000: the current network's on-link routes) |
| 25001 | same match → `unreachable` | an off-link private address is refused instead of falling through to the internet path |

Only tailscaled's UDP from its own port matches; everything else — tailscaled's traffic to
the internet included — keeps the VPN. Android's `ip` (iproute2 from 2017) has no
`ipproto`/`sport` selectors, so the build ships a static iproute2 7.0 as `tailnet-ip`
(built from this repo's nixpkgs pin by `steps/tailnet-fetch.sh`, sha256-checked), labelled
`tailnet_tun_exec` like `tailnet-routes`: no new domain, no new SELinux rule. The rule logic
was checked in a network namespace with the phone's rule layout (VPN at 13000, local routes at
25000, default network at 29998).
