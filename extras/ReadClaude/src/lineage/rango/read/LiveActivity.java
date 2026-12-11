package lineage.rango.read;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageDecoder;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.Executors;

/**
 * Live camera (build 28): the TPU detector marks writing in the camera picture as you point the
 * phone (~6 frames a second go to art-ask's "detect" — no Claude), tap a box to read just that
 * (a full-resolution photo, cropped to the box, read as a zoomed-in part), or read the whole view.
 * Frames stay in memory; only the photo you read is written (the app's one cache file live.jpg).
 */
public class LiveActivity extends Activity {
    private static final String TAG = "ReadClaude";
    private static final long FRAME_MS = 160;

    private TextureView tv;
    private Overlay overlay;
    private TextView status;
    private HandlerThread bgThread;
    private Handler bg;
    private CameraDevice cam;
    private CameraCaptureSession session;
    private ImageReader analysis, still;
    private Size previewSize;
    private int sensorOrientation;
    private volatile boolean inFlight, capturing;
    private volatile long lastSent;
    private volatile float[][] boxes = new float[0][];   // normalized [0,1] in the sensor frame
    private final RectF shown = new RectF();             // where the upright picture is in the view
    private final java.util.concurrent.ExecutorService detector = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle s) {
        super.onCreate(s);
        setContentView(layout());
    }

    @Override
    protected void onResume() {
        super.onResume();
        bgThread = new HandlerThread("read-live");
        bgThread.start();
        bg = new Handler(bgThread.getLooper());
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, 1);
            return;
        }
        if (tv.isAvailable()) open(); else tv.setSurfaceTextureListener(surface);
    }

    @Override
    protected void onPause() {
        close();
        if (bgThread != null) { bgThread.quitSafely(); bgThread = null; }
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        tv.post(this::transform);           // rotation / fold: same camera, new geometry
    }

    @Override
    protected void onDestroy() {
        detector.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
            if (tv.isAvailable()) open(); else tv.setSurfaceTextureListener(surface);
        } else {
            Toast.makeText(this, "The live view needs the camera", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private final TextureView.SurfaceTextureListener surface = new TextureView.SurfaceTextureListener() {
        @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { open(); }
        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { transform(); }
        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { return true; }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
    };

    // ---- camera ----------------------------------------------------------------------------
    private void open() {
        if (cam != null || bg == null) return;
        try {
            CameraManager cm = getSystemService(CameraManager.class);
            String id = null;
            for (String c : cm.getCameraIdList()) {
                Integer f = cm.getCameraCharacteristics(c).get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == CameraCharacteristics.LENS_FACING_BACK) { id = c; break; }
            }
            if (id == null) { status("No back camera"); return; }
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            previewSize = pick43(map.getOutputSizes(SurfaceTexture.class), 1600);
            Size a = pick43(map.getOutputSizes(ImageFormat.YUV_420_888), 1000);
            Size j = Collections.max(Arrays.asList(map.getOutputSizes(ImageFormat.JPEG)),
                    (x, y) -> Long.compare((long) x.getWidth() * x.getHeight(), (long) y.getWidth() * y.getHeight()));
            analysis = ImageReader.newInstance(a.getWidth(), a.getHeight(), ImageFormat.YUV_420_888, 2);
            analysis.setOnImageAvailableListener(this::onFrame, bg);
            still = ImageReader.newInstance(j.getWidth(), j.getHeight(), ImageFormat.JPEG, 1);
            still.setOnImageAvailableListener(this::onStill, bg);
            transform();
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) { cam = d; startSession(); }
                @Override public void onDisconnected(CameraDevice d) { d.close(); cam = null; }
                @Override public void onError(CameraDevice d, int e) { d.close(); cam = null; status("Camera error " + e); }
            }, bg);
        } catch (CameraAccessException | RuntimeException e) {   // incl. SecurityException
            Log.w(TAG, "camera: " + e);
            status("The camera can't be opened");
        }
    }

    /** the largest 4:3 size whose long edge is ≤ max (falls back to the smallest) */
    private static Size pick43(Size[] sizes, int max) {
        Size best = null;
        for (Size s : sizes) {
            if (Math.abs(s.getWidth() * 3 - s.getHeight() * 4) > s.getHeight() / 20 || Math.max(s.getWidth(), s.getHeight()) > max) continue;
            if (best == null || s.getWidth() > best.getWidth()) best = s;
        }
        if (best != null) return best;
        Size min = sizes[0];
        for (Size s : sizes) if ((long) s.getWidth() * s.getHeight() < (long) min.getWidth() * min.getHeight()) min = s;
        return min;
    }

    private void startSession() {
        try {
            SurfaceTexture st = tv.getSurfaceTexture();
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface view = new Surface(st);
            CaptureRequest.Builder rb = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            rb.addTarget(view);
            rb.addTarget(analysis.getSurface());
            rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            CaptureRequest repeating = rb.build();
            cam.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Arrays.asList(new OutputConfiguration(view), new OutputConfiguration(analysis.getSurface()), new OutputConfiguration(still.getSurface())),
                    Executors.newSingleThreadExecutor(), new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try { s.setRepeatingRequest(repeating, null, bg); } catch (Exception e) { Log.w(TAG, "preview: " + e); }
                            status("Point at writing — tap a box to read it");
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) { status("The camera can't start"); }
                    }));
        } catch (Exception e) {
            Log.w(TAG, "session: " + e);
            status("The camera can't start");
        }
    }

    private void close() {
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        session = null;
        if (cam != null) { cam.close(); cam = null; }
        if (analysis != null) { analysis.close(); analysis = null; }
        if (still != null) { still.close(); still = null; }
    }

    /** clockwise rotation from the sensor frame to the upright picture the user sees */
    private int rotation() {
        int d = getDisplay() == null ? 0 : getDisplay().getRotation() * 90;
        return (sensorOrientation - d + 360) % 360;
    }

    /** show the upright picture fitted in the view (letterboxed) and remember where it is */
    private void transform() {
        if (previewSize == null) return;
        runOnUiThread(() -> {
            float vw = tv.getWidth(), vh = tv.getHeight();
            if (vw == 0 || vh == 0) return;
            int r = rotation(), dr = getDisplay() == null ? 0 : getDisplay().getRotation();
            float pw = previewSize.getWidth(), ph = previewSize.getHeight();
            float iw = r % 180 == 90 ? ph : pw, ih = r % 180 == 90 ? pw : ph;
            float s = Math.min(vw / iw, vh / ih), fw = iw * s, fh = ih * s, cx = vw / 2, cy = vh / 2;
            Matrix m = new Matrix();
            if (dr == Surface.ROTATION_90 || dr == Surface.ROTATION_270) {
                RectF view = new RectF(0, 0, vw, vh), buf = new RectF(0, 0, ph, pw);
                buf.offset(cx - buf.centerX(), cy - buf.centerY());
                m.setRectToRect(view, buf, Matrix.ScaleToFit.FILL);
                float sc = Math.min(vh / ph, vw / pw);
                m.postScale(sc, sc, cx, cy);
                m.postRotate(90 * (dr - 2), cx, cy);
            } else {
                m.setScale(fw / vw, fh / vh, cx, cy);
                if (dr == Surface.ROTATION_180) m.postRotate(180, cx, cy);
            }
            tv.setTransform(m);
            shown.set(cx - fw / 2, cy - fh / 2, cx + fw / 2, cy + fh / 2);
            overlay.invalidate();
        });
    }

    // ---- detection ---------------------------------------------------------------------------
    private void onFrame(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        long now = System.currentTimeMillis();
        if (inFlight || capturing || now - lastSent < FRAME_MS) { img.close(); return; }
        byte[] jpeg;
        int w = img.getWidth(), h = img.getHeight();
        try { jpeg = jpegOf(img); } finally { img.close(); }
        inFlight = true;
        lastSent = now;
        detector.execute(() -> {
            float[][] got = Ask.detect(this, jpeg);
            inFlight = false;
            if (got == null) { status("Starting the text detector…"); return; }
            float[][] n = new float[got.length][];
            for (int k = 0; k < got.length; k++) n[k] = new float[] {got[k][0] / w, got[k][1] / h, got[k][2] / w, got[k][3] / h};
            boxes = n;
            runOnUiThread(() -> {
                overlay.invalidate();
                status(n.length == 0 ? "No writing in view" : "Tap a box to read it — or read the whole view");
            });
        });
    }

    /** YUV_420_888 → NV21 → JPEG (q75) for the detector */
    private static byte[] jpegOf(Image img) {
        int w = img.getWidth(), h = img.getHeight();
        byte[] nv21 = new byte[w * h * 3 / 2];
        Image.Plane[] p = img.getPlanes();
        ByteBuffer y = p[0].getBuffer(), u = p[1].getBuffer(), v = p[2].getBuffer();
        int yr = p[0].getRowStride(), ur = p[1].getRowStride(), up = p[1].getPixelStride();
        for (int row = 0; row < h; row++) { y.position(row * yr); y.get(nv21, row * w, w); }
        int o = w * h;
        for (int row = 0; row < h / 2; row++)
            for (int col = 0; col < w / 2; col++) {
                int i = row * ur + col * up;
                nv21[o++] = v.get(i);
                nv21[o++] = u.get(i);
            }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), 75, out);
        return out.toByteArray();
    }

    // ---- reading --------------------------------------------------------------------------
    private float[] pendingCrop;   // upright normalized box to cut from the still, or null = whole view

    /** sensor-normalized box → upright-normalized box */
    private float[] upright(float[] b) {
        int r = rotation();
        float x0 = b[0], y0 = b[1], x1 = b[2], y1 = b[3];
        switch (r) {
            case 90: return new float[] {1 - y1, x0, 1 - y0, x1};
            case 180: return new float[] {1 - x1, 1 - y1, 1 - x0, 1 - y0};
            case 270: return new float[] {y0, 1 - x1, y1, 1 - x0};
            default: return new float[] {x0, y0, x1, y1};
        }
    }

    private RectF onScreen(float[] u) {
        return new RectF(shown.left + u[0] * shown.width(), shown.top + u[1] * shown.height(),
                shown.left + u[2] * shown.width(), shown.top + u[3] * shown.height());
    }

    private void tapped(float x, float y) {
        float slop = 14 * getResources().getDisplayMetrics().density;
        float[] best = null;
        double bestD = 48 * getResources().getDisplayMetrics().density;
        for (float[] b : boxes) {
            float[] u = upright(b);
            RectF rr = onScreen(u);
            rr.inset(-slop, -slop);
            if (rr.contains(x, y)) { best = u; break; }
            double d = Math.hypot(x - rr.centerX(), y - rr.centerY());
            if (d < bestD) { bestD = d; best = u; }
        }
        if (best != null) capture(best);
    }

    private void capture(float[] uprightBox) {
        if (cam == null || session == null || capturing) return;
        capturing = true;
        pendingCrop = uprightBox;
        status("Taking the photo…");
        try {
            CaptureRequest.Builder rb = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            rb.addTarget(still.getSurface());
            rb.set(CaptureRequest.JPEG_ORIENTATION, rotation());       // EXIF: ImageDecoder uprights it
            rb.set(CaptureRequest.JPEG_QUALITY, (byte) 95);
            rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            session.capture(rb.build(), null, bg);
        } catch (Exception e) {
            capturing = false;
            Log.w(TAG, "still: " + e);
            status("The photo failed");
        }
    }

    private void onStill(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        byte[] data;
        try {
            ByteBuffer b = img.getPlanes()[0].getBuffer();
            data = new byte[b.remaining()];
            b.get(data);
        } finally {
            img.close();
        }
        float[] crop = pendingCrop;
        try {
            Bitmap full = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data)),
                    (d, info, src) -> d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE));
            Bitmap out = full;
            if (crop != null) {
                int W = full.getWidth(), H = full.getHeight();
                float bw = (crop[2] - crop[0]) * W, bh = (crop[3] - crop[1]) * H;
                float padX = Math.max(bw * 0.06f, bh * 0.5f), padY = bh * 0.35f;
                int x0 = Math.max(0, (int) (crop[0] * W - padX)), y0 = Math.max(0, (int) (crop[1] * H - padY));
                int x1 = Math.min(W, (int) (crop[2] * W + padX)), y1 = Math.min(H, (int) (crop[3] * H + padY));
                if (x1 - x0 >= 16 && y1 - y0 >= 16) out = Bitmap.createBitmap(full, x0, y0, x1 - x0, y1 - y0);
            }
            try (FileOutputStream f = new FileOutputStream(CaptureProvider.liveFile(this))) {
                out.compress(Bitmap.CompressFormat.JPEG, 95, f);
            }
            boolean isCrop = crop != null && out != full;
            runOnUiThread(() -> {
                capturing = false;
                startActivity(new Intent(this, ReadActivity.class).setAction(Intent.ACTION_SEND)
                        .putExtra(Intent.EXTRA_STREAM, CaptureProvider.LIVE_URI).putExtra("crop", isCrop));
            });
        } catch (Exception e) {
            Log.w(TAG, "still decode: " + e);
            capturing = false;
            status("The photo failed");
        }
    }

    // ---- views ---------------------------------------------------------------------------------
    private void status(String s) { runOnUiThread(() -> status.setText(s)); }

    private final class Overlay extends View {
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG);

        Overlay(Context c) {
            super(c);
            float dp = getResources().getDisplayMetrics().density;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(2.5f * dp);
            stroke.setColor(ReadActivity.GREEN);
            fill.setColor(0x33A7C080);
            setOnTouchListener((v, e) -> {
                if (e.getAction() == MotionEvent.ACTION_UP) { tapped(e.getX(), e.getY()); v.performClick(); }
                return true;
            });
        }

        @Override protected void onDraw(Canvas c) {
            float r = 6 * getResources().getDisplayMetrics().density;
            for (float[] b : boxes) {
                RectF rr = onScreen(upright(b));
                c.drawRoundRect(rr, r, r, fill);
                c.drawRoundRect(rr, r, r, stroke);
            }
        }
    }

    private View layout() {
        float dp = getResources().getDisplayMetrics().density;
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        tv = new TextureView(this);
        root.addView(tv, new FrameLayout.LayoutParams(-1, -1));
        overlay = new Overlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xCC2D353B);
        panel.setPadding((int) (16 * dp), (int) (10 * dp), (int) (16 * dp), (int) (12 * dp));
        status = new TextView(this);
        status.setTextColor(ReadActivity.FG);
        status.setTextSize(15);
        status.setText("Opening the camera…");
        panel.addView(status);
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, (int) (8 * dp), 0, 0);
        Button whole = button("Read whole view", dp);
        whole.setOnClickListener(v -> capture(null));
        row.addView(whole);
        Button closeB = button("Close", dp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart((int) (8 * dp));
        closeB.setOnClickListener(v -> finish());
        row.addView(closeB, lp);
        panel.addView(row);
        FrameLayout.LayoutParams pl = new FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        root.addView(panel, pl);
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            android.graphics.Insets i = ins.getInsets(android.view.WindowInsets.Type.systemBars());
            panel.setPadding((int) (16 * dp), (int) (10 * dp), (int) (16 * dp), (int) (12 * dp) + i.bottom);
            return ins;
        });
        return root;
    }

    private Button button(String label, float dp) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(ReadActivity.FG);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ReadActivity.BG_CARD);
        bg.setCornerRadius(18 * dp);
        b.setBackground(bg);
        b.setPadding((int) (16 * dp), 0, (int) (16 * dp), 0);
        b.setMinHeight((int) (40 * dp));
        b.setMinimumHeight((int) (40 * dp));
        return b;
    }
}
