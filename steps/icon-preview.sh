#!/usr/bin/env bash
# The pigment-dab launcher icons on the phone before they go into a build: builds tools/icon-preview
# (Gradle, natively on the build host) from the patched iconloaderlib (~/src/libs-systemui, branch rango-icons)
# and draws the phone's launcher apps with it over the wallpaper still.
#   ./steps/icon-preview.sh              build + install + open
#   ./steps/icon-preview.sh build        only build the APK
#   ./steps/icon-preview.sh shot 0 [name]  screenshot the outer screen to ~/phone/rango/icon-preview/
#   ./steps/icon-preview.sh remove       uninstall the preview
# aapt2 is x86-64 only → runs in the lineage-sign container under QEMU (no -u, see updater-preview.sh).
set -uo pipefail
. "$(dirname "$0")/lib.sh"
P=tools/icon-preview
pkg=lineage.rango.iconpreview
apk=$P/build/outputs/apk/debug/icon-preview-debug.apk
outer=4619827677550801153   # the Fold's outer display (screencap -d)

build() {
  L=${ICONLIB_SRC:-$HOME/src/libs-systemui}/iconloaderlib
  [ -f "$L/src/com/android/launcher3/icons/mono/PigmentDab.kt" ] || fail "no PigmentDab.kt in $L"
  rm -rf "$P/build/shared"; mkdir -p "$P/build/shared"
  cp -r "$L/src" "$P/build/shared/java"
  cp -r "$L/res" "$P/build/shared/res"
  # SDK layout AGP expects, from the tools the *-dev.sh scripts already use
  sdk=$HOME/.cache/icon-preview/sdk; src=$HOME/.cache/android-sdk
  mkdir -p "$sdk/platforms" "$sdk/build-tools"
  ln -sfn "$src/android-36" "$sdk/platforms/android-36"
  ln -sfn "$src/android-16" "$sdk/build-tools/36.1.0"
  echo "sdk.dir=$sdk" > "$P/local.properties"
  img=$(docker images --format '{{.Repository}}:{{.Tag}}' | grep -m1 '^lineage-sign:') || fail "no lineage-sign image (steps/sign.sh builds it)"
  w=$HOME/.cache/icon-preview/aapt2
  cat > "$w" <<W
#!/usr/bin/env bash
exec docker run --rm -i --platform linux/amd64 -v /nix/store:/nix/store:ro -v /run/binfmt:/run/binfmt:ro \\
  -v "$HOME:$HOME" -v /tmp:/tmp -w "\$PWD" $img "$src/android-16/aapt2" "\$@"
W
  chmod +x "$w"
  gradle=$(nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." apps#gradle_9)/bin/gradle || fail "gradle"
  "$gradle" -p "$P" --console=plain -q assembleDebug -Pandroid.aapt2FromMavenOverride="$w" || fail "gradle build"
  [ -f "$apk" ] || fail "no APK at $apk"
  ok "built $apk ($(du -h "$apk" | cut -f1))"
}
install() {
  [ "$(adb devices | grep -c 'device$')" = 1 ] || fail "need exactly one phone on adb"
  adb install -r "$apk" >/dev/null || fail "install"
  ok "installed $pkg"
}
open_s() { adb shell am start -S -n "$pkg/.PreviewActivity" --ei s "$1" >/dev/null; }

case "${1:-all}" in
  build) build ;;
  all) build && install && open_s 1 && ok "opened" ;;
  shot)
    n=${2:?scenario number}; name=${3:-s$n}; d=$HOME/phone/rango/icon-preview; mkdir -p "$d"
    open_s "$n"; sleep "${WAIT:-3}"
    # only our preview may be in front (no screenshots of anything else)
    adb shell dumpsys activity activities | grep -m1 'topResumedActivity' | grep -q "$pkg" || fail "preview not in front"
    adb exec-out screencap -d "$outer" -p > "$d/$name.png" && ok "$d/$name.png" ;;
  remove) adb uninstall "$pkg" >/dev/null && ok "removed $pkg" ;;
  *) fail "usage: $0 [build|shot N [name]|remove]" ;;
esac
