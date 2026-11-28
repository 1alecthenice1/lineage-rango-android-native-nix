# Signing Android releases on an ARM64 Linux host

**In short:** this repo signs a full LineageOS release for a Pixel on an
aarch64 Linux box in about **12 minutes**. Before, the same job took **3 h 28 min**
under x86 emulation. The signed images are the same, and every run checks itself
before anything ships.

Android's release signing (`sign_target_files_apks` and `ota_from_target_files`
from `otatools.zip`) is built and documented for x86-64 Linux hosts only. Many
people keep their release keys on an ARM machine, such as a Raspberry Pi-class
board or an Ampere server. Until now the usual choices were to copy the keys to an
x86 box or to run the whole toolchain under emulation. I didn't find a documented
native route, so this note describes the one used here, which is
[`steps/sign-native.sh`](../steps/sign-native.sh).

## The starting point: emulation is slow

`steps/sign.sh` runs the normal x86 signing container under QEMU user-mode
emulation (binfmt). That works, but for one Pixel 10 Pro Fold build it took
**3 h 28 min**, mostly on a single core:

- `otatools`' Python tools are x86 ELF launchers that start an embedded Python
  interpreter, so all of the releasetools Python runs emulated;
- `signapk.jar` runs on an emulated JVM;
- `delta_generator` compresses about 6 GB of partition images into the OTA
  payload. Under emulation that alone took about 55 minutes.

## The approach: native wherever the output is provably the same

The rule for every replacement is simple. **If it can't be shown to produce the
same bytes, the original x86 tool stays.**

### 1. otatools' Python tools: run the same bytecode with native Python

Each Python tool in `otatools/bin` (`sign_target_files_apks`,
`ota_from_target_files`, `avbtool`, `apexer`, `deapexer`, …) is an x86 launcher
binary with a zip of compiled `.pyc` files appended. Python can run a zip that
has arbitrary bytes in front of it. So
[`tools/sign-native-hook.sh`](../tools/sign-native-hook.sh) puts a
`#!/usr/bin/env python3` line in front of each one, in place. The same file then
runs with a native `python3` and the same bytecode.

Two details matter here:

- **The bytecode must match.** The script compares the `.pyc` magic number with
  the native interpreter's and refuses on a mismatch. Android 17 / LineageOS 24
  uses Python 3.13.
- **Patch in place, don't wrap.** The tools find their siblings through
  `sys.argv[0]`. A wrapper that points at a copy elsewhere makes them quietly
  start the x86 originals again. That happened in an early run with `apexer` and
  `delta_generator`.

### 2. Java: native JDK, with Conscrypt replaced by an empty provider

`signapk.jar` uses Conscrypt only to speed things up: it calls
`Security.insertProviderAt(new OpenSSLProvider(), 1)`. Conscrypt's JNI library
ships only for x86. [`tools/conscrypt-standin`](../tools/conscrypt-standin) is a
15-line empty `org.conscrypt.OpenSSLProvider` that goes first on the classpath,
so the JDK's own providers (plus the BouncyCastle that signapk adds) do the work.

RSA PKCS#1 v1.5 with SHA-256 is deterministic, and the APK (v3) and whole-file
signatures came out byte-identical to the x86 JVM with Conscrypt.

### 3. The OTA payload: avbroot instead of x86 `delta_generator`

[`tools/delta-generator-avbroot.py`](../tools/delta-generator-avbroot.py) stands
in for `delta_generator`. It handles the five ways `ota_from_target_files` calls
it, and builds the payload with [avbroot](https://github.com/chenxiaolong/avbroot)'s
`payload pack`, written in Rust and using all cores. That takes about 1.5 minutes
instead of about 55, and the payload manifest matches the one `delta_generator`
writes.

Anything the stand-in doesn't fully understand goes to the original x86 binary
under QEMU. That covers delta OTAs, partial updates, VABC compression options and
unknown flags.

### 4. Native binaries, but only after a self-test on this build

Some x86 binaries have native equivalents built from the same source: `soong_zip`,
`zip2zip`, `merge_zips` (Go), `debugfs`, `e2fsdroid`, `resize2fs` and `fec`.
[`tools/native-selftest.py`](../tools/native-selftest.py) runs each candidate side
by side with this build's own x86 tool, on real input from this build. Only
byte-identical output gets a tool approved, and the verdict is cached per tool
version. Two things were needed before they matched:

- **`-fsigned-char`.** Plain `char` is signed on x86 and unsigned on ARM. mke2fs
  records which one it was in the superblock (the directory hash flag), so the
  native e2fsprogs and android-tools are built with `-fsigned-char`.
- **AOSP's exact PCRE2.** libselinux in `e2fsdroid` loads `file_contexts.bin`,
  which stores serialized regexes, and refuses any other PCRE2 version. Android 17
  uses 10.46.

`mke2fs` itself stays x86: native builds still differ in data-dependent backup
descriptor flags. lz4, brotli, toybox and the sparse-image tools are swapped
directly, since their formats are fixed.

### 5. Whatever is left runs under QEMU, in parallel

`aapt2`, `mkfs.erofs`, `mkbootfs`, `e2fsck`, `mke2fs`, `tune2fs` and
`sefcontext_compile` still run as x86 under binfmt, with the signing image's
libraries as `QEMU_LD_PREFIX`. On a recent build that was 411 short calls, about
7 minutes of CPU time in total. `sign_target_files_apks --threads` and the OTA's
`--max_threads` spread them over all cores. Every run logs them to
`signed.x86-trace`.

## How the output is checked

- **Reference run against a native run.** On build 17, with test keys, signing
  with all candidate tools kept x86 and signing natively gave identical
  target-files, apart from the firmware hash salts, which were random back then.
  Those salts are now fixed (the SHA-256 of the image), so re-signing one build
  gives byte-identical output.
- **Every run, after the OTA step:**
  - each of the 38 partitions in the payload must match its target-files image
    (size and SHA-256), checked by `tools/check-ota-payload.py`;
  - `payload-dumper-go` unpacks the payload independently and must agree;
  - AOSP's `check_ota_package_signature` must pass.
- **Before flashing:** `steps/flash.sh check` verifies the whole AVB chain (every
  signature, hash and hashtree), that every key is ours, the `otacerts` in system
  and recovery, and the mac_permissions certificates.

## Results

| | emulated (`sign.sh`) | native (`sign-native.sh`) |
|---|---|---|
| Full signing run, Pixel 10 Pro Fold, LineageOS 24 | 3 h 28 min | **~12 min** |
| OTA payload | ~55 min | ~1.5 min |
| Tools running x86 under QEMU | all | 7 kinds, ~7 min CPU in total |

Host: a 12-core aarch64 NixOS board (CIX CD8180), signing keys decrypted into RAM with
a YubiKey. The build itself happens elsewhere; only `target_files.zip` and
`otatools.zip` come home.

## Using it

Requirements: an aarch64 Linux host with Nix, x86-64 binfmt emulation (NixOS:
`boot.binfmt.emulatedSystems = [ "x86_64-linux" ]`), Docker (rootless is fine)
to build the signing image's libraries once, and avbroot 3.39 or newer (provided
by the flake).

```
./steps/sign-native.sh <dir with *-target_files*.zip + otatools.zip> [keys dir]
```

`NATIVE_SWAPS=0` keeps every self-tested candidate on x86, which is the reference
mode. The native tools come from the flake (`.#sign-native-tools`).

## Limits

- Only full OTAs take the fast path. Delta and partial OTAs fall back to the x86
  `delta_generator`, which is correct but slow.
- Tested on Android 17 (LineageOS 24) for one device. On other trees, a different
  Python version is refused by the bytecode check, and changed binaries fail the
  self-test and stay x86. Nothing changes silently, but you may get less speed-up.
- Still needs x86 emulation for the remaining tools. Fully native would need ARM
  builds of `aapt2`, `mkfs.erofs` and friends that pass the same self-test.

## Credits

[avbroot](https://github.com/chenxiaolong/avbroot) (chenxiaolong) for native
payload packing, [payload-dumper-go](https://github.com/ssut/payload-dumper-go)
for the independent check, QEMU for everything still x86, and AOSP's releasetools,
which this only rearranges.
