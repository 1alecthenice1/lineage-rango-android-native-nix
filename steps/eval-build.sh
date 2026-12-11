#!/usr/bin/env bash
# After installing a build (and update.sh verify): how healthy is it, and are this build's
# pieces alive? Read-only on the phone — nothing is changed, no screenshots.
#   ./steps/eval-build.sh [N]     N = build number (default: the newest builds/*-buildN)
# Report → ~/phone/rango/builds/<date>-buildN/eval.txt (also printed).
# Covers: boot (completed, uptime, system_server restarts), crashes/ANRs/tombstones since
# boot (dropbox), SELinux denials since boot grouped by domain → target, our apps (installed,
# version path, restricted networking), What's new notification, Nix side (art-ask shared
# server, TPU embedding server). The manual feature
# checklist for the build is printed at the end.
set -uo pipefail
. "$(dirname "$0")/lib.sh"
builds=$HOME/phone/rango/builds
if [ -n "${1:-}" ]; then d=$(ls -d "$builds"/*-build"$1" 2>/dev/null | tail -1)
else d=$(ls -d "$builds"/*-build* | sort -t d -k3 -n | tail -1); fi
[ -n "$d" ] && [ -d "$d" ] || fail "no build folder"
n=${d##*-build}
[ "$(adb devices | grep -c 'device$')" = 1 ] || fail "need exactly one booted phone on adb"
out=$d/eval.txt
exec > >(tee "$out") 2>&1
sh() { adb shell "$@" 2>/dev/null | tr -d '\r'; }
echo "build $n evaluation — $(date -u '+%F %T') UTC"
echo
echo "== boot"
echo "build date:   $(sh getprop ro.build.date)"
echo "boot done:    $(sh getprop sys.boot_completed)   uptime: $(sh uptime -p 2>/dev/null || sh uptime)"
boot_epoch=$(( $(sh date +%s) - $(sh cut -d. -f1 /proc/uptime) ))
echo "booted at:    $(date -u -d @"$boot_epoch" '+%F %T') UTC"
echo
echo "== crashes since boot (dropbox)"
sh dumpsys dropbox --print > /dev/null   # warm up
sh "dumpsys dropbox" | awk -v b="$(date -u -d @"$boot_epoch" '+%F %T')" '
  /^20[0-9][0-9]-/ { ts=$1" "$2; tag=$3; if (ts >= b && tag ~ /(crash|anr|TOMBSTONE|watchdog|wtf|native_crash|lowmem)/ && tag !~ /PROTO/) c[tag]++ }
  END { for (t in c) printf "  %-40s %d\n", t, c[t]; if (length(c)==0) print "  none" }'
# which processes crashed (first line of each crash/tombstone entry)
sh "dumpsys dropbox --print data_app_crash system_app_crash system_server_crash data_app_anr SYSTEM_TOMBSTONE" \
  | awk -v b="$(date -u -d @"$boot_epoch" '+%F %T')" '
    /^========================================/ {inblk=0}
    /^20[0-9][0-9]-[0-9-]+ [0-9:]+ / { inblk = (($1" "$2) >= b); tag=$3; next }
    inblk && /^(Process|Cmd line|pid: [0-9]+, tid: [0-9]+, name:|Subject):/ { sub(/^ +/,""); print "  " tag ": " $0; inblk=0 }' | sort | uniq -c | sort -rn | head -20
echo
echo "== SELinux denials since boot (logcat, deduplicated)"
den=$(adb logcat -d -b all 2>/dev/null | tr -d '\r' | grep -F 'avc:  denied' \
      | sed -E 's/.*avc:  denied  \{ ([^}]*) \}.*scontext=u:r:([^:]*):.*tcontext=u:(object_)?r:([^:]*):.*tclass=([a-z_]*).*/\2 → \4 \5 { \1}/' | sort | uniq -c | sort -rn)
if [ -n "$den" ]; then echo "$den" | head -25; else echo "  none in the log buffers"; fi
echo
echo "== our apps"
np=$(sh dumpsys netpolicy)
for p in lineage.rango.nixbridge lineage.rango.artfeed lineage.rango.read lineage.rango.bench lineage.rango.tailnet \
         org.lineageos.aperture com.android.messaging; do
  path=$(sh pm path "$p" | head -1 | sed 's/^package://')
  if [ -z "$path" ]; then printf '  %-26s not installed\n' "$p"; continue; fi
  uid=$(sh cmd package list packages -U "$p" | sed -n 's/.*uid://p' | head -1)
  eff=$(echo "$np" | grep -m1 "UID=$uid " | sed -n 's/.*effective=\([A-Z_|]*\).*/\1/p')
  net="network ok"; case "$eff" in *RESTRICTED_MODE*) net="NETWORK BLOCKED (restricted networking — allow it in Settings)";; esac
  [ -z "$eff" ] && net="network: no policy state (not running yet)"
  printf '  %-26s %s  — %s\n' "$p" "${path%/*}" "$net"
done
dev=$(sh pm list packages | sed -n 's/^package://p' | grep '\.dev$' | tr '\n' ' ')
[ -n "$dev" ] && echo "  dev copies still installed: $dev (uninstall: adb uninstall …)"
echo
echo "== What's new notification"
wn=$(sh dumpsys notification --noredact | grep -A30 "pkg=lineage.rango.nixbridge" | grep -m1 -oE "android.title=String \([^)]*\)")
[ -n "$wn" ] && echo "  posted: $wn" || echo "  not in the notification list (dismissed, or not posted — check: adb logcat -d | grep -i whatsnew)"
echo
echo "== Updater"
uri=$(sh getprop lineage.updater.uri)
echo "  lineage.updater.uri = ${uri:-unset}"
case "$uri" in
  https://updates.invalid*|"") echo "  (no update server in this build)" ;;
  https://*) host=${uri#https://}; host=${host%%/*}; h=${host%%:*}; port=${host##*:}
             if adb shell "toybox nc -w 4 $h $port </dev/null" >/dev/null 2>&1; then echo "  server port reachable from the phone ($host)"
             else echo "  SERVER NOT REACHABLE from the phone ($host) — tailnet up? the build host's rango-updates running?"; fi ;;
esac
echo
echo "== Nix side"
ps=$(sh ps -A -o USER,ARGS)
for pat in "art-ask.py --shared" "tpu-embed -q" "ws-agent" "tailscaled"; do
  if echo "$ps" | grep -qF -- "$pat"; then echo "  running: $pat"; else echo "  not running: $pat (may start on demand)"; fi
done
echo
echo "== manual checks for build $n"
case "$n" in
  28) cat <<'EOF'
  [ ] What's new notification after the update → opens the build 28 page
  [ ] Bench (allow its network access if blocked above): feed loads, cards ranked; Explain on a card (Claude);
      Themes; Connections (needs a few saves); Try it → Workstation opens an experiment folder; Listen
  [ ] Read with Claude: Pick an image with writing → transcription; Add another page (2 pages);
      Read screen tile (add in quick settings) on any screen
  [ ] Camera (Aperture): Read mode → boxes over writing; tap a box → Read with Claude opens on that region
  [ ] Art feed: Tell me more / Read the text still work (shared art-ask server)
  [ ] Workstation: open, chat, a remote tab; kill the agent → it restarts by itself
  [ ] Tailnet: ./steps/tailnet-test.sh
EOF
  ;;
  29) cat <<'EOF'
  [ ] What's new: build 29 page (Messaging, updates over the air, icons, privacy)
  [ ] Messaging look: dark Everforest list, a conversation, settings (bubbles readable?)
  [ ] Copy code: a one-time code SMS → "Copy 123456" in the notification → paste
  [ ] Send later: long-press Send → pick a time 2 min ahead → it arrives; one scheduled across a
      reboot still goes out; the bar above the compose box lists it (Send now / Edit / Cancel)
  [ ] Scam warning: SMS with a fake toll/parcel link from a number NOT in contacts → ⚠ in notification +
      bubble, link not tappable; long-press → Not a scam → warning gone; Mark as scam works too
  [ ] Read with Claude: long-press a picture in a conversation
  [ ] Updater: Settings → System → Updater → check for updates reaches the build host (no error)
  [ ] Icons: Nix bridge (arch bridge), Photo search, calm Workstation icon on the home screen
  [ ] Bench opens (build 28 crashed); art feed Tell me more works without `art-askd stop`
  [ ] Camera Read mode: "Starting the text finder…" then boxes
EOF
  ;;
  30) cat <<'EOF'
  [ ] What's new: build 30 page
  [ ] Updater: first update over the air: Settings > System > Updater shows the new screen (Build 30
      on this phone, Check now, Up to date); later builds: Download/Install + What's new from the build host
  [ ] Update settings page (switches, Daily/Weekly/Monthly chips)
  [ ] Wallpaper: Wallpapers > Live wallpapers > Sky (thumbnail = watercolour) > settings gear opens
      the preview; set it > watercolour washes drift on the home screen
  [ ] System colours: Quick Settings / Settings / keyboard accents sage green after setting Sky
      (dumpsys wallpaper: isColorExtracted=true)
  [ ] Bench: an EEVblog card > Opening post + links + Latest reply + pages; Explain works
EOF
  ;;
  *) echo "  (no checklist for build $n)";;
esac
echo
echo "report: $out"
