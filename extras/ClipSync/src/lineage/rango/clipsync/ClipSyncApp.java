package lineage.rango.clipsync;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;

/** Persistent app: Android starts it after the user unlocks and keeps it running. */
public class ClipSyncApp extends Application {
    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("clipsync", MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return prefs(c).getBoolean("enabled", true);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (enabled(this)) Sync.get(this).start();
    }
}
