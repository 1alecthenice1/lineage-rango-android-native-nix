package lineage.rango.read;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.service.quicksettings.TileService;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.FileOutputStream;
import java.nio.ByteBuffer;

/**
 * "Read screen" (build 28): a quick-settings tile → Android's screen-capture consent (every
 * time) → one frame of the screen behind it → Read with Claude opens on it. Reads what apps
 * won't let you copy and foreign-language apps. Windows marked secure come out black (Android's
 * rule). The frame is the app's one cache file (screen.jpg), overwritten by the next.
 * Android 14+: a MediaProjection needs a foreground service of type mediaProjection — Grab runs
 * for the second the capture takes.
 */
public final class ScreenCapture {
    private static final String TAG = "ReadClaude";
    private ScreenCapture() { }

    /** the tile */
    public static class Tile extends TileService {
        @Override public void onClick() {
            Intent i = new Intent(this, Start.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
    }

    /** invisible: asks for consent, waits for the frame, opens the reading */
    public static class Start extends Activity {
        static Start current;

        @Override protected void onCreate(Bundle s) {
            super.onCreate(s);
            current = this;
            MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
            startActivityForResult(m.createScreenCaptureIntent(), 1);
        }

        @Override protected void onActivityResult(int req, int res, Intent data) {
            if (res != RESULT_OK || data == null) { finish(); return; }
            startForegroundService(new Intent(this, Grab.class).putExtra("code", res).putExtra("data", data));
        }

        void done(boolean ok) {
            if (ok) startActivity(new Intent(this, ReadActivity.class).setAction(Intent.ACTION_SEND)
                    .putExtra(Intent.EXTRA_STREAM, CaptureProvider.SCREEN_URI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            else Toast.makeText(this, "Couldn't capture the screen", Toast.LENGTH_SHORT).show();
            finish();
        }

        @Override protected void onDestroy() { if (current == this) current = null; super.onDestroy(); }
    }

    /** foreground service (type mediaProjection) that takes one frame */
    public static class Grab extends Service {
        private MediaProjection mp;
        private VirtualDisplay vd;
        private ImageReader reader;
        private final Handler h = new Handler(Looper.getMainLooper());
        private boolean taken;

        @Override public IBinder onBind(Intent i) { return null; }

        @Override public int onStartCommand(Intent intent, int flags, int id) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm.getNotificationChannel("capture") == null)
                nm.createNotificationChannel(new NotificationChannel("capture", "Screen capture", NotificationManager.IMPORTANCE_LOW));
            Notification n = new Notification.Builder(this, "capture").setSmallIcon(android.R.drawable.ic_menu_camera)
                    .setContentTitle("Reading the screen…").build();
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            try {
                Intent data = intent.getParcelableExtra("data", Intent.class);
                mp = getSystemService(MediaProjectionManager.class).getMediaProjection(intent.getIntExtra("code", 0), data);
                mp.registerCallback(new MediaProjection.Callback() { @Override public void onStop() { cleanup(); } }, h);
            } catch (Exception e) {
                Log.w(TAG, "projection: " + e);
                finish(false);
                return START_NOT_STICKY;
            }
            // let the consent dialog fade out first
            h.postDelayed(this::capture, 450);
            return START_NOT_STICKY;
        }

        private void capture() {
            DisplayMetrics dm = new DisplayMetrics();
            getSystemService(WindowManager.class).getDefaultDisplay().getRealMetrics(dm);
            int w = dm.widthPixels, ht = dm.heightPixels;
            reader = ImageReader.newInstance(w, ht, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(r -> {
                if (taken) return;
                Image img = r.acquireLatestImage();
                if (img == null) return;
                taken = true;
                boolean ok = false;
                try {
                    Image.Plane p = img.getPlanes()[0];
                    ByteBuffer buf = p.getBuffer();
                    int rowPad = p.getRowStride() - p.getPixelStride() * w;
                    Bitmap b = Bitmap.createBitmap(w + rowPad / p.getPixelStride(), ht, Bitmap.Config.ARGB_8888);
                    b.copyPixelsFromBuffer(buf);
                    Bitmap crop = Bitmap.createBitmap(b, 0, 0, w, ht);
                    try (FileOutputStream out = new FileOutputStream(CaptureProvider.screenFile(this))) {
                        ok = crop.compress(Bitmap.CompressFormat.JPEG, 95, out);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "capture: " + e);
                } finally {
                    img.close();
                }
                finish(ok);
            }, h);
            vd = mp.createVirtualDisplay("read-screen", w, ht, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, h);
            h.postDelayed(() -> { if (!taken) { taken = true; finish(false); } }, 4000);
        }

        private void finish(boolean ok) {
            cleanup();
            Start s = Start.current;
            if (s != null) s.runOnUiThread(() -> s.done(ok));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }

        private void cleanup() {
            if (vd != null) { vd.release(); vd = null; }
            if (reader != null) { reader.close(); reader = null; }
            if (mp != null) { MediaProjection m = mp; mp = null; m.stop(); }
        }
    }
}
