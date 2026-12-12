package lineage.rango.clipsync;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.service.quicksettings.TileService;
import android.content.ComponentName;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One TCP connection to the board over the tailnet (its clipsync service), one JSON object
 * per line: {"t":"clip","text":…} both ways, {"t":"ping"}/{"t":"pong"} to keep it honest.
 * Local copies go out unless marked sensitive, non-text or over 64 KB; clips from the board are set
 * here and not echoed back. Clipboard text is never logged.
 */
final class Sync {
    static final String TAG = "ClipSync";
    static final int MAX_BYTES = 64 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int QUIET_MS = 240_000;      // ping after 4 min without traffic
    private static final long MAX_BACKOFF_MS = 300_000;

    enum State { OFF, CONNECTING, CONNECTED }

    private static Sync sInstance;

    static synchronized Sync get(Context c) {
        if (sInstance == null) sInstance = new Sync(c.getApplicationContext());
        return sInstance;
    }

    private final Context ctx;
    private final ClipboardManager clipboard;
    private final ConnectivityManager connectivity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final Object writeLock = new Object();
    private final String host;
    private final int port;

    private volatile boolean running;
    private volatile int generation;      // a loop from before the last stop() exits
    private volatile State state = State.OFF;
    private volatile Thread thread;
    private volatile Socket socket;
    private volatile BufferedWriter out;
    private volatile String lastRemote;   // set here from the board: not sent back
    private volatile String lastSent;
    private volatile String pending;      // copied while disconnected: sent on connect

    private final ClipboardManager.OnPrimaryClipChangedListener clipListener = this::onLocalClip;
    // Android calls onAvailable once right after registering, for the network already in use:
    // only a switch to a different network, or losing the current one, drops the connection
    private volatile Network currentNetwork;
    private final ConnectivityManager.NetworkCallback netCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) {
            Network old = currentNetwork;
            currentNetwork = n;
            if (old != null && !old.equals(n)) reconnectSoon();
        }
        @Override public void onLost(Network n) {
            if (n.equals(currentNetwork)) {
                currentNetwork = null;
                reconnectSoon();
            }
        }
    };

    private Sync(Context c) {
        ctx = c;
        clipboard = c.getSystemService(ClipboardManager.class);
        connectivity = c.getSystemService(ConnectivityManager.class);
        host = c.getString(R.string.pro_host);
        port = c.getResources().getInteger(R.integer.pro_port);
    }

    State state() { return state; }

    synchronized void start() {
        if (running) return;
        running = true;
        clipboard.addPrimaryClipChangedListener(clipListener);
        try {
            connectivity.registerDefaultNetworkCallback(netCallback);
        } catch (RuntimeException e) {
            Log.w(TAG, "no network callback: " + e);
        }
        final int gen = ++generation;
        Thread t = new Thread(() -> loop(gen), "clipsync");
        thread = t;
        t.start();
    }

    synchronized void stop() {
        if (!running) return;
        running = false;
        clipboard.removePrimaryClipChangedListener(clipListener);
        try {
            connectivity.unregisterNetworkCallback(netCallback);
        } catch (RuntimeException ignored) { }
        currentNetwork = null;
        closeSocket();
        Thread t = thread;
        if (t != null) t.interrupt();
        setState(State.OFF);
    }

    /** network changed: drop the connection now instead of waiting for a ping to time out */
    private void reconnectSoon() {
        if (!running) return;
        closeSocket();
        Thread t = thread;
        if (t != null) t.interrupt();   // wakes a backoff sleep
    }

    private boolean live(int gen) { return running && gen == generation; }

    private void loop(int gen) {
        long backoff = 2_000;
        while (live(gen)) {
            setState(State.CONNECTING);
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                s.setSoTimeout(QUIET_MS);
                s.setKeepAlive(true);
                socket = s;
                out = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
                setState(State.CONNECTED);
                Log.i(TAG, "connected");
                backoff = 2_000;
                String p = pending;
                if (p != null) { pending = null; sendClip(p); }
                read(gen, new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8)));
            } catch (Exception e) {
                if (running) Log.i(TAG, "connection: " + e.getClass().getSimpleName());
            } finally {
                closeSocket();
            }
            if (!live(gen)) break;
            setState(State.CONNECTING);
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException ignored) {
                backoff = 2_000;   // network change or restart: try again right away next round
                continue;
            }
            backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
        }
        if (gen == generation) setState(State.OFF);
    }

    private void read(int gen, BufferedReader in) throws Exception {
        int quiet = 0;
        while (live(gen)) {
            String line;
            try {
                line = in.readLine();
            } catch (SocketTimeoutException t) {
                if (++quiet >= 2) throw t;          // no pong to the last ping: reconnect
                write(new JSONObject().put("t", "ping"));
                continue;
            }
            if (line == null) return;               // the board closed the connection
            quiet = 0;
            if (line.length() > 2 * MAX_BYTES) continue;
            JSONObject o;
            try {
                o = new JSONObject(line);
            } catch (Exception e) {
                continue;
            }
            if (!"clip".equals(o.optString("t"))) continue;
            String text = o.optString("text", "");
            int n = text.getBytes(StandardCharsets.UTF_8).length;
            if (n == 0 || n > MAX_BYTES) continue;
            lastRemote = text;
            main.post(() -> {
                try {
                    clipboard.setPrimaryClip(ClipData.newPlainText("From the board", text));
                } catch (RuntimeException e) {
                    Log.w(TAG, "set clipboard: " + e.getClass().getSimpleName());
                }
            });
            Log.i(TAG, "the board → phone: " + n + " bytes");
        }
    }

    /** main thread: the phone's clipboard changed */
    private void onLocalClip() {
        ClipData clip;
        try {
            clip = clipboard.getPrimaryClip();
        } catch (RuntimeException e) {
            Log.w(TAG, "read clipboard: " + e.getClass().getSimpleName());
            return;
        }
        if (clip == null || clip.getItemCount() == 0) return;
        ClipDescription d = clip.getDescription();
        PersistableBundle extras = d != null ? d.getExtras() : null;
        if (extras != null && extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) {
            Log.i(TAG, "sensitive copy: not sent");
            return;
        }
        CharSequence cs = clip.getItemAt(0).getText();
        if (cs == null) return;                     // images, URIs without text: not synced
        String text = cs.toString();
        int n = text.getBytes(StandardCharsets.UTF_8).length;
        if (n == 0 || n > MAX_BYTES) return;
        if (text.equals(lastRemote) || text.equals(lastSent)) return;
        sender.execute(() -> sendClip(text));
    }

    private void sendClip(String text) {
        try {
            if (out == null) { pending = text; return; }
            write(new JSONObject().put("t", "clip").put("text", text));
            lastSent = text;
            Log.i(TAG, "phone → the board: " + text.getBytes(StandardCharsets.UTF_8).length + " bytes");
        } catch (Exception e) {
            pending = text;
            Log.i(TAG, "send: " + e.getClass().getSimpleName());
            closeSocket();
        }
    }

    private void write(JSONObject o) throws Exception {
        synchronized (writeLock) {
            BufferedWriter w = out;
            if (w == null) throw new java.io.IOException("not connected");
            w.write(o.toString());
            w.write('\n');
            w.flush();
        }
    }

    private void closeSocket() {
        out = null;
        Socket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    private void setState(State s) {
        if (state == s) return;
        state = s;
        TileService.requestListeningState(ctx, new ComponentName(ctx, ClipTile.class));
    }
}
