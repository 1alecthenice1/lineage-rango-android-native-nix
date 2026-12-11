package lineage.rango.bench;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Article text on disk (files/articles/<sha1 of url>.txt): filled by the background job for the
 * top cards (read offline, Explain without waiting) and by any Explain. At most MAX files, the
 * oldest go first. An empty file = "fetched, no readable text" (not retried for a day).
 */
final class Articles {
    private static final int MAX = 400;
    static final int LIMIT = 24000;

    private Articles() { }

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), "articles");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    private static File file(Context c, String url) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (byte x : h) b.append(String.format("%02x", x));
            return new File(dir(c), b + ".txt");
        } catch (Exception e) {
            return new File(dir(c), Integer.toHexString(url.hashCode()) + ".txt");
        }
    }

    /** cached text, or null if never fetched (or an empty result older than a day) */
    static String cached(Context c, String url) {
        File f = file(c, url);
        if (!f.exists()) return null;
        if (f.length() == 0 && System.currentTimeMillis() - f.lastModified() > 86400_000L) return null;
        try (FileInputStream in = new FileInputStream(f)) { return new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        catch (Exception e) { return null; }
    }

    static boolean has(Context c, String url) { return cached(c, url) != null; }

    /** cached, else fetched now and stored */
    static String get(Context c, String url) {
        String t = cached(c, url);
        if (t != null) return t;
        t = Fetch.article(url, LIMIT);
        try (FileOutputStream out = new FileOutputStream(file(c, url))) { out.write(t.getBytes(StandardCharsets.UTF_8)); }
        catch (Exception ignored) { }
        prune(c);
        return t;
    }

    private static void prune(Context c) {
        File[] fs = dir(c).listFiles();
        if (fs == null || fs.length <= MAX) return;
        Arrays.sort(fs, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int k = 0; k < fs.length - MAX; k++) fs[k].delete();
    }
}
