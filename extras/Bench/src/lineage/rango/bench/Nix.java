package lineage.rango.bench;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Nix-on-Droid from Bench: RUN_COMMAND (pre-granted to this system app by
 * default-permissions-lineage.rango.bench.xml; Nix-on-Droid's allow-external-apps is set by
 * the phone's Nix configuration) and the TPU embedding server @lineage.rango.tpu-embed — the
 * same EmbeddingGemma 2 server the art feed's search uses (sepolicy 0003: priv apps may
 * connect; the server accepts priv_app peers). "T <text>\n" per text, answered by a
 * little-endian uint32 dimension (0 = failed) + floats. It exits after 10 idle minutes; start()
 * brings it back in ~1 s.
 */
final class Nix {
    private static final String TAG = "Bench";
    static final String PKG = "com.termux.nix";
    private static final String PERMISSION = "com.termux.nix.permission.RUN_COMMAND";
    static final String HOME = "/data/data/com.termux.nix/files/home";
    private static final String EMBED_SOCKET = "lineage.rango.tpu-embed";
    private static long lastEmbedStart = -60_000;

    private Nix() { }

    static boolean installed(Context c) {
        try { c.getPackageManager().getPackageInfo(PKG, 0); return true; }
        catch (PackageManager.NameNotFoundException e) { return false; }
    }

    static boolean permitted(Context c) {
        return c.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    /** ~/.nix-profile/bin/<cmd> args… in the background; false if Nix-on-Droid can't be asked */
    static boolean run(Context c, String cmd, String[] args) {
        if (!installed(c) || !permitted(c)) return false;
        Intent i = new Intent(PKG + ".RUN_COMMAND")
                .setClassName(PKG, "com.termux.app.RunCommandService")
                .putExtra(PKG + ".RUN_COMMAND_PATH", HOME + "/.nix-profile/bin/" + cmd)
                .putExtra(PKG + ".RUN_COMMAND_ARGUMENTS", args)
                .putExtra(PKG + ".RUN_COMMAND_WORKDIR", HOME)
                .putExtra(PKG + ".RUN_COMMAND_BACKGROUND", true);
        try {
            c.startForegroundService(i);
            Log.i(TAG, "asked Nix-on-Droid: " + cmd + " " + (args.length > 0 ? args[0] : ""));
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "RUN_COMMAND: " + e);
            return false;
        }
    }

    // ---- embeddings ----------------------------------------------------------------------
    private static LocalSocket embedSocket() throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(EMBED_SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(60_000);
            return s;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    /** vectors for texts (null entries where it failed); starts the server if needed, waits ≤ 20 s */
    static List<float[]> embed(Context c, List<String> texts) throws IOException {
        IOException last = null;
        for (int t = 0; t < 40; t++) {
            try (LocalSocket s = embedSocket()) {
                OutputStream out = new BufferedOutputStream(s.getOutputStream());
                for (String x : texts) out.write(("T " + x.replace('\n', ' ').replace('\r', ' ') + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                s.shutdownOutput();
                DataInputStream in = new DataInputStream(s.getInputStream());
                List<float[]> res = new ArrayList<>(texts.size());
                for (int k = 0; k < texts.size(); k++) res.add(vector(in));
                return res;
            } catch (IOException e) {
                last = e;
                long now = SystemClock.elapsedRealtime();
                if (now - lastEmbedStart > 30_000) {
                    lastEmbedStart = now;
                    if (!run(c, "tpu-embedd", new String[] {"start", "--quiet"})) throw new IOException("can't start the TPU embedding server (Nix-on-Droid / permission)");
                }
                SystemClock.sleep(500);
            }
        }
        throw last;
    }

    private static float[] vector(DataInputStream in) throws IOException {
        byte[] h = new byte[4];
        in.readFully(h);
        int dim = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (dim <= 0) return null;
        if (dim > 4096) throw new IOException("bad dimension " + dim);
        byte[] b = new byte[dim * 4];
        in.readFully(b);
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        float[] v = new float[dim];
        for (int k = 0; k < dim; k++) v[k] = bb.getFloat();
        return v;
    }
}
