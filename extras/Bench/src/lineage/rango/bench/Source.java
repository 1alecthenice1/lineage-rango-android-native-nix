package lineage.rango.bench;

/**
 * A place Bench reads from. All public, no logins, checked by hand on 2026-12-05 (feed answers,
 * recent items). "broad" sources publish much more than the reader's subjects: their items are
 * kept only if they match a topic's keywords or (with the TPU) are close to a topic seed.
 */
final class Source {
    enum Type { FEED, ARXIV, HN, LOBSTERS, FOSDEM, REDDIT }

    final String name, url, kind, hints;
    final Type type;
    final boolean broad;
    final long everyMs;
    final int max;            // items read per fetch (big feeds are streamed and cut off)

    /** a source the reader added (Discover → Suggested sources): an ordinary feed, not filtered */
    static Source user(String name, String url) { return new Source(name, Type.FEED, "blog", url, "", false, 6, 30); }

    /** the build host's upstream-watch findings (upstream-watch.nix bench-feed), over the tailnet only */
    static final String UPSTREAMS = "Your upstreams";

    private Source(String name, Type type, String kind, String url, String hints, boolean broad, double everyHours, int max) {
        this.name = name; this.type = type; this.kind = kind; this.url = url; this.hints = hints;
        this.broad = broad; this.everyMs = (long) (everyHours * 3600_000L); this.max = max;
    }

    private static Source feed(String name, String url, String hints, boolean broad) {
        return new Source(name, Type.FEED, "blog", url, hints, broad, 3, 40);
    }

    static final String ARXIV_CATS = "cat:cs.AR+OR+cat:eess.SP+OR+cat:eess.SY+OR+cat:cs.DC+OR+cat:cs.NI+OR+cat:cs.ET+OR+cat:cs.OS+OR+cat:cs.PF+OR+cat:cs.CR";
    static final String HN_QUERIES = "embedded,firmware,microcontroller,FPGA,RISC-V,PLC,SCADA,SDR,radio,DSP,GPU,CPU,datacenter,kernel,IoT,silicon,semiconductor,networking,latency,reverse engineering,liquid cooling,data center power";

    static final Source[] ALL = {
        // ---- engineering blogs + magazines -------------------------------------------
        feed("Hackaday", "https://hackaday.com/blog/feed/", "", true),
        feed("LWN", "https://lwn.net/headlines/newrss", "infra", true),
        feed("Interrupt (Memfault)", "https://interrupt.memfault.com/feed.xml", "embedded", false),
        feed("Embedded.com", "https://www.embedded.com/feed/", "embedded", false),
        feed("Embedded Artistry", "https://embeddedartistry.com/feed/", "embedded", false),
        feed("Bootlin", "https://bootlin.com/feed/", "embedded", false),
        feed("Zephyr Project", "https://www.zephyrproject.org/feed/", "embedded,iot", false),
        feed("CNX Software", "https://www.cnx-software.com/feed/", "embedded", true),
        feed("Golioth", "https://blog.golioth.io/rss/", "iot", false),
        feed("Pete Warden", "https://petewarden.com/feed/", "embedded", false),
        feed("IEEE Spectrum", "https://spectrum.ieee.org/feeds/feed.rss", "", true),
        feed("Chips and Cheese", "https://chipsandcheese.com/feed", "silicon", false),
        feed("SemiAnalysis", "https://semianalysis.com/feed/", "silicon,infra", false),
        feed("SemiWiki", "https://semiwiki.com/feed/", "silicon", false),
        feed("EE Journal", "https://www.eejournal.com/feed/", "silicon,embedded", true),
        feed("Ken Shirriff", "https://www.righto.com/feeds/posts/default", "silicon", false),
        feed("bunnie's blog", "https://www.bunniestudios.com/blog/?feed=rss2", "silicon", false),
        feed("Phoronix", "https://www.phoronix.com/rss.php", "", true),
        feed("ServeTheHome", "https://www.servethehome.com/feed/", "infra", true),
        feed("The Next Platform", "https://www.nextplatform.com/feed/", "infra,silicon", false),
        feed("Cloudflare", "https://blog.cloudflare.com/rss/", "infra", true),
        feed("Meta Engineering", "https://engineering.fb.com/feed/", "infra", true),
        feed("Oxide Computer", "https://oxide.computer/blog/feed", "infra,silicon", false),
        feed("Jane Street Tech", "https://blog.janestreet.com/feed.xml", "infra", true),
        feed("Marc Brooker", "https://brooker.co.za/blog/rss.xml", "infra", false),
        feed("Dan Luu", "https://danluu.com/atom.xml", "infra", false),
        feed("Brendan Gregg", "https://www.brendangregg.com/blog/rss.xml", "infra", false),
        feed("RTL-SDR.com", "https://www.rtl-sdr.com/feed/", "rf", false),
        feed("Daniel Estévez", "https://destevez.net/feed/", "rf", false),
        feed("GNU Radio", "https://www.gnuradio.org/news/index.xml", "rf", false),
        feed("Industrial Cyber", "https://industrialcyber.co/feed/", "industrial", false),
        feed("SecurityWeek ICS/OT", "https://www.securityweek.com/category/ics-ot/feed/", "industrial", false),
        feed("RealPars", "https://www.realpars.com/blog/rss.xml", "industrial", false),
        // ---- critical facilities + the data center industry (build 33, checked 2026-12-11) ----
        feed("DatacenterDynamics", "https://www.datacenterdynamics.com/en/rss/", "facilities,infra", false),
        feed("Data Center Knowledge", "https://www.datacenterknowledge.com/rss.xml", "facilities,infra", false),
        feed("Data Center Frontier", "https://www.datacenterfrontier.com/__rss/website-scheduled-content.xml?input=%7B%22sectionAlias%22%3A%22home%22%7D", "facilities,infra", false),
        feed("DataCenterPost", "https://datacenterpost.com/feed/", "facilities", true),
        feed("Uptime Institute Journal", "https://journal.uptimeinstitute.com/feed/", "facilities", false),
        feed("Open Compute Project", "https://www.opencompute.org/rss", "facilities,infra", false),
        feed("EC&M", "https://www.ecmweb.com/__rss/website-scheduled-content.xml?input=%7B%22sectionAlias%22%3A%22home%22%7D", "facilities", false),
        feed("Consulting-Specifying Engineer", "https://www.csemag.com/feed/", "", true),
        feed("Schneider Electric blog", "https://blog.se.com/feed/", "", true),
        feed("POWER magazine", "https://www.powermag.com/feed/", "", true),
        feed("Utility Dive", "https://www.utilitydive.com/feeds/news/", "", true),
        // ---- research papers ----------------------------------------------------------
        new Source("arXiv", Type.ARXIV, "paper",
            "https://export.arxiv.org/api/query?search_query=" + ARXIV_CATS + "&sortBy=submittedDate&sortOrder=descending&max_results=120",
            "", true, 6, 120),
        // ---- expert discussion --------------------------------------------------------
        new Source("Hacker News", Type.HN, "discussion", "https://hn.algolia.com/api/v1/search_by_date", "", true, 2, 30),
        new Source("Lobsters", Type.LOBSTERS, "discussion",
            "https://lobste.rs/t/hardware,networking,distributed,performance,osdev,linux,security.json", "", true, 2, 25),
        new Source("PLCtalk forum", Type.FEED, "discussion", "https://www.plctalk.net/forums/forums/-/index.rss", "industrial", false, 3, 25),
        new Source("EEVblog forum", Type.FEED, "discussion", "https://www.eevblog.com/forum/index.php?action=.xml;type=rss;limit=30", "", true, 3, 30),
        new Source("r/embedded", Type.REDDIT, "discussion", "https://www.reddit.com/r/embedded/top/.rss?t=week", "embedded", false, 12, 25),
        new Source("r/PLC", Type.REDDIT, "discussion", "https://www.reddit.com/r/PLC/top/.rss?t=week", "industrial", false, 12, 25),
        new Source("r/RTLSDR", Type.REDDIT, "discussion", "https://www.reddit.com/r/RTLSDR/top/.rss?t=week", "rf", false, 12, 25),
        new Source("r/rfelectronics", Type.REDDIT, "discussion", "https://www.reddit.com/r/rfelectronics/top/.rss?t=week", "rf", false, 12, 25),
        new Source("r/FPGA", Type.REDDIT, "discussion", "https://www.reddit.com/r/FPGA/top/.rss?t=week", "silicon", false, 12, 25),
        // ---- conference talks ---------------------------------------------------------
        new Source("FOSDEM", Type.FOSDEM, "talk", "https://fosdem.org/%d/schedule/xml", "", false, 168, 400),
        new Source("media.ccc.de", Type.FEED, "talk", "https://media.ccc.de/podcast-hq.xml", "", true, 24, 120),
        // ---- your own projects (the build host's weekly upstream-watch, over the tailnet) ---------
        new Source(UPSTREAMS, Type.FEED, "blog", "http://100.64.0.1:8099/upstream.xml", "", false, 6, 60),
    };

    /** built-in + the reader's added sources */
    static java.util.List<Source> all(android.content.Context c) {
        java.util.List<Source> out = new java.util.ArrayList<>(java.util.Arrays.asList(ALL));
        try {
            org.json.JSONArray a = new org.json.JSONArray(c.getSharedPreferences(BenchActivity.PREFS, 0).getString("userSources", "[]"));
            for (int k = 0; k < a.length(); k++) {
                org.json.JSONObject o = a.getJSONObject(k);
                if (byName(o.optString("name")) == null) out.add(user(o.optString("name"), o.optString("url")));
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** FOSDEM tracks worth reading (the rest of FOSDEM is out of scope) */
    static final String[] FOSDEM_TRACKS = {
        "embedded", "software defined radio", "risc-v", "fpga", "open hardware", "kernel", "network",
        "hpc", "virtualization", "cloud infrastructure", "software performance", "ebpf", "energy",
        "robotics", "microkernel", "storage", "graphics", "security", "railways", "automotive"
    };

    static Source byName(String n) {
        for (Source s : ALL) if (s.name.equals(n)) return s;
        return null;
    }
}
