package lineage.rango.read;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

import java.io.FileNotFoundException;

/**
 * The camera's Read mode (Aperture patch, build 28) talks to Read with Claude here:
 *   call("detect", bundle{jpeg})  → bundle{boxes: float[] x0,y0,x1,y1 in the frame's pixels}
 *                                    (TPU detector through art-ask, no Claude) or no "boxes"
 *   openFile("…/stash", "w")       → the photo to read (written into live.jpg; files can be
 *                                    larger than a binder call allows)
 * then Aperture opens ReadActivity on live.jpg. Guarded by the signature permission
 * lineage.rango.read.permission.CAMERA_READ: only apps signed with the same release key
 * (Aperture in this ROM) may call it.
 */
public class CameraBridge extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!"detect".equals(method) || extras == null) return null;
        byte[] jpeg = extras.getByteArray("jpeg");
        if (jpeg == null || jpeg.length == 0 || jpeg.length > 2 * 1024 * 1024) return null;
        float[][] b = Ask.detect(getContext(), jpeg);
        Bundle out = new Bundle();
        if (b == null) return out;                        // server starting: no "boxes" yet
        float[] flat = new float[b.length * 4];
        for (int k = 0; k < b.length; k++) System.arraycopy(b[k], 0, flat, 4 * k, 4);
        out.putFloatArray("boxes", flat);
        return out;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"/stash".equals(uri.getPath()) || !mode.contains("w")) throw new FileNotFoundException(uri.toString());
        return ParcelFileDescriptor.open(CaptureProvider.liveFile(getContext()),
                ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE);
    }

    @Override public String getType(Uri uri) { return "image/jpeg"; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
