#!/usr/bin/env bash
# Build extras/Bench (Bench, build 28) on the build host and try it on the phone without a
# LineageOS build (the real build compiles it from extras/Bench/Android.bp).
#   ./steps/bench-dev.sh build      compile only → ~/.cache/bench-dev/Bench-dev.apk
#   ./steps/bench-dev.sh            build + install as lineage.rango.bench.dev + grant RUN_COMMAND
# The dev copy is an ordinary app: SELinux keeps it away from the Nix app's abstract sockets, so
# Claude goes through a 127.0.0.1 port (Ask.java); TPU ranking/search need the real (privileged) app.
# LineageOS's restricted networking blocks new apps: allow network for the dev copy in its app info. Same tools as steps/artfeed-dev.sh.
# Remove: adb uninstall lineage.rango.bench.dev
set -euo pipefail
mode=${1:-install}
case "$mode" in install|build) ;; *) echo "usage: $0 [install | build]"; exit 2 ;; esac
ok()   { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() { printf '\033[31m✗ %s\033[0m\n' "$*"; exit 1; }
cd "$(dirname "$0")/.."
src=$PWD/extras/Bench
sdk=$HOME/.cache/android-sdk
bt=$sdk/android-16
jar=$sdk/android-36/android.jar
out=$HOME/.cache/bench-dev
[ -x "$bt/aapt2" ] && [ -f "$jar" ] || fail "missing build-tools/platform in $sdk (see steps/artfeed-dev.sh)"
jdk=$(nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." nixpkgs#jdk21_headless)/bin
img=$(docker images --format '{{.Repository}}:{{.Tag}}' | grep -m1 '^lineage-sign:') || fail "no lineage-sign image (steps/sign.sh builds it)"
x86() { docker run --rm --platform linux/amd64 -v /nix/store:/nix/store:ro -v /run/binfmt:/run/binfmt:ro \
          -v "$sdk":/sdk:ro -v "$src":/src:ro -v "$out":/out "$img" "$@"; }

dev=lineage.rango.bench.dev
mkdir -p "$out"; rm -rf "$out/build"; mkdir -p "$out/build/classes" "$out/build/gen"
x86 /sdk/android-16/aapt2 compile --dir /src/res -o /out/build/res.zip
cp "$src/AndroidManifest.xml" "$out/build/AndroidManifest.xml"   # INTERNET is in the real manifest too
x86 /sdk/android-16/aapt2 link -I /sdk/android-36/android.jar --manifest /out/build/AndroidManifest.xml \
    --min-sdk-version 34 --target-sdk-version 36 \
    --rename-manifest-package $dev --custom-package lineage.rango.bench --java /out/build/gen \
    -o /out/build/base.apk /out/build/res.zip
ok "resources"
mkdir -p "$out/build/src"; cp -r "$src/src/." "$out/build/src/"
"$jdk/javac" -Xlint:-options -Werror -source 17 -target 17 -encoding UTF-8 -classpath "$jar" \
    -d "$out/build/classes" $(find "$out/build/src" "$out/build/gen" -name '*.java')
ok "javac"
"$jdk/java" -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 34 --lib "$jar" \
    --output "$out/build" $(find "$out/build/classes" -name '*.class')
cp "$out/build/base.apk" "$out/build/unaligned.apk"
x86 zip -q -j /out/build/unaligned.apk /out/build/classes.dex
x86 /sdk/android-16/zipalign -f -p 4 /out/build/unaligned.apk /out/build/aligned.apk
ok "dex + align"
ks=$out/debug.keystore
[ -f "$ks" ] || "$jdk/keytool" -genkeypair -keystore "$ks" -storepass android -keypass android \
    -alias dev -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=Bench dev" >/dev/null 2>&1
"$jdk/java" -jar "$bt/lib/apksigner.jar" sign --ks "$ks" --ks-pass pass:android \
    --out "$out/Bench-dev.apk" "$out/build/aligned.apk"
ok "signed: $out/Bench-dev.apk ($(du -h "$out/Bench-dev.apk" | cut -f1))"
[ "$mode" = build ] && exit 0

adb get-state >/dev/null 2>&1 || fail "phone not connected over adb"
adb install -r "$out/Bench-dev.apk" >/dev/null && ok "installed $dev"
adb shell pm grant $dev com.termux.nix.permission.RUN_COMMAND && ok "RUN_COMMAND granted to the dev copy (revoked by uninstalling it)"
