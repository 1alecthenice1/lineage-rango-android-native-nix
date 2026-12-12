package lineage.rango.rounds;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;

/**
 * Sheets photographed where there is no signal: kept as JPEGs in this app's private storage (no gallery, no
 * backup), oldest first, until the board has read them and the round was saved or discarded.
 */
final class Queue {
    static final int MOST = 20;

    private Queue() { }

    private static File dir(Context c) { return new File(c.getFilesDir(), "waiting"); }

    static File[] list(Context c) {
        File[] f = dir(c).listFiles((d, n) -> n.endsWith(".jpg"));
        if (f == null) return new File[0];
        Arrays.sort(f);                                  // the name is the time it was taken
        return f;
    }

    /** null = couldn't be kept */
    static File add(Context c, byte[] jpeg) {
        File d = dir(c);
        if (list(c).length >= MOST || !d.isDirectory() && !d.mkdirs()) return null;
        File f = new File(d, System.currentTimeMillis() + ".jpg"), t = new File(d, "new.part");
        try (FileOutputStream o = new FileOutputStream(t)) {
            o.write(jpeg);
            o.getFD().sync();
        } catch (IOException e) {
            Log.w(Board.TAG, "queue: " + e);
            return null;
        }
        return t.renameTo(f) ? f : null;
    }

    static byte[] read(File f) {
        try { return Files.readAllBytes(f.toPath()); } catch (IOException e) { return null; }
    }

    static void remove(File f) {
        if (f != null && f.exists() && !f.delete()) Log.w(Board.TAG, "queue: not deleted");
    }
}
