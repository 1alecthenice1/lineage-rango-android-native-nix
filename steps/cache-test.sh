#!/usr/bin/env bash
# Round trip of vm/cache.sh against the real bucket with a few MB of dummy data, from the build host (no VM):
# early save (.repo + factory, as vm/early-cache.sh) → final save (must skip to ccache only) →
# restore into an empty tree → identical? The test sets are removed again in any case (their
# ids sort after real build ids, so a real VM would otherwise restore them).
#   ./steps/cache-test.sh
set -uo pipefail
. "$(dirname "$0")/lib.sh"
t=$(mktemp -d)
id=zz-cachetest-$(date -u +%Y%m%dT%H%M%S)
cleanup() {
  for s in "$id" "$id-early"; do
    gcloud storage rm -r -q "gs://$BUCKET/cache/$s/" >/dev/null 2>&1
    gcloud storage ls "gs://$BUCKET/cache/$s/" >/dev/null 2>&1 && echo "✗ test set still there: gs://$BUCKET/cache/$s/" || echo "  test set $s removed"
  done
  rm -rf "$t"
}
trap cleanup EXIT
mkdir -p "$t/a/lineage/.repo/projects/x" "$t/a/ccache/0" "$t/a/factory" "$t/b"
head -c 3000000 /dev/urandom > "$t/a/lineage/.repo/projects/x/pack"
echo hello > "$t/a/ccache/0/obj"
head -c 1000000 /dev/urandom > "$t/a/factory/f.zip"
CACHE_TOKEN=$(gcloud auth print-access-token) || fail "no gcloud token"
[ ${#CACHE_TOKEN} -gt 50 ] || fail "empty gcloud token"
export CACHE_TOKEN
SRC=$t/a KINDS="repo factory" TARRED=$t/tarred timeout 300 bash vm/cache.sh save "$BUCKET" "$id-early" || fail "early save"
[ -f "$t/tarred" ] || fail "early save did not signal TARRED"
gcloud storage ls "gs://$BUCKET/cache/$id-early/COMPLETE" >/dev/null 2>&1 || fail "no COMPLETE marker after the early save"
SRC=$t/a timeout 300 bash vm/cache.sh save "$BUCKET" "$id" || fail "save"
gcloud storage ls "gs://$BUCKET/cache/$id/COMPLETE" >/dev/null 2>&1 || fail "no COMPLETE marker after save"
got=$(gcloud storage ls "gs://$BUCKET/cache/$id/" | sed 's|.*/||' | LC_ALL=C sort | tr '\n' ' ')
[ "$got" = "COMPLETE ccache.tar.aaa " ] || fail "final save should hold only ccache after an early save, has: $got"
SRC=$t/b timeout 300 bash vm/cache.sh restore "$BUCKET" || fail "restore"
for d in lineage ccache factory; do diff -r "$t/a/$d" "$t/b/$d" >/dev/null || fail "$d differs after the round trip"; done
[ -z "$(ls -A "$t/b/cache-parts" 2>/dev/null)" ] || fail "parts left behind"
ls -d "$t"/a/cache-parts* >/dev/null 2>&1 && fail "save left part dirs behind"
ok "cache round trip identical (.repo + factory from the early set, ccache from the final one)"
