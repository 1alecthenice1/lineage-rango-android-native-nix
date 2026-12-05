#!/usr/bin/env bash
# Start / watch the LineageOS build on the VM (tmux session "build", log
# /src/build.log; survives SSH drops and spot stop/start = rerun resumes).
# BUILD_ENV=container (default): in the Ubuntu container from vm/Containerfile
# (rootless podman, /src mounted); BUILD_ENV=fhs: in the NixOS aosp-env.
#   ./steps/build.sh          start (or reattach if running)
#   ./steps/build.sh status   last log lines
#   SYNC=0 ./steps/build.sh   rebuild on the same VM without repo sync (incremental)
#   APT_SNAPSHOT= ./steps/build.sh   container packages from the live Ubuntu mirror instead of the
#                             dated snapshot (when snapshot.ubuntu.com is slow)
set -uo pipefail
. "$(dirname "$0")/lib.sh"
case "${1:-start}" in
  status) vm_ssh 'tail -c 20000 /src/build.log | tr "\r" "\n" | grep -v "^\s*$" | tail -n 15; echo; grep "^===" /src/build.log | tail -4' ;;
  start)
    ./steps/tailnet-fetch.sh || fail "tailnet binaries (steps/tailnet-fetch.sh)"
    # per-build boot animation (steps/bootanim.sh <n>): the untracked zip must be the
    # one bootanimation.seed records
    read -r seed sum < extras/media/bootanimation.seed 2>/dev/null || fail "no extras/media/bootanimation.seed — run steps/bootanim.sh <build number>"
    [ "$(sha256sum extras/media/bootanimation.zip 2>/dev/null | cut -d' ' -f1)" = "$sum" ] \
      || fail "extras/media/bootanimation.zip is not seed $seed's — run steps/bootanim.sh <build number>"
    ok "boot animation: seed $seed"
    # each build (also each SYNC=0 rebuild) gets its own bucket prefix; after-build reads it
    prefix="build$seed/$(date -u +%Y%m%dT%H%M%SZ)"
    prefix_file=$HOME/phone/rango/builds/.prefix-$seed; mkdir -p "${prefix_file%/*}"
    gcloud storage buckets describe "gs://$BUCKET" >/dev/null 2>&1 || fail "no bucket gs://$BUCKET — run steps/bucket-setup.sh"
    rsync -a --delete -e "ssh ${SSH_OPTS[*]}" vm/remote-build.sh vm/upload.sh vm/Containerfile patches extras "builder@$(vm_ip):/src/" || fail "copy"
    if [ "${BUILD_ENV:-container}" = container ]; then
      # same uid inside (keep-id) so /src stays builder-owned; HOME on /src
      # seccomp unconfined: Bazel's linux-sandbox (kernel build) creates nested namespaces;
      # no pids limit + host ulimits: podman's default 2048 pids broke 56 parallel javac/turbine
      run='mkdir -p /src/home /src/ctx && podman build -q '"${APT_SNAPSHOT+--build-arg APT_SNAPSHOT=$APT_SNAPSHOT}"' -t lineage-env -f /src/Containerfile /src/ctx >/dev/null && podman run --rm --userns=keep-id --security-opt seccomp=unconfined --pids-limit=-1 --ulimit host -e HOME=/src/home -e SYNC='"${SYNC:-1}"' -v /src:/src -w /src lineage-env bash /src/remote-build.sh'
      # then hand the output to the bucket (vm/upload.sh; --network host: metadata server)
      up='podman run --rm --userns=keep-id --network host -v /src:/src lineage-env bash /src/upload.sh '"$BUCKET $prefix"
    else
      run='aosp-env /src/remote-build.sh'
      up='aosp-env bash /src/upload.sh '"$BUCKET $prefix"
    fi
    # (an explicit if: the old `has-session && echo || … && tmux new` also ran the rest when running)
    st=$(vm_ssh "if tmux has-session -t build 2>/dev/null; then echo running; else
            { [ ! -s /src/build.log ] || mv /src/build.log /src/build.log.\$(date +%s); } &&
            echo $prefix > /src/build-prefix &&
            tmux new -d -s build 'set -o pipefail; ( $run ) 2>&1 | tee -a /src/build.log; rc=\$?; ( $up \$rc ) 2>&1 | tee -a /src/build.log' && echo started; fi") || fail "start"
    [ "$st" = running ] && { ok "already running (gs://$BUCKET/$(cat "$prefix_file" 2>/dev/null))"; exit 0; }
    [ "$st" = started ] || fail "start ($st)"
    echo "$prefix" > "$prefix_file"
    ok "output goes to gs://$BUCKET/$prefix (READY or FAILED last)"
    ok "build running in tmux on the VM — ./steps/build.sh status; then ./steps/after-build.sh (fetch, check, VM delete, phone notice)" ;;
  *) fail "usage: $0 [start|status]" ;;
esac
