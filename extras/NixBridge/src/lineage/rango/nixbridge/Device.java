package lineage.rango.nixbridge;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.PowerManager;

import org.json.JSONObject;

/**
 * {"op":"status"}: what a Nix job needs to decide whether to run now — battery level,
 * charging, battery temperature, Android's thermal status and headroom, battery saver,
 * screen on, Doze, and the network (Wi-Fi / mobile, metered, VPN, validated).
 * No permission beyond ACCESS_NETWORK_STATE; nothing personal.
 */
final class Device {
    private Device() { }

    private static final String[] THERMAL = {"none", "light", "moderate", "severe",
            "critical", "emergency", "shutdown"};

    static JSONObject status(Context app) throws Exception {
        JSONObject r = new JSONObject().put("ok", true);
        BatteryManager bm = app.getSystemService(BatteryManager.class);
        r.put("battery", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
        Intent b = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                Context.RECEIVER_NOT_EXPORTED);
        if (b != null) {
            int plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            r.put("plugged", plugged == BatteryManager.BATTERY_PLUGGED_AC ? "ac"
                    : plugged == BatteryManager.BATTERY_PLUGGED_USB ? "usb"
                    : plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS ? "wireless"
                    : plugged == BatteryManager.BATTERY_PLUGGED_DOCK ? "dock"
                    : plugged == 0 ? "no" : "other");
            r.put("charging", b.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    == BatteryManager.BATTERY_STATUS_CHARGING);
            r.put("battery_temp_c", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
        }
        PowerManager pm = app.getSystemService(PowerManager.class);
        int t = pm.getCurrentThermalStatus();
        r.put("thermal", t >= 0 && t < THERMAL.length ? THERMAL[t] : String.valueOf(t));
        // forecast in 10 s: 1.0 = at the throttling limit, NaN = not supported
        float headroom = pm.getThermalHeadroom(10);
        if (!Float.isNaN(headroom)) r.put("thermal_headroom", Math.round(headroom * 100) / 100.0);
        r.put("power_save", pm.isPowerSaveMode());
        r.put("screen_on", pm.isInteractive());
        r.put("doze", pm.isDeviceIdleMode());
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        Network n = cm.getActiveNetwork();
        NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
        JSONObject net = new JSONObject();
        if (c == null) {
            net.put("type", "none");
        } else {
            net.put("type", c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                    : c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "mobile"
                    : c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "ethernet"
                    : c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? "vpn" : "other");
            net.put("vpn", c.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
            net.put("metered", !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
            net.put("validated", c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
        }
        r.put("network", net);
        return r;
    }
}
