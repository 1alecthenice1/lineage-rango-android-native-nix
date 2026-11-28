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
 * "Sky" live wallpaper (build 19): the boot logo's flow field as the phone wallpaper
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

        @Override
        public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            thread = new HandlerThread("sky-wallpaper");
            thread.start();
            handler = new Handler(thread.getLooper());
        }

        @Override
        public void onDestroy() {
            handler.removeCallbacksAndMessages(null);
            thread.quitSafely();
            super.onDestroy();
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int w, int h) {
            width = w;
            height = h;
            handler.removeCallbacks(tick);
            handler.post(tick);
        }

        @Override
        public void onVisibilityChanged(boolean v) {
            visible = v;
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
            if (width <= 0 || height <= 0) return;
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

    /** Time of day + geomagnetic activity → colour shift (−cool … +warm) and brightness. */
    static final class Mood {
        final double shift, brightness, kp;
        final String phase;

        Mood(double shift, double brightness, double kp, String phase) {
            this.shift = shift; this.brightness = brightness; this.kp = kp; this.phase = phase;
        }

        @Override public String toString() {
            return String.format("mood %s, Kp %.1f, shift %+.2f, brightness %.2f", phase, kp, shift, brightness);
        }

        static Mood now(Context c) {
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
            double kp = Kp.get(c);
            shift += Math.max(0, Math.min(0.45, (kp - 3) * 0.09));   // Kp 4 → +0.09 … Kp 8 → +0.45
            return new Mood(shift, bright, kp, phase);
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
