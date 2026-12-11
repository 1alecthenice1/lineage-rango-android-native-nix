#!/usr/bin/env bash
# Drop build-cache sets no restore would use (vm/cache.sh; the VM can only create, the build host deletes).
# Kept: per kind (repo, ccache, factory) the newest COMPLETE set holding it — e.g. a full set
# for ccache plus a newer early set (<id>-early) for .repo + factory. Unfinished sets (no
# COMPLETE) go too, except the newest one, which may still be uploading.
#   ./steps/cache-prune.sh           (also run by steps/after-build.sh after a fetched build)
set -uo pipefail
. "$(dirname "$0")/lib.sh"
objs=$(gcloud storage ls -r "gs://$BUCKET/cache/**" 2>/dev/null) || { echo "  build cache: empty"; exit 0; }
# script via -c: stdin carries the listing (a heredoc for the script would replace it)
py=$(cat <<'PYEND'
import re, sys
pre = f"gs://{sys.argv[1]}/cache/"
sets = {}
for line in sys.stdin:
    line = line.strip()
    if not line.startswith(pre): continue
    sid, _, name = line[len(pre):].partition("/")
    s = sets.setdefault(sid, {"complete": False, "kinds": set()})
    if name == "COMPLETE": s["complete"] = True
    m = re.match(r"(repo|ccache|factory)\.tar\.[a-z]{3}$", name)
    if m: s["kinds"].add(m.group(1))
t = lambda sid: (sid.split("-")[1] if "-" in sid else "", sid)   # same order as vm/cache.sh
done = sorted((i for i in sets if sets[i]["complete"]), key=t, reverse=True)
keep = {}
for kind in ("repo", "ccache", "factory"):
    for i in done:
        if kind in sets[i]["kinds"]:
            keep.setdefault(i, []).append(kind); break
pending = sorted((i for i in sets if not sets[i]["complete"]), key=t)
if pending and (not done or t(pending[-1]) > t(done[0])):
    keep.setdefault(pending[-1], []).append("unfinished")
for i in sets:
    print(("keep:" + ",".join(keep[i]) if i in keep else "drop") + " " + i)
PYEND
)
plan=$(python3 -I -c "$py" "$BUCKET" <<<"$objs") || fail "cache plan"
while read -r what id; do
  case $what in
    drop) gcloud storage rm -r -q "gs://$BUCKET/cache/$id/" >/dev/null 2>&1 && echo "  build cache: dropped $id" ;;
    keep*) echo "  build cache: kept $id (${what#keep:}, $(gcloud storage du -s "gs://$BUCKET/cache/$id/" 2>/dev/null | awk '{printf "%.0f GB", $1/1e9}'))" ;;
  esac
done <<<"$plan"
