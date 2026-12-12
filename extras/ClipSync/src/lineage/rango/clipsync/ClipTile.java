package lineage.rango.clipsync;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick-settings tile: tap = sync on/off; the subtitle shows the connection. */
public class ClipTile extends TileService {
    @Override
    public void onStartListening() {
        show();
    }

    @Override
    public void onClick() {
        boolean on = !ClipSyncApp.enabled(this);
        ClipSyncApp.prefs(this).edit().putBoolean("enabled", on).apply();
        if (on) Sync.get(this).start(); else Sync.get(this).stop();
        show();
    }

    private void show() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = ClipSyncApp.enabled(this);
        String sub;
        if (!on) {
            sub = "off";
        } else {
            switch (Sync.get(this).state()) {
                case CONNECTED: sub = "with the board"; break;
                case CONNECTING: sub = "waiting for the board"; break;
                default: sub = "starting…";
            }
        }
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setSubtitle(sub);
        t.updateTile();
    }
}
