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
 * - Smithsonian Open Access (only with an api.data.gov key): media_usage CC0, art units
 *   only — American Art, Portrait Gallery, Asian Art (Freer|Sackler), Cooper Hewitt
 *   (design; its own API is gone), African American History, Hirshhorn; images from
 *   ids.si.edu, any size via &max=
 * Photography, by the people who took it (Creative Commons / CC0, credited on the card):
 * - Wikimedia Commons featured pictures (community-voted best photos; landscapes,
 *   birds, mammals, astronomy, plants), images from upload.wikimedia.org
 * - iNaturalist research-grade observations, popular ones, photos the observers
 *   licensed CC0 / BY / BY-SA / BY-NC / BY-NC-SA (≈ 1 request/s asked; we stay far below)
 * Modern + contemporary (1945–, in copyright; shown with the museum's © line, images
 * from the museum's own servers, nothing stored beyond the HTTP cache):
 * - Art Institute of Chicago: is_public_domain false, 843 px IIIF (13k works 1980– alone)
 * - Harvard Art Museums (only with a key): imagepermissionlevel 0, sort=random
 * - Europeana (key): 1945– works released under Creative Commons BY / BY-SA / BY-NC /
 *   BY-NC-SA by their holders (non-commercial fits a personal feed); paintings,
 *   drawings, sculpture, posters; the card names the licence
 * Added for build 17 (sources from DAHD's "Open Data Collections" list):
 * - National Gallery of Art, Washington: open-access works (CC0) from its GitHub open
 *   data, kept as compact lists in res/raw/nga_*.gz (steps/nga-index.py; the NGA has no
 *   search API), images from its IIIF server api.nga.gov
 * - Wikidata ("Sum of All Paintings"): paintings with a Commons image in 12 museum
 *   collections the feed has no API for (Nationalmuseum Sweden, National Gallery London,
 *   Prado, Hermitage, …) plus all works of the Yale Center for British Art (its own site
 *   sits behind a Cloudflare check); one SPARQL query per batch, licence + image from
 *   the Commons API like the Commons slots
 * - Biodiversity Heritage Library: its illustrated plates on Wikimedia Commons
 *   (BHL's own API needs a key; the plates are mirrored there, nearly all public domain)
 * - Library of Congress: photochroms, Japanese prints before 1915, WPA posters, FSA/OWI
 *   colour photographs; each item's rights statement must say "No known restrictions",
 *   images from its IIIF server tile.loc.gov
 * Variety: every department / type / theme is a "slot"; slots are dealt from a
 * shuffled deck, a few works per slot and a random offset each time, so the feed
 * moves between cultures, eras and media instead of staying with one collection.
 * Reachability depends on the network (2026-11-21 through a VPN: Chicago once got a
 * Cloudflare challenge on one exit address; SMK images 2–18 s or timeouts),
 * so a failing source sits out for a while (see {@link #report}) instead of leaving
 * gaps. Not usable: Minneapolis (images 403), Nationalmuseum Sweden (500), Gallica
 * (403), V&A (images not public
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
    /** Smithsonian Open Access (api.data.gov) key (res/values/keys.xml), same. */
    static volatile String smithsonianKey = "";
    /** Application context: the NGA lists are raw resources. */
    static volatile android.content.Context appContext;

    /** API keys from res/values/keys.xml; before the first {@code new Sources}. */
    static void loadKeys(android.content.Context c) {
        europeanaKey = c.getString(R.string.europeana_key).trim();
        harvardKey = c.getString(R.string.harvard_key).trim();
        smithsonianKey = c.getString(R.string.smithsonian_key).trim();
        appContext = c.getApplicationContext();
    }

    /** Source ids with at least one slot (SelfTest). */
    java.util.Set<String> sourceIds() { return bySource.keySet(); }

    /** The slots of one source (SelfTest). */
    List<Slot> slotsOf(String src) { return bySource.get(src); }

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
        WEIGHT.put("si", 3);
        WEIGHT.put("nga", 3); WEIGHT.put("wd", 3); WEIGHT.put("bhl", 2); WEIGHT.put("loc", 2);
        WEIGHT.put("wmc", 2); WEIGHT.put("inat", 2);   // photography
        WEIGHT.put("aicm", 2); WEIGHT.put("ham", 2); WEIGHT.put("eum", 2);   // modern + contemporary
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
        // (21 Modern and Contemporary left out: its "public domain" hits are almost all
        // in copyright — 0 of 9 usable in a 2026-11-22 sample)
        int[] met = {1, 3, 4, 5, 6, 8, 9, 10, 11, 12, 13, 14, 15, 17, 19};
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
            // CC-licensed modern works (counts 2026-11-22: painting 12k, sculpture 7.5k,
            // poster 4.6k, drawing 3.3k; "print" is mostly press photos, left out)
            for (String w : new String[] {"painting", "painting", "drawing", "sculpture",
                    "poster"}) {
                slots.add(new EuropeanaModernSlot(w));
            }
        }
        if (!harvardKey.isEmpty()) {
            for (String c : new String[] {"Paintings", "Photographs", "Prints", "Drawings",
                    "Sculpture"}) {
                slots.add(new HarvardSlot(c));
            }
        }
        for (String c : new String[] {"landscapes", "landscapes", "birds", "mammals",
                "astronomy", "plants"}) {
            // no subject label on the card: deepcat also reaches loosely related
            // subcategories (a butterfly under "landscapes")
            slots.add(new CommonsSlot("deepcat:\"Featured pictures of " + c + "\"", "",
                    "Wikimedia Commons · featured picture"));
        }
        // abstract photography (3.9k, 2026-11-22): patterns, light, close-ups
        slots.add(new CommonsSlot("deepcat:\"Abstract photography\" hastemplate:Own",
                "abstract photography", "Wikimedia Commons"));
        for (int i = 0; i < 3; i++) slots.add(new INatSlot());
        if (!smithsonianKey.isEmpty()) {
            // unit codes with CC0 images (counts 2026-11-22): CHNDM 54.6k, NPG 14.7k,
            // SAAM 13k, NMAAHC 4.8k, NMAA 4.7k, HMSG 449; slots repeat units for weight
            for (String u : new String[] {"SAAM", "SAAM", "NPG", "NMAA", "CHNDM", "CHNDM",
                    "NMAAHC", "HMSG"}) {
                slots.add(new SmithsonianSlot(u));
            }
        }
        if (appContext != null) {
            // NGA lists (2026-11-25): print 27.8k, drawing 25k, object 4k, painting 2.9k,
            // photograph 2.8k; paintings repeated for weight
            slots.add(new NgaSlot(R.raw.nga_painting, "painting"));
            slots.add(new NgaSlot(R.raw.nga_painting, "painting"));
            slots.add(new NgaSlot(R.raw.nga_drawing, "drawing"));
            slots.add(new NgaSlot(R.raw.nga_print, "print"));
            slots.add(new NgaSlot(R.raw.nga_photograph, "photograph"));
            slots.add(new NgaSlot(R.raw.nga_object, "sculpture / decorative art"));
        }
        // Wikidata collections: paintings with an image (counts 2026-11-25)
        String[][] wd = {
                {"Q842858", "Nationalmuseum, Stockholm", "7032"},
                {"Q153306", "National Museum in Warsaw", "7303"},
                {"Q180788", "National Gallery, London", "4060"},
                {"Q160112", "Museo del Prado", "3991"},
                {"Q2051997", "National Galleries of Scotland", "3899"},
                {"Q95569", "Kunsthistorisches Museum, Vienna", "3521"},
                {"Q132783", "Hermitage Museum", "3476"},
                {"Q1471477", "Royal Museum of Fine Arts Antwerp", "2728"},
                {"Q23402", "Musée d'Orsay", "1881"},
                {"Q221092", "Mauritshuis", "1108"},
                {"Q183334", "Tretyakov Gallery", "1021"},
                {"Q51252", "Uffizi Gallery", "779"}};
        for (String[] c : wd) slots.add(new WikidataSlot(c[0], c[1], true, Integer.parseInt(c[2])));
        // Yale Center for British Art: all kinds (32.7k with an image), twice for weight
        for (int i = 0; i < 2; i++) {
            slots.add(new WikidataSlot("Q6352575", "Yale Center for British Art", false, 32669));
        }
        // BHL plates on Commons: "(Pl. 12)" 15.3k, "(Plate …)" titles
        slots.add(new CommonsSlot("bhl", "insource:\"biodiversitylibrary.org/page\" intitle:/\\(Pl\\. ?[0-9]/",
                "natural history illustration", "Biodiversity Heritage Library · via Wikimedia Commons"));
        slots.add(new CommonsSlot("bhl", "insource:\"biodiversitylibrary.org/page\" intitle:/\\(Plate/",
                "natural history illustration", "Biodiversity Heritage Library · via Wikimedia Commons"));
        // Library of Congress collections with "No known restrictions" (sizes 2026-11-25)
        String[][] loc = {
                {"photochrom-prints", "photochrom print"},                       // 7.5k
                {"photochrom-prints", "photochrom print"},
                {"japanese-fine-prints-pre-1915", "Japanese print"},             // 2.8k
                {"works-progress-administration-posters", "WPA poster"},         // 0.9k
                {"fsa-owi-color-photographs", "colour photograph, 1939–1945"}};  // 1.6k
        for (String[] c : loc) slots.add(new LocSlot(c[0], c[1]));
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
    /** At most this many Met object requests at once, across all Met slots. */
    private static final java.util.concurrent.Semaphore MET_GATE =
            new java.util.concurrent.Semaphore(3);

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
            // v1.1 search returns no objectIDs once offset + limit > 10,000
            int offset = rnd.nextInt(Math.max(1, Math.min(total, 10000) - want));
            JSONArray ids = getJson(base + "&offset=" + offset + "&limit=" + want)
                    .optJSONArray("objectIDs");
            if (ids == null) return Collections.emptyList();
            List<Future<JSONObject>> objs = new ArrayList<>();
            for (int i = 0; i < ids.length(); i++) {
                String u = "https://collectionapi.metmuseum.org/public/collection/v1/objects/"
                        + ids.getLong(i);
                objs.add(io.submit(() -> {
                    // The Met's firewall (Imperva) answers bursts with 403 for a while
                    MET_GATE.acquire();
                    try { return getJson(u); } finally { MET_GATE.release(); }
                }));
            }
            List<Artwork> out = new ArrayList<>();
            Exception failed = null;
            int ok = 0;
            for (Future<JSONObject> f : objs) {
                if (out.size() >= n) { f.cancel(true); continue; }
                JSONObject o;
                try { o = f.get(); ok++; } catch (Exception e) { failed = e; continue; }
                Artwork a = metArtwork(o);
                if (a != null) out.add(a);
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
                Artwork a = cmaArtwork(data.getJSONObject(i));
                if (a != null) out.add(a);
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
                    + "place_of_origin,medium_display,image_id,thumbnail");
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
                        aicImage(a, img, 843),
                        "https://www.artic.edu/artworks/" + a.optLong("id"))
                        .withLarge(aicImage(a, img, 1686)));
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
                    + "place_of_origin,medium_display,image_id,copyright_notice,thumbnail");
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
                        aicImage(a, img, 843),
                        "https://www.artic.edu/artworks/" + a.optLong("id"),
                        rights.replace('\n', ' ')));
            }
            return out;
        }
    }

    /**
     * IIIF URL at {@code width} px, capped at the original's width: Chicago's image
     * server refuses upscaling (403 "Requests for scales in excess of 100% are not allowed").
     */
    private static String aicImage(JSONObject a, String imageId, int width) {
        JSONObject t = a.optJSONObject("thumbnail");
        int orig = t == null ? 0 : t.optInt("width");
        if (orig > 0 && orig < width) width = orig;
        return "https://www.artic.edu/iiif/2/" + imageId + "/full/" + width + ",/0/default.jpg";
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
                        euCreator(first(a, "dcCreator")), first(a, "year"), "", theme,
                        Artwork.join(" · ", "Europeana", provider), img, page)
                        .withLarge(first(a, "edmIsShownBy")));
            }
            return out;
        }
    }

    // ── Europeana, Creative Commons modern works (key) ──
    private final class EuropeanaModernSlot implements Slot {
        private final String what;

        EuropeanaModernSlot(String what) { this.what = what; }

        @Override public String source() { return "eum"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            String rights = "RIGHTS:(*creativecommons.org/licenses/by/* OR"
                    + " *creativecommons.org/licenses/by-sa/* OR"
                    + " *creativecommons.org/licenses/by-nc/* OR"
                    + " *creativecommons.org/licenses/by-nc-sa/*)";
            String url = "https://api.europeana.eu/record/v2/search.json?query=*&media=true"
                    + "&qf=TYPE:IMAGE&qf=" + URLEncoder.encode(rights, "UTF-8")
                    + "&qf=" + URLEncoder.encode("YEAR:[1945 TO 2100]", "UTF-8")
                    + "&qf=" + URLEncoder.encode("what:(" + what + ")", "UTF-8")
                    // BEIC's Paolo Monti photo archive is indexed under these object
                    // types too (photos labelled "drawing"): left out here
                    + "&qf=" + URLEncoder.encode(
                            "-DATA_PROVIDER:\"European Library of Information and Culture\"", "UTF-8")
                    + "&profile=minimal&rows=" + (n * 2)
                    + "&sort=random_" + rnd.nextInt(1_000_000) + "+asc"
                    + "&wskey=" + URLEncoder.encode(europeanaKey, "UTF-8");
            JSONArray items = getJson(url).optJSONArray("items");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; items != null && i < items.length() && out.size() < n; i++) {
                JSONObject a = items.getJSONObject(i);
                String img = first(a, "edmPreview");
                String licence = ccName(first(a, "rights"));
                if (img.isEmpty() || licence.isEmpty()) continue;
                String page = a.optString("guid");
                int q = page.indexOf('?');
                if (q > 0) page = page.substring(0, q);
                String creator = euCreator(first(a, "dcCreator"));
                out.add(new Artwork("eum:" + a.optString("id"), first(a, "title"), creator,
                        first(a, "year"), "", what,
                        Artwork.join(" · ", "Europeana", first(a, "dataProvider")), img, page,
                        licence).withLarge(first(a, "edmIsShownBy")));
            }
            return out;
        }
    }

    /** Europeana creator, "" when it's an authority URI instead of a name. */
    private static String euCreator(String c) {
        return c.startsWith("http") ? "" : c;
    }

    /** "http://creativecommons.org/licenses/by-nc-sa/4.0/" → "CC BY-NC-SA 4.0"; "" otherwise. */
    static String ccName(String url) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("creativecommons\\.org/licenses/([a-z-]+)/([0-9.]+)").matcher(url);
        return m.find() ? "CC " + m.group(1).toUpperCase(java.util.Locale.ROOT) + " " + m.group(2) : "";
    }

    // ── Wikimedia Commons featured pictures ──
    private final class CommonsSlot implements Slot {
        private final String src, search, label, credit;
        private int total = -1;

        /** {@code search}: CirrusSearch terms (bitmap files only is added). */
        CommonsSlot(String search, String label, String credit) {
            this("wmc", search, label, credit);
        }

        /** Same, counted as source {@code src} (BHL plates are files on Commons too). */
        CommonsSlot(String src, String search, String label, String credit) {
            this.src = src;
            this.search = search;
            this.label = label;
            this.credit = credit;
        }

        @Override public String source() { return src; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            String api = "https://commons.wikimedia.org/w/api.php?format=json&formatversion=2"
                    + "&action=query";
            String q = URLEncoder.encode("filetype:bitmap " + search, "UTF-8");
            if (total < 0) {
                total = getJson(api + "&list=search&srnamespace=6&srlimit=1&srinfo=totalhits"
                        + "&srsearch=" + q).getJSONObject("query").getJSONObject("searchinfo")
                        .optInt("totalhits", 0);
            }
            if (total == 0) return Collections.emptyList();
            int want = n * 2;
            int offset = rnd.nextInt(Math.max(1, Math.min(total, 10000) - want));
            JSONObject res = getJson(api + "&generator=search&gsrnamespace=6&gsrlimit=" + want
                    + "&gsroffset=" + offset + "&gsrsearch=" + q
                    + "&prop=imageinfo&iiprop=url|extmetadata|size&iiurlwidth=800"
                    + "&iiextmetadatafilter=Artist|LicenseShortName|DateTimeOriginal|ObjectName");
            JSONObject query = res.optJSONObject("query");
            JSONArray pages = query == null ? null : query.optJSONArray("pages");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; pages != null && i < pages.length() && out.size() < n; i++) {
                JSONObject pg = pages.getJSONObject(i);
                JSONArray iis = pg.optJSONArray("imageinfo");
                if (iis == null || iis.length() == 0) continue;
                JSONObject ii = iis.getJSONObject(0);
                JSONObject m = ii.optJSONObject("extmetadata");
                String licence = meta(m, "LicenseShortName");
                if (!licence.startsWith("CC") && !licence.startsWith("Public domain")) continue;
                String thumb = noQuery(str(ii, "thumburl"));
                if (!thumb.contains("/960px-")) continue;   // too small for a card
                String large = ii.optInt("width") >= 1920
                        ? thumb.replace("/960px-", "/1920px-") : noQuery(str(ii, "url"));
                String title = meta(m, "ObjectName");
                if (title.isEmpty()) {
                    title = pg.optString("title").replaceFirst("^File:", "")
                            .replaceFirst("\\.[A-Za-z]+$", "");
                }
                // BHL uploads: "Book (Pl. 12) (6194928409)" / "… BHL21587146" → "Book (Pl. 12)"
                title = title.replaceAll("\\s*\\(\\d{8,}\\)|\\s+BHL\\d+|\\s*\\(cropped\\)", "").trim();
                String date = commonsDate(meta(m, "DateTimeOriginal"));
                out.add(new Artwork(src + ":" + pg.optLong("pageid"), title, meta(m, "Artist"),
                        date, "", label, credit, thumb,
                        noQuery(str(ii, "descriptionurl")),
                        licence.startsWith("Public domain") ? "public domain" : licence)
                        .withLarge(large));
            }
            return out;
        }
    }

    // ── National Gallery of Art, Washington (lists in res/raw, steps/nga-index.py) ──
    private final class NgaSlot implements Slot {
        private final int raw;
        private final String kind;

        NgaSlot(int raw, String kind) { this.raw = raw; this.kind = kind; }

        @Override public String source() { return "nga"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException {
            // line 1: the count, then one work per line (objectid, image uuid, width,
            // height, title, attribution, date, medium); n random lines in one pass
            try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.util.zip.GZIPInputStream(appContext.getResources().openRawResource(raw)),
                    StandardCharsets.UTF_8))) {
                int count = Integer.parseInt(r.readLine().trim());
                java.util.TreeSet<Integer> pick = new java.util.TreeSet<>();
                while (pick.size() < Math.min(n, count)) pick.add(rnd.nextInt(count));
                List<Artwork> out = new ArrayList<>();
                int i = 0;
                for (String line; (line = r.readLine()) != null && !pick.isEmpty(); i++) {
                    if (i != pick.first()) continue;
                    pick.pollFirst();
                    String[] f = line.split("\t", -1);
                    if (f.length < 8) continue;
                    String iiif = "https://api.nga.gov/iiif/" + f[1];
                    int big = Math.max(Integer.parseInt(f[2]), Integer.parseInt(f[3]));
                    out.add(new Artwork("nga:" + f[0], f[4], f[5], f[6], kind, f[7],
                            "National Gallery of Art, Washington",
                            iiif + "/full/!800,800/0/default.jpg",
                            "https://www.nga.gov/artworks/" + f[0])
                            .withLarge(iiif + (big >= 1920 ? "/full/!1920,1920" : "/full/max")
                                    + "/0/default.jpg"));
                }
                Collections.shuffle(out, rnd);
                return out;
            }
        }
    }

    // ── Wikidata: works in a museum collection with a Commons image ──
    private static final String WDQS = "https://query.wikidata.org/sparql?format=json&query=";
    private static final String SPARQL_JSON = "application/sparql-results+json";

    private final class WikidataSlot implements Slot {
        private final String collection, museum;
        private final boolean paintingsOnly;
        private final int count;

        /**
         * {@code count}: works found on 2026-11-25 — counted once by hand instead of a
         * COUNT query per slot, because the query service rate-limits hard at times
         * (2026-11-25: "1 req / min" during an outage). Offsets stay below 90 % of it,
         * so a shrinking collection still answers.
         */
        WikidataSlot(String collection, String museum, boolean paintingsOnly, int count) {
            this.collection = collection;
            this.museum = museum;
            this.paintingsOnly = paintingsOnly;
            this.count = count;
        }

        @Override public String source() { return "wd"; }

        private String where() {
            return (paintingsOnly ? "?item wdt:P31 wd:Q3305213. " : "")
                    + "?item wdt:P195 wd:" + collection + "; wdt:P18 ?image. ";
        }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            int want = n * 2;   // some images are too small or not freely licensed
            int offset = rnd.nextInt(Math.max(1, count * 9 / 10 - want));
            // one row per item (SAMPLE: an item may have several images/creators/dates)
            JSONArray rows = sparql("SELECT ?item (SAMPLE(?image) AS ?img) (SAMPLE(?itemLabel) AS ?title)"
                    + " (SAMPLE(?creatorLabel) AS ?artist) (SAMPLE(?date) AS ?made) WHERE {"
                    + " { SELECT ?item ?image WHERE { " + where() + "} LIMIT " + want
                    + " OFFSET " + offset + " }"
                    + " OPTIONAL { ?item wdt:P170 ?creator. }"
                    + " OPTIONAL { ?item wdt:P571 ?date. }"
                    + " SERVICE wikibase:label { bd:serviceParam wikibase:language"
                    + " \"en,mul,sv,pl,fr,es,de,nl,it,ru\". ?item rdfs:label ?itemLabel."
                    + " ?creator rdfs:label ?creatorLabel. } } GROUP BY ?item");
            Map<String, JSONObject> byFile = new HashMap<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.getJSONObject(i);
                String img = val(r, "img");
                int slash = img.lastIndexOf('/');
                if (slash < 0) continue;
                byFile.put("File:" + java.net.URLDecoder.decode(img.substring(slash + 1), "UTF-8")
                        .replace('_', ' '), r);
            }
            Map<String, JSONObject> info = commonsInfo(new ArrayList<>(byFile.keySet()));
            List<Artwork> out = new ArrayList<>();
            for (Map.Entry<String, JSONObject> e : byFile.entrySet()) {
                if (out.size() >= n) break;
                JSONObject ii = info.get(e.getKey());
                if (ii == null) continue;
                String licence = meta(ii.optJSONObject("extmetadata"), "LicenseShortName");
                if (!licence.startsWith("CC") && !licence.startsWith("Public domain")) continue;
                String thumb = noQuery(str(ii, "thumburl"));
                if (!thumb.contains("/960px-")) continue;   // too small for a card
                JSONObject r = e.getValue();
                String item = val(r, "item");
                String qid = item.substring(item.lastIndexOf('/') + 1);
                String title = val(r, "title");
                if (title.equals(qid)) title = "";   // no label in any of our languages
                String artist = val(r, "artist");
                if (artist.matches("Q\\d+|.*\\bwell-known\\b.*")) artist = "";
                String made = val(r, "made");
                String year = made.matches("^-?\\d{4}-.*") ? made.substring(0, made.indexOf('-', 1)) : "";
                if (year.startsWith("-")) year = year.substring(1) + " BC";
                out.add(new Artwork("wd:" + qid, title, artist, year.replaceFirst("^0+", ""), "",
                        "", museum + " · via Wikidata", thumb,
                        "https://www.wikidata.org/wiki/" + qid,
                        licence.startsWith("Public domain") ? "public domain" : licence)
                        .withLarge(ii.optInt("width") >= 1920
                                ? thumb.replace("/960px-", "/1920px-") : noQuery(str(ii, "url"))));
            }
            return out;
        }
    }

    private static JSONArray sparql(String q) throws IOException, JSONException {
        return getJson(WDQS + URLEncoder.encode(q, "UTF-8"), SPARQL_JSON)
                .getJSONObject("results").getJSONArray("bindings");
    }

    /** A SPARQL result cell's value, "" if unbound. */
    private static String val(JSONObject row, String k) {
        JSONObject v = row.optJSONObject(k);
        return v == null ? "" : v.optString("value");
    }

    /**
     * Commons imageinfo (960 px thumbnail, size, licence) for up to 50 file titles,
     * keyed by the title as asked (Commons normalises titles; its mapping is applied).
     */
    private static Map<String, JSONObject> commonsInfo(List<String> titles)
            throws IOException, JSONException {
        Map<String, JSONObject> out = new HashMap<>();
        if (titles.isEmpty()) return out;
        StringBuilder t = new StringBuilder();
        for (String s : titles) t.append(t.length() == 0 ? "" : "|").append(s);
        JSONObject q = getJson("https://commons.wikimedia.org/w/api.php?format=json"
                + "&formatversion=2&action=query&prop=imageinfo&iiprop=url|extmetadata|size"
                + "&iiurlwidth=960&iiextmetadatafilter=LicenseShortName&titles="
                + URLEncoder.encode(t.toString(), "UTF-8")).optJSONObject("query");
        if (q == null) return out;
        Map<String, String> asked = new HashMap<>();   // normalised title → asked title
        for (String s : titles) asked.put(s, s);
        JSONArray norm = q.optJSONArray("normalized");
        for (int i = 0; norm != null && i < norm.length(); i++) {
            JSONObject m = norm.getJSONObject(i);
            asked.put(m.optString("to"), m.optString("from"));
        }
        JSONArray pages = q.optJSONArray("pages");
        for (int i = 0; pages != null && i < pages.length(); i++) {
            JSONObject pg = pages.getJSONObject(i);
            JSONArray iis = pg.optJSONArray("imageinfo");
            String a = asked.get(pg.optString("title"));
            if (iis != null && iis.length() > 0 && a != null) out.put(a, iis.getJSONObject(0));
        }
        return out;
    }

    // ── Library of Congress, Prints & Photographs ──
    private final class LocSlot implements Slot {
        private final String collection, label;
        private int total = -1;

        LocSlot(String collection, String label) {
            this.collection = collection;
            this.label = label;
        }

        @Override public String source() { return "loc"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            String base = "https://www.loc.gov/collections/" + collection + "/?fo=json";
            int per = n * 2;   // each item's rights are checked; a few fail
            if (total < 0) {
                total = getJson(base + "&c=1&at=pagination").getJSONObject("pagination")
                        .optInt("of", 0);
            }
            if (total == 0) return Collections.emptyList();
            int page = 1 + rnd.nextInt(Math.max(1, total / per));
            JSONArray res = getJson(base + "&c=" + per + "&sp=" + page + "&at=results")
                    .optJSONArray("results");
            List<Future<JSONObject>> items = new ArrayList<>();
            for (int i = 0; res != null && i < res.length(); i++) {
                JSONObject r = res.getJSONObject(i);
                if (r.optBoolean("access_restricted") || r.optJSONArray("image_url") == null) continue;
                String id = str(r, "id").replaceFirst("^http:", "https:");
                if (!id.contains("/item/")) continue;
                items.add(io.submit(() -> getJson(id + "?fo=json&at=item").optJSONObject("item")));
            }
            List<Artwork> out = new ArrayList<>();
            Exception failed = null;
            int ok = 0;
            for (Future<JSONObject> f : items) {
                if (out.size() >= n) { f.cancel(true); continue; }
                JSONObject it;
                try { it = f.get(); ok++; } catch (Exception e) { failed = e; continue; }
                if (it == null) continue;
                // only items the Library marks free to use
                String rights = it.optJSONArray("rights_advisory") != null
                        ? first(it, "rights_advisory") : str(it, "rights_advisory");
                if (!Artwork.plain(rights).toLowerCase(java.util.Locale.ROOT)
                        .startsWith("no known restrictions")) continue;
                JSONArray urls = it.optJSONArray("image_url");
                if (urls == null || urls.length() == 0) continue;
                // .../storage-services/service/pnp/ppmsca/00200/00286v.jpg#h=… → IIIF id
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/storage-services/(service/pnp/[^#?]+?)(?:_\\d+px)?\\.jpg")
                        .matcher(urls.optString(urls.length() - 1));
                if (!m.find()) continue;
                String iiif = "https://tile.loc.gov/image-services/iiif/"
                        + m.group(1).replace('/', ':');
                String title = str(it, "title").replaceAll("^\\[|\\]$", "");
                JSONArray who = it.optJSONArray("contributor_names");
                String artist = who != null && who.length() > 0 ? who.optString(0) : "";
                if (artist.matches("(?i).*(detroit publishing|photoglob|sponsor|publisher).*")) artist = "";
                String date = str(it, "date");
                if (date.matches("\\d{4}-01-01")) date = date.substring(0, 4);
                String itemUrl = str(it, "id").replaceFirst("^http:", "https:");
                out.add(new Artwork("loc:" + itemUrl.replaceAll(".*/item/([^/]+)/?$", "$1"), title, artist, date, label,
                        first(it, "medium"), "Library of Congress",
                        iiif + "/full/!800,800/0/default.jpg", itemUrl)
                        .withLarge(iiif + "/full/!1920,1920/0/default.jpg"));
            }
            if (ok == 0 && failed != null) throw new IOException("all item requests failed", failed);
            return out;
        }
    }

    /** "2007-10-15 10:00" / "Taken on 15 October 2007" / "circa 1990" → "2007-10-15" / "2007" / "1990". */
    static String commonsDate(String d) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\b(\\d{4}-\\d{2}-\\d{2})\\b").matcher(d);
        if (m.find()) return m.group(1);
        m = java.util.regex.Pattern.compile("\\b(1[5-9]\\d{2}|20\\d{2})\\b").matcher(d);
        return m.find() ? m.group(1) : "";
    }

    /** extmetadata value as plain text (it may carry HTML links), "" if absent. */
    private static String meta(JSONObject m, String k) {
        JSONObject v = m == null ? null : m.optJSONObject(k);
        return v == null ? "" : Artwork.plain(str(v, "value")).replace('\n', ' ');
    }

    /** URL without its query (Commons appends utm tracking parameters). */
    private static String noQuery(String u) {
        int q = u.indexOf('?');
        return q > 0 ? u.substring(0, q) : u;
    }

    // ── iNaturalist ──
    private final class INatSlot implements Slot {
        private long maxId = -1;

        @Override public String source() { return "inat"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            // research grade = identification confirmed by the community; popular = faved
            // or commented, which favours good photos. order_by=random is ignored (same
            // answer every time, 2026-11-22) and pages only reach the newest 10,000 →
            // the observations just below a random id, anywhere in the archive
            String base = "https://api.inaturalist.org/v1/observations?quality_grade=research"
                    + "&photos=true&popular=true&order_by=id&order=desc"
                    + "&photo_license=cc0,cc-by,cc-by-sa,cc-by-nc,cc-by-nc-sa";
            if (maxId < 0) {
                JSONArray newest = getJson(base + "&per_page=1").optJSONArray("results");
                maxId = newest != null && newest.length() > 0
                        ? newest.getJSONObject(0).optLong("id") : 0;
            }
            if (maxId <= 1000) return Collections.emptyList();
            long below = 1000 + (long) (rnd.nextDouble() * (maxId - 1000));
            String url = base + "&per_page=" + (n * 3) + "&id_below=" + below;
            JSONArray results = getJson(url).optJSONArray("results");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; results != null && i < results.length() && out.size() < n; i++) {
                JSONObject o = results.getJSONObject(i);
                JSONArray photos = o.optJSONArray("photos");
                if (photos == null || photos.length() == 0) continue;
                JSONObject ph = photos.getJSONObject(0);
                String code = str(ph, "license_code");
                String img = str(ph, "url");
                if (code.isEmpty() || !img.contains("/square.")) continue;   // photo-level licence
                JSONObject dim = ph.optJSONObject("original_dimensions");
                if (dim != null && Math.max(dim.optInt("width"), dim.optInt("height")) < 1200) {
                    continue;   // small originals: video stills, heavy crops
                }
                JSONObject taxon = o.optJSONObject("taxon");
                String common = taxon == null ? "" : str(taxon, "preferred_common_name");
                String sci = taxon == null ? "" : str(taxon, "name");
                JSONObject user = o.optJSONObject("user");
                String who = user == null ? "" : str(user, "name");
                if (who.isEmpty() && user != null) who = str(user, "login");
                String licence = "cc0".equals(code) ? "public domain"
                        : "CC " + code.substring(3).toUpperCase(java.util.Locale.ROOT);
                out.add(new Artwork("inat:" + o.optLong("id"),
                        common.isEmpty() ? sci : common, who, str(o, "observed_on"),
                        str(o, "place_guess"), common.isEmpty() ? "" : sci, "iNaturalist",
                        img.replace("/square.", "/large."), str(o, "uri"), licence)
                        .withLarge(img.replace("/square.", "/original.")));
            }
            return out;
        }
    }

    // ── Smithsonian Open Access (key) ──
    private final class SmithsonianSlot implements Slot {
        private final String unit;
        private int total = -1;

        SmithsonianSlot(String unit) { this.unit = unit; }

        @Override public String source() { return "si"; }

        @Override
        public List<Artwork> fetch(int n, Random rnd) throws IOException, JSONException {
            String q = "unit_code:" + unit + " AND online_media_type:Images AND media_usage:CC0";
            String base = "https://api.si.edu/openaccess/api/v1.0/search?q="
                    + URLEncoder.encode(q, "UTF-8")
                    + "&api_key=" + URLEncoder.encode(smithsonianKey, "UTF-8");
            if (total < 0) {
                total = getJson(base + "&rows=0").getJSONObject("response").optInt("rowCount", 0);
            }
            if (total == 0) return Collections.emptyList();
            int want = n * 2;   // some records carry no usable image
            int start = rnd.nextInt(Math.max(1, total - want));
            JSONArray rows = getJson(base + "&rows=" + want + "&start=" + start)
                    .getJSONObject("response").optJSONArray("rows");
            List<Artwork> out = new ArrayList<>();
            for (int i = 0; rows != null && i < rows.length() && out.size() < n; i++) {
                Artwork a = siArtwork(rows.getJSONObject(i));
                if (a != null) out.add(a);
            }
            return out;
        }
    }

    // ── per-record parsing shared by the feed and keyword search ──
    static Artwork metArtwork(JSONObject o) {
        String img = o.optString("primaryImageSmall");
        if (!o.optBoolean("isPublicDomain") || img.isEmpty()) return null;
        return new Artwork("met:" + o.optLong("objectID"), o.optString("title"),
                o.optString("artistDisplayName"), o.optString("objectDate"),
                Artwork.join(" · ", o.optString("culture"), o.optString("department")),
                o.optString("medium"), "The Metropolitan Museum of Art",
                img, o.optString("objectURL")).withLarge(o.optString("primaryImage"));
    }

    static Artwork cmaArtwork(JSONObject a) throws JSONException {
        JSONObject images = a.optJSONObject("images");
        JSONObject web = images == null ? null : images.optJSONObject("web");
        if (web == null || web.optString("url").isEmpty()) return null;
        JSONArray creators = a.optJSONArray("creators");
        String artist = creators != null && creators.length() > 0
                ? creators.getJSONObject(0).optString("description") : "";
        JSONArray culture = a.optJSONArray("culture");
        String origin = culture != null && culture.length() > 0 ? culture.optString(0) : a.optString("department");
        JSONObject print = images.optJSONObject("print");
        return new Artwork("cma:" + a.optLong("id"), a.optString("title"), artist,
                a.optString("creation_date"), origin, a.optString("technique"),
                "Cleveland Museum of Art", web.optString("url"), a.optString("url"))
                .withLarge(print == null ? null : print.optString("url"));
    }

    static Artwork siArtwork(JSONObject row) throws JSONException {
        JSONObject c = row.optJSONObject("content");
        JSONObject dn = c == null ? null : c.optJSONObject("descriptiveNonRepeating");
        if (dn == null) return null;
        String img = siImage(dn);
        if (img.isEmpty()) return null;
        JSONObject ft = c.optJSONObject("freetext");
        String artist = siText(ft, "name", null);
        int born = artist.indexOf(", born ");   // "Name, born Place 1857-died …"
        if (born > 0) artist = artist.substring(0, born);
        // Cooper Hewitt "Name, French, 1728–1808", Hirshhorn "Name, American, b. Florence" → "Name"
        artist = artist.replaceFirst(
                ",\\s+[^,]*,\\s*(ca\\.\\s*\\d{4}|\\d{4}|b\\.\\s|born\\s|active\\s|died\\s).*$", "");
        String date = siText(ft, "date", "Date");
        if (date.isEmpty()) date = siText(ft, "date", null);
        return new Artwork("si:" + row.optString("id"), str(row, "title"), artist,
                date, siText(ft, "setName", "Department"), siText(ft, "physicalDescription", "Medium"),
                Artwork.join(" · ", siText(ft, "dataSource", null), "Smithsonian"),
                img + "&max=800", str(dn, "record_link")).withLarge(img + "&max=2400");
    }

    // ── keyword search (the feed's search box) ──
    /**
     * Works matching {@code query} in the museums' own catalogues (their keyword search),
     * a few per source, public-domain filters as in the feed, interleaved by source.
     * Sources run in parallel; one that fails or times out is just left out.
     */
    List<Artwork> keywordSearch(String query, int per) {
        List<java.util.concurrent.Callable<List<Artwork>>> jobs = new ArrayList<>();
        jobs.add(() -> metSearch(query, per));
        jobs.add(() -> cmaSearch(query, per));
        jobs.add(() -> aicSearch(query, per));
        if (!smithsonianKey.isEmpty()) jobs.add(() -> siSearch(query, per));
        if (!europeanaKey.isEmpty()) jobs.add(() -> euSearch(query, per));
        List<Future<List<Artwork>>> fs = new ArrayList<>();
        for (java.util.concurrent.Callable<List<Artwork>> j : jobs) fs.add(slotPool.submit(j));
        List<List<Artwork>> got = new ArrayList<>();
        for (Future<List<Artwork>> f : fs) {
            try {
                got.add(f.get(25, java.util.concurrent.TimeUnit.SECONDS));
            } catch (Exception e) {
                Log.w(TAG, "keyword search: " + e);
                f.cancel(true);
            }
        }
        List<Artwork> out = new ArrayList<>();
        for (int i = 0; i < per; i++) for (List<Artwork> l : got) if (i < l.size()) out.add(l.get(i));
        return out;
    }

    private List<Artwork> metSearch(String q, int n) throws IOException, JSONException {
        JSONArray ids = getJson("https://collectionapi.metmuseum.org/public/collection/v1.1/search"
                + "?hasImages=true&isPublicDomain=true&limit=" + (n * 2)
                + "&q=" + URLEncoder.encode(q, "UTF-8")).optJSONArray("objectIDs");
        List<Artwork> out = new ArrayList<>();
        for (int i = 0; ids != null && i < ids.length() && out.size() < n; i++) {
            try {
                MET_GATE.acquire();
                try {
                    Artwork a = metArtwork(getJson(
                            "https://collectionapi.metmuseum.org/public/collection/v1/objects/" + ids.getLong(i)));
                    if (a != null) out.add(a);
                } finally {
                    MET_GATE.release();
                }
            } catch (InterruptedException e) {
                break;
            } catch (IOException e) {
                // one object missing: next
            }
        }
        return out;
    }

    private List<Artwork> cmaSearch(String q, int n) throws IOException, JSONException {
        JSONArray data = getJson("https://openaccess-api.clevelandart.org/api/artworks/?cc0=1&has_image=1"
                + "&limit=" + n + "&q=" + URLEncoder.encode(q, "UTF-8")).optJSONArray("data");
        List<Artwork> out = new ArrayList<>();
        for (int i = 0; data != null && i < data.length(); i++) {
            Artwork a = cmaArtwork(data.getJSONObject(i));
            if (a != null) out.add(a);
        }
        return out;
    }

    private List<Artwork> aicSearch(String q, int n) throws IOException, JSONException {
        JSONObject params = new JSONObject().put("q", q).put("query", new JSONObject().put("bool",
                new JSONObject().put("must", new JSONArray().put(term("is_public_domain", true))
                        .put(new JSONObject().put("exists", new JSONObject().put("field", "image_id"))))));
        JSONArray data = getJson("https://api.artic.edu/api/v1/artworks/search?limit=" + n
                + "&fields=id,title,artist_display,date_display,place_of_origin,medium_display,"
                + "image_id,thumbnail&params=" + URLEncoder.encode(params.toString(), "UTF-8"))
                .getJSONArray("data");
        List<Artwork> out = new ArrayList<>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject a = data.getJSONObject(i);
            String img = str(a, "image_id");
            if (img.isEmpty()) continue;
            out.add(new Artwork("aic:" + a.optLong("id"), a.optString("title"),
                    a.optString("artist_display").split("\n")[0], str(a, "date_display"),
                    str(a, "place_of_origin"), str(a, "medium_display"), "Art Institute of Chicago",
                    aicImage(a, img, 843), "https://www.artic.edu/artworks/" + a.optLong("id"))
                    .withLarge(aicImage(a, img, 1686)));
        }
        return out;
    }

    private List<Artwork> siSearch(String q, int n) throws IOException, JSONException {
        String query = "(" + q + ") AND online_media_type:Images AND media_usage:CC0"
                + " AND unit_code:(SAAM OR NPG OR NMAA OR CHNDM OR NMAAHC OR HMSG)";
        JSONArray rows = getJson("https://api.si.edu/openaccess/api/v1.0/search?rows=" + (n * 2)
                + "&q=" + URLEncoder.encode(query, "UTF-8")
                + "&api_key=" + URLEncoder.encode(smithsonianKey, "UTF-8"))
                .getJSONObject("response").optJSONArray("rows");
        List<Artwork> out = new ArrayList<>();
        for (int i = 0; rows != null && i < rows.length() && out.size() < n; i++) {
            Artwork a = siArtwork(rows.getJSONObject(i));
            if (a != null) out.add(a);
        }
        return out;
    }

    private List<Artwork> euSearch(String q, int n) throws IOException, JSONException {
        JSONArray items = getJson("https://api.europeana.eu/record/v2/search.json?media=true"
                + "&qf=TYPE:IMAGE&qf=RIGHTS:*publicdomain*&profile=minimal&rows=" + n
                + "&query=" + URLEncoder.encode(q, "UTF-8")
                + "&wskey=" + URLEncoder.encode(europeanaKey, "UTF-8")).optJSONArray("items");
        List<Artwork> out = new ArrayList<>();
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject a = items.getJSONObject(i);
            String img = first(a, "edmPreview");
            if (img.isEmpty()) continue;
            String page = a.optString("guid");
            int qm = page.indexOf('?');
            if (qm > 0) page = page.substring(0, qm);
            out.add(new Artwork("eu:" + a.optString("id"), first(a, "title"),
                    euCreator(first(a, "dcCreator")), first(a, "year"), "", "",
                    Artwork.join(" · ", "Europeana", first(a, "dataProvider")), img, page)
                    .withLarge(first(a, "edmIsShownBy")));
        }
        return out;
    }

    /** First CC0 still image's delivery URL (takes &max=), "" if none. */
    private static String siImage(JSONObject dn) throws JSONException {
        JSONObject om = dn.optJSONObject("online_media");
        JSONArray media = om == null ? null : om.optJSONArray("media");
        for (int i = 0; media != null && i < media.length(); i++) {
            JSONObject m = media.getJSONObject(i);
            JSONObject usage = m.optJSONObject("usage");
            if (!"Images".equals(m.optString("type")) || usage == null
                    || !"CC0".equals(usage.optString("access"))) continue;
            String u = str(m, "content");
            if (u.startsWith("https://ids.si.edu/ids/deliveryService?id=")) return u;
        }
        return "";
    }

    /** First freetext entry of a group (optionally with that label), "" if none. */
    private static String siText(JSONObject ft, String group, String label) {
        JSONArray a = ft == null ? null : ft.optJSONArray(group);
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject e = a.optJSONObject(i);
            if (e != null && (label == null || label.equals(e.optString("label")))) {
                return str(e, "content");
            }
        }
        return "";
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
        // SMK's image servers take up to ~27 s for an uncached rendition (2026-11-22)
        c.setReadTimeout(c.getURL().getHost().endsWith("smk.dk") ? 45000 : 20000);
        c.setRequestProperty("User-Agent", USER_AGENT);
        // the Art Institute asks API clients for this header; since 2026-11 Cloudflare
        // challenges api.artic.edu and its IIIF images (403 "Just a moment…") without it
        if (c.getURL().getHost().endsWith("artic.edu")) {
            c.setRequestProperty("AIC-User-Agent", USER_AGENT);
        }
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

    /** URL for logs without API keys. */
    private static String redact(String url) {
        return url.replaceAll("(wskey|apikey|api_key)=[^&]*", "$1=…");
    }
}
