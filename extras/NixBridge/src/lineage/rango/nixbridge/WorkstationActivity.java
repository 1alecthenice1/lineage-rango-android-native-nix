package lineage.rango.nixbridge;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.hardware.Sensor;
import android.media.AudioFormat;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Base64;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.view.Surface;
import android.graphics.Color;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * "Workstation": Claude Code on the Fold (docs/workstation.md).
 *
 * This screen is only the front end. Claude Code runs in the Nix environment as
 * `ws-agent` (Claude Agent SDK), started here through RUN_COMMAND (pre-granted) via
 * `ws-agent-launch`, which listens for exactly one screen holding a one-time token:
 *   - this ROM's bridge: abstract socket @lineage.rango.ws-<random> (sepolicy 0003 lets
 *     priv apps connect to nix_app sockets — no new rule),
 *   - the dev copy (steps/nixbridge-dev.sh): 127.0.0.1:<port>, because SELinux keeps an
 *     ordinary app away from the Nix app's sockets (only the dev build asks for INTERNET).
 * The agent decides nothing on its own that needs approval: every such tool use comes
 * here as an "ask" and waits for Keep/Drop (edits) or Allow/Deny. The agent keeps the
 * conversation and replays it when the screen reconnects, so a fold, Back or a killed
 * process loses nothing.
 *
 * Content: a WebView with our own pages (assets/ws), no network, no file access, one
 * message port to this activity. Prompt box: a native text field, so swipe typing,
 * suggestions and voice typing work (autocorrect off: it rewrote file names).
 */
public class WorkstationActivity extends Activity {
    private static final String TAG = "NixBridge.ws";
    private static final String PREFS = "workstation";
    // ops the page may send on to the agent (everything else is refused here)
    private static final Set<String> OPS = Set.of("prompt", "decision", "interrupt", "ls", "read",
            "write", "sessions", "resume", "project", "folders");

    // one agent connection per app process, kept across activity instances
    private static Link link;
    private static volatile boolean resumed;   // a Workstation screen is in front
    private static final String NOTE_CHANNEL = "workstation";
    private static final int NOTE_ID = 0x5753;   // "WS"

    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView web;
    private WebMessagePort port;
    private boolean pageReady;
    private final List<String> toPage = new ArrayList<>();   // lines waiting for the page
    private EditText box;
    private Button send, stop, mic;
    private boolean busy;
    // terminal tabs (shells in ws-agent, drawn natively): shown next to / instead of the chat
    private Terminals terms;
    private LinearLayout inputBar;
    private boolean termShown, termFocused;
    /** wide layout: the draggable bar between chat and terminal, and the chat's share of the
     *  height — one for "terminal shown", one for "typing in the terminal" (keyboard up) */
    private View divider;
    private float split = 0.5f, splitTyping = 0.22f;
    private final android.window.OnBackInvokedCallback backToChat = () -> showTerminal(false);
    private boolean backRegistered;

    // ---- the agent connection --------------------------------------------------------
    /** spec "tcp:PORT" or "unix:NAME" + token; reconnectable from saved prefs */
    private static final class Link {
        final String spec, token;
        final ExecutorService writer = Executors.newSingleThreadExecutor();
        volatile OutputStream out;
        volatile Closeable conn;
        volatile WorkstationActivity screen;
        volatile boolean closed, everConnected;
        volatile long lastLine;       // when the agent last sent anything (stall check)
        volatile String afterHello;   // sent once after the first hello (reopen a remote project)

        interface Closeable { void close() throws IOException; }

        Link(String spec, String token) { this.spec = spec; this.token = token; }

        /** connect (retrying while the agent starts), say hello, then read lines */
        void run(long patienceMs) {
            long until = System.currentTimeMillis() + patienceMs;
            while (!closed) {
                try {
                    InputStream in;
                    if (spec.startsWith("tcp:")) {
                        Socket s = new Socket();
                        s.connect(new InetSocketAddress("127.0.0.1", Integer.parseInt(spec.substring(4))), 2000);
                        in = s.getInputStream(); out = s.getOutputStream(); conn = s::close;
                    } else {
                        LocalSocket s = new LocalSocket();
                        s.connect(new LocalSocketAddress(spec.substring(5), LocalSocketAddress.Namespace.ABSTRACT));
                        in = s.getInputStream(); out = s.getOutputStream(); conn = s::close;
                    }
                    JSONObject hello = new JSONObject().put("op", "hello").put("token", token);
                    out.write((hello + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    if (afterHello != null) {
                        out.write((afterHello + "\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        afterHello = null;
                    }
                    everConnected = true;
                    tell("{\"ev\":\"link\",\"up\":true}");
                    BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 16);
                    String line;
                    lastLine = System.currentTimeMillis();
                    while ((line = r.readLine()) != null) { lastLine = System.currentTimeMillis(); tell(line); }
                    // closed by the agent (quit/idle exit, or another screen took over)
                    out = null;
                    tell("{\"ev\":\"link\",\"up\":false}");
                    until = System.currentTimeMillis() + 5000;   // a short retry, then give up
                } catch (IOException | JSONException | NumberFormatException e) {
                    out = null;
                    if (System.currentTimeMillis() > until) {
                        tell("{\"ev\":\"link\",\"up\":false,\"gone\":true}");
                        closed = true;
                        return;
                    }
                    try { Thread.sleep(300); } catch (InterruptedException ie) { return; }
                }
            }
        }

        Context app;   // for notifications while no screen is in front

        void tell(String line) {
            WorkstationActivity a = screen;
            if (a != null) a.main.post(() -> a.fromAgent(line));
            // terminal output can be a flood and never notifies: skip it before parsing
            if (!resumed && app != null && !line.startsWith("{\"ev\": \"term_output")
                    && !line.startsWith("{\"ev\": \"term_snapshot")) {
                try { maybeNotify(app, line); }
                catch (RuntimeException e) { Log.w(TAG, "notification", e); }   // never take the reader down
            }
        }

        void send(String line) {
            writer.execute(() -> {
                OutputStream o = out;
                if (o == null) { tell("{\"ev\":\"error\",\"op\":\"link\",\"message\":\"not connected\"}"); return; }
                try {
                    o.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    o.flush();
                } catch (IOException e) {
                    tell("{\"ev\":\"error\",\"op\":\"link\",\"message\":\"" + e.getMessage() + "\"}");
                }
            });
        }

        void close() {
            closed = true;
            try { if (conn != null) conn.close(); } catch (IOException ignored) { }
        }
    }

    /** Claude needs a decision / finished while the screen isn't in front → notification;
     *  tap opens the screen, which reconnects and replays (the open question included). */
    private static void maybeNotify(Context app, String line) {
        String title, text;
        boolean urgent = false;
        try {
            JSONObject ev = new JSONObject(line);
            switch (ev.optString("ev")) {
                case "ask": {
                    JSONObject d = ev.optJSONObject("diff");
                    title = "Claude is waiting for you";
                    text = d != null ? (d.optBoolean("new_file") ? "Create " : "Change ") + d.optString("path")
                            : ev.optString("tool") + ": " + ev.optString("summary");
                    urgent = true;
                    break;
                }
                case "status":
                    if (ev.optBoolean("busy") || !ev.has("result")) return;
                    title = "success".equals(ev.optString("result")) ? "Claude is done" : "Claude stopped";
                    text = ev.optString("result");
                    break;
                case "link":
                    if (!ev.optBoolean("gone")) return;
                    title = "Claude isn't running any more";
                    text = "Open Workstation to start again";
                    break;
                case "term_bell":       // `long-job; printf '\a'` while the screen is closed
                    termNote(app, "Terminal: " + termLabel(ev), "Bell");
                    return;
                case "term_exit":
                    termNote(app, "Terminal: " + termLabel(ev),
                            ev.optInt("code") == 0 ? "Finished" : "Ended (code " + ev.optInt("code") + ")");
                    return;
                default:
                    return;
            }
        } catch (JSONException e) {
            return;
        }
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(NOTE_CHANNEL) == null)
            nm.createNotificationChannel(new NotificationChannel(NOTE_CHANNEL, "Workstation",
                    NotificationManager.IMPORTANCE_HIGH));
        Intent open = new Intent(app, WorkstationActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        nm.notify(NOTE_ID, new Notification.Builder(app, NOTE_CHANNEL)
                .setSmallIcon(noteIcon(app))
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(urgent ? Notification.CATEGORY_REMINDER : Notification.CATEGORY_STATUS)
                .setOnlyAlertOnce(!urgent)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(app, 0, open,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .build());
    }

    private static final int TERM_NOTE_ID = 0x5754;

    private static String termLabel(JSONObject ev) {
        String h = ev.optString("host", "phone"), t = ev.optString("title", "");
        if (t.isEmpty() || t.startsWith("tmux") || t.equals(h)) return "phone".equals(h) ? "shell" : h;
        return ("phone".equals(h) ? "" : h + " · ") + t;
    }

    /** terminal bell / exit while the screen is closed; tap opens the terminal */
    private static void termNote(Context app, String title, String text) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(NOTE_CHANNEL) == null)
            nm.createNotificationChannel(new NotificationChannel(NOTE_CHANNEL, "Workstation",
                    NotificationManager.IMPORTANCE_HIGH));
        Intent open = new Intent(app, WorkstationActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("terminal", true);
        nm.notify(TERM_NOTE_ID, new Notification.Builder(app, NOTE_CHANNEL)
                .setSmallIcon(noteIcon(app))
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(app, 1, open,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .build());
    }

    /** the Workstation icon's monochrome layer (by name: steps/nixbridge-dev.sh builds without R;
     *  its renamed package keeps the original resource package) */
    private static int noteIcon(Context app) {
        for (String pkg : new String[] {app.getPackageName(), "lineage.rango.nixbridge"}) {
            int id = app.getResources().getIdentifier("ic_workstation_mono", "drawable", pkg);
            if (id != 0) return id;
        }
        return android.R.drawable.ic_menu_edit;
    }

    private SharedPreferences prefs() { return getSharedPreferences(PREFS, MODE_PRIVATE); }

    private boolean dev() { return getPackageName().endsWith(".dev"); }

    /** reuse the running agent (saved spec/token), else start a new one */
    private void ensureLink() {
        replayed = false;
        // a new screen always reconnects: the agent replays the conversation on hello
        if (link != null) { link.screen = null; link.close(); link = null; }
        SharedPreferences p = prefs();
        String spec = p.getString("spec", null), token = p.getString("token", null);
        if (spec != null && token != null) {
            attach(new Link(spec, token), 3000, () -> startAgent());   // agent may have exited
        } else {
            startAgent();
        }
    }

    private void attach(Link l, long patience, Runnable ifGone) {
        link = l;
        l.screen = this;
        l.app = getApplicationContext();
        new Thread(() -> {
            l.run(patience);
            // the saved agent isn't there any more (idle exit, reboot): start a new one
            if (!l.everConnected && ifGone != null && link == l) main.post(ifGone);
        }, "ws-link").start();
    }

    /** build 28: the agent died while this screen was connected (crash, killed, phone-update
     *  replaced it) → bring it back by itself instead of waiting for "Start again". While the
     *  screen is in the background the next onResume does it. At most once per 2 min, so an
     *  agent that dies at start shows the banner instead of looping. */
    private long lastAutoRestart;
    private void autoRestart() {
        Link l = link;
        if (l == null || !l.everConnected) return;          // never connected: ensureLink's job
        if (!resumed) return;                                 // onResume picks it up
        long now = System.currentTimeMillis();
        if (now - lastAutoRestart < 120_000) { Log.w(TAG, "agent gone again within 2 min: not restarting"); return; }
        lastAutoRestart = now;
        Log.i(TAG, "agent gone: restarting it");
        if (terms != null) terms.agent(false, false);         // "Starting…", not "didn't start"
        ensureLink();                                         // saved agent first, else a new one
    }

    private void startAgent() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        StringBuilder t = new StringBuilder();
        for (byte x : b) t.append(String.format("%02x", x));
        String token = t.toString(), spec;
        if (dev()) {
            int port;
            try (ServerSocket probe = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
                port = probe.getLocalPort();
            } catch (IOException e) { fromAgent("{\"ev\":\"error\",\"op\":\"start\",\"message\":\"no free port\"}"); return; }
            spec = "tcp:" + port;
        } else {
            spec = "unix:lineage.rango.ws-" + token.substring(0, 12);
        }
        String host = prefs().getString("project_host", "phone");
        String rel = prefs().getString("project_path", ".");
        if (rel.startsWith("/") || rel.contains("..")) rel = ".";
        // the phone's agent starts in the phone project (or home); a remote project is reopened
        // through the relay right after the screen connects
        String project = "phone".equals(host) ? Inbox.NIX_HOME + "/" + rel : Inbox.NIX_HOME;
        prefs().edit().putString("spec", spec).putString("token", token).apply();
        boolean ok = Inbox.runCommand(this, "ws-agent-launch", new String[] {
                "--listen", spec, "--token", token, "--root", Inbox.NIX_HOME, "--project", project});
        if (!ok) {
            fromAgent("{\"ev\":\"error\",\"op\":\"start\",\"message\":\"Nix-on-Droid can't be asked to start ws-agent (RUN_COMMAND not granted?)\"}");
            return;
        }
        fromAgent("{\"ev\":\"starting\"}");
        Link l = new Link(spec, token);
        if (!"phone".equals(host)) {
            try { l.afterHello = new JSONObject().put("op", "project").put("host", host).put("path", rel).toString(); }
            catch (JSONException ignored) { }
        }
        attach(l, 90_000, null);
    }

    // ---- agent → page ----------------------------------------------------------------
    private void fromAgent(String line) {
        try {   // the native parts follow a few events themselves
            JSONObject ev = new JSONObject(line);
            String kind = ev.optString("ev");
            if (kind.equals("status") || kind.equals("replay_done")) setBusy(ev.optBoolean("busy"));
            if (terms != null && terms.onEvent(ev)) return;        // term_*: native only
            if (kind.equals("replay_done") && terms != null) {
                terms.setHosts(ev.optJSONArray("hosts"));
                terms.sync(ev.optJSONArray("terms"));
                terms.agent(true, false);
            }
            if (terms != null && kind.equals("starting")) terms.agent(false, false);
            if (terms != null && kind.equals("link") && !ev.optBoolean("up")) terms.agent(false, ev.optBoolean("gone"));
            if (terms != null && kind.equals("error") && "start".equals(ev.optString("op"))) terms.agent(false, true);
            if (kind.equals("replay_done")) { replayed = true; flushExperiment(); }

            if (kind.equals("link") && ev.optBoolean("gone")) { setBusy(false); autoRestart(); }
            if (kind.equals("transcript")) {
                Log.i(TAG, "mic: whisper text after " + (System.currentTimeMillis() - whisperSent) + " ms");
                insertText(ev.optString("text")); mic.setText("Mic"); mic.setEnabled(true); return;
            }
            if (kind.equals("error") && "transcribe".equals(ev.optString("op"))) { mic.setText("Mic"); mic.setEnabled(true); }
        } catch (JSONException e) {
            Log.w(TAG, "bad line from agent");
            return;
        }
        if (pageReady && port != null) port.postMessage(new WebMessage(line));
        else toPage.add(line);
    }

    // ---- page → agent / native -------------------------------------------------------
    private void fromPage(String data) {
        try {
            JSONObject m = new JSONObject(data);
            String ui = m.optString("ui", "");
            switch (ui) {
                case "ready":
                    pageReady = true;
                    for (String l : toPage) port.postMessage(new WebMessage(l));
                    toPage.clear();
                    return;
                case "open": {   // links in Claude's replies: http(s) only, in the browser
                    Uri u = Uri.parse(m.optString("url"));
                    if ("https".equals(u.getScheme()) || "http".equals(u.getScheme()))
                        startActivity(new Intent(Intent.ACTION_VIEW, u));
                    return;
                }
                case "copy":
                    getSystemService(ClipboardManager.class)
                            .setPrimaryClip(ClipData.newPlainText("Workstation", m.optString("text")));
                    return;
                case "terminal":
                    showTerminal(true);
                    return;
                case "run":       // "Run in terminal" on a code block: typed, not entered
                    runInTerminal(m.optString("text"));
                    return;
                case "restart":
                    // the old agent quits (its terminals hang up; tmux sessions stay for
                    // Reconnect) — closing the link alone left it running with its terminals
                    if (link != null) {
                        final Link old = link;
                        old.screen = null;            // its closing isn't news for this screen
                        if (old.out != null) old.send("{\"op\":\"quit\"}");
                        main.postDelayed(old::close, 500);
                    }
                    link = null;
                    prefs().edit().remove("spec").remove("token").apply();
                    startAgent();
                    return;
                case "":
                    break;
                default:
                    return;
            }
            if (!OPS.contains(m.optString("op"))) return;
            // the project the user picked (host + path relative to that host's home), so a
            // restarted agent reopens it on the right machine — a saved absolute path from
            // another machine made the phone's agent start in a missing folder and die (2026-11-29)
            if (m.optString("op").equals("project"))
                prefs().edit().putString("project_host", m.optString("host", "phone"))
                        .putString("project_path", m.optString("path", ".")).remove("project").apply();
            if (link != null) link.send(m.toString());
        } catch (JSONException e) {
            Log.w(TAG, "bad message from page");
        }
    }

    // ---- mic: tap to record (16 kHz mono, up to 60 s), tap again → whisper in the Nix
    // environment (ws-agent "transcribe", offline) → text into the prompt box to check ----------
    private static final int RATE = 16000, MAX_SECONDS = 60;
    private volatile boolean recording;
    private long whisperSent;

    // Preferred: Android's on-device recognizer (Pixel: Private Compute Core), strictly on
    // device (createOnDeviceSpeechRecognizer: no network), text appears live while speaking.
    // whisper "small" on the CPU was too slow to use (2026-11-29) — kept as the fallback.
    private SpeechRecognizer sr;
    private boolean listening;
    private int liveStart = -1, liveLen;

    private void onMic() {
        if (recording) { recording = false; return; }
        if (listening) { sr.stopListening(); return; }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) { listen(null); return; }
        // Our LineageOS leaves config_defaultOnDeviceSpeechRecognitionService empty (a stock
        // Pixel names Private Compute Core's), so the check above says no (2026-11-29). Ask
        // that service directly; if it refuses, whisper (remembered).
        if (prefs().getInt("mic_v", 0) < 2)   // 4576566 wrongly took "no language pack" as a refusal
            prefs().edit().remove("aiai_refused").putInt("mic_v", 2).apply();
        if (!prefs().getBoolean("aiai_refused", false) && aiaiInstalled()) { listen(AIAI); return; }
        Log.i(TAG, "mic: whisper");
        recordForWhisper();
    }

    private static final android.content.ComponentName AIAI = new android.content.ComponentName(
            "com.google.android.as", "com.google.android.apps.miphone.aiai.app.AiAiSpeechRecognitionService");

    private boolean aiaiInstalled() {
        try { getPackageManager().getServiceInfo(AIAI, 0); return true; }
        catch (android.content.pm.PackageManager.NameNotFoundException e) { return false; }
    }

    private void live(String t, boolean fin) {
        android.text.Editable e = box.getText();
        if (liveStart < 0 || liveStart > e.length()) {
            liveStart = Math.max(box.getSelectionStart(), 0);
            if (liveStart > 0 && !Character.isWhitespace(e.charAt(liveStart - 1))) { e.insert(liveStart, " "); liveStart++; }
            liveLen = 0;
        }
        int end = Math.min(liveStart + liveLen, e.length());
        e.replace(liveStart, end, t);
        liveLen = t.length();
        box.setSelection(Math.min(liveStart + liveLen, e.length()));
        if (fin) liveStart = -1;
    }

    private android.content.ComponentName srService;   // which recognizer `sr` talks to
    private Intent lastIntent;
    private long micStart;

    private void listen(android.content.ComponentName service) {
        if (sr != null && !java.util.Objects.equals(service, srService)) { sr.destroy(); sr = null; }
        if (sr == null) {
            srService = service;
            sr = service == null ? SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                                 : SpeechRecognizer.createSpeechRecognizer(this, service);
            Log.i(TAG, "mic: " + (service == null ? "on-device (system default)" : service.flattenToShortString()));
            sr.setRecognitionListener(new RecognitionListener() {
                private String first(Bundle b) {
                    java.util.ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    return r != null && !r.isEmpty() ? r.get(0) : "";
                }
                private boolean gotText;
                @Override public void onPartialResults(Bundle b) {
                    String t = first(b);
                    if (t.isEmpty()) return;
                    if (!gotText) Log.i(TAG, "mic: first words after " + (System.currentTimeMillis() - micStart) + " ms");
                    gotText = true;
                    live(t, false);
                }
                @Override public void onResults(Bundle b) {
                    Log.i(TAG, "mic: final after " + (System.currentTimeMillis() - micStart) + " ms");
                    live(first(b), true); gotText = false; done();
                }
                @Override public void onError(int err) {
                    Log.i(TAG, "mic: recognizer error " + err);
                    if (liveStart >= 0) liveStart = -1;   // keep what was recognised so far
                    // 13 LANGUAGE_UNAVAILABLE (= the service's LANGUAGE_PACK_ERROR 12 on this
                    // phone, 2026-11-29): the offline model isn't downloaded yet → ask for it,
                    // don't give up on the recognizer
                    // Google's server gives our uncertified ROM an empty language-pack list
                    // ("Loaded languagepack (LP) flag value … empty", download errorType 6), so
                    // the pack never arrives: ask once, then record for whisper right away and
                    // stay with whisper (2026-11-29)
                    if (err == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE || err == 12) {
                        done();
                        gotText = false;
                        try { sr.triggerModelDownload(lastIntent); } catch (RuntimeException e) { Log.w(TAG, "model download: " + e); }
                        prefs().edit().putBoolean("aiai_refused", true).apply();
                        Log.i(TAG, "mic: no on-device language pack, whisper from now on");
                        recordForWhisper();
                        return;
                    }
                    boolean refused = err == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                            || err == SpeechRecognizer.ERROR_CLIENT || err == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                            || err == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED;
                    done();
                    if (refused && srService != null && !gotText) {   // the direct service won't serve us
                        prefs().edit().putBoolean("aiai_refused", true).apply();
                        Log.i(TAG, "mic: direct recognizer refused (" + err + "), whisper from now on");
                        recordForWhisper();
                    }
                    gotText = false;
                }
                private void done() { listening = false; mic.setText("Mic"); box.requestFocus(); }
                @Override public void onReadyForSpeech(Bundle b) { mic.setText("Listening"); }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float v) { }
                @Override public void onBufferReceived(byte[] b) { }
                @Override public void onEndOfSpeech() { mic.setText("…"); }
                @Override public void onEvent(int t, Bundle b) { }
            });
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                // allow thinking pauses while dictating a prompt
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L);
        lastIntent = i;
        liveStart = -1;
        listening = true;
        micStart = System.currentTimeMillis();
        mic.setText("Listening");
        sr.startListening(i);
    }

    private void recordForWhisper() {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord rec;
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE));
        } catch (SecurityException e) { return; }
        recording = true;
        mic.setText("Stop rec");
        new Thread(() -> {
            ByteArrayOutputStream pcm = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            rec.startRecording();
            while (recording && pcm.size() < RATE * 2 * MAX_SECONDS) {
                int n = rec.read(buf, 0, buf.length);
                if (n > 0) pcm.write(buf, 0, n);
            }
            rec.stop();
            rec.release();
            recording = false;
            byte[] wav = wav(pcm.toByteArray());
            main.post(() -> {
                mic.setText("…");
                mic.setEnabled(false);
                whisperSent = System.currentTimeMillis();
                try {
                    if (link != null) link.send(new JSONObject().put("op", "transcribe")
                            .put("audio", Base64.encodeToString(wav, Base64.NO_WRAP)).toString());
                } catch (JSONException ignored) { }
            });
        }, "ws-mic").start();
    }

    private static byte[] wav(byte[] pcm) {
        java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes()).putInt(36 + pcm.length).put("WAVE".getBytes()).put("fmt ".getBytes())
         .putInt(16).putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2)
         .putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(pcm.length);
        byte[] out = new byte[44 + pcm.length];
        System.arraycopy(h.array(), 0, out, 0, 44);
        System.arraycopy(pcm, 0, out, 44, pcm.length);
        return out;
    }

    private void insertText(String t) {
        if (t.isEmpty()) return;
        int a = Math.max(box.getSelectionStart(), 0);
        String pre = a > 0 && !Character.isWhitespace(box.getText().charAt(a - 1)) ? " " : "";
        box.getText().insert(a, pre + t);
        box.requestFocus();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == 1 && res.length > 0 && res[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) onMic();
    }

    /** the page adds attached files / the editor's selection and sends the prompt */
    private void sendPrompt() {
        String text = box.getText().toString().trim();
        if (text.isEmpty() || link == null) return;
        try {
            fromAgent(new JSONObject().put("ev", "_compose").put("text", text).toString());
            box.setText("");
        } catch (JSONException ignored) { }
    }

    // ---- posture: flat / book (half-open, hinge vertical) / tabletop (half-open, hinge
    // horizontal: the inner screen turned sideways). Inner display: portrait at rotation 0,
    // hinge vertical (dumpsys display, 2026-11-29). Hinge angle 180 = flat open. ---------
    private SensorManager sensors;
    private float hinge = 180;
    private String posture = "";
    private final SensorEventListener hingeListener = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent e) { hinge = e.values[0]; updatePosture(); }
        @Override public void onAccuracyChanged(Sensor s, int a) { }
    };

    private void updatePosture() {
        boolean inner = getDisplay() != null && getDisplay().getDisplayId() == 0;
        int rot = getDisplay() != null ? getDisplay().getRotation() : Surface.ROTATION_0;
        boolean half = hinge > 30 && hinge < 150;
        String p = !inner ? "folded" : !half ? "flat"
                : (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) ? "tabletop" : "book";
        if (p.equals(posture)) return;
        posture = p;
        fromAgent("{\"ev\":\"_posture\",\"value\":\"" + p + "\"}");
    }

    @Override public void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); updatePosture(); layoutPanes(); }

    // ---- chat / terminal layout ------------------------------------------------------------
    /** narrow (folded, or a small window): one pane at a time; wide (unfolded, tabletop): the
     *  chat on top, the terminal below it */
    private boolean narrow() { return getResources().getConfiguration().screenWidthDp < 600; }

    private void showTerminal(boolean show) {
        termShown = show;
        layoutPanes();
        if (show) terms.shown();
        else box.requestFocus();
    }

    /** text from the page's Run button: printable text only (no control characters that could
     *  act as Enter or escape sequences); several lines need a confirmation here, in the
     *  native layer — the page can ask, only a tap on this dialog types multi-line text */
    private void runInTerminal(String raw) {
        String text = raw.replace("\r\n", "\n").replaceAll("[\\x00-\\x08\\x0b-\\x1f\\x7f-\\x9f]", "");
        String[] lines = text.split("\n", -1);
        boolean prompts = true;      // a "$ cmd" transcript: drop the prompts
        for (String l : lines) if (!l.isEmpty() && !l.startsWith("$ ")) prompts = false;
        if (prompts) text = text.replaceAll("(?m)^\\$ ", "");
        text = text.replaceAll("\n+$", "");
        if (text.isEmpty()) return;
        final String t = text;
        Runnable go = () -> { showTerminal(true); terms.paste(t); };
        if (!t.contains("\n")) { go.run(); return; }
        TextView v = new TextView(this);
        v.setText(t);
        v.setTypeface(android.graphics.Typeface.MONOSPACE);
        v.setTextIsSelectable(true);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        v.setPadding(pad, pad / 2, pad, 0);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(v);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Type " + t.split("\n").length + " lines into the terminal?")
                .setMessage("Nothing runs until you press Enter there.")
                .setView(sv)
                .setPositiveButton("Type", (d, w) -> go.run())
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** the bar between chat and terminal (wide layout): drag to share the height, double-tap
     *  for the defaults; remembered per state (terminal shown / typing in it) */
    private View makeDivider(LinearLayout root) {
        split = prefs().getFloat("split", 0.5f);
        splitTyping = prefs().getFloat("splitTyping", 0.22f);
        float dp = getResources().getDisplayMetrics().density;
        View d = new View(this) {
            final android.graphics.Paint grip = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(android.graphics.Canvas c) {
                grip.setColor(Color.parseColor("#859289"));
                float w = 36 * dp, h = 4 * dp, cx = getWidth() / 2f, cy = getHeight() / 2f;
                c.drawRoundRect(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, h, h, grip);
            }
        };
        d.setBackgroundColor(Color.parseColor("#2d353b"));
        d.setContentDescription("Drag to resize the chat and the terminal; double-tap to reset");
        android.view.GestureDetector taps = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(android.view.MotionEvent e) {
                split = 0.5f; splitTyping = 0.22f;
                prefs().edit().putFloat("split", split).putFloat("splitTyping", splitTyping).apply();
                layoutPanes();
                return true;
            }
        });
        d.setOnTouchListener((v, e) -> {
            taps.onTouchEvent(e);
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_MOVE) {
                int[] at = new int[2];
                root.getLocationOnScreen(at);
                int bar = inputBar.getVisibility() == View.VISIBLE ? inputBar.getHeight() : 0;
                float avail = root.getHeight() - bar - v.getHeight();
                if (avail <= 0) return true;
                float f = Math.max(0.12f, Math.min(0.85f, (e.getRawY() - at[1] - bar) / avail));
                if (termFocused) splitTyping = f; else split = f;
                layoutPanes();
            } else if (e.getActionMasked() == android.view.MotionEvent.ACTION_UP) {
                prefs().edit().putFloat("split", split).putFloat("splitTyping", splitTyping).apply();
            }
            return true;
        });
        return d;
    }

    private void layoutPanes() {
        if (terms == null) return;
        boolean n = narrow();
        View pane = terms.pane();
        LinearLayout.LayoutParams wp = (LinearLayout.LayoutParams) web.getLayoutParams();
        LinearLayout.LayoutParams pp = (LinearLayout.LayoutParams) pane.getLayoutParams();
        // wide + typing in the terminal: the chat shrinks to a strip (the keyboard takes half the
        // screen; 50/50 left the terminal 7 rows, 2026-11-30) and its input bar hides
        boolean typing = termShown && !n && termFocused;
        web.setVisibility(termShown && n ? View.GONE : View.VISIBLE);
        inputBar.setVisibility(termShown && n || typing ? View.GONE : View.VISIBLE);
        pane.setVisibility(termShown ? View.VISIBLE : View.GONE);
        float chat = typing ? splitTyping : split;
        wp.weight = !termShown || n ? 1f : chat;
        pp.weight = !termShown || n ? 1f : 1f - chat;
        if (divider != null) divider.setVisibility(termShown && !n ? View.VISIBLE : View.GONE);
        web.setLayoutParams(wp);
        pane.setLayoutParams(pp);
        // Back: from a full-screen terminal to the chat (narrow only)
        boolean want = termShown && n;
        if (want != backRegistered) {
            if (want) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backToChat);
            else getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backToChat);
            backRegistered = want;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (terms != null) terms.setVisible(true);
        // a link that has been silent for a while is reconnected when the screen comes back:
        // the agent replays the conversation and the terminals reattach. 2026-12-04: after days
        // in the background the link stopped delivering replies (History and terminal input got
        // no answer, no error, no banner) until the bridge was restarted.
        Link l = link;
        if (l != null && l.everConnected && !l.closed
                && System.currentTimeMillis() - l.lastLine > 60_000) {
            Log.i(TAG, "link silent for " + (System.currentTimeMillis() - l.lastLine) / 1000 + " s: reconnecting");
            ensureLink();
        } else if (l != null && l.everConnected && l.closed) {
            autoRestart();                                    // died while in the background (build 28)
        }
        getSystemService(NotificationManager.class).cancel(NOTE_ID);
        Sensor h = sensors.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE);
        if (h != null) sensors.registerListener(hingeListener, h, SensorManager.SENSOR_DELAY_UI);
        updatePosture();
    }

    @Override protected void onPause() {
        resumed = false;
        if (terms != null) terms.setVisible(false);
        sensors.unregisterListener(hingeListener);
        super.onPause();
    }

    private void setBusy(boolean b) {
        busy = b;
        stop.setVisibility(b ? View.VISIBLE : View.GONE);
    }

    // ---- screen -----------------------------------------------------------------------
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        sensors = getSystemService(SensorManager.class);
        float dp = getResources().getDisplayMetrics().density;
        int bg = Color.parseColor("#272e33"), bar = Color.parseColor("#2e383c"), fg = Color.parseColor("#d3c6aa");
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);
        // edge-to-edge (target SDK 36): the system bars' and the keyboard's insets
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            android.graphics.Insets b = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(b.left, b.top, b.right, b.bottom);
            return WindowInsets.CONSUMED;
        });

        web = new WebView(this);
        web.setBackgroundColor(bg);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setBlockNetworkLoads(true);        // our pages only; nothing from the network
        s.setAllowFileAccess(false);         // android_asset still loads
        s.setAllowContentAccess(false);
        s.setDomStorageEnabled(false);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return true; }
            @Override public void onPageFinished(WebView v, String url) {
                if (port != null) return;
                WebMessagePort[] ch = web.createWebMessageChannel();
                port = ch[0];
                port.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                    @Override public void onMessage(WebMessagePort p, WebMessage msg) { fromPage(msg.getData()); }
                });
                web.postWebMessage(new WebMessage("port", new WebMessagePort[] {ch[1]}), Uri.parse("*"));
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout input = new LinearLayout(this);
        inputBar = input;
        input.setOrientation(LinearLayout.HORIZONTAL);
        input.setGravity(Gravity.BOTTOM);
        input.setBackgroundColor(bar);
        int pad = (int) (6 * dp);
        input.setPadding(pad, pad, pad, pad);
        box = new EditText(this);
        box.setHint("Ask Claude…");
        box.setTextColor(fg);
        box.setHintTextColor(Color.parseColor("#859289"));
        box.setMaxLines(6);
        // No autocorrect: it "fixed" file names (workstation-test.txt → "workstations",
        // 2026-11-29). The LineageOS keyboard (AOSP LatinIME, InputAttributes) skips
        // autocorrect only when a field asks for none AND is single-line, so the box tells
        // the keyboard single-line (no MULTI_LINE flag) while it still wraps visibly; Enter
        // inserts a newline. Suggestions stay. (An on/off switch had no visible effect.)
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        box.setTransformationMethod(null);   // setInputType made it one scrolling line: wrap again
        box.setHorizontallyScrolling(false);
        box.setMaxLines(6);
        // single-line mode: the keyboard's Enter is an "action" — insert the newline ourselves
        box.setOnEditorActionListener((v, id, ev) -> {
            if (ev != null && ev.getAction() != android.view.KeyEvent.ACTION_DOWN) return true;
            int a = Math.max(box.getSelectionStart(), 0), b = Math.max(box.getSelectionEnd(), 0);
            box.getText().replace(Math.min(a, b), Math.max(a, b), "\n");
            return true;
        });
        input.addView(box, new LinearLayout.LayoutParams(0, -2, 1));
        mic = new Button(this);
        mic.setText("Mic");
        mic.setAllCaps(false);
        mic.setContentDescription("Dictate (offline)");
        mic.setOnClickListener(v -> onMic());
        input.addView(mic);
        stop = new Button(this);
        stop.setText("Stop");
        stop.setVisibility(View.GONE);
        stop.setOnClickListener(v -> { if (link != null) link.send("{\"op\":\"interrupt\"}"); });
        input.addView(stop);
        send = new Button(this);
        send.setText("Send");
        send.setOnClickListener(v -> sendPrompt());
        input.addView(send);
        root.addView(input, new LinearLayout.LayoutParams(-1, -2));
        terms = new Terminals(this, line -> { if (link != null) link.send(line); }, new Terminals.Host() {
            @Override public void showChat() { showTerminal(false); }
            @Override public void terminalFocus(boolean f) { termFocused = f; layoutPanes(); }
            @Override public void attachText(String label, String text) {
                try {
                    fromAgent(new JSONObject().put("ev", "_attach_text").put("label", label)
                            .put("text", text.length() > 100_000 ? text.substring(text.length() - 100_000) : text).toString());
                } catch (JSONException ignored) { }
                android.widget.Toast.makeText(WorkstationActivity.this, "Attached to your next message",
                        android.widget.Toast.LENGTH_SHORT).show();
            }
            @Override public void reveal() { if (!termShown) showTerminal(true); }
            @Override public void restart() { ensureLink(); }
            @Override public void openLink(String url) {
                Uri u = Uri.parse(url);
                if ("https".equals(u.getScheme()) || "http".equals(u.getScheme()))
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
            }
        });
        // wide layout, typing in the terminal: a touch on the chat gives it its half back
        web.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN && termShown && termFocused && !narrow())
                box.requestFocus();
            return false;
        });
        divider = makeDivider(root);
        root.addView(divider, new LinearLayout.LayoutParams(-1, (int) (14 * dp)));
        divider.setVisibility(View.GONE);
        root.addView(terms.pane(), new LinearLayout.LayoutParams(-1, 0, 1));
        terms.pane().setVisibility(View.GONE);
        setContentView(root);

        web.loadUrl("file:///android_asset/ws/index.html");
        ensureLink();
        if (getIntent().getBooleanExtra("terminal", false)) main.postDelayed(() -> showTerminal(true), 300);
        takeExperiment(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i.getBooleanExtra("terminal", false)) showTerminal(true);
        takeExperiment(i);
    }

    // ---- Bench's "Try it" (build 28) ---------------------------------------------------
    /** Bench asks for an experiment folder (README = Claude's plan) on the build host/proto/phone and a
     *  draft first message. Accepted only from Bench: Android vouches for the sender
     *  (getLaunchedFromPackage, Bench opts in with setShareIdentityEnabled). The draft is put in
     *  the chat box, never sent by itself. */
    private JSONObject pendingExperiment;
    private String pendingDraft;
    private boolean replayed;

    private void takeExperiment(Intent i) {
        if (i == null || !i.hasExtra("bench_experiment")) return;
        String from = getLaunchedFromPackage();
        if (!"lineage.rango.bench".equals(from) && !"lineage.rango.bench.dev".equals(from)) {
            Log.w(TAG, "experiment request from " + from + " ignored (only Bench)");
            return;
        }
        String host = i.getStringExtra("host"), name = i.getStringExtra("name"), readme = i.getStringExtra("readme");
        if (host == null || name == null || readme == null || !name.matches("[a-z0-9][a-z0-9-]{0,63}")) return;
        try {
            pendingExperiment = new JSONObject().put("op", "new_project").put("host", host).put("name", name).put("readme", readme);
        } catch (JSONException e) { return; }
        pendingDraft = i.getStringExtra("draft");
        i.removeExtra("bench_experiment");          // not again after a fold / recreate
        showTerminal(false);
        flushExperiment();
    }

    private void flushExperiment() {
        Link l = link;
        if (pendingExperiment == null || !replayed || l == null || l.closed || l.out == null) return;
        String host = pendingExperiment.optString("host"), name = pendingExperiment.optString("name");
        prefs().edit().putString("project_host", host).putString("project_path", "experiments/" + name).remove("project").apply();
        l.send(pendingExperiment.toString());
        pendingExperiment = null;
        if (pendingDraft != null && !pendingDraft.isEmpty()) { box.setText(""); insertText(pendingDraft); }
        pendingDraft = null;
    }

    @Override
    protected void onDestroy() {
        if (sr != null) sr.destroy();
        if (link != null && link.screen == this) link.screen = null;
        if (port != null) port.close();
        web.destroy();
        super.onDestroy();
    }
}
