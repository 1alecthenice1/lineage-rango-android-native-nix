package lineage.rango.bench;

import android.content.Context;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Mentions your hardware": the parts named in the My hardware text — known product names found
 * in it, plus anything that looks like a part number (letters and digits, e.g. CD8180, G720,
 * RTL8852BE, ESP32-S3) — matched case-sensitively in an item's title and summary. No Claude, nothing leaves the
 * phone; recomputed when the text changes.
 */
final class Hardware {
    private static final String[] KNOWN = {
        "Orange Pi", "Raspberry Pi", "CIX", "Sky1", "Mali", "Panthor", "Tensor G5", "Tensor G4", "Edge TPU", "Pixel 10", "Pixel Fold",
        "NixOS", "LineageOS", "Armv9", "ESP32", "RP2040", "RP2350", "STM32", "nRF52", "nRF53", "nRF91",
        "RTL-SDR", "HackRF", "LimeSDR", "PlutoSDR", "ADALM-Pluto", "USRP", "KiwiSDR", "Airspy", "SDRplay",
        "Meshtastic", "LoRa", "Zephyr", "FreeRTOS", "Jetson", "RISC-V", "Allen-Bradley", "Siemens", "Codesys",
        "Beckhoff", "TwinCAT", "Arduino", "Teensy", "Flipper", "YubiKey", "Tailscale", "RTL8852", "RTL8126"
    };
    private static final Pattern PART = Pattern.compile("\\b[A-Za-z]{1,6}-?\\d{2,}[A-Za-z0-9-]*\\b");
    private static final Set<String> NOT_PARTS = Set.of("6.6", "x86", "x86-64");

    private static String forProfile = null;
    private static Pattern terms = null;
    private static List<String> list = new ArrayList<>();

    private Hardware() { }

    static synchronized List<String> terms(Context c) {
        String p = BenchActivity.profile(c);
        if (p.equals(forProfile)) return list;
        forProfile = p;
        Set<String> t = new LinkedHashSet<>();
        String low = p.toLowerCase(Locale.ROOT);
        for (String k : KNOWN) if (low.contains(k.toLowerCase(Locale.ROOT))) t.add(k);
        Matcher m = PART.matcher(p);
        while (m.find()) {
            String s = m.group();
            if (!NOT_PARTS.contains(s.toLowerCase(Locale.ROOT)) && s.length() >= 3) t.add(s);
        }
        list = new ArrayList<>(t);
        StringBuilder rx = new StringBuilder();
        for (String s : list) rx.append(rx.length() > 0 ? "|" : "").append(Pattern.quote(s));
        // case-sensitive: product names are capitalised, the same words in lower case usually aren't them
        terms = list.isEmpty() ? null : Pattern.compile("(?<![A-Za-z0-9])(?:" + rx + ")(?![A-Za-z0-9])");
        return list;
    }

    /** the first of your parts the item mentions, or null */
    static synchronized String mentions(Context c, Item i) {
        terms(c);
        if (terms == null) return null;
        Matcher m = terms.matcher(i.title + " " + i.summary);
        return m.find() ? m.group() : null;
    }
}
