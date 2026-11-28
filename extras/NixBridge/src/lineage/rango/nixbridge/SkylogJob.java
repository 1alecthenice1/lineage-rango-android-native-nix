package lineage.rango.nixbridge;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

/**
 * skylog's sampler (roadmap step 6): every 15 minutes (Android's minimum period) Android
 * runs this job, which asks Nix-on-Droid to run `nix-skylog sample` (RUN_COMMAND) — 60 s
 * of GNSS + magnetometer + pressure + light through the `sense` op, one line per sample
 * in ~/skylog/<date>.jsonl. Switched with {"op":"skylog","on":true|false} (droid skylog
 * on|off); the choice is kept and the job rescheduled at every bridge start.
 */
public class SkylogJob extends JobService {
    static final int ID = 2;
    private static final String PREFS = "skylog";

    static boolean enabled(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("on", false);
    }

    static void apply(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (!enabled(c)) { js.cancel(ID); return; }
        if (js.getPendingJob(ID) != null) return;
        js.schedule(new JobInfo.Builder(ID, new ComponentName(c, SkylogJob.class))
                .setPeriodic(15L * 60 * 1000)
                .build());
    }

    static JSONObject op(Context app, JSONObject req) throws Exception {
        if (req.has("on")) {
            app.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("on", req.getBoolean("on")).apply();
            apply(app);
        }
        JobScheduler js = app.getSystemService(JobScheduler.class);
        return new JSONObject().put("ok", true).put("on", enabled(app))
                .put("scheduled", js.getPendingJob(ID) != null);
    }

    @Override
    public boolean onStartJob(JobParameters p) {
        boolean sent = Inbox.runCommand(this, "nix-skylog", new String[] {"sample"});
        Log.i(Server.TAG, "skylog: " + (sent ? "asked Nix-on-Droid for a sample" : "could not ask Nix-on-Droid"));
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters p) { return false; }
}
