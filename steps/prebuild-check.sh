#!/usr/bin/env bash
# Before starting a build: everything that can be checked without the 2-hour build.
#   ./steps/prebuild-check.sh [previous build dir]     (default: newest ~/phone/rango/builds/*)
# Sections (✓ ok, ! worth a look, ✗ fix before building):
#  1 repo        committed + pushed (build.sh copies the working tree, but the record
#                should match what was built)
#  2 scripts     bash -n on every shell script, shellcheck warnings, Python compiles
#  3 ArtFeed     compiles (-Werror) on the build host, every privileged permission is in the
#                privapp XML, API keys present, self-test log from today
#  4 extras      every file extras.mk copies exists
#  5 upstream    device tree still targets our factory image (else extraction misses
#                blobs, README finding 1); factory image still downloadable; per
#                patched project: commits upstream since the previous build, and
#                whether they touch files our patches touch
#  6 patches     every patch applied with `git am --3way` onto today's upstream heads
#                (on the build VM if it runs — fast — else skipped with a note)
#  7 export      public export still has no personal terms
# Exit status 1 if any ✗.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
G='\033[32m'; Y='\033[33m'; R='\033[31m'; N='\033[0m'
bad=0; warn=0
ok()   { printf "${G}✓ %s${N}\n" "$*"; }
note() { printf "${Y}! %s${N}\n" "$*"; warn=$((warn+1)); }
err()  { printf "${R}✗ %s${N}\n" "$*"; bad=$((bad+1)); }
sec()  { printf '\n── %s ──\n' "$*"; }
pkg()  { nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." "nixpkgs#$1"; }
# newest build dir that has a pinned manifest (not test dirs like test-sign/)
prev=${1:-$(ls -td "$HOME"/phone/rango/builds/*/manifest-pinned.xml 2>/dev/null | head -1 | xargs -r dirname)}
prev=${prev%/}
pinned=$prev/manifest-pinned.xml
scratch=$(mktemp -d); trap 'rm -rf "$scratch"' EXIT

sec "1 repo"
if [ -z "$(git status --porcelain --untracked-files=no)" ]; then ok "working tree clean"
else err "uncommitted changes:"; git status --short --untracked-files=no | sed 's/^/    /'; fi
git fetch -q origin 2>/dev/null
ahead=$(git rev-list --count origin/main..HEAD 2>/dev/null || echo "?")
[ "$ahead" = 0 ] && ok "pushed (HEAD $(git rev-parse --short HEAD))" || note "$ahead commit(s) not pushed"

sec "2 scripts"
mapfile -t shs < <(git ls-files '*.sh')
n=0; for f in "${shs[@]}"; do bash -n "$f" 2>"$scratch/e" || { err "bash -n $f: $(head -1 "$scratch/e")"; n=1; }; done
[ "$n" = 0 ] && ok "bash -n: ${#shs[@]} scripts parse"
sc=$(pkg shellcheck.bin 2>/dev/null)/bin/shellcheck
if [ -x "$sc" ]; then
  "$sc" -S warning -f gcc "${shs[@]}" > "$scratch/sc" 2>/dev/null
  c=$(wc -l < "$scratch/sc")
  [ "$c" = 0 ] && ok "shellcheck: no warnings" || {
    note "shellcheck: $c warning(s) (first 8; full list: shellcheck -S warning \$(git ls-files '*.sh'))"
    head -8 "$scratch/sc" | sed 's/^/    /'; }
fi
mapfile -t pys < <(git ls-files '*.py')
n=0; for f in "${pys[@]}"; do python3 -I -c 'import ast,sys; ast.parse(open(sys.argv[1]).read(), sys.argv[1])' "$f" 2>"$scratch/e" ||
  { err "python $f: $(tail -1 "$scratch/e")"; n=1; }; done
[ "$n" = 0 ] && ok "python: ${#pys[@]} files parse"

sec "3b NixBridge"
if ./steps/nixbridge-dev.sh build > "$scratch/nb" 2>&1; then ok "compiles with -Werror (javac, d8, aapt2)"
else err "NixBridge build failed:"; tail -15 "$scratch/nb" | sed 's/^/    /'; fi
man=extras/NixBridge/AndroidManifest.xml; priv=extras/NixBridge/privapp-permissions-lineage.rango.nixbridge.xml
dflt=extras/NixBridge/default-permissions-lineage.rango.nixbridge.xml
n=0
# normal-protection permissions: granted at install, need no list
bnormal="INTERNET ACCESS_NETWORK_STATE USE_BIOMETRIC NFC ACCESS_WIFI_STATE CHANGE_WIFI_STATE RECEIVE_BOOT_COMPLETED"
# runtime permissions the user grants on the bridge's status screen (ASK) — deliberately
# NOT pre-granted: mic, location, nearby devices stay visible user decisions (build 17)
bask="RECORD_AUDIO ACCESS_FINE_LOCATION BLUETOOTH_SCAN NEARBY_WIFI_DEVICES"
for p in $(grep -o 'uses-permission android:name="android.permission.[A-Z_]*"' "$man" | sed 's/.*permission\.\([A-Z_]*\)"/\1/'); do
  case " $bnormal " in *" $p "*) continue ;; esac
  if case " $bask " in *" $p "*) true ;; *) false ;; esac; then
    grep -q "android.permission.$p\"" "$dflt" && { err "$p is pre-granted in default-permissions — it should stay a user decision (status screen)"; n=1; }
    continue
  fi
  grep -q "android.permission.$p\"" "$priv" "$dflt" || { err "$p neither in the privapp XML (privileged) nor default-permissions (runtime)"; n=1; }
done
[ "$n" = 0 ] && ok "every permission is listed (privapp XML or default-permissions)"
grep -q '^PRODUCT_PACKAGES += NixBridge' extras/extras.mk && ok "in PRODUCT_PACKAGES" || err "NixBridge not in extras.mk PRODUCT_PACKAGES"

sec "3 ArtFeed"
if ./steps/artfeed-dev.sh build > "$scratch/af" 2>&1; then ok "compiles with -Werror (javac, d8, aapt2)"
else err "ArtFeed build failed:"; tail -15 "$scratch/af" | sed 's/^/    /'; fi
man=extras/ArtFeed/AndroidManifest.xml; priv=extras/ArtFeed/privapp-permissions-lineage.rango.artfeed.xml
normal="INTERNET ACCESS_NETWORK_STATE SET_WALLPAPER RECEIVE_BOOT_COMPLETED"   # normal-protection: need no grant
n=0
for p in $(grep -o 'uses-permission android:name="android.permission.[A-Z_]*"' "$man" | sed 's/.*permission\.\([A-Z_]*\)"/\1/'); do
  case " $normal " in *" $p "*) continue ;; esac
  grep -q "android.permission.$p\"" "$priv" || { err "privileged $p not in $(basename "$priv") (the app would not boot-verify)"; n=1; }
done
[ "$n" = 0 ] && ok "privileged permissions all listed in the privapp XML"
keys=extras/ArtFeed/res/values/keys.xml
for k in $(grep -o 'name="[a-z_]*_key"' "$keys" | sed 's/name="\(.*\)"/\1/'); do
  v=$(sed -n "s/.*name=\"$k\"[^>]*>\([^<]*\)<.*/\1/p" "$keys")
  [ -n "$v" ] && ok "key $k set (${#v} chars)" || note "key $k empty — that source stays off"
done
st=$HOME/.cache/artfeed-dev/selftest.log
if [ -f "$st" ] && grep -q '^DONE' "$st"; then
  age=$(( ($(date +%s) - $(stat -c %Y "$st")) / 3600 ))
  issues=$(grep -c '^ISSUE' "$st")
  if [ -n "$(find extras/ArtFeed -type f -newer "$st" -print -quit)" ]; then note "ArtFeed changed after the last self-test — rerun: ./steps/artfeed-dev.sh selftest"
  else ok "self-test ${age} h old, after the last ArtFeed change, $issues issue line(s)"; fi
else note "no ArtFeed self-test log — run ./steps/artfeed-dev.sh selftest (phone on USB)"; fi

# permissions the code needs but the manifest forgets (build 28: Bench crashed at launch —
# JobScheduler wants ACCESS_NETWORK_STATE for a job with a network constraint)
for m in extras/*/AndroidManifest.xml; do
  a=$(dirname "$m"); n=$(basename "$a")
  if grep -rqE 'setRequiredNetwork(Type)?\(' "$a/src" 2>/dev/null && ! grep -q 'android.permission.ACCESS_NETWORK_STATE' "$m"; then
    err "$n schedules a job with a network constraint but lacks ACCESS_NETWORK_STATE (crashes at schedule())"
  fi
  if grep -rqE 'setExact(AndAllowWhileIdle)?\(' "$a/src" 2>/dev/null && ! grep -qE 'USE_EXACT_ALARM|SCHEDULE_EXACT_ALARM' "$m"; then
    err "$n sets exact alarms but requests neither USE_EXACT_ALARM nor SCHEDULE_EXACT_ALARM"
  fi
done
ok "extras: job/alarm permissions declared where the code needs them"

# smoke test on the phone (steps/smoke-test.sh): a full pass after the last change in extras/
st=~/.cache/lineage-rango/smoke-test.ok
if [ ! -f "$st" ]; then err "no smoke test yet — run ./steps/smoke-test.sh (phone on USB, unlocked)"
elif [ -n "$(find extras -type f -not -path 'extras/media/*' -newer "$st" -print -quit)" ]; then err "extras/ changed after the last smoke test — rerun ./steps/smoke-test.sh"
else ok "smoke test passed $(cat "$st"), after the last change in extras/"; fi

n_seed=$(cut -d' ' -f1 extras/media/bootanimation.seed 2>/dev/null)
n_new=$(sed -n '1s/^# Build \([0-9]*\).*/\1/p' extras/NixBridge/res/raw/whatsnew.md 2>/dev/null)
[ -n "$n_seed" ] && [ "$n_new" = "$n_seed" ] && ok "What's new notes are for build $n_seed" \
  || err "extras/NixBridge/res/raw/whatsnew.md starts with build '${n_new:-?}', the build is $n_seed — update the notes"

# build container: Ubuntu snapshot verified against the pinned base image (steps/apt-snapshot.sh)
snap=$(sed -n 's/^ARG APT_SNAPSHOT=\(.*\)/\1/p' vm/Containerfile)
basedate=$(sed -n 's/^# base image created: \(.*\)/\1/p' vm/Containerfile | tr -d -)
if ! grep -qxF "# snapshot checked: $snap against base $(sed -n 's/^# base image created: //p' vm/Containerfile) (steps/apt-snapshot.sh)" vm/Containerfile; then
  err "Ubuntu snapshot $snap isn't verified for the base image — run ./steps/apt-snapshot.sh (or --bump)"
elif [ "${snap:0:8}" \< "$basedate" ]; then
  err "Ubuntu snapshot $snap is older than the base image ($basedate) — ./steps/apt-snapshot.sh --bump"
else
  ok "Ubuntu snapshot $snap verified against the base image ($basedate)"
fi
grep -q 'Acquire::https::Verify-Peer=false' vm/Containerfile && ! grep -q '^RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends ca-certificates' vm/Containerfile \
  && ok "nothing from the live Ubuntu mirror before the snapshot" || err "Containerfile installs from the live mirror before the snapshot (drift → 'held broken packages')"

sec "3c ReadClaude"
if ./steps/read-dev.sh build > "$scratch/rc" 2>&1; then ok "compiles with -Werror (javac, d8, aapt2)"
else err "ReadClaude build failed:"; tail -15 "$scratch/rc" | sed 's/^/    /'; fi
n=0
for p in $(grep -o 'uses-permission android:name="android.permission.[A-Z_]*"' extras/ReadClaude/AndroidManifest.xml | sed 's/.*permission\.\([A-Z_]*\)"/\1/'); do
  case "$p" in FOREGROUND_SERVICE|FOREGROUND_SERVICE_MEDIA_PROJECTION|CAMERA) ;; *) err "ReadClaude requests android.permission.$p — privileged ones need a privapp-permissions XML"; n=1 ;; esac
done
[ "$n" = 0 ] && ok "only normal + runtime framework permissions (foreground service for Read screen, camera for Live)"
grep -q 'com.termux.nix.permission.RUN_COMMAND' extras/ReadClaude/default-permissions-lineage.rango.read.xml \
  && ok "RUN_COMMAND pre-granted (default-permissions)" || err "ReadClaude: RUN_COMMAND not in default-permissions"
grep -q '^PRODUCT_PACKAGES += ReadClaude' extras/extras.mk && ok "in PRODUCT_PACKAGES" || err "ReadClaude not in extras.mk PRODUCT_PACKAGES"

sec "3d Bench"
if ./steps/bench-dev.sh build > "$scratch/bench" 2>&1; then ok "compiles with -Werror (javac, d8, aapt2)"
else err "Bench build failed:"; tail -15 "$scratch/bench" | sed 's/^/    /'; fi
for p in $(grep -o 'uses-permission android:name="android.permission.[A-Z_]*"' extras/Bench/AndroidManifest.xml | sed 's/.*permission\.\([A-Z_]*\)"/\1/'); do
  case "$p" in INTERNET|ACCESS_NETWORK_STATE|RECEIVE_BOOT_COMPLETED) ;; *) err "Bench requests android.permission.$p — privileged ones need a privapp-permissions XML" ;; esac
done
grep -q 'com.termux.nix.permission.RUN_COMMAND' extras/Bench/default-permissions-lineage.rango.bench.xml \
  && ok "RUN_COMMAND pre-granted (default-permissions)" || err "Bench: RUN_COMMAND not in default-permissions"
grep -q '^PRODUCT_PACKAGES += Bench' extras/extras.mk && ok "in PRODUCT_PACKAGES" || err "Bench not in extras.mk PRODUCT_PACKAGES"

sec "3e ClipSync"
if ./steps/clipsync-dev.sh build > "$scratch/clipsync" 2>&1; then ok "compiles with -Werror (javac, d8, aapt2)"
else err "ClipSync build failed:"; tail -15 "$scratch/clipsync" | sed 's/^/    /'; fi
# platform-signed: only the permissions it was designed with (docs/clipsync.md)
for p in $(grep -o 'uses-permission android:name="android.permission.[A-Z_]*"' extras/ClipSync/AndroidManifest.xml | sed 's/.*permission\.\([A-Z_]*\)"/\1/'); do
  case "$p" in INTERNET|ACCESS_NETWORK_STATE|READ_CLIPBOARD_IN_BACKGROUND|SUPPRESS_CLIPBOARD_ACCESS_NOTIFICATION) ;; *) err "ClipSync requests android.permission.$p — it is platform-signed, keep it to the designed four" ;; esac
done
grep -q 'sharedUserId' extras/ClipSync/AndroidManifest.xml && err "ClipSync must not run as a shared (system) user" || ok "own app user (no sharedUserId)"
grep -q 'certificate: "platform"' extras/ClipSync/Android.bp && ok "platform certificate (background clipboard)" || err "ClipSync: platform certificate missing — background clipboard won't work"
grep -q '^PRODUCT_PACKAGES += ClipSync' extras/extras.mk && ok "in PRODUCT_PACKAGES" || err "ClipSync not in extras.mk PRODUCT_PACKAGES"

sec "3f Rounds"
if ./steps/rounds-dev.sh build > "$scratch/rounds" 2>&1; then ok "compiles with -Werror (javac, d8, aapt2)"
else err "Rounds build failed:"; tail -15 "$scratch/rounds" | sed 's/^/    /'; fi
[ "$(grep -o 'uses-permission android:name="[^"]*"' extras/Rounds/AndroidManifest.xml)" = 'uses-permission android:name="android.permission.INTERNET"' ] \
  && ok "only permission: INTERNET" || err "Rounds asks for more than INTERNET"
grep -q '^PRODUCT_PACKAGES += Rounds' extras/extras.mk && ok "in PRODUCT_PACKAGES" || err "Rounds not in extras.mk PRODUCT_PACKAGES"

sec "4 extras"
n=0
while read -r src; do
  [ -e "extras/$src" ] || { err "extras.mk copies vendor/extras/$src, missing in extras/"; n=1; }
done < <(grep -o 'vendor/extras/[^: ]*:' extras/extras.mk | sed 's|vendor/extras/||; s|:$||' | sort -u)
[ "$n" = 0 ] && ok "every file extras.mk copies exists ($(grep -o 'vendor/extras/[^: ]*:' extras/extras.mk | sort -u | wc -l))"

sec "5 upstream"
furl=$(sed -n 's/^FACTORY_URL=\${FACTORY_URL:-\(.*\)}$/\1/p' vm/remote-build.sh)
fbuild=$(basename "$furl" | sed 's/^rango-\([a-z0-9.]*\)-factory.*/\1/' | tr a-z A-Z)
desc=$(curl -fsS -m 30 https://raw.githubusercontent.com/LineageOS/android_device_google_rango/lineage-24.0/lineage_rango.mk |
       sed -n 's/.*BuildDesc="rango-user [0-9]* \([A-Z0-9.]*\) .*/\1/p')
if [ -z "$desc" ]; then note "couldn't read the device tree's BuildDesc"
elif [ "$desc" = "$fbuild" ]; then ok "device tree targets $desc = our factory image"
else err "device tree now targets $desc, remote-build.sh pins $fbuild → update FACTORY_URL/FACTORY_SHA (README finding 1)"; fi
code=$(curl -sI -m 30 -o /dev/null -w '%{http_code}' "$furl")
[ "$code" = 200 ] && ok "factory image still downloadable" || err "factory image URL answers $code"
if [ ! -f "$pinned" ]; then
  note "no $pinned — upstream drift not checked (pass the previous build dir)"
else
  echo "  compared with $(basename "$prev")'s pinned manifest"
  for d in $(cd patches && find . -name '*.patch' -printf '%h\n' | sed 's|^\./||' | sort -u); do
    line=$(grep "path=\"$d\"" "$pinned")
    name=$(sed 's/.* name="\([^"]*\)".*/\1/' <<<"$line"); old=$(sed 's/.* revision="\([^"]*\)".*/\1/' <<<"$line")
    br=$(sed 's/.* upstream="\([^"]*\)".*/\1/' <<<"$line"); br=${br#refs/heads/}
    case "$name" in LineageOS/*) url=https://github.com/$name ;; vendor_gapps) url=https://gitlab.com/MindTheGapps/vendor_gapps ;; *) url= ;; esac
    [ -n "$url" ] || { note "$d: unknown remote for $name"; continue; }
    new=$(git ls-remote "$url" "refs/heads/$br" 2>/dev/null | cut -f1)
    echo "$d $url $br $old $new" >> "$scratch/projects"
    if [ -z "$new" ]; then note "$d: couldn't read $br"; continue; fi
    if [ "$new" = "$old" ]; then ok "$d: unchanged since $(basename "$prev")"; continue; fi
    # files our patches touch vs files upstream changed (GitHub only)
    ours=$(cat patches/"$d"/*.patch | sed -n 's|^diff --git a/\([^ ]*\) .*|\1|p' | sort -u)
    if [[ $url == https://github.com/* ]]; then
      cmp=$(curl -fsS -m 30 "https://api.github.com/repos/$name/compare/$old...$new" 2>/dev/null)
      cnt=$(python3 -I -c 'import json,sys; d=json.load(sys.stdin); print(d.get("total_commits","?"))' <<<"$cmp" 2>/dev/null)
      theirs=$(python3 -I -c 'import json,sys; [print(f["filename"]) for f in json.load(sys.stdin).get("files",[])]' <<<"$cmp" 2>/dev/null | sort -u)
      both=$(comm -12 <(echo "$ours") <(echo "$theirs") | tr '\n' ' ')
      if [ -n "$both" ]; then note "$d: $cnt new upstream commit(s), touching files we patch: $both"
      else ok "$d: $cnt new upstream commit(s), none in files we patch"; fi
    else
      note "$d: moved upstream (${old:0:9} → ${new:0:9}); file overlap not checked (not GitHub)"
    fi
  done
fi

sec "6 patches onto today's upstream"
ip=$(. ./.gcp.env 2>/dev/null; NAME=${NAME:-lineage-builder}; ZONE=${ZONE:-$(cat "$HOME/.cache/lineage-rango/zone" 2>/dev/null || echo us-central1-a)}
     "$(nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." "nixpkgs#google-cloud-sdk")/bin/gcloud" \
       --project "$PROJECT" compute instances describe "$NAME" --zone "$ZONE" \
       --format='value(networkInterfaces[0].accessConfigs[0].natIP)' 2>/dev/null)
SSH=(ssh -i "$HOME/.ssh/gce-builder" -o UserKnownHostsFile="$HOME/.ssh/known_hosts.gce" -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10)
if [ -z "$ip" ] || [ ! -s "$scratch/projects" ] || ! "${SSH[@]}" "builder@$ip" true 2>/dev/null; then
  note "build VM not reachable (or no project list) — patch application not tested; build.sh will find out"
else
  rsync -a --delete -e "${SSH[*]}" patches "builder@$ip:/tmp/pc-patches/" >/dev/null
  scp -q -o UserKnownHostsFile="$HOME/.ssh/known_hosts.gce" -i "$HOME/.ssh/gce-builder" "$scratch/projects" "builder@$ip:/tmp/pc-projects"
  "${SSH[@]}" "builder@$ip" 'bash -s' > "$scratch/pc" 2>&1 <<'REMOTE'
set -u
rm -rf /tmp/pc && mkdir -p /tmp/pc
while read -r d url br old new; do
  [ -n "$new" ] || continue
  git clone -q --depth 50 -b "$br" "$url" "/tmp/pc/$d" 2>/dev/null || { echo "CLONEFAIL $d"; continue; }
  for p in $(ls /tmp/pc-patches/patches/"$d"/*.patch | sort); do
    if git -C "/tmp/pc/$d" -c user.name=t -c user.email=t@t am -q --3way "$p" >/dev/null 2>/tmp/pc/err; then
      echo "OK $d $(basename "$p")"
    else
      echo "FAIL $d $(basename "$p") $(grep -m1 -iE 'conflict|error|patch failed' /tmp/pc/err)"
      git -C "/tmp/pc/$d" am --abort 2>/dev/null; break
    fi
  done
done < /tmp/pc-projects
rm -rf /tmp/pc /tmp/pc-patches /tmp/pc-projects
REMOTE
  while read -r st d p rest; do
    case "$st" in
      OK) ok "$d: $p applies" ;;
      FAIL) err "$d: $p does not apply to today's $d: $rest" ;;
      CLONEFAIL) note "$d: clone failed on the VM" ;;
    esac
  done < "$scratch/pc"
fi

sec "7 public export"
if python3 -I tools/public-export.py "$scratch/export" > "$scratch/ex" 2>&1; then ok "$(tail -1 "$scratch/ex" | sed 's/^✓ //')"
else err "public export check failed:"; tail -8 "$scratch/ex" | sed 's/^/    /'; fi

echo
if [ "$bad" -gt 0 ]; then printf "${R}✗ %d problem(s), %d note(s) — fix before ./steps/build.sh${N}\n" "$bad" "$warn"; exit 1; fi
printf "${G}✓ ready to build${N} (%d note(s) above)\n" "$warn"
