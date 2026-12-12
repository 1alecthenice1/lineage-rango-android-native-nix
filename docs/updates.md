# Updates over the air (build 29+)

LineageOS's Updater normally asks download.lineageos.org. This ROM points it at the owner's
own machine instead, reachable only over the private tailnet:

| Piece | Where |
|---|---|
| `lineage.updater.uri=https://<machine's tailnet address>:8443/{device}.json` | `extras/extras.mk` |
| Updater uses a network security config (`@xml/rango_network_security`); the default in the patch changes nothing | `patches/packages/apps/Updater` |
| The ROM's own config trusts **one** self-signed certificate for **that address only**, for the Updater only (copied over the default at build time; private) | `extras/updater/` (not in the public tree) |
| HTTPS server with range requests (resumed downloads, A/B streaming) on the tailnet interface only | the build machine's NixOS config (static-web-server) |
| The list (LineageOS API v2: datetime, type, version, files with sha256, size, url, `ota_property_files`, SDK and patch level), read from the signed OTA's metadata | `steps/publish-update.sh <signed dir>` |

Why not a public CA or Tailscale's `*.ts.net` certificates: the phone has no tailnet DNS for
all apps, and public certificates land in Certificate Transparency logs (machine and tailnet
names become public). The Updater requires HTTPS, so it gets a certificate of its own.

Trust: the certificate only lets the Updater *see* a build. The OTA is still verified by the
recovery/update_engine against this ROM's release key; a stolen server key can at worst
advertise a fake list. Not reachable from the LAN or the internet (firewall on the tailnet
interface only).

Workflow: sign → `./steps/flash.sh check <signed>` → `./steps/publish-update.sh <signed>` →
phone: Settings → System → Updater → check → install → `./steps/update.sh verify <signed>`.
`./steps/update.sh local` (USB) stays as the fallback.

## Over a direct Wi-Fi link (from build 35)

In the same room as the server, the download doesn't go through the router. The Updater uses what
Quick Share uses: a temporary 5 GHz network between the two devices.

| | Speed | 2.1 GB |
|---|---|---|
| Tailnet (through the router) | ~3 MB/s | ~12 min |
| Direct link, build 35 on the phone (2026-12-12) | **~110 MB/s** | **~20 s** |

1. The Updater sends `POST https://<server>:<direct_link.port>/v1/link` over the tailnet. The
   server accepts only the phone's tailnet node.
2. The server opens the network and answers with one line of JSON: `ssid`, `bssid`, `passphrase`,
   `frequency`, and the `url` to use there. **The network lives exactly as long as this request
   stays open**, so a crash on either side can't leave it running.
3. The phone joins it beside its usual Wi-Fi (`WifiNetworkSpecifier`). Android asks once, then
   remembers this network for the Updater; hence its fixed name.
4. The same file is downloaded from `url`: HTTPS, with a second self-signed certificate that is
   trusted for that one address. The OTA signature check doesn't change.

If any step fails, at any point, the download continues from the same byte over the tailnet. Tested
with the real downloader against a link that is cut, hangs, answers 500, ignores `Range`, or isn't
there: the file is identical every time.

**Build 34, first test on the phone (2026-12-12):** the server's network was up after 0.5 s, the phone had an address
2 s after the one-time question and wasn't asked a second time, but every connection on the link timed out and the
download carried on over the tailnet. A capture on the server showed that not one connection attempt arrived: Android 17
drops packets to local addresses from apps that target SDK 37 and lack `ACCESS_LOCAL_NETWORK`, without an error. (Apps
targeting 36 or lower get the permission by themselves, and so does the adb shell, which is why the raw test had worked.)
**Build 35**, with the permission pre-granted: 2.1 GB in about 20 s, no question asked, home Wi-Fi untouched.

Pieces: `patches/packages/apps/Updater` 0004 (`download/DirectLink.java`),
`lineage.updater.direct_link.port` in `extras/extras.mk` (remove it to switch this off).
`CONNECTIVITY_USE_RESTRICTED_NETWORKS` lets the Updater use the link while a VPN app is on. The
server's side (access point, broker, second file server) is in its own NixOS configuration, not in
this repository.
