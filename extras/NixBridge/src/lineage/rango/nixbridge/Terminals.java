package lineage.rango.nixbridge;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Terminal tabs of the Workstation screen (2026-11-30, docs/workstation.md "One app").
 * The shells run in ws-agent (the unprivileged Nix app: term_* ops); this pane only draws them
 * with Termux's terminal-view/terminal-emulator (Apache-2.0, src/com/termux) and sends keys.
 * Layout (which pane is visible) is decided by WorkstationActivity.
 */
final class Terminals {
    private static final String TAG = "NixBridge.term";

    /** sends one JSON line to ws-agent */
    interface Sender { void send(String line); }

    /** the pane's "Chat" button; focus moving into / out of the terminal (layout); selected
     *  terminal text for the next message; a link from the terminal */
    interface Host {
        void showChat();
        void terminalFocus(boolean focused);
        void attachText(String label, String text);
        void openLink(String url);
        void reveal();                 // a tab finished opening: make sure the pane shows
        void restart();                // the agent didn't start: try again
    }

    private static final int BG = Color.parseColor("#272e33"), BAR = Color.parseColor("#2e383c"),
            FG = Color.parseColor("#d3c6aa"), DIM = Color.parseColor("#859289"),
            GREEN = Color.parseColor("#a7c080"), BG3 = Color.parseColor("#414b50");

    static {   // Everforest dark, like the page and the old terminal setup
        Properties p = new Properties();
        p.setProperty("background", "#272e33");
        p.setProperty("foreground", "#d3c6aa");
        p.setProperty("cursor", "#a7c080");
        String[] c = {"#374145", "#e67e80", "#a7c080", "#dbbc7f", "#7fbbb3", "#d699b6", "#83c092", "#d3c6aa",
                      "#859289", "#f08b8d", "#b8d18f", "#e8c98c", "#8ccbc3", "#e3a7c4", "#93d0a2", "#e8dcc0"};
        for (int i = 0; i < c.length; i++) p.setProperty("color" + i, c[i]);
        TerminalColors.COLOR_SCHEME.updateWith(p);
    }

    private final Activity a;
    private final Sender out;
    private final Host host;
    private final float dp;
    private final LinearLayout pane;
    private final LinearLayout tabs;
    private LinearLayout hostButtons;
    private java.util.List<String> hosts = new java.util.ArrayList<>();
    private final TerminalView view;
    private final Map<String, TerminalSession> sessions = new LinkedHashMap<>();
    // every tab runs in tmux (ws-agent picks the name): shells survive agent restarts, remote tabs
    // a dropped connection — an ended tab with a session name can Reconnect
    private final Map<String, String> tmuxOf = new LinkedHashMap<>();
    private final Map<String, Boolean> reconnectable = new LinkedHashMap<>();
    // auto-reconnect (2026-12-05: open a proto tab, reboot into proto — it comes back by itself):
    // a dropped remote tmux tab retries every 15 s while the screen is in front, up to 40 times
    // (~10 min); a tab that stayed connected 30 s resets the count. Retries don't steal focus.
    private static final long RETRY_MS = 15_000;
    private static final int RETRY_MAX = 40;
    private final android.os.Handler retry = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Map<String, Integer> retries = new LinkedHashMap<>();     // tmux name → tries
    private final Map<String, Long> openedAt = new LinkedHashMap<>();       // tab id → uptime ms
    private final Map<String, Boolean> autoOpen = new LinkedHashMap<>();    // tmux → was current
    private boolean visible;
    private String pendingPaste;          // "Run in terminal" before any terminal exists
    // before the agent is connected (the first seconds after a boot or an update) a term_open went nowhere
    // and left a black pane (user, build 34): remember what was asked for, say so, open it when the agent is up
    private boolean linked;
    private boolean failed;
    private final java.util.Set<String> wanted = new java.util.LinkedHashSet<>();    // hosts of new tabs
    private final TextView note;
    // a scroll in a tmux tab (mouse wheel → tmux copy mode): the next typed key first takes
    // the pane out of copy mode, else it's a copy-mode command ("f" = jump prompt, 2026-11-30)
    private final java.util.Set<String> scrolled = new java.util.HashSet<>();
    // closed for good (long press): their term_exit removes the tab instead of "(ended)"
    private final java.util.Set<String> closing = new java.util.HashSet<>();
    private TerminalSession current;
    private boolean ctrl, alt;
    private Button ctrlBtn, altBtn;
    private int textSize;

    Terminals(Activity activity, Sender sender, Host host) {
        this.a = activity;
        this.out = sender;
        this.host = host;
        this.dp = activity.getResources().getDisplayMetrics().density;
        textSize = prefs().getInt("term_text_px", Math.round(12.5f * dp));

        pane = new LinearLayout(a);
        pane.setOrientation(LinearLayout.VERTICAL);
        pane.setBackgroundColor(BG);

        // header: Chat | tabs … | + phone | + <each host ws-agent names in replay_done "hosts">
        LinearLayout head = new LinearLayout(a);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBackgroundColor(BAR);
        int pad = (int) (4 * dp);
        head.setPadding(pad, pad, pad, pad);
        head.addView(chip("Chat", v -> host.showChat()));
        HorizontalScrollView sc = new HorizontalScrollView(a);
        sc.setHorizontalScrollBarEnabled(false);
        tabs = new LinearLayout(a);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        sc.addView(tabs);
        head.addView(sc, new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(chip("+ phone", v -> open("phone")));
        hostButtons = new LinearLayout(a);
        hostButtons.setOrientation(LinearLayout.HORIZONTAL);
        head.addView(hostButtons);
        pane.addView(head, new LinearLayout.LayoutParams(-1, -2));

        view = new TerminalView(a, null);
        view.setTerminalViewClient(viewClient);
        view.setTextSize(textSize);
        view.setTypeface(font(a));
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.setBackgroundColor(BG);
        view.setKeepScreenOn(false);
        view.setOnFocusChangeListener((v, has) -> host.terminalFocus(has));
        FrameLayout screen = new FrameLayout(a);
        screen.setBackgroundColor(BG);
        screen.addView(view, new FrameLayout.LayoutParams(-1, -1));
        note = new TextView(a);
        note.setTextColor(DIM);
        note.setTextSize(15);
        note.setGravity(Gravity.CENTER);
        note.setPadding((int) (24 * dp), 0, (int) (24 * dp), 0);
        note.setOnClickListener(v -> { if (failed) { agent(false, false); host.restart(); } });
        screen.addView(note, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        pane.addView(screen, new LinearLayout.LayoutParams(-1, 0, 1));
        explain();

        pane.addView(extraKeys(), new LinearLayout.LayoutParams(-1, (int) (76 * dp)));
    }

    /** JetBrains Mono Nerd Font from the app's assets (nvim icons), else Android's monospace */
    private static Typeface font(Activity a) {
        try {
            return Typeface.createFromAsset(a.getAssets(), "fonts/JetBrainsMonoNerdFontMono-Regular.ttf");
        } catch (RuntimeException e) {
            Log.w(TAG, "terminal font missing, using monospace", e);
            return Typeface.MONOSPACE;
        }
    }

        View pane() { return pane; }

    boolean any() { return !sessions.isEmpty(); }

    /** shown: focus the terminal and bring up the keyboard; a first terminal if there's none */
    void shown() {
        if (sessions.isEmpty() && wanted.isEmpty()) open("phone");
        view.requestFocus();
        keyboard(true);
    }

    void open(String where) { open(where, null); }

    /** a new tab (tmux: a fresh session name from ws-agent), or re-attach a tmux session */
    private void open(String where, String tmux) {
        if (!linked && tmux == null) { wanted.add(where); explain(); return; }
        try {
            int cols = current != null && current.getColumns() > 0 ? current.getColumns() : 80;
            int rows = current != null && current.getRows() > 0 ? current.getRows() : 24;
            out.send(new JSONObject().put("op", "term_open").put("host", where)
                    .put("tmux", tmux != null ? tmux : (Object) Boolean.TRUE)
                    .put("cols", cols).put("rows", rows).toString());
        } catch (JSONException ignored) { }
    }

    /** "Run in terminal" (a code block in the chat): typed into the current terminal without
     *  Enter, so it runs only when the user presses it; a first terminal if there's none */
    void paste(String text) {
        TerminalSession target = current != null && current.isRunning() ? current : null;
        if (target == null)
            for (TerminalSession s : sessions.values()) if (s.isRunning()) { target = s; break; }
        if (target == null) { pendingPaste = text; open("phone"); return; }   // only with no terminal at all
        if (target != current) select(target);
        if (tmuxOf.containsKey(target.id)) {
            // through tmux (ws-agent term_paste): bracketed paste-buffer, leaves copy mode, waits
            // for the prompt — the emulator path lost text in copy mode (2026-11-30)
            pasteVia(target.id, text);
        } else if (target.getEmulator() != null) {
            target.getEmulator().paste(text);
        }
    }

    /** the agent connection: up (it has replayed its state), or down; gone = given up */
    void agent(boolean up, boolean gone) {
        linked = up;
        failed = gone;
        if (up) {
            String[] hosts = wanted.toArray(new String[0]);
            wanted.clear();
            for (String h : hosts) open(h, null);
        }
        explain();
    }

    /** what an empty pane is waiting for */
    private void explain() {
        boolean empty = sessions.isEmpty();
        note.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (!empty) return;
        note.setText(failed ? "The terminal didn't start.\nTap here to try again."
                : !linked ? "Starting the terminal…\nAfter a restart of the phone this takes a few seconds."
                : "No terminal open.\nTap + phone or the button next to it.");
    }

    private void pasteVia(String id, String text) {
        try { out.send(new JSONObject().put("op", "term_paste").put("id", id).put("text", text).toString()); }
        catch (JSONException ignored) { }
    }

    private void reconnect(TerminalSession s) {
        String t = tmuxOf.get(s.id);
        if (t == null) { remove(s); return; }
        remove(s);
        open(s.host, t);
    }

    /** a dropped remote tab: try again in RETRY_MS (while the screen is in front) */
    private void scheduleRetry(TerminalSession s) {
        String t = tmuxOf.get(s.id);
        if (t == null) return;
        Long since = openedAt.get(s.id);
        if (since != null && android.os.SystemClock.uptimeMillis() - since > 30_000) retries.remove(t);
        int n = retries.getOrDefault(t, 0);
        if (n >= RETRY_MAX) {
            s.feed("\r\n[gave up reconnecting automatically - press Enter to try again]".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            retries.remove(t);
            return;
        }
        retries.put(t, n + 1);
        if (n == 0)
            s.feed("\r\n[retrying every 15 s while this screen is open]".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        retry.postDelayed(() -> retryNow(s), RETRY_MS);
    }

    private void retryNow(TerminalSession s) {
        if (!sessions.containsKey(s.id) || s.isRunning() || !Boolean.TRUE.equals(reconnectable.get(s.id))) return;
        if (!visible) { retry.postDelayed(() -> retryNow(s), RETRY_MS); return; }   // wait for the screen
        String t = tmuxOf.get(s.id);
        if (t == null) return;
        autoOpen.put(t, current == s);
        reconnect(s);
    }

    /** the Workstation screen is in front (onResume) or not (onPause): retries only run in front */
    void setVisible(boolean v) { visible = v; }

    /** close for good: hang up and end its tmux session (also for an ended tab) */
    private void close(TerminalSession s) {
        try {
            JSONObject c = new JSONObject().put("op", "term_close").put("kill", true);
            if (s.isRunning()) { c.put("id", s.id); closing.add(s.id); }
            else if (tmuxOf.containsKey(s.id)) c.put("host", s.host).put("tmux", tmuxOf.get(s.id));
            else { remove(s); return; }
            out.send(c.toString());
        } catch (JSONException ignored) { }
        if (!s.isRunning()) remove(s);
    }

    // ---- events from ws-agent ------------------------------------------------------------
    /** true if this was a terminal event (they never go to the page) */
    boolean onEvent(JSONObject ev) {
        String kind = ev.optString("ev");
        if (!kind.startsWith("term")) return false;
        String id = ev.optString("id");
        TerminalSession s = sessions.get(id);
        switch (kind) {
            case "term_output":
                if (s != null) s.feed(Base64.decode(ev.optString("data"), Base64.DEFAULT));
                break;
            case "term_snapshot":
                if (s != null) s.replace(Base64.decode(ev.optString("data"), Base64.DEFAULT));
                break;
            case "term_opened":
                if (s == null) s = add(id, ev.optString("host"), ev.optString("title"), ev.optString("tmux", null));
                openedAt.put(id, android.os.SystemClock.uptimeMillis());
                Boolean wasCurrent = autoOpen.remove(ev.optString("tmux", ""));
                if (wasCurrent != null) {            // an automatic reconnect: no focus, no keyboard
                    if (wasCurrent || current == null) select(s);
                    break;
                }
                select(s);
                host.reveal();
                view.requestFocus();
                keyboard(true);
                if (pendingPaste != null) {          // ws-agent waits for the new shell's prompt
                    pasteVia(id, pendingPaste);
                    pendingPaste = null;
                }
                break;
            case "term_exit":
                if (s != null && closing.remove(id)) { remove(s); break; }
                if (s != null) {
                    // a tmux tab that didn't end with exit 0 (ssh dropped, killed): reconnectable
                    boolean again = tmuxOf.containsKey(id) && ev.optInt("code") != 0;
                    reconnectable.put(id, again);
                    s.ended(ev.optInt("code"), again);
                    if (again && !s.host.equals("phone")) scheduleRetry(s);
                }
                break;
            case "term_bell":
                break;                    // in front: the screen shows it; closed: a notification
            case "terms":
                sync(ev.optJSONArray("terms"));
                break;
            default:
                break;
        }
        return true;
    }

    /** the other machines ws-agent may open terminals on (replay_done "hosts"): one button, a
     *  menu when there are several */
    void setHosts(JSONArray list) {
        java.util.List<String> h = new java.util.ArrayList<>();
        if (list != null)
            for (int i = 0; i < list.length(); i++) {
                String n = list.optString(i, "");
                if (n.matches("[A-Za-z0-9._-]{1,32}") && !n.equals("phone")) h.add(n);
            }
        if (h.equals(hosts)) return;
        hosts = h;
        hostButtons.removeAllViews();
        if (h.size() == 1) {
            hostButtons.addView(chip("+ " + h.get(0), v -> open(h.get(0))));
            return;
        }
        // several machines (2026-12-05, e.g. two systems on one computer: copy commands in one,
        // reboot into the other, run them there): one button, a tap picks the machine; it shows
        // the last one used
        String last = a.getSharedPreferences("ws-terminals", Activity.MODE_PRIVATE).getString("host", h.get(0));
        if (!h.contains(last)) last = h.get(0);
        Button b = chip("+ " + last + " \u25be", null);
        b.setContentDescription("Open a terminal on another machine");
        b.setOnClickListener(v -> {
            android.widget.PopupMenu m = new android.widget.PopupMenu(a, v);
            String cur = a.getSharedPreferences("ws-terminals", Activity.MODE_PRIVATE).getString("host", h.get(0));
            for (int i = 0; i < h.size(); i++) m.getMenu().add(0, i, i, (h.get(i).equals(cur) ? "\u2713 " : "    ") + h.get(i));
            m.setOnMenuItemClickListener(item -> {
                String n = h.get(item.getItemId());
                a.getSharedPreferences("ws-terminals", Activity.MODE_PRIVATE).edit().putString("host", n).apply();
                b.setText("+ " + n + " \u25be");
                open(n);
                return true;
            });
            m.show();
        });
        hostButtons.addView(b);
    }

    /** after (re)connecting (replay_done "terms"): the agent's terminals are the truth */
    void sync(JSONArray list) {
        Map<String, Boolean> alive = new LinkedHashMap<>();
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject t = list.optJSONObject(i);
                if (t == null) continue;
                String id = t.optString("id");
                alive.put(id, true);
                TerminalSession s = sessions.get(id);
                if (s == null) s = add(id, t.optString("host"), t.optString("title"), t.optString("tmux", null));
                try {   // redraw what's on that terminal (the snapshot replaces our copy)
                    JSONObject at = new JSONObject().put("op", "term_attach").put("id", id);
                    if (s.getColumns() > 0) at.put("cols", s.getColumns()).put("rows", s.getRows());
                    out.send(at.toString());
                } catch (JSONException ignored) { }
            }
        }
        for (TerminalSession s : sessions.values().toArray(new TerminalSession[0]))
            if (!alive.containsKey(s.id) && s.isRunning()) {      // went away meanwhile
                boolean again = tmuxOf.containsKey(s.id);
                reconnectable.put(s.id, again);
                s.ended(again ? -1 : 0, again);
            }
        if (current == null && !sessions.isEmpty()) select(sessions.values().iterator().next());
        if (!sessions.isEmpty()) wanted.remove("phone");     // shown() asked for a first terminal; there is one already
    }

    private TerminalSession add(String id, String where, String title, String tmux) {
        final String tid = id;
        if (tmux != null && !tmux.isEmpty()) tmuxOf.put(id, tmux);
        TerminalSession s = new TerminalSession(id, where, title.isEmpty() ? where : title, 5000, sessionClient,
                new TerminalSession.Transport() {
                    @Override public void input(byte[] data) {
                        boolean mouse = data.length > 2 && data[0] == 27 && data[1] == '[' && data[2] == '<';
                        boolean wheel = mouse && data.length > 5 && data[3] == '6' && (data[4] == '4' || data[4] == '5');
                        boolean leave = false;
                        if (wheel) scrolled.add(tid);
                        else if (!mouse && tmuxOf.containsKey(tid)) leave = scrolled.remove(tid);
                        try {
                            JSONObject m = new JSONObject().put("op", "term_input").put("id", tid)
                                    .put("data", Base64.encodeToString(data, Base64.NO_WRAP));
                            if (leave) m.put("leave_mode", true);
                            out.send(m.toString());
                        } catch (JSONException ignored) { }
                    }
                    @Override public void resize(int columns, int rows) {
                        try {
                            out.send(new JSONObject().put("op", "term_resize").put("id", tid)
                                    .put("cols", columns).put("rows", rows).toString());
                        } catch (JSONException ignored) { }
                    }
                });
        sessions.put(id, s);
        renderTabs();
        return s;
    }

    private void select(TerminalSession s) {
        current = s;
        explain();
        view.attachSession(s);
        view.onScreenUpdated();
        renderTabs();
    }

    private void remove(TerminalSession s) {
        sessions.remove(s.id);
        openedAt.remove(s.id);
        tmuxOf.remove(s.id);
        reconnectable.remove(s.id);
        scrolled.remove(s.id);
        closing.remove(s.id);
        if (current == s) {
            current = null;
            if (!sessions.isEmpty()) select(sessions.values().iterator().next());
        }
        renderTabs();
        explain();
        if (sessions.isEmpty()) host.showChat();
    }

    private void renderTabs() {
        tabs.removeAllViews();
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (TerminalSession s : sessions.values()) {
            String label = label(s);
            int n = seen.merge(label, 1, Integer::sum);   // shell, shell 2, <host>, <host> 2, …
            if (n > 1) label += " " + n;
            Button b = chip(s.isRunning() ? label : label + " (ended)", v -> { select(s); view.requestFocus(); keyboard(true); });
            b.setOnLongClickListener(v -> { close(s); return true; });   // long press: close for good
            if (s == current) {
                b.setTextColor(GREEN);
                ((GradientDrawable) b.getBackground()).setStroke((int) (1.5f * dp), GREEN);
            }
            tabs.addView(b);
        }
    }

    /** tab label: the program's own title if it set one (nvim, ssh …), else shell / the host —
     *  not ws-agent's "tmux ws-79b07d" */
    static String label(TerminalSession s) {
        String t = s.getTitle();
        if (t != null && !t.isEmpty() && !t.startsWith("tmux") && !t.contains("ws-"))
            return (s.host.equals("phone") ? "" : s.host + " · ") + (t.length() > 18 ? t.substring(0, 17) + "…" : t);
        return s.host.equals("phone") ? "shell" : s.host;
    }

    private static String shortTitle(TerminalSession s) {
        String t = s.getTitle();
        if (t == null || t.isEmpty()) t = s.mSessionName;
        return t.length() > 18 ? t.substring(0, 17) + "…" : t;
    }

    private void send(String op, String id) {
        try { out.send(new JSONObject().put("op", op).put("id", id).toString()); }
        catch (JSONException ignored) { }
    }

    // ---- extra keys: ESC TAB CTRL ALT arrows and the symbols a phone keyboard hides ----------
    // row 2 (2026-12-05): moving in editors/pagers and the shell symbols that need the
    // keyboard's second page
    private View extraKeys() {
        LinearLayout both = new LinearLayout(a);
        both.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackgroundColor(BAR);
        both.addView(row, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout row2 = new LinearLayout(a);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setBackgroundColor(BAR);
        both.addView(row2, new LinearLayout.LayoutParams(-1, 0, 1));
        key(row2, "HOME", () -> keyCode(KeyEvent.KEYCODE_MOVE_HOME));
        key(row2, "END", () -> keyCode(KeyEvent.KEYCODE_MOVE_END));
        key(row2, "PGUP", () -> keyCode(KeyEvent.KEYCODE_PAGE_UP));
        key(row2, "PGDN", () -> keyCode(KeyEvent.KEYCODE_PAGE_DOWN));
        key(row2, "DEL", () -> keyCode(KeyEvent.KEYCODE_FORWARD_DEL));
        for (String sym : new String[] {"_", "=", "{", "}", "[", "]", "\"", "$"}) key(row2, sym, () -> codePoint(sym.codePointAt(0)));
        key(row, "ESC", () -> keyCode(KeyEvent.KEYCODE_ESCAPE));
        key(row, "TAB", () -> keyCode(KeyEvent.KEYCODE_TAB));
        ctrlBtn = key(row, "CTRL", () -> { ctrl = !ctrl; paintMods(); });
        altBtn = key(row, "ALT", () -> { alt = !alt; paintMods(); });
        key(row, "←", () -> keyCode(KeyEvent.KEYCODE_DPAD_LEFT));
        key(row, "↓", () -> keyCode(KeyEvent.KEYCODE_DPAD_DOWN));
        key(row, "↑", () -> keyCode(KeyEvent.KEYCODE_DPAD_UP));
        key(row, "→", () -> keyCode(KeyEvent.KEYCODE_DPAD_RIGHT));
        for (String sym : new String[] {"|", "~", "/", "-"}) key(row, sym, () -> codePoint(sym.codePointAt(0)));
        return both;
    }

    private Button key(LinearLayout row, String label, Runnable r) {
        Button b = new Button(a);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(FG);
        b.setTextSize(13);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setBackgroundColor(BAR);
        b.setOnClickListener(v -> r.run());
        row.addView(b, new LinearLayout.LayoutParams(0, -1, 1));
        return b;
    }

    private void paintMods() {
        ctrlBtn.setTextColor(ctrl ? GREEN : FG);
        altBtn.setTextColor(alt ? GREEN : FG);
    }

    private void keyCode(int code) {
        if (current == null) return;
        int meta = (ctrl ? KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON : 0)
                | (alt ? KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON : 0);
        long now = android.os.SystemClock.uptimeMillis();
        view.onKeyDown(code, new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta));
        ctrl = alt = false;
        paintMods();
    }

    private void codePoint(int cp) {
        if (current == null) return;
        view.inputCodePoint(KeyEvent.KEYCODE_UNKNOWN, cp, ctrl, alt);
        ctrl = alt = false;
        paintMods();
    }

    private void keyboard(boolean show) {
        InputMethodManager imm = a.getSystemService(InputMethodManager.class);
        if (show) view.post(() -> imm.showSoftInput(view, 0));
        else imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
    }

    private Button chip(String text, View.OnClickListener l) {
        Button b = new Button(a);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(FG);
        b.setTextSize(14);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        int h = (int) (12 * dp), v = (int) (6 * dp);
        b.setPadding(h, v, h, v);
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor("#374145"));
        g.setStroke((int) dp, BG3);
        g.setCornerRadius(16 * dp);
        b.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins((int) (3 * dp), 0, (int) (3 * dp), 0);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private SharedPreferences prefs() { return a.getSharedPreferences("workstation", Activity.MODE_PRIVATE); }

    // ---- Termux callbacks ------------------------------------------------------------------
    private final TerminalSessionClient sessionClient = new TerminalSessionClient() {
        @Override public void onTextChanged(TerminalSession s) { if (s == current) view.onScreenUpdated(); }
        @Override public void onTitleChanged(TerminalSession s) { renderTabs(); }
        @Override public void onSessionFinished(TerminalSession s) { renderTabs(); }
        @Override public void onCopyTextToClipboard(TerminalSession s, String text) {
            a.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Terminal", text));
        }
        @Override public void onPasteTextFromClipboard(TerminalSession s) {
            ClipData c = a.getSystemService(ClipboardManager.class).getPrimaryClip();
            if (c == null || c.getItemCount() == 0 || current == null || current.getEmulator() == null) return;
            CharSequence t = c.getItemAt(0).coerceToText(a);
            if (t != null) current.getEmulator().paste(t.toString());
        }
        @Override public void onBell(TerminalSession s) { }
        @Override public void onColorsChanged(TerminalSession s) { if (s == current) view.invalidate(); }
        @Override public void onTerminalCursorStateChange(boolean state) { }
        @Override public void setTerminalShellPid(TerminalSession s, int pid) { }
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String m) { Log.e(TAG, tag + ": " + m); }
        @Override public void logWarn(String tag, String m) { Log.w(TAG, tag + ": " + m); }
        @Override public void logInfo(String tag, String m) { Log.i(TAG, tag + ": " + m); }
        @Override public void logDebug(String tag, String m) { }
        @Override public void logVerbose(String tag, String m) { }
        @Override public void logStackTraceWithMessage(String tag, String m, Exception e) { Log.w(TAG, tag + ": " + m, e); }
        @Override public void logStackTrace(String tag, Exception e) { Log.w(TAG, tag, e); }
    };

    private void endedEnter(TerminalSession s) {
        String t = tmuxOf.get(s.id);
        if (t != null) retries.remove(t);
        if (Boolean.TRUE.equals(reconnectable.get(s.id))) reconnect(s);
        else remove(s);
    }

    private final ViewClient viewClient = new ViewClient();

    /** TerminalViewClient + the selection menu's Open link / Attach to chat */
    private abstract static class ViewClientBase implements TerminalViewClient, com.termux.view.SelectionActions { }

    private final class ViewClient extends ViewClientBase {
        @Override public void onAttachSelection(String text) {
            if (text == null || text.trim().isEmpty()) return;
            host.attachText(current != null ? label(current) : "terminal", text.replaceAll("\\s+$", ""));
        }
        @Override public void onOpenLink(String url) { host.openLink(url); }
    
        @Override public float onScale(float scale) {   // pinch: text size, remembered
            if (scale < 0.9f || scale > 1.1f) {
                textSize = Math.max(Math.round(7 * dp), Math.min(Math.round(28 * dp), Math.round(textSize * (scale > 1 ? 1.1f : 0.9f))));
                view.setTextSize(textSize);
                prefs().edit().putInt("term_text_px", textSize).apply();
                return 1.0f;
            }
            return scale;
        }
        @Override public void onSingleTapUp(MotionEvent e) { view.requestFocus(); keyboard(true); }
        @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
        // LineageOS LatinIME: "visible password" input = no autocorrect, no word composing
        @Override public boolean shouldEnforceCharBasedInput() { return true; }
        @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
        @Override public boolean isTerminalViewSelected() { return true; }
        @Override public void copyModeChanged(boolean copyMode) { }
        @Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession s) {
            if (s != null && !s.isRunning() && keyCode == KeyEvent.KEYCODE_ENTER) { endedEnter(s); return true; }
            return false;
        }
        @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
        @Override public boolean onLongPress(MotionEvent event) { return false; }
        @Override public boolean readControlKey() { boolean c = ctrl; if (c) { ctrl = false; paintMods(); } return c; }
        @Override public boolean readAltKey() { boolean x = alt; if (x) { alt = false; paintMods(); } return x; }
        @Override public boolean readShiftKey() { return false; }
        @Override public boolean readFnKey() { return false; }
        @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession s) {
            if (s != null && !s.isRunning() && (codePoint == '\r' || codePoint == '\n')) { endedEnter(s); return true; }
            return false;
        }
        @Override public void onEmulatorSet() { }
        @Override public void logError(String tag, String m) { Log.e(TAG, tag + ": " + m); }
        @Override public void logWarn(String tag, String m) { Log.w(TAG, tag + ": " + m); }
        @Override public void logInfo(String tag, String m) { Log.i(TAG, tag + ": " + m); }
        @Override public void logDebug(String tag, String m) { }
        @Override public void logVerbose(String tag, String m) { }
        @Override public void logStackTraceWithMessage(String tag, String m, Exception e) { Log.w(TAG, tag + ": " + m, e); }
        @Override public void logStackTrace(String tag, Exception e) { Log.w(TAG, tag, e); }
    };
}
