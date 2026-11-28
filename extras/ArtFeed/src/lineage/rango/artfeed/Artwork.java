package lineage.rango.artfeed;

import android.text.Html;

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
        title = plain(title);
        if (title.length() > 200) {   // some records put a whole description in the title
            int cut = title.lastIndexOf(' ', 197);
            title = title.substring(0, cut > 100 ? cut : 197) + "…";
        }
        this.title = title.isEmpty() ? "Untitled" : title;
        this.artist = plain(artist);
        this.date = plain(date);
        this.origin = plain(origin);
        this.medium = plain(medium);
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

    /** Where the link goes, for "Open on …": the credit line's first part. */
    String site() {
        int dot = museum.indexOf(" · ");
        return dot > 0 ? museum.substring(0, dot) : museum.isEmpty() ? "the source's site" : museum;
    }

    /** "artist · date" (whatever is known) */
    String byline() {
        return join(" · ", artist, date);
    }

    /**
     * Museum text as plain text: some titles carry markup ("Sword Guard (<i>Tsuba</i>)")
     * or entities ("&amp;"). Plain strings pass through untouched.
     */
    static String plain(String s) {
        if (s == null) return "";
        if (s.indexOf('<') < 0 && s.indexOf('&') < 0) return s.trim();
        return Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString().trim();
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
