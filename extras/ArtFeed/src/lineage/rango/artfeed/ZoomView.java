package lineage.rango.artfeed;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Full-screen view of one work: pinch to zoom (up to 8×), drag to pan, double-tap to
 * zoom in / back, single tap shows or hides the caption, ✕ or Back closes. Shows the
 * card image at once, then the large rendition (the wallpaper one) unless the network
 * is metered.
 */
final class ZoomView extends FrameLayout {
    interface Closer { void close(); }

    private static final float MAX_ZOOM = 8f, DOUBLE_TAP_ZOOM = 2.5f;
    private static final int MAX_SIDE = 3000;   // decoded size cap (memory)

    private final Image image;
    private final LinearLayout caption;
    private final TextView close, status;
    private final Artwork art;
    private volatile boolean closed;

    ZoomView(Context ctx, Artwork art, Bitmap first, Closer closer) {
        super(ctx);
        this.art = art;
        setBackgroundColor(0xF2000000);
        setClickable(true);   // nothing reaches the feed underneath
        image = new Image(ctx);
        image.setBitmap(first);
        addView(image, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        caption = new LinearLayout(ctx);
        caption.setOrientation(LinearLayout.VERTICAL);
        caption.setBackgroundColor(0x99000000);
        caption.setPadding(dp(20), dp(14), dp(20), dp(18));
        TextView title = text(17, FeedView.FG, true);
        title.setText(art.title);
        title.setMaxLines(3);
        caption.addView(title);
        String by = art.byline();
        if (!by.isEmpty()) {
            TextView b = text(14, FeedView.GREY, false);
            b.setText(by);
            caption.addView(b);
        }
        TextView credit = text(13, FeedView.GREY, false);
        credit.setText(art.museum + " · " + art.rights);
        caption.addView(credit);
        status = text(12, FeedView.GREY, false);
        caption.addView(status);
        addView(caption, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));

        close = text(22, FeedView.FG, true);
        close.setText("✕");
        close.setGravity(Gravity.CENTER);
        close.setBackground(round(0x99000000));
        close.setOnClickListener(v -> closer.close());
        LayoutParams cp = new LayoutParams(dp(48), dp(48), Gravity.TOP | Gravity.END);
        cp.setMargins(0, dp(12), dp(12), 0);
        addView(close, cp);

        loadLarge();
    }

    /** Stops the large download from landing after the view is gone. */
    void dispose() { closed = true; }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        android.graphics.Insets bars = insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        ((LayoutParams) close.getLayoutParams()).topMargin = bars.top + dp(12);
        caption.setPadding(dp(20), dp(14), dp(20), dp(18) + bars.bottom);
        close.requestLayout();
        return insets;
    }

    private void loadLarge() {
        boolean metered = ImageLoader.onMeteredNetwork();
        if (metered || art.largeUrl.equals(art.imageUrl)) {
            status.setText(metered ? "Mobile data: card-size image" : "");
            status.setVisibility(metered ? VISIBLE : GONE);
            return;
        }
        status.setText("Loading full size…");
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            Bitmap b = null;
            try {
                byte[] data = Sources.get(art.largeUrl);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                int sample = 1;
                while (Math.max(o.outWidth, o.outHeight) / sample > MAX_SIDE) sample *= 2;
                o = new BitmapFactory.Options();
                o.inSampleSize = sample;
                b = BitmapFactory.decodeByteArray(data, 0, data.length, o);
            } catch (Exception | OutOfMemoryError e) {
                Log.w(OverlayService.TAG, "zoom image " + e);
            }
            Bitmap fb = b;
            main.post(() -> {
                if (closed) return;
                if (fb != null) {
                    image.setBitmap(fb);
                    status.setVisibility(GONE);
                } else {
                    status.setText("Full size unavailable — showing the card image");
                }
            });
        }, "artfeed-zoom").start();
    }

    /** Draws the bitmap through a matrix: fit-centre × user zoom, pan clamped to the edges. */
    private final class Image extends View {
        private Bitmap bitmap;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Matrix m = new Matrix();
        private float zoom = 1f, tx, ty;   // zoom relative to fit; translation in px
        private final ScaleGestureDetector scaler;
        private final GestureDetector gestures;

        Image(Context ctx) {
            super(ctx);
            scaler = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector d) {
                    zoomBy(d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                    return true;
                }
            });
            gestures = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) { return true; }

                @Override
                public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                    tx -= dx;
                    ty -= dy;
                    clamp();
                    invalidate();
                    return true;
                }

                @Override
                public boolean onDoubleTap(MotionEvent e) {
                    float target = zoom > 1.05f ? 1f : DOUBLE_TAP_ZOOM;
                    zoomBy(target / zoom, e.getX(), e.getY());
                    return true;
                }

                @Override
                public boolean onSingleTapConfirmed(MotionEvent e) {
                    int v = caption.getVisibility() == VISIBLE ? GONE : VISIBLE;
                    caption.setVisibility(v);
                    close.setVisibility(v);
                    return true;
                }
            });
        }

        void setBitmap(Bitmap b) {
            // keep the same view of the work when the sharper image replaces the card one
            bitmap = b;
            clamp();
            invalidate();
        }

        private float fit() {
            if (bitmap == null || getWidth() == 0) return 1f;
            return Math.min((float) getWidth() / bitmap.getWidth(),
                    (float) getHeight() / bitmap.getHeight());
        }

        private void zoomBy(float f, float fx, float fy) {
            float nz = Math.max(1f, Math.min(MAX_ZOOM, zoom * f));
            f = nz / zoom;
            // keep the point under the fingers in place (translation is from the centre)
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            tx = (tx - (fx - cx)) * f + (fx - cx);
            ty = (ty - (fy - cy)) * f + (fy - cy);
            zoom = nz;
            clamp();
            invalidate();
        }

        private void clamp() {
            if (bitmap == null) return;
            float s = fit() * zoom;
            float w = bitmap.getWidth() * s, h = bitmap.getHeight() * s;
            float mx = Math.max(0, (w - getWidth()) / 2f), my = Math.max(0, (h - getHeight()) / 2f);
            tx = Math.max(-mx, Math.min(mx, tx));
            ty = Math.max(-my, Math.min(my, ty));
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            clamp();
        }

        @Override
        protected void onDraw(Canvas c) {
            if (bitmap == null) return;
            float s = fit() * zoom;
            m.reset();
            m.postTranslate(-bitmap.getWidth() / 2f, -bitmap.getHeight() / 2f);
            m.postScale(s, s);
            m.postTranslate(getWidth() / 2f + tx, getHeight() / 2f + ty);
            c.drawBitmap(bitmap, m, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN && getParent() != null) {
                // the feed's swipe-to-close must not take a pan
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            scaler.onTouchEvent(e);
            gestures.onTouchEvent(e);
            return true;
        }
    }

    private TextView text(float sp, int color, boolean bold) {
        TextView t = new TextView(getContext());
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private static android.graphics.drawable.GradientDrawable round(int color) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
