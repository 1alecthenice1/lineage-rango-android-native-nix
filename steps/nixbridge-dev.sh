#!/usr/bin/env bash
# Build extras/NixBridge on the build host and try it on the phone without a LineageOS build
# (the real build compiles it from extras/NixBridge/Android.bp).
#   ./steps/nixbridge-dev.sh build   compile only → ~/.cache/nixbridge-dev/NixBridge-dev.apk
#   ./steps/nixbridge-dev.sh test    build, install as lineage.rango.nixbridge.dev, start it
#                                    and send requests from the adb shell
# The dev copy is an ordinary app (no persistent flag, no privileged permissions, no
# sepolicy rule for nix_app): it also answers the adb shell (uid 2000), so the requests
# here come from a small NDK client (abstract sockets: toybox nc can't), run as the
# debuggable dev app via run-as. Notifications
# need the permission granted (done below); `open` from the background may be blocked
# for the dev copy (START_ACTIVITIES_FROM_BACKGROUND is privileged). Same tools as
# steps/artfeed-dev.sh. Remove: adb uninstall lineage.rango.nixbridge.dev
set -euo pipefail
mode=${1:-test}
case "$mode" in build|test) ;; *) echo "usage: $0 [build | test]"; exit 2 ;; esac
ok()   { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() { printf '\033[31m✗ %s\033[0m\n' "$*"; exit 1; }
cd "$(dirname "$0")/.."
src=$PWD/extras/NixBridge
sdk=$HOME/.cache/android-sdk
bt=$sdk/android-16
jar=$sdk/android-36/android.jar
ndk=$sdk/android-ndk-r30/toolchains/llvm/prebuilt/linux-x86_64/sysroot
out=$HOME/.cache/nixbridge-dev
[ -x "$bt/aapt2" ] && [ -f "$jar" ] || fail "missing build-tools/platform in $sdk (see steps/artfeed-dev.sh)"
jdk=$(nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." nixpkgs#jdk21_headless)/bin
img=$(docker images --format '{{.Repository}}:{{.Tag}}' | grep -m1 '^lineage-sign:') || fail "no lineage-sign image (steps/sign.sh builds it)"
mkdir -p "$out"
x86() { docker run --rm --platform linux/amd64 -v /nix/store:/nix/store:ro -v /run/binfmt:/run/binfmt:ro \
          -v "$sdk":/sdk:ro -v "$src":/src:ro -v "$out":/out "$img" "$@"; }

dev=lineage.rango.nixbridge.dev
rm -rf "$out/build"; mkdir -p "$out/build/classes"
# the provider authority must follow the renamed package (ShareProvider.authority)
sed 's|android:authorities="lineage.rango.nixbridge.share"|android:authorities="lineage.rango.nixbridge.dev.share"|' \
    "$src/AndroidManifest.xml" > "$out/build/AndroidManifest.xml"
grep -q 'nixbridge.dev.share' "$out/build/AndroidManifest.xml" || fail "provider authority not renamed"
# Workstation: the dev copy reaches ws-agent over 127.0.0.1 (SELinux keeps an ordinary app
# away from the Nix app's sockets), which needs INTERNET — the ROM bridge doesn't get it
sed -i 's|<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />|&\n    <uses-permission android:name="android.permission.INTERNET" />|' "$out/build/AndroidManifest.xml"
grep -q 'android.permission.INTERNET' "$out/build/AndroidManifest.xml" || fail "INTERNET not added for the dev copy"
# the signature permission the system NixBridge owns (build 29) can't be declared by a second
# signer: the dev copy uses its own name for it (Messaging only talks to the system NixBridge)
sed -i 's|lineage.rango.permission.START_TPU_EMBED|lineage.rango.permission.START_TPU_EMBED.dev|g' "$out/build/AndroidManifest.xml"
grep -q 'START_TPU_EMBED"' "$out/build/AndroidManifest.xml" && fail "START_TPU_EMBED not renamed for the dev copy"
x86 /sdk/android-16/aapt2 compile --dir /src/res -o /out/build/res.zip
x86 /sdk/android-16/aapt2 link -I /sdk/android-36/android.jar --manifest /out/build/AndroidManifest.xml \
    --min-sdk-version 34 --target-sdk-version 36 --rename-manifest-package $dev --debug-mode -A /src/assets \
    -o /out/build/base.apk /out/build/res.zip
"$jdk/javac" -Xlint:-options -Werror -source 17 -target 17 -encoding UTF-8 -classpath "$jar" \
    -d "$out/build/classes" $(find "$src/src" -name '*.java')
ok "javac"
"$jdk/java" -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 34 --lib "$jar" \
    --output "$out/build" $(find "$out/build/classes" -name '*.class')
cp "$out/build/base.apk" "$out/build/unaligned.apk"
x86 zip -q -j /out/build/unaligned.apk /out/build/classes.dex
x86 /sdk/android-16/zipalign -f -p 4 /out/build/unaligned.apk /out/build/aligned.apk
ks=$HOME/.cache/artfeed-dev/debug.keystore
[ -f "$ks" ] || fail "no debug keystore (run steps/artfeed-dev.sh build once)"
"$jdk/java" -jar "$bt/lib/apksigner.jar" sign --ks "$ks" --ks-pass pass:android \
    --out "$out/NixBridge-dev.apk" "$out/build/aligned.apk"
ok "signed: $out/NixBridge-dev.apk ($(du -h "$out/NixBridge-dev.apk" | cut -f1))"
[ "$mode" = build ] && exit 0

# a minimal client: connect to an abstract socket, send stdin, print the answers
cat > "$out/bridge-client.c" <<'C'
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
int main(int argc, char **argv) {
  if (argc < 2) return 2;
  int s = socket(AF_UNIX, SOCK_STREAM, 0);
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  size_t n = strlen(argv[1]);
  memcpy(a.sun_path + 1, argv[1], n);
  if (connect(s, (struct sockaddr *)&a, offsetof(struct sockaddr_un, sun_path) + 1 + n)) { perror("connect"); return 1; }
  char buf[65536]; ssize_t r;
  while ((r = read(0, buf, sizeof buf)) > 0) write(s, buf, r);
  shutdown(s, SHUT_WR);
  /* recvmsg: a passed file descriptor (usb_open) is reported and its first bytes shown
     (usbfs: reading the fd gives the device descriptor: 12 01 … vid pid) */
  char cbuf[CMSG_SPACE(sizeof(int))];
  for (;;) {
    struct iovec io = {buf, sizeof buf};
    struct msghdr m = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof cbuf};
    r = recvmsg(s, &m, 0);
    if (r <= 0) break;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c)) {
      if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
        int fd; memcpy(&fd, CMSG_DATA(c), sizeof fd);
        unsigned char d[18]; ssize_t k = read(fd, d, sizeof d);
        fprintf(stderr, "[fd %d received, read %zd bytes:", fd, k);
        for (ssize_t i = 0; i < k; i++) fprintf(stderr, " %02x", d[i]);
        fprintf(stderr, "]\n");
      }
    }
    if (getenv("COUNT")) { static long total; total += r; fprintf(stderr, "\r%ld bytes", total); }
    else fwrite(buf, 1, r, stdout);
  }
  if (getenv("COUNT")) fprintf(stderr, "\n");
  return 0;
}
C
clang=$(nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." nixpkgs#llvmPackages.clang-unwrapped)/bin/clang
lld=$(nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." nixpkgs#llvmPackages.lld)/bin
PATH=$lld:$PATH "$clang" --target=aarch64-linux-android35 --sysroot="$ndk" -resource-dir "$ndk/../lib/clang/21" \
    -fuse-ld=lld -Wl,-dynamic-linker,/system/bin/linker64 -O2 "$out/bridge-client.c" -o "$out/bridge-client"
[ -x "$out/bridge-client" ] || fail "client build"
ok "client"

adb get-state >/dev/null 2>&1 || fail "phone not connected over adb"
adb install -r "$out/NixBridge-dev.apk" >/dev/null && ok "installed"
adb shell pm grant $dev android.permission.POST_NOTIFICATIONS
adb shell pm grant $dev android.permission.READ_MEDIA_IMAGES
# Workstation starts ws-agent in Nix-on-Droid (update.sh's audit lists the dev copy;
# revoke: adb shell pm revoke lineage.rango.nixbridge.dev com.termux.nix.permission.RUN_COMMAND)
adb shell pm grant $dev com.termux.nix.permission.RUN_COMMAND
adb push "$out/bridge-client" /data/local/tmp/bridge-client >/dev/null
adb shell chmod 755 /data/local/tmp/bridge-client
adb shell am force-stop $dev
adb shell am start -n $dev/lineage.rango.nixbridge.StatusActivity >/dev/null
sleep 2
# the client runs as the dev app itself (run-as, debuggable dev build): SELinux doesn't let
# the adb shell connect to an app's socket; the server accepts its own uid
adb shell "run-as $dev sh -c 'mkdir -p files && cat /data/local/tmp/bridge-client > files/bridge-client && chmod 700 files/bridge-client'"
req() { echo "→ $1"; printf '%s\n' "$1" | adb shell run-as $dev files/bridge-client $dev; }
req '{"op":"ping"}'
req '{"op":"clip","text":"hello from the Nix bridge test"}'
req '{"op":"notify","title":"Nix bridge test","text":"tap: opens Nix-on-Droid"}'
pic=$(adb shell 'ls /sdcard/Pictures/*.jpg /sdcard/DCIM/Camera/*.jpg 2>/dev/null | head -1' | tr -d '\r')
[ -n "$pic" ] && req "{\"op\":\"scan\",\"paths\":[\"$pic\"]}"
req '{"op":"scan","paths":["/data/local/tmp/bridge-client"]}'
req '{"op":"nope"}'
# share: header line + raw bytes; the share sheet opens on the phone (dismissed with Back)
body='hello from droid share — a test log line'
n=$(printf '%s' "$body" | wc -c)
echo "→ share test.log ($n bytes)"
{ printf '{"op":"share","name":"../test.log","size":%d}\n' "$n"; printf '%s' "$body"; printf '{"op":"ping"}\n'; } |
    adb shell run-as $dev files/bridge-client $dev
sleep 2
adb shell dumpsys activity activities | grep -m1 -oE 'ChooserActivity|ResolverActivity' && ok "share sheet open" || echo "✗ no share sheet in the activity stack"
adb shell "run-as $dev sh -c 'ls cache/share/*/ && cat cache/share/*/test.log; echo'"
adb shell input keyevent KEYCODE_BACK
echo "→ share with an oversized length (must refuse and close)"
printf '{"op":"share","name":"x","size":9999999999}\n{"op":"ping"}\n' | adb shell run-as $dev files/bridge-client $dev
req '{"op":"share","text":"shared text from the bridge test"}'
sleep 2; adb shell input keyevent KEYCODE_BACK
echo "clipboard now: $(adb shell cmd clipboard get-primary-clip 2>/dev/null | head -c 120 || true)"

# ── build 18 ops ──
req '{"op":"status"}'
req '{"op":"usb_list"}'
usb=$(printf '{"op":"usb_list"}\n' | adb shell run-as $dev files/bridge-client $dev |
      python3 -c 'import json,sys; d=json.load(sys.stdin).get("devices",[]); print(d[0]["name"] if d else "")')
if [ -n "$usb" ]; then
  echo "→ usb_open $usb (answer the dialog on the phone)"
  printf '{"op":"usb_open","device":"%s"}\n' "$usb" | adb shell run-as $dev files/bridge-client $dev
else
  echo "  (no USB device on the phone: usb_open not tried)"
fi
# microphone: the dev copy may record only while it is in the foreground → status page up
adb shell pm grant $dev android.permission.RECORD_AUDIO
adb shell am start -n $dev/lineage.rango.nixbridge.StatusActivity >/dev/null; sleep 1
echo "→ record 2 s (expect a header line + 64000 bytes)"
printf '{"op":"record","seconds":2}\n' | adb shell "run-as $dev env COUNT=1 files/bridge-client $dev" | head -c 200; echo
# inbox: a share as ShareReceiver would leave it, fetched and deleted
tok=0123456789abcdef0123456789abcdef
printf '{"action":"save","text":"t","files":[{"name":"a.txt","mime":"text/plain"}]}' > "$out/meta.json"
adb push "$out/meta.json" /data/local/tmp/inbox-meta.json >/dev/null
adb shell "run-as $dev sh -c 'mkdir -p files/inbox/$tok && printf hello > files/inbox/$tok/a.txt && cat /data/local/tmp/inbox-meta.json > files/inbox/$tok/meta.json'"
req "{\"op\":\"inbox\",\"token\":\"$tok\"}"
echo
req "{\"op\":\"inbox_done\",\"token\":\"$tok\"}"
req '{"op":"inbox","token":"../../etc"}'
# the share target itself (dialog with the actions; Back closes it)
adb shell "am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT 'share-in test' -n $dev/lineage.rango.nixbridge.ShareReceiver" >/dev/null
sleep 2; adb shell dumpsys activity activities | grep -m1 -o "ShareReceiver" && ok "share target dialog open"
adb shell input keyevent KEYCODE_BACK
