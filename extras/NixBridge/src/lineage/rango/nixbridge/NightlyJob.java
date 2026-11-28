package lineage.rango.nixbridge;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

/**
 * Overnight upkeep for the Nix environment: once a day, when Android sees the phone
 * charging and idle (screen off a while, not moved), it runs this job, which asks
 * Nix-on-Droid to run ~/.nix-profile/bin/nix-nightly (RUN_COMMAND) — that indexes new
 * photos and notes for search on the NPU (and checks the temperature itself first).
 * Android's own scheduler waits for the conditions: nothing polls, nothing runs on
 * battery. Scheduled at every start of the bridge (boot; not persisted — that would need
 * RECEIVE_BOOT_COMPLETED); scheduling again while pending is a no-op.
 */
public class NightlyJob extends JobService {
    static final int ID = 1;

    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js.getPendingJob(ID) != null) return;
        int r = js.schedule(new JobInfo.Builder(ID, new ComponentName(c, NightlyJob.class))
                .setPeriodic(24L * 3600 * 1000)
                .setRequiresCharging(true)
                .setRequiresDeviceIdle(true)
                .build());
        Log.i(Server.TAG, "nightly job " + (r == JobScheduler.RESULT_SUCCESS ? "scheduled" : "NOT scheduled"));
    }

    @Override
    public boolean onStartJob(JobParameters p) {
        boolean sent = Inbox.runCommand(this, "nix-nightly", new String[0]);
        Log.i(Server.TAG, "nightly: " + (sent ? "asked Nix-on-Droid to run nix-nightly" : "could not ask Nix-on-Droid"));
        return false;   // Nix-on-Droid runs it in its own service; nothing left to do here
    }

    @Override
    public boolean onStopJob(JobParameters p) {
        return false;
    }
}
