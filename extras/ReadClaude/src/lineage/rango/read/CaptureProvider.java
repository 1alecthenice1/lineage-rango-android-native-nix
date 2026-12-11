package lineage.rango.read;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * "Take a photo": the camera app writes into one file in this app's cache through
 * content://lineage.rango.read.capture/photo.jpg (granted per request with
 * FLAG_GRANT_WRITE_URI_PERMISSION). Not exported; no gallery entry, no storage permission.
 * The file is overwritten by the next photo.
 */
public class CaptureProvider extends ContentProvider {
    static final Uri URI = Uri.parse("content://lineage.rango.read.capture/photo.jpg");
    /** "Read screen" (ScreenCapture): the last screenshot, same rules */
    static final Uri SCREEN_URI = Uri.parse("content://lineage.rango.read.capture/screen.jpg");

    static File file(android.content.Context c) { return new File(c.getCacheDir(), "photo.jpg"); }
    static File screenFile(android.content.Context c) { return new File(c.getCacheDir(), "screen.jpg"); }
    /** live camera: the tapped region (or the whole view), same rules */
    static final Uri LIVE_URI = Uri.parse("content://lineage.rango.read.capture/live.jpg");
    static File liveFile(android.content.Context c) { return new File(c.getCacheDir(), "live.jpg"); }

    @Override public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = "/photo.jpg".equals(uri.getPath()) ? file(getContext())
                : "/screen.jpg".equals(uri.getPath()) ? screenFile(getContext())
                : "/live.jpg".equals(uri.getPath()) ? liveFile(getContext()) : null;
        if (f == null) throw new FileNotFoundException(uri.toString());
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(
                mode.contains("w") ? "rwt" : "r") | (mode.contains("w") ? ParcelFileDescriptor.MODE_CREATE : 0));
    }

    @Override public String getType(Uri uri) { return "image/jpeg"; }

    // some camera apps ask for the name/size before writing
    @Override
    public Cursor query(Uri uri, String[] projection, String sel, String[] args, String order) {
        File f = "/screen.jpg".equals(uri.getPath()) ? screenFile(getContext()) : file(getContext());
        MatrixCursor c = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[] {f.getName(), f.length()});
        return c;
    }

    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
