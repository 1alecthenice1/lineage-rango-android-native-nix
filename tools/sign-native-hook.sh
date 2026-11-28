#!/usr/bin/env bash
# Called by tools/sign-inner.sh right after it unpacks otatools (native runs only,
# steps/sign-native.sh). Makes otatools/bin run on the build host's ARM cores where possible:
#  1. every embedded-Python tool (an x86 ELF launcher with the scripts appended as a
#     zip — avbtool, sign_target_files_apks, ota_from_target_files, apexer, deapexer,
#     …) gets a `#!/usr/bin/env python3` line in front, IN PLACE: Python reads a zip
#     with anything prepended, so the same file now runs with NATIVE python3 (same
#     3.13 bytecode; sign-native.sh checks the magic number). In place matters: the
#     tools find their siblings via sys.argv[0] (= the archive path) — wrappers
#     pointing at copies elsewhere made them start the x86 originals (run 5,
#     2026-11-26: apexer, and ota_from_target_files → x86 delta_generator)
#  2. lz4, brotli, toybox, simg2img, img2simg, append2simg → native builds (same
#     formats; checked 2026-11-25)
#  3. delta_generator → tools/delta-generator-avbroot.py (native avbroot payload
#     packing; falls back to the x86 binary, kept in xbin/, for anything else)
#  4. tools/native-selftest.py runs each candidate from SIGN_NATIVE_TOOLS next to
#     this build's own x86 tool on real input; only byte-identical ones replace it
#     (soong_zip, zip2zip, merge_zips, debugfs_static, mke2fs, e2fsdroid, resize2fs)
#  everything else stays x86 under QEMU (binfmt, QEMU_LD_PREFIX).
set -euo pipefail
B=$1/bin
X=$1/xbin          # x86 originals that were replaced (beside bin/, never in it)
mkdir -p "$X"
py=0 nat=0
for f in "$B"/*; do
  [ -f "$f" ] && [ ! -L "$f" ] || continue
  n=$(basename "$f")
  if python3 - "$f" <<'PY'
import sys, zipfile
try:
    sys.exit(0 if "__main__.py" in zipfile.ZipFile(sys.argv[1]).namelist() else 1)
except Exception:
    sys.exit(1)
PY
  then
    { printf '#!/usr/bin/env python3\n'; cat "$f"; } > "$f.sb" && chmod --reference="$f" "$f.sb" && mv "$f.sb" "$f"
    py=$((py+1))
  elif [ -n "${SIGN_NATIVE_BIN:-}" ] && [ -x "$SIGN_NATIVE_BIN/$n" ] && [[ " lz4 brotli toybox simg2img img2simg append2simg " == *" $n "* ]]; then
    mv "$f" "$X/$n"; ln -s "$SIGN_NATIVE_BIN/$n" "$f"; nat=$((nat+1))
  fi
done
if [ -n "${SIGN_AVBROOT:-}" ] && [ -f "$B/delta_generator" ]; then
  mv "$B/delta_generator" "$X/delta_generator"
  printf '#!/bin/sh\nDELTA_GENERATOR_X86="%s" exec python3 -I "%s" "$@"\n' "$X/delta_generator" "$SIGN_TOOLS/delta-generator-avbroot.py" > "$B/delta_generator"
  chmod +x "$B/delta_generator"; nat=$((nat+1))
fi
if [ -n "${SIGN_NATIVE_TOOLS:-}" ]; then
  ok=$(python3 -I "$SIGN_TOOLS/native-selftest.py" "$1" "$SIGN_NATIVE_TOOLS" "$SIGN_IN"/*-target_files*.zip) || ok=
  for n in $ok; do
    [ -f "$B/$n" ] && [ -x "$SIGN_NATIVE_TOOLS/$n" ] || continue
    mv "$B/$n" "$X/$n"; ln -s "$SIGN_NATIVE_TOOLS/$n" "$B/$n"; nat=$((nat+1))
  done
  echo "native-hook: self-test approved: ${ok//$'\n'/ }"
fi
emu=0
for f in "$B"/*; do [ -f "$f" ] && [ ! -L "$f" ] && file -b "$f" | grep -q "^ELF.*x86-64" && emu=$((emu+1)); done
# SIGN_TRACE_LOG: every remaining x86 tool logs "name wall_s cpu_s" per call — which
# emulated tool costs what, for deciding the next native stand-in. The original moves
# to xbin/ (same depth, so its $ORIGIN/../lib64 still resolves).
if [ -n "${SIGN_TRACE_LOG:-}" ]; then
  for f in "$B"/*; do
    [ -f "$f" ] && [ ! -L "$f" ] && file -b "$f" | grep -q "^ELF.*x86-64" || continue
    n=$(basename "$f"); mv "$f" "$X/$n"
    cat > "$f" <<EOF
#!/bin/bash
s=\$EPOCHREALTIME
"$X/$n" "\$@"; r=\$?
times > "\$SIGN_TRACE_LOG.\$\$"   # no pipe: in a subshell \`times\` sees no children
c=\$(tail -1 "\$SIGN_TRACE_LOG.\$\$" | awk '{ for (i = 1; i <= 2; i++) { split(\$i, a, "m"); t += a[1] * 60 + a[2] } } END { print t }'); rm -f "\$SIGN_TRACE_LOG.\$\$"
echo "$n \$(awk -v a="\$s" -v b="\$EPOCHREALTIME" 'BEGIN { printf "%.3f", b - a }') \$c" >> "\$SIGN_TRACE_LOG"
exit \$r
EOF
    chmod +x "$f"
  done
fi
echo "native-hook: $py Python tools → native python3 (in place), $nat → native binaries, $emu x86 binaries left (QEMU)"
