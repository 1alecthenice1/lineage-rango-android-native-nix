package lineage.rango.bench;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.PowerManager;

/** TPU work (embedding) only when the phone is cool: thermal status ≤ light and battery < 40 °C. */
final class Heat {
    private Heat() { }

    static boolean cool(Context c) {
        PowerManager pm = c.getSystemService(PowerManager.class);
        if (pm != null && pm.getCurrentThermalStatus() > PowerManager.THERMAL_STATUS_LIGHT) return false;
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int tenths = b == null ? 0 : b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        return tenths < 400;
    }

    static String why(Context c) {
        PowerManager pm = c.getSystemService(PowerManager.class);
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int tenths = b == null ? 0 : b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        return "thermal status " + (pm == null ? "?" : pm.getCurrentThermalStatus()) + ", battery " + tenths / 10.0 + " °C";
    }
}
