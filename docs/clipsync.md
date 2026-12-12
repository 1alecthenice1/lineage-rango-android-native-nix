# Clipboard sync (build 33)

Text copied on the phone appears on the board's clipboard, and text copied on the board appears on the
phone's. It replaces the clipboard part of KDE Connect; file sharing moved to Quick Share
(the phone keeps Google's Quick Share extension, `patches/device/google/rango` 0001; the board runs
rquickshare).

## How it works

```
phone: ClipSync (system app, platform key)          the board: clipsync service (user nixos)
  clipboard listener ── copy ──┐                     ┌── wl-copy  → the board's clipboard
                               │  one TCP connection │
                               └──── over the ───────┤
  setPrimaryClip ◀── clip ─────────  tailnet  ◀──────┴── wl-paste --watch ◀── the board's clipboard
```

- **Transport:** one TCP connection from the phone to the board's tailnet address, one JSON object
  per line (`{"t":"clip","text":…}` both ways, `ping`/`pong` after 4 quiet minutes). The
  tailnet (WireGuard) authenticates and encrypts it; the board opens the port on `tailscale0` only.
- **Who the board accepts:** only the phone's tailnet node, by the StableID the coordination server
  assigned it (`tailscale whois` on every connection). Every other tailnet device
  is refused. A new phone means updating that ID in the board's service configuration.
- **Reconnects:** after a network change (Wi-Fi ↔ mobile) at once, otherwise with a backoff
  from 2 s to 5 min. A copy made while disconnected is sent on reconnect (the latest only).

The service on the board isn't in this repository. It's about 190 lines of Python around `wl-copy` and
`wl-paste --watch`; the protocol above is all it has to speak.

## What isn't synced

- Copies marked **sensitive** (`ClipDescription.EXTRA_IS_SENSITIVE`; password managers set
  it) on the phone, and copies with `x-kde-passwordManagerHint` on the board.
- Anything that isn't text (images, files), and text over 64 KB.
- A clip that just arrived from the other side isn't sent back.

Clipboard text is never logged on either side, only its size.

## Why it is platform-signed

Since Android 10 only the focused app, the default keyboard and a few system roles may read
the clipboard. Background access needs `READ_CLIPBOARD_IN_BACKGROUND` (protection level
`signature|role`), and hiding the "pasted from your clipboard" toast needs
`SUPPRESS_CLIPBOARD_ACCESS_NOTIFICATION` (`signature`). A privileged app isn't enough; the
platform certificate is. To keep that power small:

- it runs as its own app user (no `sharedUserId`), unlike the Tailnet switch;
- it asks for exactly four permissions (internet, network state, the two clipboard ones);
  `steps/prebuild-check.sh` fails if that list grows;
- it has no activity and no exported component except its quick-settings tile.

It is **persistent** (privileged + in the system image), so Android keeps it running and lets
its connection through in Doze without a foreground notification.

## Using it

- On by default. The quick-settings tile **Clipboard sync** turns it off and on; its subtitle
  shows "with the board", "waiting for the board" or "off".
- the board: `systemctl --user status clipsync`, `journalctl --user -u clipsync`.
- Dev copy: `steps/clipsync-dev.sh` installs `lineage.rango.clipsync.dev` and adds its tile.
  It isn't platform-signed or persistent, so it can't read the clipboard in the background,
  and Android freezes it when idle: test the board → phone with Quick Settings open. Phone → the board is
  only testable in a real build.

## Checked

- the board side (2026-12-11, stand-in clipboard tools): phone → the board, the board → phone, ping/pong,
  start-up clipboard not sent, password-manager copy skipped, echo skipped, a non-phone node
  refused.
- Dev copy on the phone over the tailnet: connected (accepted as the phone's node), the board → phone
  delivered.
- Build 33 on the phone (2026-12-12): both directions work with the app in the background
  (the board → phone pasted into a text field; a copy on the phone arrived on the board), both permissions
  granted through the platform key, reconnects by itself after boot.
