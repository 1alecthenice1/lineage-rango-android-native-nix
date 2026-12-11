package lineage.rango.artfeed;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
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
 * Claude for the feed (build 26): "Tell me more" about a card and "Read the text" (transcribe
 * and translate inscriptions, calligraphy, seals). The answer comes from art-ask in Nix-on-Droid
 * (the phone's Nix configuration, phone/art-ask.py), which runs Claude Code on the user's own
 * Claude login through Anthropic's Agent SDK — no API key in this app, and Claude gets no tools.
 *
 * Started like the embedding server, through Nix-on-Droid's RUN_COMMAND (pre-granted to this
 * system app): `art-askd start TOKEN` with a fresh token, which every request must carry —
 * so other apps can't spend the user's Claude plan. Abstract socket @lineage.rango.art-ask
 * (sepolicy 0003 lets priv_app connect to nix_app, as for tpu-embed); the dev copy, an
 * ordinary app SELinux keeps away from nix_app's sockets, uses 127.0.0.1:<port> instead.
 * One request per connection: a JSON header + JPEG, answered by JSON lines
 * {"delta"} … {"done"} | {"error"}.
 */
final class ClaudeAsk {
    static final String TAG = "ArtFeed.claude";
    static final String SOCKET = "lineage.rango.art-ask";
    private static final String HOME = "/data/data/com.termux.nix/files/home";
    // Image sizes (build 27, docs/art-feed-claude.md): "Tell me more" = 1568 px /
    // q85. Reading writing: up to 4096 px at q92 — art-ask (Nix side) finds the writing with the
    // TPU text detector and sends Claude an overview + full-resolution crops of it, or one image
    // at Claude's high-resolution limits (2576 px / 4784 tokens) when there is no detector or no
    // writing. Measured on 40 Cleveland inscriptions: +91 % characters read vs build 26's
    // 1568 px image (+32 % vs one 2576 px image), for ~2.2x input tokens and ~15 s more.
    private static final int MAX_SIDE = 1568;
    static final int READ_SIDE = 2576;               // decode at least this much (sampleFor)
    private static final int SEND_READ_SIDE = 4096;  // what goes to art-ask for reading
    private static final long START_PATIENCE_MS = 30_000;

    interface Listener {
        void delta(String text);
        void done();
        void error(String message);
    }

    private ClaudeAsk() { }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();

    /** Ask in the background; the listener is called on the main thread. */
    static void ask(Context ctx, String mode, Artwork art, Bitmap image, boolean crop, Listener l) {
        ask(ctx, mode, art, image, crop, null, null, mode, l);
    }

    /** A follow-up ("ask"): the question + the conversation so far (art-ask keeps no state);
     *  base = the thread's kind ("read" / "about"), which picks the model in art-ask. */
    static void ask(Context ctx, String mode, Artwork art, Bitmap image, boolean crop,
                    String question, String thread, String base, Listener l) {
        Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                boolean reading = "read".equals(mode) || ("ask".equals(mode) && "read".equals(base));
                byte[] jpeg = jpeg(image, reading);
                JSONObject meta = new JSONObject()
                        .put("title", art.title).put("artist", art.artist).put("date", art.date)
                        .put("origin", art.origin).put("medium", art.medium).put("museum", art.museum);
                run(app, mode, meta, jpeg, crop, question, thread, base, l);
            } catch (Exception e) {
                Log.w(TAG, "ask", e);
                MAIN.post(() -> l.error(e.getMessage() != null ? e.getMessage() : e.toString()));
            }
        }, "artfeed-claude").start();
    }

    private static void run(Context app, String mode, JSONObject meta, byte[] jpeg, boolean crop,
                            String question, String thread, String base, Listener l)
            throws IOException, JSONException, InterruptedException {
        // one attempt with the saved token; if the server isn't there (or has another token,
        // e.g. after a reboot) start a fresh one and wait for it
        for (int attempt = 0; attempt < 2; attempt++) {
            Conn c = attempt == 0 ? connect(app) : startAndConnect(app);
            if (c == null) continue;
            boolean any = false;
            try {
                JSONObject head = new JSONObject().put("token", token(app)).put("mode", mode)
                        .put("meta", meta).put("crop", crop).put("image_bytes", jpeg.length);
                if (question != null) head.put("question", question).put("thread", thread != null ? thread : "")
                        .put("base", base);
                c.out.write((head + "\n").getBytes(StandardCharsets.UTF_8));
                c.out.write(jpeg);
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
                    } else if (m.has("error")) {
                        String e = m.getString("error");
                        MAIN.post(() -> l.error(e));
                        return;
                    } else if (m.optBoolean("done")) {
                        MAIN.post(l::done);
                        return;
                    }
                }
                // closed without a word: wrong token (another server) → start ours and retry once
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
        if (!NixStarter.installed(app)) throw new IOException("Nix-on-Droid isn't installed");
        if (!NixStarter.permitted(app)) throw new IOException("no permission to start Nix-on-Droid commands");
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

    private static Conn connect(Context c) {
        try {
            if (dev(c)) {
                int port = prefs(c).getInt("port", 0);
                if (port == 0 || token(c).isEmpty()) return null;
                Socket s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                s.setSoTimeout(180_000);
                return new Conn(s.getInputStream(), s.getOutputStream(), s);
            }
            if (token(c).isEmpty()) return null;
            LocalSocket s = new LocalSocket();
            s.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(180_000);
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
            String[] args = {"start", t.toString()};
            if (dev(c)) {
                int port;
                try (ServerSocket probe = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
                    port = probe.getLocalPort();
                } catch (IOException io) {
                    return null;
                }
                e.putInt("port", port);
                args = new String[] {"start", t.toString(), String.valueOf(port)};
            }
            e.commit();
            if (!runCommand(c, args)) return null;
            long until = System.currentTimeMillis() + START_PATIENCE_MS;
            while (System.currentTimeMillis() < until) {
                Thread.sleep(400);
                Conn conn = connect(c);
                if (conn != null) return conn;
            }
            return null;
        }
    }

    private static boolean runCommand(Context c, String[] args) {
        if (!NixStarter.installed(c) || !NixStarter.permitted(c)) return false;
        String pkg = NixStarter.PKG;
        Intent i = new Intent(pkg + ".RUN_COMMAND")
                .setClassName(pkg, "com.termux.app.RunCommandService")
                .putExtra(pkg + ".RUN_COMMAND_PATH", HOME + "/.nix-profile/bin/art-askd")
                .putExtra(pkg + ".RUN_COMMAND_ARGUMENTS", args)
                .putExtra(pkg + ".RUN_COMMAND_WORKDIR", HOME)
                .putExtra(pkg + ".RUN_COMMAND_BACKGROUND", true);
        try {
            c.startForegroundService(i);
            Log.i(TAG, "asked Nix-on-Droid to start art-ask");
            return true;
        } catch (RuntimeException ex) {
            Log.w(TAG, "RUN_COMMAND: " + ex);
            return false;
        }
    }

    // ---- image -------------------------------------------------------------------------
    static byte[] jpeg(Bitmap b, boolean reading) {
        int w = b.getWidth(), h = b.getHeight();
        float s = Math.min(1f, (float) (reading ? SEND_READ_SIDE : MAX_SIDE) / Math.max(w, h));
        Bitmap scaled = s < 1f ? Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)), true) : b;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, reading ? 92 : 85, out);
        if (out.size() > 9_000_000) {                  // art-ask takes up to 10 MB
            out.reset();
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out);
        }
        if (scaled != b) scaled.recycle();
        return out.toByteArray();
    }

    /** inSampleSize for decoding a large image to read: the biggest power of two that still
     *  leaves the long edge >= READ_SIDE (halving until <= some cap turned a 3400 px print
     *  into 1700 px — less than Claude reads) */
    static int sampleFor(int w, int h) {
        int sample = 1;
        while (Math.max(w, h) / (sample * 2) >= READ_SIDE) sample *= 2;
        return sample;
    }
}
