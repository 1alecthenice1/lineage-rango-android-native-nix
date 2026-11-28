package lineage.rango.artfeed;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Checks every source the way the feed uses it, without the weighted shuffle:
 *   adb shell am start -n <pkg>/lineage.rango.artfeed.PreviewActivity --ez selftest true
 *       [--ei rounds 2]      (steps/artfeed-dev.sh selftest does this and reads the result)
 * Per source: {@code rounds} slots (its departments in shuffled order), each fetched
 * like a feed batch; per work the card image and its metered variant are downloaded and
 * decoded, and the card text is checked (title, credit, rights, https link, no markup).
 * Log tag ArtFeedTest: one ISSUE line per problem, one SUMMARY line per source, DONE.
 * Card renderings (expanded card: image, title, byline, details) go to
 * <external files>/selftest/<source>.png for a visual check.
 */
final class SelfTest {
    static final String TAG = "ArtFeedTest";
    private static final int PER_SLOT = 3;

    private final Context ctx;
    private final int rounds;
    private final File dir;

    SelfTest(Context ctx, int rounds) {
        this.ctx = ctx;
        this.rounds = Math.max(1, rounds);
        this.dir = new File(ctx.getExternalFilesDir(null), "selftest");
    }

    void runInBackground() {
        new Thread(this::run, "artfeed-selftest").start();
    }

    private void run() {
        dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();
        Sources.loadKeys(ctx);
        ExecutorService slotPool = Executors.newFixedThreadPool(4);
        ExecutorService io = Executors.newFixedThreadPool(8);
        Sources sources = new Sources(slotPool, io);
        List<String> ids = new ArrayList<>(sources.sourceIds());
        Collections.sort(ids);
        Log.i(TAG, "START sources=" + ids.size() + " rounds=" + rounds + " " + String.join(",", ids));
        // a few sources at once; each source's own requests stay sequential (polite)
        ExecutorService per = Executors.newFixedThreadPool(4);
        for (String src : ids) per.execute(() -> testSource(sources, src));
        per.shutdown();
        try { per.awaitTermination(20, TimeUnit.MINUTES); } catch (InterruptedException ignored) { }
        // the search box's museum keyword search (NPU re-ranking needs Nix-on-Droid; not here)
        for (String q : new String[] {"sunflowers", "stormy sea", "cat"}) {
            long t0 = SystemClock.elapsedRealtime();
            List<Artwork> got = sources.keywordSearch(q, 3);
            java.util.Map<String, Integer> bySource = new java.util.TreeMap<>();
            for (Artwork a : got) bySource.merge(a.source(), 1, Integer::sum);
            Log.i(TAG, "SEARCH q=\"" + q + "\" results=" + got.size() + " ms=" + (SystemClock.elapsedRealtime() - t0)
                    + " per_source=" + bySource);
            for (Artwork a : got) {
                String bad = checkText(a);
                if (bad != null) issue("search", a.key, "text: " + bad);
            }
        }
        slotPool.shutdownNow();
        io.shutdownNow();
        Log.i(TAG, "DONE files=" + dir.getAbsolutePath());
    }

    private void testSource(Sources sources, String src) {
        Random rnd = new Random();
        List<Sources.Slot> slots = new ArrayList<>(sources.slotsOf(src));
        Collections.shuffle(slots, rnd);
        int listOk = 0, works = 0, img = 0, met = 0, metSmaller = 0, text = 0;
        long kb = 0, metKb = 0;
        List<Long> ms = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<Artwork> shown = new ArrayList<>();
        List<Bitmap> shownImg = new ArrayList<>();
        for (int r = 0; r < rounds; r++) {
            Sources.Slot slot = slots.get(r % slots.size());
            long t0 = SystemClock.elapsedRealtime();
            List<Artwork> got;
            try {
                got = slot.fetch(PER_SLOT, rnd);
                listOk++;
            } catch (Exception e) {
                String why = kind(e);
                errors.add("list:" + why);
                issue(src, "-", "listing failed: " + why + " (" + e.getMessage() + ")");
                continue;
            }
            long listMs = SystemClock.elapsedRealtime() - t0;
            if (got.isEmpty()) issue(src, "-", "listing returned 0 works (" + listMs + " ms)");
            for (Artwork a : got) {
                works++;
                String bad = checkText(a);
                if (bad == null) text++; else issue(src, a.key, "text: " + bad);
                long t1 = SystemClock.elapsedRealtime();
                byte[] data = null;
                try {
                    data = Sources.get(a.imageUrl);
                } catch (Exception e) {
                    errors.add("img:" + kind(e));
                    issue(src, a.key, "image failed: " + kind(e) + " " + a.imageUrl);
                }
                long imgMs = SystemClock.elapsedRealtime() - t1;
                Bitmap b = data == null ? null : decode(data, 480);
                if (data != null && b == null) {
                    errors.add("img:undecodable");
                    issue(src, a.key, "image not decodable (" + data.length + " B) " + a.imageUrl);
                }
                if (b != null) {
                    img++;
                    ms.add(imgMs);
                    kb += data.length / 1024;
                    if (shown.size() < 3) { shown.add(a); shownImg.add(b); }
                }
                String m = ImageLoader.metered(a.imageUrl);
                if (!m.equals(a.imageUrl)) {
                    try {
                        byte[] md = Sources.get(m);
                        if (decode(md, 64) != null) {
                            met++;
                            metKb += md.length / 1024;
                            if (data != null && md.length < data.length) metSmaller++;
                        } else {
                            issue(src, a.key, "metered image not decodable " + m);
                        }
                    } catch (Exception e) {
                        errors.add("metered:" + kind(e));
                        issue(src, a.key, "metered image failed: " + kind(e) + " " + m);
                    }
                }
            }
        }
        Collections.sort(ms);
        long p50 = ms.isEmpty() ? 0 : ms.get(ms.size() / 2);
        long max = ms.isEmpty() ? 0 : ms.get(ms.size() - 1);
        Log.i(TAG, String.format(Locale.ROOT,
                "SUMMARY src=%s slots=%d lists=%d/%d works=%d images=%d/%d text=%d/%d "
                        + "metered=%d(smaller %d) img_p50=%dms img_max=%dms img_kb=%d metered_kb=%d errors=%s",
                src, slots.size(), listOk, rounds, works, img, works, text, works, met,
                metSmaller, p50, max, works == 0 ? 0 : kb / Math.max(1, img),
                met == 0 ? 0 : metKb / met, errors.isEmpty() ? "-" : String.join(",", errors)));
        if (!shown.isEmpty()) {
            // views are built and drawn on the main thread
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                try { render(src, shown, shownImg); } finally { done.countDown(); }
            });
            try { done.await(30, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        }
    }

    /** null if the card text is fine, else what's wrong. */
    private static String checkText(Artwork a) {
        List<String> bad = new ArrayList<>();
        if (a.title.isEmpty()) bad.add("no title");
        if (a.museum.isEmpty()) bad.add("no credit line");
        if (a.rights.isEmpty()) bad.add("no rights line");
        if (!a.pageUrl.startsWith("https://")) bad.add("link not https: '" + a.pageUrl + "'");
        if (!a.imageUrl.startsWith("https://")) bad.add("image not https");
        if (a.artist.startsWith("http")) bad.add("artist is a URL");
        for (String s : new String[] {a.title, a.artist, a.date, a.origin, a.medium, a.museum, a.rights}) {
            if (s.contains("<") || s.contains("&amp;") || s.contains("&quot;")) {
                bad.add("markup: '" + s + "'");
                break;
            }
        }
        if (a.title.length() > 200) bad.add("title " + a.title.length() + " chars");
        return bad.isEmpty() ? null : String.join("; ", bad);
    }

    private static String kind(Exception e) {
        String m = String.valueOf(e.getMessage());
        java.util.regex.Matcher h = java.util.regex.Pattern.compile("HTTP (\\d{3})").matcher(m);
        if (h.find()) return "http" + h.group(1);
        if (e instanceof java.net.SocketTimeoutException) return "timeout";
        if (e instanceof java.net.UnknownHostException) return "dns";
        if (e instanceof org.json.JSONException) return "json";
        return e.getClass().getSimpleName();
    }

    private static Bitmap decode(byte[] data, int width) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (o.outWidth <= 0) return null;
            int sample = 1;
            while (o.outWidth / (sample * 2) >= width) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (OutOfMemoryError e) {
            return null;
        }
    }

    private static void issue(String src, String key, String what) {
        Log.w(TAG, "ISSUE src=" + src + " key=" + key + " " + what);
    }

    /** Up to three expanded cards side by side, as the feed draws them (simplified). */
    private void render(String src, List<Artwork> arts, List<Bitmap> imgs) {
        try {
            int colW = 480, gap = 16;
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBackgroundColor(FeedView.BG);
            row.setPadding(gap, gap, gap, gap);
            for (int i = 0; i < arts.size(); i++) {
                Artwork a = arts.get(i);
                LinearLayout card = new LinearLayout(ctx);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackgroundColor(FeedView.BG_CARD);
                ImageView iv = new ImageView(ctx);
                iv.setAdjustViewBounds(true);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setImageBitmap(imgs.get(i));
                iv.setMaxHeight((int) (colW * 1.6f));
                card.addView(iv, new LinearLayout.LayoutParams(colW, LinearLayout.LayoutParams.WRAP_CONTENT));
                LinearLayout texts = new LinearLayout(ctx);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(24, 16, 24, 20);
                texts.addView(tv(a.title, 17, FeedView.FG, true));
                String by = a.byline();
                if (!by.isEmpty()) texts.addView(tv(by, 14, FeedView.GREY, false));
                texts.addView(tv(Artwork.join("\n", a.origin, a.medium, a.museum + " · " + a.rights),
                        14, FeedView.FG, false));
                texts.addView(tv(a.pageUrl, 11, FeedView.GREEN, false));
                card.addView(texts, new LinearLayout.LayoutParams(colW, LinearLayout.LayoutParams.WRAP_CONTENT));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(colW,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                if (i > 0) lp.leftMargin = gap;
                row.addView(card, lp);
            }
            row.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            row.layout(0, 0, row.getMeasuredWidth(), row.getMeasuredHeight());
            Bitmap out = Bitmap.createBitmap(row.getMeasuredWidth(), row.getMeasuredHeight(),
                    Bitmap.Config.ARGB_8888);
            row.draw(new Canvas(out));
            try (FileOutputStream f = new FileOutputStream(new File(dir, src + ".png"))) {
                out.compress(Bitmap.CompressFormat.PNG, 100, f);
            }
        } catch (Exception | OutOfMemoryError e) {
            issue(src, "-", "render failed: " + e);
        }
    }

    private TextView tv(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }
}
