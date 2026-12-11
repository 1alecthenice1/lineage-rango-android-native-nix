package lineage.rango.bench;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Everything Bench keeps, in its own files dir (nothing leaves the phone except the fetches and,
 * on a tap, a Claude question):
 *   items.json    the last MAX_ITEMS items (newest kept; saved ones always)
 *   vectors.bin   item id → embedding (DIM floats, normalized), from the phone's TPU
 *   state.json    saved / opened / dismissed ids, per-source fetch times and back-off
 * Single instance, synchronized; writes go to a temp file first.
 */
final class Store {
    private static final String TAG = "Bench";
    static final int MAX_ITEMS = 4000;
    static final int DIM = 256;              // EmbeddingGemma is Matryoshka-trained: first 256 dims, renormalized

    private static Store instance;
    private final File dir;
    final Map<String, Item> items = new LinkedHashMap<>();
    final Map<String, float[]> vectors = new HashMap<>();
    final Set<String> saved = new HashSet<>(), opened = new HashSet<>(), dismissed = new HashSet<>();
    final Map<String, Long> lastFetch = new HashMap<>(), sitOutUntil = new HashMap<>();
    final Map<String, Integer> failures = new HashMap<>();

    static synchronized Store get(Context c) {
        if (instance == null) instance = new Store(c.getApplicationContext());
        return instance;
    }

    private Store(Context c) {
        dir = c.getFilesDir();
        load();
    }

    // ---- items ---------------------------------------------------------------------------
    /** new items only (an existing id keeps its first-seen time; points/comments are refreshed) */
    synchronized int addAll(List<Item> fresh) {
        int added = 0;
        long now = System.currentTimeMillis();
        for (Item i : fresh) {
            Item old = items.get(i.id);
            if (old != null) {      // the same article again, maybe from a discussion site
                if (old.thread.isEmpty() && !i.thread.isEmpty()) { old.thread = i.thread; old.threadSite = i.threadSite; }
                if (i.points >= 0 && (old.threadSite.equals(i.threadSite) || old.points < 0)) old.points = i.points;
                if (i.comments >= 0 && (old.threadSite.equals(i.threadSite) || old.comments < 0)) old.comments = i.comments;
                if (old.summary.length() < 40 && i.summary.length() > old.summary.length()) old.summary = i.summary;
                if (!i.latest.isEmpty() && i.latestTime > old.latestTime) { old.latest = i.latest; old.latestTime = i.latestTime; }
                for (String t : i.topics.split(",")) if (!t.isEmpty() && !old.hasTopic(t)) old.topics = old.topics.isEmpty() ? t : old.topics + "," + t;
                continue;
            }
            i.fetched = now;
            items.put(i.id, i);
            added++;
        }
        trim();
        return added;
    }

    private void trim() {
        if (items.size() <= MAX_ITEMS) return;
        List<Item> all = new ArrayList<>(items.values());
        Collections.sort(all, (a, b) -> Long.compare(Math.max(b.time, b.fetched), Math.max(a.time, a.fetched)));
        Set<String> keep = new HashSet<>();
        for (Item i : all) if (keep.size() < MAX_ITEMS || saved.contains(i.id)) keep.add(i.id);
        items.keySet().retainAll(keep);
        vectors.keySet().retainAll(keep);
    }

    synchronized List<Item> snapshot() { return new ArrayList<>(items.values()); }

    synchronized Item item(String id) { return items.get(id); }

    synchronized List<Item> withoutVectors(int max) {
        List<Item> out = new ArrayList<>();
        for (Item i : items.values()) {
            if (!vectors.containsKey(i.id)) out.add(i);
            if (out.size() >= max) break;
        }
        return out;
    }

    synchronized void putVector(String id, float[] full) {
        if (full == null || !items.containsKey(id)) return;
        int n = Math.min(DIM, full.length);
        float[] v = new float[n];
        double s = 0;
        for (int k = 0; k < n; k++) { v[k] = full[k]; s += v[k] * v[k]; }
        float inv = s > 0 ? (float) (1 / Math.sqrt(s)) : 0;
        for (int k = 0; k < n; k++) v[k] *= inv;
        vectors.put(id, v);
    }

    synchronized float[] vector(String id) { return vectors.get(id); }

    // ---- state ---------------------------------------------------------------------------
    synchronized void mark(Set<String> set, String id, boolean on) {
        if (on) set.add(id); else set.remove(id);
        saveState();
    }

    synchronized boolean due(Source s, long now) {
        Long until = sitOutUntil.get(s.name);
        if (until != null && now < until) return false;
        Long last = lastFetch.get(s.name);
        return last == null || now - last >= s.everyMs;
    }

    /** a failed fetch sits the source out: 30 min, doubling to 12 h */
    synchronized void fetched(Source s, boolean ok, long now) {
        if (ok) {
            lastFetch.put(s.name, now);
            failures.remove(s.name);
            sitOutUntil.remove(s.name);
        } else {
            int f = failures.getOrDefault(s.name, 0) + 1;
            failures.put(s.name, f);
            sitOutUntil.put(s.name, now + Math.min(12 * 3600_000L, 30 * 60_000L << Math.min(f - 1, 5)));
        }
    }

    // ---- files ---------------------------------------------------------------------------
    synchronized void save() {
        try {
            JSONArray a = new JSONArray();
            for (Item i : items.values()) a.put(i.toJson());
            write("items.json", a.toString().getBytes(StandardCharsets.UTF_8));
            File tmp = new File(dir, "vectors.bin.tmp");
            try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(tmp)))) {
                out.writeInt(DIM);
                out.writeInt(vectors.size());
                for (Map.Entry<String, float[]> e : vectors.entrySet()) {
                    out.writeUTF(e.getKey());
                    float[] v = e.getValue();
                    out.writeShort(v.length);
                    for (float f : v) out.writeFloat(f);
                }
            }
            if (!tmp.renameTo(new File(dir, "vectors.bin"))) throw new IOException("rename vectors");
            saveState();
        } catch (Exception e) {
            Log.w(TAG, "save", e);
        }
    }

    private void saveState() {
        try {
            JSONObject o = new JSONObject()
                    .put("saved", new JSONArray(saved)).put("opened", new JSONArray(opened))
                    .put("dismissed", new JSONArray(dismissed))
                    .put("lastFetch", new JSONObject(lastFetch)).put("sitOutUntil", new JSONObject(sitOutUntil))
                    .put("failures", new JSONObject(failures));
            write("state.json", o.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "save state", e);
        }
    }

    private void write(String name, byte[] data) throws IOException {
        File tmp = new File(dir, name + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(data); }
        if (!tmp.renameTo(new File(dir, name))) throw new IOException("rename " + name);
    }

    private static String read(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void load() {
        try {
            File f = new File(dir, "items.json");
            if (f.exists()) {
                JSONArray a = new JSONArray(read(f));
                for (int k = 0; k < a.length(); k++) {
                    Item i = Item.fromJson(a.getJSONObject(k));
                    items.put(i.id, i);
                }
            }
            File v = new File(dir, "vectors.bin");
            if (v.exists()) {
                try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(new FileInputStream(v)))) {
                    if (in.readInt() == DIM) {
                        int n = in.readInt();
                        for (int k = 0; k < n; k++) {
                            String id = in.readUTF();
                            float[] vec = new float[in.readShort()];
                            for (int j = 0; j < vec.length; j++) vec[j] = in.readFloat();
                            if (items.containsKey(id)) vectors.put(id, vec);
                        }
                    }
                }
            }
            File s = new File(dir, "state.json");
            if (s.exists()) {
                JSONObject o = new JSONObject(read(s));
                strings(o.optJSONArray("saved"), saved);
                strings(o.optJSONArray("opened"), opened);
                strings(o.optJSONArray("dismissed"), dismissed);
                longs(o.optJSONObject("lastFetch"), lastFetch);
                longs(o.optJSONObject("sitOutUntil"), sitOutUntil);
                JSONObject fl = o.optJSONObject("failures");
                if (fl != null) for (java.util.Iterator<String> it = fl.keys(); it.hasNext(); ) {
                    String k = it.next(); failures.put(k, fl.optInt(k));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "load (starting fresh where unreadable)", e);
        }
    }

    private static void strings(JSONArray a, Set<String> into) {
        if (a != null) for (int k = 0; k < a.length(); k++) into.add(a.optString(k));
    }

    private static void longs(JSONObject o, Map<String, Long> into) {
        if (o != null) for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next(); into.put(k, o.optLong(k));
        }
    }
}
