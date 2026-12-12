package lineage.rango.bench;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Documents (build 35): long manuals, standards and papers, read for a job. Add a PDF or a link — here or by sharing it to
 * Bench — and DocActivity asks what you are working on. The board keeps the text; the PDF itself isn't kept anywhere.
 */
public class DocsActivity extends Activity {
    /** another app of this ROM (Rounds) asks: what do my documents say about this? ("goal"; the reader sends it) */
    static final String ASK = "lineage.rango.bench.ASK_LIBRARY";
    private static final int PICK = 1;
    private static final Pattern LINK = Pattern.compile("https?://\\S+");

    private LinearLayout list;
    private TextView status;
    private boolean busy;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(layout());
        if (state == null) shared(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        shared(i);
    }

    @Override protected void onResume() {
        super.onResume();
        if (!busy) load();
    }

    // ---- adding ------------------------------------------------------------------------------
    private void shared(Intent i) {
        if (i == null) return;
        if (Intent.ACTION_SEND.equals(i.getAction())) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (u != null) { confirmPdf(u); return; }
            CharSequence t = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
            Matcher m = LINK.matcher(t == null ? "" : t);
            if (m.find()) addLink(m.group()); else toast("No link in what was shared");
        } else if (i.getStringExtra("url") != null) addLink(i.getStringExtra("url"));
        else if (ASK.equals(i.getAction())) askAll(i.getStringExtra("goal"));      // e.g. a finding in the Rounds app
    }

    private void pick() {
        if (busy) return;
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf"), PICK);
        } catch (RuntimeException e) { toast("No file picker"); }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == PICK && res == RESULT_OK && data != null && data.getData() != null) confirmPdf(data.getData());
    }

    private void confirmPdf(Uri u) {
        String name = "document.pdf";
        long size = -1;
        try (Cursor c = getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                if (!c.isNull(0)) name = c.getString(0);
                if (!c.isNull(1)) size = c.getLong(1);
            }
        } catch (RuntimeException e) { Log.w(Library.TAG, "name: " + e); }
        if (size > Library.MAX_PDF) { say("This PDF is too big (60 MB at most).", Ui.RED); return; }
        String n = name;
        new AlertDialog.Builder(this).setTitle("Add to your documents?")
                .setMessage(n + (size > 0 ? String.format(Locale.ENGLISH, " (%.1f MB)", size / 1e6) : "") + "\n\nYour board keeps its text. When you ask about it, the pages "
                        + "that matter go to Claude. Only add what you may use this way — work documents need your employer's permission.")
                .setPositiveButton("Add", (d, w) -> addPdf(u, n)).setNegativeButton("Cancel", null).show();
    }

    private void addPdf(Uri u, String name) {
        if (busy) return;
        busy = true;
        say("Sending " + name + " to your board…", Ui.GREY);
        new Thread(() -> {
            File f = new File(getCacheDir(), "adding.pdf");
            boolean ok = false;
            try (InputStream in = getContentResolver().openInputStream(u); OutputStream out = new FileOutputStream(f)) {
                byte[] b = new byte[1 << 16];
                long n = 0;
                for (int k; in != null && (k = in.read(b)) > 0 && n <= Library.MAX_PDF; n += k) out.write(b, 0, k);
                ok = n > 0 && n <= Library.MAX_PDF;
            } catch (IOException | RuntimeException e) { Log.w(Library.TAG, "pdf: " + e); }
            boolean got = ok;
            runOnUiThread(() -> {
                if (!got) { busy = false; say("This file can't be read.", Ui.RED); drop(f); return; }
                Library.pdf(this, f, name, (o, err) -> { drop(f); added(o, err); });
            });
        }, "bench-pdf").start();
    }

    private static void drop(File f) { if (f.exists() && !f.delete()) Log.w(Library.TAG, "copy not deleted"); }

    private void addLink(String url) {
        if (busy) return;
        busy = true;
        say("Your board is fetching the page…", Ui.GREY);
        Library.link(this, url, this::added);
    }

    private void askLink() {
        EditText e = new EditText(this);
        e.setHint("https://…");
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        int p = Ui.dp(this, 20);
        LinearLayout l = new LinearLayout(this);
        l.setPadding(p, p / 2, p, 0);
        l.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this).setTitle("Add a link").setMessage("A web page or a PDF on the internet.").setView(l)
                .setPositiveButton("Add", (d, w) -> {
                    Matcher m = LINK.matcher(e.getText().toString().trim());
                    if (m.find()) addLink(m.group()); else toast("That isn't a link");
                }).setNegativeButton("Cancel", null).show();
    }

    private void added(JSONObject o, String err) {
        busy = false;
        if (err != null) { load(); say("Not added: " + err + ".", Ui.RED); return; }
        say(null, Ui.GREY);
        open(o);
    }

    // ---- list --------------------------------------------------------------------------------
    private void load() {
        if (list.getChildCount() == 0) say("Asking your board…", Ui.GREY);
        Library.list(this, (o, err) -> {
            if (isDestroyed() || busy) return;
            if (err != null) { say("No list: " + err + ".", Ui.RED); return; }
            say(null, Ui.GREY);
            show(o.optJSONArray("docs"));
        });
    }

    private void show(JSONArray a) {
        list.removeAllViews();
        if (a == null || a.length() == 0) {
            TextView t = Ui.text(this, 15, Ui.GREY);
            t.setText("No documents yet. Add a manual, standard or paper as PDF or link — or share one to Bench from another app. "
                    + "Then say what you are working on, and you get what it says for that job, with page numbers — or that it won't help.");
            t.setPadding(0, dp(8), 0, 0);
            list.addView(t);
            return;
        }
        if (a.length() > 1) {
            TextView all = Ui.text(this, 16, Ui.GREEN);
            all.setText("Ask all " + a.length() + " documents");
            all.setTypeface(Typeface.DEFAULT_BOLD);
            all.setBackground(Ui.round(Ui.BG_RAISED, 14, this));
            all.setPadding(dp(14), dp(12), dp(14), dp(12));
            all.setOnClickListener(v -> askAll(null));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(10);
            list.addView(all, lp);
        }
        for (int i = 0; i < a.length(); i++) {
            JSONObject d = a.optJSONObject(i);
            if (d == null) continue;
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(Ui.round(Ui.BG_CARD, 14, this));
            card.setPadding(dp(14), dp(12), dp(14), dp(12));
            TextView t = Ui.text(this, 16, Ui.FG);
            t.setText(d.optString("title"));
            t.setTypeface(Typeface.DEFAULT_BOLD);
            card.addView(t);
            TextView m = Ui.text(this, 13, Ui.GREY);
            String src = d.optString("source");
            if (src.startsWith("http")) { String h = Uri.parse(src).getHost(); src = h != null ? h : src; }
            m.setText(d.optInt("pages") + (d.optBoolean("web") ? " parts" : " pages") + " · " + src + " · added " + Ui.age(d.optLong("added") * 1000) + " ago"
                    + (DocActivity.hasAnswer(this, d.optString("id")) ? " · answered" : ""));
            m.setPadding(0, dp(4), 0, 0);
            card.addView(m);
            card.setOnClickListener(v -> open(d));
            card.setOnLongClickListener(v -> { hold(d); return true; });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(10);
            list.addView(card, lp);
        }
        TextView hint = Ui.text(this, 13, Ui.GREY);
        hint.setText("Long-press a document to rename or delete it.");
        list.addView(hint);
    }

    private void open(JSONObject d) {
        startActivity(new Intent(this, DocActivity.class).putExtra("id", d.optString("id")).putExtra("title", d.optString("title"))
                .putExtra("pages", d.optInt("pages")).putExtra("web", d.optBoolean("web")).putExtra("source", d.optString("source")));
    }

    private void askAll(String goal) {
        Intent i = new Intent(this, DocActivity.class).putExtra("id", DocActivity.ALL).putExtra("title", "All my documents");
        if (goal != null) i.putExtra("goal", goal.substring(0, Math.min(goal.length(), 900)));
        startActivity(i);
    }

    private void hold(JSONObject d) {
        new AlertDialog.Builder(this).setTitle(d.optString("title")).setItems(new String[] {"Rename", "Delete"}, (x, w) -> {
            if (w == 0) rename(d); else remove(d);
        }).show();
    }

    private void rename(JSONObject d) {
        EditText e = new EditText(this);
        e.setText(d.optString("title"));
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        LinearLayout l = new LinearLayout(this);
        l.setPadding(dp(20), dp(8), dp(20), 0);
        l.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this).setTitle("Rename").setView(l).setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (x, w) -> Library.rename(this, d.optString("id"), e.getText().toString(), (o, err) -> {
                    if (err != null) say("Not renamed: " + err + ".", Ui.RED); else show(o.optJSONArray("docs"));
                })).show();
    }

    private void remove(JSONObject d) {
        new AlertDialog.Builder(this).setTitle("Delete this document?").setMessage(d.optString("title") + "\n\nIts text on your board and your answers here are deleted.")
                .setPositiveButton("Delete", (x, w) -> Library.delete(this, d.optString("id"), (o, err) -> {
                    if (err != null) { say("Not deleted: " + err + ".", Ui.RED); return; }
                    DocActivity.forget(this, d.optString("id"));
                    show(o.optJSONArray("docs"));
                })).setNegativeButton("Cancel", null).show();
    }

    // ---- small things ------------------------------------------------------------------------
    private int dp(float v) { return Ui.dp(this, v); }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private void say(String s, int color) {
        status.setText(s);
        status.setTextColor(color);
        status.setVisibility(s == null ? View.GONE : View.VISIBLE);
    }

    private View layout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        Ui.insets(root);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(8), dp(12), dp(8));
        TextView title = Ui.text(this, 20, Ui.FG);
        title.setText("Documents");
        title.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        View pdf = Ui.button(this, "Add PDF"), link = Ui.button(this, "Add link");
        pdf.setOnClickListener(v -> pick());
        link.setOnClickListener(v -> { if (!busy) askLink(); });
        bar.addView(pdf);
        LinearLayout.LayoutParams m = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        m.setMarginStart(dp(8));
        bar.addView(link, m);
        root.addView(bar);
        status = Ui.text(this, 14, Ui.GREY);
        status.setPadding(dp(16), 0, dp(16), dp(8));
        status.setVisibility(View.GONE);
        root.addView(status);
        ScrollView sv = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(16), dp(4), dp(16), dp(24));
        sv.addView(list);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return root;
    }
}
