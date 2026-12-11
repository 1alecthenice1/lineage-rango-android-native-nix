#!/usr/bin/env bash
# Offer a signed build to the phone's Updater over the tailnet (build 29+): no USB cable.
#   ./steps/publish-update.sh <signed dir>     after ./steps/flash.sh check <signed dir>
# Writes the Updater's list (LineageOS API v2 format) to $UPDATES/rango.json and hard-links the
# OTA next to it; the build host's update server (rango-updates in its NixOS config) serves that folder over HTTPS on the
# tailnet only, with the certificate the ROM's Updater trusts for that address alone
# (patches/packages/apps/Updater + extras/updater). The phone checks the OTA's signature
# against OUR key as always — the server only says "there is a build".
# On the phone: Settings → System → Updater → check for updates → Download, then Install (no
# streaming: update_engine wouldn't trust our certificate). Afterwards: ./steps/update.sh verify <signed dir>.
# Only the newest build is listed; the previous OTA file stays one round for a resumed download.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
d=$(realpath "${1:?usage: $0 <signed dir>}")
UPDATES=${UPDATES:-$HOME/phone/rango/updates}
# the server the ROM's Updater asks (lineage.updater.uri in extras/extras.mk, minus the file part)
uri=$(sed -n 's/^PRODUCT_SYSTEM_EXT_PROPERTIES += lineage\.updater\.uri=//p' "$(dirname "$0")/../extras/extras.mk")
BASE=${UPDATES_BASE:-${uri%/*}}
[[ $BASE == https://* ]] || fail "no https lineage.updater.uri in extras/extras.mk"
ota=$(ls "$d"/*-signed-ota.zip 2>/dev/null) || fail "no *-signed-ota.zip in $d"
tf=$(ls "$d"/*-signed-target_files.zip 2>/dev/null) || fail "no signed target-files in $d"
[ -f "$d/.avb/vbmeta.img" ] || fail "run './steps/flash.sh check $d' first"
(cd "$d" && sha256sum --quiet -c SHA256SUMS) || fail "checksums"

meta=$(unzip -p "$ota" META-INF/com/android/metadata) || fail "no OTA metadata"
m() { sed -n "s/^$1=//p" <<<"$meta" | sed 's/ *$//'; }
ts=$(m post-timestamp); sdk=$(m post-sdk-level); spl=$(m post-security-patch-level); props=$(m ota-property-files)
[ "$(m pre-device)" = rango ] || fail "OTA is not for rango"
[ "$(m ota-type)" = AB ] || fail "not an A/B OTA"
[[ $ts =~ ^[0-9]+$ ]] || fail "no post-timestamp"
bp=$(unzip -p "$tf" PRODUCT/etc/build.prop SYSTEM/build.prop SYSTEM_EXT/etc/build.prop 2>/dev/null)   # LineageOS keeps these in product
ver=$(sed -n 's/^ro.lineage.build.version=//p' <<<"$bp"); type=$(sed -n 's/^ro.lineage.releasetype=//p' <<<"$bp")
[ -n "$ver" ] && [ -n "$type" ] || fail "no ro.lineage.build.version / releasetype in the build"
name="lineage-rango-$(basename "$(dirname "$d")")-ota.zip"
size=$(stat -c %s "$ota")
echo "hashing the OTA ($(numfmt --to=iec "$size"))…"
sha=$(sha256sum "$ota" | cut -d' ' -f1)

mkdir -p "$UPDATES"
# keep the newest previous OTA (a download in progress may resume from it), drop older ones
old=$(ls -t "$UPDATES"/lineage-rango-*-ota.zip 2>/dev/null | grep -vxF "$UPDATES/$name" | tail -n +2 || true)
[ -n "$old" ] && for o in $old; do rm -f "$o" "${o%.zip}.md"; done
ln -f "$ota" "$UPDATES/$name" 2>/dev/null || cp "$ota" "$UPDATES/$name"
# "What's new" for our Updater screen (build 30+ looks for <OTA name minus .zip>.md next to it):
# exactly this build's text, from NixBridge inside the signed target-files
notes=${name%.zip}.md
nb=$(mktemp); trap 'rm -f "$nb"' EXIT
if unzip -p "$tf" SYSTEM_EXT/priv-app/NixBridge/NixBridge.apk > "$nb" 2>/dev/null && unzip -p "$nb" res/raw/whatsnew.md > "$UPDATES/$notes.tmp" 2>/dev/null \
   && head -1 "$UPDATES/$notes.tmp" | grep -q '^# Build'; then
  mv "$UPDATES/$notes.tmp" "$UPDATES/$notes"; chmod 644 "$UPDATES/$notes"
  echo "  notes: $notes ($(head -1 "$UPDATES/$notes"))"
else
  rm -f "$UPDATES/$notes.tmp"; echo "  (no whatsnew.md in this build's NixBridge — the screen shows 'No notes')"
fi
python3 -I - "$UPDATES/rango.json" "$ts" "$name" "$sha" "$size" "$BASE/$name" "$props" "$sdk" "$spl" "$type" "$ver" <<'EOF'
import json, os, sys
out, ts, name, sha, size, url, props, sdk, spl, typ, ver = sys.argv[1:]
entry = {"datetime": int(ts), "type": typ.lower(), "version": ver,
         "files": [{"filename": name, "sha256": sha, "size": int(size), "url": url,
                    "os_sdk_level": int(sdk), "os_patch_level": spl}]}
# no "ota_property_files" (build 30 lesson): with them the Updater STREAMS the payload — update_engine
# fetches from the server itself and trusts only the system CAs, not our certificate (curl error 60,
# kDownloadTransferError). Without them the Updater downloads the file over its own trusted HTTPS,
# verifies it and installs from the local copy.
tmp = out + ".tmp"
with open(tmp, "w") as f:
    json.dump([entry], f, indent=1)
os.replace(tmp, out)
EOF
chmod 644 "$UPDATES/rango.json" "$UPDATES/$name"
ok "published $name (build of $(date -u -d @"$ts" '+%F %T') UTC, $type $ver, sdk $sdk, patch $spl)"
echo "  list: $BASE/rango.json"
echo "On the phone: Settings → System → Updater → check for updates. Then: ./steps/update.sh verify $d"
