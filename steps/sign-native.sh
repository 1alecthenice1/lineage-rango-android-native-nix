#!/usr/bin/env bash
# Sign a build at home like steps/sign.sh — same steps (tools/sign-inner.sh), same
# keys handling — but on the build host's ARM cores instead of one emulated x86 core:
#   ./steps/sign-native.sh <build dir with target_files + otatools.zip> [keys dir]
# What runs where (measured on build 16 with sign.sh: 3 h 28 min, one core busy):
#   native   all of otatools' Python tools (they are x86 launchers with Python 3.13
#            bytecode appended as a zip — run with native python3 3.13, same bytecode),
#            lz4/brotli/toybox/zip/unzip/cpio/openssl
#   native   Java too: signapk.jar uses Conscrypt only as a speed-up provider, and its
#            JNI library is x86-only — tools/conscrypt-standin replaces it with an empty
#            provider, so the JDK's own crypto signs (byte-identical output, checked)
#   native   the OTA payload: tools/delta-generator-avbroot.py stands in for
#            delta_generator and packs it with avbroot (Rust); manifest = the one
#            delta_generator writes (checked 2026-11-26: identical), and after the OTA
#            step every partition in it is checked against the target-files images
#   native   if this build's self-test shows byte-identical output (tools/native-
#            selftest.py, every run): soong_zip/zip2zip/merge_zips (Go, same source),
#            debugfs, mke2fs/e2fsdroid/resize2fs (signed char, AOSP's PCRE2 10.46)
#   x86      the rest (aapt2, sefcontext_compile, fec, …), magiskboot (MAGISK=1),
#            delta_generator for anything the stand-in doesn't handle: QEMU (binfmt)
#            with the signing image's libraries as QEMU_LD_PREFIX
#   threads  sign_target_files_apks --threads + OTA --max_threads = all cores
# Output in <build dir>/signed/ (or OUT_DIR=…), log next to it. MAGISK=1 adds root (off
# by default since 2026-11-25).
# NATIVE_SWAPS=0: no self-tested native swaps (reference run: those tools stay x86).
# Keys: a directory (test keys), or ~/lineage-keys.age via the YubiKey into RAM, as sign.sh.
set -euo pipefail
ok()   { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() { printf '\033[31m✗ %s\033[0m\n' "$*"; exit 1; }
cd "$(dirname "$0")/.."
. ./.local.env 2>/dev/null || true
[ -z "${SIGN_HOST:-}" ] || [ "$(cat /proc/sys/kernel/hostname)" = "$SIGN_HOST" ] || fail "run this on $SIGN_HOST (.local.env)"
[ -e /proc/sys/fs/binfmt_misc/x86_64-linux ] || fail "no x86-64 emulation (NixOS: boot.binfmt.emulatedSystems = [ "x86_64-linux" ])"
b=$(realpath "${1:?usage: $0 <build dir> [keys dir]}")
tf=$(ls "$b"/*-target_files*.zip | head -1) && [ -f "$b/otatools.zip" ] || fail "need target-files + otatools.zip in $b"
tfl=$(unzip -Z1 "$tf") || fail "can't list the target-files"
for f in ROOT/nix/README ROOT/usr/bin/README SYSTEM/etc/resolv.conf SYSTEM/etc/init/nix.rc; do
  grep -qx "$f" <<<"$tfl" || fail "target-files lack $f (extras/extras.mk)"
done
# no global flake registry: --inputs-from already names nixpkgs, and the registry
# download hung on DNS for ~29 min (115 × 15 s) in run 9 (2026-11-26)
pkg() { nix build --option flake-registry '' --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." "nixpkgs#$1"; }

# native tools (python3 must be the launchers' version: same .pyc magic number)
cleanup=()   # temp dirs (keys in RAM, ~15 GB work dir) removed on exit
trap 'for d in "${cleanup[@]}"; do rm -rf -- "$d"; done' EXIT
nb=$(mktemp -d); cleanup+=("$nb")
for p in bash jdk21_headless python313 android-tools zip unzip cpio tinyxxd file openssl e2fsprogs procps zstd lz4 brotli toybox coreutils gnused gnugrep gawk findutils; do
  ln -sf "$(pkg $p | grep -v -- '-man$' | head -1)"/bin/* "$nb"/ 2>/dev/null
done
# native stand-ins (flake output, tools/native): avbroot, payload-dumper-go, and the
# candidates the self-test may swap in (soong_zip…, debugfs, mke2fs/e2fsdroid/resize2fs)
nt=$(nix build --option flake-registry '' --no-link --print-out-paths ".#sign-native-tools")/bin || fail "native tools (flake .#sign-native-tools)"
avbroot=$nt/avbroot dumper=$nt/payload-dumper-go
"$avbroot" --version | grep -qE ' 3\.(39|[4-9][0-9])' || fail "avbroot too old: $("$avbroot" --version)"
want=$(unzip -p "$b/otatools.zip" bin/sign_target_files_apks | python3 -c '
import sys, zipfile, io; z = zipfile.ZipFile(io.BytesIO(sys.stdin.buffer.read()))
print(z.read(next(n for n in z.namelist() if n.endswith(".pyc")))[:4].hex())')
have=$("$nb/python3" -c 'import importlib.util; print(importlib.util.MAGIC_NUMBER.hex())')
[ "$want" = "$have" ] || fail "otatools' Python bytecode ($want) ≠ native python3 ($have): use the matching pythonXY in this script"
ok "native python3 $("$nb/python3" -c 'import sys; print(sys.version.split()[0])') matches otatools' bytecode"

# x86 side: the signing image's filesystem (Ubuntu 24.04 + JRE + libs) as QEMU's root
base=docker.io/library/ubuntu:24.04@sha256:2198e4c65076e9cb0b3d695219df667c0e3b0072da64ca3c2648aca17dcecaf5
snap=$(sed -n 's/^ARG APT_SNAPSHOT=//p' vm/Containerfile)
img=lineage-sign:$(printf '%s\n' "$base" "$snap" "$(cat tools/sign-packages.txt)" | sha256sum | cut -c1-12)
sr=$HOME/.cache/lineage-sign-sysroot/${img#*:}
if [ ! -x "$sr/usr/lib/jvm/java-21-openjdk-amd64/bin/java" ]; then
  docker image inspect "$img" >/dev/null 2>&1 || fail "no $img — run steps/sign.sh once (it builds the signing image), or build it"
  mkdir -p "$sr" && cid=$(docker create --platform linux/amd64 "$img" true)
  docker export "$cid" | tar -x -C "$sr" --exclude='dev/*'; docker rm "$cid" >/dev/null
  ok "x86 libraries for QEMU in $sr"
fi
export QEMU_LD_PREFIX=$sr
# java = native JDK; for signapk.jar the Conscrypt stand-in goes first on the classpath
jdk=$(pkg jdk21_headless)/bin
mkdir -p "$nb/standin"
"$jdk/javac" -d "$nb/standin/classes" --release 21 tools/conscrypt-standin/org/conscrypt/OpenSSLProvider.java \
  && (cd "$nb/standin/classes" && "$jdk/jar" cf ../conscrypt-standin.jar org) || fail "conscrypt stand-in"
rm -f "$nb/java"
{
  echo "#!$nb/bash"
  echo '# native java; "-jar …/signapk.jar" → "-cp <stand-in>:…/signapk.jar com.android.signapk.SignApk"'
  echo 'a=()'
  echo 'while [ $# -gt 0 ]; do'
  echo '  if [ "$1" = -jar ] && [[ "$2" == */signapk.jar ]]; then'
  echo "    a+=(-cp \"$nb/standin/conscrypt-standin.jar:\$2\" com.android.signapk.SignApk); shift 2; continue"
  echo '  fi'
  echo '  a+=("$1"); shift'
  echo 'done'
  echo "exec \"$jdk/java\" \"\${a[@]}\""
} > "$nb/java"
chmod +x "$nb/java"

# keys (as sign.sh)
keys=${2:-}
if [ -z "$keys" ] && [ ! -d "$HOME/lineage-keys" ] && [ -f "$HOME/lineage-keys.age" ]; then
  export PATH=$(pkg age)/bin:$(pkg age-plugin-yubikey)/bin:$PATH
  ram=$(mktemp -d /dev/shm/lineage-keys.XXXXXX); chmod 700 "$ram"; cleanup+=("$ram")
  echo "Unlocking the signing keys with the YubiKey: PIV PIN, then touch."
  age -d -i "$HOME/.config/lineage-rango/age-yubikey-identity.txt" "$HOME/lineage-keys.age" | tar -C "$ram" -xf - || fail "could not decrypt the keys"
  keys=$ram/lineage-keys
fi
keys=$(realpath "${keys:-$HOME/lineage-keys}")
[ -f "$keys/avb.pem" ] && [ -f "$keys/releasekey.pk8" ] || fail "no keys in $keys (steps/keys-create.sh)"
kcopy=$(mktemp -d /dev/shm/lineage-k.XXXXXX); chmod 700 "$kcopy"; cleanup+=("$kcopy")   # writable key copy, RAM only

out=${OUT_DIR:-$b/signed}; mkdir -p "$out" && [ -z "$(ls -A "$out")" ] || fail "$out is not empty"
work=$(mktemp -d "${WORK_BASE:-$HOME/.cache}/sign-native.XXXXXX"); cleanup+=("$work")   # ~15 GB, deleted afterwards
in=$work/in; mkdir -p "$in"
ln "$tf" "$b/otatools.zip" "$in/" 2>/dev/null || cp "$tf" "$b/otatools.zip" "$in/"
if [ "${MAGISK:-0}" = 1 ]; then cp "${MAGISK_APK:-$HOME/phone/rango/Magisk-v31.1.apk}" "$in/Magisk.apk"; fi
start=$(date +%s)
# a user-namespace sandbox (no root) laid out like sign.sh's container:
#  - /bin and /usr/bin hold the native base tools: otatools calls some by absolute path
#    (apexer: /bin/cp — NixOS has no /bin/cp; 2026-11-25)
#  - keys at /k, work dir at /work, input /in, output /out: these paths end up INSIDE
#    the build (otatools.zip entry names = key paths, misc_info.txt) — random host
#    paths made every native run differ and differ from sign.sh's (2026-11-26)
#  - PATH = otatools/bin first, then the base tools (as in the container): with the
#    base tools first, apexer took nixpkgs' mke2fs/e2fsdroid instead of the build's
#  - the rest of the host (/nix, /home, /dev + /dev/shm, /run/binfmt, …) bound as is
ln -sf bash "$nb/sh"
mkdir -p "$work/w"
root=()
for e in /*; do
  case "$e" in /bin|/usr|/proc|/dev|/k|/work|/in|/out) continue ;; esac
  if [ -L "$e" ]; then root+=(--symlink "$(readlink "$e")" "$e"); else root+=(--bind "$e" "$e"); fi
done
"$(pkg bubblewrap)/bin/bwrap" --tmpfs / "${root[@]}" --dev-bind /dev /dev --proc /proc \
  --ro-bind "$nb" /bin --ro-bind "$nb" /usr/bin \
  --bind "$kcopy" /k --bind "$work/w" /work --bind "$in" /in --bind "$out" /out -- \
"$nb/env" -i HOME="$HOME" LC_ALL=C.UTF-8 TMPDIR=/work/tmp QEMU_LD_PREFIX="$sr" PATH="$nb" \
  SIGN_IN=/in SIGN_OUT=/out SIGN_KEYS="$keys" SIGN_K=/k SIGN_WORK=/work \
  SIGN_TOOLS="$PWD/tools" SIGN_NATIVE_BIN="$nb" \
  SIGN_POST_UNZIP="$PWD/tools/sign-native-hook.sh" SIGN_THREADS="${SIGN_THREADS:-$(nproc)}" \
  SIGN_AVBROOT="$avbroot" SIGN_PAYLOAD_KEY=/k/releasekey.pk8 SIGN_PAYLOAD_DUMPER="$dumper" \
  SIGN_NATIVE_TOOLS="$([ "${NATIVE_SWAPS:-1}" = 0 ] || echo "$nt")" \
  DELTA_GENERATOR_LOG="$out.delta_generator.log" SIGN_TRACE_LOG="$out.x86-trace" \
  bash -c 'mkdir -p "$TMPDIR" && exec bash "$0"' "$PWD/tools/sign-inner.sh" 2>&1 | tee "$out.log" \
  || fail "signing failed (log: $out.log)"
t=$(( $(date +%s) - start ))
ok "signed build in $out in $((t / 3600)) h $((t % 3600 / 60)) min (log: $out.log)"; cat "$out/SHA256SUMS"
