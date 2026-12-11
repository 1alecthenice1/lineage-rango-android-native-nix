#!/usr/bin/env bash
# A new boot animation for every build: the boot logo's flow lines (~/art/boot-logo
# BootAnim.hs + pack-bootanim.sh), seeded with the build number — each OTA grows a
# different emblem, like a signature (user, 2026-11-26). Run on the build host before build.sh:
#   ./steps/bootanim.sh <build number>     e.g. 19
# → extras/media/bootanimation.zip (+ .seed), preview ~/phone/rango/bootanim/<n>.png.
# The firmware logo (Logo.bmp) stays seed 23; this only changes Android's animation.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
n=${1:?usage: steps/bootanim.sh <build number>}
[[ $n =~ ^[0-9]+$ ]] || fail "build number must be a number"
art=$HOME/art/boot-logo
[ -f "$art/BootAnim.hs" ] || fail "no $art/BootAnim.hs"
magick=$(nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." nixpkgs#imagemagick)/bin/magick

(
  cd "$art"
  # also rebuild when the binary's dynamic loader is gone (nix.gc removed its glibc, 2026-12-07)
  interp=$( [ -x build/BootAnim ] && file -b build/BootAnim | grep -o 'interpreter [^,]*' | cut -d' ' -f2 )
  if [ ! -x build/BootAnim ] || [ BootAnim.hs -nt build/BootAnim ] || [ Common.hs -nt build/BootAnim ] \
     || { [ -n "$interp" ] && [ ! -e "$interp" ]; }; then
    ghc=$(nix build .#ghc --no-link --print-out-paths)/bin/ghc
    "$ghc" -O2 -threaded -outputdir build -o build/BootAnim BootAnim.hs >/dev/null
  fi
  rm -rf out/bootanim
  ./build/BootAnim "$n" 45              # 45 growth frames = 1.5 s at 30 fps (pack-bootanim.sh)
  ./pack-bootanim.sh >/dev/null
)
zip="$art/out/bootanim-pack/bootanimation.zip"
[ "$(unzip -Z1 "$zip" | head -1)" = desc.txt ] || fail "desc.txt is not the first entry"
[ "$(unzip -Z1 "$zip" | grep -c '\.png$')" = 46 ] || fail "expected 46 frames"
cp "$zip" extras/media/bootanimation.zip
# seed + hash are tracked in git; the 14 MB zip is not (build.sh copies the working
# tree and checks the zip against this line)
echo "$n $(sha256sum extras/media/bootanimation.zip | cut -d' ' -f1)" > extras/media/bootanimation.seed
mkdir -p "$HOME/phone/rango/bootanim"
"$magick" "$art/out/bootanim/part1/00000.png" "$HOME/phone/rango/bootanim/$n.png"
ok "boot animation seed $n → extras/media/bootanimation.zip ($(du -h extras/media/bootanimation.zip | cut -f1))"
ok "preview: ~/phone/rango/bootanim/$n.png — commit extras/media/bootanimation.seed"
