package lineage.rango.artfeed;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Downloads and decodes artwork images, scaled down to the column width.
 * Memory: an LRU of decoded bitmaps (1/8 of the app heap); disk: the
 * HttpResponseCache installed by OverlayService.
 */
final class ImageLoader {
    /** Told about every finished download (FeedStore: source health, drop dead cards). */
    /** data = the downloaded image (for the search index), null on failure */
    interface Result { void onImage(String url, boolean ok, byte[] data); }

    private static ImageLoader instance;
    private static ConnectivityManager net;
    volatile Result result;

    /** Once, before the first load (OverlayService.onCreate): for the metered check. */
    static void init(Context context) {
        net = context.getSystemService(ConnectivityManager.class);
    }

    /**
     * On a metered network (mobile data), ask the museums for a smaller rendition:
     * the IIIF / width parameters our sources use, 800–1024 → 600 px. The cache and
     * the result callback still use the original URL.
     */
    /** True on mobile data / a network marked metered. */
    static boolean onMeteredNetwork() {
        ConnectivityManager cm = net;
        return cm != null && cm.isActiveNetworkMetered();
    }

    /** True on mobile data / a network marked metered. */
    static boolean metered() {
        ConnectivityManager cm = net;
        return cm != null && cm.isActiveNetworkMetered();
    }

    static String forNetwork(String url) {
        ConnectivityManager cm = net;
        if (cm == null || !cm.isActiveNetworkMetered()) return url;
        return metered(url);
    }

    /** The smaller rendition for metered networks (same URL if the source has none). */
    static String metered(String url) {
        return url.replace("/full/843,/", "/full/600,/")
                .replace("/full/800,/", "/full/600,/")
                .replace("/full/!800,800/", "/full/!600,600/")
                .replace("?width=800", "?width=600")
                .replace("&max=800", "&max=600")      // Smithsonian ids.si.edu
                .replace("/960px-", "/500px-")        // Wikimedia Commons (fixed widths)
                .replace("/large.", "/medium.");      // iNaturalist 1024 → 500 px
    }

    static synchronized ImageLoader get() {
        if (instance == null) instance = new ImageLoader();
        return instance;
    }

    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(
            (int) (Runtime.getRuntime().maxMemory() / 8)) {
        @Override
        protected int sizeOf(String key, Bitmap b) {
            return b.getAllocationByteCount();
        }
    };

    /** Loads {@code url} into {@code view} unless the view has been recycled for another URL. */
    void load(String url, ImageView view, int targetWidth) {
        view.setTag(url);
        Bitmap hit = cache.get(url);
        if (hit != null) {
            view.setImageBitmap(hit);
            return;
        }
        view.setImageDrawable(null);
        pool.execute(() -> {
            Bitmap b = null;
            byte[] kept = null;
            try {
                byte[] data = Sources.get(forNetwork(url));
                kept = data;
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                int sample = 1;
                while (o.outWidth / (sample * 2) >= targetWidth) sample *= 2;
                o = new BitmapFactory.Options();
                o.inSampleSize = sample;
                b = BitmapFactory.decodeByteArray(data, 0, data.length, o);
            } catch (Exception | OutOfMemoryError ignored) {
                // reported below; FeedStore drops the card
            }
            Bitmap fb = b;
            byte[] keptBytes = kept;
            main.post(() -> {
                Result r = result;
                if (r != null) r.onImage(url, fb != null, fb != null ? keptBytes : null);
                if (fb == null) return;
                cache.put(url, fb);
                if (url.equals(view.getTag())) view.setImageBitmap(fb);
            });
        });
    }
}
