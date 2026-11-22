package lineage.rango.artfeed;

import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The feed's items, shared by every overlay window of the process (the launcher
 * re-attaches the overlay on fold/unfold and rotation; the feed and its scroll
 * position survive that). Loading runs only while someone is looking: the first
 * open, the end of the list, or "shuffle".
 * Kept in the app's files dir (written off the main thread):
 * - saved.json: favourites (long-press a card)
 * - seen.txt: keys already shown, the newest {@link #SEEN_MAX}, so restarts don't repeat
 * - last.json: the last {@link #LAST_MAX} feed items, shown at once on the next open
 */
final class FeedStore {
    interface Listener { void onFeedChanged(); }

    private static final String TAG = "ArtFeed";
    private static final int SLOTS_PER_BATCH = 4;           // × 3 works = up to 12 per batch
    private static final long STALE_MS = 6 * 3600 * 1000L;  // reshuffle on open after 6 h
    private static final int SEEN_MAX = 5000;
    private static final int LAST_MAX = 60;

    private static FeedStore instance;
    private static Context app;

    /** Once, before {@link #get()} (OverlayService.onCreate). */
    static synchronized void init(Context context) {
        if (app == null) app = context.getApplicationContext();
    }

    static synchronized FeedStore get() {
        if (instance == null) instance = new FeedStore();
        return instance;
    }

    final List<Artwork> items = new ArrayList<>();
    final List<Artwork> saved = new ArrayList<>();
    boolean showingSaved;
    boolean loading;
    String error;          // last failure, shown with a retry row

    private final LinkedHashSet<String> seen = new LinkedHashSet<>();
    private final List<Listener> listeners = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService batches = Executors.newSingleThreadExecutor();
    private final ExecutorService disk = Executors.newSingleThreadExecutor();
    private final Sources sources = new Sources(Executors.newFixedThreadPool(SLOTS_PER_BATCH),
            Executors.newFixedThreadPool(8));
    private long loadedAt = Long.MIN_VALUE / 2;   // elapsedRealtime of the newest items
    private int generation;     // bumped by shuffle: drops results of older loads
    private boolean replaceOnNext;   // stale cache on screen: swap it for the next batch

    private FeedStore() {
        ImageLoader.get().result = this::onImage;
        load();
    }

    /** Main thread. A failed image takes its card out of the feed. */
    private void onImage(String url, boolean ok) {
        for (int i = 0; i < items.size(); i++) {
            Artwork a = items.get(i);
            if (!a.imageUrl.equals(url)) continue;
            sources.report(a.source(), ok, true);
            if (!ok) {
                items.remove(i);
                notifyChanged();
            }
            return;
        }
    }

    void addListener(Listener l) { listeners.add(l); }
    void removeListener(Listener l) { listeners.remove(l); }

    /** What the list shows: the feed or the favourites. */
    List<Artwork> current() { return showingSaved ? saved : items; }

    /** Called when the overlay opens. */
    void onOpened() {
        if (items.isEmpty()) {
            shuffle();
        } else if (SystemClock.elapsedRealtime() - loadedAt > STALE_MS) {
            // keep the old cards on screen until the new batch is there
            generation++;
            replaceOnNext = true;
            loading = false;
            loadMore();
        }
    }

    void shuffle() {
        generation++;
        items.clear();
        replaceOnNext = false;
        showingSaved = false;
        error = null;
        loading = false;
        loadMore();
    }

    void loadMore() {
        if (loading) return;
        loading = true;
        error = null;
        notifyChanged();
        int gen = generation;
        batches.execute(() -> {
            List<Artwork> got = null;
            String err = null;
            try {
                got = sources.next(SLOTS_PER_BATCH);
            } catch (Exception e) {
                Log.w(TAG, "loading failed", e);
                err = "Couldn't reach the museums";
            }
            List<Artwork> fGot = got;
            String fErr = err;
            main.post(() -> {
                if (gen != generation) return;
                loading = false;
                if (fGot != null) {
                    if (replaceOnNext) { items.clear(); replaceOnNext = false; }
                    for (Artwork a : fGot) if (seen.add(a.key)) items.add(a);
                    loadedAt = SystemClock.elapsedRealtime();
                    persist();
                }
                error = fErr;
                notifyChanged();
            });
        });
    }

    // ── favourites ──
    boolean isSaved(Artwork a) {
        for (Artwork s : saved) if (s.key.equals(a.key)) return true;
        return false;
    }

    /** Saves or un-saves; returns the new state. */
    boolean toggleSaved(Artwork a) {
        boolean now = !isSaved(a);
        if (now) {
            saved.add(0, a);
        } else {
            for (Iterator<Artwork> it = saved.iterator(); it.hasNext(); ) {
                if (it.next().key.equals(a.key)) it.remove();
            }
        }
        writeList("saved.json", new ArrayList<>(saved));
        notifyChanged();
        return now;
    }

    void showSaved(boolean on) {
        showingSaved = on;
        notifyChanged();
    }

    // ── wallpaper ──
    /**
     * Downloads the large rendition and sets it; {@code which} = WallpaperManager
     * FLAG_SYSTEM / FLAG_LOCK / both. {@code done} gets null or an error text, on the
     * main thread.
     */
    void setWallpaper(Artwork a, int which, Consumer<String> done) {
        disk.execute(() -> {
            String err = null;
            try {
                Bitmap b = decodeLarge(a.largeUrl);
                if (b == null && !a.largeUrl.equals(a.imageUrl)) b = decodeLarge(a.imageUrl);
                if (b == null) throw new IOException("no usable image");
                WallpaperManager.getInstance(app).setBitmap(b, null, true, which);
            } catch (Exception | OutOfMemoryError e) {
                Log.w(TAG, "wallpaper", e);
                err = "Couldn't set the wallpaper";
            }
            String fErr = err;
            main.post(() -> done.accept(fErr));
        });
    }

    /** Downloads and decodes to at most ~2400 px on the long side; null if that fails. */
    private static Bitmap decodeLarge(String url) {
        try {
            byte[] data = Sources.get(url);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 2400) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Exception | OutOfMemoryError e) {
            Log.w(TAG, "large image " + e);
            return null;
        }
    }

    // ── files ──
    private File file(String name) { return new File(app.getFilesDir(), name); }

    private void load() {
        if (app == null) return;
        try {
            saved.addAll(readList("saved.json"));
            File s = file("seen.txt");
            if (s.exists()) {
                for (String k : new String(Files.readAllBytes(s.toPath()),
                        StandardCharsets.UTF_8).split("\n")) {
                    if (!k.isEmpty()) seen.add(k);
                }
            }
            File last = file("last.json");
            if (last.exists()) {
                items.addAll(readList("last.json"));
                long age = System.currentTimeMillis() - last.lastModified();
                loadedAt = SystemClock.elapsedRealtime() - Math.max(0, age);
            }
        } catch (Exception e) {
            Log.w(TAG, "reading saved state", e);
        }
    }

    /** After each batch: newest seen keys and the last items. */
    private void persist() {
        if (app == null) return;
        while (seen.size() > SEEN_MAX) {
            Iterator<String> it = seen.iterator();
            it.next();
            it.remove();
        }
        String seenText = String.join("\n", seen);
        List<Artwork> last = new ArrayList<>(
                items.subList(Math.max(0, items.size() - LAST_MAX), items.size()));
        disk.execute(() -> write("seen.txt", seenText));
        writeList("last.json", last);
    }

    private List<Artwork> readList(String name) throws Exception {
        List<Artwork> out = new ArrayList<>();
        File f = file(name);
        if (!f.exists()) return out;
        JSONArray a = new JSONArray(new String(Files.readAllBytes(f.toPath()),
                StandardCharsets.UTF_8));
        for (int i = 0; i < a.length(); i++) out.add(Artwork.fromJson(a.getJSONObject(i)));
        return out;
    }

    private void writeList(String name, List<Artwork> list) {
        if (app == null) return;
        disk.execute(() -> {
            try {
                JSONArray a = new JSONArray();
                for (Artwork x : list) a.put(x.toJson());
                write(name, a.toString());
            } catch (Exception e) {
                Log.w(TAG, "writing " + name, e);
            }
        });
    }

    /** Disk thread: write to a temp file, then rename (no half-written state). */
    private void write(String name, String text) {
        File tmp = file(name + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException e) {
            Log.w(TAG, "writing " + name, e);
            return;
        }
        if (!tmp.renameTo(file(name))) Log.w(TAG, "renaming " + name);
    }

    private void notifyChanged() {
        for (Listener l : new ArrayList<>(listeners)) l.onFeedChanged();
    }
}
