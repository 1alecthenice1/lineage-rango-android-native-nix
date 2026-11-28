package lineage.rango.tailnet;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Boot (registers the network listener, applies the rule) and every network change. */
public class NetworkReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(i.getAction());
        if (boot) Rules.listen(c);
        Rules.apply(c, boot ? "boot" : "network change");
    }
}
