package lineage.rango.nixbridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Read-only files for `droid share`: the client sends the bytes over the bridge socket,
 * Server stores them in cache/share/<random token>/<name>, and the share sheet's target
 * gets content://<package>.share/<token>/<name> with a one-off read grant. Not exported:
 * only apps holding such a grant can open a file, and nothing can write. Copies older
 * than a day are removed at the next share.
 */
public final class ShareProvider extends ContentProvider {
    static String authority(Context c) { return c.getPackageName() + ".share"; }

    static File dir(Context c) { return new File(c.getCacheDir(), "share"); }

    static String mime(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (m != null) return m;
        switch (ext) {
            case "log": case "txt": case "md": case "nix": case "sh": case "py": case "c": case "h":
            case "conf": case "toml": case "yaml": case "yml": case "csv":
                return "text/plain";
            default:
                return "application/octet-stream";
        }
    }

    @Override
    public boolean onCreate() { return true; }

    private File file(Uri uri) throws FileNotFoundException {
        List<String> seg = uri.getPathSegments();
        if (seg.size() != 2 || !seg.get(0).matches("[0-9a-f]{32}") || seg.get(1).contains("/")) {
            throw new FileNotFoundException("no such shared file");
        }
        File base = dir(getContext());
        File f = new File(new File(base, seg.get(0)), seg.get(1));
        try {
            if (!f.getCanonicalPath().startsWith(base.getCanonicalPath() + "/") || !f.isFile()) {
                throw new FileNotFoundException("no such shared file");
            }
        } catch (IOException e) {
            throw new FileNotFoundException("no such shared file");
        }
        return f;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        File f;
        try {
            f = file(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        String[] cols = projection != null ? projection : new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
        }
        c.addRow(row);
        return c;
    }

    @Override
    public String getType(Uri uri) {
        List<String> seg = uri.getPathSegments();
        return seg.size() == 2 ? mime(seg.get(1)) : null;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("shared files are read-only");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }

    @Override
    public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }

    @Override
    public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
