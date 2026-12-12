package lineage.rango.bench;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One document, one job: "What are you working on?" → whether and how the document helps, with page numbers, what to do
 * next, and what isn't in it; then follow-ups. The last job and its answers stay on this phone until "New job".
 */
public class DocActivity extends Activity {
    static final String ALL = "all";             // every document in the library
    // "(p. 10)", "(pp. 44-45)", "(A p. 71, B p. 9)", "(part 3)"
    private static final Pattern REFS = Pattern.compile("(?:\\b([A-Z])\\s?,?\\s)?\\b(?:pp?\\.|parts?)[\\s\\u00a0]?(\\d+(?:\\s?[,\u2013-]\\s?\\d+)*)");
    private static final Pattern NUMBER = Pattern.compile("\\d+");

    private JSONObject letters = new JSONObject();      // ALL: letter in an answer → {"id","title"}
    private String id, source;
    private boolean web, busy;
    private final StringBuilder text = new StringBuilder();
    private String goal = "";
    private TextView job, answer, status;
    private EditText input;
    private Button ask;
    private ScrollView scroll;

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("docs", MODE_PRIVATE); }

    static boolean hasAnswer(Context c, String id) { return prefs(c).contains("a:" + id); }

    static void forget(Context c, String id) { prefs(c).edit().remove("a:" + id).remove("g:" + id).remove("l:" + id).apply(); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent i = getIntent();
        id = i.getStringExtra("id");
        source = i.getStringExtra("source");
        web = i.getBooleanExtra("web", false);
        if (id == null) { finish(); return; }
        setContentView(layout(i.getStringExtra("title"), i.getIntExtra("pages", 0)));
        goal = prefs(this).getString("g:" + id, "");
        text.append(prefs(this).getString("a:" + id, ""));
        if (text.length() == 0) goal = "";
        try { letters = new JSONObject(prefs(this).getString("l:" + id, "{}")); } catch (JSONException ignored) { }
        String asked = i.getStringExtra("goal");
        if (asked != null && state == null) {            // from Rounds: ready to send, not sent
            if (text.length() > 0) newJob();
            input.setText(asked);
            input.setSelection(asked.length());
        }
        render();
    }

    private void send() {
        String q = input.getText().toString().trim();
        if (busy || q.isEmpty()) return;
        boolean follow = text.length() > 0;
        if (!follow) goal = q;
        String thread = text.toString();
        int before = text.length();
        if (follow) text.append("\n\n**You:** ").append(q).append("\n\n");
        int start = text.length();
        busy = true;
        input.setText("");
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(), 0);
        say("Starting…", Ui.GREY);
        render();
        if (follow) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        JSONObject known = new JSONObject();
        if (follow) for (Iterator<String> k = letters.keys(); k.hasNext(); ) {
            String a = k.next();
            try { known.put(a, letters.getJSONObject(a).getString("id")); } catch (JSONException ignored) { }
        } else letters = new JSONObject();
        Ask.document(this, id, goal, follow ? q : null, thread, known.length() > 0 ? known : null, new Ask.Listener() {
            @Override public void docs(JSONObject d) {
                for (Iterator<String> k = d.keys(); k.hasNext(); ) {
                    String a = k.next();
                    try { letters.put(a, d.get(a)); } catch (JSONException ignored) { }
                }
            }
            @Override public void status(String s) { say(s, Ui.GREY); }
            @Override public void delta(String t) { say(null, Ui.GREY); text.append(t); render(); }
            @Override public void done() {
                busy = false;
                say(null, Ui.GREY);
                if (text.length() == start) { failed("no answer came"); return; }
                prefs(DocActivity.this).edit().putString("g:" + id, goal).putString("a:" + id, text.toString()).putString("l:" + id, letters.toString()).apply();
                render();
            }
            @Override public void error(String m) { failed(m); }

            private void failed(String m) {
                busy = false;
                text.setLength(before);
                if (!follow) goal = "";
                input.setText(q);                     // nothing typed is lost
                render();
                say("bad request".equals(m) ? "The Claude service on this phone is older than Bench: run phone-update in Workstation, then ask again."
                        : "No answer: " + m + ".", Ui.RED);
            }
        });
    }

    private void newJob() {
        if (busy) return;
        forget(this, id);
        goal = "";
        letters = new JSONObject();
        text.setLength(0);
        say(null, Ui.GREY);
        render();
    }

    private void render() {
        job.setText(goal.isEmpty() ? "What are you working on, or what do you want to " + (id.equals(ALL) ? "know from your documents" : "get out of this document") + "? Say it the way you would to a colleague — "
                + "readings, equipment and what went wrong help." : goal);
        job.setTextColor(goal.isEmpty() ? Ui.GREY : Ui.YELLOW);
        answer.setText(linked(Md.render(text.toString().replaceAll("\\b(pp?\\.|part) (?=\\d)", "$1\u00a0"), Ui.GREEN)));     // "(p. 10)" stays on one line
        input.setHint(text.length() == 0 ? "My job…" : "Ask a follow-up…");
        ask.setEnabled(!busy);
        ask.setAlpha(busy ? 0.45f : 1f);
    }

    /** every page number opens that page: advice about equipment has to be checkable */
    private CharSequence linked(CharSequence t) {
        SpannableStringBuilder s = new SpannableStringBuilder(t);
        Matcher m = REFS.matcher(s);
        String last = null;                              // "(A p. 10, p. 12)": the second one is A's too
        int end = 0;
        while (m.find()) {
            if (s.toString().substring(end, m.start()).contains(")")) last = null;
            String doc = id;
            if (id.equals(ALL)) {
                if (m.group(1) != null) last = m.group(1);
                JSONObject d = last == null ? null : letters.optJSONObject(last);
                doc = d == null ? null : d.optString("id");
            }
            end = m.end();
            if (doc == null) continue;
            String fdoc = doc;
            Matcher n = NUMBER.matcher(s);
            n.region(m.start(2), m.end(2));
            while (n.find()) {
                int page;
                try { page = Integer.parseInt(n.group()); } catch (NumberFormatException e) { continue; }
                s.setSpan(new ClickableSpan() {
                    @Override public void onClick(View v) { open(fdoc, page); }
                    @Override public void updateDrawState(TextPaint p) { p.setColor(Ui.BLUE); p.setUnderlineText(true); }
                }, n.start(), n.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return s;
    }

    /** one page as the board has it: plain text in the page's own layout */
    private void open(String doc, int page) {
        Toast wait = Toast.makeText(this, "Opening page " + page + "…", Toast.LENGTH_SHORT);
        wait.show();
        Library.page(this, doc, page, (o, err) -> {
            wait.cancel();
            if (isDestroyed()) return;
            if (err != null) { Toast.makeText(this, "Can't open it: " + err, Toast.LENGTH_LONG).show(); return; }
            boolean w = o.optBoolean("web");
            String raw = o.optString("text");
            int columns = 0;
            for (String l : raw.split("\n")) if (l.matches(".*\\S {3,}\\S.*")) columns++;
            if (!w && columns < 3) {                     // running text: wrap it instead of scrolling sideways
                raw = raw.replaceAll("(?<=\\S)\\n(?=[\\p{L}\"'(])", " ");
                w = true;
            }
            boolean flow = w;
            TextView t = Ui.text(this, flow ? 15 : 12, Ui.FG);
            t.setText(raw);
            t.setTextIsSelectable(true);
            t.setPadding(dp(16), dp(8), dp(16), dp(16));
            ScrollView sv = new ScrollView(this);
            if (flow) sv.addView(t);
            else {                                       // tables keep their columns: scroll sideways instead of wrapping
                t.setTypeface(Typeface.MONOSPACE);
                t.setHorizontallyScrolling(true);
                HorizontalScrollView hs = new HorizontalScrollView(this);
                hs.addView(t);
                sv.addView(hs);
            }
            AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(o.optString("title") + " — " + (o.optBoolean("web") ? "part " : "page ") + page + " of " + o.optInt("pages"))
                    .setView(sv).setPositiveButton("Close", null);
            if (page < o.optInt("pages")) b.setNeutralButton("Next", (d, k) -> open(doc, page + 1));
            if (page > 1) b.setNegativeButton("Previous", (d, k) -> open(doc, page - 1));
            b.show();
        });
    }

    private void say(String s, int color) {
        status.setText(s);
        status.setTextColor(color);
        status.setVisibility(s == null ? View.GONE : View.VISIBLE);
    }

    private void menu(View v) {
        PopupMenu m = new PopupMenu(this, v);
        m.getMenu().add(0, 1, 0, "New job").setEnabled(!busy && text.length() > 0);
        m.getMenu().add(0, 2, 0, "Copy").setEnabled(text.length() > 0);
        if (source != null && source.startsWith("http")) m.getMenu().add(0, 3, 0, "Open the original");
        m.setOnMenuItemClickListener(i -> {
            if (i.getItemId() == 1) newJob();
            else if (i.getItemId() == 2) getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Bench", goal + "\n\n" + text));
            else try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(source))); } catch (RuntimeException e) { Toast.makeText(this, "Can't open it", Toast.LENGTH_SHORT).show(); }
            return true;
        });
        m.show();
    }

    private int dp(float v) { return Ui.dp(this, v); }

    private View layout(String title, int pages) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        Ui.insets(root);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(8), dp(12), dp(8));
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        TextView t = Ui.text(this, 16, Ui.FG);
        t.setText(title);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setMaxLines(2);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        names.addView(t);
        TextView p = Ui.text(this, 13, Ui.GREY);
        p.setText(id.equals(ALL) ? "Finds the manual and the page for a job" : pages + (web ? " parts" : " pages"));
        names.addView(p);
        bar.addView(names, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        View more = Ui.button(this, "⋯");
        more.setContentDescription("More");
        more.setOnClickListener(this::menu);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ml.setMarginStart(dp(8));
        bar.addView(more, ml);
        root.addView(bar);

        scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(4), dp(16), dp(16));
        body.setFocusableInTouchMode(true);              // else the answer takes the focus and the screen opens scrolled to it
        job = Ui.text(this, 15, Ui.GREY);
        job.setTextIsSelectable(true);
        body.addView(job);
        answer = Ui.text(this, 16, Ui.FG);
        answer.setTextIsSelectable(true);
        answer.setMovementMethod(LinkMovementMethod.getInstance());      // page numbers (after selectable, which sets its own)
        answer.setHighlightColor(0x40A7C080);
        answer.setLineSpacing(0, 1.15f);
        answer.setPadding(0, dp(12), 0, 0);
        body.addView(answer);
        status = Ui.text(this, 14, Ui.GREY);
        status.setPadding(0, dp(8), 0, 0);
        status.setVisibility(View.GONE);
        body.addView(status);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.BOTTOM);
        row.setPadding(dp(12), dp(6), dp(12), dp(8));
        input = new EditText(this);
        input.setTextColor(Ui.FG);
        input.setHintTextColor(Ui.GREY);
        input.setTextSize(16);
        input.setMaxLines(6);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        row.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ask = Ui.button(this, "Ask");
        ask.setTextColor(Ui.GREEN);
        ask.setOnClickListener(v -> send());
        row.addView(ask);
        root.addView(row);
        return root;
    }
}
