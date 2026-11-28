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
 * Search (header): works seen + saved by meaning (SearchIndex, NPU model in
 * Nix-on-Droid via EmbedClient) and the museums' keyword search, re-ranked on the NPU.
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
    final List<Artwork> searchResults = new ArrayList<>();
    boolean showingSaved, searching, searchBusy;
    String searchStatus;          // shown in the status row while searching
    private int searchGen;
    private final ExecutorService searchExec = Executors.newSingleThreadExecutor();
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

    /** Main thread. A failed image takes its card out of the feed; a good one goes to search. */
    private void onImage(String url, boolean ok, byte[] data) {
        if (ok && data != null && app != null) {
            Artwork shown = find(url);
            if (shown != null) SearchIndex.get(app).add(shown, data);
        }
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

    private Artwork find(String url) {
        for (List<Artwork> l : java.util.Arrays.asList(items, saved, searchResults)) {
            for (Artwork a : l) if (a.imageUrl.equals(url)) return a;
        }
        return null;
    }

    void addListener(Listener l) { listeners.add(l); }
    void removeListener(Listener l) { listeners.remove(l); }

    /** What the list shows: search results, the favourites, or the feed. */
    List<Artwork> current() { return searching ? searchResults : showingSaved ? saved : items; }

    // ── search ──
    void openSearch() {
        searching = true;
        showingSaved = false;
        notifyChanged();
        // start the NPU server while the user types (loads in ~1 s; exits when idle)
        if (app != null) searchExec.execute(() -> { if (!EmbedClient.available()) NixStarter.start(app); });
    }

    private static final String WARMING = "Starting the NPU model in Nix-on-Droid…";

    /** Status when the NPU server isn't reachable: start it if we can, say what to do if not. */
    private String npuMissing() {
        if (NixStarter.start(app)) return WARMING;
        if (!NixStarter.installed(app)) return "Search by meaning needs Nix-on-Droid with the NPU model.";
        return "Search by meaning uses the NPU model in Nix-on-Droid: open Nix-on-Droid once, or allow the art feed to start it.";
    }

    /** Background: wait up to ~1 min for the server (it loads in ~1 s), then run {@code again} if still current. */
    private void retryWhenReady(int gen, Runnable again) {
        new Thread(() -> {
            for (int i = 0; i < 120 && gen == searchGen; i++) {
                if (EmbedClient.available()) { main.post(() -> { if (gen == searchGen) again.run(); }); return; }
                SystemClock.sleep(500);
            }
        }, "artfeed-npu-wait").start();
    }

    /** "More like this": nearest works to a card's image, then the museums for its title/artist. */
    void similar(Artwork a) {
        if (app == null) return;
        int gen = ++searchGen;
        searching = true;
        showingSaved = false;
        searchResults.clear();
        searchBusy = true;
        searchStatus = "Works like “" + a.title + "”…";
        notifyChanged();
        searchExec.execute(() -> {
            float[] v = SearchIndex.get(app).imageVector(a.key);
            if (v == null) {
                try { v = EmbedClient.image(Sources.get(a.imageUrl)); } catch (Exception e) { v = null; }
            }
            String words = a.title.equalsIgnoreCase("untitled") || a.title.length() < 4 ? a.artist : a.title;
            vectorSearch(gen, v, words, a.key, "like “" + a.title + "”", () -> similar(a));
        });
    }

    /** "Find art like this photo" (share sheet): nearest works in the history + favourites. */
    void byImage(byte[] photo) {
        if (app == null) return;
        int gen = ++searchGen;
        searching = true;
        showingSaved = false;
        searchResults.clear();
        searchBusy = true;
        searchStatus = "Looking for art like your photo…";
        notifyChanged();
        searchExec.execute(() -> {
            float[] v;
            try { v = EmbedClient.image(photo); } catch (Exception e) { v = null; }
            vectorSearch(gen, v, null, null, "like your photo", () -> byImage(photo));
        });
    }

    /** Search thread: local hits for vector v (+ museum keyword matches re-ranked by v). */
    private void vectorSearch(int gen, float[] v, String keywords, String excludeKey, String label, Runnable again) {
        if (v == null) {
            String why = npuMissing();
            if (WARMING.equals(why)) retryWhenReady(gen, again);
            main.post(() -> {
                if (gen != searchGen) return;
                searchBusy = false;
                searchStatus = why;
                notifyChanged();
            });
            return;
        }
        List<Artwork> local = new ArrayList<>();
        for (SearchIndex.Hit h : SearchIndex.get(app).search(v, 13)) {
            if (!h.art.key.equals(excludeKey) && local.size() < 12) local.add(h.art);
        }
        main.post(() -> {
            if (gen != searchGen) return;
            searchResults.addAll(local);
            notifyChanged();
        });
        List<Artwork> fresh = new ArrayList<>();
        if (keywords != null && !keywords.trim().isEmpty()) {
            java.util.Set<String> have = new java.util.HashSet<>();
            for (Artwork x : local) have.add(x.key);
            if (excludeKey != null) have.add(excludeKey);
            for (Artwork x : sources.keywordSearch(keywords, 3)) if (have.add(x.key)) fresh.add(x);
            rerank(v, fresh);
        }
        main.post(() -> {
            if (gen != searchGen) return;
            searchResults.addAll(fresh);
            searchBusy = false;
            searchStatus = local.size() + " from what you've seen" + (keywords == null ? "" : " · " + fresh.size()
                    + " from the museums") + ", " + label + " (NPU)";
            if (searchResults.isEmpty()) searchStatus = "Nothing yet — the more you browse, the more search knows.";
            notifyChanged();
        });
    }

    /** Sort museum matches by how close their description is to v (text or image vector). */
    private static void rerank(float[] v, List<Artwork> list) {
        if (list.isEmpty()) return;
        try {
            List<String> texts = new ArrayList<>();
            for (Artwork a : list) texts.add(SearchIndex.describe(a));
            List<float[]> vs = EmbedClient.texts(texts);
            java.util.Map<String, Float> score = new java.util.HashMap<>();
            for (int i = 0; i < list.size(); i++) {
                float[] x = vs.get(i);
                score.put(list.get(i).key, x == null ? -1f : EmbedClient.dot(v, x));
            }
            java.util.Collections.sort(list, (a, b) -> Float.compare(score.get(b.key), score.get(a.key)));
        } catch (Exception e) {
            Log.i(TAG, "re-ranking: " + e);
        }
    }

    void closeSearch() {
        searching = false;
        searchGen++;
        searchBusy = false;
        searchResults.clear();
        searchStatus = null;
        notifyChanged();
    }

    /**
     * Seen + saved works by meaning first (needs the NPU model in Nix-on-Droid), then the
     * museums' keyword matches, re-ranked by the same model when it's there.
     */
    void search(String query) {
        String q = query.trim();
        if (q.isEmpty() || app == null) return;
        int gen = ++searchGen;
        searchResults.clear();
        searchBusy = true;
        searchStatus = "Searching…";
        notifyChanged();
        searchExec.execute(() -> {
            float[] qv = null;
            try {
                qv = EmbedClient.text(q);
            } catch (Exception e) {
                Log.i(TAG, "NPU search unavailable: " + e);
            }
            List<Artwork> local = new ArrayList<>();
            if (qv != null) {
                for (SearchIndex.Hit h : SearchIndex.get(app).search(qv, 12)) local.add(h.art);
            }
            int indexed = SearchIndex.get(app).size();
            float[] fqv = qv;
            main.post(() -> {
                if (gen != searchGen) return;
                searchResults.addAll(local);
                searchStatus = fqv == null ? "Searching the museums…"
                        : local.size() + " from what you've seen · searching the museums…";
                notifyChanged();
            });
            List<Artwork> museum = sources.keywordSearch(q, 4);
            java.util.Set<String> have = new java.util.HashSet<>();
            for (Artwork a : local) have.add(a.key);
            List<Artwork> fresh = new ArrayList<>();
            for (Artwork a : museum) if (have.add(a.key)) fresh.add(a);
            if (qv != null) rerank(qv, fresh);   // museums' matches by how well their description fits
            String missing = qv == null ? npuMissing() : null;
            if (WARMING.equals(missing)) retryWhenReady(gen, () -> search(q));
            main.post(() -> {
                if (gen != searchGen) return;
                searchResults.addAll(fresh);
                searchBusy = false;
                if (fqv == null) {
                    searchStatus = fresh.size() + " museum keyword matches. " + missing;
                } else {
                    searchStatus = local.size() + " from what you've seen (" + indexed + " indexed) · "
                            + fresh.size() + " from the museums, ranked on the NPU";
                }
                if (searchResults.isEmpty()) searchStatus = "Nothing found — " + searchStatus;
                notifyChanged();
            });
        });
    }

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

    // ── "for you" (off by default; ⋯ menu) ──
    // Every second batch, if on: one unseen work like a random favourite (its image vector
    // vs the museums' keyword matches for its title/artist, re-ranked on the NPU) is mixed
    // in at a random place, labelled with that favourite. About one card in 24; nothing
    // is filtered or re-sorted, so the feed stays as wide as before. Not on metered networks.
    private final java.util.Map<String, String> forYou = new java.util.HashMap<>();   // key → reason
    private int batchCount;

    static boolean forYouOn(Context c) {
        return c.getSharedPreferences("feed", Context.MODE_PRIVATE).getBoolean("for_you", false);
    }

    static void setForYou(Context c, boolean on) {
        c.getSharedPreferences("feed", Context.MODE_PRIVATE).edit().putBoolean("for_you", on).apply();
    }

    /** Why this card is here ("Like “…”"), or null for an ordinary feed card. Main thread. */
    String forYouReason(Artwork a) { return forYou.get(a.key); }

    /** Batch thread: one pick like a random favourite, or null. */
    private Artwork pickForYou(java.util.Set<String> exclude, List<Artwork> favs) {
        if (app == null || !forYouOn(app) || ImageLoader.metered() || ++batchCount % 2 != 0) return null;
        if (favs.isEmpty()) return null;
        if (!EmbedClient.available()) { NixStarter.start(app); return null; }   // next time
        Artwork fav = favs.get(new java.util.Random().nextInt(favs.size()));
        try {
            float[] v = SearchIndex.get(app).imageVector(fav.key);
            if (v == null) v = EmbedClient.image(Sources.get(fav.imageUrl));
            if (v == null) return null;
            String words = fav.title.equalsIgnoreCase("untitled") || fav.title.length() < 4 ? fav.artist : fav.title;
            if (words == null || words.trim().isEmpty()) return null;
            List<Artwork> cand = new ArrayList<>();
            for (Artwork x : sources.keywordSearch(words, 2)) {
                if (!x.key.equals(fav.key) && !exclude.contains(x.key)) cand.add(x);
            }
            rerank(v, cand);
            if (cand.isEmpty()) return null;
            Artwork pick = cand.get(0);
            String reason = "Like “" + (fav.title.length() > 28 ? fav.title.substring(0, 27) + "…" : fav.title) + "”";
            main.post(() -> forYou.put(pick.key, reason));
            Log.i(TAG, "for you: " + pick.key + " — " + reason);
            return pick;
        } catch (Exception e) {
            Log.i(TAG, "for you: " + e);
            return null;
        }
    }

    void loadMore() {
        if (loading) return;
        loading = true;
        error = null;
        notifyChanged();
        int gen = generation;
        // snapshots for "for you" (seen/saved change on the main thread)
        java.util.Set<String> exclude = new java.util.HashSet<>(seen);
        List<Artwork> favs = new ArrayList<>(saved);
        for (Artwork s : favs) exclude.add(s.key);
        batches.execute(() -> {
            List<Artwork> got = null;
            String err = null;
            try {
                got = sources.next(SLOTS_PER_BATCH);
                for (Artwork a : got) exclude.add(a.key);
                Artwork pick = got.isEmpty() ? null : pickForYou(exclude, favs);
                if (pick != null) {
                    got = new ArrayList<>(got);
                    got.add(1 + new java.util.Random().nextInt(got.size()), pick);   // never first
                }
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
            if (!saved.isEmpty()) SearchIndex.get(app).backfill(new ArrayList<>(saved));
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
