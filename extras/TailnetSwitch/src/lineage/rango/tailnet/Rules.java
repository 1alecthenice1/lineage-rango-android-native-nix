package lineage.rango.tailnet;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

/**
 * When the tailnet should run, and the switch itself.
 *
 *   mode manual   only the tile (or adb) switches it — the default
 *   mode always   on whenever the phone is up (boot, every network)
 *   mode networks on while the phone uses one of the chosen Wi-Fi networks, or mobile
 *                 data if ticked; off elsewhere
 *
 * A tap on the tile wins until the network changes (override = the network it was
 * tapped on). The VPN app's own network is ignored: what counts is the Wi-Fi or mobile
 * network underneath.
 */
final class Rules {
    static final String TAG = "TailnetSwitch";
    static final String PROP = "sys.rango.tailnet";
    static final String ACTION = "lineage.rango.tailnet.NETWORK";

    private Rules() { }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("rules", Context.MODE_PRIVATE);
    }

    // android.os.SystemProperties is hidden API; this app is platform-signed (allowed),
    // reflection keeps the source buildable against the public SDK on the build host
    static String getprop(String k) {
        try {
            Method m = Class.forName("android.os.SystemProperties").getMethod("get", String.class);
            return (String) m.invoke(null, k);
        } catch (Exception e) {
            Log.w(TAG, "get " + k + ": " + e);
            return "";
        }
    }

    static boolean setprop(String k, String v) {
        try {
            Method m = Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class);
            m.invoke(null, k, v);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "set " + k + "=" + v + ": " + e);
            return false;
        }
    }

    static boolean isOn() {
        return "1".equals(getprop(PROP));
    }

    static void switchTo(boolean on, String why) {
        if (on != isOn()) {
            Log.i(TAG, (on ? "on" : "off") + " (" + why + ")");
            setprop(PROP, on ? "1" : "0");
        }
    }

    /** "wifi:<ssid>", "mobile" or "none" — the network under any VPN. */
    @SuppressWarnings("deprecation")   // getAllNetworks (sees under a VPN), getConnectionInfo (unredacted SSID)
    static String currentNetwork(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        String wifi = null;
        boolean mobile = false;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc == null || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
            if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                // getNetworkCapabilities() always redacts the SSID ("<unknown ssid>"), whatever
                // the caller holds; WifiManager hands it to NETWORK_SETTINGS / fine-location
                // holders (the system uid has both)
                String s = c.getSystemService(WifiManager.class).getConnectionInfo().getSSID();
                if (s == null || WifiManager.UNKNOWN_SSID.equals(s)) {
                    s = nc.getTransportInfo() instanceof WifiInfo
                            ? ((WifiInfo) nc.getTransportInfo()).getSSID() : null;
                }
                wifi = s == null || WifiManager.UNKNOWN_SSID.equals(s) ? "" : s.replaceAll("^\"|\"$", "");
            } else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                mobile = true;
            }
        }
        // Android prefers Wi-Fi when both are up
        if (wifi != null) return "wifi:" + wifi;
        return mobile ? "mobile" : "none";
    }

    static Set<String> ssids(Context c) {
        return new HashSet<>(prefs(c).getStringSet("ssids", new HashSet<>()));
    }

    /** Re-evaluate after boot or a network change. */
    static void apply(Context c, String why) {
        SharedPreferences p = prefs(c);
        String mode = p.getString("mode", "manual");
        String net = currentNetwork(c);
        String override = p.getString("override", "");
        if (!override.isEmpty()) {
            if (override.equals(net)) return;          // the user's tap still holds
            p.edit().remove("override").apply();
        }
        if ("manual".equals(mode)) return;
        boolean want = "always".equals(mode)
                || ("networks".equals(mode) && (net.startsWith("wifi:") && ssids(c).contains(net.substring(5))
                                                || "mobile".equals(net) && p.getBoolean("mobile", false)));
        switchTo(want, why + ", " + net + ", mode " + mode);
    }

    /** The tile: toggle now; with a rule active, the tap holds until the network changes. */
    static void toggle(Context c) {
        boolean on = !isOn();
        switchTo(on, "tile");
        if (!"manual".equals(prefs(c).getString("mode", "manual"))) {
            prefs(c).edit().putString("override", currentNetwork(c)).apply();
        }
    }

    /** Network changes → NetworkReceiver, even when nothing of this app runs. */
    static void listen(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        PendingIntent pi = PendingIntent.getBroadcast(c, 0,
                new Intent(ACTION).setClass(c, NetworkReceiver.class),
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            cm.unregisterNetworkCallback(pi);
        } catch (RuntimeException ignored) { }
        cm.registerNetworkCallback(new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build(), pi);
    }
}
