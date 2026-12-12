package lineage.rango.bench;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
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
 * Claude on a tap: art-ask in Nix-on-Droid (phone/art-ask.py, context "article"), its own
 * instance for Bench — `art-askd start TOKEN 0 bench` → abstract socket @lineage.rango.bench,
 * a fresh token per start, required on every request. Claude runs on the user's own Claude Code
 * login (no API key here) with no tools: it gets the title, the article text Bench fetched,
 * the top comments and, for "How would I use this?", the reader's hardware profile.
 * Modes: explain | apply | ask (follow-up; the thread so far goes along, art-ask keeps no state).
 * The dev copy (ordinary app, no access to the Nix app's sockets) uses 127.0.0.1:<port>.
 */
final class Ask {
    private static final String TAG = "Bench";
    private static final String SOCKET = "lineage.rango.bench";
    private static final long START_PATIENCE_MS = 30_000;

    interface Listener { void delta(String text); void done(); void error(String message); default void status(String text) { } default void docs(JSONObject letters) { } }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();

    private Ask() { }

    static void ask(Context ctx, String mode, String base, JSONObject article, String question, String thread, Listener l) {
        start(ctx, () -> {
            JSONObject head = new JSONObject().put("mode", mode).put("base", base).put("context", "article").put("article", article);
            if (question != null) head.put("question", question).put("thread", thread != null ? thread : "");
            return head;
        }, l);
    }

    /** one of the reader's documents on the board, for a job (build 35); question == null: the job itself, else a follow-up */
    static void document(Context ctx, String doc, String goal, String question, String thread, JSONObject letters, Listener l) {
        start(ctx, () -> {
            JSONObject head = new JSONObject().put("mode", "ask").put("context", "document").put("doc", doc).put("goal", goal);
            if (letters != null) head.put("letters", letters);
            if (question != null) head.put("question", question).put("thread", thread != null ? thread : "");
            return head;
        }, l);
    }

    private interface Head { JSONObject make() throws org.json.JSONException; }

    private static void start(Context ctx, Head head, Listener l) {
        Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                run(app, head, l);
            } catch (Exception e) {
                Log.w(TAG, "ask", e);
                MAIN.post(() -> l.error(e.getMessage() != null ? e.getMessage() : e.toString()));
            }
        }, "bench-claude").start();
    }

    private static void run(Context app, Head request, Listener l) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            Conn c = attempt == 0 ? connect(app) : startAndConnect(app);
            if (c == null) continue;
            boolean any = false;
            try {
                JSONObject head = request.make().put("token", token(app)).put("image_bytes", 0);
                c.out.write((head + "\n").getBytes(StandardCharsets.UTF_8));
                c.out.flush();
                BufferedReader r = new BufferedReader(new InputStreamReader(c.in, StandardCharsets.UTF_8));
                any = false;
                for (String line; (line = r.readLine()) != null; ) {
                    any = true;
                    JSONObject m = new JSONObject(line);
                    if (m.has("delta")) { String d = m.getString("delta"); MAIN.post(() -> l.delta(d)); }
                    else if (m.has("docs")) { JSONObject d = m.getJSONObject("docs"); MAIN.post(() -> l.docs(d)); }
                    else if (m.has("status")) { String d = m.getString("status"); MAIN.post(() -> l.status(d)); }
                    else if (m.has("error")) { String e = m.getString("error"); MAIN.post(() -> l.error(e)); return; }
                    else if (m.optBoolean("done")) { MAIN.post(l::done); return; }
                }
                if (!any) continue;            // wrong token / outdated server: start ours, retry once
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
        if (!Nix.installed(app)) throw new IOException("Nix-on-Droid isn't installed");
        if (!Nix.permitted(app)) throw new IOException("no permission to start Nix-on-Droid commands");
        throw new IOException("Claude didn't start in Nix-on-Droid (art-askd; see ~/.cache/art-ask.log)");
    }

    private static final class Conn implements Closeable {
        final InputStream in; final OutputStream out; final Closeable sock;
        Conn(InputStream in, OutputStream out, Closeable sock) { this.in = in; this.out = out; this.sock = sock; }
        @Override public void close() { try { sock.close(); } catch (IOException ignored) { } }
    }

    private static boolean dev(Context c) { return c.getPackageName().endsWith(".dev"); }
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("claude", Context.MODE_PRIVATE); }
    private static String token(Context c) { return prefs(c).getString("token", ""); }

    private static Conn connect(Context c) {
        try {
            if (token(c).isEmpty()) return null;
            if (dev(c)) {
                int port = prefs(c).getInt("port", 0);
                if (port == 0) return null;
                Socket s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                s.setSoTimeout(180_000);
                return new Conn(s.getInputStream(), s.getOutputStream(), s);
            }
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
            String port = "0";
            if (dev(c)) {
                try (ServerSocket probe = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
                    port = String.valueOf(probe.getLocalPort());
                } catch (IOException io) {
                    Log.w(TAG, "dev copy: no local port (network access off for this app?)");
                    return null;
                }
                e.putInt("port", Integer.parseInt(port));
            }
            e.commit();
            if (!Nix.run(c, "art-askd", new String[] {"start", t.toString(), port, "bench"})) return null;
            long until = System.currentTimeMillis() + START_PATIENCE_MS;
            while (System.currentTimeMillis() < until) {
                Thread.sleep(400);
                Conn conn = connect(c);
                if (conn != null) return conn;
            }
            return null;
        }
    }
}
