package lineage.rango.bench;

import android.text.Html;
import android.util.Log;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Network side: every source type, discussion comments, and article text for Claude. */
final class Fetch {
    private static final String TAG = "Bench";
    static final String USER_AGENT = "Bench/1.0 (LineageOS reading app)";
    private static final int MAX_BYTES = 6 << 20;

    private Fetch() { }

    // ---- HTTP ------------------------------------------------------------------------------
    static HttpURLConnection open(String url) throws IOException {
        // tailnet addresses (the build host's feeds) go through the phone's tailnet SOCKS proxy (build 20+)
        boolean tailnet = url.startsWith("http://100.");
        HttpURLConnection c = (HttpURLConnection) (tailnet
                ? new URL(url).openConnection(new java.net.Proxy(java.net.Proxy.Type.SOCKS, new java.net.InetSocketAddress("127.0.0.1", 1055)))
                : new URL(url).openConnection());
        c.setConnectTimeout(15_000);
        c.setReadTimeout(20_000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", USER_AGENT);
        c.setRequestProperty("Accept-Encoding", "gzip");
        int code = c.getResponseCode();
        if (code / 100 != 2) { c.disconnect(); throw new IOException("HTTP " + code + " " + url); }
        return c;
    }

    static InputStream stream(HttpURLConnection c) throws IOException {
        InputStream in = c.getInputStream();
        return "gzip".equalsIgnoreCase(c.getContentEncoding()) ? new java.util.zip.GZIPInputStream(in) : in;
    }

    static String get(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = stream(c)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int r; (r = in.read(buf)) > 0; ) {
                b.write(buf, 0, r);
                if (b.size() > MAX_BYTES) break;
            }
            return b.toString(StandardCharsets.UTF_8.name());
        } finally {
            c.disconnect();
        }
    }

    // ---- sources ---------------------------------------------------------------------------
    static List<Item> source(Source s) throws Exception {
        switch (s.type) {
            case HN: return hn(s);
            case LOBSTERS: return lobsters(s);
            case FOSDEM: return fosdem(s);
            default: return feed(s);
        }
    }

    /** RSS 2.0 / Atom (also arXiv's API and Reddit's feeds), streamed, at most s.max items */
    private static List<Item> feed(Source s) throws Exception {
        List<Item> out = new ArrayList<>();
        HttpURLConnection c = open(s.url);
        try (InputStream in = stream(c)) {
            XmlPullParser p = Xml.newPullParser();
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
            p.setInput(in, null);
            Item cur = null;
            String content = null, comments = null;
            for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT && out.size() < s.max; ev = p.next()) {
                if (ev == XmlPullParser.START_TAG) {
                    String n = p.getName();
                    if (n.equals("item") || n.equals("entry")) { cur = new Item(); content = null; comments = null; continue; }
                    if (cur == null) continue;
                    switch (n) {
                        case "title": cur.title = clean(p.nextText()); break;
                        case "link": {
                            String href = p.getAttributeValue(null, "href");
                            String rel = p.getAttributeValue(null, "rel");
                            if (href != null) {
                                if ((rel == null || rel.equals("alternate")) && cur.url.isEmpty()) cur.url = href;
                            } else {
                                String t = p.nextText().trim();
                                if (!t.isEmpty() && cur.url.isEmpty()) cur.url = t;
                            }
                            break;
                        }
                        case "id": { String t = p.nextText().trim(); if (cur.url.isEmpty() && t.startsWith("http")) cur.url = t; break; }
                        case "description": case "summary": case "media:description":
                            if (content == null || content.length() < 40) content = p.nextText(); break;
                        case "content:encoded": case "content": { String t = p.nextText(); if (content == null || content.length() < 200) content = t; break; }
                        case "pubDate": case "published": case "updated": case "dc:date": {
                            long t = date(p.nextText());
                            if (t > 0 && (cur.time == 0 || n.equals("published") || n.equals("pubDate"))) cur.time = t;
                            break;
                        }
                        case "comments": { String t = p.nextText().trim(); if (t.startsWith("http")) comments = t; break; }
                        default: break;
                    }
                } else if (ev == XmlPullParser.END_TAG && cur != null && (p.getName().equals("item") || p.getName().equals("entry"))) {
                    if (!cur.title.isEmpty() && !cur.url.isEmpty()) {
                        // forums list every reply ("Re: …", …/msg123/#msg123): one item per thread
                        boolean reply = false;
                        if (s.kind.equals("discussion") && s.type == Source.Type.FEED) {
                            reply = cur.title.matches("(?i)^re:\\s.*");
                            cur.title = cur.title.replaceFirst("^(?i)re:\\s*", "");
                            cur.url = cur.url.replaceFirst("msg\\d+/?(#msg\\d+)?$", "").replaceFirst("[?&]p(ost)?=\\d+.*$", "").replaceFirst("/post-\\d+$", "");
                        }
                        finish(s, cur, content);
                        // a reply is the thread's latest activity, not what it's about (build 30):
                        // the summary stays empty until the opening post is known (feed or page 1)
                        if (reply) { cur.latest = cur.summary; cur.latestTime = cur.time; cur.summary = ""; }
                        if (s.type == Source.Type.REDDIT) reddit(cur, content);
                        else if (s.kind.equals("discussion")) { cur.thread = cur.url; cur.threadSite = s.name; }
                        else if (comments != null && !comments.equals(cur.url)) { cur.thread = comments; cur.threadSite = s.name; }
                        out.add(cur);
                    }
                    cur = null;
                }
            }
        } finally {
            c.disconnect();     // a cut-off big feed (media.ccc.de: 8.5 MB) stops downloading here
        }
        return out;
    }

    /** Reddit: the entry is the thread; the article is the "[link]" in the post, if external */
    private static void reddit(Item i, String html) {
        i.thread = i.url;
        i.threadSite = "Reddit " + i.source.substring(0, Math.min(i.source.length(), 24));
        if (html != null) {
            Matcher m = Pattern.compile("href=\"(https?://[^\"]+)\">\\[link\\]").matcher(html);
            if (m.find()) {
                String u = Html.fromHtml(m.group(1), Html.FROM_HTML_MODE_LEGACY).toString();
                if (!u.contains("reddit.com") && !u.contains("redd.it")) { i.url = u; i.id = idFor(u); }
            }
        }
        i.summary = i.summary.replaceAll("submitted by /u/\\S+.*$", "").trim();
    }

    /** Hacker News through Algolia: stories of the last 7 days with >= 40 points, per keyword */
    private static List<Item> hn(Source s) throws Exception {
        List<Item> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        long since = System.currentTimeMillis() / 1000 - 7 * 86400;
        for (String q : Source.HN_QUERIES.split(",")) {
            String url = s.url + "?tags=story&hitsPerPage=" + s.max + "&query=" + URLEncoder.encode(q, "UTF-8")
                    + "&numericFilters=" + URLEncoder.encode("points>=40,created_at_i>" + since, "UTF-8");
            JSONArray hits;
            try { hits = new JSONObject(get(url)).getJSONArray("hits"); }
            catch (Exception e) { Log.w(TAG, "HN " + q + ": " + e); continue; }
            for (int k = 0; k < hits.length(); k++) {
                JSONObject h = hits.getJSONObject(k);
                String id = h.optString("objectID");
                if (!ids.add(id)) continue;
                Item i = new Item();
                i.title = clean(h.optString("title"));
                i.thread = "https://news.ycombinator.com/item?id=" + id;
                i.threadSite = "Hacker News";
                i.url = h.isNull("url") || h.optString("url").isEmpty() ? i.thread : h.optString("url");
                i.points = h.optInt("points", -1);
                i.comments = h.optInt("num_comments", -1);
                i.time = h.optLong("created_at_i") * 1000;
                finish(s, i, h.isNull("story_text") ? "" : h.optString("story_text"));
                out.add(i);
            }
        }
        return out;
    }

    private static List<Item> lobsters(Source s) throws Exception {
        List<Item> out = new ArrayList<>();
        JSONArray a = new JSONArray(get(s.url));
        for (int k = 0; k < a.length() && out.size() < s.max; k++) {
            JSONObject o = a.getJSONObject(k);
            Item i = new Item();
            i.title = clean(o.optString("title"));
            i.thread = o.optString("comments_url", o.optString("short_id_url"));
            i.threadSite = "Lobsters";
            i.url = o.optString("url");
            if (i.url.isEmpty()) i.url = i.thread;
            i.points = o.optInt("score", -1);
            i.comments = o.optInt("comment_count", -1);
            i.time = date(o.optString("created_at"));
            // Lobsters' tags help the topic keywords, but aren't shown as a summary
            JSONArray tags = o.optJSONArray("tags");
            finish(s, i, o.optString("description_plain", ""));
            if (tags != null) i.topics = Topics.tag(i.title + " " + tags.join(" ").replace("\"", ""), i.summary, s.hints);
            out.add(i);
        }
        return out;
    }

    /** this year's FOSDEM schedule (last year's until it exists), selected tracks only */
    private static List<Item> fosdem(Source s) throws Exception {
        int year = Calendar.getInstance().get(Calendar.YEAR);
        try { return fosdemYear(s, year); }
        catch (IOException e) { return fosdemYear(s, year - 1); }
    }

    private static List<Item> fosdemYear(Source s, int year) throws Exception {
        List<Item> out = new ArrayList<>();
        HttpURLConnection c = open(String.format(Locale.ROOT, s.url, year));
        try (InputStream in = stream(c)) {
            XmlPullParser p = Xml.newPullParser();
            p.setInput(in, null);
            String day = "", start = "", track = "", abs = "", video = "", url = "";
            Item cur = null;
            for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT && out.size() < s.max; ev = p.next()) {
                if (ev == XmlPullParser.START_TAG) {
                    String n = p.getName();
                    if (n.equals("day")) { String d = p.getAttributeValue(null, "date"); if (d != null) day = d; }
                    else if (n.equals("event")) { cur = new Item(); start = track = abs = video = url = ""; }
                    else if (cur != null) {
                        switch (n) {
                            case "title": cur.title = clean(p.nextText()); break;
                            case "track": track = p.nextText().trim(); break;
                            case "start": start = p.nextText().trim(); break;
                            case "abstract": abs = p.nextText(); break;
                            case "url": url = p.nextText().trim(); break;
                            case "link": {
                                String h = p.getAttributeValue(null, "href");
                                if (h != null && video.isEmpty() && h.contains("video.fosdem.org") && h.endsWith(".mp4")) video = h;
                                break;
                            }
                            default: break;
                        }
                    }
                } else if (ev == XmlPullParser.END_TAG && p.getName().equals("event") && cur != null) {
                    String t = track.toLowerCase(Locale.ROOT);
                    boolean keep = false;
                    for (String k : Source.FOSDEM_TRACKS) if (t.contains(k)) { keep = true; break; }
                    if (keep && !cur.title.isEmpty() && !url.isEmpty()) {
                        cur.url = url;
                        if (!video.isEmpty()) { cur.thread = video; cur.threadSite = "Video"; }
                        cur.time = date(day + "T" + (start.isEmpty() ? "09:00" : start) + ":00Z");
                        finish(s, cur, "[" + track + "] " + abs);
                        out.add(cur);
                    }
                    cur = null;
                }
            }
        } finally {
            c.disconnect();
        }
        return out;
    }

    private static void finish(Source s, Item i, String html) {
        i.source = s.name;
        i.kind = s.kind;
        i.summary = summary(html);
        // papers and talks that point at their code (github/gitlab/codeberg/sourcehut, or say so)
        if (!s.kind.equals("blog") && !s.kind.equals("discussion") && html != null
                && Pattern.compile("(?i)github\\.com/|gitlab\\.com/|codeberg\\.org/|sr\\.ht/|code (?:is )?(?:publicly )?available|open-?sourced? (?:at|on|our)").matcher(html).find())
            i.code = true;
        i.id = idFor(i.url);
        i.topics = Topics.tag(i.title, i.summary, s.hints);
        if (i.time == 0) i.time = System.currentTimeMillis();
    }

    /** the same article from two places (a blog post and its HN thread) becomes one item */
    static String idFor(String url) {
        String u = url.trim().replaceFirst("^https?://(www\\.)?", "").replaceFirst("[#?].*$", "");
        if (url.contains("news.ycombinator.com/item") || url.contains("arxiv.org/abs/")) u = url.replaceFirst("^https?://", "").replaceFirst("v\\d+$", "");
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u.toLowerCase(Locale.ROOT);
    }

    // ---- discussion ------------------------------------------------------------------------
    /** the best few comments of a thread as "user: text" paragraphs, "" if none / unsupported */
    static String comments(Item i, int n) {
        try {
            if (i.thread.contains("news.ycombinator.com/item?id=")) {
                String id = i.thread.substring(i.thread.indexOf("id=") + 3);
                JSONObject story = new JSONObject(get("https://hacker-news.firebaseio.com/v0/item/" + id + ".json"));
                JSONArray kids = story.optJSONArray("kids");     // already in HN's ranked order
                StringBuilder b = new StringBuilder();
                for (int k = 0, got = 0; kids != null && k < kids.length() && got < n; k++) {
                    JSONObject c = new JSONObject(get("https://hacker-news.firebaseio.com/v0/item/" + kids.getLong(k) + ".json"));
                    if (c.optBoolean("deleted") || c.optBoolean("dead") || c.optString("text").isEmpty()) continue;
                    b.append(c.optString("by")).append(": ").append(text(c.optString("text"), 1400)).append("\n\n");
                    got++;
                }
                return b.toString().trim();
            }
            if (i.thread.contains("lobste.rs/s/")) {
                JSONObject s = new JSONObject(get(i.thread.replaceFirst("/+$", "") + ".json"));
                JSONArray cs = s.optJSONArray("comments");
                List<JSONObject> top = new ArrayList<>();
                for (int k = 0; cs != null && k < cs.length(); k++) {
                    JSONObject c = cs.getJSONObject(k);
                    if (c.optInt("depth", c.isNull("parent_comment") ? 0 : 1) == 0 && !c.optBoolean("is_deleted")) top.add(c);
                }
                top.sort((a, b) -> Integer.compare(b.optInt("score"), a.optInt("score")));
                StringBuilder b = new StringBuilder();
                for (int k = 0; k < Math.min(n, top.size()); k++) {
                    JSONObject c = top.get(k);
                    String who = c.optJSONObject("commenting_user") != null ? c.optJSONObject("commenting_user").optString("username") : c.optString("commenting_user");
                    b.append(who).append(" (+").append(c.optInt("score")).append("): ")
                     .append(text(c.optString("comment_plain", c.optString("comment")), 1400)).append("\n\n");
                }
                return b.toString().trim();
            }
        } catch (Exception e) {
            Log.w(TAG, "comments " + i.thread + ": " + e);
        }
        return "";
    }

    // ---- article text (for Claude) -----------------------------------------------------------
    /** the readable text of a page: scripts/styles/navigation dropped, tags stripped, ≤ max chars */
    static String article(String url, int max) {
        try {
            if (url.contains("arxiv.org/abs/")) return "";     // the abstract is the summary
            String html = get(url);
            Matcher art = Pattern.compile("(?is)<(article|main)[^>]*>(.*?)</\\1>").matcher(html);
            String body = art.find() ? art.group(2) : html;
            body = body.replaceAll("(?is)<(script|style|noscript|svg|nav|header|footer|aside|form|button)[^>]*>.*?</\\1>", " ");
            body = body.replaceAll("(?i)<(br|/p|/div|/li|/h[1-6]|/tr)[^>]*>", "\n");
            String t = Html.fromHtml(body, Html.FROM_HTML_MODE_LEGACY).toString();
            t = t.replaceAll("[ \\t\\x0B\\f\\r\\u00a0]+", " ").replaceAll("\\n\\s*\\n+", "\n\n").trim();
            return t.length() > max ? t.substring(0, max) : t;
        } catch (Exception e) {
            Log.w(TAG, "article " + url + ": " + e);
            return "";
        }
    }

    // ---- text helpers ------------------------------------------------------------------------
    static String text(String html, int max) {
        if (html == null) return "";
        String t = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString().replaceAll("\\s+", " ").trim();
        return t.length() > max ? t.substring(0, max).replaceFirst("\\s\\S*$", "") + "…" : t;
    }

    private static String summary(String html) {
        String t = text(html == null ? "" : html.replaceAll("(?is)<(script|style|figure|img)[^>]*>.*?</\\1>|<img[^>]*>", " "), 420);
        return t.replaceAll("(?i)^(the post|continue reading).*$", "").trim();
    }

    private static String clean(String s) {
        return Html.fromHtml(s == null ? "" : s, Html.FROM_HTML_MODE_LEGACY).toString().replaceAll("\\s+", " ").trim();
    }

    private static final String[] RFC822 = {"EEE, d MMM yyyy HH:mm:ss Z", "EEE, d MMM yyyy HH:mm:ss zzz", "d MMM yyyy HH:mm:ss Z", "EEE, d MMM yyyy HH:mm Z"};

    static long date(String s) {
        if (s == null) return 0;
        s = s.trim();
        if (s.isEmpty()) return 0;
        try { return OffsetDateTime.parse(s).toInstant().toEpochMilli(); } catch (Exception ignored) { }
        try { return java.time.Instant.parse(s).toEpochMilli(); } catch (Exception ignored) { }
        for (String f : RFC822) {
            try {
                SimpleDateFormat d = new SimpleDateFormat(f, Locale.US);
                java.util.Date r = d.parse(s);
                if (r != null) return r.getTime();
            } catch (Exception ignored) { }
        }
        return 0;
    }
}
