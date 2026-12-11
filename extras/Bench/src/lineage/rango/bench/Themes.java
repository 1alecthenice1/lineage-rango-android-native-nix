package lineage.rango.bench;

import android.content.Context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Emerging themes: the last 7 days' items grouped by meaning on the phone (k-means on the TPU
 * embeddings, cosine), each group labelled by the title words that are typical for it, and marked
 * "rising" when more of it arrived in the last 2 days than its 7-day average. No Claude.
 */
final class Themes {
    static final class Theme {
        String label;
        final Set<String> ids = new HashSet<>();
        int recent;            // items from the last 48 h
        boolean rising;
    }

    private static final Set<String> STOP = new HashSet<>(java.util.Arrays.asList((
        "the a an and or of to in on for with from by at as is are was were be been it its this that these those "
        + "how why what when who your you our we my new using use via into over about vs show ask hn re part "
        + "can not no more most than not one two first now just get make made out up all any than via based "
        + "towards toward through under using after before without between their they them he she his her "
        + "paper study approach system systems method methods analysis framework towards novel efficient").split(" ")));

    private static List<Theme> last = new ArrayList<>();

    private Themes() { }

    static synchronized List<Theme> last() { return last; }

    static synchronized boolean contains(int idx, String id) {
        return idx >= 0 && idx < last.size() && last.get(idx).ids.contains(id);
    }

    /** null if too few embedded items (needs the TPU) */
    static List<Theme> compute(Context c) {
        Store st = Store.get(c);
        long now = System.currentTimeMillis();
        List<Item> items = new ArrayList<>();
        List<float[]> vs = new ArrayList<>();
        for (Item i : st.snapshot()) {
            if (now - Math.max(i.time, i.fetched) > 7 * 86400_000L || st.dismissed.contains(i.id)) continue;
            float[] v = st.vector(i.id);
            if (v == null || norm(v) < 0.5) continue;
            items.add(i);
            vs.add(v);
        }
        int n = items.size();
        if (n < 24) return null;
        int k = Math.max(4, Math.min(9, n / 15));
        float[][] cent = kmeansPP(vs, k, new Random(now / 86400_000L));
        int[] of = new int[n];
        for (int it = 0; it < 15; it++) {
            for (int j = 0; j < n; j++) of[j] = nearest(vs.get(j), cent);
            for (int q = 0; q < k; q++) {
                float[] sum = new float[vs.get(0).length];
                int cnt = 0;
                for (int j = 0; j < n; j++) if (of[j] == q) { add(sum, vs.get(j)); cnt++; }
                if (cnt > 0) cent[q] = unit(sum);
            }
        }
        // labels: words typical for the group (share in group × rarity overall)
        Map<String, Integer> df = new HashMap<>();
        List<Set<String>> words = new ArrayList<>();
        for (Item i : items) {
            Set<String> w = words(i.title);
            words.add(w);
            for (String x : w) df.merge(x, 1, Integer::sum);
        }
        List<Theme> out = new ArrayList<>();
        for (int q = 0; q < k; q++) {
            Theme t = new Theme();
            Map<String, Integer> in = new HashMap<>();
            for (int j = 0; j < n; j++) {
                if (of[j] != q) continue;
                Item i = items.get(j);
                t.ids.add(i.id);
                if (now - i.time < 48 * 3600_000L) t.recent++;
                for (String x : words.get(j)) in.merge(x, 1, Integer::sum);
            }
            if (t.ids.size() < 3) continue;
            List<Map.Entry<String, Integer>> e = new ArrayList<>(in.entrySet());
            int size = t.ids.size();
            e.sort((a, b) -> Double.compare(score(b, size, df, n), score(a, size, df, n)));
            List<String> top = new ArrayList<>();
            for (Map.Entry<String, Integer> x : e) { if (x.getValue() >= 2 && top.size() < 3) top.add(x.getKey()); }
            if (top.isEmpty()) for (Map.Entry<String, Integer> x : e) { if (top.size() < 2) top.add(x.getKey()); }
            t.label = String.join(" · ", top);
            t.rising = t.recent >= 3 && t.recent > 2.0 * size / 7.0 * 1.5;
            out.add(t);
        }
        out.sort((a, b) -> Integer.compare(b.ids.size(), a.ids.size()));
        synchronized (Themes.class) { last = out; }
        return out;
    }

    private static double score(Map.Entry<String, Integer> e, int size, Map<String, Integer> df, int n) {
        return (e.getValue() / (double) size) * Math.log((double) n / df.get(e.getKey()));
    }

    private static Set<String> words(String title) {
        Set<String> w = new HashSet<>();
        for (String x : title.toLowerCase(Locale.ROOT).split("[^a-z0-9+#-]+")) {
            x = x.replaceAll("^-+|-+$", "");
            if (x.length() >= 3 && !STOP.contains(x) && !x.matches("\\d+")) w.add(x);
        }
        return w;
    }

    private static float[][] kmeansPP(List<float[]> vs, int k, Random r) {
        float[][] c = new float[k][];
        c[0] = vs.get(r.nextInt(vs.size())).clone();
        double[] d = new double[vs.size()];
        for (int q = 1; q < k; q++) {
            double total = 0;
            for (int j = 0; j < vs.size(); j++) {
                double best = 2;
                for (int p = 0; p < q; p++) best = Math.min(best, 1 - Engine.dot(vs.get(j), c[p]));
                d[j] = best * best;
                total += d[j];
            }
            double pick = r.nextDouble() * total;
            int j = 0;
            for (; j < vs.size() - 1 && (pick -= d[j]) > 0; j++) { }
            c[q] = vs.get(j).clone();
        }
        return c;
    }

    private static int nearest(float[] v, float[][] c) {
        int best = 0;
        double bs = -2;
        for (int q = 0; q < c.length; q++) { double s = Engine.dot(v, c[q]); if (s > bs) { bs = s; best = q; } }
        return best;
    }

    private static void add(float[] s, float[] v) { for (int k = 0; k < s.length && k < v.length; k++) s[k] += v[k]; }
    private static double norm(float[] v) { double s = 0; for (float f : v) s += f * f; return Math.sqrt(s); }
    private static float[] unit(float[] v) { double n = norm(v); if (n > 0) for (int k = 0; k < v.length; k++) v[k] /= n; return v; }
}
