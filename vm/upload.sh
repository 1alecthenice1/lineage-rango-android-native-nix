#!/usr/bin/env bash
# Hand the build output to the bucket (2026-12-05; steps/bucket-setup.sh, called by the
# tmux command steps/build.sh starts, after remote-build.sh, in the build container with
# --network host so the metadata server answers).
#   upload.sh <bucket> <prefix> <exit code of remote-build.sh>
# 0 → target-files, otatools.zip, manifest-pinned.xml, build.log, SHA256SUMS, then READY
# else → build.log, then FAILED. READY/FAILED are written last: the build host acts on them.
# Auth: the VM's service account (lineage-uploader: create objects in this bucket only).
# Every PUT carries Content-MD5 (Cloud Storage rejects a corrupted upload) and
# x-goog-if-generation-match: 0 (never overwrites — each build has its own prefix).
set -uo pipefail
B=$1 P=$2 rc=$3
cd /src/lineage 2>/dev/null || cd /src
md=http://169.254.169.254/computeMetadata/v1/instance/service-accounts/default/token
token() { curl -fsS -H 'Metadata-Flavor: Google' "$md" | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])'; }
# put FILE NAME: upload with MD5 check (token refetched per file: big files take minutes)
put() {
  local f=$1 n=$2 m t
  m=$(python3 -c 'import base64,hashlib,sys
h=hashlib.md5()
with open(sys.argv[1],"rb") as f:
    for b in iter(lambda: f.read(1<<24), b""): h.update(b)
print(base64.b64encode(h.digest()).decode())' "$f") || return 1
  for t in 1 2 3 4; do
    curl -fsS -o /dev/null -X PUT -T "$f" -H "Authorization: Bearer $(token)" \
      -H "Content-MD5: $m" -H 'x-goog-if-generation-match: 0' \
      "https://storage.googleapis.com/$B/$P/$n" && { echo "  uploaded $n ($(stat -c %s "$f") bytes)"; return 0; }
    sleep 20
  done
  return 1
}
step() { printf '\n=== %s  %s\n' "$(date -u +%H:%M:%S)" "$*"; }
# the early cache save runs outside build.log (vm/early-cache.sh) — append its log to the copy
addlog() { cp /src/build.log "$log" 2>/dev/null || : > "$log"
           [ -s /src/cache-early.log ] && { printf '\n=== early cache save (vm/early-cache.sh)\n'; cat /src/cache-early.log; } >> "$log"; }
log=$(mktemp); addlog
if [ "$rc" != 0 ]; then
  step "build failed (exit $rc): build.log + FAILED to gs://$B/$P"
  put "$log" build.log; echo "$rc" > /tmp/FAILED; put /tmp/FAILED FAILED || exit 1
  exit 0
fi
step "upload to gs://$B/$P"
tf=$(ls out/target/product/rango/obj/PACKAGING/target_files_intermediates/*-target_files*.zip | head -1)
ota=$(find out/soong/.intermediates/build/make/tools/otatools_package out/target/product/rango -name otatools.zip | head -1)
[ -f "$tf" ] && [ -f "$ota" ] && [ -f /src/manifest-pinned.xml ] || { echo "build output missing (tf=$tf ota=$ota)"; exit 1; }
sums=$(mktemp)
( sha256sum "$tf" | sed "s|  .*|  $(basename "$tf")|"
  sha256sum "$ota" | sed 's|  .*|  otatools.zip|'
  sha256sum /src/manifest-pinned.xml | sed 's|  .*|  manifest-pinned.xml|' ) > "$sums" || exit 1
put "$tf" "$(basename "$tf")" && put "$ota" otatools.zip && put /src/manifest-pinned.xml manifest-pinned.xml \
  && put "$sums" SHA256SUMS || { echo "upload failed"; exit 1; }
# build cache for the next VM (build 29) — before READY: the build host deletes this VM once READY is there
[ -f /src/cache.sh ] && bash /src/cache.sh save "$B" "${P//\//-}"
addlog; put "$log" build.log
date -u +%FT%TZ > /tmp/READY; put /tmp/READY READY || exit 1
step "UPLOADED"
