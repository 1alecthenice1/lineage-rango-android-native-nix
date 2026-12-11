package lineage.rango.artfeed;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.SurfaceHolder;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Random;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * "Sky" live wallpaper. Build 30: live smoke drawn by the GPU (SmokeGl, Live) — the colour is
 * the smoke itself, two related tones per mood, slow upward flow while visible; the flow-field
 * still frame below is the fallback if the GPU path fails. Build 19 original:
 * the boot logo's flow field as the phone wallpaper
 * (~/art/boot-logo Wallpaper.hs, style subtle-drift-glow, seed 23, ported to Java) —
 * evenly spaced streamlines through the curl of Perlin noise, colour drifting in large
 * patches over a faint glow. It moves with real time: the field drifts slowly and is
 * redrawn every 15 minutes while visible (nothing runs while it's hidden). The mood
 * follows the sky: cooler and dimmer at night, warmer around sunrise and sunset, and
 * towards red when NOAA's planetary Kp index reports a geomagnetic storm (fetched at
 * most every 3 hours; offline = calm). Sunrise/sunset come from the date at a fixed
 * 40° N — no location is used.
 */
public class SkyWallpaper extends WallpaperService {
    static final String TAG = "ArtFeed";
    private static final long PERIOD_MS = 15 * 60 * 1000L;
    private static final int SEED = 23;

    @Override
    public Engine onCreateEngine() { return new SkyEngine(); }

    class SkyEngine extends Engine {
        private HandlerThread thread;
        private Handler handler;
        private Bitmap frame;
        private long frameAt;
        private int width, height;
        private boolean visible;
        private final Runnable tick = this::renderAndDraw;
        private Live live;              // build 30: GPU smoke; null = the still-frame fallback below

        @Override
        public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            thread = new HandlerThread("sky-wallpaper");
            thread.start();
            handler = new Handler(thread.getLooper());
            setOffsetNotificationsEnabled(true);
            live = new Live(getApplicationContext());
            live.onFail = () -> handler.post(() -> {      // GPU path failed: still frames as before
                live = null;
                Log.i(TAG, "sky: still-frame fallback");
                handler.post(tick);
            });
        }

        /** build 30: Material You (Quick Settings, Settings, keyboard, notifications) takes its palette
         *  from these — Everforest green/aqua/background, fixed, so the system matches the ROM's apps */
        @Override
        public android.app.WallpaperColors onComputeColors() {
            return new android.app.WallpaperColors(Color.valueOf(0xFFA7C080), Color.valueOf(0xFF83C092),
                    Color.valueOf(0xFF2D353B), android.app.WallpaperColors.HINT_SUPPORTS_DARK_THEME);
        }

        @Override
        public void onDestroy() {
            if (live != null) live.quit();
            handler.removeCallbacksAndMessages(null);
            thread.quitSafely();
            super.onDestroy();
        }

        private boolean colorsSent;

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int w, int h) {
            width = w;
            height = h;
            // build 31: tell Android our colours once we're up — in build 30 SystemUI never used
            // onComputeColors (it sampled a frame instead: hint FROM_BITMAP, seed = background grey)
            if (!colorsSent) { colorsSent = true; notifyColorsChanged(); }
            if (live != null) { live.surface(holder.getSurface(), w, h); live.visible(visible); return; }
            handler.removeCallbacks(tick);
            handler.post(tick);
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder holder) {
            if (live != null) live.surfaceGone();
            super.onSurfaceDestroyed(holder);
        }

        @Override
        public void onOffsetsChanged(float xOffset, float yOffset, float xStep, float yStep, int xPx, int yPx) {
            if (live != null) live.offset(xOffset);
        }

        @Override
        public void onVisibilityChanged(boolean v) {
            visible = v;
            if (live != null) { live.visible(v); return; }
            handler.removeCallbacks(tick);
            if (!v) return;
            boolean stale = frame == null || frame.getWidth() != width || frame.getHeight() != height
                    || System.currentTimeMillis() - frameAt >= PERIOD_MS;
            if (stale) handler.post(tick);
            else {
                handler.post(this::draw);
                handler.postDelayed(tick, PERIOD_MS - (System.currentTimeMillis() - frameAt));
            }
        }

        private void renderAndDraw() {
            if (width <= 0 || height <= 0 || live != null) return;
            long t0 = System.nanoTime();
            try {
                Mood mood = Mood.now(getApplicationContext());
                frame = Field.render(width, height, SEED, System.currentTimeMillis(), mood);
                frameAt = System.currentTimeMillis();
                Log.i(TAG, "sky: " + width + "x" + height + " in " + (System.nanoTime() - t0) / 1_000_000
                        + " ms, " + mood);
            } catch (Throwable e) {
                Log.w(TAG, "sky render: " + e);
            }
            draw();
            if (visible) handler.postDelayed(tick, PERIOD_MS);
        }

        private void draw() {
            if (frame == null) return;
            SurfaceHolder h = getSurfaceHolder();
            Canvas c = null;
            try {
                c = h.lockHardwareCanvas();
                c.drawBitmap(frame, null, new Rect(0, 0, c.getWidth(), c.getHeight()),
                        new Paint(Paint.FILTER_BITMAP_FLAG));
            } catch (Exception e) {
                Log.w(TAG, "sky draw: " + e);
            } finally {
                if (c != null) h.unlockCanvasAndPost(c);
            }
        }
    }

    // Mist glows (build 30) — Everforest accents; slot = the glow's place in the layout (SmokeGl GL[]):
    // lower left, right, bottom, upper left (faint), upper right (small accent)
    static final String[] DAY = {"#A7C080", "#83C092", "#7FBBB3", "#83C092", "#A7C080"};       // one family: no olive/brown mixes
    static final float[] DAY_ALPHA = {0.55f, 0.50f, 0.38f, 0.34f, 0.30f};
    static final String[] GOLD = {"#E69875", "#E67E80", "#D699B6", "#E69875", "#DBBC7F"};    // sunset: peach/rose/mauve (thin yellow goes brown)
    static final float[] GOLD_ALPHA = {0.55f, 0.48f, 0.30f, 0.34f, 0.30f};
    static final String[] NIGHT = {"#7FBBB3", "#D699B6", "#83C092", "#7FBBB3", "#D699B6"};
    static final float[] NIGHT_ALPHA = {0.45f, 0.40f, 0.26f, 0.30f, 0.26f};

    /** one mood's look by name (Day / Golden / Night / Storm) — SkyPreviewActivity's chips */
    static SmokeGl.Look look(String mood) {
        switch (mood) {
            case "Golden": return SmokeGl.Look.of(GOLD, GOLD_ALPHA, AUR1, AUR2, 0, 1);
            case "Night": return SmokeGl.Look.of(NIGHT, NIGHT_ALPHA, AUR1, AUR2, 0, 0.8f);
            case "Storm": return SmokeGl.Look.of(NIGHT, NIGHT_ALPHA, AUR1, AUR2, 1, 0.8f);
            default: return SmokeGl.Look.of(DAY, DAY_ALPHA, AUR1, AUR2, 0, 1);
        }
    }
    static final String AUR1 = "#a7c080", AUR2 = "#d699b6";

    /**
     * Live smoke on a surface (wallpaper engine or SkyPreviewActivity): its own render thread,
     * ~15 frames/s (10 in battery saver) only while visible; the mood is re-read every 15 min
     * on another thread (Kp may hit the network) and the palette cross-fades over 20 s.
     */
    static final class Live {
        private static final float SPEED = 0.02f;         // smoke time units per second
        private final Context ctx;
        private final HandlerThread thread = new HandlerThread("sky-smoke");
        private final Handler h;
        private SmokeGl gl;
        private boolean visible, failed;
        private int w, hgt;
        private volatile float offTarget;
        private float off;
        private SmokeGl.Look from, to, now;
        private long fadeAt, moodAt;
        private final Runnable frame = this::frame;
        Runnable onFail = () -> { };
        volatile SmokeGl.Look forced;     // SkyPreviewActivity: show one mood
        volatile float speedMul = 1;      // SkyPreviewActivity: watch the motion faster

        Live(Context c) {
            ctx = c.getApplicationContext();
            thread.start();
            h = new Handler(thread.getLooper());
        }

        /** false = the GPU path failed (the caller falls back to the still frame) */
        boolean failed() { return failed; }

        void surface(android.view.Surface s, int width, int height) {
            h.post(() -> {
                try {
                    if (gl == null) gl = new SmokeGl(s);
                    w = width; hgt = height;
                    gl.resize(width, height);
                    schedule(0);
                } catch (Throwable e) {
                    Log.w(TAG, "sky smoke: GPU path failed: " + e);
                    failed = true;
                    if (gl != null) { gl.release(); gl = null; }
                    onFail.run();
                }
            });
        }

        void surfaceGone() { h.post(() -> { h.removeCallbacks(frame); if (gl != null) { gl.release(); gl = null; } }); }

        void visible(boolean v) { h.post(() -> { visible = v; h.removeCallbacks(frame); if (v) schedule(0); }); }

        /** home-screen page position 0…1 → a slight sideways stir */
        void offset(float x) { offTarget = x * 0.35f; }

        void quit() { surfaceGone(); thread.quitSafely(); }

        private void schedule(long ms) { if (visible && gl != null) h.postDelayed(frame, ms); }

        private void frame() {
            long t0 = android.os.SystemClock.uptimeMillis();
            long wall = System.currentTimeMillis();
            if (now == null || wall - moodAt > PERIOD_MS) {
                moodAt = wall;
                if (now == null) { now = Mood.now0().look(); from = to = now; }
                new Thread(() -> {
                    SmokeGl.Look l = Mood.now(ctx).look();
                    h.post(() -> { from = now; to = l; fadeAt = System.currentTimeMillis(); });
                }, "sky-mood").start();
            }
            float fade = Math.min(1f, (wall - fadeAt) / 20000f);
            now = forced != null ? forced : from.toward(to, fade);
            off += (offTarget - off) * 0.08f;
            try {
                gl.draw((float) ((wall / 1000.0 * SPEED * speedMul) % 4096.0), off, now);
            } catch (Throwable e) {
                Log.w(TAG, "sky smoke frame: " + e);
                failed = true;
                gl.release(); gl = null;
                onFail.run();
                return;
            }
            boolean saver = ctx.getSystemService(android.os.PowerManager.class).isPowerSaveMode();
            long period = saver ? 100 : 66;
            schedule(Math.max(1, period - (android.os.SystemClock.uptimeMillis() - t0)));
        }
    }

    /** Time of day + geomagnetic activity → colour shift (−cool … +warm) and brightness. */
    static final class Mood {
        final double shift, brightness, kp;
        final String phase;
        double golden;      // 0…1 around sunrise/sunset (build 30 smoke palettes)

        Mood(double shift, double brightness, double kp, String phase) {
            this.shift = shift; this.brightness = brightness; this.kp = kp; this.phase = phase;
        }

        /** the mist for this mood: day green/aqua ↔ golden yellow/orange, night blue/purple;
         *  aurora band from Kp 5 (stronger at night) */
        SmokeGl.Look look() {
            SmokeGl.Look l = phase.equals("night") ? SkyWallpaper.look("Night")
                    : SkyWallpaper.look("Day").toward(SkyWallpaper.look("Golden"), (float) golden);
            l.aurora = (float) (Math.max(0, Math.min(1, (kp - 4) / 3)) * (phase.equals("night") ? 1 : 0.6));
            l.bright = (float) (brightness / 0.8);
            return l;
        }

        @Override public String toString() {
            return String.format("mood %s, Kp %.1f, shift %+.2f, brightness %.2f", phase, kp, shift, brightness);
        }

        /** like now() but Kp from the cache only (no network on the render thread) */
        static Mood now0() { return compute(-1); }

        static Mood now(Context c) { return compute(Kp.get(c)); }

        private static Mood compute(double kpKnown) {
            Calendar cal = Calendar.getInstance();
            double hour = cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60.0;
            // half day length at 40° N from the sun's declination; solar noon ≈ 12:00 + DST
            int doy = cal.get(Calendar.DAY_OF_YEAR);
            double decl = Math.toRadians(23.44) * Math.sin(2 * Math.PI * (284 + doy) / 365.0);
            double cosH = -Math.tan(Math.toRadians(40)) * Math.tan(decl);
            double half = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, cosH)))) / 15.0;
            double noon = 12 + cal.get(Calendar.DST_OFFSET) / 3_600_000.0;
            double rise = noon - half, set = noon + half;
            double toEdge = Math.min(Math.abs(hour - rise), Math.abs(hour - set));
            double shift, bright;
            String phase;
            if (toEdge < 1.0) {                       // golden hours
                shift = 0.30 * (1 - toEdge); bright = 0.80; phase = "golden";
            } else if (hour > rise && hour < set) {    // day
                shift = 0; bright = 0.80; phase = "day";
            } else {                                   // night
                shift = -0.28; bright = 0.55; phase = "night";
            }
            double kp = Math.max(0, kpKnown);
            shift += Math.max(0, Math.min(0.45, (kp - 3) * 0.09));   // Kp 4 → +0.09 … Kp 8 → +0.45
            Mood m = new Mood(shift, bright, kp, phase);
            m.golden = toEdge < 1.0 ? 1 - toEdge : 0;
            return m;
        }
    }

    /** NOAA SWPC planetary K index, cached; 0 (calm) when unknown. */
    static final class Kp {
        private static final String URL_KP = "https://services.swpc.noaa.gov/products/noaa-planetary-k-index.json";

        static double get(Context c) {
            SharedPreferences p = c.getSharedPreferences("sky", Context.MODE_PRIVATE);
            long at = p.getLong("kp_at", 0);
            if (System.currentTimeMillis() - at < 3 * 3600 * 1000L) return p.getFloat("kp", 0);
            double kp = p.getFloat("kp", 0);
            try {
                HttpURLConnection h = (HttpURLConnection) new URL(URL_KP).openConnection();
                h.setConnectTimeout(8000);
                h.setReadTimeout(8000);
                try (InputStream in = h.getInputStream()) {
                    JSONArray rows = new JSONArray(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    Object last = rows.get(rows.length() - 1);
                    kp = last instanceof JSONObject ? ((JSONObject) last).getDouble("Kp")
                            : Double.parseDouble(((JSONArray) last).getString(1));
                }
                p.edit().putFloat("kp", (float) kp).putLong("kp_at", System.currentTimeMillis()).apply();
            } catch (Exception e) {
                // offline / format change: keep the last value, retry in 30 min
                p.edit().putLong("kp_at", System.currentTimeMillis() - 150 * 60 * 1000L).apply();
                Log.i(TAG, "sky: Kp not fetched (" + e.getClass().getSimpleName() + ")");
            }
            return kp;
        }
    }

    /** The flow field and its rendering (Wallpaper.hs subtle-drift-glow). */
    static final class Field {
        // Everforest accents, cool → warm; red only reachable with a warm mood
        static final int[] PALETTE = {0x7fbbb3, 0x83c092, 0xa7c080, 0xdbbc7f, 0xe69875, 0xe67e80};
        static final double SPACING = 15, LINE = 1.2, GAIN = 1.8, SATURATE = 1.9, GLOW = 0.14;

        static Bitmap render(int w, int h, int seed, long nowMs, Mood mood) {
            double scale = Math.min(w, h) / 1080.0;
            double sep = SPACING * scale;
            // the field drifts: 0.25 noise periods per hour, diagonally
            double hours = nowMs / 3_600_000.0;
            double ox = hours * 0.25 * 400 * scale, oy = hours * 0.15 * 400 * scale;
            Noise field = new Noise(seed), drift = new Noise(seed + 1);
            // amplitude: generative-art's perlin2 has gentler slopes than this noise —
            // 0.4 × keeps the original's mostly-upward streaming (1.0 = a sea of eddies)
            double fFreq = 1 / (400 * scale), fAmp = 0.4 * 260 * scale, dFreq = 1 / (900 * scale);
            double dox = hours * 0.08 * 900 * scale;   // colour patches wander slower

            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            c.drawColor(Color.BLACK);

            // glow: low-resolution drift colour, scaled up smoothly
            int gw = Math.max(2, w / 8), gh = Math.max(2, h / 8);
            Bitmap glow = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888);
            for (int gy = 0; gy < gh; gy++) {
                for (int gx = 0; gx < gw; gx++) {
                    double x = (gx + 0.5) * w / gw, y = (gy + 0.5) * h / gh;
                    int col = driftColour(drift, x + dox, y, dFreq, mood.shift);
                    glow.setPixel(gx, gy, fade(col, GLOW * topDim(y, h) * (mood.brightness / 0.8)));
                }
            }
            c.drawBitmap(glow, null, new Rect(0, 0, w, h), new Paint(Paint.FILTER_BITMAP_FLAG));
            glow.recycle();

            // evenly spaced streamlines (Jobard–Lefer): grow from seeds both ways, stop at
            // cells owned by earlier lines
            ArrayList<float[]> lines = new ArrayList<>();
            HashSet<Long> taken = new HashSet<>();
            double cell = sep / 2, step = 2 * scale, maxLen = 2 * Math.max(w, h);
            Random rng = new Random(seed);
            ArrayList<double[]> seeds = new ArrayList<>();
            double g = sep * 0.9;
            for (double y = 0; y < h; y += g)
                for (double x = 0; x < w; x += g)
                    seeds.add(new double[] {x + rng.nextDouble() * g, y + rng.nextDouble() * g});
            java.util.Collections.shuffle(seeds, rng);
            for (double[] s : seeds) {
                if (taken.contains(key(s[0], s[1], cell))) continue;
                float[] fwd = trace(field, s[0], s[1], +1, ox, oy, fFreq, fAmp, step, maxLen, w, h, sep, cell, taken);
                float[] bwd = trace(field, s[0], s[1], -1, ox, oy, fFreq, fAmp, step, maxLen, w, h, sep, cell, taken);
                int n = fwd.length / 2 + bwd.length / 2 - 1;
                if (n < 6) continue;
                float[] pts = new float[n * 2];
                int k = 0;
                for (int i = bwd.length / 2 - 1; i >= 1; i--) { pts[k++] = bwd[2 * i]; pts[k++] = bwd[2 * i + 1]; }
                System.arraycopy(fwd, 0, pts, k, fwd.length);
                for (int i = 0; i < n; i++) taken.add(key(pts[2 * i], pts[2 * i + 1], cell));
                lines.add(pts);
            }

            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStyle(Paint.Style.STROKE);
            for (float[] pts : lines) {
                for (int i = 0; i + 3 < pts.length; i += 2) {
                    float ax = pts[i], ay = pts[i + 1], bx = pts[i + 2], by = pts[i + 3];
                    double t = 1 - ay / h;
                    int col = driftColour(drift, ax + dox, ay, dFreq, mood.shift);
                    p.setColor(fade(col, mood.brightness * topDim(ay, h)));
                    p.setStrokeWidth((float) (LINE * scale * (1.15 - 0.4 * t)));
                    c.drawLine(ax, ay, bx, by, p);
                }
            }
            return bmp;
        }

        /** top 30 % dims towards 35 % so the clock and icons stay readable */
        static double topDim(double y, int h) { return 0.35 + 0.65 * Math.min(1, (y / h) / 0.3); }

        static long key(double x, double y, double cell) {
            long cx = (long) Math.floor(x / cell) + 100_000, cy = (long) Math.floor(y / cell) + 100_000;
            return cx * 1_000_000L + cy;
        }

        /** velocity = upwards + 1.1 × curl of the potential (divergence-free: lines never cross) */
        static void velocity(Noise n, double x, double y, double ox, double oy, double freq, double amp, double[] out) {
            double e = 0.75;
            double px = (x + ox) * freq, py = (y + oy) * freq, d = e * freq;
            double dPdy = (n.fbm(px, py + d) - n.fbm(px, py - d)) * amp / (2 * e);
            double dPdx = (n.fbm(px + d, py) - n.fbm(px - d, py)) * amp / (2 * e);
            out[0] = 1.1 * dPdy;
            out[1] = -1 + 1.1 * -dPdx;
        }

        static float[] trace(Noise n, double x, double y, int dir, double ox, double oy, double freq, double amp,
                             double step, double maxLen, int w, int h, double sep, double cell, HashSet<Long> taken) {
            ArrayList<Float> out = new ArrayList<>();
            out.add((float) x); out.add((float) y);
            double[] k1 = new double[2], k2 = new double[2], k3 = new double[2], k4 = new double[2];
            for (double len = 0; len < maxLen; len += step) {
                // RK4 on the unit direction field: steps of equal arc length
                unit(n, x, y, ox, oy, freq, amp, dir, k1);
                unit(n, x + k1[0] * step / 2, y + k1[1] * step / 2, ox, oy, freq, amp, dir, k2);
                unit(n, x + k2[0] * step / 2, y + k2[1] * step / 2, ox, oy, freq, amp, dir, k3);
                unit(n, x + k3[0] * step, y + k3[1] * step, ox, oy, freq, amp, dir, k4);
                x += step * (k1[0] + 2 * k2[0] + 2 * k3[0] + k4[0]) / 6;
                y += step * (k1[1] + 2 * k2[1] + 2 * k3[1] + k4[1]) / 6;
                if (x < -sep || y < -sep || x > w + sep || y > h + sep) break;
                if (taken.contains(key(x, y, cell))) break;
                out.add((float) x); out.add((float) y);
            }
            float[] a = new float[out.size()];
            for (int i = 0; i < a.length; i++) a[i] = out.get(i);
            return a;
        }

        static void unit(Noise n, double x, double y, double ox, double oy, double freq, double amp, int dir, double[] o) {
            velocity(n, x, y, ox, oy, freq, amp, o);
            double m = Math.hypot(o[0], o[1]);
            if (m < 1e-9) { o[0] = 0; o[1] = 0; return; }
            o[0] = dir * o[0] / m;
            o[1] = dir * o[1] / m;
        }

        /** very low-frequency noise picks a position along the palette; mood shifts it */
        static int driftColour(Noise n, double x, double y, double freq, double shift) {
            double v = n.noise(x * freq, y * freq);
            double u = Math.max(0, Math.min(1, (v * GAIN + 1) / 2));
            // base range = the first five colours (blue … orange), shift moves along all six
            double pos = Math.max(0, Math.min(PALETTE.length - 1.001, u * 4 + shift * 5));
            int i = (int) pos;
            int col = blend(pos - i, PALETTE[i + 1], PALETTE[i]);
            float[] hsv = new float[3];
            Color.colorToHSV(col, hsv);
            hsv[1] = (float) Math.min(1, hsv[1] * SATURATE);
            return Color.HSVToColor(hsv);
        }

        // generative-art (Data.Colour) blends and fades in LINEAR light, then encodes sRGB —
        // doing it on sRGB values made the glow and the lines far too dark
        static final double[] LIN = new double[256];
        static {
            for (int i = 0; i < 256; i++) {
                double v = i / 255.0;
                LIN[i] = v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
            }
        }

        static int enc(double l) {
            l = Math.max(0, Math.min(1, l));
            double v = l <= 0.0031308 ? 12.92 * l : 1.055 * Math.pow(l, 1 / 2.4) - 0.055;
            return (int) Math.round(v * 255);
        }

        /** generative-art's blend: t·a + (1−t)·b (linear light) */
        static int blend(double t, int a, int b) {
            return 0xff000000
                    | enc(t * LIN[(a >> 16) & 255] + (1 - t) * LIN[(b >> 16) & 255]) << 16
                    | enc(t * LIN[(a >> 8) & 255] + (1 - t) * LIN[(b >> 8) & 255]) << 8
                    | enc(t * LIN[a & 255] + (1 - t) * LIN[b & 255]);
        }

        /** fadeToBlack: blend t colour black (linear light) */
        static int fade(int col, double t) {
            t = Math.max(0, Math.min(1, t));
            return 0xff000000 | enc(t * LIN[(col >> 16) & 255]) << 16
                    | enc(t * LIN[(col >> 8) & 255]) << 8 | enc(t * LIN[col & 255]);
        }
    }

    /** Ken Perlin's improved noise (2D), seeded permutation; fbm = 2 octaves, persistence ½. */
    static final class Noise {
        private final int[] perm = new int[512];

        Noise(int seed) {
            int[] p = new int[256];
            for (int i = 0; i < 256; i++) p[i] = i;
            Random r = new Random(seed);
            for (int i = 255; i > 0; i--) { int j = r.nextInt(i + 1); int t = p[i]; p[i] = p[j]; p[j] = t; }
            for (int i = 0; i < 512; i++) perm[i] = p[i & 255];
        }

        double fbm(double x, double y) { return noise(x, y) + 0.5 * noise(2 * x, 2 * y); }

        double noise(double x, double y) {
            int xi = (int) Math.floor(x) & 255, yi = (int) Math.floor(y) & 255;
            double xf = x - Math.floor(x), yf = y - Math.floor(y);
            double u = fade(xf), v = fade(yf);
            int aa = perm[perm[xi] + yi], ab = perm[perm[xi] + yi + 1];
            int ba = perm[perm[xi + 1] + yi], bb = perm[perm[xi + 1] + yi + 1];
            double x1 = lerp(u, grad(aa, xf, yf), grad(ba, xf - 1, yf));
            double x2 = lerp(u, grad(ab, xf, yf - 1), grad(bb, xf - 1, yf - 1));
            return lerp(v, x1, x2);
        }

        private static double fade(double t) { return t * t * t * (t * (t * 6 - 15) + 10); }
        private static double lerp(double t, double a, double b) { return a + t * (b - a); }
        private static double grad(int hash, double x, double y) {
            switch (hash & 7) {
                case 0: return x + y;
                case 1: return -x + y;
                case 2: return x - y;
                case 3: return -x - y;
                case 4: return x;
                case 5: return -x;
                case 6: return y;
                default: return -y;
            }
        }
    }
}
