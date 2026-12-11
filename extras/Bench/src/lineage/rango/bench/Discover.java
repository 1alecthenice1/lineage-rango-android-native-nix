package lineage.rango.bench;

import android.content.Context;
import android.net.Uri;
import android.text.Html;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Source discovery: sites you keep saving or opening from (mostly found through Hacker News,
 * Lobsters and forums) that Bench doesn't read yet. For the top ones it looks for the site's own
 * feed (<link rel="alternate" type="application/rss+xml|atom+xml">) and checks that it parses.
 * Nothing is added without the reader's yes (BenchActivity → Suggested sources).
 */
final class Discover {
    static final class Suggestion {
        final String name, url, host;
        final int score;
        Suggestion(String name, String url, String host, int score) { this.name = name; this.url = url; this.host = host; this.score = score; }
    }

    /** not blogs: aggregators, code hosts, video, social */
    private static final Set<String> SKIP = new HashSet<>(java.util.Arrays.asList(
        "news.ycombinator.com", "lobste.rs", "reddit.com", "old.reddit.com", "github.com", "gitlab.com", "arxiv.org",
        "youtube.com", "youtu.be", "twitter.com", "x.com", "mastodon.social", "bsky.app", "linkedin.com",
        "medium.com", "docs.google.com", "drive.google.com", "en.wikipedia.org", "web.archive.org", "archive.org",
        "codeberg.org", "sr.ht", "fosdem.org", "video.fosdem.org", "media.ccc.de", "nytimes.com", "bloomberg.com"));
    private static final Pattern FEED = Pattern.compile(
        "<link[^>]+type=[\"']application/(?:rss|atom)\\+xml[\"'][^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HREF = Pattern.compile("href=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE = Pattern.compile("<title[^>]*>([^<]{1,120})", Pattern.CASE_INSENSITIVE);

    private Discover() { }

    private static String host(String url) {
        String h = Uri.parse(url).getHost();
        return h == null ? "" : h.toLowerCase(java.util.Locale.ROOT).replaceFirst("^www\\.", "");
    }

    static List<Suggestion> suggest(Context c, int max) {
        Store st = Store.get(c);
        Set<String> known = new HashSet<>();
        for (Source s : Source.all(c)) known.add(host(s.url));
        Map<String, Integer> score = new HashMap<>();
        for (Item i : st.snapshot()) {
            int w = st.saved.contains(i.id) ? 2 : st.opened.contains(i.id) ? 1 : 0;
            if (w == 0) continue;
            String h = host(i.url);
            if (h.isEmpty() || known.contains(h) || SKIP.contains(h) || h.endsWith(".reddit.com")) continue;
            score.merge(h, w, Integer::sum);
        }
        List<Map.Entry<String, Integer>> hosts = new ArrayList<>(score.entrySet());
        hosts.sort((a, b) -> b.getValue() - a.getValue());
        List<Suggestion> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : hosts) {
            if (out.size() >= max || e.getValue() < 2) break;
            try {
                String base = "https://" + e.getKey() + "/";
                String html = Fetch.get(base);
                Matcher m = FEED.matcher(html);
                if (!m.find()) continue;
                Matcher h = HREF.matcher(m.group());
                if (!h.find()) continue;
                String feed = Uri.parse(base).buildUpon().build().toString();
                feed = new java.net.URL(new java.net.URL(base), Html.fromHtml(h.group(1), Html.FROM_HTML_MODE_LEGACY).toString()).toString();
                Matcher t = TITLE.matcher(html);
                String name = t.find() ? Html.fromHtml(t.group(1), Html.FROM_HTML_MODE_LEGACY).toString().trim() : e.getKey();
                if (name.length() > 40) name = e.getKey();
                if (Fetch.source(Source.user(name, feed)).isEmpty()) continue;    // must parse
                out.add(new Suggestion(name, feed, e.getKey(), e.getValue()));
            } catch (Exception ignored) { }
        }
        return out;
    }

    static void add(Context c, Suggestion s) {
        try {
            JSONArray a = new JSONArray(c.getSharedPreferences(BenchActivity.PREFS, 0).getString("userSources", "[]"));
            a.put(new JSONObject().put("name", s.name).put("url", s.url));
            c.getSharedPreferences(BenchActivity.PREFS, 0).edit().putString("userSources", a.toString()).apply();
        } catch (Exception ignored) { }
    }

    static void remove(Context c, Set<String> names) {
        try {
            JSONArray a = new JSONArray(c.getSharedPreferences(BenchActivity.PREFS, 0).getString("userSources", "[]")), keep = new JSONArray();
            for (int k = 0; k < a.length(); k++) if (!names.contains(a.getJSONObject(k).optString("name"))) keep.put(a.get(k));
            c.getSharedPreferences(BenchActivity.PREFS, 0).edit().putString("userSources", keep.toString()).apply();
        } catch (Exception ignored) { }
    }
}
