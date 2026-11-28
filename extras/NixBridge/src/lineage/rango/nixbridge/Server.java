package lineage.rango.nixbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.MimeTypeMap;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Abstract socket @lineage.rango.nixbridge. One JSON object per line, one JSON answer
 * per line ({"ok":true,…} or {"ok":false,"error":"…"}):
 *   {"op":"ping"}
 *   {"op":"clip","text":"…"}                                  set the clipboard
 *   {"op":"notify","title":"…","text":"…","id":N?,"open":"…"?,"run":["prog","arg"…]?}
 *                                                               post (or replace) a notification;
 *                                                               run: tap opens a terminal running prog
 *   {"op":"scan","paths":["/sdcard/…",…]}                      add to the media index → "uris"
 *   {"op":"open","target":"https://…" | "/sdcard/…"}            open a URL or a photo/video/song
 *   {"op":"share","name":"x.pdf","size":N,"mime":…?,"text":…?} + N raw bytes after the line:
 *                                                             share sheet for that file
 *   {"op":"share","text":"…"}                                 share sheet for plain text
 *   {"op":"status"}                 battery, charging, thermal, network (Device)
 *   {"op":"record","seconds":N}     microphone → 16 kHz PCM stream (Mic)
 *   {"op":"usb_list"} / {"op":"usb_open","device":…}   USB, fd passed over the socket (Usb)
 *   {"op":"inbox","token":T} / {"op":"inbox_done","token":T}   things shared into Nix (Inbox)
 *   {"op":"results","token":T,"items":[{"path":…},…],"error":…?}   → SearchActivity ("shown")
 *   {"op":"key_create"|"key_pub"|"key_sign",…}   P-256 key in the security chip (Keys)
 *   {"op":"nfc_session"} then {"apdu":hex}…       YubiKey PIV over NFC, allowlisted (Nfc)
 *   {"op":"sense","seconds":N}                     GNSS satellites/AGC + magnetometer, pressure,
 *                                                  light, 1 line/s, no position (Sense)
 *   {"op":"skylog","on":bool?}                     the 15-min sampler job (SkylogJob)
 *   {"op":"rfscan","seconds":N}                    Wi-Fi APs, BLE advertisers, cell towers (RfScan)
 *   {"op":"blewatch","address":"…","seconds":N}    live RSSI of one BLE address (rfscan --hunt, build 20)
 * Streaming ops (record, usb_open, inbox) write their own reply and end the connection.
 * Each connection gets its own thread (a recording must not block notifications).
 * Answered only for Nix-on-Droid's uid (plus the adb shell for the dev copy).
 * Paths must be in shared storage (/storage/emulated/0 = /sdcard); the bridge never
 * reads Nix-on-Droid's private files — `share` gets the bytes from the client instead
 * (ShareProvider serves the copy to the chosen app, read-only, for a day).
 */
final class Server {
    static final String TAG = "NixBridge";
    static final String SOCKET = "lineage.rango.nixbridge";
    static final String NIX_PKG = "com.termux.nix";
    private static final String STORAGE = "/storage/emulated/0/";
    private static final int MAX_LINE = 1 << 20;   // 1 MB per request (clipboard text)
    static final String CHANNEL = "nix";
    private static final long SHARE_MAX = 512L << 20;           // per shared file
    private static final long SHARE_KEEP_MS = 24L * 3600 * 1000;

    /** Answer this, then end the connection (the stream position is no longer known). */
    private static final class Fatal extends Exception {
        final JSONObject reply;
        Fatal(JSONObject reply) { super(reply.optString("error")); this.reply = reply; }
    }

    static volatile String status = "not started";
    private static final ArrayDeque<String> recent = new ArrayDeque<>();
    private static Server instance;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.atomic.AtomicInteger nextId =
            new java.util.concurrent.atomic.AtomicInteger(1000);

    static synchronized void start(Context c) {
        if (instance != null) return;
        instance = new Server(c.getApplicationContext());
        Thread t = new Thread(instance::serve, "nixbridge");
        t.setDaemon(true);
        t.start();
    }

    static List<String> recent() {
        synchronized (recent) { return new ArrayList<>(recent); }
    }

    private static void note(String s) {
        synchronized (recent) {
            recent.addFirst(new java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new java.util.Date()) + "  " + s);
            while (recent.size() > 30) recent.removeLast();
        }
    }

    private Server(Context app) {
        this.app = app;
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Nix-on-Droid",
                NotificationManager.IMPORTANCE_DEFAULT));
    }

    private void serve() {
        // the package name: SOCKET for the real bridge; the dev copy (steps/nixbridge-dev.sh)
        // gets its own @lineage.rango.nixbridge.dev next to an installed system bridge
        String name = app.getPackageName();
        try (LocalServerSocket ss = new LocalServerSocket(name)) {
            status = "serving @" + name;
            Log.i(TAG, status);
            for (;;) {
                LocalSocket s = ss.accept();
                Thread t = new Thread(() -> {
                    try {
                        handle(s);
                    } catch (Exception e) {
                        Log.w(TAG, "request", e);
                    } finally {
                        try { s.close(); } catch (IOException ignored) { }
                    }
                }, "nixbridge-client");
                t.setDaemon(true);
                t.start();
            }
        } catch (IOException e) {
            status = "socket failed: " + e.getMessage();
            Log.e(TAG, status, e);
        }
    }

    private boolean allowed(int uid) {
        if (uid == android.os.Process.myUid()) return true;
        if (app.getPackageName().endsWith(".dev") && uid == android.os.Process.SHELL_UID) return true;
        try {
            return uid == app.getPackageManager().getPackageUid(NIX_PKG, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void handle(LocalSocket s) throws IOException {
        int uid = s.getPeerCredentials().getUid();
        if (!allowed(uid)) {
            note("refused uid " + uid);
            return;
        }
        s.setSoTimeout(30_000);
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        String line;
        while ((line = readLine(in)) != null) {
            JSONObject reply;
            String op = "?";
            boolean last = false;
            try {
                JSONObject req = new JSONObject(line);
                op = req.optString("op");
                String streamed = stream(op, req, s, in, out);
                if (streamed != null) {   // wrote its own reply (+ data): done
                    note(op + " ✓ " + streamed);
                    return;
                }
                reply = dispatch(op, req, in);
            } catch (Fatal f) {
                reply = f.reply;
                last = true;
            } catch (Exception e) {
                reply = error(e.getMessage() == null ? e.toString() : e.getMessage());
            }
            note(op + (reply.optBoolean("ok") ? " ✓" : " ✗ " + reply.optString("error")));
            out.write((reply.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            if (last) return;
        }
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            if (b.size() >= MAX_LINE) throw new IOException("request too long");
            b.write(c);
        }
        if (c < 0 && b.size() == 0) return null;
        return b.toString(StandardCharsets.UTF_8.name());
    }

    private static JSONObject ok() throws Exception { return new JSONObject().put("ok", true); }

    private static JSONObject error(String msg) {
        try {
            return new JSONObject().put("ok", false).put("error", msg);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** Ops that write their own reply line (and data after it); null for the others. */
    private String stream(String op, JSONObject req, LocalSocket s, InputStream in, OutputStream out) throws Exception {
        switch (op) {
            case "record": return Mic.record(app, req, out);
            case "usb_open": return Usb.open(app, req, s, out);
            case "inbox": return Inbox.send(app, req, out);
            case "nfc_session": return Nfc.session(app, s, in, out);
            case "sense": return Sense.run(app, req, out);
            case "blewatch": return RfScan.watch(app, req, out);
            default: return null;
        }
    }

    private JSONObject dispatch(String op, JSONObject req, InputStream in) throws Exception {
        switch (op) {
            case "ping": return ok().put("version", 2);
            case "status": return Device.status(app);
            case "usb_list": return Usb.list(app);
            case "inbox_done": return Inbox.done(app, req);
            // hardware-backed key in the Titan M2 (docs/phone-hardware-keys.md, 4a)
            case "key_create": return Keys.create(req);
            case "key_pub": return Keys.publicKey(req);
            case "key_sign": return Keys.sign(app, req);
            case "skylog": return SkylogJob.op(app, req);
            case "rfscan": return RfScan.run(app, req);
            // photo search answers (nix-photo-search, nix-inbox similar) → the waiting screen
            case "results": return ok().put("shown", SearchActivity.deliver(req.getString("token"), req));
            case "clip": return clip(req.getString("text"));
            case "notify": return notify(req);
            case "scan": {
                JSONArray p = req.getJSONArray("paths");
                List<String> paths = new ArrayList<>();
                for (int i = 0; i < p.length(); i++) paths.add(shared(p.getString(i)));
                JSONArray uris = new JSONArray();
                for (Uri u : scan(paths)) uris.put(u == null ? JSONObject.NULL : u.toString());
                return ok().put("uris", uris);
            }
            case "open": {
                Intent i = viewIntent(req.getString("target"));
                main.post(() -> {
                    try {
                        app.startActivity(i);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "open: " + e);
                    }
                });
                return ok();
            }
            case "share": return share(req, in);
            default: return error("unknown op " + op);
        }
    }

    // ── operations ──
    private JSONObject clip(String text) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        main.post(() -> {
            app.getSystemService(ClipboardManager.class)
                    .setPrimaryClip(ClipData.newPlainText("Nix-on-Droid", text));
            done.countDown();
        });
        if (!done.await(5, TimeUnit.SECONDS)) return error("clipboard timeout");
        return ok();
    }

    private JSONObject notify(JSONObject req) throws Exception {
        int id = req.has("id") ? req.getInt("id") : nextId.getAndIncrement();
        String title = req.optString("title", "Nix-on-Droid");
        String text = req.optString("text", "");
        Notification.Builder b = new Notification.Builder(app, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true);
        org.json.JSONArray run = req.optJSONArray("run");
        if (run != null && run.length() > 0) {
            // tap → a Nix-on-Droid terminal session running that program (build 20)
            String[] args = new String[run.length() - 1];
            for (int i = 1; i < run.length(); i++) args[i - 1] = run.getString(i);
            b.setContentIntent(PendingIntent.getForegroundService(app, id,
                    Inbox.runIntent(run.getString(0), args, false), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            app.getSystemService(NotificationManager.class).notify(id, b.build());
            return ok().put("id", id);
        }
        String open = req.optString("open", "");
        Intent tap = open.isEmpty() ? app.getPackageManager().getLaunchIntentForPackage(NIX_PKG) : viewIntent(open);
        if (tap != null) {
            b.setContentIntent(PendingIntent.getActivity(app, id, tap,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
        app.getSystemService(NotificationManager.class).notify(id, b.build());
        return ok().put("id", id);
    }

    /**
     * Copy the file bytes that follow the request line into ShareProvider's directory and
     * open the share sheet for them (or for plain text when there is no file).
     */
    private JSONObject share(JSONObject req, InputStream in) throws Exception {
        String text = req.optString("text", "");
        Intent send = new Intent(Intent.ACTION_SEND);
        String shown;
        if (!req.has("size")) {
            if (text.isEmpty()) return error("nothing to share");
            send.setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
            shown = "text";
        } else {
            long size = req.getLong("size");
            if (size < 0 || size > SHARE_MAX) {
                throw new Fatal(error("file too large to share (max " + (SHARE_MAX >> 20) + " MB)"));
            }
            String name = new File(req.optString("name", "file")).getName()
                    .replaceAll("[\\p{Cntrl}/\\\\]", "_").trim();
            if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "file";
            File base = ShareProvider.dir(app);
            prune(base);
            byte[] rnd = new byte[16];
            new java.security.SecureRandom().nextBytes(rnd);
            StringBuilder token = new StringBuilder();
            for (byte b : rnd) token.append(String.format(Locale.ROOT, "%02x", b));
            File d = new File(base, token.toString());
            File f = new File(d, name);
            if (!d.mkdirs()) throw new Fatal(error("can't create " + d));
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) {
                byte[] buf = new byte[65536];
                long left = size;
                while (left > 0) {
                    int r = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (r < 0) throw new IOException("connection closed after " + (size - left) + " of " + size + " bytes");
                    o.write(buf, 0, r);
                    left -= r;
                }
            } catch (IOException e) {
                f.delete();
                d.delete();
                throw new Fatal(error(e.getMessage()));
            }
            Uri uri = new Uri.Builder().scheme("content").authority(ShareProvider.authority(app))
                    .appendPath(token.toString()).appendPath(name).build();
            String mime = req.optString("mime", "");
            send.setType(mime.isEmpty() ? ShareProvider.mime(name) : mime)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(name, uri));
            if (!text.isEmpty()) send.putExtra(Intent.EXTRA_TEXT, text);
            send.putExtra(Intent.EXTRA_TITLE, name);
            shown = name;
        }
        // the chooser carries the target's ClipData + read grant over to the chosen app
        Intent chooser = Intent.createChooser(send, "Share from Nix-on-Droid")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        main.post(() -> {
            try {
                app.startActivity(chooser);
            } catch (RuntimeException e) {
                Log.w(TAG, "share: " + e);
            }
        });
        JSONObject r = ok().put("shared", shown);
        if (send.getClipData() != null) r.put("uri", send.getClipData().getItemAt(0).getUri().toString());
        return r;
    }

    /** Remove shared copies older than SHARE_KEEP_MS. */
    private static void prune(File base) {
        File[] dirs = base.listFiles();
        if (dirs == null) return;
        long cut = System.currentTimeMillis() - SHARE_KEEP_MS;
        for (File d : dirs) {
            if (d.lastModified() >= cut) continue;
            File[] fs = d.listFiles();
            if (fs != null) for (File f : fs) f.delete();
            d.delete();
        }
    }

    /** Canonical path inside shared storage, else IllegalArgumentException. */
    private static String shared(String path) throws IOException {
        String c = new File(path).getCanonicalPath();
        if (c.startsWith("/storage/self/primary/")) c = STORAGE + c.substring("/storage/self/primary/".length());
        if (!c.startsWith(STORAGE)) throw new IllegalArgumentException("not in shared storage (/sdcard): " + path);
        return c;
    }

    private List<Uri> scan(List<String> paths) throws InterruptedException {
        List<Uri> uris = new ArrayList<>();
        for (int i = 0; i < paths.size(); i++) uris.add(null);
        CountDownLatch done = new CountDownLatch(paths.size());
        MediaScannerConnection.scanFile(app, paths.toArray(new String[0]), null, (path, uri) -> {
            int k = paths.indexOf(path);
            if (k >= 0) synchronized (uris) { uris.set(k, uri); }
            done.countDown();
        });
        done.await(30, TimeUnit.SECONDS);
        synchronized (uris) { return new ArrayList<>(uris); }
    }

    private Intent viewIntent(String target) throws Exception {
        String lower = target.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("geo:")
                || lower.startsWith("mailto:")) {
            return new Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        String path = shared(target);
        String ext = MimeTypeMap.getFileExtensionFromUrl(Uri.fromFile(new File(path)).toString());
        String mime = ext == null ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.ROOT));
        if (mime == null || !(mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/"))) {
            throw new IllegalArgumentException("can open URLs, photos, videos and music only (" + mime + ")");
        }
        Uri uri = scan(java.util.Collections.singletonList(path)).get(0);
        if (uri == null) throw new IOException("not in the media index: " + path);
        return new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }
}
