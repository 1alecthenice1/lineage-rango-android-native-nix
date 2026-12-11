#!/usr/bin/env bash
# Build cache between VMs (build 29, user: bucket over a persistent disk): the source checkout's
# .repo (git objects — repo sync then only fetches what changed), ccache and the factory image,
# kept as sets under gs://<bucket>/cache/<id>/ in 2 GB tar parts + COMPLETE written last.
#   cache.sh restore <bucket>          before remote-build.sh: per kind (repo, ccache, factory) the
#                                      newest COMPLETE set that has it → /src
#   cache.sh save <bucket> <id>        after a good build, before READY (the build host deletes the VM on READY)
# Early save (after build 29 was preempted 10 min before the end, 2026-12-06): vm/early-cache.sh
# runs `KINDS="repo factory" TARRED=<file> cache.sh save <bucket> <id>-early` right after the
# sync, so a preempted build at least keeps its sync. TARRED is touched once the tar parts
# exist (remote-build.sh waits for it before patching, so .repo doesn't change under tar); the
# upload then runs next to the compile. The final save of the same build skips the kinds its
# early set already holds.
# Set ids are <build prefix with / → ->[-early]: build29-20261206T041455Z[-early]; they sort by
# the time stamp after the first '-' (build100 would sort before build29 as plain text).
# Runs in the build container with --network host (metadata server for the VM's token), curl
# only, like upload.sh. The VM's account may read + create in the bucket, never overwrite or
# delete: every set has its own id; the build host removes sets no restore would use after a fetched build
# (steps/after-build.sh). Missing/partial cache → the build simply starts fresh, as before.
set -uo pipefail
mode=${1:?restore|save} B=${2:?bucket}
md=http://169.254.169.254/computeMetadata/v1/instance/service-accounts/default/token
# CACHE_TOKEN / SRC: only for testing from the build host (steps/cache-test); on the VM the metadata server + /src
token() { [ -n "${CACHE_TOKEN:-}" ] && { echo "$CACHE_TOKEN"; return; }
          curl -fsS -H 'Metadata-Flavor: Google' "$md" | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])'; }
step() { printf '\n=== %s  %s\n' "$(date -u +%H:%M:%S)" "$*"; }
api=https://storage.googleapis.com
S=${SRC:-/src}

list() {   # object names under a prefix (one per line, all pages)
  local pt="" out
  while :; do
    out=$(curl -fsS -H "Authorization: Bearer $(token)" \
      "$api/storage/v1/b/$B/o?prefix=$1&fields=items(name),nextPageToken&maxResults=1000${pt:+&pageToken=$pt}") || return 1
    python3 -c 'import json,sys; [print(i["name"]) for i in json.loads(sys.argv[1]).get("items",[])]' "$out"
    pt=$(python3 -c 'import json,sys; print(json.loads(sys.argv[1]).get("nextPageToken",""))' "$out")
    [ -n "$pt" ] || return 0
  done
}
bytime() { awk -F- '{print $2 "\t" $0}' | sort | cut -f2-; }   # set ids, oldest first

case "$mode" in
restore)
  step "build cache: restore from gs://$B/cache/"
  W=$S/cache-parts; mkdir -p "$W"; rm -f "$W"/*
  all=$(list cache/ 2>/dev/null) || { echo "  bucket listing failed — fresh build"; exit 0; }
  sets=$(sed -n 's|^cache/\([^/]*\)/COMPLETE$|\1|p' <<<"$all" | bytime | tac)   # newest first
  [ -n "$sets" ] || { echo "  no complete cache set — fresh build"; exit 0; }
  parts=""
  for kind in repo ccache factory; do
    for id in $sets; do
      p=$(grep -E "^cache/$id/$kind\.tar\.[a-z]{3}$" <<<"$all")
      [ -n "$p" ] && { echo "  $kind: set $id ($(wc -l <<<"$p") parts)"; parts+="$p"$'\n'; break; }
    done
  done
  parts=$(sed '/^$/d' <<<"$parts")
  [ -n "$parts" ] || { echo "  complete sets have no parts — fresh build"; exit 0; }
  t0=$(date +%s)
  export -f token; export B api md W CACHE_TOKEN
  # part files are named <kind>.tar.<aaa> — unique across sets, since each kind comes from one set
  echo "$parts" | xargs -P 8 -I{} bash -c 'o={}; f=$W/${o##*/}; for t in 1 2 3; do
      curl -fsS -H "Authorization: Bearer $(token)" -o "$f" "$api/$B/$o" && exit 0; sleep 10; done; echo "  download failed: $o"; exit 1' \
    || { echo "  download incomplete — fresh build"; rm -f "$W"/*; exit 0; }
  for kind in repo ccache factory; do
    ls "$W"/$kind.tar.* >/dev/null 2>&1 || continue
    case $kind in repo) dest=$S/lineage ;; ccache) dest=$S ;; factory) dest=$S ;; esac
    mkdir -p "$dest"
    if cat $(ls "$W"/$kind.tar.* | sort) | tar -x -C "$dest"; then echo "  restored $kind"
    else echo "  $kind archive broken — dropping it"; [ $kind = repo ] && rm -rf "$S/lineage/.repo"; fi
  done
  rm -f "$W"/*
  echo "  restore took $(( $(date +%s) - t0 )) s ($(du -sh $S/lineage/.repo 2>/dev/null | cut -f1) .repo, $(du -sh $S/ccache 2>/dev/null | cut -f1) ccache)"
  ;;
save)
  id=${3:?id}
  kinds=${KINDS:-repo ccache factory}
  # final save after an early one: .repo/factory are already up (the early set has COMPLETE)
  if [ -z "${KINDS:-}" ] && list "cache/$id-early/COMPLETE" 2>/dev/null | grep -q .; then
    kinds=ccache; echo "  early set $id-early holds .repo + factory — saving ccache only"
  fi
  step "build cache: save $kinds to gs://$B/cache/$id/"
  W=$S/cache-parts-$id; mkdir -p "$W"; rm -f "$W"/*
  t0=$(date +%s)
  for kind in $kinds; do
    case $kind in repo) base=$S/lineage dir=.repo ;; ccache) base=$S dir=ccache ;; factory) base=$S dir=factory ;; esac
    [ -d "$base/$dir" ] && tar -C "$base" -cf - "$dir" | split -b 2G -a 3 - "$W/$kind.tar."
  done
  [ -n "${TARRED:-}" ] && touch "$TARRED"   # tar done: the tree may change again
  echo "  parts ready after $(( $(date +%s) - t0 )) s: $(ls "$W" | wc -l)"
  [ -n "$(ls -A "$W")" ] || { echo "  nothing to save"; rmdir "$W"; exit 0; }
  export -f token; export B api md W id CACHE_TOKEN
  ls "$W" | xargs -P 8 -I{} bash -c 'f=$W/{}; m=$(python3 -c "import base64,hashlib,sys
h=hashlib.md5()
with open(sys.argv[1],\"rb\") as f:
    [h.update(b) for b in iter(lambda: f.read(1<<24), b\"\")]
print(base64.b64encode(h.digest()).decode())" "$f"); for t in 1 2 3 4; do
      curl -fsS -o /dev/null -X PUT -T "$f" -H "Authorization: Bearer $(token)" -H "Content-MD5: $m" \
        -H "x-goog-if-generation-match: 0" "$api/$B/cache/$id/{}" && { rm -f "$f"; exit 0; }; sleep 20; done; echo "  upload failed: {}"; exit 1' \
    || { echo "  cache upload incomplete — no COMPLETE marker (next build starts fresh or uses an older set)"; rm -rf "$W"; exit 0; }
  rm -rf "$W"
  size=$(list "cache/$id/" | wc -l)
  date -u +%FT%TZ > "/tmp/COMPLETE-$id"
  curl -fsS -o /dev/null -X PUT -T "/tmp/COMPLETE-$id" -H "Authorization: Bearer $(token)" -H "x-goog-if-generation-match: 0" \
    "$api/$B/cache/$id/COMPLETE" && echo "  saved $id ($size parts) in $(( $(date +%s) - t0 )) s"
  rm -f "/tmp/COMPLETE-$id"
  ;;
*) echo "usage: cache.sh restore BUCKET | [KINDS=… TARRED=…] save BUCKET ID"; exit 2 ;;
esac
exit 0
