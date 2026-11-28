package lineage.rango.artfeed;

import android.app.WallpaperManager;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Daily art wallpaper: once a day (JobScheduler, survives reboots) a work from the
 * favourites or from the feed's newest works becomes the home and/or lock wallpaper,
 * through FeedStore.setWallpaper (the same large rendition as the card's buttons).
 * Settings in shared prefs "wallpaper": mode off|saved|new, target home|lock|both.
 */
public final class DailyWallpaper extends JobService {
    private static final String TAG = "ArtFeed";
    private static final int JOB = 41;
    static final String[] MODES = {"off", "saved", "new"};
    static final String[] TARGETS = {"home", "lock", "both"};

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("wallpaper", Context.MODE_PRIVATE);
    }

    static String mode(Context c) { return prefs(c).getString("mode", "off"); }
    static String target(Context c) { return prefs(c).getString("target", "both"); }

    static void set(Context c, String mode, String target) {
        prefs(c).edit().putString("mode", mode).putString("target", target).apply();
        schedule(c);
    }

    /** At feed start: (re)create the job only if it's missing — rescheduling resets its period. */
    static void ensure(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        boolean on = !"off".equals(mode(c));
        if (on != (js.getPendingJob(JOB) != null)) schedule(c);
    }

    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        if ("off".equals(mode(c))) {
            js.cancel(JOB);
            return;
        }
        js.schedule(new JobInfo.Builder(JOB, new ComponentName(c, DailyWallpaper.class))
                .setPeriodic(24L * 3600 * 1000, 3L * 3600 * 1000)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build());
    }

    static int which(Context c) {
        // the Sky live wallpaper on the home screen keeps it: daily art then only goes
        // to the lock screen (otherwise setting a home bitmap would replace the live one)
        WallpaperManager wm = WallpaperManager.getInstance(c);
        android.app.WallpaperInfo live = wm.getWallpaperInfo();
        if (live != null && live.getComponent().getClassName().equals(SkyWallpaper.class.getName())) {
            return WallpaperManager.FLAG_LOCK;
        }
        switch (target(c)) {
            case "home": return WallpaperManager.FLAG_SYSTEM;
            case "lock": return WallpaperManager.FLAG_LOCK;
            default: return WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK;
        }
    }

    /** Pick and set one now; done(null) or done(error text) on the main thread. */
    static void now(Context c, java.util.function.Consumer<String> done) {
        FeedStore.init(c);
        FeedStore store = FeedStore.get();
        List<Artwork> pool = new ArrayList<>("new".equals(mode(c)) || store.saved.isEmpty()
                ? store.items : store.saved);
        String last = prefs(c).getString("last", "");
        pool.removeIf(a -> a.key.equals(last));
        if (pool.isEmpty()) {
            done.accept(store.saved.isEmpty() ? "Save some works first (long-press a card)" : "Nothing to choose from yet");
            return;
        }
        Artwork a = pool.get(new Random().nextInt(pool.size()));
        store.setWallpaper(a, which(c), err -> {
            if (err == null) prefs(c).edit().putString("last", a.key).apply();
            Log.i(TAG, "daily wallpaper: " + a.key + (err == null ? "" : " — " + err));
            done.accept(err);
        });
    }

    @Override
    public boolean onStartJob(JobParameters p) {
        if ("off".equals(mode(this))) return false;
        Sources.loadKeys(this);       // a cold process: same setup as the overlay
        ImageLoader.init(this);
        now(getApplicationContext(), err -> jobFinished(p, err != null && !err.startsWith("Save")));
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters p) { return true; }
}
