#!/usr/bin/env bash
# Before a build: do our apps survive being opened on the real phone? (build 28 shipped Bench
# crashing at every launch — its background job was added after the dev copy had been tried.)
#   ./steps/smoke-test.sh            build the dev copies, install, open every screen, check, remove
#   ./steps/smoke-test.sh --keep     … and leave the dev copies installed
#   ONLY=bench ./steps/smoke-test.sh only that app (artfeed | bench | read | rounds | nixbridge)
# Per app: dev copy built from the working tree (steps/<app>-dev.sh build), installed next to the
# system app (own package name *.dev), RUN_COMMAND granted where the app needs it, each screen
# started; after SETTLE seconds: process still alive, no FATAL EXCEPTION / ANR for it in the log.
# Phone: booted, unlocked (screens need the foreground), USB debugging on.
# Not covered: system-only paths (abstract sockets, the shared Claude server with several apps,
# privileged permissions) — those are checked after the build by steps/eval-build.sh.
set -uo pipefail
. "$(dirname "$0")/lib.sh"
cd "$(dirname "$0")/.." || exit 1
keep=0; [ "${1:-}" = --keep ] && keep=1
SETTLE=${SETTLE:-8}
[ "$(adb devices | grep -c 'device$')" = 1 ] || fail "need exactly one booted phone on adb"
[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] || fail "phone still booting"
adb shell dumpsys window 2>/dev/null | grep 'mDreamingLockscreen=true\|isKeyguardShowing=true' >/dev/null \
  && fail "unlock the phone first (screens need the foreground)"

# app : dev script : dev package : screens (activity class names) : grant RUN_COMMAND?
apps=(
  "ArtFeed:artfeed:lineage.rango.artfeed.dev:lineage.rango.artfeed.PreviewActivity,lineage.rango.artfeed.SkyPreviewActivity:yes"
  "Bench:bench:lineage.rango.bench.dev:lineage.rango.bench.BenchActivity,lineage.rango.bench.DocsActivity:yes"
  "ReadClaude:read:lineage.rango.read.dev:lineage.rango.read.ReadActivity:yes"
  "Rounds:rounds:lineage.rango.rounds.dev:lineage.rango.rounds.RoundsActivity:no"
  "NixBridge:nixbridge:lineage.rango.nixbridge.dev:lineage.rango.nixbridge.StatusActivity,lineage.rango.nixbridge.WorkstationActivity,lineage.rango.nixbridge.SearchActivity:yes"
)
apk_of() { case $1 in artfeed) echo ~/.cache/artfeed-dev/ArtFeed-dev.apk;; bench) echo ~/.cache/bench-dev/Bench-dev.apk;;
                      read) echo ~/.cache/read-dev/ReadClaude-dev.apk;; rounds) echo ~/.cache/rounds-dev/Rounds-dev.apk;;
                      nixbridge) echo ~/.cache/nixbridge-dev/NixBridge-dev.apk;; esac; }

bad=0
installed=()
cleanup() {
  [ $keep = 1 ] && return
  for p in "${installed[@]}"; do adb uninstall "$p" >/dev/null 2>&1 && echo "  removed $p"; done
}
trap cleanup EXIT

for a in "${apps[@]}"; do
  IFS=: read -r name script pkg screens grant <<<"$a"
  [ -n "${ONLY:-}" ] && [ "$ONLY" != "$script" ] && continue
  echo "== $name"
  if ! ./steps/$script-dev.sh build >/tmp/smoke-$script.log 2>&1; then
    printf '\033[31m✗ %s: dev build failed (tail /tmp/smoke-%s.log)\033[0m\n' "$name" "$script"; bad=$((bad+1)); continue
  fi
  adb install -r "$(apk_of "$script")" >/dev/null 2>&1 || { printf '\033[31m✗ %s: install failed\033[0m\n' "$name"; bad=$((bad+1)); continue; }
  installed+=("$pkg")
  [ "$grant" = yes ] && adb shell pm grant "$pkg" com.termux.nix.permission.RUN_COMMAND 2>/dev/null
  adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS 2>/dev/null
  IFS=, read -ra acts <<<"$screens"
  for act in "${acts[@]}"; do
    adb logcat -c
    adb shell am force-stop "$pkg"
    adb shell am start -W -n "$pkg/$act" >/dev/null 2>&1
    sleep "$SETTLE"
    log=$(adb logcat -d 2>/dev/null | tr -d '\r')
    crash=$(echo "$log" | grep -A3 'FATAL EXCEPTION' | grep -B1 -A2 "Process: $pkg" | grep -m1 -E 'Exception|Error' )
    anr=$(echo "$log" | grep -m1 "ANR in $pkg")
    alive=$(adb shell pidof "$pkg" | tr -d '\r')
    short=${act##*.}
    if [ -n "$crash" ] || [ -n "$anr" ]; then
      printf '\033[31m✗ %s %s: %s\033[0m\n' "$name" "$short" "${crash:-$anr}"; bad=$((bad+1))
    elif [ -z "$alive" ]; then
      printf '\033[31m✗ %s %s: process gone after %s s (no crash logged)\033[0m\n' "$name" "$short" "$SETTLE"; bad=$((bad+1))
    else
      ok "$name $short: opened, alive after ${SETTLE} s"
    fi
  done
  adb shell am force-stop "$pkg"
done
adb shell input keyevent KEYCODE_HOME
if [ $bad = 0 ] && [ -z "${ONLY:-}" ]; then
  # prebuild-check wants a full pass newer than the last change in extras/
  mkdir -p ~/.cache/lineage-rango && date -u +%FT%TZ > ~/.cache/lineage-rango/smoke-test.ok
fi
[ $bad = 0 ] && ok "smoke test passed" || fail "$bad problem(s) — fix before building"
