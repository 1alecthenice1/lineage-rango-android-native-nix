# Hardening subset (build 29)

From the AXP.OS build repository, `Patches/LineageOS-22.2/` at commit
`adef6303e5cfce57f95822fdfe1db9d2fd5c87e1` (mirror: gitlab.com/mio-mirror/git.disroot.org/AXP.OS/build),
most of them originally by GrapheneOS / DivestOS authors (authorship kept in each patch).
AXP.OS has no LineageOS 23/24 set yet; these apply unchanged to lineage-24.0 on top of our own
patches (checked 2026-12-06 against build 28's pinned revisions).

| Here | AXP.OS | What |
|---|---|---|
| bionic/0002 | android_bionic/0014 | systrace: no variable-length array (dprintf-like formatting) |
| bionic/0003 | android_bionic/0015 | default pthread stack 8 MiB on 64-bit |
| bionic/0004 | android_bionic/0018 | pthread_atfork handlers in their own mmap'd memory |
| bionic/0005 | android_bionic/0019 | …and that memory read-only except while it changes |
| build/make/0001 | android_build_make/0001 | `-fwrapv` when signed-overflow checking is off |
| frameworks/base/0008 | android_frameworks_base/0001 | SUPL (A-GPS) requests without IMSI / phone number |
| frameworks/base/0009 | android_frameworks_base/0005 | deprecated `Build.SERIAL` always "unknown" |
| frameworks/base/0010 | android_frameworks_base/0006 | no automatic location permission for system browsers |

Left out: the fingerprint-lockout patch (old HIDL path; rango's sensor uses the AIDL HAL),
and the ones that no longer apply on 24.0 (bionic stack canaries, several frameworks/base,
system/sepolicy, SetupWizard).

Not used: the low-brightness PWM kernel patch (mio-repo kernel/pixel10-stock-0x01.patch). It
edits rango's panel drivers (panel-gs-rgea/rgeb) to call ea_panel_calc_backlight(), but defines
that function only in the Samsung display driver (display/samsung/exynos_drm_crtc.c). Tensor G5
uses VeriSilicon's display driver (display/vsi-drm → vs_drm.ko; no exynos_drm module in the
build), so the panel modules would fail to load at boot — no display. A port would have to
implement the dimming in vsi-drm (checked 2026-12-06 against LineageOS
android_kernel_google_gs-6.6_google-modules lineage-24.0 c42272c).
