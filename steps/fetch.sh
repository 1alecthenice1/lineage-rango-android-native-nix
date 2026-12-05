#!/usr/bin/env bash
# Download the unsigned build (target-files + otatools) to the build host for signing.
#   ./steps/fetch.sh                 build output of the running VM → builds/<date>
#   DEST=<dir> ./steps/fetch.sh      another folder (resumes / skips what is already there)
#   FROM=/src/<dir> ./steps/fetch.sh a copy set aside on the VM (see below)
#   STREAMS=8                        parallel SSH streams per file
#   PREFIX=build<N>/<time> ./steps/fetch.sh   from the build bucket (after-build's default)
#   ONLY=otatools                    only files whose name contains this (tests)
#   REUSE=0                          always download, even if an earlier build has the file
# Parallel ranged download (2026-12-05): the VPN → GCE path caps every TCP flow
# at ~300 KB/s (one rsync: 150–280 KB/s, 4 streams 1.2 MB/s, 8: ~3 MB/s; the VM
# itself downloads at 120 MB/s, VPN → Cloudflare 5 MB/s). A file is split into
# STREAMS byte ranges fetched with `tail -c | head -c` over SSH; each range resumes
# where it broke (the build host's Wi-Fi drops, the VPN reconnects), the plan survives a rerun.
# Files already downloaded for an earlier build with the same hash (otatools.zip,
# unless the source changed) are copied from there (btrfs reflink: instant).
# Compression doesn't help: zstd -3 saves 0.3 % of target-files (images are compressed).
set -uo pipefail
. "$(dirname "$0")/lib.sh"
STREAMS=${STREAMS:-8}
builds=$HOME/phone/rango/builds
# under ~/phone/rango: re-buildable, no need to back it up
dest=${DEST:-$builds/$(date +%F)}
# PREFIX=build<N>/<time> (default since 2026-12-05, set by after-build from build.sh's
# record): download from the bucket the VM uploaded to — no VM needed, no SSH ranges
if [ -z "${PREFIX:-}" ]; then
# the VM's address once (gcloud), with retries — every later step uses it
for t in 1 2 3 4 5 6; do ip=$(vm_ip 2>/dev/null) && [ -n "$ip" ] && break; echo "no VM address yet (try $t)"; sleep 20; done
[ -n "${ip:-}" ] || fail "cannot reach gcloud / the VM"
fi
ssh_vm() { local t; for t in 1 2 3 4 5; do ssh "${SSH_OPTS[@]}" "builder@$ip" "$@" && return 0; sleep 20; done; return 1; }
mkdir -p "$dest"
# one fetch per folder: on 2026-11-15 a stopped rsync's script retried while a
# second fetch ran, both writing the same files (hashes still matched by luck)
exec 9>"$dest/.fetch.lock"
flock -n 9 || fail "another fetch is already writing to $dest"

# Ctrl-C / kill: stop the range streams too (background jobs ignore SIGINT and
# their ssh would keep appending to the parts); a rerun resumes from the parts
cleanup() {  # SIGKILL the stream subshells first (a TERM waits for their sleep/ssh), then their ssh
  local p kids
  for p in $(jobs -p); do kids=$(pgrep -P "$p"); kill -9 "$p" 2>/dev/null; [ -n "$kids" ] && kill $kids 2>/dev/null; done
}
trap 'cleanup; exit 130' INT TERM HUP

# ---- bucket mode ---------------------------------------------------------------------
# gcloud storage cp: parallel sliced download, resumes after a break (tracker files),
# checks Cloud Storage's CRC32C; then every file must match the SHA256SUMS the VM wrote
if [ -n "${PREFIX:-}" ]; then
  src=gs://$BUCKET/$PREFIX
  gcloud storage cat "$src/READY" >/dev/null 2>&1 || fail "$src has no READY marker (upload not finished, or the build failed)"
  gcloud storage cp "$src/SHA256SUMS" "$dest/SHA256SUMS.vm" >/dev/null 2>&1 || fail "no $src/SHA256SUMS"
  [ "$(grep -c . "$dest/SHA256SUMS.vm")" = 3 ] || fail "SHA256SUMS should list 3 files: $(cat "$dest/SHA256SUMS.vm")"
  while read -r H name; do
    [ -n "${ONLY:-}" ] && [[ "$name" != *"$ONLY"* ]] && continue
    f=$dest/$name
    if [ -f "$f" ] && [ "$(sha256sum "$f" | cut -d' ' -f1)" = "$H" ]; then ok "$name already here"; continue; fi
    prev=; [ "${REUSE:-1}" = 1 ] && prev=$(grep -l "^$H  $name\$" "$builds"/*/SHA256SUMS 2>/dev/null | grep -v "^$dest/" | head -1)
    if [ -n "$prev" ] && [ -f "$(dirname "$prev")/$name" ] && cp --reflink=auto "$(dirname "$prev")/$name" "$f" &&
       [ "$(sha256sum "$f" | cut -d' ' -f1)" = "$H" ]; then
      ok "$name unchanged since $(basename "$(dirname "$prev")") — copied"; continue
    fi
    s=$SECONDS
    gcloud storage cp "$src/$name" "$f" < /dev/null || fail "$name: download failed — rerun to resume"
    [ "$(sha256sum "$f" | cut -d' ' -f1)" = "$H" ] || { rm -f "$f"; fail "$name: sha256 differs from the VM's (removed; rerun)"; }
    ok "$name fetched in $(( SECONDS - s )) s ($(( $(stat -c %s "$f") / 1024 / (SECONDS - s + 1) )) KB/s)"
  done < "$dest/SHA256SUMS.vm"
  gcloud storage cp "$src/build.log" "$dest/build.log" >/dev/null 2>&1 && ok "build.log (timings: grep '^===' $dest/build.log)"
  [ -n "${ONLY:-}" ] && exit 0
  while read -r _ name; do [ -s "$dest/$name" ] || fail "$name missing in $dest"; done < "$dest/SHA256SUMS.vm"
  ok "hashes match the VM's"
  ( cd "$dest" && sha256sum *.zip > SHA256SUMS ) && ok "in $dest" && cat "$dest/SHA256SUMS"
  exit 0
fi

# a VPN reconnect changes the build host's address and the VM's firewall then drops SSH:
# after repeated failures one stream re-allows the current address (serialised)
reallow() { ( flock 8; fw_allow_pro >/dev/null 2>&1 ) 8>"$dest/.reallow.lock"; }

# fetch_range REMOTE OFFSET LENGTH OUT: append to OUT until it holds LENGTH bytes
fetch_range() {
  local r=$1 off=$2 len=$3 out=$4 have fails=0
  while :; do
    have=$(stat -c %s "$out" 2>/dev/null || echo 0)
    [ "$have" -ge "$len" ] && return 0
    ssh "${SSH_OPTS[@]}" "builder@$ip" "tail -c +$((off + have + 1)) '$r' | head -c $((len - have))" >> "$out" && continue
    fails=$((fails + 1))
    [ "$fails" -ge 40 ] && return 1
    [ $((fails % 4)) = 0 ] && reallow
    sleep 15
  done
}

# pget REMOTE SIZE SHA256: make $dest/<name> a verified copy of REMOTE
pget() {
  local r=$1 R=$2 H=$3 f name L plan pids i off len chunk prev=
  name=$(basename "$r"); f=$dest/$name
  if [ -f "$f" ] && [ ! -d "$f.parts" ] && [ "$(stat -c %s "$f")" = "$R" ] && [ "$(sha256sum "$f" | cut -d' ' -f1)" = "$H" ]; then
    ok "$name already here"; return 0
  fi
  # same file in an earlier build folder (SHA256SUMS written by this script)
  [ "${REUSE:-1}" = 1 ] && prev=$(grep -l "^$H  $name\$" "$builds"/*/SHA256SUMS 2>/dev/null | grep -v "^$dest/" | head -1)
  if [ -n "$prev" ] && [ -f "$(dirname "$prev")/$name" ]; then
    rm -rf "$f" "$f.parts"
    cp --reflink=auto "$(dirname "$prev")/$name" "$f" &&
      [ "$(sha256sum "$f" | cut -d' ' -f1)" = "$H" ] && { ok "$name unchanged since $(basename "$(dirname "$prev")") — copied"; return 0; }
    echo "copy from $(dirname "$prev") didn't verify, downloading"; rm -f "$f"
  fi
  # plan: "SIZE SHA START STREAMS" — reuse an interrupted run's parts if it matches
  plan=$(cat "$f.parts/plan" 2>/dev/null)
  if [ -z "$plan" ] || [ "${plan% * *}" != "$R $H" ]; then
    rm -rf "$f.parts"
    L=$(stat -c %s "$f" 2>/dev/null || echo 0)
    # a partial copy (an earlier rsync) counts only if the VM's first L bytes match
    if [ "$L" -gt 0 ] && { [ "$L" -ge "$R" ] || [ "$(ssh_vm "head -c $L '$r' | sha256sum" | cut -d' ' -f1)" != "$(sha256sum "$f" | cut -d' ' -f1)" ]; }; then
      echo "$name: local partial copy doesn't match, starting over"; L=0
    fi
    [ "$L" = 0 ] && rm -f "$f"
    mkdir -p "$f.parts"; plan="$R $H $L $STREAMS"; echo "$plan" > "$f.parts/plan"
  fi
  read -r _ _ L n <<< "$plan"
  truncate -s "$L" "$f" 2>/dev/null || : > "$f"
  echo "$name: $(( (R - L) / 1048576 )) MiB to fetch in $n streams ($(( L / 1048576 )) MiB already here)"
  chunk=$(( (R - L + n - 1) / n )); pids=()
  for i in $(seq 0 $((n - 1))); do
    off=$((L + i * chunk)); [ "$off" -ge "$R" ] && break
    len=$chunk; [ $((off + len)) -gt "$R" ] && len=$((R - off))
    fetch_range "$r" "$off" "$len" "$f.parts/$i" & pids+=($!)
  done
  local s=$SECONDS bad=0
  for i in "${pids[@]}"; do wait "$i" || bad=1; done
  [ "$bad" = 0 ] || fail "$name: a range kept failing — rerun to resume"
  for i in $(seq 0 $((${#pids[@]} - 1))); do cat "$f.parts/$i" >> "$f" || fail "$name: assembling"; done
  if [ "$(sha256sum "$f" | cut -d' ' -f1)" != "$H" ]; then
    rm -rf "$f.parts"; fail "$name: sha256 differs from the VM after assembling (parts removed; rerun)"
  fi
  rm -rf "$f.parts"
  touch -d "@$(ssh_vm "stat -c %Y '$r'")" "$f"
  ok "$name fetched in $(( SECONDS - s )) s ($(( (R - L) / 1024 / (SECONDS - s + 1) )) KB/s)"
}

# target-files from $OUT; otatools.zip from soong's intermediates (Android 17)
# FROM=/src/<dir>: fetch a copy set aside on the VM (target-files + otatools.zip
# + manifest-pinned.xml), e.g. while the next incremental build runs
if [ -n "${FROM:-}" ]; then
  ssh_vm "ls $FROM/*-target_files*.zip $FROM/otatools.zip" > "$dest/.files" || fail "nothing in $FROM"
  manifest=$FROM/manifest-pinned.xml
else
  ssh_vm 'cd /src/lineage && ls out/target/product/rango/obj/PACKAGING/target_files_intermediates/*-target_files*.zip &&
          find out/soong/.intermediates/build/make/tools/otatools_package out/target/product/rango -name otatools.zip | head -1' |
    sed 's|^|/src/lineage/|' > "$dest/.files" || fail "build output not found"
  manifest=/src/manifest-pinned.xml
fi
[ "$(grep -c . "$dest/.files")" = 2 ] || fail "expected target-files + otatools.zip, got: $(cat "$dest/.files")"
# sizes + hashes once, on the VM (the files don't change after the build); the
# final copies must match these — the end-to-end check
# shellcheck disable=SC2046
info=$(ssh_vm "for p in $(tr '\n' ' ' < "$dest/.files"); do echo \"\$(stat -c %s \$p) \$(sha256sum \$p)\"; done") || fail "hashing on the VM"
while read -r size sha p; do
  [ -n "$sha" ] || fail "no hash for $p"
  [ -n "${ONLY:-}" ] && [[ "$(basename "$p")" != *"$ONLY"* ]] && continue
  pget "$p" "$size" "$sha" < /dev/null   # ssh inside pget would eat the rest of the list
done <<< "$info"
rsync -e "ssh ${SSH_OPTS[*]}" "builder@$ip:$manifest" "$dest/" || fail "manifest"
ok "hashes match the VM"
# every listed file must be here (build 27: a stdin bug fetched only the first one, unnoticed)
if [ -z "${ONLY:-}" ]; then
  while read -r p; do [ -s "$dest/$(basename "$p")" ] || fail "$(basename "$p") missing in $dest"; done < "$dest/.files"
fi
( cd "$dest" && sha256sum *.zip > SHA256SUMS ) && ok "in $dest" && cat "$dest/SHA256SUMS"
