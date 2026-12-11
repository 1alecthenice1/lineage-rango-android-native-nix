package lineage.rango.bench;

import android.content.Context;
import android.text.Html;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread view for forum cards (build 30): what the thread is about, not just its newest reply.
 * Page 1 of an SMF thread (EEVblog) → the opening post (author, date, text, links) and the
 * first replies, cached on disk for 12 h. Forums whose feed already carries the opening post
 * (PLCtalk, XenForo: its thread pages sit behind a browser challenge, so they're not fetched)
 * show that from the feed.
 */
final class Forum {
    private static final String TAG = "Bench";
    private static final long TTL = 12 * 3600 * 1000L;
    private static final int MAX_TEXT = 4000, MAX_REPLIES = 6;

    static final class Post {
        String author = "", when = "", text = "";
        final List<String> links = new ArrayList<>();
    }

    static final class Thread {
        Post opening;
        final List<Post> replies = new ArrayList<>();   // the first replies on page 1
        int pages = 1;
    }

    private Forum() { }

    /** threads Bench can read page 1 of */
    static boolean supported(Item i) {
        return i.kind.equals("discussion") && i.thread.startsWith("https://www.eevblog.com/forum/");
    }

    /** cached or fetched (network: call off the UI thread); null when it can't be read */
    static Thread load(Context c, Item i) {
        File f = new File(new File(c.getCacheDir(), "threads"), "v2-" + Integer.toHexString(i.thread.hashCode()) + ".json");   // vN: parser version
        if (f.isFile() && System.currentTimeMillis() - f.lastModified() < TTL) {
            try { return fromJson(new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8))); }
            catch (Exception ignored) { }
        }
        try {
            Thread t = parseSmf(Fetch.get(i.thread));
            if (t == null) return null;
            f.getParentFile().mkdirs();
            try (FileOutputStream out = new FileOutputStream(f)) { out.write(toJson(t).toString().getBytes(StandardCharsets.UTF_8)); }
            return t;
        } catch (Exception e) {
            Log.w(TAG, "thread " + i.thread + ": " + e);
            return null;
        }
    }

    // ---- SMF 2.0 (EEVblog) -------------------------------------------------------------------
    private static final Pattern INNER = Pattern.compile("<div class=\"inner\" id=\"msg_(\\d+)\">");
    private static final Pattern AUTHOR = Pattern.compile("title=\"View the profile of ([^\"]+)\"");
    private static final Pattern WHEN = Pattern.compile("<strong>[^<]*on:</strong>\\s*(.*?)\\s*&#187;");
    private static final Pattern LINK = Pattern.compile("<a href=\"(https?://[^\"]+)\"[^>]*class=\"bbc_link\"");
    private static final Pattern PAGE = Pattern.compile("class=\"navPages\"[^>]*>(\\d+)<");

    static Thread parseSmf(String html) {
        Thread t = new Thread();
        Matcher m = INNER.matcher(html);
        int prevEnd = 0;
        while (m.find()) {
            int start = m.end();
            int end = html.indexOf("<div class=\"moderatorbar\">", start);
            if (end < 0) end = Math.min(html.length(), start + 20000);
            String head = html.substring(Math.max(prevEnd, m.start() - 8000), m.start());
            Post p = new Post();
            p.author = last(AUTHOR, head);
            p.when = Html.fromHtml(last(WHEN, head), Html.FROM_HTML_MODE_LEGACY).toString().trim();
            String body = html.substring(start, end).replaceFirst("(?s)(\\s*</div>){1,3}\\s*$", "");
            Matcher l = LINK.matcher(body);
            LinkedHashSet<String> seen = new LinkedHashSet<>();
            while (l.find() && seen.size() < 8) {
                String u = Html.fromHtml(l.group(1), Html.FROM_HTML_MODE_LEGACY).toString();
                if (!u.contains("eevblog.com/forum/") || seen.isEmpty()) seen.add(u);
            }
            p.links.addAll(seen);
            p.text = text(body);
            if (t.opening == null) t.opening = p;
            else if (t.replies.size() < MAX_REPLIES) t.replies.add(p);
            prevEnd = end;
        }
        if (t.opening == null) return null;
        Matcher pg = PAGE.matcher(html);
        while (pg.find()) t.pages = Math.max(t.pages, Integer.parseInt(pg.group(1)));
        return t;
    }

    private static String last(Pattern p, String s) {
        Matcher m = p.matcher(s);
        String r = "";
        while (m.find()) r = m.group(1);
        return r;
    }

    /** post HTML → readable text: quotes marked, line breaks kept, links shortened, ≤ MAX_TEXT chars */
    static String text(String body) {
        StringBuilder sb = new StringBuilder();
        Matcher a = ANCHOR.matcher(body);
        int at = 0;
        while (a.find()) {        // a bare URL as link text → "github.com/bve/OpenOSC"
            sb.append(body, at, a.start());
            String label = a.group(2).replaceAll("<[^>]+>", "").trim();
            sb.append(label.matches("(?i)https?://.*") ? short_(Html.fromHtml(a.group(1), Html.FROM_HTML_MODE_LEGACY).toString()) : a.group(0));
            at = a.end();
        }
        sb.append(body.substring(at));
        // Html.fromHtml turns <br> into a newline but folds literal newlines into spaces
        String b = sb.toString()
                .replaceAll("(?is)<div class=\"quoteheader\">.*?</div>", "<br>“")
                .replaceAll("(?is)<blockquote[^>]*>", "")
                .replaceAll("(?is)</blockquote>", "”<br>")
                .replaceAll("(?is)<img[^>]*>", " ")
                .replaceAll("(?i)</(li|div|p)>", "<br>");
        String t = Html.fromHtml(b, Html.FROM_HTML_MODE_LEGACY).toString()
                .replaceAll("\\[/?(list|li|url[^\\]]*|b|i|u|code)\\]", "")      // BBCode the page leaves raw
                .replaceAll("[ \\t\\x0B\\f\\r\\u00a0]+", " ")
                .replaceAll(" *\\n *", "\n").replaceAll("\\n{3,}", "\n\n").trim();
        return t.length() > MAX_TEXT ? t.substring(0, MAX_TEXT).replaceFirst("\\s\\S*$", "") + "…" : t;
    }

    private static final Pattern ANCHOR = Pattern.compile("(?is)<a href=\"(https?://[^\"]+)\"[^>]*>(.*?)</a>");

    /** https://github.com/bve/OpenOSC/ → github.com/bve/OpenOSC (forum links: "another thread") */
    static String short_(String u) {
        if (u.contains("eevblog.com/forum/")) return "[another thread]";
        String s = u.replaceFirst("^https?://(www\\.)?", "").replaceFirst("[?#].*$", "").replaceFirst("/+$", "");
        String[] parts = s.split("/");
        String l = parts.length > 3 ? parts[0] + "/" + parts[1] + "/" + parts[2] + "/…" : s;
        return l.length() > 40 ? l.substring(0, 39) + "…" : l;
    }

    /** what Claude reads for Explain / How would I use this: opening post, first replies, latest */
    static String forClaude(Thread t, Item i) {
        StringBuilder b = new StringBuilder("Opening post by ").append(t.opening.author).append(" (").append(t.opening.when).append("):\n")
                .append(t.opening.text).append("\n");
        if (!t.opening.links.isEmpty()) b.append("Links in it: ").append(String.join(" ", t.opening.links)).append("\n");
        for (Post r : t.replies) b.append("\nReply by ").append(r.author).append(": ").append(r.text.length() > 1200 ? r.text.substring(0, 1200) + "…" : r.text).append("\n");
        if (!i.latest.isEmpty()) b.append("\nNewest reply (page ").append(t.pages).append("): ").append(i.latest).append("\n");
        return b.toString();
    }

    // ---- cache format ------------------------------------------------------------------------
    private static JSONObject toJson(Thread t) throws Exception {
        JSONArray rs = new JSONArray();
        for (Post r : t.replies) rs.put(post(r));
        return new JSONObject().put("opening", post(t.opening)).put("replies", rs).put("pages", t.pages);
    }

    private static JSONObject post(Post p) throws Exception {
        return new JSONObject().put("author", p.author).put("when", p.when).put("text", p.text).put("links", new JSONArray(p.links));
    }

    private static Thread fromJson(JSONObject o) {
        Thread t = new Thread();
        t.opening = post(o.optJSONObject("opening"));
        JSONArray rs = o.optJSONArray("replies");
        for (int k = 0; rs != null && k < rs.length(); k++) t.replies.add(post(rs.optJSONObject(k)));
        t.pages = o.optInt("pages", 1);
        return t.opening == null ? null : t;
    }

    private static Post post(JSONObject o) {
        if (o == null) return null;
        Post p = new Post();
        p.author = o.optString("author"); p.when = o.optString("when"); p.text = o.optString("text");
        JSONArray ls = o.optJSONArray("links");
        for (int k = 0; ls != null && k < ls.length(); k++) p.links.add(ls.optString(k));
        return p;
    }
}
