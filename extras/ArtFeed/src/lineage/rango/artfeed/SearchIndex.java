package lineage.rango.artfeed;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Search by meaning over the works the feed has shown and the favourites: per work an
 * image vector and a text vector (title, artist, date, medium, origin) from the NPU
 * model in Nix-on-Droid (EmbedClient). Filled in the background as images load; works
 * shown while Nix-on-Droid isn't running wait in a small queue. Kept in
 * files/search-index.bin, at most {@link #MAX} works (favourites are never dropped).
 */
final class SearchIndex {
    private static final String TAG = "ArtFeed";
    private static final int MAX = 5000, PENDING_MAX = 200, DIM = 768;
    private static final long RETRY_MS = 60_000;   // after a failed start
    private static final long START_WAIT_MS = 3_000; // after asking Nix-on-Droid to start it

    static final class Hit {
        final Artwork art;
        final float score;
        Hit(Artwork art, float score) { this.art = art; this.score = score; }
    }

    private static final class Entry {
        final Artwork art;
        float[] img, txt;
        Entry(Artwork art) { this.art = art; }
    }

    private static SearchIndex instance;

    static synchronized SearchIndex get(Context c) {
        if (instance == null) instance = new SearchIndex(c.getApplicationContext());
        return instance;
    }

    private final Context app;
    private final File file;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();   // guarded by this
    private final ArrayDeque<Object[]> pending = new ArrayDeque<>();              // {Artwork, byte[]}
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private long lastStart = -RETRY_MS;   // one start request per minute at most (worker thread)
    private long downSince = -1;     // when the server last failed (−1: not known to be down)
    private int dirty;

    private SearchIndex(Context c) {
        app = c;
        file = new File(c.getFilesDir(), "search-index.bin");
        worker.execute(this::load);
    }

    synchronized int size() { return entries.size(); }

    synchronized boolean has(String key) {
        Entry e = entries.get(key);
        return e != null && e.img != null;
    }

    /** A work was shown with this image: embed it in the background (once). */
    void add(Artwork a, byte[] image) {
        if (a == null || image == null || has(a.key)) return;
        worker.execute(() -> embed(a, image));
    }

    private void embed(Artwork a, byte[] image) {
        if (has(a.key)) return;
        if (downSince >= 0 && System.currentTimeMillis() - downSince < RETRY_MS) {
            park(a, image);
            return;
        }
        try {
            float[] img = EmbedClient.image(image);
            float[] txt = EmbedClient.text(describe(a));
            downSince = -1;
            if (img == null && txt == null) return;
            synchronized (this) {
                Entry e = new Entry(a);
                e.img = img;
                e.txt = txt;
                entries.remove(a.key);
                entries.put(a.key, e);
                trim();
            }
            if (++dirty >= 20) save();
            drain();
        } catch (IOException e) {
            downSince = System.currentTimeMillis();
            park(a, image);
            // the server exits when idle: start it and drain the queue once it's up
            long now = System.currentTimeMillis();
            if (now - lastStart >= RETRY_MS && NixStarter.start(app)) {
                lastStart = now;
                downSince = System.currentTimeMillis() - RETRY_MS + START_WAIT_MS;
                worker.execute(() -> { android.os.SystemClock.sleep(START_WAIT_MS); drain(); });
            }
        }
    }

    private void park(Artwork a, byte[] image) {
        synchronized (pending) {
            pending.addLast(new Object[] {a, image});
            while (pending.size() > PENDING_MAX) pending.removeFirst();
        }
    }

    private void drain() {
        Object[] next;
        synchronized (pending) { next = pending.pollFirst(); }
        if (next != null) worker.execute(() -> embed((Artwork) next[0], (byte[]) next[1]));
        else if (dirty > 0) save();
    }

    private void trim() {
        if (entries.size() <= MAX) return;
        FeedStore store = FeedStore.get();
        for (Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
                it.hasNext() && entries.size() > MAX; ) {
            if (!store.isSaved(it.next().getValue().art)) it.remove();
        }
    }

    /**
     * Favourites saved before search existed: fetch their images and embed them, if the
     * server is up and the network isn't metered (once per start; cheap when done).
     */
    void backfill(List<Artwork> saved) {
        worker.execute(() -> {
            if (ImageLoader.metered() || !hasWork(saved)) return;
            if (!EmbedClient.available()) {
                if (!NixStarter.start(app)) return;
                android.os.SystemClock.sleep(START_WAIT_MS);
                if (!EmbedClient.available()) return;
            }
            for (Artwork a : saved) {
                if (has(a.key)) continue;
                try {
                    embed(a, Sources.get(a.imageUrl));
                } catch (IOException e) {
                    Log.i(TAG, "backfill " + a.key + ": " + e);
                }
            }
        });
    }

    private boolean hasWork(List<Artwork> saved) {
        for (Artwork a : saved) if (!has(a.key)) return true;
        return false;
    }

    /** The stored image vector of a work, or null. */
    synchronized float[] imageVector(String key) {
        Entry e = entries.get(key);
        return e == null ? null : e.img;
    }

    /** Text the description vector is made from. */
    static String describe(Artwork a) {
        return Artwork.join(". ", a.title, a.byline(), a.medium, a.origin, a.museum);
    }

    /** Best matches among seen + saved works; runs the query embedding on the caller's thread. */
    List<Hit> search(float[] q, int n) {
        List<Hit> hits = new ArrayList<>();
        synchronized (this) {
            for (Entry e : entries.values()) {
                float s = -1;
                if (e.img != null) s = Math.max(s, EmbedClient.dot(q, e.img));
                // the description gets a small discount: titles alone over-match short queries
                if (e.txt != null) s = Math.max(s, 0.95f * EmbedClient.dot(q, e.txt));
                hits.add(new Hit(e.art, s));
            }
        }
        Collections.sort(hits, (x, y) -> Float.compare(y.score, x.score));
        return hits.subList(0, Math.min(n, hits.size()));
    }

    // ── files ──
    private void load() {
        if (!file.exists()) return;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            if (in.readInt() != 0x41465331) return;   // "AFS1"
            int n = in.readInt();
            synchronized (this) {
                for (int i = 0; i < n; i++) {
                    Entry e = new Entry(Artwork.fromJson(new JSONObject(in.readUTF())));
                    int flags = in.readByte();
                    if ((flags & 1) != 0) e.img = readVec(in);
                    if ((flags & 2) != 0) e.txt = readVec(in);
                    entries.put(e.art.key, e);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "search index unreadable, starting fresh", e);
            synchronized (this) { entries.clear(); }
        }
    }

    private static float[] readVec(DataInputStream in) throws IOException {
        float[] v = new float[in.readShort()];
        for (int i = 0; i < v.length; i++) v[i] = in.readFloat();
        return v;
    }

    private static void writeVec(DataOutputStream out, float[] v) throws IOException {
        out.writeShort(v.length);
        for (float f : v) out.writeFloat(f);
    }

    /** Worker thread: snapshot → temp file → rename. */
    private void save() {
        dirty = 0;
        List<Entry> snap;
        synchronized (this) { snap = new ArrayList<>(entries.values()); }
        File tmp = new File(file.getPath() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))) {
            out.writeInt(0x41465331);
            out.writeInt(snap.size());
            for (Entry e : snap) {
                out.writeUTF(e.art.toJson().toString());
                out.writeByte((e.img != null ? 1 : 0) | (e.txt != null ? 2 : 0));
                if (e.img != null) writeVec(out, e.img);
                if (e.txt != null) writeVec(out, e.txt);
            }
        } catch (Exception e) {
            Log.w(TAG, "saving search index", e);
            return;
        }
        if (!tmp.renameTo(file)) Log.w(TAG, "renaming search index");
    }

    static int dim() { return DIM; }
}
