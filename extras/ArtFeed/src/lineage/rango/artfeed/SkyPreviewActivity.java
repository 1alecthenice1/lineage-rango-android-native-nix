package lineage.rango.artfeed;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The Sky wallpaper's smoke in a window (build 30): the wallpaper picker's settings entry, and how
 * the dev copy is tried without changing the wallpaper. Chips: the live mood ("Now") or one
 * forced (day / golden / night / storm), and a fast mode to watch the flow.
 */
public class SkyPreviewActivity extends Activity {
    private SkyWallpaper.Live live;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        live = new SkyWallpaper.Live(this);
        FrameLayout root = new FrameLayout(this);
        SurfaceView sv = new SurfaceView(this);
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { live.surface(h.getSurface(), w, hh); live.visible(true); }
            @Override public void surfaceDestroyed(SurfaceHolder h) { live.visible(false); live.surfaceGone(); }
        });
        root.addView(sv);

        HorizontalScrollView hs = new HorizontalScrollView(this);
        LinearLayout row = new LinearLayout(this);
        row.setPadding(24, 12, 24, 12);
        String[] names = {"Now", "Day", "Golden", "Night", "Storm", "Fast"};
        for (String n : names) {
            TextView t = new TextView(this);
            t.setText(n);
            t.setTextColor(0xFFD3C6AA);
            t.setTextSize(14);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setPadding(30, 16, 30, 16);
            t.setBackgroundColor(0x99272E33);
            t.setOnClickListener(v -> pick(n, t));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMarginEnd(12);
            row.addView(t, lp);
        }
        hs.addView(row);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        lp.bottomMargin = 120;
        root.addView(hs, lp);
        setContentView(root);
        String export = getIntent().getStringExtra("export");    // "WxH": one still → app files, then finish
        if (export != null) { exportStill(export, getIntent().getStringExtra("mood")); return; }
        String start = getIntent().getStringExtra("mood");
        if (start != null) pick(start, null);
        if (getIntent().getBooleanExtra("fast", false)) live.speedMul = 30;
    }

    private void pick(String n, TextView chip) {
        switch (n) {
            case "Day": case "Golden": case "Night": case "Storm": live.forced = SkyWallpaper.look(n); break;
            case "Fast": live.speedMul = live.speedMul > 1 ? 1 : 30; if (chip != null) chip.setTextColor(live.speedMul > 1 ? 0xFFA7C080 : 0xFFD3C6AA); break;
            default: live.forced = null;
        }
    }

    /** a still of the wallpaper at any size (picker thumbnail, ROM default wallpaper): one GPU frame
     *  into an ImageReader → PNG in the app's files (adb pull /sdcard/Android/data/<pkg>/files/) */
    private void exportStill(String size, String mood) {
        int w = Integer.parseInt(size.split("x")[0]), hh = Integer.parseInt(size.split("x")[1]);
        String m = mood == null ? "Day" : mood;
        // any size: an offscreen surface of that size (ImageReader only provides the window)
        android.media.ImageReader r = android.media.ImageReader.newInstance(w, hh, android.graphics.PixelFormat.RGBA_8888, 3);
        android.os.HandlerThread t = new android.os.HandlerThread("sky-export");
        t.start();
        new android.os.Handler(t.getLooper()).post(() -> {
            try {
                SmokeGl gl = new SmokeGl(r.getSurface());
                gl.resize(w, hh);
                gl.readBack = java.nio.ByteBuffer.allocateDirect(w * hh * 4);
                gl.draw(getIntent().getFloatExtra("t", 100f), 0, SkyWallpaper.look(m));
                java.nio.ByteBuffer px = gl.readBack;
                gl.release();
                android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(w, hh, android.graphics.Bitmap.Config.ARGB_8888);
                px.rewind();
                b.copyPixelsFromBuffer(px);
                android.graphics.Matrix flip = new android.graphics.Matrix();
                flip.postScale(1, -1);                                   // GL rows start at the bottom
                android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(b, 0, 0, w, hh, flip, false);
                java.io.File f = new java.io.File(getExternalFilesDir(null), "sky-" + m + "-" + size + ".png");
                try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) { out.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o); }
                android.util.Log.i("ArtFeed", "sky export: " + f);
            } catch (Throwable e) {
                android.util.Log.w("ArtFeed", "sky export: " + e);
            }
            r.close();
            runOnUiThread(this::finish);
            t.quitSafely();
        });
    }

    @Override protected void onDestroy() { if (live != null) live.quit(); super.onDestroy(); }
}
