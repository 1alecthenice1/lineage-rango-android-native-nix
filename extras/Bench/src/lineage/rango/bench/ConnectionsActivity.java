package lineage.rango.bench;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Connections: one Claude request over the reader's saved pieces (newest 40: title, source, short
 * summary) — non-obvious links across fields and one weekend experiment for their hardware —
 * with follow-ups. Answer also goes to the notebook. Only on a tap.
 */
public class ConnectionsActivity extends Activity {
    private TextView status, answer;
    private EditText question;
    private Button ask;
    private ScrollView scroll;
    private final StringBuilder text = new StringBuilder();
    private JSONObject article;
    private boolean busy;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(layout());
        Store st = Store.get(this);
        List<Item> saved = new ArrayList<>();
        for (Item i : st.snapshot()) if (st.saved.contains(i.id)) saved.add(i);
        saved.sort((a, b) -> Long.compare(b.time, a.time));
        if (saved.size() < 3) { status.setText("Save at least 3 pieces first — Connections looks across what you saved."); return; }
        StringBuilder b = new StringBuilder();
        for (Item i : saved.subList(0, Math.min(40, saved.size())))
            b.append("- ").append(i.title).append(" (").append(i.source).append("): ")
             .append(i.summary.length() > 220 ? i.summary.substring(0, 220) + "…" : i.summary).append('\n');
        try {
            article = new JSONObject().put("title", "My saved reading (" + Math.min(40, saved.size()) + " pieces)")
                    .put("source", "Bench").put("text", b.toString()).put("profile", BenchActivity.profile(this));
        } catch (Exception ignored) { }
        send(null);
    }

    private void send(String q) {
        if (busy || article == null) return;
        String thread = q != null ? text.toString() : null;
        int before = text.length();
        if (q != null) text.append("\n\n**You:** ").append(q).append("\n\n");
        busy = true;
        ask.setEnabled(false);
        status.setTextColor(Ui.GREY);
        status.setText(q == null ? "Claude is looking across your saves…" : "Asking…");
        status.setVisibility(View.VISIBLE);
        render();
        Ask.ask(this, q != null ? "ask" : "connect", "connect", article, q, thread, new Ask.Listener() {
            @Override public void delta(String t) { status.setVisibility(View.GONE); text.append(t); render(); }
            @Override public void done() {
                busy = false;
                ask.setEnabled(true);
                if (q != null) question.setText("");
                render();
                String part = text.substring(Math.min(text.length(), q != null ? before : 0)).trim();
                if (!part.isEmpty())
                    Nix.run(ConnectionsActivity.this, "bench-note", new String[] {
                        q != null ? "Connections — follow-up" : "Connections in my saved reading",
                        "https://bench.local/connections", "Bench", q != null ? "Follow-up: " + q : "Connections", part});
            }
            @Override public void error(String m) {
                busy = false;
                ask.setEnabled(true);
                text.setLength(q != null ? before : 0);
                render();
                if (q != null) Toast.makeText(ConnectionsActivity.this, "Claude: " + m, Toast.LENGTH_LONG).show();
                else { status.setTextColor(Ui.RED); status.setText("Claude: " + m); status.setVisibility(View.VISIBLE); }
            }
        });
    }

    private void render() {
        answer.setText(Md.render(text.toString(), Ui.GREEN));
        if (busy) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private View layout() {
        int p = Ui.dp(this, 18);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        Ui.insets(root);
        scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(p, p, p, p);
        TextView title = Ui.text(this, 21, Ui.FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setText("Connections in your saves");
        body.addView(title);
        status = Ui.text(this, 14, Ui.GREY);
        status.setPadding(0, Ui.dp(this, 12), 0, 0);
        body.addView(status);
        answer = Ui.text(this, 15.5f, Ui.FG);
        answer.setLineSpacing(0, 1.15f);
        answer.setTextIsSelectable(true);
        answer.setPadding(0, Ui.dp(this, 12), 0, 0);
        body.addView(answer);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 8));
        question = new EditText(this);
        question.setHint("Ask a follow-up…");
        question.setHintTextColor(Ui.GREY);
        question.setTextColor(Ui.FG);
        question.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        question.setImeOptions(EditorInfo.IME_ACTION_SEND);
        question.setOnEditorActionListener((v, id, ev) -> { sendQ(); return true; });
        row.addView(question, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ask = Ui.button(this, "Ask");
        ask.setOnClickListener(v -> sendQ());
        row.addView(ask);
        root.addView(row);
        return root;
    }

    private void sendQ() {
        String q = question.getText().toString().trim();
        if (!q.isEmpty() && text.length() > 0) send(q);
    }
}
