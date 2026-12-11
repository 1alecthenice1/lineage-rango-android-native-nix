package lineage.rango.bench;

import android.content.Context;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Refresh (fetch due sources → keep what's on-topic → embed new items on the TPU) and ranking.
 *
 * Ranking ("For you"): relevance + freshness + discussion quality, then a pick that spreads
 * sources, with a serendipity slot every 7th card (the reader values variety, as in the art feed).
 *   relevance = with a profile: 0.6 × similarity to the profile + 0.4 × best topic-seed match;
 *               before any saves: the best topic-seed match; without the TPU: keyword topics only.
 *   profile   = mean of saved items (weight 1) and opened ones (0.3); "Not for me" items push away.
 * Everything runs on the phone; the only network traffic is the sources themselves.
 */
final class Engine {
    private static final String TAG = "Bench";
    private static final int EMBED_BATCH = 24;
    private static final Map<String, float[]> seeds = new HashMap<>();

    interface Progress { void update(String message); }

    private Engine() { }

    // ---- refresh -----------------------------------------------------------------------------
    /** fetch every due source (force: all), keep on-topic items, embed new ones; returns items added */
    static int refresh(Context c, boolean force, Progress p) {
        Store st = Store.get(c);
        long now = System.currentTimeMillis();
        List<Source> due = new ArrayList<>();
        for (Source s : Source.all(c)) if (force ? st.sitOutUntil.getOrDefault(s.name, 0L) < now : st.due(s, now)) due.add(s);
        int added = 0;
        if (!due.isEmpty()) {
            p.update("Reading " + due.size() + " sources…");
            ExecutorService pool = Executors.newFixedThreadPool(6);
            Map<Source, Future<List<Item>>> jobs = new HashMap<>();
            for (Source s : due) jobs.put(s, pool.submit(() -> Fetch.source(s)));
            pool.shutdown();
            int done = 0;
            for (Source s : due) {
                List<Item> got = null;
                try { got = jobs.get(s).get(90, TimeUnit.SECONDS); }
                catch (Exception e) { Log.w(TAG, s.name + ": " + e); jobs.get(s).cancel(true); }
                st.fetched(s, got != null, now);
                if (got != null) {
                    List<Item> keep = new ArrayList<>();
                    for (Item i : got) if (!s.broad || !i.topics.isEmpty() || s.type == Source.Type.HN || s.type == Source.Type.ARXIV) keep.add(i);
                    added += st.addAll(keep);
                }
                p.update("Read " + (++done) + " of " + due.size() + " sources…");
            }
            st.save();
        }
        embedNew(c, p);
        return added;
    }

    /** embeddings for items that don't have one yet, in batches; silently skipped without the TPU */
    static void embedNew(Context c, Progress p) {
        Store st = Store.get(c);
        if (!Heat.cool(c)) { Log.i(TAG, "embedding postponed: phone is warm (" + Heat.why(c) + ")"); return; }
        try {
            seeds(c);
            for (int round = 0; round < 60; round++) {
                List<Item> batch = st.withoutVectors(EMBED_BATCH);
                if (batch.isEmpty() || Thread.currentThread().isInterrupted()) break;
                if (round > 0 && round % 10 == 0 && !Heat.cool(c)) { Log.i(TAG, "embedding paused: phone got warm"); break; }
                p.update("Embedding on the TPU… (" + st.withoutVectors(10_000).size() + " to go)");
                List<String> texts = new ArrayList<>();
                for (Item i : batch) texts.add(i.embedText());
                List<float[]> vs = Nix.embed(c, texts);
                for (int k = 0; k < batch.size(); k++) {
                    if (vs.get(k) != null) st.putVector(batch.get(k).id, vs.get(k));
                    else st.putVector(batch.get(k).id, new float[Store.DIM]);   // unembeddable: don't retry forever
                }
            }
            st.save();
        } catch (Exception e) {
            Log.w(TAG, "embedding skipped: " + e);
        }
    }

    private static synchronized void seeds(Context c) throws Exception {
        if (!seeds.isEmpty()) return;
        List<String> keys = new ArrayList<>(), texts = new ArrayList<>();
        for (Topics.Topic t : Topics.ALL) { keys.add(t.key); texts.add(t.seed); }
        keys.add("core"); texts.add(Topics.CORE_SEED);
        List<float[]> vs = Nix.embed(c, texts);
        for (int k = 0; k < keys.size(); k++) if (vs.get(k) != null) seeds.put(keys.get(k), cut(vs.get(k)));
    }

    // ---- ranking -----------------------------------------------------------------------------
    static final String MODE_FOR_YOU = "foryou", MODE_LATEST = "latest", MODE_SAVED = "saved";

    /**
     * mode: foryou | latest | saved | topic:<key> | kind:<paper|talk|discussion> | like:<id>
     * query: optional search text (embedded on the TPU when available, else keywords)
     */
    static List<Item> list(Context c, String mode, float[] queryVec, String query, int max) {
        Store st = Store.get(c);
        List<Item> all = st.snapshot();
        long now = System.currentTimeMillis();
        float[] profile = profile(st, st.saved, st.opened), anti = profile(st, st.dismissed, Collections.emptySet());
        float[] like = mode.startsWith("like:") ? st.vector(mode.substring(5)) : null;
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);

        List<Item> pool = new ArrayList<>();
        for (Item i : all) {
            if (mode.equals(MODE_SAVED)) { if (st.saved.contains(i.id)) pool.add(i); continue; }
            if (st.dismissed.contains(i.id)) continue;
            if (mode.startsWith("topic:") && !i.hasTopic(mode.substring(6))) continue;
            if (mode.startsWith("kind:") && !i.kind.equals(mode.substring(5))) continue;
            if (mode.startsWith("source:") && !i.source.equals(mode.substring(7))) continue;
            if (mode.startsWith("theme:") && !Themes.contains(Integer.parseInt(mode.substring(6)), i.id)) continue;
            if (mode.startsWith("like:") && i.id.equals(mode.substring(5))) continue;
            if (!q.isEmpty() && queryVec == null && !(i.title + " " + i.summary).toLowerCase(Locale.ROOT).contains(q)) continue;
            pool.add(i);
        }
        Map<String, Double> score = new HashMap<>();
        for (Item i : pool) {
            float[] v = st.vector(i.id);
            double s;
            if (queryVec != null && v != null) s = dot(v, queryVec);
            else if (like != null && v != null) s = dot(v, like);
            else if (mode.equals(MODE_LATEST) || mode.equals(MODE_SAVED)) s = Math.max(i.time, i.fetched) / 1e13;
            else s = relevance(i, v, profile, anti) + 0.35 * fresh(i, now) + 0.15 * discussion(i)
                    - (st.opened.contains(i.id) ? 0.25 : 0);
            score.put(i.id, s);
        }
        pool.sort((a, b) -> Double.compare(score.get(b.id), score.get(a.id)));
        boolean spread = !mode.equals(MODE_LATEST) && !mode.equals(MODE_SAVED) && queryVec == null && like == null && q.isEmpty();
        return spread ? spread(pool, score, st, now, max) : pool.subList(0, Math.min(max, pool.size()));
    }

    /** pick by score with a growing penalty per source; every 7th slot a fresh surprise */
    private static List<Item> spread(List<Item> ranked, Map<String, Double> score, Store st, long now, int max) {
        List<Item> out = new ArrayList<>();
        Map<String, Integer> perSource = new HashMap<>();
        Set<String> used = new HashSet<>();
        List<Item> surprises = new ArrayList<>();
        for (Item i : ranked) if (!st.opened.contains(i.id) && now - Math.max(i.time, i.fetched) < 4 * 86400_000L) surprises.add(i);
        Collections.shuffle(surprises, new Random(now / 3600_000L));   // stable within the hour
        int si = surprises.size() / 3;                                 // from below the top third
        List<Item> rest = new ArrayList<>(ranked);
        while (out.size() < max && !rest.isEmpty()) {
            if (out.size() % 7 == 6) {
                while (si < surprises.size() && used.contains(surprises.get(si).id)) si++;
                if (si < surprises.size()) { Item s = surprises.get(si++); out.add(s); used.add(s.id); continue; }
            }
            Item best = null;
            double bestS = -1e9;
            for (int k = 0; k < Math.min(rest.size(), 60); k++) {
                Item i = rest.get(k);
                double s = score.get(i.id) * Math.pow(0.85, perSource.getOrDefault(i.source, 0));
                if (s > bestS) { bestS = s; best = i; }
            }
            rest.remove(best);
            if (used.add(best.id)) {
                out.add(best);
                perSource.merge(best.source, 1, Integer::sum);
            }
        }
        return out;
    }

    private static double relevance(Item i, float[] v, float[] profile, float[] anti) {
        if (v == null || seeds.isEmpty()) return i.topics.isEmpty() ? 0.15 : 0.3 + 0.03 * i.topics.split(",").length;
        double seed = 0;
        for (float[] s : seeds.values()) seed = Math.max(seed, dot(v, s));
        double r = profile != null ? 0.6 * dot(v, profile) + 0.4 * seed : seed;
        if (anti != null) r -= 0.4 * Math.max(0, dot(v, anti));
        return r;
    }

    private static double fresh(Item i, long now) {
        double h = Math.max(0, now - i.time) / 3600_000.0;
        return Math.exp(-h / 72.0);
    }

    private static double discussion(Item i) {
        if (i.points <= 0 && i.comments <= 0) return 0;
        return Math.min(1, Math.log10(1 + Math.max(i.points, 0) + 2 * Math.max(i.comments, 0)) / 3.2);
    }

    private static float[] profile(Store st, Set<String> strong, Set<String> weak) {
        float[] sum = new float[Store.DIM];
        double w = 0;
        for (String id : strong) w += add(sum, st.vector(id), 1.0);
        for (String id : weak) if (!strong.contains(id)) w += add(sum, st.vector(id), 0.3);
        if (w == 0) return null;
        return norm(sum);
    }

    private static double add(float[] sum, float[] v, double w) {
        if (v == null || v.length != sum.length) return 0;
        for (int k = 0; k < sum.length; k++) sum[k] += (float) (w * v[k]);
        return w;
    }

    static float[] cut(float[] full) {
        float[] v = new float[Math.min(Store.DIM, full.length)];
        System.arraycopy(full, 0, v, 0, v.length);
        return norm(v);
    }

    private static float[] norm(float[] v) {
        double s = 0;
        for (float f : v) s += f * f;
        if (s == 0) return v;
        float inv = (float) (1 / Math.sqrt(s));
        for (int k = 0; k < v.length; k++) v[k] *= inv;
        return v;
    }

    static double dot(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        double s = 0;
        for (int k = 0; k < n; k++) s += a[k] * b[k];
        return s;
    }
}
