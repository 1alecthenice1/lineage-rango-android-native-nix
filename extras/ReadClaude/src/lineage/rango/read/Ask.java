package lineage.rango.read;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * Client for art-ask in Nix-on-Droid (phone/art-ask.py, context "photo"), the same server the
 * art feed uses, as its own instance: `art-askd start TOKEN 0 read` through Nix-on-Droid's
 * RUN_COMMAND (pre-granted to this system app) → abstract socket @lineage.rango.read; a fresh
 * token per start, which every request must carry, so other apps can't spend the user's Claude
 * plan. Claude runs on the user's own Claude Code login, no API key here, and gets no tools.
 * The dev copy (an ordinary app SELinux keeps away from the Nix app's sockets) uses
 * 127.0.0.1:<port>. One request per connection: JSON header + JPEG → JSON lines
 * {"delta"} | {"replace"} … {"done"} | {"error"}. Build 34: for printed English the first delta is
 * the reading of the user's own board (art-ask's EDGE_URL), then Claude's checked version replaces it.
 */
final class Ask {
    static final String TAG = "ReadClaude";
    private static final String SOCKET = "lineage.rango.read";
    private static final String PKG = "com.termux.nix";
    private static final String PERMISSION = "com.termux.nix.permission.RUN_COMMAND";
    private static final String HOME = "/data/data/com.termux.nix/files/home";
    static final int READ_SIDE = 2576;               // decode at least this much (sampleFor)
    private static final int SEND_SIDE = 4096;       // art-ask crops the writing at full resolution
    private static final long START_PATIENCE_MS = 30_000;

    interface Listener {
        void delta(String text);
        /** the checked text takes the place of what this request has shown so far */
        void replace(String text);
        void done();
        void error(String message);
    }

    private Ask() { }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();

    /** question == null: read the image; else a follow-up on the reading so far (art-ask keeps
     *  no state: the thread goes along). Listener runs on the main thread. */
    /** live camera: text boxes of one JPEG frame from the TPU detector (no Claude);
     *  null = no answer (server not running yet — call again; it is started on the first miss) */
    private static volatile long lastStart;
    /** a detect answer came back in this process: later frames wait 4 s, the first ones 8 s —
     *  right after a boot or an update the first answer took > 4 s (build 28) and the camera
     *  showed nothing */
    private static volatile boolean detectWarm;
    static float[][] detect(Context ctx, byte[] frame) {
        Context app = ctx.getApplicationContext();
        Conn c = connect(app, detectWarm ? 4000 : 8000);   // never hang the camera for long
        if (c == null) {
            if (System.currentTimeMillis() - lastStart > 20_000) {
                lastStart = System.currentTimeMillis();
                new Thread(() -> { try { Conn s = startAndConnect(app); if (s != null) s.close(); } catch (Exception ignored) { } }).start();
            }
            return null;
        }
        try {
            JSONObject head = new JSONObject().put("token", token(app)).put("mode", "detect").put("context", "photo")
                    .put("image_bytes", frame.length);
            c.out.write((head + "\n").getBytes(StandardCharsets.UTF_8));
            c.out.write(frame);
            c.out.flush();
            String line = new BufferedReader(new InputStreamReader(c.in, StandardCharsets.UTF_8)).readLine();
            if (line == null) return null;
            org.json.JSONArray a = new JSONObject(line).optJSONArray("boxes");
            detectWarm = true;
            if (a == null) return new float[0][];
            float[][] out = new float[a.length()][];
            for (int k = 0; k < a.length(); k++) {
                org.json.JSONArray b = a.getJSONArray(k);
                out[k] = new float[] {(float) b.getDouble(0), (float) b.getDouble(1), (float) b.getDouble(2), (float) b.getDouble(3)};
            }
            return out;
        } catch (Exception e) {
            return null;
        } finally {
            c.close();
        }
    }

    static void read(Context ctx, java.util.List<Bitmap> pages, String question, String thread, Listener l) {
        read(ctx, pages, false, question, thread, l);
    }

    /** crop: the image is a zoomed-in part (live camera box) — one high-resolution image, no detector */
    static void read(Context ctx, java.util.List<Bitmap> pages, boolean crop, String question, String thread, Listener l) {
        Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                java.util.List<byte[]> jpegs = new java.util.ArrayList<>();
                for (Bitmap b : pages) jpegs.add(jpeg(b));
                run(app, question != null ? "ask" : "read", jpegs, crop, question, thread, l);
            } catch (Exception e) {
                Log.w(TAG, "read", e);
                MAIN.post(() -> l.error(e.getMessage() != null ? e.getMessage() : e.toString()));
            }
        }, "read-claude").start();
    }

    private static void run(Context app, String mode, java.util.List<byte[]> jpegs, boolean crop, String question, String thread, Listener l)
            throws IOException, JSONException, InterruptedException {
        // one attempt with the saved token; if the server isn't there (or has another token,
        // e.g. after a reboot) start a fresh one and wait for it
        for (int attempt = 0; attempt < 2; attempt++) {
            Conn c = attempt == 0 ? connect(app) : startAndConnect(app);
            if (c == null) continue;
            boolean any = false;
            try {
                JSONObject head = new JSONObject().put("token", token(app)).put("mode", mode)
                        .put("context", "photo").put("meta", new JSONObject()).put("crop", crop)
                        .put("replace", true)
                        .put("image_bytes", jpegs.get(0).length);
                if (jpegs.size() > 1) {         // several pages: sizes of the ones after the first
                    org.json.JSONArray more = new org.json.JSONArray();
                    for (int k = 1; k < jpegs.size(); k++) more.put(jpegs.get(k).length);
                    head.put("pages", more);
                }
                if (question != null) head.put("question", question).put("thread", thread != null ? thread : "")
                        .put("base", "read");
                c.out.write((head + "\n").getBytes(StandardCharsets.UTF_8));
                for (byte[] j : jpegs) c.out.write(j);
                c.out.flush();
                BufferedReader r = new BufferedReader(new InputStreamReader(c.in, StandardCharsets.UTF_8));
                String line;
                any = false;
                while ((line = r.readLine()) != null) {
                    any = true;
                    JSONObject m = new JSONObject(line);
                    if (m.has("delta")) {
                        String d = m.getString("delta");
                        MAIN.post(() -> l.delta(d));
                    } else if (m.has("replace")) {
                        String d = m.getString("replace");
                        MAIN.post(() -> l.replace(d));
                    } else if (m.has("error")) {
                        String e = m.getString("error");
                        MAIN.post(() -> l.error(e));
                        return;
                    } else if (m.optBoolean("done")) {
                        MAIN.post(l::done);
                        return;
                    }
                }
                // closed without a word: wrong token or an outdated server → start ours, retry once
                if (!any) continue;
                MAIN.post(() -> l.error("the connection ended early"));
                return;
            } catch (IOException e) {
                // the server hung up before answering — wrong token or an outdated server closes
                // at once, and with an image still being written that surfaces as "Broken pipe"
                // (build 28's art feed after Read with Claude had started the shared server):
                // same case as a silent close → start ours and retry once
                if (attempt == 0 && !any) continue;
                throw e;
            } finally {
                c.close();
            }
        }
        if (!installed(app)) throw new IOException("Nix-on-Droid isn't installed");
        if (!permitted(app)) throw new IOException("no permission to start Nix-on-Droid commands");
        throw new IOException("Claude didn't start in Nix-on-Droid (art-askd; see ~/.cache/art-ask.log)");
    }

    // ---- connection --------------------------------------------------------------------
    private static final class Conn implements Closeable {
        final InputStream in;
        final OutputStream out;
        final Closeable sock;
        Conn(InputStream in, OutputStream out, Closeable sock) { this.in = in; this.out = out; this.sock = sock; }
        @Override public void close() { try { sock.close(); } catch (IOException ignored) { } }
    }

    private static boolean dev(Context c) { return c.getPackageName().endsWith(".dev"); }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("claude", Context.MODE_PRIVATE); }

    private static String token(Context c) { return prefs(c).getString("token", ""); }

    private static Conn connect(Context c) { return connect(c, 180_000); }

    private static Conn connect(Context c, int timeoutMs) {
        try {
            if (dev(c)) {
                int port = prefs(c).getInt("port", 0);
                if (port == 0 || token(c).isEmpty()) return null;
                Socket s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                s.setSoTimeout(timeoutMs);
                return new Conn(s.getInputStream(), s.getOutputStream(), s);
            }
            if (token(c).isEmpty()) return null;
            LocalSocket s = new LocalSocket();
            s.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(timeoutMs);
            return new Conn(s.getInputStream(), s.getOutputStream(), s);
        } catch (IOException e) {
            return null;
        }
    }

    private static Conn startAndConnect(Context c) throws InterruptedException {
        synchronized (LOCK) {
            byte[] b = new byte[32];
            new SecureRandom().nextBytes(b);
            StringBuilder t = new StringBuilder();
            for (byte x : b) t.append(String.format("%02x", x));
            SharedPreferences.Editor e = prefs(c).edit().putString("token", t.toString());
            String port = "0";
            if (dev(c)) {
                try (ServerSocket probe = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
                    port = String.valueOf(probe.getLocalPort());
                } catch (IOException io) {
                    return null;
                }
                e.putInt("port", Integer.parseInt(port));
            }
            e.commit();
            if (!runCommand(c, new String[] {"start", t.toString(), port, "read"})) return null;
            long until = System.currentTimeMillis() + START_PATIENCE_MS;
            while (System.currentTimeMillis() < until) {
                Thread.sleep(400);
                Conn conn = connect(c);
                if (conn != null) return conn;
            }
            return null;
        }
    }

    static boolean installed(Context c) {
        try {
            c.getPackageManager().getPackageInfo(PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static boolean permitted(Context c) {
        return c.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean runCommand(Context c, String[] args) {
        if (!installed(c) || !permitted(c)) return false;
        Intent i = new Intent(PKG + ".RUN_COMMAND")
                .setClassName(PKG, "com.termux.app.RunCommandService")
                .putExtra(PKG + ".RUN_COMMAND_PATH", HOME + "/.nix-profile/bin/art-askd")
                .putExtra(PKG + ".RUN_COMMAND_ARGUMENTS", args)
                .putExtra(PKG + ".RUN_COMMAND_WORKDIR", HOME)
                .putExtra(PKG + ".RUN_COMMAND_BACKGROUND", true);
        try {
            c.startForegroundService(i);
            Log.i(TAG, "asked Nix-on-Droid to start art-ask (read)");
            return true;
        } catch (RuntimeException ex) {
            Log.w(TAG, "RUN_COMMAND: " + ex);
            return false;
        }
    }

    // ---- image -------------------------------------------------------------------------
    static final int MAX_PAGES = 6;

    /** up to 4096 px at q92 (art-ask takes up to 10 MB; > 9 MB → q85) */
    static byte[] jpeg(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        float s = Math.min(1f, (float) SEND_SIDE / Math.max(w, h));
        Bitmap scaled = s < 1f ? Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)), true) : b;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, 92, out);
        if (out.size() > 9_000_000) {
            out.reset();
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out);
        }
        if (scaled != b) scaled.recycle();
        return out.toByteArray();
    }

    /** inSampleSize: the biggest power of two that still leaves the long edge >= READ_SIDE */
    static int sampleFor(int w, int h) {
        int sample = 1;
        while (Math.max(w, h) / (sample * 2) >= READ_SIDE) sample *= 2;
        return sample;
    }
}
