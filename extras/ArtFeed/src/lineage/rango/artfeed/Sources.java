package lineage.rango.artfeed;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * Open-access collections, public-domain images only, no API key except Europeana's:
 * - The Met: collectionapi.metmuseum.org (search v1.1 — v1 was retired 2026-10-01)
 * - Cleveland Museum of Art: openaccess-api.clevelandart.org
 * - Art Institute of Chicago: api.artic.edu (is_public_domain), IIIF images
 * - Rijksmuseum: data.rijksmuseum.nl Linked Art (one request per object: the object
 *   carries its IIIF image and its rights statement)
 * - Wellcome Collection: api.wellcomecollection.org (licence pdm), IIIF images
 * - SMK Copenhagen: api.smk.dk (public_domain), images from iip.smk.dk (slow, erratic)
 * - Europeana (only with a key in res/values/keys.xml): RIGHTS *publicdomain*,
 *   its Rijksmuseum copies left out
 * Modern + contemporary (1945–, in copyright; shown with the museum's © line, images
 * from the museum's own servers, nothing stored beyond the HTTP cache):
 * - Art Institute of Chicago: is_public_domain false, 843 px IIIF (13k works 1980– alone)
 * - Harvard Art Museums (only with a key): imagepermissionlevel 0, sort=random
 * Variety: every department / type / theme is a "slot"; slots are dealt from a
 * shuffled deck, a few works per slot and a random offset each time, so the feed
 * moves between cultures, eras and media instead of staying with one collection.
 * Reachability depends on the network (2026-11-21 through a VPN: Chicago once got a
 * Cloudflare challenge on one exit address; SMK images 2–18 s or timeouts),
 * so a failing source sits out for a while (see {@link #report}) instead of leaving
 * gaps. Not usable: Minneapolis (images 403), Nationalmuseum Sweden (500), Gallica
 * (403), Smithsonian (DEMO_KEY = 30 requests/h per address), V&A (images not public
 * domain); for current works no API at MoMA, Tate, Whitney, Guggenheim, SFMOMA
 * (retired), Brooklyn (gone), Artsy (retiring, public domain only).
 */
final class Sources {
    static final String USER_AGENT = "ArtFeed/1.0 (LineageOS home-screen feed)";
    private static final int PER_SLOT = 3;

    private static final String TAG = "ArtFeed";
    private static final long BENCH_MS = 30 * 60 * 1000L;       // first time out
    private static final long BENCH_MAX_MS = 6 * 3600 * 1000L;  // doubling up to this

    /** Europeana API key (res/values/keys.xml), set by OverlayService / PreviewActivity. */
    static volatile String europeanaKey = "";
    /** Harvard Art Museums API key (res/values/keys.xml), same. */
    static volatile String harvardKey = "";

    interface Slot {
        /** Source id = the prefix of {@link Artwork#key} ("met", "aic", …). */
        String source();
        List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException;
    }

    /** Per source: consecutive failures and how long it sits out. */
    private static final class Health {
        int slotFails, imageFails, benches;
        long benchedUntil;
    }
    private final Map<String, Health> health = new HashMap<>();

    /** How often each source is dealt per round (its departments share that). */
    private static final Map<String, Integer> WEIGHT = new HashMap<>();
    static {
        WEIGHT.put("met", 3); WEIGHT.put("cma", 3); WEIGHT.put("aic", 2);
        WEIGHT.put("rijks", 2); WEIGHT.put("wc", 2); WEIGHT.put("smk", 1); WEIGHT.put("eu", 3);
        WEIGHT.put("aicm", 2); WEIGHT.put("ham", 2);   // modern + contemporary
    }

    private final List<Slot> slots = new ArrayList<>();
    private final Map<String, List<Slot>> bySource = new HashMap<>();
    private final Map<String, List<Slot>> decks = new HashMap<>();   // per source, shuffled
    private final List<String> round = new ArrayList<>();            // sources, by weight
    private final Random rnd = new Random();
    private final ExecutorService slotPool;   // one task per slot
    private final ExecutorService io;         // object requests made by a slot (separate: no deadlock)

    Sources(ExecutorService slotPool, ExecutorService io) {
        this.slotPool = slotPool;
        this.io = io;
        // Met departments with public-domain images (ids from /v1/departments)
        int[] met = {1, 3, 4, 5, 6, 8, 9, 10, 11, 12, 13, 14, 15, 17, 19, 21};
        for (int d : met) slots.add(new MetSlot(d));
        String[] cma = {"African Art", "American Painting and Sculpture", "Art of the Americas",
                "Chinese Art", "Decorative Art and Design", "Drawings",
                "Egyptian and Ancient Near Eastern Art", "European Painting and Sculpture",
                "Greek and Roman Art", "Indian and Southeast Asian Art", "Islamic Art",
                "Japanese Art", "Korean Art", "Medieval Art",
                "Modern European Painting and Sculpture", "Oceania", "Photography", "Prints",
                "Textiles"};
        for (String d : cma) slots.add(new ClevelandSlot(d));
        // Chicago departments with ≥ 1,000 public-domain works (aggregation 2026-11-21)
        String[] aic = {"Prints and Drawings", "Arts of Asia", "Textiles",
                "Applied Arts of Europe", "Photography and Media", "Arts of the Americas",
                "Arts of Greece, Rome, and Byzantium", "Painting and Sculpture of Europe",
                "Arts of Africa"};
        for (String d : aic) slots.add(new ChicagoSlot(d));
        // Chicago, modern + contemporary (1945–): in copyright, images shown by the museum
        for (int i = 0; i < 2; i++) slots.add(new ChicagoModernSlot());
        for (String t : new String[] {"painting", "drawing", "print"}) slots.add(new RijksSlot(t));
        // Wellcome "Pictures" (47k public-domain works): three slots for weight
        for (int i = 0; i < 3; i++) slots.add(new WellcomeSlot("k"));
        for (String t : new String[] {"painting", "drawing", "print"}) slots.add(new SmkSlot(t));
        if (!europeanaKey.isEmpty()) {
            for (String t : new String[] {"art", "art", "photography", "manuscript", "fashion",
                    "archaeology"}) {
                slots.add(new EuropeanaSlot(t));
            }
        }
        if (!harvardKey.isEmpty()) {
            for (String c : new String[] {"Paintings", "Photographs", "Prints", "Drawings",
                    "Sculpture"}) {
                slots.add(new HarvardSlot(c));
            }
        }
        for (Slot sl : slots) {
            List<Slot> l = bySource.get(sl.source());
            if (l == null) bySource.put(sl.source(), l = new ArrayList<>());
            l.add(sl);
        }
    }

    /** Next batch: {@code slotCount} slots in parallel, interleaved so neighbours differ. */
    List<Artwork> next(int slotCount) throws IOException {
        List<Future<List<Artwork>>> jobs = new ArrayList<>();
        List<Slot> dealt = new ArrayList<>();
        for (int i = 0; i < slotCount; i++) {
            Slot s = deal();
            dealt.add(s);
            jobs.add(slotPool.submit(() -> s.fetch(PER_SLOT, rnd)));
        }
        List<List<Artwork>> got = new ArrayList<>();
        IOException last = null;
        for (int i = 0; i < jobs.size(); i++) {
            String src = dealt.get(i).source();
            try {
                List<Artwork> l = jobs.get(i).get();
                got.add(l);
                Log.i(TAG, src + ": " + l.size() + " works");
                report(src, true, false);
            } catch (Exception e) {
                last = new IOException(e.getCause() != null ? e.getCause() : e);
                Log.w(TAG, src + ": " + last.getMessage());
                report(src, false, false);
            }
        }
        List<Artwork> out = new ArrayList<>();
        for (int i = 0; i < PER_SLOT; i++) {
            for (List<Artwork> l : got) if (i < l.size()) out.add(l.get(i));
        }
        if (out.isEmpty() && last != null) throw last;
        return out;
    }

    /**
     * Next slot: sources are dealt from a shuffled round (each {@link #WEIGHT} times),
     * then a department of that source from its own shuffled deck. Sources that sit
     * out are passed over (unless all do), so their share spreads over the others.
     */
    private synchronized Slot deal() {
        String fallback = null;
        for (int tries = 0; tries <= 4 * bySource.size(); tries++) {
            if (round.isEmpty()) {
                for (String src : bySource.keySet()) {
                    Integer w = WEIGHT.get(src);
                    for (int i = 0; i < (w == null ? 1 : w); i++) round.add(src);
                }
                Collections.shuffle(round, rnd);
            }
            String src = round.remove(round.size() - 1);
            if (!benched(src)) return slotOf(src);
            if (fallback == null) fallback = src;
        }
        return slotOf(fallback);
    }

    private Slot slotOf(String src) {
        List<Slot> d = decks.get(src);
        if (d == null) decks.put(src, d = new ArrayList<>());
        if (d.isEmpty()) {
            d.addAll(bySource.get(src));
            Collections.shuffle(d, rnd);
        }
        return d.remove(d.size() - 1);
    }

    private synchronized boolean benched(String src) {
        Health h = health.get(src);
        return h != null && SystemClock.elapsedRealtime() < h.benchedUntil;
    }

    /**
     * A search ({@code image == false}) or an image download finished. Two failed
     * searches or three failed images in a row → the source sits out for 30 min,
     * doubling up to 6 h while it keeps failing; any success resets it.
     */
    synchronized void report(String src, boolean ok, boolean image) {
        Health h = health.get(src);
        if (h == null) health.put(src, h = new Health());
        if (ok) {
            h.slotFails = h.imageFails = h.benches = 0;
            return;
        }
        if (image) h.imageFails++; else h.slotFails++;
        if (h.slotFails >= 2 || h.imageFails >= 3) {
            long ms = Math.min(BENCH_MAX_MS, BENCH_MS << Math.min(h.benches, 4));
            h.benches++;
            h.slotFails = h.imageFails = 0;
            h.benchedUntil = SystemClock.elapsedRealtime() + ms;
            Log.i(TAG, src + " unreachable, skipped for " + ms / 60000 + " min");
        }
    }

    // ── The Met ──
    private final class MetSlot implements Slot {
        private final int department;
        private int total = -1;

        MetSlot(int department) { this.department = department; }

        @Override public String source() { return "met"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            String base = "https://collectionapi.metmuseum.org/public/collection/v1.1/search"
                    + "?departmentId=" + department + "&hasImages=true&isPublicDomain=true&q=*";
            if (total < 0) total = getJson(base + "&limit=1").optInt("total", 0);
            if (total == 0) return Collections.emptyList();
            int want = n * 3;   // the filters are approximate: check each object
            int offset = rnd.nextInt(Math.max(1, total - want));
            JSONArray ids = getJson(base + "&offset=" + offset + "&limit=" + want)
                    .optJSONArray("objectIDs");
            if (ids == null) return Collections.emptyList();
            List<Future<JSONObject>> objs = new ArrayList<>();
            for (int i = 0; i < ids.length(); i++) {
                String u = "https://collectionapi.metmuseum.org/public/collection/v1/objects/"
                        + ids.getLong(i);
                objs.add(io.submit(() -> getJson(u)));
            }
            List<Artwork> out = new ArrayList<>();
            Exception failed = null;
            int ok = 0;
            for (Future<JSONObject> f : objs) {
                if (out.size() >= n) { f.cancel(true); continue; }
                JSONObject o;
                try { o = f.get(); ok++; } catch (Exception e) { failed = e; continue; }
                String img = o.optString("primaryImageSmall");
                if (!o.optBoolean("isPublicDomain") || img.isEmpty()) continue;
                out.add(new Artwork("met:" + o.optLong("objectID"),
                        o.optString("title"),
                        o.optString("artistDisplayName"),
                        o.optString("objectDate"),
                        Artwork.join(" · ", o.optString("culture"), o.optString("department")),
                        o.optString("medium"),
                        "The Metropolitan Museum of Art",
                        img, o.optString("objectURL")).withLarge(o.optString("primaryImage")));
            }
            if (ok == 0 && failed != null) throw new IOException("all object requests failed", failed);
            return out;
        }
    }

    // ── Cleveland Museum of Art ──
    private final class ClevelandSlot implements Slot {
        private final String department;
        private int total = -1;

        ClevelandSlot(String department) { this.department = department; }

        @Override public String source() { return "cma"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            String base = "https://openaccess-api.clevelandart.org/api/artworks/?cc0=1&has_image=1"
                    + "&department=" + URLEncoder.encode(department, "UTF-8");
            if (total < 0) {
                total = getJson(base + "&limit=1").getJSONObject("info").optInt("total", 0);
            }
            if (total == 0) return Collections.emptyList();
            int skip = rnd.nextInt(Math.max(1, total - n));
            JSONArray data = getJson(base + "&limit=" + n + "&skip=" + skip).getJSONArray("data");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; i < data.length(); i++) {
                JSONObject a = data.getJSONObject(i);
                JSONObject web = a.optJSONObject("images") == null ? null
                        : a.getJSONObject("images").optJSONObject("web");
                if (web == null || web.optString("url").isEmpty()) continue;
                JSONArray creators = a.optJSONArray("creators");
                String artist = creators != null && creators.length() > 0
                        ? creators.getJSONObject(0).optString("description") : "";
                JSONArray culture = a.optJSONArray("culture");
                String origin = culture != null && culture.length() > 0
                        ? culture.optString(0) : a.optString("department");
                out.add(new Artwork("cma:" + a.optLong("id"),
                        a.optString("title"), artist, a.optString("creation_date"),
                        origin, a.optString("technique"),
                        "Cleveland Museum of Art",
                        web.optString("url"), a.optString("url"))
                        .withLarge(a.getJSONObject("images").optJSONObject("print") == null ? null
                                : a.getJSONObject("images").getJSONObject("print").optString("url")));
            }
            return out;
        }
    }


    // ── Art Institute of Chicago ──
    /**
     * Chicago's search pages only through its first 1,000 hits (offset + limit ≤ 1,000,
     * else 403 "Invalid number of results") and ignores random_score; so: jump to a
     * random object id and take the next works in id order (the highest id per query
     * is looked up once per slot).
     */
    private abstract class ChicagoBase implements Slot {
        private int maxId = -1;

        abstract JSONArray must() throws JSONException;

        JSONArray search(int n, Random rnd, String fields) throws IOException, JSONException {
            if (maxId < 0) {
                JSONObject q = new JSONObject().put("query", new JSONObject().put("bool",
                        new JSONObject().put("must", must())))
                        .put("sort", new JSONArray().put(new JSONObject().put("id", "desc")));
                JSONArray top = getJson("https://api.artic.edu/api/v1/artworks/search?limit=1"
                        + "&fields=id&params=" + URLEncoder.encode(q.toString(), "UTF-8"))
                        .getJSONArray("data");
                maxId = top.length() > 0 ? top.getJSONObject(0).optInt("id", 0) : 0;
            }
            if (maxId == 0) return new JSONArray();
            JSONArray m = must().put(new JSONObject().put("range", new JSONObject().put("id",
                    new JSONObject().put("gte", rnd.nextInt(maxId)))));
            JSONObject q = new JSONObject().put("query", new JSONObject().put("bool",
                    new JSONObject().put("must", m)))
                    .put("sort", new JSONArray().put(new JSONObject().put("id", "asc")));
            return getJson("https://api.artic.edu/api/v1/artworks/search?limit=" + n
                    + "&fields=" + fields + "&params=" + URLEncoder.encode(q.toString(), "UTF-8"))
                    .getJSONArray("data");
        }
    }

    private static JSONObject term(String field, Object value) throws JSONException {
        return new JSONObject().put("term", new JSONObject().put(field, value));
    }

    private final class ChicagoSlot extends ChicagoBase {
        private final String department;

        ChicagoSlot(String department) { this.department = department; }

        @Override public String source() { return "aic"; }

        @Override
        JSONArray must() throws JSONException {
            return new JSONArray().put(term("is_public_domain", true))
                    .put(term("department_title.keyword", department))
                    .put(new JSONObject().put("exists", new JSONObject().put("field", "image_id")));
        }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            JSONArray data = search(n, rnd, "id,title,artist_display,date_display,"
                    + "place_of_origin,medium_display,image_id");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; i < data.length(); i++) {
                JSONObject a = data.getJSONObject(i);
                String img = str(a, "image_id");
                if (img.isEmpty()) continue;
                // artist_display: "Name\nNationality, dates" → first line
                String artist = a.optString("artist_display").split("\n")[0];
                out.add(new Artwork("aic:" + a.optLong("id"),
                        a.optString("title"), artist, str(a, "date_display"),
                        Artwork.join(" · ", str(a, "place_of_origin"), department),
                        str(a, "medium_display"), "Art Institute of Chicago",
                        "https://www.artic.edu/iiif/2/" + img + "/full/843,/0/default.jpg",
                        "https://www.artic.edu/artworks/" + a.optLong("id"))
                        .withLarge("https://www.artic.edu/iiif/2/" + img + "/full/1686,/0/default.jpg"));
            }
            return out;
        }
    }

    // ── Art Institute of Chicago, modern + contemporary ──
    private final class ChicagoModernSlot extends ChicagoBase {
        @Override public String source() { return "aicm"; }

        @Override
        JSONArray must() throws JSONException {
            return new JSONArray().put(term("is_public_domain", false))
                    .put(new JSONObject().put("range", new JSONObject().put("date_end",
                            new JSONObject().put("gte", 1945))))
                    .put(new JSONObject().put("exists", new JSONObject().put("field", "image_id")));
        }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            JSONArray data = search(n, rnd, "id,title,artist_display,date_display,"
                    + "place_of_origin,medium_display,image_id,copyright_notice");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; i < data.length(); i++) {
                JSONObject a = data.getJSONObject(i);
                String img = str(a, "image_id");
                if (img.isEmpty()) continue;
                String artist = a.optString("artist_display").split("\n")[0];
                String rights = str(a, "copyright_notice");
                if (rights.isEmpty()) rights = "© the artist";
                out.add(new Artwork("aicm:" + a.optLong("id"),
                        a.optString("title"), artist, str(a, "date_display"),
                        str(a, "place_of_origin"), str(a, "medium_display"),
                        "Art Institute of Chicago",
                        "https://www.artic.edu/iiif/2/" + img + "/full/843,/0/default.jpg",
                        "https://www.artic.edu/artworks/" + a.optLong("id"),
                        rights.replace('\n', ' ')));
            }
            return out;
        }
    }

    // ── Harvard Art Museums (key), modern + contemporary ──
    private final class HarvardSlot implements Slot {
        private final String classification;

        HarvardSlot(String classification) { this.classification = classification; }

        @Override public String source() { return "ham"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            // imagepermissionlevel 0 = the museum allows showing the image (1 = thumbnails
            // only, 2 = none); random order is a feature of this API
            String q = "imagepermissionlevel:0 AND datebegin:[1945 TO 2100]";
            String url = "https://api.harvardartmuseums.org/object?hasimage=1&sort=random"
                    + "&classification=" + URLEncoder.encode(classification, "UTF-8")
                    + "&q=" + URLEncoder.encode(q, "UTF-8") + "&size=" + (n * 2)
                    + "&fields=id,title,people,dated,culture,medium,primaryimageurl,url,copyright"
                    + "&apikey=" + URLEncoder.encode(harvardKey, "UTF-8");
            JSONArray recs = getJson(url).optJSONArray("records");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; recs != null && i < recs.length() && out.size() < n; i++) {
                JSONObject a = recs.getJSONObject(i);
                String img = str(a, "primaryimageurl");   // nrs.harvard.edu, ?width= scales
                if (img.isEmpty()) continue;
                JSONArray people = a.optJSONArray("people");
                String artist = people != null && people.length() > 0
                        ? str(people.getJSONObject(0), "name") : "";
                String rights = str(a, "copyright");
                if (rights.isEmpty()) rights = "© the artist";
                out.add(new Artwork("ham:" + a.optLong("id"), str(a, "title"), artist,
                        str(a, "dated"), str(a, "culture"), str(a, "medium"),
                        "Harvard Art Museums", img + "?width=800",
                        str(a, "url"), rights.replace('\n', ' ')).withLarge(img + "?width=2000"));
            }
            return out;
        }
    }

    // ── Rijksmuseum (Linked Art) ──
    private final class RijksSlot implements Slot {
        private final String type;

        RijksSlot(String type) { this.type = type; }

        @Override public String source() { return "rijks"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            // a random decade 1500–1899 (paging is by token only, so the date varies instead)
            String decade = (15 + rnd.nextInt(4)) + "" + rnd.nextInt(10) + "*";
            JSONArray items = getJson("https://data.rijksmuseum.nl/search/collection?type="
                    + type + "&imageAvailable=true&creationDate=" + decade, LD)
                    .optJSONArray("orderedItems");
            if (items == null || items.length() == 0) return Collections.emptyList();
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) {
                ids.add(items.getJSONObject(i).optString("id"));
            }
            Collections.shuffle(ids, rnd);
            List<Future<JSONObject>> objs = new ArrayList<>();
            for (String id : ids.subList(0, Math.min(ids.size(), n * 2))) {
                objs.add(io.submit(() -> getJson(id, LD)));
            }
            List<Artwork> out = new ArrayList<>();
            Exception failed = null;
            int ok = 0;
            for (Future<JSONObject> f : objs) {
                if (out.size() >= n) { f.cancel(true); continue; }
                try {
                    JSONObject o = f.get();
                    ok++;
                    Artwork a = parse(o);
                    if (a != null) out.add(a);
                } catch (Exception e) {
                    failed = e;   // one object: skip it
                }
            }
            if (ok == 0 && failed != null) throw new IOException("all object requests failed", failed);
            return out;
        }

        private Artwork parse(JSONObject o) throws JSONException {
            // image + rights: subject_of[].digitally_carried_by[] with a public-domain statement
            String img = null, page = "";
            JSONArray subj = o.optJSONArray("subject_of");
            for (int i = 0; subj != null && i < subj.length(); i++) {
                JSONArray dig = subj.getJSONObject(i).optJSONArray("digitally_carried_by");
                for (int j = 0; dig != null && j < dig.length(); j++) {
                    JSONObject d = dig.getJSONObject(j);
                    JSONArray ap = d.optJSONArray("access_point");
                    String url = ap != null && ap.length() > 0
                            ? ap.getJSONObject(0).optString("id") : "";
                    if (url.contains("iiif.micr.io") && d.toString().contains("publicdomain")) {
                        img = url;
                    } else if ("text/html".equals(d.optString("format"))) {
                        page = url.replace("/nl/collectie/object/", "/en/collection/object/");
                    }
                }
            }
            if (img == null) return null;
            String title = "", medium = "", artist = "", date = "";
            JSONArray names = o.optJSONArray("identified_by");
            for (int i = 0; names != null && i < names.length(); i++) {
                JSONObject nm = names.getJSONObject(i);
                if (!"Name".equals(nm.optString("type"))) continue;
                if (title.isEmpty() || nm.toString().contains(EN)) {
                    title = nm.optString("content");
                    if (nm.toString().contains(EN)) break;
                }
            }
            JSONArray refs = o.optJSONArray("referred_to_by");
            for (int i = 0; refs != null && i < refs.length(); i++) {
                String r = refs.getJSONObject(i).toString();
                if (r.contains(MEDIUM) && r.contains(EN)) {
                    medium = refs.getJSONObject(i).optString("content");
                }
            }
            JSONObject prod = o.optJSONObject("produced_by");
            if (prod != null) {
                JSONObject ts = prod.optJSONObject("timespan");
                JSONArray tn = ts != null ? ts.optJSONArray("identified_by") : null;
                if (tn != null && tn.length() > 0) date = tn.getJSONObject(0).optString("content");
                JSONArray parts = prod.optJSONArray("part");
                JSONArray by = parts != null && parts.length() > 0
                        ? parts.getJSONObject(0).optJSONArray("carried_out_by") : null;
                JSONArray nota = by != null && by.length() > 0
                        ? by.getJSONObject(0).optJSONArray("notation") : null;
                for (int i = 0; nota != null && i < nota.length(); i++) {
                    JSONObject x = nota.getJSONObject(i);
                    if (artist.isEmpty() || "en".equals(x.optString("@language"))) {
                        artist = x.optString("@value");
                    }
                }
            }
            return new Artwork("rijks:" + o.optString("id"), title, artist, date,
                    "Netherlands · " + type, medium, "Rijksmuseum",
                    img.replace("/full/max/", "/full/800,/"), page)
                    .withLarge(img.replace("/full/max/", "/full/2000,/"));
        }
    }

    // ── Wellcome Collection ──
    private final class WellcomeSlot implements Slot {
        private final String workType;
        private int total = -1;

        WellcomeSlot(String workType) { this.workType = workType; }

        @Override public String source() { return "wc"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            int size = n * 2;
            String base = "https://api.wellcomecollection.org/catalogue/v2/works"
                    + "?items.locations.license=pdm&workType=" + workType
                    + "&include=contributors,production,genres&pageSize=" + size;
            if (total < 0) total = getJson(base.replace("pageSize=" + size, "pageSize=1"))
                    .optInt("totalResults", 0);
            if (total == 0) return Collections.emptyList();
            int pages = Math.max(1, Math.min(total, 10000) / size);
            JSONArray res = getJson(base + "&page=" + (1 + rnd.nextInt(pages)))
                    .getJSONArray("results");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; i < res.length() && out.size() < n; i++) {
                JSONObject w = res.getJSONObject(i);
                JSONObject th = w.optJSONObject("thumbnail");
                if (th == null || th.optString("url").isEmpty()) continue;
                String img = th.optString("url").replace("/thumbs/", "/image/")
                        .replaceFirst("/full/[^/]+/0/default\\.jpg$", "/full/800,/0/default.jpg");
                JSONArray c = w.optJSONArray("contributors");
                String artist = c != null && c.length() > 0 && c.getJSONObject(0)
                        .optJSONObject("agent") != null
                        ? c.getJSONObject(0).getJSONObject("agent").optString("label") : "";
                String date = "";
                JSONArray prod = w.optJSONArray("production");
                if (prod != null && prod.length() > 0) {
                    JSONArray dates = prod.getJSONObject(0).optJSONArray("dates");
                    if (dates != null && dates.length() > 0) {
                        date = dates.getJSONObject(0).optString("label");
                    }
                }
                JSONArray g = w.optJSONArray("genres");
                String genre = g != null && g.length() > 0
                        ? g.getJSONObject(0).optString("label") : "";
                out.add(new Artwork("wc:" + w.optString("id"), w.optString("title"), artist,
                        date, "", genre, "Wellcome Collection", img,
                        "https://wellcomecollection.org/works/" + w.optString("id"))
                        .withLarge(img.replace("/full/800,/", "/full/1600,/")));
            }
            return out;
        }
    }

    // ── SMK, National Gallery of Denmark ──
    private final class SmkSlot implements Slot {
        private final String objectName;
        private int total = -1;

        SmkSlot(String objectName) { this.objectName = objectName; }

        @Override public String source() { return "smk"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            String base = "https://api.smk.dk/api/v1/art/search/?keys=*&lang=en"
                    + "&filters=%5Bpublic_domain:true%5D,%5Bhas_image:true%5D,%5Bobject_names:"
                    + objectName + "%5D&fields=object_number,titles,production,"
                    + "production_date,techniques,image_iiif_id,frontend_url";
            if (total < 0) total = getJson(base + "&rows=1&offset=0").optInt("found", 0);
            if (total == 0) return Collections.emptyList();
            int offset = rnd.nextInt(Math.max(1, Math.min(total, 10000) - n));
            JSONArray items = getJson(base + "&rows=" + n + "&offset=" + offset)
                    .optJSONArray("items");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; items != null && i < items.length(); i++) {
                JSONObject a = items.getJSONObject(i);
                String iiif = a.optString("image_iiif_id");
                if (iiif.isEmpty()) continue;
                String title = "";
                JSONArray t = a.optJSONArray("titles");
                for (int j = 0; t != null && j < t.length(); j++) {
                    JSONObject x = t.getJSONObject(j);
                    if (title.isEmpty() || x.optString("language").startsWith("en")) {
                        title = x.optString("title");
                    }
                }
                String artist = "", origin = "";
                JSONArray p = a.optJSONArray("production");
                if (p != null && p.length() > 0) {
                    JSONObject c = p.getJSONObject(0);
                    artist = Artwork.join(" ", str(c, "creator_forename"), str(c, "creator_surname"));
                    if (artist.isEmpty()) artist = str(c, "creator");
                    origin = str(c, "creator_nationality");
                }
                JSONArray d = a.optJSONArray("production_date");
                String date = d != null && d.length() > 0 ? str(d.getJSONObject(0), "period") : "";
                JSONArray tech = a.optJSONArray("techniques");
                String medium = tech != null && tech.length() > 0 ? tech.optString(0) : "";
                out.add(new Artwork("smk:" + a.optString("object_number"), title, artist, date,
                        origin, medium, "SMK – National Gallery of Denmark",
                        iiif + "/full/!800,800/0/default.jpg", a.optString("frontend_url"))
                        .withLarge(iiif + "/full/!1600,1600/0/default.jpg"));
            }
            return out;
        }
    }

    // ── Europeana ──
    private final class EuropeanaSlot implements Slot {
        private final String theme;

        EuropeanaSlot(String theme) { this.theme = theme; }

        @Override public String source() { return "eu"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            String url = "https://api.europeana.eu/record/v2/search.json?query=*&theme=" + theme
                    + "&media=true&qf=TYPE:IMAGE&qf=RIGHTS:*publicdomain*"
                    + "&qf=-DATA_PROVIDER:%22Rijksmuseum%22&profile=minimal&rows=" + (n * 2)
                    + "&sort=random_" + rnd.nextInt(1_000_000) + "+asc"
                    + "&wskey=" + URLEncoder.encode(europeanaKey, "UTF-8");
            JSONArray items = getJson(url).optJSONArray("items");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; items != null && i < items.length() && out.size() < n; i++) {
                JSONObject a = items.getJSONObject(i);
                String img = first(a, "edmPreview");
                if (img.isEmpty()) continue;
                String page = a.optString("guid");
                int q = page.indexOf('?');
                if (q > 0) page = page.substring(0, q);   // drop the utm tracking parameters
                String provider = first(a, "dataProvider");
                out.add(new Artwork("eu:" + a.optString("id"), first(a, "title"),
                        first(a, "dcCreator"), first(a, "year"), "", theme,
                        Artwork.join(" · ", "Europeana", provider), img, page)
                        .withLarge(first(a, "edmIsShownBy")));
            }
            return out;
        }
    }

    /** JSON string field, "" for missing or JSON null. */
    private static String str(JSONObject o, String k) {
        return o.isNull(k) ? "" : o.optString(k);
    }

    /** First element of a JSON array field, "" if absent. */
    private static String first(JSONObject o, String k) {
        JSONArray a = o.optJSONArray(k);
        return a != null && a.length() > 0 && !a.isNull(0) ? a.optString(0) : "";
    }

    private static final String LD = "application/ld+json";
    private static final String EN = "http://vocab.getty.edu/aat/300388277";      // English
    private static final String MEDIUM = "http://vocab.getty.edu/aat/300435429";  // materials

    // ── HTTP ──
    static JSONObject getJson(String url) throws IOException, JSONException {
        return getJson(url, null);
    }

    static JSONObject getJson(String url, String accept) throws IOException, JSONException {
        return new JSONObject(new String(get(url, accept), StandardCharsets.UTF_8));
    }

    static byte[] get(String url) throws IOException {
        return get(url, null);
    }

    static byte[] get(String url, String accept) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", USER_AGENT);
        if (accept != null) c.setRequestProperty("Accept", accept);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code + " for " + redact(url));
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                for (int r; (r = in.read(buf)) > 0; ) b.write(buf, 0, r);
                return b.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    /** URL for logs without the Europeana key. */
    private static String redact(String url) {
        return url.replaceAll("(wskey|apikey)=[^&]*", "$1=…");
    }
}
