package lineage.rango.nixbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

/**
 * Starts the TPU embedding server for apps that may use it but must not run commands in
 * Nix-on-Droid themselves — Messaging's scam check (build 29): it parses MMS from strangers, so
 * it gets this one fixed action instead of RUN_COMMAND. Callers need the signature permission
 * lineage.rango.permission.START_TPU_EMBED (manifest). Runs `tpu-embedd start --quiet` (returns
 * at once if the server is up; loads in ~1 s; exits after 10 idle minutes). No arguments are
 * taken from the intent.
 */
public class TpuEmbedStart extends BroadcastReceiver {
    private static final long AGAIN_MS = 10_000;
    private static long last = -AGAIN_MS;

    @Override
    public void onReceive(Context c, Intent intent) {
        synchronized (TpuEmbedStart.class) {
            long now = SystemClock.elapsedRealtime();
            if (now - last < AGAIN_MS) return;
            last = now;
        }
        boolean ok = Inbox.runCommand(c, "tpu-embedd", new String[] {"start", "--quiet"});
        Log.i(Server.TAG, "TPU embedding server start" + (ok ? " requested" : " failed") + " (for a system app)");
    }
}
