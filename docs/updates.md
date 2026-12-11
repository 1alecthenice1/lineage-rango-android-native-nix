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
