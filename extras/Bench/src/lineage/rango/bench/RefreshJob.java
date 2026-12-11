package lineage.rango.bench;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

import java.util.List;

/**
 * While charging on an unmetered network, every ~6 h: read due sources, embed new items (only
 * when cool — Heat), and keep the article text of the top 30 cards on disk (Articles) so they
 * read offline and Explain doesn't wait for the page. Persisted across reboots.
 */
public class RefreshJob extends JobService {
    private static final String TAG = "Bench";
    private static final int ID = 2801;
    private volatile Thread worker;

    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null || js.getPendingJob(ID) != null) return;
        try {   // a background job must never take the app down with it (build 28)
            js.schedule(new JobInfo.Builder(ID, new ComponentName(c, RefreshJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresCharging(true)
                    .setPeriodic(6 * 3600_000L, 2 * 3600_000L)
                    .setPersisted(true)
                    .build());
        } catch (RuntimeException e) {
            android.util.Log.w(TAG, "background refresh not scheduled: " + e);
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        worker = new Thread(() -> {
            boolean again = false;
            try {
                Engine.refresh(this, false, msg -> { });
                c: {
                    List<Item> top = Engine.list(this, Engine.MODE_FOR_YOU, null, null, 30);
                    int got = 0;
                    for (Item i : top) {
                        if (Thread.currentThread().isInterrupted()) { again = true; break c; }
                        if (i.kind.equals("paper") || Articles.has(this, i.url)) continue;
                        Articles.get(this, i.url);
                        got++;
                    }
                    Log.i(TAG, "background: " + got + " articles saved for offline reading");
                }
                getSharedPreferences(BenchActivity.PREFS, MODE_PRIVATE).edit().putLong("lastRefresh", System.currentTimeMillis()).apply();
            } catch (Exception e) {
                Log.w(TAG, "background refresh", e);
                again = true;
            }
            jobFinished(params, again);
        }, "bench-job");
        worker.start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        Thread w = worker;
        if (w != null) w.interrupt();
        return true;
    }
}
