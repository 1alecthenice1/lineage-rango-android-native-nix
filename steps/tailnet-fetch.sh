#!/usr/bin/env bash
# Fetch the tailnet service's binaries into extras/tailnet/bin (not committed: ~84 MB),
# pinned by version + sha256 (docs in extras/tailnet/README). build.sh runs this before
# copying extras to the VM; rerun after changing a pin.
#   official Tailscale static arm64 build (pkgs.tailscale.com): tailscaled + tailscale
#   tun2socks (github.com/xjasonlyu/tun2socks, MIT): the TUN front for every app
set -euo pipefail
cd "$(dirname "$0")/.."
TS_VERSION=1.104.7
TS_SHA256=d6bed2720310b328b861f943d7b4016c5358a9bad60575eb51e8143b79068484
T2S_VERSION=v2.7.0
T2S_SHA256=3931476c9cfa8fa236d23aeaf36767df0eb27cc11ecaab699faba57744450f49
# tailnet-ip (build 26): iproute2 7.0 static (musl), built here from this repo's nixpkgs pin —
# Android's ip (iproute2-ss171113) has no ipproto/sport rule selectors (tailnet-routes' LAN rules)
IP_NIXPKGS=ac588ef1c914865dad517b337ea0eb9694a4021c
IP_SHA256=07020137a774617ffe046ff628f62179ec08b10d42f6c4266d3872f5a010bd15
out=extras/tailnet/bin
stamp="$out/.pins"
want="ts=$TS_VERSION:$TS_SHA256 t2s=$T2S_VERSION:$T2S_SHA256 ip=$IP_SHA256"
if [ -f "$stamp" ] && [ "$(cat "$stamp")" = "$want" ] && [ -x "$out/tailscaled" ] && [ -x "$out/tailscale" ] && [ -x "$out/tun2socks" ] && [ -x "$out/tailnet-ip" ]; then
  echo "✓ tailnet binaries present (tailscale $TS_VERSION, tun2socks $T2S_VERSION)"; exit 0
fi
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
curl -fsSL -o "$tmp/ts.tgz" "https://pkgs.tailscale.com/stable/tailscale_${TS_VERSION}_arm64.tgz"
echo "$TS_SHA256  $tmp/ts.tgz" | sha256sum -c --quiet || { echo "✗ tailscale tarball: sha256 mismatch"; exit 1; }
curl -fsSL -o "$tmp/t2s.zip" "https://github.com/xjasonlyu/tun2socks/releases/download/$T2S_VERSION/tun2socks-linux-arm64.zip"
echo "$T2S_SHA256  $tmp/t2s.zip" | sha256sum -c --quiet || { echo "✗ tun2socks zip: sha256 mismatch"; exit 1; }
mkdir -p "$out"
tar -xzf "$tmp/ts.tgz" -C "$tmp"
install -m 0755 "$tmp/tailscale_${TS_VERSION}_arm64/tailscaled" "$out/tailscaled"
install -m 0755 "$tmp/tailscale_${TS_VERSION}_arm64/tailscale" "$out/tailscale"
python3 -c 'import sys,zipfile; z=zipfile.ZipFile(sys.argv[1]); open(sys.argv[2],"wb").write(z.read("tun2socks-linux-arm64"))' "$tmp/t2s.zip" "$out/tun2socks"
chmod 0755 "$out/tun2socks"
ipdrv='let p = (builtins.getFlake "github:NixOS/nixpkgs/'"$IP_NIXPKGS"'").legacyPackages.aarch64-linux.pkgsStatic;
  in (p.iproute2.override { python3 = null; db = null; elfutils = null; iptables = null; libbpf = null; }).overrideAttrs (o: { doCheck = false; })'
ipout=$(nix build --no-link --print-out-paths --impure --expr "$ipdrv" | grep -v -- '-scripts$\|-dev$' | head -1)
echo "$IP_SHA256  $ipout/bin/ip" | sha256sum -c --quiet || { echo "✗ tailnet-ip: sha256 mismatch (nixpkgs pin changed?)"; exit 1; }
install -m 0755 "$ipout/bin/ip" "$out/tailnet-ip"
echo "$want" > "$stamp"
echo "✓ tailnet binaries fetched (tailscale $TS_VERSION, tun2socks $T2S_VERSION, tailnet-ip iproute2 7.0)"
