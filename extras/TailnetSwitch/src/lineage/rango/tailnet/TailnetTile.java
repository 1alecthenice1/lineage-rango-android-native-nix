package lineage.rango.tailnet;

import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import java.net.NetworkInterface;

/** Quick-settings tile: tap = on/off, long-press = auto-start settings. */
public class TailnetTile extends TileService {
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public void onStartListening() {
        Rules.listen(this);   // also after an OTA, before the next boot
        show();
    }

    @Override
    public void onClick() {
        if (isLocked()) {
            unlockAndRun(this::flip);
        } else {
            flip();
        }
    }

    private void flip() {
        Rules.toggle(this);
        show();
        // tun2socks needs a few seconds for tailnet0
        main.postDelayed(this::show, 4000);
        main.postDelayed(this::show, 10000);
    }

    private void show() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = Rules.isOn();
        String mode = Rules.prefs(this).getString("mode", "manual");
        String sub;
        if (!on) {
            sub = "manual".equals(mode) ? "off" : "off · auto";
        } else {
            boolean up = false;
            try {
                NetworkInterface ni = NetworkInterface.getByName("tailnet0");
                up = ni != null && ni.isUp();
            } catch (Exception e) {
                up = true;   // can't look (SELinux?) — don't claim it's stuck
            }
            sub = (up ? "on" : "starting…") + ("manual".equals(mode) ? "" : " · auto");
        }
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setSubtitle(sub);
        t.updateTile();
    }
}
