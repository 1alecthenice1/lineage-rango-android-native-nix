#!/usr/bin/env bash
# Build the Workstation screen's CodeMirror bundle on the build host:
#   extras/NixBridge/web (package.json + package-lock.json, src/cm-entry.js)
#     → extras/NixBridge/assets/ws/cm.js         (esbuild, minified IIFE, window.WSCM)
#     → extras/NixBridge/assets/ws/cm-licenses.txt (licence of every bundled package)
# The bundle is committed: the ROM build (Soong) and steps/nixbridge-dev.sh only copy
# assets, they never run npm. Rerun after changing web/; `npm ci` keeps the versions exact.
set -euo pipefail
ok()   { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() { printf '\033[31m✗ %s\033[0m\n' "$*"; exit 1; }
cd "$(dirname "$0")/../extras/NixBridge/web"
p() { nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." "nixpkgs#$1"; }
export PATH=$(p nodejs)/bin:$(p esbuild)/bin:$PATH
if [ -f package-lock.json ]; then npm ci --ignore-scripts --no-audit --no-fund >/dev/null
else npm install --ignore-scripts --no-audit --no-fund >/dev/null; fi
ok "npm: $(ls node_modules/@codemirror | wc -l) @codemirror packages"
out=../assets/ws
esbuild src/cm-entry.js --bundle --minify --format=iife --target=chrome120 --legal-comments=none \
  --outfile=$out/cm.js --log-level=warning
ok "bundle: $out/cm.js ($(du -h $out/cm.js | cut -f1))"
# every package that ended up in the bundle (esbuild's metafile would be exact; all
# installed packages are dependencies of the entry, so list them all)
{
  echo "Licences of the packages bundled into cm.js (steps/workstation-web.sh)."
  # top-level packages only: node_modules/<pkg> and node_modules/@scope/<pkg>
  for d in $(ls -d node_modules/[!@.]*/ node_modules/@*/*/ 2>/dev/null | sed 's|/$||' | sort); do
    [ -f "$d/package.json" ] || continue
    name=$(node -p "require('./$d/package.json').name"); ver=$(node -p "require('./$d/package.json').version")
    lic=$(node -p "require('./$d/package.json').license || '?'")
    echo; echo "== $name $ver ($lic)"
    f=$(ls "$d"/LICEN[CS]E* "$d"/license* 2>/dev/null | head -1 || true)
    [ -n "$f" ] && cat "$f" || echo "(no licence file in the package)"
  done
} > $out/cm-licenses.txt
bad=$(grep -E '^== ' $out/cm-licenses.txt | grep -vE '\((MIT|ISC|BSD-[23]-Clause|Apache-2.0)\)$' || true)
[ -z "$bad" ] || fail "unexpected licences: $bad"
ok "licences: $(grep -c '^== ' $out/cm-licenses.txt) packages, all MIT/ISC/BSD/Apache"
