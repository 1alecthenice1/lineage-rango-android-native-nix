package lineage.rango.nixbridge;

import android.app.Application;

/** Persistent system app: the server starts with the process (at boot, restarted if killed). */
public class BridgeApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Server.start(this);
        NightlyJob.schedule(this);
        SkylogJob.apply(this);
    }
}
