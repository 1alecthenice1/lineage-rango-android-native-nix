package lineage.rango.bench;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Bench (build 28): reading on computing infrastructure and hardware utilization — how software
 * maps onto hardware — across embedded, IoT, industrial automation, RF/signals, infrastructure
 * and silicon. Engineering blogs, arXiv papers, Hacker News / Lobsters / forum threads and
 * conference talks, ranked on the phone (TPU embeddings + what the reader saves and opens);
 * Claude explains a piece or suggests how to use it only when asked (ItemActivity).
 */
public class BenchActivity extends Activity {
    static final String PREFS = "bench";
    private static final long AUTO_REFRESH_MS = 60 * 60_000L;

    private final List<Item> shown = new ArrayList<>();
    private String mode = Engine.MODE_FOR_YOU;
    private String query = "";
    private float[] queryVec;
    private ListView list;
    private TextView status;
    private EditText search;
    private LinearLayout chips;
    private final Adapter adapter = new Adapter();
    private static volatile boolean refreshing;

    private static final String[][] MODES = {
        {Engine.MODE_FOR_YOU, "For you"}, {Engine.MODE_LATEST, "Latest"}, {Engine.MODE_SAVED, "Saved"},
        {"docs", "Documents"}, {"themes", "Themes"}, {"source:" + Source.UPSTREAMS, "Your projects"},
        {"topic:embedded", "Embedded"}, {"topic:iot", "IoT"}, {"topic:industrial", "Industrial"},
        {"topic:rf", "RF & signals"}, {"topic:infra", "Infrastructure"}, {"topic:silicon", "Silicon"},
        {"kind:paper", "Papers"}, {"kind:talk", "Talks"}, {"kind:discussion", "Discussions"},
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(layout());
        if (state != null) mode = state.getString("mode", mode);
        buildChips();
        RefreshJob.schedule(this);
    }

    @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); out.putString("mode", mode); }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
        long last = prefs().getLong("lastRefresh", 0);
        if (System.currentTimeMillis() - last > AUTO_REFRESH_MS) refresh(false);
        else status(summaryLine());
    }

    private SharedPreferences prefs() { return getSharedPreferences(PREFS, MODE_PRIVATE); }

    // ---- data ------------------------------------------------------------------------------
    private void reload() {
        String m = mode, q = query;
        float[] qv = queryVec;
        new Thread(() -> {
            List<Item> items = Engine.list(this, m, qv, q, 300);
            runOnUiThread(() -> {
                if (!m.equals(mode) || !q.equals(query)) return;
                shown.clear();
                shown.addAll(items);
                adapter.notifyDataSetChanged();
                if (items.isEmpty()) status(emptyLine());
            });
        }, "bench-list").start();
    }

    private void refresh(boolean force) {
        if (refreshing) return;
        refreshing = true;
        status("Reading sources…");
        new Thread(() -> {
            int added = Engine.refresh(this, force, msg -> runOnUiThread(() -> status(msg)));
            prefs().edit().putLong("lastRefresh", System.currentTimeMillis()).apply();
            refreshing = false;
            runOnUiThread(() -> {
                reload();
                status(summaryLine() + (added > 0 ? " · " + added + " new" : ""));
            });
        }, "bench-refresh").start();
    }

    private void doSearch() {
        String q = search.getText().toString().trim();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
        query = q;
        queryVec = null;
        if (q.isEmpty()) { reload(); return; }
        status("Searching…");
        new Thread(() -> {
            float[] v = null;
            try {
                List<float[]> r = Nix.embed(this, Collections.singletonList(q));
                if (r.get(0) != null) v = Engine.cut(r.get(0));
            } catch (Exception ignored) { }      // keyword search instead
            float[] got = v;
            runOnUiThread(() -> {
                if (!q.equals(query)) return;
                queryVec = got;
                status(got != null ? "Closest to “" + q + "” (TPU)" : "Containing “" + q + "”");
                reload();
            });
        }, "bench-search").start();
    }

    private String summaryLine() {
        Store st = Store.get(this);
        long last = prefs().getLong("lastRefresh", 0);
        return (last > 0 ? "Updated " + Ui.age(last) + " ago" : "Not updated yet") + " · " + st.items.size() + " items"
                + (st.saved.isEmpty() ? "" : " · " + st.saved.size() + " saved");
    }

    private String emptyLine() {
        if (mode.equals(Engine.MODE_SAVED)) return "Nothing saved yet — long-press a card or use Save on its page.";
        if (Store.get(this).items.isEmpty()) return refreshing ? "Reading sources…" : "No items yet — tap ↻ to read the sources.";
        return "Nothing here yet.";
    }

    private void status(String s) { status.setText(s); }

    // ---- layout ------------------------------------------------------------------------------
    private int dp(float v) { return Ui.dp(this, v); }

    private View layout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        Ui.insets(root);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(8), dp(8), dp(4));
        TextView title = Ui.text(this, 22, Ui.FG);
        title.setText("Bench");
        title.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView refresh = Ui.chip(this, "↻", false);
        refresh.setOnClickListener(v -> refresh(true));
        bar.addView(refresh);
        TextView more = Ui.chip(this, "⋯", false);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ml.setMarginStart(dp(8));
        more.setOnClickListener(this::menu);
        bar.addView(more, ml);
        root.addView(bar);

        search = new EditText(this);
        search.setHint("Search ideas, techniques, parts…");
        search.setHintTextColor(Ui.GREY);
        search.setTextColor(Ui.FG);
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((v, id, ev) -> { doSearch(); return true; });
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.setMargins(dp(16), 0, dp(16), 0);
        root.addView(search, sl);

        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        chips = new LinearLayout(this);
        chips.setPadding(dp(12), dp(6), dp(12), dp(6));
        hs.addView(chips);
        root.addView(hs);

        status = Ui.text(this, 13, Ui.GREY);
        status.setPadding(dp(16), 0, dp(16), dp(4));
        root.addView(status);

        list = new ListView(this);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setSelector(android.R.color.transparent);
        list.setOnItemClickListener((p, v, pos, id) -> open(shown.get(pos)));
        list.setOnItemLongClickListener((p, v, pos, id) -> { quick(v, shown.get(pos)); return true; });
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return root;
    }

    private void buildChips() {
        chips.removeAllViews();
        for (String[] m : MODES) {
            TextView c = Ui.chip(this, m[1], m[0].equals(mode) || (m[0].equals("themes") && mode.startsWith("theme:")));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(8));
            c.setOnClickListener(v -> setMode(m[0]));
            chips.addView(c, lp);
        }
    }

    void setMode(String m) {
        if (m.equals("themes")) { themes(); return; }
        if (m.equals("docs")) { startActivity(new Intent(this, DocsActivity.class)); return; }
        mode = m;
        query = "";
        queryVec = null;
        search.setText("");
        buildChips();
        list.setSelection(0);
        status(m.startsWith("like:") ? "More like the item you picked"
                : m.startsWith("theme:") ? "Theme: " + themeLabel(Integer.parseInt(m.substring(6)))
                : m.startsWith("source:") ? m.substring(7) + " \u2014 the build host's weekly upstream-watch findings (over the tailnet)"
                : summaryLine());
        reload();
    }

    private String themeLabel(int k) {
        List<Themes.Theme> t = Themes.last();
        return k >= 0 && k < t.size() ? t.get(k).label : "";
    }

    /** this week's themes (TPU clusters) → pick one; also the way into Connections */
    private void themes() {
        status("Finding this week's themes…");
        new Thread(() -> {
            List<Themes.Theme> t = Themes.compute(this);
            runOnUiThread(() -> {
                if (t == null || t.isEmpty()) {
                    status(summaryLine());
                    new AlertDialog.Builder(this).setTitle("Themes")
                            .setMessage("Themes need this week's items embedded on the TPU (the system app does this; the dev copy can't).")
                            .setPositiveButton("OK", null).show();
                    return;
                }
                String[] labels = new String[t.size()];
                for (int k = 0; k < t.size(); k++)
                    labels[k] = (t.get(k).rising ? "\u2191 " : "") + t.get(k).label + "  (" + t.get(k).ids.size() + ")";
                status(summaryLine());
                new AlertDialog.Builder(this).setTitle("This week's themes (\u2191 rising)")
                        .setItems(labels, (d, w) -> setMode("theme:" + w))
                        .setNeutralButton("Connections in my saves", (d, w) -> startActivity(new Intent(this, ConnectionsActivity.class)))
                        .setNegativeButton("Close", null).show();
            });
        }, "bench-themes").start();
    }

    private void suggested() {
        status("Looking for sites you keep reading…");
        new Thread(() -> {
            List<Discover.Suggestion> s = Discover.suggest(this, 6);
            runOnUiThread(() -> {
                status(summaryLine());
                if (s.isEmpty()) {
                    new AlertDialog.Builder(this).setTitle("Suggested sources")
                            .setMessage("Nothing yet: suggestions come from sites you save or open from at least twice that Bench doesn't read yet (and that have a feed).")
                            .setPositiveButton("OK", null).show();
                    return;
                }
                String[] labels = new String[s.size()];
                boolean[] on = new boolean[s.size()];
                for (int k = 0; k < s.size(); k++) labels[k] = s.get(k).name + " \u2014 " + s.get(k).host;
                new AlertDialog.Builder(this).setTitle("Add these sources?")
                        .setMultiChoiceItems(labels, on, (d, w, c) -> on[w] = c)
                        .setPositiveButton("Add", (d, w) -> {
                            int n = 0;
                            for (int k = 0; k < s.size(); k++) if (on[k]) { Discover.add(this, s.get(k)); n++; }
                            if (n > 0) { Toast.makeText(this, n + " added \u2014 read on the next refresh", Toast.LENGTH_SHORT).show(); refresh(false); }
                        })
                        .setNegativeButton("Not now", null).show();
            });
        }, "bench-discover").start();
    }

    private void added() {
        List<String> names = new ArrayList<>();
        for (Source s : Source.all(this)) if (Source.byName(s.name) == null) names.add(s.name);
        if (names.isEmpty()) { Toast.makeText(this, "No added sources", Toast.LENGTH_SHORT).show(); return; }
        boolean[] rm = new boolean[names.size()];
        new AlertDialog.Builder(this).setTitle("Remove added sources")
                .setMultiChoiceItems(names.toArray(new String[0]), rm, (d, w, c) -> rm[w] = c)
                .setPositiveButton("Remove", (d, w) -> {
                    java.util.Set<String> out = new java.util.HashSet<>();
                    for (int k = 0; k < names.size(); k++) if (rm[k]) out.add(names.get(k));
                    Discover.remove(this, out);
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void open(Item i) {
        startActivity(new Intent(this, ItemActivity.class).putExtra("id", i.id));
    }

    private void quick(View anchor, Item i) {
        Store st = Store.get(this);
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, st.saved.contains(i.id) ? "Unsave" : "Save");
        pm.getMenu().add(0, 2, 0, "More like this");
        pm.getMenu().add(0, 3, 0, "Not for me");
        pm.setOnMenuItemClickListener(mi -> {
            switch (mi.getItemId()) {
                case 1: st.mark(st.saved, i.id, !st.saved.contains(i.id)); adapter.notifyDataSetChanged(); break;
                case 2: likeThis(i); break;
                case 3: st.mark(st.dismissed, i.id, true); shown.remove(i); adapter.notifyDataSetChanged();
                        Toast.makeText(this, "Fewer like this", Toast.LENGTH_SHORT).show(); break;
                default: break;
            }
            return true;
        });
        pm.show();
    }

    private void likeThis(Item i) {
        if (Store.get(this).vector(i.id) == null) { Toast.makeText(this, "Not embedded yet (needs the TPU server)", Toast.LENGTH_SHORT).show(); return; }
        setMode("like:" + i.id);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String like = intent.getStringExtra("like");
        if (like != null) setMode("like:" + like);
    }

    private void menu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "My hardware (for “How would I use this?”)");
        pm.getMenu().add(0, 3, 0, "Connections in my saves");
        pm.getMenu().add(0, 4, 0, "Suggested sources");
        pm.getMenu().add(0, 5, 0, "Added sources");
        pm.getMenu().add(0, 2, 0, "Sources");
        pm.setOnMenuItemClickListener(mi -> {
            switch (mi.getItemId()) {
                case 1: hardware(this); break;
                case 3: startActivity(new Intent(this, ConnectionsActivity.class)); break;
                case 4: suggested(); break;
                case 5: added(); break;
                default: sources(); break;
            }
            return true;
        });
        pm.show();
    }

    static final String DEFAULT_PROFILE = "Orange Pi 6 Plus single-board computer (CIX CD8180 \"Sky1\": 12-core Armv9 CPU, "
            + "Mali-G720 GPU, NPU; NixOS on the vendor 6.6 kernel), and a Pixel 10 Pro Fold phone (Google Tensor G5 with "
            + "an Edge TPU; LineageOS with native Nix). Edit this to add your other gear (SDRs, microcontrollers, PLCs, test equipment…).";

    static String profile(android.content.Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getString("profile", DEFAULT_PROFILE);
    }

    static void hardware(Activity a) {
        EditText e = new EditText(a);
        e.setText(profile(a));
        e.setMinLines(4);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        int p = Ui.dp(a, 20);
        e.setPadding(p, p, p, p);
        new AlertDialog.Builder(a)
                .setTitle("My hardware")
                .setMessage("Sent to Claude only when you tap “How would I use this?”.")
                .setView(e)
                .setPositiveButton("Save", (d, w) -> a.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString("profile", e.getText().toString().trim()).apply())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void sources() {
        Store st = Store.get(this);
        long now = System.currentTimeMillis();
        StringBuilder b = new StringBuilder();
        for (Source s : Source.all(this)) {
            int n = 0;
            for (Item i : st.items.values()) if (i.source.equals(s.name)) n++;
            Long last = st.lastFetch.get(s.name), out = st.sitOutUntil.get(s.name);
            b.append(s.name).append(" — ").append(n).append(" items, ")
             .append(last == null ? "not read yet" : "read " + Ui.age(last) + " ago");
            if (out != null && out > now) b.append(", failing (retry in ").append(Ui.age(2 * now - out)).append(")");
            b.append('\n');
        }
        TextView t = Ui.text(this, 13, Ui.FG);
        t.setText(b.toString().trim());
        t.setTextIsSelectable(true);
        int p = dp(20);
        t.setPadding(p, p, p, p);
        ScrollView sv = new ScrollView(this);
        sv.addView(t);
        new AlertDialog.Builder(this).setTitle("Sources").setView(sv).setPositiveButton("OK", null).show();
    }

    // ---- cards -------------------------------------------------------------------------------
    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int p) { return shown.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            Card c = convert != null ? (Card) convert.getTag() : new Card();
            c.bind(shown.get(pos));
            return c.root;
        }
    }

    private final class Card {
        final LinearLayout root = new LinearLayout(BenchActivity.this);
        final TextView meta = Ui.text(BenchActivity.this, 12.5f, Ui.GREY);
        final TextView title = Ui.text(BenchActivity.this, 17, Ui.FG);
        final TextView summary = Ui.text(BenchActivity.this, 14, Ui.FG);
        final TextView tags = Ui.text(BenchActivity.this, 12.5f, Ui.GREEN);
        final TextView hw = Ui.text(BenchActivity.this, 12.5f, Ui.YELLOW);

        Card() {
            LinearLayout inner = new LinearLayout(BenchActivity.this);
            inner.setOrientation(LinearLayout.VERTICAL);
            inner.setBackground(Ui.round(Ui.BG_CARD, 14, BenchActivity.this));
            inner.setPadding(dp(14), dp(12), dp(14), dp(12));
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setPadding(0, dp(4), 0, dp(4));
            summary.setMaxLines(3);
            summary.setEllipsize(TextUtils.TruncateAt.END);
            summary.setAlpha(0.85f);
            tags.setPadding(0, dp(6), 0, 0);
            inner.addView(meta);
            inner.addView(title);
            inner.addView(summary);
            inner.addView(tags);
            hw.setPadding(0, dp(4), 0, 0);
            inner.addView(hw);
            root.setPadding(dp(12), dp(5), dp(12), dp(5));
            root.addView(inner, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.setTag(this);
        }

        void bind(Item i) {
            Store st = Store.get(BenchActivity.this);
            StringBuilder m = new StringBuilder(i.source);
            m.append(" · ").append(Ui.age(i.time));
            if (!i.threadSite.isEmpty() && !i.threadSite.equals(i.source) && !i.threadSite.equals("Video")) m.append(" · ").append(i.threadSite);
            if (i.points > 0) m.append(" · ").append(i.points).append(" ▲");
            if (i.comments > 0) m.append(" · ").append(i.comments).append(" comments");
            if (st.saved.contains(i.id)) m.append(" · saved");
            meta.setText(m);
            title.setText(i.title);
            title.setAlpha(st.opened.contains(i.id) ? 0.7f : 1f);
            // forum thread known only from a reply (build 30): say so instead of passing the
            // reply off as what the thread is about
            String sum = !i.summary.isEmpty() ? i.summary : i.latest.isEmpty() ? "" : "Latest reply: " + i.latest;
            summary.setText(sum);
            summary.setVisibility(sum.isEmpty() ? View.GONE : View.VISIBLE);
            StringBuilder t = new StringBuilder();
            String kindLabel = i.kind.equals("paper") ? "paper" : i.kind.equals("talk") ? "talk" : i.kind.equals("discussion") ? "discussion" : "";
            if (!kindLabel.isEmpty()) t.append(kindLabel);
            for (String k : i.topics.split(",")) {
                Topics.Topic tp = Topics.byKey(k);
                if (tp != null) t.append(t.length() > 0 ? "  ·  " : "").append(tp.label);
            }
            if (i.code) t.append(t.length() > 0 ? "  \u00b7  " : "").append("</> has code");
            tags.setText(t);
            tags.setVisibility(t.length() == 0 ? View.GONE : View.VISIBLE);
            String part = Hardware.mentions(BenchActivity.this, i);
            hw.setText(part == null ? "" : "\u2699 mentions your hardware: " + part);
            hw.setVisibility(part == null ? View.GONE : View.VISIBLE);
        }
    }
}
