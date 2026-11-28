package lineage.rango.artfeed;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.util.Log;

/**
 * Starts the NPU embedding server inside Nix-on-Droid when search needs it, so the user
 * never has to open the terminal app: Nix-on-Droid (a Termux fork) runs commands for apps
 * holding com.termux.nix.permission.RUN_COMMAND (pre-granted to this system app by the
 * ROM, extras/ArtFeed/default-permissions-…xml) when its termux.properties has
 * allow-external-apps = true (set by the phone's Nix configuration).
 * The command is ~/.nix-profile/bin/tpu-embedd start: it returns at once if the server
 * runs, else starts it in the background; it loads in ~1 s and exits after 10 idle minutes.
 */
final class NixStarter {
    private static final String TAG = "ArtFeed";
    static final String PKG = "com.termux.nix";
    static final String PERMISSION = "com.termux.nix.permission.RUN_COMMAND";
    private static final String HOME = "/data/data/com.termux.nix/files/home";
    private static final long AGAIN_MS = 10_000;   // don't re-send while it loads
    private static long lastSent = -AGAIN_MS;

    private NixStarter() { }

    static boolean installed(Context c) {
        try {
            c.getPackageManager().getPackageInfo(PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static boolean permitted(Context c) {
        return c.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Ask Nix-on-Droid to start the server; false if it can't be asked (not installed / no permission). */
    static synchronized boolean start(Context c) {
        if (!installed(c) || !permitted(c)) return false;
        long now = SystemClock.elapsedRealtime();
        if (now - lastSent < AGAIN_MS) return true;
        Intent i = new Intent(PKG + ".RUN_COMMAND")
                .setClassName(PKG, "com.termux.app.RunCommandService")
                .putExtra(PKG + ".RUN_COMMAND_PATH", HOME + "/.nix-profile/bin/tpu-embedd")
                .putExtra(PKG + ".RUN_COMMAND_ARGUMENTS", new String[] {"start", "--quiet"})
                .putExtra(PKG + ".RUN_COMMAND_WORKDIR", HOME)
                .putExtra(PKG + ".RUN_COMMAND_BACKGROUND", true);
        try {
            c.startForegroundService(i);   // Nix-on-Droid's service promotes itself
            lastSent = now;
            Log.i(TAG, "asked Nix-on-Droid to start the embedding server");
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "RUN_COMMAND: " + e);
            return false;
        }
    }
}
