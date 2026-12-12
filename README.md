# lineage-rango-android-native-nix

> **Unofficial personal build** based on LineageOS. Not affiliated with, endorsed by
> or supported by the LineageOS project or Google. Use at your own risk.

LineageOS 24 (Android 17) for the **Pixel 10 Pro Fold** (`rango`), built on a
throwaway Google Cloud VM and **signed at home** with our own keys — so the
bootloader is **relocked with a key nobody else holds** (verified boot, yellow
state), with Google Play (MindTheGapps) and **native Nix** (a real `/nix/store` for
the Nix-on-Droid app, no proot, no root).

The device-independent native-Nix part is published separately and documented there:
**[android-native-nix](https://github.com/1alecthenice1/android-native-nix)**. This
repository is its worked example: the complete build, signing, relock and update
pipeline for one device.

Status (2026-12-12): 33 builds since the first on 2026-11-13, each installed on the
phone as a signed update with the bootloader locked with our key. Native Nix test
suite all passing (glibc programs, `home-manager switch`, local builds, Python
multiprocessing, interactive bash). Updates install via the Updater app (from our
own update server or a local file) **and** recovery sideload, all accepting only our
key. No root (Magisk is optional at signing time, off since build 10).

## In plain terms

This is my personal Android operating system for the Pixel 10 Pro Fold. I build LineageOS from source on a temporary Google Cloud server, sign it with my own keys at home, and relock the phone's bootloader so it only accepts software I signed. It is the full working example behind [android-native-nix](https://github.com/1alecthenice1/android-native-nix).

**What it shows:**
- **A repeatable build pipeline:** scripted steps create the cloud server, build, hand off the output through a storage bucket, and delete the server. A fresh build costs about $2.20; a forgotten server shuts itself off, and a budget alert watches the account.
- **Recovery without a person:** the build server is a spot VM (about half price, but Google can reclaim it at any time). When that happens the pipeline starts a new one, in another zone if needed and the last try on a regular VM, and resumes from a build cache. Build 32 was reclaimed 30 minutes in and finished on its own.
- **Change control:** before each build a script checks that every patch still applies to today's upstream code and that this public copy contains no personal details; after it, a second script checks the output (every patch present, signing and update rules, every added app).
- **Security kept intact:** verified boot with my own keys, updates that only install if I signed them, and no root by default. The cloud server never sees a signing key and can only upload to one bucket.
- **Alerting:** a phone notification at every outcome (ready, failed, server reclaimed, server unreachable, server left running), with step names only.
- **Troubleshooting written down:** every problem hit during the build (hardware quirks, signing failures, an app that crashed every 12 seconds) is recorded with its cause and fix under *Findings worth knowing*.
- **AI on the device:** five apps in this ROM (art feed, Workstation, Read with Claude, Bench, Messaging) use the phone's TPU and/or Claude through one pattern: a ROM app, a socket only the ROM's apps can reach, a program in the Nix environment. The privileged apps hold no model and no credentials; the AI side has no Android rights beyond its sockets. How a single request runs, step by step, and how the practices carry over to data center critical environments: [android-native-nix](https://github.com/1alecthenice1/android-native-nix#from-native-nix-to-on-device-ai).

The rest of this page is the full technical record.

---

## How it works

```
 build host (aarch64 NixOS)                     Google Cloud (spot VM)
 ─────────────────────────                     ──────────────────────
 steps/vm-create.sh  ───────────────────────▶  NixOS image (vm/builder.nix)
                                               └─ podman: Ubuntu 24.04 container
 steps/bucket-setup.sh (once)  ────────────▶  build bucket (14-day lifecycle) +
                                               upload-only service account
 steps/apt-snapshot.sh (when the base image or snapshot changes): pins the build
                     container's Ubuntu snapshot to one verified against the base image
 steps/build.sh      ───────────────────────▶     restore build cache (.repo, ccache,
                                                  factory image) from the bucket, repo
                                                  sync (early cache save of .repo +
                                                  factory right after it), extract blobs,
                                                  build, save ccache, upload + READY
 steps/after-build.sh  waits for READY ◀──────  bucket: target-files, otatools,
   │                   (spot preemption → new VM + restart by itself, ≤ 2×, the last
   │                    on a standard VM; steps/cache-prune.sh drops unused cache sets)
   ├ steps/fetch.sh    ◀──────────────────────    manifest, build.log, SHA256SUMS
   ├ steps/check-build.sh
   └ steps/vm-delete.sh ────────────────────▶  (VM deleted; Google also ends it
                                                after MAX_RUN, default 5 h)
 steps/keys-create.sh   (once; keys never leave home unencrypted)
 steps/sign-native.sh   the same signing natively on an ARM64 host: ~12 min instead
                        of 3.5 h, self-tested byte-identical (docs/signing-on-arm64.md)
 steps/sign.sh          x86-64 container under QEMU: sign APKs/APEXes/AVB,
                        (optional: Magisk into init_boot), OTA zip + fastboot images
 steps/update.sh        OTA onto the locked phone: Updater app or recovery sideload
 steps/prebuild-check.sh before vm/build: scripts, ArtFeed, extras, upstream drift,
                        factory-image match, patches onto today's upstream (on the VM), export
```

- **Build host:** NixOS on a `c2d-highcpu-56` spot VM (56 vCPU, 110 GB RAM),
  4×375 GB local NVMe as RAID 0 for `/src`. Booted from our own GCE image
  (`steps/image-build.sh`) — nixos-anywhere's kexec resets C2D VMs.
- **Build environment:** a pinned Ubuntu 24.04 container with LineageOS's
  documented package list, packages from a dated `snapshot.ubuntu.com` snapshot.
  We tried a NixOS FHS environment first; it hit one missing host piece per run
  (Python modules, `/usr/include`, `crtbeginS.o`/libgcc for the kernel build).
  Matching the environment Google and LineageOS test against was less work.
- **Signing:** on the aarch64 board, Android's x86-64 `otatools` run in an
  x86-64 container under QEMU user emulation. Google's prebuilt APEX/APKs
  (`PRESIGNED`) keep Google's signatures; everything else gets ours.
- **Optional root under a locked bootloader** (`MAGISK=1`, off since build 10):
  `init_boot` is a chained AVB partition on Tensor, so Magisk patches it and only
  `init_boot` is re-signed with our AVB key; `vbmeta` stays valid.

## Additions to LineageOS

| | |
|---|---|
| MindTheGapps (`cinnamonbun`) built in | `extras/extras.mk`, without the Google app (`patches/vendor/gapps`) |
| Fingerprint enrollment fix | `patches/packages/apps/Settings` (GrapheneOS's fix + a fallback) — see below |
| Restrict USB while locked by default | `patches/lineage-sdk` |
| Own boot animation + wallpaper | `extras/` |
| Native `/nix` for one app (Nix without proot): zygote bind + seccomp + `/usr/bin` + `/dev/shm`, `nix_app` SELinux domain pinned to Nix-on-Droid's F-Droid key, phantom process killer off | `patches/{bionic,frameworks/base,system/sepolicy}`, `extras/`, [android-native-nix](https://github.com/1alecthenice1/android-native-nix), [docs/nix-design.md](docs/nix-design.md) |
| Quick Share extension keeps Google's signature (build 12+) | `patches/device/google/rango` — see below |
| Art feed instead of Google's news on the page left of the home screen (build 12+): public-domain works from The Met, Cleveland, Art Institute of Chicago, Rijksmuseum, Wellcome Collection, SMK and (with free keys in `extras/ArtFeed/res/values/keys.xml`) Europeana and the Smithsonian (American Art, Portrait Gallery, Asian Art, Cooper Hewitt, African American History, Hirshhorn; build 14+); modern + contemporary works (1945–, shown with the museum's © line) from Chicago, (with a key) Harvard Art Museums and Creative Commons–licensed works on Europeana (licence on the card; build 14+) — photography by the people who took it — Wikimedia Commons featured pictures and iNaturalist wildlife observations (build 14+); build 17+: the National Gallery of Art, Washington (open-access works from its CC0 open data, compact lists built by `steps/nga-index.py`), paintings with free images from 12 museums via Wikidata (Nationalmuseum Stockholm, National Gallery London, Prado, Hermitage, Uffizi, …) plus the Yale Center for British Art, Biodiversity Heritage Library plates (via Wikimedia Commons) and Library of Congress collections marked "No known restrictions" (photochroms, Japanese prints, WPA posters, FSA/OWI colour photographs); weighted by source, departments in shuffled rotation; an unreachable source sits out 30 min–6 h; Search (build 15+): works seen + saved by meaning, plus the museums' keyword search re-ranked by meaning — embeddings from the NPU model in Nix-on-Droid (EmbeddingGemma 2 text+vision, Tensor G5; the feed starts it through Nix-on-Droid's RUN_COMMAND, pre-granted by the ROM), over an abstract socket that `patches/system/sepolicy` 0003 opens to the art feed only; without Nix-on-Droid it falls back to keyword search; "More like this" on a card, share a photo → "Find art like this", daily art wallpaper from favourites or new works (⋯ menu; build 15+); tap an image for a full-screen zoom view (pinch, pan, double-tap; full size unless metered; build 14+), favourites (long-press, "Saved"), set as wallpaper (home / lock / both, larger rendition where the museum has one), no repeats across restarts (last 5,000), opens at once with the last batch, 600 px images on metered networks (build 13+); build 26+: **Claude on a card** — Tell me more, Read the text (transcription + translation of inscriptions, calligraphy, seals), Read text here in the zoom view, follow-up questions — through Claude Code in Nix-on-Droid on the user's own login, no API key, no tools; build 27+: an on-device text detector on the TPU finds the writing first and Claude gets full-resolution crops of it (now up to a 12,000-visual-token budget: +111 % characters read vs build 26 on 40 museum inscriptions, measured with Claude Opus; Sonnet is the default; [docs/art-feed-claude.md](docs/art-feed-claude.md)) | `extras/ArtFeed`, `patches/packages/apps/Launcher3`; dev build + phone install: `steps/artfeed-dev.sh`; every source checked on the phone (listings, images incl. metered, card text, renderings): `steps/artfeed-dev.sh selftest` |
| Nix bridge (build 16+): the Nix environment in Nix-on-Droid can set the clipboard, post notifications, add files to the media index, open URLs or media files and share any file or text through the share sheet (bytes sent over the socket, served read-only to the chosen app for a day); build 18+: battery/charging/thermal/network status (`droid when --charging --cool -- CMD` for heavy jobs), microphone recording as 16 kHz PCM (permission asked on first use, notification with Stop while it runs), USB devices handed over as an open descriptor after Android's own permission dialog (libusb_wrap_sys_device, like termux-usb), and "Share → Nix-on-Droid" in every app's share sheet (save / transcribe / photos like it / summarize, run by `nix-inbox` through a pre-granted RUN_COMMAND), and a "Photo search" app (launcher icon): your photos by meaning on the NPU, searched by `nix-photo-search` in Nix-on-Droid and shown as a grid (tap opens, long press shares); "photos like this" from the share sheet lands there too; an overnight job (Android's JobScheduler: charging + idle, once a day) runs `nix-nightly`, which indexes new photos and notes when the phone is cool; a P-256 key in the Titan M2 (StrongBox) that signs only after a fingerprint, every time — used by `droid-agent`, the phone's SSH agent; the YubiKey's PIV application over NFC for age/sops decryption (an allowlist of PIV commands: select, verify PIN, ECDH in the retired slots 82–95, read their certificates and the serial — nothing that writes, and never slot 9c); skylog sensing for the Nix side — GNSS satellites + receiver gain per band, magnetometer, pressure, light, one line per second, GNSS fixes dropped so no position is ever recorded — with an optional 15-minute sampler job, and rfscan (Wi-Fi access points, Bluetooth LE advertisers, cell towers; location + nearby-devices permissions asked on first use); Nix-on-Droid runs at `levelFrom=user` since build 17 so its MLS level matches the privileged apps' — a persistent system app on the abstract socket `@lineage.rango.nixbridge` that answers only Nix-on-Droid; `patches/system/sepolicy` 0004 lets that app's domain connect; client `droid` in the phone's Nix configuration | `extras/NixBridge`, [docs/nix-bridge.md](docs/nix-bridge.md) (incl. native vs proot measurements); dev build + protocol test on the phone: `steps/nixbridge-dev.sh test` |
| Workstation (build 24+, terminal tabs 25+): Claude Code on the unfolded Fold in one native screen — chat with Keep / Drop diff cards and Allow / Deny permission cards, file browser + CodeMirror editor, terminal tabs (Termux's emulator, shells in tmux, Reconnect for remote tabs, Run / Attach to chat), offline dictation, notifications, layouts that follow the fold. The agent (Claude Agent SDK) runs unprivileged in the Nix app; the bridge only displays, over a token-checked socket, with no network permission and no new SELinux rule | `extras/NixBridge`, [docs/workstation.md](docs/workstation.md) |
| Read with Claude (build 28+): its own app — pick an image, take a photo or share one (sign, menu, label, page, handwriting, screenshot) and get the writing transcribed and translated, with follow-up questions; the phone's TPU finds the writing and Claude gets full-resolution crops of it, on the user's own Claude login ([docs/art-feed-claude.md](docs/art-feed-claude.md)) | `extras/ReadClaude`; dev build + phone install: `steps/read-dev.sh` |
| Bench (build 28+): engineering reading — computing infrastructure and hardware utilization across embedded, IoT, industrial automation, RF/signals, infrastructure, silicon and (build 33+) critical facilities; engineering blogs and data center trade press, arXiv, Hacker News / Lobsters / forums, FOSDEM + CCC talks; ranked on the phone's TPU from what you save and open, with variety; Claude explains a piece or suggests how to use it on your hardware only when you tap ([docs/bench.md](docs/bench.md)) | `extras/Bench`; dev build + phone install: `steps/bench-dev.sh` |
| Rounds (build 34+): photograph a printed rounds sheet; the user's own board reads it on its NPU, compares every reading with its history and asks only about the doubtful ones, then shows trends, limits ahead and a shift report — arithmetic, no AI after the reading; demonstrated on a made-up site ([docs/rounds.md](docs/rounds.md)) | `extras/Rounds`; dev build + phone install: `steps/rounds-dev.sh` |
| Messaging (build 29+): Copy code from one-time-code notifications, Send later (long-press Send), scam warning for SMS/MMS from unknown senders scored on the phone's TPU, learning from your Mark as scam / Not a scam (nothing leaves the phone; contacts never checked), Read with Claude on a picture, Everforest dark look ([docs/messaging.md](docs/messaging.md)) | `patches/packages/apps/Messaging`, `extras/NixBridge` (TpuEmbedStart) |
| Clipboard sync (build 33+): text copied on the phone appears on the board and back, over the tailnet; the board accepts only the phone's tailnet node; sensitive copies (password managers) never leave; platform-signed for background clipboard access but its own app user with four permissions ([docs/clipsync.md](docs/clipsync.md)) | `extras/ClipSync`; the board's side is a small service in its own NixOS configuration, not in this repo (the protocol is in the docs); dev: `steps/clipsync-dev.sh` |
| Updates over the air (build 29+): the Updater gets new builds from the owner's machine over the tailnet — HTTPS with a certificate only the Updater trusts, for that address only; OTAs still verified against the release key ([docs/updates.md](docs/updates.md)) | `patches/packages/apps/Updater`, `steps/publish-update.sh` |
| `user` build variant | not `userdebug` like official builds |

## Findings worth knowing (Android 17 / LineageOS 24 / rango)

- **Factory image must match the device tree.** The tree's `lineage_rango.mk`
  names the Google build it was made for (here `CP3A.261005.005`); extracting from a
  newer factory image misses versioned APKs and produces no `rango-vendor.mk`.
- **The kernel is built from source with Kleaf** during the build (~20 min,
  `out-kernel/`, ~22 GB); Bazel's sandbox needs host C headers and libgcc.
- **`otatools.zip` stays in Soong's intermediates** on Android 17
  (`out/soong/.intermediates/build/make/tools/otatools_package/…/gen/otatools.zip`),
  not in `$OUT`.
- **Git LFS:** `repo sync` leaves pointer files for e.g. the prebuilt WebView APK
  (`failed opening zip: Invalid file`) → `git lfs pull` after syncing.
- **podman's default pids limit (2048)** breaks a 56-job build
  (`unable to create native thread`) → `--pids-limit=-1`.
- **googlesource rate-limits** 32 parallel fetches (`RESOURCE_EXHAUSTED`) → 8 jobs + retries.
- **`build/envsetup.sh` clobbers `$f`** in the calling shell.
- **APKs inside APEX modules** carry their own source-tree certificates; map them
  (derived from `META/apkcerts.txt`) or `sign_target_files_apks` fails.
- **GCE:** `c2d-highcpu-56` takes only 0, 4 or 8 local SSDs; new projects start
  at 32 vCPU (64 was approved instantly).
- **Fingerprint (Goodix side sensor):** the HAL pauses enrollment after three
  rejected touches and reports vendor acquired code 1000; stock Pixel software
  resumes it via the HAL's binder extension
  `com.google.hardware.biometrics.sidefps.IFingerprintExt` (`resumeEnroll()`,
  transaction 2). Nothing in AOSP/LineageOS makes that call, so enrollment hangs
  (LineageOS issue #8005 on the original Pixel Fold). Builds 7–10 made the call
  from frameworks/base (auto-resume). Since build 11: **GrapheneOS's fix** (Dmitry
  Muhomor, 2024, `30dae1da04`, cherry-picked unchanged): Settings' AOSP hook
  `SfpsEnrollmentFeature` shows a "try a different part" dialog and resumes on OK
  — like stock Pixels, with a proper `IFingerprintExt.aidl` — plus our fallback to
  the framework's vendor strings (LineageOS overlays them for the framework only;
  Settings' empty array would have thrown at the pause).

- **LineageOS builds `vbmeta` with `--flags 3`** (verification and dm-verity off,
  meant for unlocked phones), and `sign_target_files_apks` keeps those args. A
  bootloader relocked onto that refuses to boot. Signing appends `--flags 0`
  (avbtool takes the last one); `steps/flash.sh check` refuses anything else.
- **LineageOS's own update key** is listed as `extra_recovery_keys`;
  `ReplaceOtaKeys` needs it mapped (`-k …/lineage=<our releasekey>`).
- **otatools `chmod` key files** while zipping the OTA certs → a read-only key
  mount fails; we copy keys into a RAM-only tmpfs inside the container.
- **Native `/nix` and Android's SELinux** (checked against lineage-24.0
  `system/sepolicy`): only app domains may execute files on `/data`, only zygote
  may start app domains, and apps may not create hard links. So a root daemon
  can't run store code for an app; zygote binding the app's own data dir onto a
  `/nix` mountpoint in that app's mount namespace needs one new type and one
  `mounton` rule, and no neverallow change. rango's GKI kernel has no user
  namespaces (no NNS-style launcher, no Nix sandbox).
- **Quick Share extension (`MoseyApp`, `com.google.android.mosey`)** is listed in
  rango's `proprietary-files.txt` without `;PRESIGNED`, so every LineageOS build
  re-signs it with the platform key. Play services' Nearby Share API then refuses
  it ("SecurityException: Denied access to unsuspend method") and it crash-loops
  every ~12 s (2,645 crashes in 2 days on build 11) — Quick Share drops at random.
  Build 11 workaround on the phone: `adb shell pm disable-user --user 0
  com.google.android.mosey` (re-enable with `pm enable` after build 12).
  `steps/check-build.sh` checks the PRESIGNED entry.
  On 2026-12-07 LineageOS removed the extension from rango altogether ("Nuke mosey for
  now": it crashes every couple of minutes, the same re-signing problem); from build 33 our
  patch puts the block back with `;PRESIGNED` (build 32 ran it without a single crash).
- **Root image extras** need `PRODUCT_ARTIFACT_PATH_REQUIREMENT_ALLOWED_LIST`.

## Cost

A fresh build is ~2 h of spot VM time (~$1.11/h for c2d-highcpu-56 + 4 local SSDs,
December 2026 prices: ~$2.20); an incremental `SYNC=0` rebuild on the same VM ~11 min.
Nothing runs between builds (`steps/vm-delete.sh`; `--max-run-duration` ends a forgotten
VM by itself). The VM hands its output to a bucket in its own region (free transfer),
so the build host's download no longer goes over the VM's internet egress ($0.12/GB, ~$0.64 per
build) — Cloud Storage downloads fall under its 100 GB/month free tier — and doesn't
depend on the VM still existing. The bucket deletes objects after 14 days (cents per
month). A GCP budget alert guards the project.

## Never in this repository

Signing keys, Google's proprietary files (extracted at build time from Google's
factory image), and build outputs.

## References

- [robotnix](https://github.com/nix-community/robotnix) — Nix-native Android builds
- [mio-aotearoa/repo](https://github.com/mio-aotearoa/repo) — robotnix fork with LineageOS 24, Termux `/nix`
- [reo101/NNS](https://github.com/reo101/NNS) — native `/nix` on Android (ideas; no licence, no code used)
- [GrapheneOS Settings](https://github.com/GrapheneOS/platform_packages_apps_Settings) — fingerprint enrollment fix (cherry-picked)
- LineageOS wiki: build and signing guides

## Licence

Apache-2.0 for our scripts and patches (they modify Apache-licensed AOSP/LineageOS
code). `tools/avbtool.py` is Google's, MIT (see its header).
