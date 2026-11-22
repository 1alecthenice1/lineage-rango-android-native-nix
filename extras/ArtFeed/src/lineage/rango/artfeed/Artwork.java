package lineage.rango.artfeed;

import org.json.JSONException;
import org.json.JSONObject;

/** One artwork as shown in the feed (public domain, or shown by its museum with a © line). */
final class Artwork {
    final String key;        // museum + object id, for de-duplication
    final String title;
    final String artist;     // may be empty
    final String date;       // may be empty
    final String origin;     // culture / department, may be empty
    final String medium;     // may be empty
    final String museum;     // credit line
    final String imageUrl;
    final String pageUrl;    // museum's object page
    final String rights;     // "public domain" or a copyright line
    String largeUrl;         // bigger image for the wallpaper (defaults to imageUrl)

    Artwork(String key, String title, String artist, String date, String origin,
            String medium, String museum, String imageUrl, String pageUrl) {
        this(key, title, artist, date, origin, medium, museum, imageUrl, pageUrl, "public domain");
    }

    Artwork(String key, String title, String artist, String date, String origin,
            String medium, String museum, String imageUrl, String pageUrl, String rights) {
        this.key = key;
        this.title = title.isEmpty() ? "Untitled" : title;
        this.artist = artist;
        this.date = date;
        this.origin = origin;
        this.medium = medium;
        this.museum = museum;
        this.imageUrl = imageUrl;
        this.pageUrl = pageUrl;
        this.rights = rights;
        this.largeUrl = imageUrl;
    }

    /** A bigger rendition for "set as wallpaper", if the museum has one. */
    Artwork withLarge(String url) {
        if (url != null && !url.isEmpty()) largeUrl = url;
        return this;
    }

    JSONObject toJson() throws JSONException {
        return new JSONObject().put("key", key).put("title", title).put("artist", artist)
                .put("date", date).put("origin", origin).put("medium", medium)
                .put("museum", museum).put("image", imageUrl).put("page", pageUrl)
                .put("rights", rights).put("large", largeUrl);
    }

    static Artwork fromJson(JSONObject o) {
        return new Artwork(o.optString("key"), o.optString("title"), o.optString("artist"),
                o.optString("date"), o.optString("origin"), o.optString("medium"),
                o.optString("museum"), o.optString("image"), o.optString("page"),
                o.optString("rights", "public domain")).withLarge(o.optString("large"));
    }

    /** Source id: the key's prefix ("met", "aic", …). */
    String source() {
        int c = key.indexOf(':');
        return c > 0 ? key.substring(0, c) : key;
    }

    /** "artist · date" (whatever is known) */
    String byline() {
        return join(" · ", artist, date);
    }

    static String join(String sep, String... parts) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isEmpty()) continue;
            if (b.length() > 0) b.append(sep);
            b.append(p);
        }
        return b.toString();
    }
}
