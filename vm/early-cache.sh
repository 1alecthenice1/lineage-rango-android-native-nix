#!/usr/bin/env bash
# Early build-cache save (2026-12-06: build 29 was preempted 10 min before the end and lost its
# whole 15-min sync). Started in the background on the VM host by the tmux command of
# steps/build.sh, next to remote-build.sh:
#   early-cache.sh <bucket> <set id>
# Arms /src/.early-cache-armed; remote-build.sh touches /src/.repo-synced after "pin the exact
# source revisions" and then waits (≤ 20 min) for /src/.repo-tarred before patching. This script
# runs `cache.sh save` for .repo + factory image as set <id>-early: tar → TARRED → upload
# (parallel to the compile) → COMPLETE. Never fatal for the build. Log: /src/cache-early.log.
set -uo pipefail
B=${1:?bucket} id=${2:?set id}
rm -f /src/.repo-synced /src/.repo-tarred
touch /src/.early-cache-armed
trap 'touch /src/.repo-tarred; rm -f /src/.early-cache-armed' EXIT   # never leave the build waiting
for _ in $(seq 720); do [ -f /src/.repo-synced ] && break; sleep 15; done   # ≤ 3 h
[ -f /src/.repo-synced ] || { echo "early cache: no sync seen — skipped"; exit 0; }
podman run --rm --userns=keep-id --network host -e KINDS="repo factory" -e TARRED=/src/.repo-tarred \
  -v /src:/src lineage-env bash /src/cache.sh save "$B" "$id-early"
