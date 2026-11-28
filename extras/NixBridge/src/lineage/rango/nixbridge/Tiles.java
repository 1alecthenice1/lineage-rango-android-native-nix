package lineage.rango.nixbridge;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;

import org.json.JSONObject;

/**
 * Quick-settings tiles (build 19): add them with the pencil in the pulled-down panel.
 * (No Tailnet tile: Android's base policy forbids any privileged app to set a system
 *  property — neverallow priv_app_all property_type set — so the tailnet stays on adb.)
 *   rfscan   one tap → Nix-on-Droid runs `rfscan --quick --notify` → a summary
 *            notification (counts, cell, trackers, camera hints). Listen-only.
 *   skylog   the 15-minute sampler on/off (same switch as `skylog on|off`).
 */
public final class Tiles {
    private Tiles() { }

    static void show(TileService s, boolean on, String subtitle) {
        Tile t = s.getQsTile();
        if (t == null) return;
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setSubtitle(subtitle);
        t.updateTile();
    }

    public static class Rfscan extends TileService {
        @Override public void onStartListening() { show(this, false, "tap to scan"); }

        @Override public void onClick() {
            boolean sent = Inbox.runCommand(this, "nix-skylog", new String[] {"rfscan", "--quick", "--notify"});
            show(this, sent, sent ? "scanning… (~30 s)" : "Nix-on-Droid can't be asked");
            new Handler(Looper.getMainLooper()).postDelayed(() -> show(this, false, "tap to scan"), 30000);
        }
    }

    public static class Skylog extends TileService {
        @Override public void onStartListening() {
            boolean on = SkylogJob.enabled(this);
            show(this, on, on ? "every 15 min" : "off");
        }

        @Override public void onClick() {
            Context app = getApplicationContext();
            try {
                SkylogJob.op(app, new JSONObject().put("on", !SkylogJob.enabled(app)));
            } catch (Exception e) {
                Log.w(Server.TAG, "skylog tile: " + e);
            }
            onStartListening();
        }
    }
}
