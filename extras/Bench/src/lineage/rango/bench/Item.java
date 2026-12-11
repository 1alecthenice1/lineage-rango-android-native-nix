package lineage.rango.bench;

import org.json.JSONException;
import org.json.JSONObject;

/** One article, paper, thread or talk. */
final class Item {
    String id;          // stable: source + link (or the source's own id)
    String source;      // Source.name
    String kind;        // Source kind: blog | paper | discussion | talk
    String title = "";
    String summary = "";    // plain text, a few sentences
    String url = "";        // the article / paper / talk
    String thread = "";     // discussion page (HN, Lobsters, forum, reddit), if any
    String threadSite = ""; // "Hacker News", "Lobsters", …
    long time;          // published, ms
    long fetched;       // first seen, ms
    int points = -1;    // discussion score, -1 = none
    int comments = -1;
    String topics = ""; // comma-separated topic keys (Topics)
    boolean code;       // links a code repository (papers: "has code")
    String latest = ""; // forums (build 30): the newest reply, plain text — summary stays the opening post
    long latestTime;

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject()
                .put("id", id).put("source", source).put("kind", kind).put("title", title)
                .put("summary", summary).put("url", url).put("time", time).put("fetched", fetched)
                .put("topics", topics);
        if (!thread.isEmpty()) o.put("thread", thread).put("threadSite", threadSite);
        if (points >= 0) o.put("points", points);
        if (comments >= 0) o.put("comments", comments);
        if (code) o.put("code", true);
        if (!latest.isEmpty()) o.put("latest", latest).put("latestTime", latestTime);
        return o;
    }

    static Item fromJson(JSONObject o) {
        Item i = new Item();
        i.id = o.optString("id");
        i.source = o.optString("source");
        i.kind = o.optString("kind", "blog");
        i.title = o.optString("title");
        i.summary = o.optString("summary");
        i.url = o.optString("url");
        i.thread = o.optString("thread");
        i.threadSite = o.optString("threadSite");
        i.time = o.optLong("time");
        i.fetched = o.optLong("fetched");
        i.points = o.optInt("points", -1);
        i.comments = o.optInt("comments", -1);
        i.topics = o.optString("topics");
        i.code = o.optBoolean("code");
        i.latest = o.optString("latest");
        i.latestTime = o.optLong("latestTime");
        return i;
    }

    /** what the embedding model reads: title + the start of the summary */
    String embedText() {
        String s = summary.length() > 600 ? summary.substring(0, 600) : summary;
        return title + ". " + s;
    }

    boolean hasTopic(String t) { return ("," + topics + ",").contains("," + t + ","); }
}
