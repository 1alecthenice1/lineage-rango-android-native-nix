#!/usr/bin/env bash
# Build extras/ArtFeed on the build host and install it on the phone, without a LineageOS build
# (the real build compiles it from extras/ArtFeed/Android.bp).
#   ./steps/artfeed-dev.sh            build + adb install + start the overlay test
#   ./steps/artfeed-dev.sh build      build only → ~/.cache/artfeed-dev/ArtFeed-dev.apk
# Tools: Google's build-tools 36.1 + platform 36 in ~/.cache/android-sdk (sha1-checked
# downloads); javac/d8/apksigner run natively, aapt2 + zipalign are x86-64 → run in the
# lineage-sign container through qemu-user (NixOS: boot.binfmt.emulatedSystems = [ "x86_64-linux" ]).
# The dev APK is signed with a throwaway debug key and installs as a separate app,
# lineage.rango.artfeed.dev, next to the system ArtFeed (build 12+), so it never
# collides with it; the launcher keeps binding the system one, the test activity
# binds the dev copy. Remove it with `adb uninstall lineage.rango.artfeed.dev`.
# ./steps/artfeed-dev.sh build: compile only, no phone needed.
# ./steps/artfeed-dev.sh selftest [rounds]: build + install, then run every source
# directly (SelfTest.java): per source a SUMMARY line (lists, images incl. the metered
# variant, card text checks, timings, error kinds), ISSUE lines, and card renderings
# pulled to ~/.cache/artfeed-dev/selftest/<source>.png. Run it before each build.
set -euo pipefail
mode=${1:-install}; rounds=${2:-2}
case "$mode" in install|build|selftest) ;; *) echo "usage: $0 [install | build | selftest [rounds]]"; exit 2 ;; esac
ok()   { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() { printf '\033[31m✗ %s\033[0m\n' "$*"; exit 1; }
cd "$(dirname "$0")/.."
src=$PWD/extras/ArtFeed
sdk=$HOME/.cache/android-sdk
bt=$sdk/android-16            # build-tools 36.1 unpack directory
jar=$sdk/android-36/android.jar
out=$HOME/.cache/artfeed-dev
[ -x "$bt/aapt2" ] && [ -f "$jar" ] || fail "missing build-tools/platform in $sdk: unpack build-tools 36.1 to $bt and platform 36 to $sdk/android-36 (dl.google.com/android/repository)"
jdk=$(nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." nixpkgs#jdk21_headless)/bin
img=$(docker images --format '{{.Repository}}:{{.Tag}}' | grep -m1 '^lineage-sign:') || fail "no lineage-sign image (steps/sign.sh builds it)"
x86() { docker run --rm --platform linux/amd64 -v /nix/store:/nix/store:ro -v /run/binfmt:/run/binfmt:ro \
          -v "$sdk":/sdk:ro -v "$src":/src:ro -v "$out":/out "$img" "$@"; }

dev=lineage.rango.artfeed.dev
rm -rf "$out/build"; mkdir -p "$out/build/classes" "$out/build/gen"
x86 /sdk/android-16/aapt2 compile --dir /src/res -o /out/build/res.zip
x86 /sdk/android-16/aapt2 link -I /sdk/android-36/android.jar --manifest /src/AndroidManifest.xml \
    --min-sdk-version 34 --target-sdk-version 36 \
    --rename-manifest-package $dev --custom-package lineage.rango.artfeed --java /out/build/gen \
    -o /out/build/base.apk /out/build/res.zip
ok "resources"
"$jdk/javac" -Xlint:-options -Werror -source 17 -target 17 -encoding UTF-8 -classpath "$jar" \
    -d "$out/build/classes" $(find "$src/src" "$out/build/gen" -name '*.java')
ok "javac"
"$jdk/java" -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 34 --lib "$jar" \
    --output "$out/build" $(find "$out/build/classes" -name '*.class')
cp "$out/build/base.apk" "$out/build/unaligned.apk"
x86 zip -q -j /out/build/unaligned.apk /out/build/classes.dex   # zip: from the container
x86 /sdk/android-16/zipalign -f -p 4 /out/build/unaligned.apk /out/build/aligned.apk
ok "dex + align"
ks=$out/debug.keystore
[ -f "$ks" ] || "$jdk/keytool" -genkeypair -keystore "$ks" -storepass android -keypass android \
    -alias dev -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=ArtFeed dev" >/dev/null 2>&1
"$jdk/java" -jar "$bt/lib/apksigner.jar" sign --ks "$ks" --ks-pass pass:android \
    --out "$out/ArtFeed-dev.apk" "$out/build/aligned.apk"
ok "signed: $out/ArtFeed-dev.apk ($(du -h "$out/ArtFeed-dev.apk" | cut -f1))"
[ "${1:-}" = build ] && exit 0

[ "$mode" = build ] && exit 0   # compile only (steps/prebuild-check.sh)
adb get-state >/dev/null 2>&1 || fail "phone not connected over adb"
adb install -r "$out/ArtFeed-dev.apk" >/dev/null && ok "installed"
if [ "$mode" = install ]; then
  adb shell am start -n $dev/lineage.rango.artfeed.PreviewActivity >/dev/null && ok "overlay test started on the phone"
  exit 0
fi

adb shell am force-stop $dev
adb logcat -c
adb shell am start -n $dev/lineage.rango.artfeed.PreviewActivity --ez selftest true --ei rounds "$rounds" >/dev/null
echo "self-test running ($rounds rounds per source; a few minutes)…"
log=$out/selftest.log
for _ in $(seq 1 240); do
  sleep 5
  adb logcat -d -v raw -s ArtFeedTest:* > "$log" 2>/dev/null || true
  grep -q '^DONE' "$log" && break
done
grep -q '^DONE' "$log" || fail "no DONE after 20 min (partial log: $log)"
echo
grep '^ISSUE' "$log" | sed 's/^ISSUE /  ! /' || true
echo
grep '^SUMMARY' "$log" | sed -E 's/^SUMMARY //' | sort | column -t
echo; grep '^SEARCH' "$log" | sed 's/^SEARCH /  search: /' || true
rm -rf "$out/selftest"; mkdir -p "$out/selftest"
adb pull /sdcard/Android/data/$dev/files/selftest/. "$out/selftest/" >/dev/null && ok "card renderings: $out/selftest/"
ok "full log: $log"
