# The Nix bridge: Android functions for native Nix programs

**In short:** a small system app in this ROM, `extras/NixBridge`, lets command-line
programs in the Nix environment use the phone. They can post notifications, scan
radios, read sensors, sign with the security chip, and talk to a YubiKey over NFC,
all through one Unix socket that answers only the Nix app.

This note explains how the bridge works, and it measures what native Nix (without
proot) means for the tools that use it.

## Why a bridge

Native Nix ([android-native-nix](https://github.com/1alecthenice1/android-native-nix))
gives one app a real `/nix/store`, so glibc programs run at full speed. But they are
still Linux programs inside an Android app sandbox. Wi-Fi scan results, Bluetooth,
GNSS, the clipboard, notifications, the Keystore and NFC are Java APIs behind Android
permissions, and a Python script can't call them.

The bridge is the other half. It's a privileged system app that holds those
permissions and serves a line-based JSON protocol on the abstract Unix socket
`@lineage.rango.nixbridge`:

```
$ droid ping
bridge version 2
$ droid status --json      # battery, charging, temperature, thermal, network
$ droid notify "build done" "exit 0 after 12 min"
$ rfscan                    # Wi-Fi APs, BLE advertisers, cells: what the phone hears
```

`droid` is a ~500-line Python client in the Nix environment (`phone/droid.py` in the
session flake). Every other tool builds on it.

## What it offers

| Op | What it does | Used by |
|---|---|---|
| `clip`, `notify`, `open`, `share`, `scan` | clipboard, notifications (tap opens a terminal), open a URL or file, share sheet, media index | `droid`, `notify-done` |
| `status` | battery, charging, temperature, thermal state, network | `droid status`, `droid when --charging --cool -- CMD` |
| `rfscan`, `blewatch` | Wi-Fi scan with raw IEs, BLE advertisements, classic Bluetooth, Wi-Fi Direct, cells; live RSSI of one BLE device | `rfscan`, `rfscan --hunt` |
| `sense`, `skylog` | GNSS satellites and receiver gain, magnetometer, pressure, light (no position); a 15-minute sampler job | `skylog` |
| `key_create` / `key_pub` / `key_sign` | P-256 key in the security chip; each signature needs a fingerprint | `droid-agent` (an ssh-agent) |
| `nfc_session` | YubiKey PIV over NFC, allowlisted APDUs only | age/sops decryption with a YubiKey tapped on the phone |
| `record` | microphone → 16 kHz PCM stream | dictation (whisper) |
| `usb_list`, `usb_open` | USB devices; the opened descriptor is passed over the socket (`SCM_RIGHTS`) | libusb programs (`libusb_wrap_sys_device`) |
| `inbox`, `results` | Share → Nix: shared files and text go into the Nix environment; results go back to a screen | `nix-inbox`, photo search |

The protocol and every op are documented at the top of
[`Server.java`](../extras/NixBridge/src/lineage/rango/nixbridge/Server.java).

## Who may talk to it

- **One peer.** The bridge checks `SO_PEERCRED` on every connection and answers only
  the Nix app's UID. Everything else is refused and logged.
- **SELinux.** `patches/system/sepolicy` 0004 allows exactly one new thing: `nix_app`
  (the domain only the pinned Nix-on-Droid build gets, see android-native-nix) may
  connect to the bridge's socket. No other app domain can reach it.
- **No private files.** Paths must be in shared storage. The bridge never reads the
  Nix app's own files: `share` takes the bytes from the client and serves a read-only
  copy, which expires after a day, to the app you pick.
- **The user stays in the loop.** Key signatures need a fingerprint, every time.
  Microphone and location are not pre-granted, so Android asks on first use. NFC
  sessions pass only an allowlist of PIV commands.
- **Listen-only radio.** `rfscan` uses passive scan results and advertisements only.
  It makes no connections and no GATT reads, and records no position.

## Native vs proot, measured

Does the bridge need native Nix? To find out, I ran the same tools twice on the
phone:

- **Native:** run directly in the native session.
- **Proot:** the same binaries from the same store, run under Nix-on-Droid's own
  `proot-static` with the flags its login uses (`--link2symlink --sysvipc`).

So the only difference is proot's system-call tracing. Pixel 10 Pro Fold,
LineageOS 24, median of 5 runs (radio scan: 1 run). The script is
`phone/bench/bridge-bench.sh` in the session flake.

| Test | native | proot | factor |
|---|---|---|---|
| `droid ping` (Python start + one bridge call) | 0.070 s | 0.238 s | ×3.4 |
| `droid status --json` | 0.106 s | 0.260 s | ×2.5 |
| bridge round trip alone (200 calls in one process) | 2.26 ms | 2.37 ms | ×1.05 |
| `droid-agent --pub` (key in the security chip) | 0.088 s | 0.340 s | ×3.9 |
| `rfscan --last` (report of a saved scan) | 0.106 s | 0.433 s | ×4.1 |
| `rfscan --quick` (10 s radio scan + report) | 10.34 s | 10.81 s | ×1.05 |
| NPU embedding server: start → accepting | 0.511 s | 1.895 s | ×3.7 |
| NPU: embed 20 sentences | 0.498 s | 0.753 s | ×1.5 |
| import matplotlib (`skylog plot`) | 0.347 s* | 1.680 s | ×4.8 |

What this shows:

- **The bridge itself costs the same either way.** A round trip over the socket is
  about 2.3 ms in both modes. proot doesn't intercept the socket traffic.
- **The tools around it are 2.5–4× faster natively.** Every `droid` call, every
  `rfscan` report and every ssh signature starts a Python process, and proot
  traces every system call that process makes. At 0.07 s instead of 0.24 s, a
  command feels instant rather than sluggish. This adds up for the quick-settings
  tiles, for the 15-minute sampler, and for scripts that call `droid` in a loop.
- **Waiting on hardware hides it.** A radio scan spends its time waiting for the
  radio (×1.05). NPU inference runs on the accelerator (×1.5). But starting the
  embedding server, which loads libraries and maps a 2 GB model, is ×3.7. That
  start happens whenever the art feed's search wakes it, so it is user-visible.

So the bridge doesn't strictly need native Nix: everything above also works under
proot. Native is what makes the tools built on it fast enough to use casually.

\* **A gap this benchmark found.** In the first native run, importing matplotlib was
killed by the app seccomp filter (SIGSYS). OpenBLAS, the BLAS library behind numpy,
calls `mbind()` on its buffers, and Android's app filter lacks it. Under proot it
worked: proot intercepts system calls itself (how it gets past the filter wasn't
investigated). The fix adds `mbind`, `get_mempolicy` and `set_mempolicy` to the
native-Nix app's extra syscalls (`patches/bionic` 0001). They change only the calling
process's own memory policy. The native time in the table is from build 23, which
has the fix. The other rows are from the first run on build 22. A re-run on build 23
gave the same numbers within noise. This is the same kind of gap as the original
five (`set_robust_list`, `rseq`, …): a syscall glibc software makes that bionic apps
never do.

A survey that followed traced 24 typical workloads (Python's scientific stack, git,
rsync, ssh, restic, Node.js, ffmpeg, compilers, …) against the app allowlist. It found
one more gap: Node.js (libuv) uses `io_uring`. That stays closed, because it is a large
attack surface Android keeps shut on purpose. For the Nix app it now returns `ENOSYS`
instead of killing the process, so libuv falls back to ordinary file I/O (build 23). Tested on the phone with Node.js 24.22.3 / libuv 1.52.1: file I/O (sync, async, 200 files in parallel), inotify, child processes, a loopback HTTP server, worker threads and crypto all pass, and `node -e 0` starts in 0.09 s (`phone/bench/node-test.sh`).

## Building on it

- A new op is a `case` in `Server.java` plus a function in `droid.py`.
- The checks stay in the bridge: the peer UID, the SELinux domain, and a confirmation
  for anything sensitive.
- `steps/check-build.sh` confirms each op is compiled into a build.
- `steps/nixbridge-dev.sh` installs a `.dev` copy that also answers the adb shell, for
  testing without a ROM build.
