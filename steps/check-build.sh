#!/usr/bin/env bash
# Pre-sign check of an UNSIGNED build (after fetch.sh, before the 3½ h signing):
# did every one of our patches/extras land in the target-files?
#   ./steps/check-build.sh <build dir>        (dir with lineage_rango-target_files.zip)
# Read-only. Exits 1 on any missing item. Items marked (build 11+) are the
# nix_app domain, phantom-killer default and GrapheneOS fingerprint fix; on a
# build 10 zip they fail — expected (that is how the script was validated).
set -euo pipefail
ok()   { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() { printf '\033[31m✗ %s\033[0m\n' "$*"; exit 1; }
cd "$(dirname "$0")/.."
d=$(realpath "${1:?usage: $0 <build dir>}")
tf=$(ls "$d"/*-target_files*.zip 2>/dev/null | grep -v signed | head -1) || true
[ -n "$tf" ] || fail "no unsigned *-target_files.zip in $d"
pkg() { nix build --no-link --print-out-paths --inputs-from "$(dirname "$0")/.." "nixpkgs#$1"; }
"$(pkg python3)/bin/python3" -I - "$tf" extras/sepolicy/certs/nix-on-droid-fdroid.x509.pem <<'EOF'
import base64, hashlib, re, struct, sys, zipfile, io
tf, pem = sys.argv[1], sys.argv[2]
z = zipfile.ZipFile(tf)
names = set(z.namelist())
fails = 0
def r(cond, msg):
    global fails
    fails += not cond
    print(("PASS  " if cond else "FAIL  ") + msg, flush=True)
def read(n): return z.read(n).decode(errors="replace")
def dex_has(apk_member, needle):
    """class/string present in any classes*.dex of an APK/JAR inside the target-files"""
    with zipfile.ZipFile(io.BytesIO(z.read(apk_member))) as a:
        return any(needle.encode() in a.read(m) for m in a.namelist() if re.match(r"classes\d*\.dex$", m))

cil = "".join(read(n) for n in names if n.endswith("_sepolicy.cil") and "/mapping/" not in n)
seapp = "".join(read(n) for n in names if n.endswith("seapp_contexts"))
macp = {n: read(n).lower() for n in names if n.endswith("mac_permissions.xml")}
props = "".join(read(n) for n in names if n.endswith("/build.prop"))

print("== native /nix (build 7–10 items)")
r("(type nix_mnt_file)" in cil and "(allow zygote nix_mnt_file (dir (getattr mounton)))" in cil, "sepolicy: zygote may mount on /nix")
r("(allow zygote app_data_file (filesystem (mount relabelfrom relabelto)))" in cil, "sepolicy: /dev/shm context= mount for zygote")
r("ro.nix.package=com.termux.nix" in props, "ro.nix.package set")
r("ROOT/nix/README" in names and "ROOT/usr/bin/README" in names, "/nix and /usr/bin mountpoints in the root image")
r("SYSTEM/etc/resolv.conf" in names, "/etc/resolv.conf in the image")

print("== build 11+: nix_app domain")
r("(type nix_app)" in cil, "sepolicy: nix_app type exists")
r("(allow nix_app app_data_file (file (link)))" in cil, "sepolicy: nix_app may hard-link its own files")
r("(allow nix_app app_data_file (sock_file (link)))" in cil, "sepolicy (build 14+): nix_app may hard-link sockets (ssh ControlMaster)")
r("(allow priv_app_all nix_app (unix_stream_socket (connectto)))" in cil,
  "sepolicy (build 15+): the art feed (priv_app_all) may connect to nix_app's embedding server")
# app ptys are untrusted_app_all_devpts (create_pty), NOT devpts — build 10's rule on
# devpts never applied (2026-11-16: bash stayed non-interactive)
r(re.search(r"\(allowx nix_app untrusted_app_all_devpts \(ioctl chr_file \(\(range 0x542a 0x542d\)\)\)\)", cil) is not None, "sepolicy: nix_app gets TCGETS2..TCSETSF2 on its ptys (untrusted_app_all_devpts)")
r("(allowx untrusted_app_all devpts" not in cil, "sepolicy: build 10's ineffective devpts rule is gone")
r(re.search(r"^user=_app seinfo=nix_app name=com\.termux\.nix domain=nix_app type=app_data_file levelFrom=", seapp, re.M) is not None, "seapp_contexts: nix_app entry")
# build 17+: MLS connectto needs equal levels (l1 eq l2) — nix_app must get the same
# levelFrom as the privileged apps it talks to (Nix bridge, art feed)
def lvl(dom):
    m = re.search(r"^user=_app\b[^\n]*\bdomain=" + dom + r"\b[^\n]*\blevelFrom=(\w+)", seapp, re.M)
    return m.group(1) if m else None
r(lvl("nix_app") is not None and lvl("nix_app") == lvl("priv_app_36"), f"seapp_contexts (build 17+): nix_app level = privileged apps' level (MLS connectto; nix_app {lvl('nix_app')}, priv_app_36 {lvl('priv_app_36')})")
body = "".join(l for l in open(pem).read().splitlines() if l and not l.startswith("-----"))
cert = base64.b64decode(body).hex()
hit = [n for n, x in macp.items() if cert in x and 'seinfo value="nix_app"' in x]
r(bool(hit), "mac_permissions: Nix-on-Droid F-Droid cert → seinfo nix_app" + (f" ({hit[0]})" if hit else ""))
r("persist.sys.fflag.override.settings_enable_monitor_phantom_procs=false" in props, "build.prop: phantom process killer off by default")

print("== build 11+: fingerprint fix moved to Settings (GrapheneOS)")
settings = [n for n in names if re.search(r"/priv-app/Settings/Settings\.apk$", n)]
r(bool(settings), "Settings.apk found" + (f" ({settings[0]})" if settings else ""))
if settings:
    r(dex_has(settings[0], "Lcom/google/hardware/biometrics/sidefps/IFingerprintExt;"), "Settings: IFingerprintExt AIDL class compiled in")
    r(dex_has(settings[0], "resumeEnroll"), "Settings: resumeEnroll present")
svc = [n for n in names if n.endswith("/framework/services.jar")]
if svc:
    r(not dex_has(svc[0], "com.google.hardware.biometrics.sidefps.IFingerprintExt"), "services.jar: our old frameworks/base resume code is gone")
else:
    r(False, "services.jar not found")

print("== build 12+: Quick Share extension keeps Google's signature")
# re-signed MoseyApp crash-looped ("Denied access to unsuspend method" from GMS) — patches/device/google/rango
r(re.search(r'^name="MoseyApp\.apk" certificate="PRESIGNED"', read("META/apkcerts.txt"), re.M) is not None, "apkcerts: MoseyApp.apk PRESIGNED")

print("== build 12+: art feed on the -1 page")
r("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk" in names, "ArtFeed.apk in system_ext/priv-app")
r("SYSTEM_EXT/etc/permissions/privapp-permissions-lineage.rango.artfeed.xml" in names, "ArtFeed privapp-permissions xml (a user build won't boot without it)")
if "SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk" in names:
    r(dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "com.google.android.libraries.launcherclient.ILauncherOverlay"), "ArtFeed: overlay service compiled in")
    r(dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "lineage.rango.tpu-embed"), "ArtFeed (build 15+): search client (EmbedClient) compiled in")
    r(dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "com.termux.nix.RUN_COMMAND"), "ArtFeed (build 15+): starts the NPU server via Nix-on-Droid (NixStarter)")
    r(dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "Llineage/rango/artfeed/ShareActivity;"), "ArtFeed (build 15+): share-a-photo search (ShareActivity)")
    r(dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "Llineage/rango/artfeed/DailyWallpaper;"), "ArtFeed (build 15+): daily art wallpaper job")
    if dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "Llineage/rango/artfeed/SkyWallpaper;"):
        r(True, "ArtFeed (build 19+): Sky live wallpaper compiled in")
    else:
        print("note  ArtFeed: no Sky live wallpaper in this build (build 19+)")
    # build 30: watercolour Mist on the GPU, its colours reported to Material You, preview screen
    if dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "Llineage/rango/artfeed/SmokeGl;"):
        r(dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "Llineage/rango/artfeed/SkyPreviewActivity;")
          and dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "onComputeColors"),
          "ArtFeed (build 30+): watercolour Sky wallpaper (GPU), system colours, preview screen")
        # the default wallpaper lands in LineageOS's overlay → the auto-generated framework-res RRO
        # (framework-res.apk itself keeps AOSP's images): every slot must be our file
        import hashlib, os
        want = hashlib.sha256(open("extras/wallpaper/default_wallpaper.png", "rb").read()).hexdigest() if os.path.exists("extras/wallpaper/default_wallpaper.png") else ""
        # every framework-res RRO (build 31 also has a "characteristics" one without wallpapers)
        got = set()
        for rro in (n for n in names if "/overlay/framework-res__" in n and n.endswith(".apk")):
            with zipfile.ZipFile(io.BytesIO(z.read(rro))) as a:
                for n in a.namelist():
                    if "default_wallpaper" in n and n.endswith(".png") and "television" not in n:
                        got.add(hashlib.sha256(a.read(n)).hexdigest())
        r(bool(want) and got == {want},
          "framework-res overlay (build 30+): the watercolour default wallpaper in every slot (" + str(len(got)) + " distinct image(s))")
    else:
        print("note  ArtFeed: flow-line Sky wallpaper in this build (watercolour from build 30)")
    if dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "Llineage/rango/artfeed/ClaudeAsk;"):
        r(dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "lineage.rango.art-ask")
          and dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "art-askd"),
          "ArtFeed (build 26+): Claude — Tell me more / Read the text via art-ask in Nix-on-Droid (socket + art-askd)")
        r(dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "Read text here"),
          "ArtFeed (build 26+): Read text here in the zoom view (the zoomed-in part)")
        r("(allow priv_app_all nix_app (unix_stream_socket (connectto)))" in cil,
          "sepolicy (build 26+): the art feed may reach art-ask in nix_app (rule 0003, no new rule)")
        if dex_has("SYSTEM_EXT/priv-app/ArtFeed/ArtFeed.apk", "sampleFor"):
            r(True, "ArtFeed (build 27+): reading decodes large images at >= 2576 px and sends up to 4096 px (art-ask crops)")
        else:
            print("note  ArtFeed: reading still sends 1568 px (build 27+)")
    else:
        print("note  ArtFeed: no Claude features in this build (build 26+)")
r("SYSTEM_EXT/etc/default-permissions/default-permissions-lineage.rango.artfeed.xml" in names,
  "ArtFeed (build 15+): Nix-on-Droid RUN_COMMAND pre-granted (default-permissions xml)")
print("== build 16+: Nix bridge (clipboard, notifications, media index for Nix-on-Droid)")
nb = "SYSTEM_EXT/priv-app/NixBridge/NixBridge.apk"
r(nb in names, "NixBridge.apk in system_ext/priv-app")
r("SYSTEM_EXT/etc/permissions/privapp-permissions-lineage.rango.nixbridge.xml" in names, "NixBridge privapp-permissions xml (a user build won't boot without it)")
r("SYSTEM_EXT/etc/default-permissions/default-permissions-lineage.rango.nixbridge.xml" in names, "NixBridge notifications + media read pre-granted (default-permissions xml)")
if nb in names:
    r(dex_has(nb, "lineage.rango.nixbridge"), "NixBridge: server (socket name) compiled in")
    r(dex_has(nb, "Llineage/rango/nixbridge/ShareProvider;"), "NixBridge: share provider (droid share) compiled in")
    # build 17: status / record / usb / Share → Nix-on-Droid (inbox), photo search, keys, NFC
    if dex_has(nb, "Llineage/rango/nixbridge/Device;"):
        for cls, what in (("Device", "status (battery/thermal/network)"), ("Mic", "record (microphone)"),
                          ("Usb", "usb_list / usb_open (fd passing)"), ("Inbox", "inbox (shares into Nix)"),
                          ("ShareReceiver", "Share → Nix-on-Droid target"),
                          ("SearchActivity", "Photo search screen (launcher icon)"),
                          ("NightlyJob", "overnight job (charging + idle → nix-nightly)"),
                          ("Keys", "hardware key in the security chip (key_create/pub/sign)"),
                          ("ConfirmActivity", "fingerprint confirmation for key signatures"),
                          ("Nfc", "YubiKey PIV over NFC (allowlisted APDUs)"),
                          ("NfcActivity", "'hold the YubiKey to the phone' screen")):
            r(dex_has(nb, f"Llineage/rango/nixbridge/{cls};"), f"NixBridge (build 17+): {what} compiled in")
        # build 18: skylog / rfscan (roadmap step 6)
        if dex_has(nb, "Llineage/rango/nixbridge/Sense;"):
            for cls, what in (("Sense", "skylog sensing (GNSS/AGC/magnetometer, no position)"),
                              ("SkylogJob", "skylog 15-min sampler"), ("RfScan", "rfscan (Wi-Fi, BLE, classic, P2P, cells)")):
                r(dex_has(nb, f"Llineage/rango/nixbridge/{cls};"), f"NixBridge (build 18+): {what} compiled in")
        else:
            print("note  NixBridge: no skylog/rfscan in this build (build 18+)")
        # build 19: quick-settings tiles
        if dex_has(nb, "Llineage/rango/nixbridge/Tiles;"):
            for cls, what in (("Tiles$Rfscan", "rfscan tile"), ("Tiles$Skylog", "skylog tile")):
                r(dex_has(nb, f"Llineage/rango/nixbridge/{cls};"), f"NixBridge (build 19+): {what} compiled in")
            r("(allow shell rango_tailnet_prop (property_service (set)))" in cil,
              "sepolicy (build 19+): adb may switch the tailnet (sys.rango.tailnet)")
        else:
            print("note  NixBridge: no quick-settings tiles in this build (build 19+)")
        dp = read("SYSTEM_EXT/etc/default-permissions/default-permissions-lineage.rango.nixbridge.xml")
        r("com.termux.nix.permission.RUN_COMMAND" in dp, "NixBridge (build 17+): RUN_COMMAND pre-granted (inbox, photo search, overnight job, skylog sampler)")
        r("RECORD_AUDIO" not in dp and "ACCESS_FINE_LOCATION" not in dp, "NixBridge (build 17+): microphone + location NOT pre-granted (user allows them on first use)")
    else:
        print("note  NixBridge: no build-18 ops in this build (status/record/usb/inbox checks skipped)")
r("(allow nix_app priv_app_all (unix_stream_socket (connectto)))" in cil, "sepolicy: nix_app may connect to the Nix bridge (priv_app_all)")
# build 24: Workstation (Claude Code front end; docs/workstation.md)
if nb in names and dex_has(nb, "Llineage/rango/nixbridge/WorkstationActivity;"):
    with zipfile.ZipFile(io.BytesIO(z.read(nb))) as a:
        inner = set(a.namelist())
        manifest = a.read("AndroidManifest.xml")
    r(all(f"assets/ws/{f}" in inner for f in ("index.html", "app.js", "style.css", "cm.js", "cm-licenses.txt")),
      "NixBridge (build 24+): Workstation pages + CodeMirror bundle + licences in the APK")
    perm = "android.permission.INTERNET"
    r(perm.encode() not in manifest and perm.encode("utf-16-le") not in manifest,
      "NixBridge (build 24+): no INTERNET permission (only the dev copy talks TCP to ws-agent)")
    r("(allow priv_app_all nix_app (unix_stream_socket (connectto)))" in cil,
      "sepolicy (build 24+): the bridge may connect to ws-agent's socket in nix_app (rule 0003, no new rule)")
    r(b"android.speech.RecognitionService" in manifest or "android.speech.RecognitionService".encode("utf-16-le") in manifest,
      "NixBridge (build 24+): may see speech recognizers (Workstation mic)")
    # build 25: terminal tabs (Termux terminal-emulator/terminal-view, shells in ws-agent)
    if dex_has(nb, "Llineage/rango/nixbridge/Terminals;"):
        r(dex_has(nb, "Lcom/termux/view/TerminalView;") and dex_has(nb, "Lcom/termux/terminal/TerminalEmulator;")
          and dex_has(nb, "Lcom/termux/view/SelectionActions;"),
          "NixBridge (build 25+): Workstation terminal (Termux emulator + view, selection actions) compiled in")
        r(not dex_has(nb, "Lcom/termux/terminal/JNI;"),
          "NixBridge (build 25+): no local process (Termux's JNI left out: shells run in ws-agent)")
        with zipfile.ZipFile(io.BytesIO(z.read(nb))) as a:
            font = a.read("assets/fonts/JetBrainsMonoNerdFontMono-Regular.ttf") if "assets/fonts/JetBrainsMonoNerdFontMono-Regular.ttf" in inner else b""
        r(hashlib.sha256(font).hexdigest() == "f01031f40e48dc29e1112e6b0b0450a2c6cd097f3f35cfff05c55cb311f8034c"
          and all(f"assets/fonts/{f}" in inner for f in ("JetBrainsMono-OFL.txt", "NerdFonts-LICENSE.txt", "NerdFonts-license-audit.md"))
          and all(f"assets/licenses/termux/{f}" in inner for f in ("LICENSE-Apache-2.0.txt", "NOTICE.md")),
          "NixBridge (build 25+): terminal font (JetBrains Mono Nerd Font 3.4.0) + font and Termux licences in the APK")
        # build 27: host menu (several machines), second key row, chat/terminal divider
        if dex_has(nb, "ws-terminals"):
            r(dex_has(nb, "Open a terminal on another machine") and dex_has(nb, "PGUP")
              and dex_has(nb, "Drag to resize the chat and the terminal; double-tap to reset"),
              "NixBridge (build 27+): Workstation host menu, second extra-keys row, draggable divider")
        else:
            print("note  NixBridge: no Workstation polish in this build (build 27+)")
        if dex_has(nb, "retrying every 15 s while this screen is open"):
            r(True, "NixBridge (build 28+): dropped remote tabs reconnect by themselves (every 15 s, ~10 min, no focus change)")
        else:
            print("note  NixBridge: no automatic reconnect in this build (build 28+)")
        if dex_has(nb, "agent gone: restarting it"):
            r(True, "NixBridge (build 28+): Workstation restarts a dead agent by itself (at most once per 2 min)")
        else:
            print("note  NixBridge: dead agent needs 'Start again' in this build (build 28+)")
        rc = "SYSTEM_EXT/priv-app/ReadClaude/ReadClaude.apk"
        if rc in names:
            r(dex_has(rc, "lineage.rango.read") and dex_has(rc, "photo") and dex_has(rc, "art-askd"),
              "ReadClaude (build 28+): Read with Claude app — share/pick/photo → art-ask context photo on its own socket")
            r("SYSTEM_EXT/etc/default-permissions/default-permissions-lineage.rango.read.xml" in names,
              "ReadClaude (build 28+): RUN_COMMAND pre-granted (default-permissions)")
            r(dex_has(rc, "lineage/rango/read/CameraBridge"),
              "ReadClaude (build 28+): CameraBridge for the camera's Read mode (signature permission)")
            ap = next((n for n in names if n.endswith("/Aperture/Aperture.apk")), None)
            r(ap is not None and dex_has(ap, "lineage.rango.read.detect"),
              "Aperture (build 28+): Read mode (text boxes from Read with Claude, tap to read; patch)")
        else:
            print("note  no Read with Claude app in this build (build 28+)")
        bn = "SYSTEM_EXT/priv-app/Bench/Bench.apk"
        if bn in names:
            r(dex_has(bn, "lineage.rango.bench") and dex_has(bn, "article") and dex_has(bn, "tpu-embedd")
              and dex_has(bn, "hn.algolia.com") and dex_has(bn, "export.arxiv.org"),
              "Bench (build 28+): engineering reading app — sources, TPU ranking, Claude on a tap (art-ask context article)")
            r("SYSTEM_EXT/etc/default-permissions/default-permissions-lineage.rango.bench.xml" in names,
              "Bench (build 28+): RUN_COMMAND pre-granted (default-permissions)")
            r(dex_has(bn, "Llineage/rango/bench/DocActivity;") and dex_has(bn, "Llineage/rango/bench/Library;"), "Bench (build 35+): Documents")
        else:
            print("note  no Bench app in this build (build 28+)")
    else:
        print("note  NixBridge: no Workstation terminal in this build (build 25+)")
else:
    print("note  NixBridge: no Workstation in this build (build 24+)")
# build 29: Messaging (patch packages/apps/Messaging): one-time codes, scheduled send, TPU scam
# check, Read with Claude, Everforest; privileged so it may reach the TPU embedding server
msg = "PRODUCT/priv-app/messaging/messaging.apk"
if msg in names and dex_has(msg, "Lcom/android/messaging/rango/Scam;"):
    r(dex_has(msg, "Lcom/android/messaging/rango/Otp;") and dex_has(msg, "Lcom/android/messaging/rango/CopyCode;")
      and dex_has(msg, "Lcom/android/messaging/rango/Schedule$Alarm;") and dex_has(msg, "insertNewMessageKeepingDraft")
      and dex_has(msg, "rango_scam_examples.bin"),
      "Messaging (build 29+): Copy code, Send later (keeps the newer draft), scam check compiled in (patch)")
    with zipfile.ZipFile(io.BytesIO(z.read(msg))) as a:
        model = [a.read(n) for n in a.namelist() if n.startswith("res/") and a.getinfo(n).file_size == 3080]
    r(any(len(m) == 3080 and struct.unpack_from("<i", m)[0] == 768 for m in model),
      "Messaging (build 29+): scam model in the APK (768-dim logistic regression, res/raw/rango_scam_model)")
    r(dex_has(msg, "lineage.rango.read"),
      "Messaging (build 29+): Read with Claude on a long-pressed picture")
    r(not any(n.startswith("PRODUCT/app/messaging/") for n in names),
      "Messaging (build 29+): installed as a privileged app only (priv_app → TPU embedding server)")
    r(nb in names and dex_has(nb, "Llineage/rango/nixbridge/TpuEmbedStart;"),
      "NixBridge (build 29+): starts the TPU embedding server for Messaging (signature permission, no RUN_COMMAND in Messaging)")
else:
    print("note  stock Messaging in this build (build 29+)")
# build 29: did every patch of this repo land? (build.log lists each one as remote-build applies it;
# a failing `git am` stops the build, so this catches a stale/partial patch set) + a libc marker
import os
blog = os.path.join(os.path.dirname(sys.argv[1]), "build.log")
if os.path.exists(blog):
    applied = set(re.findall(r"^  (\S+): (\d{4}-\S+\.patch)$", open(blog, errors="replace").read(), re.M))
    repo = set()
    for root, _, files in os.walk("patches"):
        for f in files:
            if f.endswith(".patch"):
                repo.add((os.path.relpath(root, "patches"), f))
    missing = sorted(repo - applied)
    r(not missing, f"patches: all {len(repo)} of this repo applied in the build (build.log)"
      + ("" if not missing else " — missing: " + ", ".join(f"{d}/{f}" for d, f in missing[:6])))
    if any(f.startswith("0004-axp-") for d, f in applied if d == "bionic"):
        libc = z.read("SYSTEM/lib64/bootstrap/libc.so") if "SYSTEM/lib64/bootstrap/libc.so" in names else b""
        r(b"atfork handlers" in libc, "bionic (build 29+): hardened pthread_atfork (AXP 0018/0019) in libc")
else:
    print("note  no build.log next to the target-files — patch list not checked")
# build 29: updates over the air from the build host (Updater trusts the build host's certificate for its address)
up = next((n for n in names if n.endswith("/Updater/Updater.apk")), None)
if "lineage.updater.uri=https://updates.invalid" in props:
    print("note  Updater still points at updates.invalid in this build (build 29+)")
else:
    m = re.search(r"lineage\.updater\.uri=(\S+)", props)
    r(m is not None and m.group(1).startswith("https://") and ":8443/" in m.group(1),
      "Updater (build 29+): lineage.updater.uri → the build host's update server (" + (m.group(1) if m else "missing") + ")")
    if up:
        with zipfile.ZipFile(io.BytesIO(z.read(up))) as a:
            upres = a.namelist()
            pem = open("extras/updater/rango_updates.pem", "rb").read() if __import__("os").path.exists("extras/updater/rango_updates.pem") else b""
            has_cert = any(a.read(n).strip() == pem.strip() for n in upres if n.startswith("res/") and a.getinfo(n).file_size == len(pem))
        r(any("rango_network_security" in n for n in upres) and has_cert,
          "Updater (build 29+): network security config + the build host's update certificate in the APK")
    # build 34: download over a direct Wi-Fi link (Updater patch 0004)
    if up and dex_has(up, "Lorg/lineageos/updater/download/DirectLink;"):
        lp = __import__("os").path.exists("extras/updater/rango_link.pem") and open("extras/updater/rango_link.pem", "rb").read()
        with zipfile.ZipFile(io.BytesIO(z.read(up))) as a:
            r(bool(lp) and any(a.read(n).strip() == lp.strip() for n in a.namelist() if n.startswith("res/") and a.getinfo(n).file_size == len(lp)),
              "Updater (build 34+): the direct link's certificate in the APK")
        r(re.search(r"lineage\.updater\.direct_link\.port=\d+", props) is not None, "Updater (build 34+): direct link port property")
        # build 34 lacked it: joined the link, then every connection timed out (Android 17's local network
        # protection drops packets of apps that target SDK 37 without it; ≤ 36 get it automatically)
        with zipfile.ZipFile(io.BytesIO(z.read(up))) as a:
            mf = a.read("AndroidManifest.xml").replace(b"\0", b"")
        dp = "".join(read(n) for n in names if "/default-permissions/" in n and "updater" in n.lower())
        r(b"ACCESS_LOCAL_NETWORK" in mf and "ACCESS_LOCAL_NETWORK" in dp,
          "Updater (build 35+): ACCESS_LOCAL_NETWORK requested and pre-granted (direct link)")
        # by content: the source file org.lineageos.updater.xml is installed as Updater.xml
        pa = "".join(m for n in names if "/etc/permissions/" in n and n.endswith(".xml")
                     for m in re.findall(r'<privapp-permissions package="org\.lineageos\.updater">.*?</privapp-permissions>', read(n), re.S))
        r("android.permission.CONNECTIVITY_USE_RESTRICTED_NETWORKS" in pa,
          "Updater (build 34+): CONNECTIVITY_USE_RESTRICTED_NETWORKS in the privapp list (a user build won't boot without it)")
    else:
        print("note  Updater: no direct link in this build (build 34+)")
# build 31: Everforest dark colours for Material You (frameworks/base 0011) + Settings icon accents
sysui = next((n for n in names if n.endswith("/SystemUI.apk")), None)
if sysui and dex_has(sysui, "Lcom/android/systemui/theme/EverforestColors;"):
    r(True, "SystemUI (build 31+): Everforest dark colours for the Everforest palette (patch)")
    st = next((n for n in names if n.endswith("/Settings.apk") and "/priv-app/Settings/" in n), None)
    if st:
        with zipfile.ZipFile(io.BytesIO(z.read(st))) as a:
            arsc = a.read("resources.arsc")
        # 0xFF83C092 / 0xFFD699B6 (little-endian ARGB) among the homepage colours
        r(bytes.fromhex("92c083ff") in arsc and bytes.fromhex("b699d6ff") in arsc,
          "Settings (build 31+): homepage icons in Everforest accents (patch)")
else:
    print("note  SystemUI: stock Material You colours in this build (Everforest dark from build 31)")
# build 31: launcher icons as watercolour dabs, glyphs for every app (patch frameworks/libs/systemui)
lq = next((n for n in names if n.endswith("/Launcher3QuickStep.apk")), None)
if lq and dex_has(lq, "PigmentDab"):
    r(dex_has(lq, "pigmentKey"), "Launcher3 (build 31+): pigment-dab themed icons compiled in (patch)")
else:
    print("note  Launcher3: stock themed icons in this build (pigment dabs from build 31)")
# build 30: our update screen (patch packages/apps/Updater 0002, rango/): Everforest, current build,
# "What's new" from the update server; settings page in the same look. R8 optimizes the app, so
# check what survives it: the property read in the code, our strings in the resources.
if up and dex_has(up, "ro.rango.build"):
    with zipfile.ZipFile(io.BytesIO(z.read(up))) as a:
        arsc = a.read("resources.arsc")
    r(b"What's new" in arsc and b"Install from a file" in arsc and b"Update settings" in arsc,
      "Updater (build 30+): our update screen + settings page compiled in (patch)")
    m = re.search(r"ro\.rango\.build=(\d+)", props)
    r(m is not None, "Updater (build 30+): ro.rango.build in the build props (" + (m.group(1) if m else "missing") + ")")
else:
    print("note  Updater: stock LineageOS screen in this build (our screen from build 30)")
# build 29: own icons for Nix bridge + Photo search; versionCode = build number (icon cache)
if nb in names:
    with zipfile.ZipFile(io.BytesIO(z.read(nb))) as a:
        nbres = a.namelist()
    if any("ic_nixbridge" in n for n in nbres):
        r(any("ic_photosearch" in n for n in nbres) and dex_has(nb, "ic_tile_skylog"),
          "NixBridge (build 29+): own app + Photo search icons, sky icon on the logger notification")
    else:
        print("note  NixBridge: stock app icon in this build (build 29+)")
# build 20: Tailnet tile + auto-start (system user) and the tun2socks MTU fix
ts = "SYSTEM_EXT/priv-app/TailnetSwitch/TailnetSwitch.apk"
if ts in names:
    r(dex_has(ts, "Llineage/rango/tailnet/TailnetTile;") and dex_has(ts, "Llineage/rango/tailnet/NetworkReceiver;"),
      "TailnetSwitch (build 20+): tile + network receiver compiled in")
    r("(allow system_app rango_tailnet_prop (property_service (set)))" in cil,
      "sepolicy (build 20+): the Tailnet tile (system_app) may switch the tailnet")
    r(re.search(r"\(allowx tailnet_tun self \(ioctl unix_dgram_socket", cil) is not None,
      "sepolicy (build 20+): tun2socks may set tailnet0's MTU/flags (unix_dgram_socket ioctls)")
else:
    print("note  no TailnetSwitch in this build (build 20+)")
# build 33: clipboard sync (platform key, own app user, persistent) + keyboard fix
cs = "SYSTEM_EXT/priv-app/ClipSync/ClipSync.apk"
if cs in names:
    r(dex_has(cs, "Llineage/rango/clipsync/Sync;") and dex_has(cs, "Llineage/rango/clipsync/ClipTile;"),
      "ClipSync (build 33+): sync + tile compiled in")
    r(re.search(r'^name="ClipSync\.apk" certificate="[^"]*platform', read("META/apkcerts.txt"), re.M) is not None,
      "apkcerts: ClipSync.apk on the platform key (background clipboard)")
else:
    print("note  no ClipSync in this build (build 33+)")
# build 34: rounds sheets → the board (an ordinary app, not privileged)
rd = "SYSTEM_EXT/app/Rounds/Rounds.apk"
if rd in names:
    r(dex_has(rd, "Llineage/rango/rounds/RoundsActivity;") and dex_has(rd, "Llineage/rango/rounds/Board;"), "Rounds (build 34+): compiled in")
    r("SYSTEM_EXT/priv-app/Rounds/Rounds.apk" not in names, "Rounds (build 34+): not privileged")
else:
    print("note  no Rounds in this build (build 34+)")
# build 21: shields up at every tailnet start (peers reached the phone's localhost)
rc = "SYSTEM_EXT/etc/init/tailnet.rc"
if rc in names and "service tailnet-prefs" in read(rc):
    r("start tailnet-prefs" in read(rc), "tailnet (build 21+): shields up at every start (tailnet-prefs)")
    r("(allow tailnet_login tailscale_run_file (sock_file (getattr write)))" in cil
      or re.search(r"\(allow tailnet_login tailscale_run_file \(sock_file \([^)]*getattr", cil) is not None,
      "sepolicy (build 21+): tailnet-prefs may wait for tailscaled's socket")
else:
    print("note  no tailnet-prefs in this build (build 21+)")
# build 26: LAN exemption — tailscaled's UDP to the LAN skips a VPN app's tunnel
routes = "SYSTEM_EXT/bin/tailnet-routes"
if routes in names and "goto $LOCAL" in read(routes):
    r("SYSTEM_EXT/bin/tailnet-ip" in names,
      "tailnet (build 26+): tailnet-ip (iproute2 7 with ipproto/sport selectors) installed")
    rt = read(routes)
    r("ipproto udp sport $TS_PORT goto $LOCAL" in rt and "ipproto udp sport $TS_PORT unreachable" in rt
      and "lan del" in rt,
      "tailnet (build 26+): LAN rules — only tailscaled's UDP :41641 to private addresses, off-link refused, removed on down")
    fc = "SYSTEM_EXT/etc/selinux/system_ext_file_contexts"
    r(fc in names and re.search(r"system_ext/bin/tailnet-ip\s+u:object_r:tailnet_tun_exec", read(fc)) is not None,
      "sepolicy (build 26+): tailnet-ip runs in tailnet_tun (no new domain, no new rule)")
    if ">/dev/null 2>&1" in rt.split("lan() {", 1)[-1].split("\n}", 1)[0]:
        r(True, "tailnet (build 27+): tailnet-ip output to /dev/null (no TIOCGWINSZ denial in tailnet_tun)")
    else:
        print("note  tailnet-ip still writes to init's pipe (harmless denial; build 27+)")
    if "</dev/null >/dev/null 2>&1" in rt.split("lan() {", 1)[-1].split("\n}", 1)[0]:
        r(True, "tailnet (build 28+): tailnet-ip stdin from /dev/null too (build 27's denial was on stdin)")
    else:
        print("note  tailnet-ip stdin is still init's pipe (harmless denial; build 28+)")
else:
    print("note  no tailnet LAN exemption in this build (build 26+)")
# build 22: quiet log — the tailscale CLI's harmless lookups, Python's isatty (TCGETS2)
if re.search(r"\(allow tailnet_login proc_stat \(file", cil):
    r(re.search(r"\(dontaudit tailnet_login nix_mnt_file \(dir \([^)]*search", cil) is not None,
      "sepolicy (build 22+): tailnet-prefs' lookups (proc_stat allowed, /nix search not logged)")
    r(re.search(r"\(dontaudit nix_app app_data_file \(file \([^)]*ioctl", cil) is not None
      and re.search(r"\(dontauditx nix_app app_data_file \(ioctl file", cil) is not None,
      "sepolicy (build 22+): Python's isatty on files not logged (nothing new allowed)")
    r(re.search(r"\(dontaudit webview_zygote nix_config_prop", cil) is not None,
      "sepolicy (build 22+): webview_zygote's ro.nix.package lookup not logged")
else:
    print("note  no build-22 quiet-log rules in this build")
l3 = "SYSTEM_EXT/priv-app/Launcher3QuickStep/Launcher3QuickStep.apk"
if l3 in names:
    r(dex_has(l3, "lineage.rango.artfeed"), "Launcher3: points the -1 page at the art feed (patch)")
else:
    r(False, "Launcher3QuickStep.apk not found")

print("ALL PASSED" if not fails else f"{fails} FAILED")
sys.exit(1 if fails else 0)
EOF
