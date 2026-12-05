#!/usr/bin/env bash
# Everything between "build started" and "ready to sign", unattended (2026-12-05):
# wait for the VM's build → fetch.sh into builds/<date>-build<N> → check-build.sh
# → delete the VM (only when the check passed) → one phone notification (ntfy).
#   ./steps/after-build.sh [N]     N = build number (default: extras/media/bootanimation.seed)
# Runs in the background by itself (log: builds/after-build-<N>.log); start it
# right after steps/build.sh. On a failed build or check the VM is KEPT (log
# lines / SYNC=0 incremental rebuild) — delete it with steps/vm-delete.sh.
set -uo pipefail
self=$(realpath "$0")
. "$(dirname "$0")/lib.sh"
N=${1:-$(cut -d' ' -f1 extras/media/bootanimation.seed 2>/dev/null)}
[[ "$N" =~ ^[0-9]+$ ]] || fail "usage: $0 <build number>"
builds=$HOME/phone/rango/builds
log=$builds/after-build-$N.log
mkdir -p "$builds"
if [ -z "${AFTER_BUILD_CHILD:-}" ]; then
  AFTER_BUILD_CHILD=1 setsid nohup "$self" "$N" >> "$log" 2>&1 < /dev/null &
  ok "watching build $N in the background — tail -f $log"; exit 0
fi
exec 9>"$builds/.after-build.lock"; flock -n 9 || fail "another after-build is running"
say() { printf '%s  %s\n' "$(date +%H:%M:%S)" "$*"; }
notify() {  # prio title message — host + step names only, never log contents
  command -v ntfy-send >/dev/null && ntfy-send -p "$1" -t package "$2" "$3" || say "(ntfy failed)"
  say "NOTIFY: $2 — $3"
}

# ---- 1. wait for the build -----------------------------------------------------------
# bucket hand-off (2026-12-05): the VM uploads to gs://$BUCKET/<prefix> and writes READY
# (or FAILED) last; build.sh recorded the prefix. Without a record (a build started by an
# older build.sh) the output is fetched from the VM over SSH as before.
prefix=$(cat "$builds/.prefix-$N" 2>/dev/null)
say "build $N: waiting for the VM's build to finish${prefix:+ (→ gs://$BUCKET/$prefix)}"
fails=0
while :; do
  if [ -n "$prefix" ]; then
    gcloud storage cat "gs://$BUCKET/$prefix/READY" >/dev/null 2>&1 && { say "build finished and uploaded"; break; }
    if gcloud storage cat "gs://$BUCKET/$prefix/FAILED" >/dev/null 2>&1; then
      notify 5 "LineageOS build $N failed" "build.log in gs://$BUCKET/$prefix; VM kept (./steps/build.sh status)."; exit 1
    fi
  fi
  st=$(vm_ssh 'if tmux has-session -t build 2>/dev/null; then echo running
                elif grep -q "^=== .* DONE" /src/build.log 2>/dev/null; then echo done
                else echo "stopped $(grep "^===" /src/build.log 2>/dev/null | tail -1 | cut -c5-80)"; fi' 2>/dev/null)
  case "$st" in
    done) if [ -z "$prefix" ]; then say "build finished"; break; fi
          # session over, build DONE, but no READY: the upload failed (READY may land late: one more look)
          sleep 30; gcloud storage cat "gs://$BUCKET/$prefix/READY" >/dev/null 2>&1 && { say "build finished and uploaded"; break; }
          notify 4 "LineageOS build $N: upload failed" "build done but no READY in gs://$BUCKET/$prefix. VM kept: rerun the upload or PREFIX= ./steps/fetch.sh over SSH."; exit 1 ;;
    running) fails=0 ;;
    stopped*) notify 5 "LineageOS build $N failed" "stopped during: ${st#stopped }. VM kept (./steps/build.sh status)."; exit 1 ;;
    *) fails=$((fails + 1))
       if ! gcloud compute instances describe "$NAME" --zone "$ZONE" >/dev/null 2>&1; then
         notify 5 "LineageOS build $N: VM gone" "the build VM no longer exists (spot preemption?) — start over."; exit 1
       fi
       # the VPN reconnected → new address the firewall doesn't know yet
       [ $((fails % 3)) = 0 ] && { say "SSH failing ($fails×), re-allowing the build host's address"; fw_allow_pro; }
       [ "$fails" -ge 30 ] && { notify 4 "LineageOS build $N: VM unreachable" "no SSH for an hour; VM still exists (costs!)."; exit 1; } ;;
  esac
  sleep 120
done

# ---- 2. fetch ---------------------------------------------------------------------------
dest=$builds/$(date +%F)-build$N
say "fetching into $dest"
s=$SECONDS
DEST=$dest PREFIX=$prefix ./steps/fetch.sh || { notify 4 "LineageOS build $N: fetch failed" "VM kept; rerun: DEST=$dest PREFIX=$prefix ./steps/fetch.sh"; exit 1; }
say "fetch took $(( (SECONDS - s) / 60 )) min"

# ---- 3. check ---------------------------------------------------------------------------
if ! ./steps/check-build.sh "$dest"; then
  notify 4 "LineageOS build $N: check failed" "fetched to $dest, check-build.sh found missing items (log: $log). VM kept."
  exit 1
fi

# ---- 4. VM away, phone told -------------------------------------------------------------
./steps/vm-delete.sh || { notify 4 "LineageOS build $N ready, VM NOT deleted" "check passed; vm-delete failed — run steps/vm-delete.sh (costs!)."; exit 1; }
notify 3 "LineageOS build $N ready to sign" "checks passed, VM deleted. cd ~/.cache/sign-native-wt && ./steps/sign-native.sh $dest"
