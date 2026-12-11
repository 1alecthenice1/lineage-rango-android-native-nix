#!/usr/bin/env bash
# Our Updater screen on the phone with fake states, before it goes into a build: builds
# tools/updater-preview (Gradle, natively on the build host) from the Updater branch's rango/ files.
#   ./steps/updater-preview.sh                 build + install + open (scenario "New build")
#   ./steps/updater-preview.sh build           only build the APK
#   ./steps/updater-preview.sh shot N [name]   open scenario N on the phone and screenshot the
#                                              outer screen to ~/phone/rango/updater-preview/
#   ./steps/updater-preview.sh remove          uninstall the preview
# UPDATER_SRC: the Updater checkout (default ~/src/Updater, branch rango-updates).
# aapt2 is x86-64 only → runs in the lineage-sign container under QEMU, like *-dev.sh (no -u:
# rootless Docker maps the container's root to us; -u 1000 would be an unmapped stranger).
set -uo pipefail
. "$(dirname "$0")/lib.sh"
P=tools/updater-preview
U=${UPDATER_SRC:-$HOME/src/Updater}/app/src/main
pkg=lineage.rango.updaterpreview
apk=$P/build/outputs/apk/debug/updater-preview-debug.apk
outer=4619827677550801153   # the Fold's outer display (screencap -d)

build() {
  [ -d "$U/java/org/lineageos/updater/rango" ] || fail "no rango/ package in $U"
  # the screen + the plain state classes it draws (no SpaLib, no framework APIs)
  rm -rf "$P/build/shared"; j=$P/build/shared/java/org/lineageos/updater; r=$P/build/shared/res/values
  mkdir -p "$j/rango" "$j/updates/state" "$j/updates/action" "$r"
  # RangoUpdatesHost.kt wires the Updater's internals (controller, view model, framework
  # props) — only the real build compiles it
  for f in "$U"/java/org/lineageos/updater/rango/*.kt; do
    [ "$(basename "$f")" = RangoUpdatesHost.kt ] || cp "$f" "$j/rango/"
  done
  cp "$U/java/org/lineageos/updater/updates/state/UpdateItemState.kt" "$j/updates/state/"
  cp "$U/java/org/lineageos/updater/updates/action/UpdateAction.kt" "$j/updates/action/"
  cp "$U/res/values/strings.xml" "$U/res/values/rango_strings.xml" "$r/"
  # SDK layout AGP expects, from the tools the *-dev.sh scripts already use
  sdk=$HOME/.cache/updater-preview/sdk; src=$HOME/.cache/android-sdk
  mkdir -p "$sdk/platforms" "$sdk/build-tools"
  ln -sfn "$src/android-36" "$sdk/platforms/android-36"
  ln -sfn "$src/android-16" "$sdk/build-tools/36.1.0"
  echo "sdk.dir=$sdk" > "$P/local.properties"
  img=$(docker images --format '{{.Repository}}:{{.Tag}}' | grep -m1 '^lineage-sign:') || fail "no lineage-sign image (steps/sign.sh builds it)"
  w=$HOME/.cache/updater-preview/aapt2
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
  all) build && install && open_s 1 && ok "opened — tap the chips at the bottom for the other states" ;;
  shot)
    n=${2:?scenario number}; name=${3:-s$n}; d=$HOME/phone/rango/updater-preview; mkdir -p "$d"
    open_s "$n"; sleep "${WAIT:-3}"
    # only our preview may be in front (no screenshots of anything else)
    adb shell dumpsys activity activities | grep -m1 'topResumedActivity' | grep -q "$pkg" || fail "preview not in front"
    adb exec-out screencap -d "$outer" -p > "$d/$name.png" && ok "$d/$name.png" ;;
  remove) adb uninstall "$pkg" >/dev/null && ok "removed $pkg" ;;
  *) fail "usage: $0 [build|shot N [name]|remove]" ;;
esac
