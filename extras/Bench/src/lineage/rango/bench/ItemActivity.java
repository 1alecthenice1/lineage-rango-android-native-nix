package lineage.rango.bench;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.text.DateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * One item: summary, links (article, discussion or video), the best comments of its thread, and
 * Claude on a tap — "Explain" (core idea, software↔hardware mapping, what's new, limits) or "How
 * would I use this?" (on the reader's own hardware) — with follow-up questions. Claude gets the
 * title, the article text Bench fetches now, the comments and (for the second) the hardware
 * profile; answers are kept for this app session only.
 */
public class ItemActivity extends Activity {
    private static final Map<String, String> answers = new HashMap<>();    // id|mode → text (session)
    private static final Map<String, String> commentCache = new HashMap<>();

    private Item item;
    private Forum.Thread forum;          // thread view (build 30), once page 1 is read
    private LinearLayout forumBox;
    private TextView summaryView, metaView;
    private TextView commentsView, commentsHead, claudeStatus, answer;
    private LinearLayout followRow;
    private EditText question;
    private Button saveB, explainB, applyB, askB, listenB, tryB;
    private android.speech.tts.TextToSpeech tts;
    private boolean speaking;
    private ScrollView scroll;
    private final StringBuilder text = new StringBuilder();
    private String base;          // explain | apply: the thread the follow-ups belong to
    private boolean busy;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        item = Store.get(this).item(getIntent().getStringExtra("id"));
        if (item == null) { finish(); return; }
        setContentView(layout());
        loadComments();
        loadThread();
    }

    private int dp(float v) { return Ui.dp(this, v); }

    // ---- actions -----------------------------------------------------------------------------
    private void openUrl(String url) {
        Store st = Store.get(this);
        st.mark(st.opened, item.id, true);
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
        catch (RuntimeException e) { Toast.makeText(this, "No app to open it", Toast.LENGTH_SHORT).show(); }
    }

    private void loadComments() {
        boolean supported = item.thread.contains("news.ycombinator.com") || item.thread.contains("lobste.rs/s/");
        if (!supported) return;
        String cached = commentCache.get(item.id);
        commentsHead.setVisibility(View.VISIBLE);
        commentsView.setVisibility(View.VISIBLE);
        if (cached != null) { showComments(cached); return; }
        commentsView.setText("Loading the discussion…");
        new Thread(() -> {
            String c = Fetch.comments(item, 4);
            commentCache.put(item.id, c);
            runOnUiThread(() -> showComments(c));
        }, "bench-comments").start();
    }

    /** forum card: read page 1 (cached 12 h) → opening post, links, latest reply, page count */
    private void loadThread() {
        if (!Forum.supported(item)) { showLatest(); return; }
        if (item.summary.isEmpty()) summaryView.setText("Reading the thread…");
        new Thread(() -> {
            Forum.Thread t = Forum.load(this, item);
            runOnUiThread(() -> {
                forum = t;
                if (t == null) {      // offline / layout changed: what the feed gave us
                    summaryView.setText(item.summary.isEmpty() ? "Couldn't read the thread — Open shows it in the browser." : item.summary);
                    showLatest();
                    return;
                }
                showThread(t);
            });
        }, "bench-thread").start();
    }

    private void showThread(Forum.Thread t) {
        summaryView.setVisibility(View.GONE);
        forumBox.removeAllViews();
        TextView head = Ui.text(this, 15, Ui.AQUA);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setText("Opening post");
        forumBox.addView(head);
        TextView by = Ui.text(this, 13, Ui.GREY);
        by.setText((t.opening.author.isEmpty() ? "" : "by " + t.opening.author) + (t.opening.when.isEmpty() ? "" : " · " + t.opening.when));
        by.setPadding(0, dp(2), 0, dp(6));
        forumBox.addView(by);
        TextView op = Ui.text(this, 15.5f, Ui.FG);
        op.setTextIsSelectable(true);
        op.setLineSpacing(0, 1.15f);
        forumBox.addView(op);
        String full = t.opening.text;
        if (full.length() > 900) {     // long first posts (changelogs, tool lists): fold
            String cut = full.substring(0, 800).replaceFirst("\\s\\S*$", "") + "…";
            op.setText(cut);
            TextView more = Ui.text(this, 14, Ui.GREEN);
            more.setText("Show all");
            more.setPadding(0, dp(6), 0, 0);
            more.setOnClickListener(v -> {
                boolean open = more.getText().equals("Show all");
                op.setText(open ? full : cut);
                more.setText(open ? "Show less" : "Show all");
            });
            forumBox.addView(more);
        } else op.setText(full);
        if (!t.opening.links.isEmpty()) {
            HorizontalScrollView hs = new HorizontalScrollView(this);
            hs.setHorizontalScrollBarEnabled(false);
            LinearLayout row = new LinearLayout(this);
            row.setPadding(0, dp(10), 0, 0);
            for (String u : t.opening.links) {
                TextView chip = Ui.chip(this, linkLabel(u), false);
                chip.setOnClickListener(v -> openUrl(u));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMarginEnd(dp(8));
                row.addView(chip, lp);
            }
            hs.addView(row);
            forumBox.addView(hs);
        }
        if (t.pages > 1) metaView.append(" · " + t.pages + " pages");
        showLatest();
    }

    /** "github.com/bve/OpenOSC", "Another thread", … */
    private static String linkLabel(String u) {
        return u.contains("eevblog.com/forum/") ? "Another thread" : Forum.short_(u).replace("/…", "");
    }

    private void showLatest() {
        if (item.latest.isEmpty()) return;
        TextView head = Ui.text(this, 15, Ui.AQUA);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setText("Latest reply" + (item.latestTime > 0 ? " · " + Ui.age(item.latestTime) : ""));
        head.setPadding(0, dp(18), 0, dp(4));
        forumBox.addView(head);
        TextView l = Ui.text(this, 14.5f, Ui.FG);
        l.setAlpha(0.9f);
        l.setLineSpacing(0, 1.12f);
        l.setTextIsSelectable(true);
        l.setText(item.latest);
        forumBox.addView(l);
    }

    private void showComments(String c) {
        if (c.isEmpty()) { commentsHead.setVisibility(View.GONE); commentsView.setVisibility(View.GONE); return; }
        commentsView.setText(c);
    }

    /** Explain / How would I use this? — cached for the session; tap again on a cached one = ask anew */
    private void claude(String mode) {
        if (busy) return;
        String k = item.id + "|" + mode;
        if (mode.equals(base) && answers.containsKey(k)) { answers.remove(k); }
        else if (answers.containsKey(k)) { base = mode; text.setLength(0); text.append(answers.get(k)); render(); followRow.setVisibility(View.VISIBLE); return; }
        base = mode;
        text.setLength(0);
        send(mode, null);
    }

    private void followUp() {
        String q = question.getText().toString().trim();
        if (q.isEmpty() || busy || base == null) return;
        send("ask", q);
    }

    private void send(String mode, String q) {
        Store st = Store.get(this);
        st.mark(st.opened, item.id, true);
        String thread = q != null ? text.toString() : null;
        int before = text.length();
        if (q != null) text.append("\n\n**You:** ").append(q).append("\n\n");
        setBusy(true, q != null ? "Asking…" : mode.equals("apply") ? "Thinking about your hardware…" : "Reading the article…");
        render();
        String b = base;
        new Thread(() -> {
            JSONObject art = new JSONObject();
            try {
                String body = Forum.supported(item) ? "" : Articles.get(this, item.url);      // on disk if the background job saved it
                String disc = commentCache.get(item.id);
                if (disc == null && (item.thread.contains("news.ycombinator.com") || item.thread.contains("lobste.rs/s/"))) {
                    disc = Fetch.comments(item, 4);
                    commentCache.put(item.id, disc);
                }
                if (Forum.supported(item)) {        // the thread, not the page dump (build 30)
                    Forum.Thread t = forum != null ? forum : Forum.load(this, item);
                    if (t != null) body = Forum.forClaude(t, item);
                }
                art.put("title", item.title).put("source", item.source + (item.threadSite.isEmpty() || item.threadSite.equals(item.source) ? "" : " (via " + item.threadSite + ")"))
                   .put("url", item.url).put("date", DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(item.time)))
                   .put("text", body.isEmpty() ? item.summary : body).put("discussion", disc == null ? "" : disc);
                if ("apply".equals(b)) art.put("profile", BenchActivity.profile(this));
            } catch (Exception ignored) { }
            runOnUiThread(() -> {
                claudeStatus.setText("Claude is answering…");
                Ask.ask(this, mode, b, art, q, thread, new Ask.Listener() {
                    @Override public void delta(String t) { claudeStatus.setVisibility(View.GONE); text.append(t); render(); }
                    @Override public void done() {
                        setBusy(false, null);
                        answers.put(item.id + "|" + b, text.toString());
                        String part = text.substring(Math.min(text.length(), q != null ? before : 0)).trim();
                        note(q != null ? "Follow-up: " + q : "apply".equals(b) ? "How I could use this" : "Explained", part);
                        if (q != null) question.setText("");
                        followRow.setVisibility(View.VISIBLE);
                        render();
                    }
                    @Override public void error(String m) {
                        text.setLength(q != null ? before : 0);
                        setBusy(false, null);
                        render();
                        if (q != null) Toast.makeText(ItemActivity.this, "Claude: " + m, Toast.LENGTH_LONG).show();
                        else { claudeStatus.setTextColor(Ui.RED); claudeStatus.setText("Claude: " + m); claudeStatus.setVisibility(View.VISIBLE); }
                    }
                });
            });
        }, "bench-article").start();
    }

    private void render() {
        answer.setText(Md.render(text.toString(), Ui.GREEN));
        answer.setVisibility(text.length() > 0 ? View.VISIBLE : View.GONE);
        listenB.setVisibility(text.length() > 0 && !busy ? View.VISIBLE : View.GONE);
        tryB.setVisibility("apply".equals(base) && text.length() > 0 && !busy ? View.VISIBLE : View.GONE);
    }

    /** "Try it": an experiment folder with Claude's plan as README.md on the build host, proto or the phone,
     *  opened in Workstation with a draft first message (ws-agent new_project, build 28) */
    private void tryIt() {
        String[] hosts = {"the build host", "proto", "phone"};
        new android.app.AlertDialog.Builder(this).setTitle("Try it on…")
                .setItems(new String[] {"the build host (the board)", "proto (the test system — boot it first)", "the phone"}, (d, w) -> {
                    String slug = item.title.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
                    if (slug.length() > 40) slug = slug.substring(0, 40).replaceAll("-+$", "");
                    if (slug.isEmpty()) slug = "experiment";
                    slug += "-" + new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.ROOT).format(new Date());
                    String readme = "# " + item.title + "\n\n"
                            + "Source: " + item.source + " \u2014 " + item.url + "\n"
                            + (item.thread.isEmpty() || item.thread.equals(item.url) ? "" : "Discussion: " + item.thread + "\n")
                            + "Started from Bench on " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date()) + ".\n\n"
                            + "## Plan (Claude, \u201cHow would I use this?\u201d)\n\n" + text.toString().trim() + "\n\n## Notes\n\n";
                    String draft = "Read README.md \u2014 it's a plan from Bench for trying \u201c" + item.title
                            + "\u201d on this machine. Check what it needs here, then help me with the first step.";
                    Intent i = new Intent().setClassName("lineage.rango.nixbridge", "lineage.rango.nixbridge.WorkstationActivity")
                            .putExtra("bench_experiment", true).putExtra("host", hosts[w]).putExtra("name", slug)
                            .putExtra("readme", readme).putExtra("draft", draft);
                    try {
                        // lets Workstation check that the request really comes from Bench
                        startActivity(i, android.app.ActivityOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
                    } catch (RuntimeException e) {
                        Toast.makeText(this, "Workstation isn't available", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", null).show();
    }

    /** the notebook: ~/bench/notes/YYYY-MM.md in Nix-on-Droid (bench-note; best effort) */
    private void note(String heading, String body) {
        if (body == null || body.trim().isEmpty() || !item.url.startsWith("http")) return;
        String src = item.source + (item.threadSite.isEmpty() || item.threadSite.equals(item.source) ? "" : " via " + item.threadSite);
        Nix.run(this, "bench-note", new String[] {item.title, item.url, src, heading, body.length() > 40000 ? body.substring(0, 40000) : body});
    }

    /** read the answer aloud with Android's on-device speech (no network) */
    private void listen() {
        if (speaking && tts != null) { tts.stop(); speaking = false; listenB.setText("Listen"); return; }
        String plain = text.toString().replaceAll("\\*\\*|^#+\\s*|`", "").replaceAll("(?m)^\\s*- ", "").replaceAll("(?m)^#+\\s*", "");
        Runnable go = () -> {
            speaking = true;
            listenB.setText("Stop");
            int n = 0;
            for (String para : plain.split("\n\\s*\n")) {
                if (para.trim().isEmpty()) continue;
                tts.speak(para.trim(), n++ == 0 ? android.speech.tts.TextToSpeech.QUEUE_FLUSH : android.speech.tts.TextToSpeech.QUEUE_ADD, null, "p" + n);
            }
            tts.speak(" ", android.speech.tts.TextToSpeech.QUEUE_ADD, null, "end");
        };
        if (tts != null) { go.run(); return; }
        tts = new android.speech.tts.TextToSpeech(this, status -> runOnUiThread(() -> {
            if (status != android.speech.tts.TextToSpeech.SUCCESS) { Toast.makeText(this, "No speech engine", Toast.LENGTH_SHORT).show(); tts = null; return; }
            tts.setLanguage(java.util.Locale.US);
            tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
                @Override public void onStart(String id) { }
                @Override public void onDone(String id) { if ("end".equals(id)) runOnUiThread(() -> { speaking = false; listenB.setText("Listen"); }); }
                @Override public void onError(String id) { runOnUiThread(() -> { speaking = false; listenB.setText("Listen"); }); }
            });
            go.run();
        }));
    }

    @Override
    protected void onDestroy() {
        if (tts != null) { tts.stop(); tts.shutdown(); }
        super.onDestroy();
    }

    private void setBusy(boolean b, String msg) {
        busy = b;
        explainB.setEnabled(!b);
        if (listenB != null) listenB.setVisibility(!b && text.length() > 0 ? View.VISIBLE : View.GONE);
        applyB.setEnabled(!b);
        askB.setEnabled(!b);
        if (msg != null) { claudeStatus.setTextColor(Ui.GREY); claudeStatus.setText(msg); claudeStatus.setVisibility(View.VISIBLE); }
        else if (!b) claudeStatus.setVisibility(View.GONE);
        if (b) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private void updateSave() {
        saveB.setText(Store.get(this).saved.contains(item.id) ? "Saved ✓" : "Save");
    }

    // ---- layout ------------------------------------------------------------------------------
    private View layout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        Ui.insets(root);

        scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(14), dp(18), dp(18));

        TextView meta = Ui.text(this, 13, Ui.GREY);
        metaView = meta;
        StringBuilder m = new StringBuilder(item.source).append(" · ")
                .append(DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(item.time)));
        if (item.points > 0) m.append(" · ").append(item.points).append(" ▲");
        if (item.comments > 0) m.append(" · ").append(item.comments).append(" comments");
        meta.setText(m);
        body.addView(meta);

        TextView title = Ui.text(this, 21, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setText(item.title);
        title.setTextIsSelectable(true);
        title.setPadding(0, dp(6), 0, dp(8));
        body.addView(title);

        summaryView = Ui.text(this, 15.5f, Ui.FG);
        summaryView.setText(item.summary);
        summaryView.setTextIsSelectable(true);
        summaryView.setLineSpacing(0, 1.15f);
        summaryView.setVisibility(item.summary.isEmpty() && !Forum.supported(item) ? View.GONE : View.VISIBLE);
        body.addView(summaryView);
        forumBox = new LinearLayout(this);
        forumBox.setOrientation(LinearLayout.VERTICAL);
        body.addView(forumBox);

        HorizontalScrollView hs1 = new HorizontalScrollView(this);
        hs1.setHorizontalScrollBarEnabled(false);
        LinearLayout row1 = new LinearLayout(this);
        row1.setPadding(0, dp(14), 0, dp(4));
        addB(row1, Ui.button(this, item.kind.equals("paper") ? "Open paper" : item.kind.equals("talk") ? "Open talk" : "Open"), v -> openUrl(item.url));
        if (!item.thread.isEmpty() && !item.thread.equals(item.url))
            addB(row1, Ui.button(this, item.threadSite.equals("Video") ? "Video" : "Discussion"), v -> openUrl(item.thread));
        saveB = Ui.button(this, "Save");
        addB(row1, saveB, v -> {
            Store st = Store.get(this);
            boolean on = !st.saved.contains(item.id);
            st.mark(st.saved, item.id, on);
            updateSave();
            if (on) note("Saved", item.summary.isEmpty() ? "(no summary)" : item.summary);
        });
        updateSave();
        addB(row1, Ui.button(this, "More like this"), v -> {
            if (Store.get(this).vector(item.id) == null) { Toast.makeText(this, "Not embedded yet (needs the TPU server)", Toast.LENGTH_SHORT).show(); return; }
            startActivity(new Intent(this, BenchActivity.class).putExtra("like", item.id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
        });
        addB(row1, Ui.button(this, "Not for me"), v -> {
            Store st = Store.get(this);
            st.mark(st.dismissed, item.id, true);
            Toast.makeText(this, "Fewer like this", Toast.LENGTH_SHORT).show();
            finish();
        });
        addB(row1, Ui.button(this, "Copy link"), v -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("link", item.url));
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
        });
        addB(row1, Ui.button(this, "Use for my job…"), v ->       // the whole text, for something specific (DocsActivity)
                startActivity(new Intent(this, DocsActivity.class).putExtra("url", item.url)));
        hs1.addView(row1);
        body.addView(hs1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setPadding(0, dp(4), 0, dp(4));
        explainB = Ui.button(this, "Explain");
        explainB.setTextColor(Ui.GREEN);
        addB(row2, explainB, v -> claude("explain"));
        applyB = Ui.button(this, "How would I use this?");
        applyB.setTextColor(Ui.GREEN);
        addB(row2, applyB, v -> claude("apply"));
        listenB = Ui.button(this, "Listen");
        listenB.setVisibility(View.GONE);
        addB(row2, listenB, v -> listen());
        tryB = Ui.button(this, "Try it\u2026");
        tryB.setTextColor(Ui.YELLOW);
        tryB.setVisibility(View.GONE);
        addB(row2, tryB, v -> tryIt());
        body.addView(row2);
        TextView hint = Ui.text(this, 12, Ui.GREY);
        hint.setText("Claude, on your own login — only when you tap. ⋯ on the main screen → My hardware.");
        body.addView(hint);

        commentsHead = Ui.text(this, 15, Ui.AQUA);
        commentsHead.setText("From the discussion");
        commentsHead.setTypeface(Typeface.DEFAULT_BOLD);
        commentsHead.setPadding(0, dp(18), 0, dp(6));
        commentsHead.setVisibility(View.GONE);
        body.addView(commentsHead);
        commentsView = Ui.text(this, 14, Ui.FG);
        commentsView.setAlpha(0.9f);
        commentsView.setLineSpacing(0, 1.12f);
        commentsView.setTextIsSelectable(true);
        commentsView.setVisibility(View.GONE);
        body.addView(commentsView);

        claudeStatus = Ui.text(this, 14, Ui.GREY);
        claudeStatus.setPadding(0, dp(16), 0, 0);
        claudeStatus.setVisibility(View.GONE);
        body.addView(claudeStatus);
        answer = Ui.text(this, 15.5f, Ui.FG);
        answer.setLineSpacing(0, 1.15f);
        answer.setTextIsSelectable(true);
        answer.setPadding(0, dp(16), 0, 0);
        answer.setVisibility(View.GONE);
        body.addView(answer);

        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        followRow = new LinearLayout(this);
        followRow.setGravity(Gravity.CENTER_VERTICAL);
        followRow.setPadding(dp(12), dp(4), dp(12), dp(8));
        followRow.setVisibility(View.GONE);
        question = new EditText(this);
        question.setHint("Ask a follow-up…");
        question.setHintTextColor(Ui.GREY);
        question.setTextColor(Ui.FG);
        question.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        question.setImeOptions(EditorInfo.IME_ACTION_SEND);
        question.setOnEditorActionListener((v, id, ev) -> { followUp(); return true; });
        followRow.addView(question, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        askB = Ui.button(this, "Ask");
        askB.setOnClickListener(v -> followUp());
        followRow.addView(askB);
        root.addView(followRow);
        return root;
    }

    private void addB(LinearLayout row, Button b, View.OnClickListener l) {
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(dp(8));
        row.addView(b, lp);
    }
}
