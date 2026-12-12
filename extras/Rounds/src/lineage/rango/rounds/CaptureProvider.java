package lineage.rango.rounds;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** "Photo": the camera app writes the sheet into one file in this app's cache (granted per request,
 *  not exported, no gallery entry); the app deletes it as soon as it has been decoded. */
public class CaptureProvider extends ContentProvider {
    static Uri uri(Context c) { return Uri.parse("content://" + c.getPackageName() + ".capture/sheet.jpg"); }

    static File file(Context c) { return new File(c.getCacheDir(), "sheet.jpg"); }

    @Override public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"/sheet.jpg".equals(uri.getPath())) throw new FileNotFoundException(uri.toString());
        boolean w = mode.contains("w");
        return ParcelFileDescriptor.open(file(getContext()), ParcelFileDescriptor.parseMode(w ? "rwt" : "r") | (w ? ParcelFileDescriptor.MODE_CREATE : 0));
    }

    @Override public String getType(Uri uri) { return "image/jpeg"; }

    @Override
    public Cursor query(Uri uri, String[] projection, String sel, String[] args, String order) {
        MatrixCursor c = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[] {"sheet.jpg", file(getContext()).length()});
        return c;
    }

    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
