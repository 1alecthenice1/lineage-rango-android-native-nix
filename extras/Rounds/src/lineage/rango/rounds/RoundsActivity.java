package lineage.rango.rounds;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Rounds (build 34, docs/rounds.md): the last shift report; photograph a sheet → the board reads it and
 * says which readings don't fit their history → look at those, save → the new report. Every doubtful
 * reading must be ticked or retyped before Save works, and the board refuses it otherwise too.
 * No AI: the report's findings are arithmetic on the board. They say what to look at, nothing more.
 */
public class RoundsActivity extends Activity {
    static final int BG = 0xFF2D353B, CARD = 0xFF343F44, FG = 0xFFD3C6AA, GREY = 0xFF859289, GREEN = 0xFFA7C080,
            YELLOW = 0xFFDBBC7F, RED = 0xFFE67E80;
    private static final int PICK = 1, CAMERA = 2, SIDE = 4096;
    private static final String LAST = "overview", TYPED = "typed";

    /** one reading of the sheet under review */
    private static final class Row {
        String id, label, unit, ask;
        int dec;
        Double read;
        Double warned;                 // the value whose "usually around …" is on the screen: only that one can be confirmed
        boolean ticked;
        String kept;                   // typed earlier (typing a round)
        TextView hint;
        int[] box;
        EditText field;
        CheckBox seen;
    }

    private LinearLayout body;
    private TextView status;
    private ScrollView scroll;
    private Button photo, pick, save;
    private JSONObject overview;
    private boolean busy;
    // review
    private final List<Row> rows = new ArrayList<>();
    private Bitmap sheet;
    private int sheetW, sheetH;
    private LocalDateTime when;
    private boolean known;
    private boolean typing;                        // filled in by hand instead of read from a photo
    private File waiting;                          // the kept photo this review belongs to; null = none
    private final OnBackInvokedCallback back = this::leaveReview;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(layout());
        String s = getPreferences(MODE_PRIVATE).getString(LAST, null);
        if (s != null) try { overview = new JSONObject(s); } catch (JSONException ignored) { }
        home();
        if (state == null) shared(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        shared(i);
    }

    private void shared(Intent i) {
        Uri u = i != null && Intent.ACTION_SEND.equals(i.getAction()) ? i.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class) : null;
        if (u == null || busy) return;
        if (!rows.isEmpty()) { toast("Save or discard the sheet you are checking first"); return; }
        open(u, true);
    }

    @Override protected void onResume() {
        super.onResume();
        if (!busy && rows.isEmpty()) refresh();
    }

    // ---- home: the report ----------------------------------------------------------------
    private void refresh() {
        say("Asking your board…", GREY);
        Board.get(this, (code, o) -> {
            if (!rows.isEmpty() || busy) return;
            if (code == 200) { show(o); return; }
            say(code == 403 ? "Your board refused this phone." : code == 0 ? "Your board can't be reached (is the tailnet on?)."
                    + (overview != null ? " This is the last report." : "") : "Your board answered with an error (" + code + ").", RED);
        });
    }

    private void show(JSONObject o) {
        overview = o;
        getPreferences(MODE_PRIVATE).edit().putString(LAST, o.toString()).apply();
        home();
    }

    private void home() {
        body.removeAllViews();
        say(null, GREY);
        waitingList();
        JSONObject draft = typed();
        if (draft != null) {
            int n = draft.optJSONObject("values") == null ? 0 : draft.optJSONObject("values").length();
            LinearLayout l = new LinearLayout(this);
            l.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(CARD);
            bg.setCornerRadius(dp(14));
            l.setBackground(bg);
            l.setPadding(dp(12), dp(8), dp(12), dp(8));
            l.addView(text("A typed round is not saved yet (" + n + (n == 1 ? " reading)" : " readings)"), 15, YELLOW), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button go = button("Continue");
            go.setTextColor(GREEN);
            go.setOnClickListener(v -> type());
            l.addView(go);
            body.addView(l);
            body.addView(gap(new View(this), 8));
        }
        if (overview == null) { body.addView(text("No report yet.", 15, GREY)); return; }
        TextView report = text("", 16, FG);
        report.setText(Md.render(overview.optString("report"), GREEN));
        report.setTextIsSelectable(true);
        report.setLineSpacing(0, 1.15f);
        body.addView(report);
        JSONArray fs = overview.optJSONArray("findings");
        for (int i = 0; fs != null && i < fs.length(); i++) {
            JSONObject f = fs.optJSONObject(i);
            if (f == null || f.optJSONArray("series") == null) continue;
            body.addView(gap(text(f.optString("label"), 14, f.optInt("severity") >= 2 ? YELLOW : FG), 12));
            body.addView(new Chart(this, f), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            Intent ask = manuals(f);
            if (getPackageManager().resolveActivity(ask, 0) != null) {
                Button m = button("Ask my manuals");
                m.setContentDescription("Ask my manuals about " + f.optString("label"));
                m.setOnClickListener(v -> startActivity(ask));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(6);
                body.addView(m, lp);
            }
        }
        body.addView(gap(text(overview.optInt("rounds") + " rounds in the record on your board. Limits and trends only — "
                + "they show where to look; they don't replace your site's procedures.", 13, GREY), 16));
    }

    private void waitingList() {
        File[] w = Queue.list(this);
        if (w.length == 0) return;
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(14));
        card.setBackground(bg);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.addView(text(w.length == 1 ? "1 sheet is waiting to be checked" : w.length + " sheets are waiting to be checked, oldest first", 15, YELLOW));
        for (File f : w) {
            long t = 0;
            try { t = Long.parseLong(f.getName().replace(".jpg", "")); } catch (NumberFormatException ignored) { }
            LinearLayout l = new LinearLayout(this);
            l.setGravity(Gravity.CENTER_VERTICAL);
            String taken = "Photo of " + nice(LocalDateTime.ofInstant(Instant.ofEpochMilli(t), ZoneId.systemDefault()));
            l.addView(text(taken, 15, FG), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button open = button("Read"), del = button("Delete");
            open.setTextColor(GREEN);
            open.setContentDescription("Read, " + taken);
            del.setContentDescription("Delete, " + taken);
            open.setOnClickListener(v -> openWaiting(f));
            del.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Delete this photo?").setMessage("It has not been recorded.")
                    .setPositiveButton("Delete", (d, x) -> { Queue.remove(f); home(); }).setNegativeButton("Keep", null).show());
            l.addView(open);
            LinearLayout.LayoutParams m = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            m.setMarginStart(dp(8));
            l.addView(del, m);
            card.addView(gap(l, 8));
        }
        body.addView(card);
        body.addView(gap(new View(this), 8));
    }

    /** the finding as a question, opened in Bench: the reader adds what they know and sends it */
    private static Intent manuals(JSONObject f) {
        return new Intent("lineage.rango.bench.ASK_LIBRARY").addCategory(Intent.CATEGORY_DEFAULT).putExtra("goal",
                "My rounds show: " + f.optString("label") + " " + f.optString("text") + ". What can cause this, and what should I check first?");
    }

    // ---- typing a round ------------------------------------------------------------------
    /** the form for a handwritten sheet, or instead of one: kept on the phone with every number typed */
    private void type() {
        JSONArray a = overview == null ? null : overview.optJSONArray("points");
        if (busy || a == null || a.length() == 0) { toast("Connect to your board once first: it knows the points of the round"); return; }
        JSONObject draft = typed(), vals = draft == null ? new JSONObject() : draft.optJSONObject("values");
        rows.clear();
        for (int i = 0; i < a.length(); i++) {
            JSONObject p = a.optJSONObject(i);
            Row r = new Row();
            r.id = p.optString("id");
            r.label = p.optString("label");
            r.unit = p.optString("unit");
            r.dec = p.optInt("dec");
            if (vals != null && vals.has(r.id)) r.kept = vals.optString(r.id);
            rows.add(r);
        }
        typing = true;
        known = false;
        sheet = null;
        when = draft != null ? time(draft.optString("t")) : LocalDateTime.now().withSecond(0).withNano(0);
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        reviewScreen();
    }

    private JSONObject typed() {
        String s = getPreferences(MODE_PRIVATE).getString(TYPED, null);
        try { return s == null ? null : new JSONObject(s); } catch (JSONException e) { return null; }
    }

    private void keepTyped() {
        if (!typing) return;
        try {
            JSONObject v = new JSONObject();
            for (Row r : rows) {
                String s = r.field == null ? r.kept : r.field.getText().toString().trim();
                if (s != null && !s.isEmpty()) v.put(r.id, s);
            }
            getPreferences(MODE_PRIVATE).edit().putString(TYPED, new JSONObject().put("t", when == null ? "" : when.toString()).put("values", v).toString()).apply();
        } catch (JSONException ignored) { }
    }

    private void dropTyped() { getPreferences(MODE_PRIVATE).edit().remove(TYPED).apply(); }

    /** "usually around …" while the gauge is still in front of you; null = fits, or not known */
    private String unusual(Row r) {
        JSONObject e = overview == null ? null : overview.optJSONObject("expected");
        JSONArray x = e == null ? null : e.optJSONArray(r.id);
        Double v = number(r);
        if (x == null || v == null || v.isNaN() || Math.abs(v - x.optDouble(0)) <= x.optDouble(1)) return null;
        return String.format(Locale.ROOT, "usually around %." + r.dec + "f %s", x.optDouble(0), r.unit);
    }

    // ---- a sheet --------------------------------------------------------------------------
    private void camera() {
        if (busy) return;
        Uri u = CaptureProvider.uri(this);
        Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, u)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(ClipData.newRawUri("sheet", u));
        try { startActivityForResult(i, CAMERA); } catch (RuntimeException e) { toast("No camera app"); }
    }

    private void pick() {
        if (busy) return;
        try { startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), PICK); }
        catch (RuntimeException e) { toast("No photo picker"); }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK) return;
        if (req == CAMERA) open(CaptureProvider.uri(this), false);
        else if (req == PICK && data != null && data.getData() != null) open(data.getData(), true);
    }

    private void open(Uri u, boolean ask) {
        setBusy(true);
        say("Opening the photo…", GREY);
        new Thread(() -> {
            Bitmap b = null;
            try {
                b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), u), (d, info, src) -> {
                    d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    float s = Math.min(1f, (float) SIDE / Math.max(w, h));
                    d.setTargetSize(Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)));
                });
            } catch (Exception | OutOfMemoryError e) { Log.w(Board.TAG, "photo: " + e); }
            if (!ask && !CaptureProvider.file(this).delete()) Log.w(Board.TAG, "photo not deleted");
            Bitmap got = b;
            runOnUiThread(() -> {
                setBusy(false);
                if (got == null) { say("This photo can't be opened.", RED); return; }
                if (!ask) { send(got); return; }
                ImageView v = new ImageView(this);          // from the gallery: nothing leaves the phone by a wrong tap
                v.setImageBitmap(got);
                v.setAdjustViewBounds(true);
                v.setMaxHeight(dp(360));
                new AlertDialog.Builder(this).setTitle("Send this photo to your board?").setView(v)
                        .setPositiveButton("Send", (d, w) -> send(got)).setNegativeButton("Cancel", (d, w) -> say(null, GREY)).show();
            });
        }, "rounds-photo").start();
    }

    /** kept on the phone first, so that no signal, a dead battery or a closed app can't lose it */
    private void send(Bitmap b) {
        setBusy(true);
        new Thread(() -> {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.JPEG, 90, o);
            byte[] j = o.toByteArray();
            File f = Queue.add(this, j);
            runOnUiThread(() -> {
                if (f == null) toast(Queue.list(this).length >= Queue.MOST ? "Not kept on the phone: " + Queue.MOST + " sheets are already waiting" : "The photo couldn't be kept on the phone");
                ask(f, j, b);
            });
        }, "rounds-jpeg").start();
    }

    private void openWaiting(File f) {
        if (busy) return;
        setBusy(true);
        new Thread(() -> {
            byte[] j = Queue.read(f);
            Bitmap b = j == null ? null : BitmapFactory.decodeByteArray(j, 0, j.length);
            runOnUiThread(() -> {
                if (b == null) { setBusy(false); say("This kept photo can't be opened.", RED); return; }
                ask(f, j, b);
            });
        }, "rounds-kept").start();
    }

    private void ask(File f, byte[] jpeg, Bitmap b) {
        setBusy(true);
        say("Your board is reading the sheet…", GREY);
        Board.sheet(this, jpeg, (code, g) -> {
            setBusy(false);
            if (code == 200 && g.optInt("read") >= 5) { waiting = f; review(g, b); return; }
            home();
            if (code == 200) {
                Queue.remove(f);
                home();
                say("That doesn't look like the rounds sheet (" + g.optInt("read") + " readings found). Try again closer and straight on.", RED);
            } else if (code == 0) say(f != null ? "No connection to your board. The sheet is kept on this phone — open it here when you have signal again."
                    : "No connection to your board, and the sheet couldn't be kept. Keep the paper.", f != null ? YELLOW : RED);
            else say("Your board couldn't read this photo (" + code + ")." + (f != null ? " It is kept below." : ""), RED);
        });
    }

    // ---- review ---------------------------------------------------------------------------
    private void review(JSONObject g, Bitmap b) {
        rows.clear();
        typing = false;
        sheet = b;
        sheetW = g.optInt("w", b.getWidth());
        sheetH = g.optInt("h", b.getHeight());
        known = g.optBoolean("known");
        when = time(g.isNull("t") ? null : g.optString("t"));
        JSONArray a = g.optJSONArray("rows");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject r = a.optJSONObject(i);
            Row w = new Row();
            w.id = r.optString("id");
            w.label = r.optString("label");
            w.unit = r.optString("unit");
            w.dec = r.optInt("dec");
            w.read = r.isNull("value") ? null : r.optDouble("value");
            w.ask = r.isNull("ask") ? null : r.optString("ask");
            if (r.optBoolean("odd")) w.warned = w.read;
            JSONArray x = r.optJSONArray("box");
            if (x != null) w.box = new int[] {x.optInt(0), x.optInt(1), x.optInt(2), x.optInt(3)};
            rows.add(w);
        }
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        reviewScreen();
    }

    private void reviewScreen() {
        body.removeAllViews();
        say(null, GREY);
        photo.setVisibility(View.GONE);
        pick.setVisibility(View.GONE);
        int ask = 0;
        for (Row r : rows) if (r.ask != null) ask++;
        Button t = button(when == null ? "Date and time not read — tap to set" : "Round of " + nice(when) + (known ? " (already recorded)" : ""));
        if (when == null) t.setTextColor(YELLOW);
        t.setOnClickListener(v -> setTime());
        body.addView(t);
        body.addView(gap(text(typing ? (ask == 0 ? "Type what you read; leave empty what you didn't take. It is kept on this phone until you save."
                : ask + (ask == 1 ? " reading doesn't" : " readings don't") + " fit " + (ask == 1 ? "its" : "their") + " history:") : ask == 0 ? "All " + rows.size() + " readings were read and fit their history."
                : (rows.size() - ask) + " readings fit their history. " + ask + (ask == 1 ? " needs" : " need") + " a look:", 16, FG), 12));
        for (Row r : rows) if (r.ask != null) body.addView(rowView(r));
        save = button(known ? "Replace the recorded round" : "Save round");
        save.setTextColor(GREEN);
        save.setOnClickListener(v -> save());
        Button no = button("Discard");
        no.setOnClickListener(v -> leaveReview());
        LinearLayout l = new LinearLayout(this);
        l.addView(save);
        LinearLayout.LayoutParams m = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        m.setMarginStart(dp(8));
        l.addView(no, m);
        if (!typing) {
            body.addView(gap(l, 16));
            body.addView(gap(text("All other readings (tap a number to change it)", 14, GREY), 20));
        } else if (ask > 0) body.addView(gap(text("The others", 14, GREY), 20));
        for (Row r : rows) if (r.ask == null) body.addView(rowView(r));
        if (typing) {
            no.setText("Leave");
            body.addView(gap(l, 16));
        }
        ready();
        scroll.post(() -> scroll.scrollTo(0, 0));
    }

    private View rowView(Row r) {
        String typed = r.field != null ? r.field.getText().toString() : r.kept != null ? r.kept : r.read == null ? "" : String.format(Locale.ROOT, "%." + r.dec + "f", r.read);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(text(r.label, 15, FG), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.field = new EditText(this);
        r.field.setText(typed);
        r.field.setTextColor(FG);
        r.field.setTextSize(16);
        r.field.setGravity(Gravity.END);
        r.field.setContentDescription(r.label);
        r.field.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED);
        line.addView(r.field, new LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView u = text(r.unit, 14, GREY);
        u.setPadding(dp(6), 0, 0, 0);
        line.addView(u, new LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT));
        r.seen = null;
        if (r.ask != null) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(CARD);
            bg.setCornerRadius(dp(14));
            card.setBackground(bg);
            card.setPadding(dp(12), dp(8), dp(12), dp(4));
            Bitmap piece = piece(r);
            if (piece != null) {
                ImageView v = new ImageView(this);
                v.setImageBitmap(piece);
                v.setAdjustViewBounds(true);
                v.setContentDescription("This line on the photo");
                card.addView(v, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            card.addView(line);
            card.addView(text(r.ask, 14, YELLOW));
            r.seen = new CheckBox(this);
            r.seen.setTextColor(FG);
            r.seen.setChecked(r.ticked);
            r.seen.setOnCheckedChangeListener((v, on) -> { r.ticked = on; ready(); });
            label(r);
            card.addView(r.seen);
        } else card.addView(line);
        r.hint = null;
        if (typing && r.ask == null) {
            r.hint = text("", 13, YELLOW);
            r.field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NEXT);
            hint(r);
            card.addView(r.hint);
        }
        r.field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable e) { label(r); if (r.seen != null) r.seen.setChecked(false); hint(r); keepTyped(); ready(); }
        });
        return r.ask != null ? gap(card, 10) : card;
    }

    private void hint(Row r) {
        if (r.hint == null) return;
        String s = unusual(r);
        r.hint.setText(s);
        r.hint.setVisibility(s == null ? View.GONE : View.VISIBLE);
    }

    private void label(Row r) {
        if (r.seen != null) r.seen.setText(r.field.getText().length() == 0 ? "Not taken this round" : "I checked it: " + r.field.getText() + " " + r.unit);
    }

    /** the sheet's line in the photo, a little wider than the detected text */
    private Bitmap piece(Row r) {
        if (r.box == null || sheet == null) return null;
        float sx = (float) sheet.getWidth() / sheetW, sy = (float) sheet.getHeight() / sheetH;
        int pad = Math.max(8, (r.box[3] - r.box[1]) / 3);
        int x0 = Math.max(0, Math.round((r.box[0] - pad) * sx)), y0 = Math.max(0, Math.round((r.box[1] - pad) * sy));
        int x1 = Math.min(sheet.getWidth(), Math.round((r.box[2] + pad) * sx)), y1 = Math.min(sheet.getHeight(), Math.round((r.box[3] + pad) * sy));
        return x1 - x0 < 8 || y1 - y0 < 8 ? null : Bitmap.createBitmap(sheet, x0, y0, x1 - x0, y1 - y0);
    }

    private static Double number(Row r) {
        String s = r.field.getText().toString().trim();
        if (s.isEmpty()) return null;
        try { return Double.valueOf(s); } catch (NumberFormatException e) { return Double.NaN; }
    }

    private void ready() {
        if (save == null) return;
        boolean ok = when != null && !busy, any = false;
        for (Row r : rows) {
            Double v = r.field == null ? null : number(r);
            if (v != null) any = true;
            if (v != null && v.isNaN() || r.ask != null && (r.seen == null || !r.seen.isChecked())) ok = false;
        }
        ok &= any;
        save.setEnabled(ok);
        save.setAlpha(ok ? 1f : 0.45f);
    }

    private void save() {
        try {
            JSONObject vals = new JSONObject();
            JSONArray sure = new JSONArray();
            for (Row r : rows) {
                Double v = number(r);
                if (v == null) continue;
                vals.put(r.id, v.doubleValue());
                if (v.equals(r.warned)) sure.put(r.id);     // a new number is compared with its history again
            }
            JSONObject o = new JSONObject().put("t", when.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME).substring(0, 16)).put("values", vals).put("confirmed", sure).put("replace", known);
            setBusy(true);
            say("Saving…", GREY);
            Board.post(this, "save", o, (code, a) -> {
                setBusy(false);
                if (code == 200) { Queue.remove(waiting); if (typing) dropTyped(); endReview(); show(a); toast("Round saved"); return; }
                JSONObject ask = a.optJSONObject("ask");
                if (code == 409 && ask != null) {          // a number typed here doesn't fit either
                    for (Row r : rows) if (ask.has(r.id)) {
                        r.ask = ask.optString(r.id);
                        r.warned = number(r);
                        r.ticked = false;
                    }
                    reviewScreen();
                }
                if (a.optBoolean("known")) { known = true; reviewScreen(); }
                say(code == 0 ? "No connection to your board — not saved yet. Save again when you have signal" + (waiting != null ? ", or leave with Later: the photo is kept." : typing ? ", or leave: your numbers stay on this phone." : ".") : "Not saved: " + a.optString("error", "error " + code) + ".", RED);
                ready();
            });
        } catch (JSONException e) { say("Not saved: " + e.getMessage(), RED); }
    }

    private void leaveReview() {
        if (busy) return;
        if (typing) {
            boolean any = false;
            for (Row r : rows) any |= number(r) != null;
            if (!any) { dropTyped(); endReview(); home(); refresh(); return; }
            new AlertDialog.Builder(this).setTitle("Leave this round?").setMessage("It isn't saved yet. Your numbers stay on this phone until you come back.")
                    .setPositiveButton("Leave", (x, w) -> { endReview(); home(); refresh(); })
                    .setNeutralButton("Delete it", (x, w) -> { dropTyped(); endReview(); home(); refresh(); })
                    .setNegativeButton("Keep typing", null).show();
            return;
        }
        AlertDialog.Builder d = new AlertDialog.Builder(this).setTitle("Leave this sheet?").setMessage("Nothing has been saved yet.")
                .setNegativeButton("Keep checking", null)
                .setPositiveButton("Discard", (x, w) -> { Queue.remove(waiting); endReview(); home(); refresh(); });
        if (waiting != null) d.setNeutralButton("Later", (x, w) -> { endReview(); home(); refresh(); });   // the photo stays
        d.show();
    }

    private void endReview() {
        rows.clear();
        typing = false;
        sheet = null;
        waiting = null;
        save = null;
        when = null;
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        photo.setVisibility(View.VISIBLE);
        pick.setVisibility(View.VISIBLE);
    }

    private void setTime() {
        LocalDateTime t = when != null ? when : LocalDateTime.now().withMinute(0);
        new DatePickerDialog(this, (a, y, m, d) -> new TimePickerDialog(this, (b, h, n) -> {
            when = LocalDateTime.of(y, m + 1, d, h, n);
            known = false;
            keepTyped();
            reviewScreen();
        }, t.getHour(), t.getMinute(), true).show(), t.getYear(), t.getMonthValue() - 1, t.getDayOfMonth()).show();
    }

    private static LocalDateTime time(String s) {
        if (s == null) return null;
        try { return LocalDateTime.parse(s); } catch (DateTimeParseException e) { return null; }
    }

    private static String nice(LocalDateTime t) { return t.format(DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH)); }

    // ---- menu -----------------------------------------------------------------------------
    private void menu(View anchor) {
        PopupMenu m = new PopupMenu(this, anchor);
        boolean home = rows.isEmpty() && !busy;
        m.getMenu().add(0, 5, 0, "Type in a round").setEnabled(home && overview != null);
        m.getMenu().add(0, 1, 0, "Log planned work").setEnabled(home && overview != null);
        m.getMenu().add(0, 2, 0, "Copy report").setEnabled(home && overview != null);
        m.getMenu().add(0, 3, 0, "Take back my last round").setEnabled(home);
        m.getMenu().add(0, 4, 0, "Refresh").setEnabled(home);
        m.setOnMenuItemClickListener(i -> {
            switch (i.getItemId()) {
                case 5: type(); break;
                case 1: work(); break;
                case 2:
                    getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Shift report", overview.optString("report")));
                    break;
                case 3:
                    new AlertDialog.Builder(this).setTitle("Take back the round you saved last?")
                            .setPositiveButton("Take back", (d, w) -> change("undo", new JSONObject(), "Round taken back")).setNegativeButton("Cancel", null).show();
                    break;
                default: refresh();
            }
            return true;
        });
        m.show();
    }

    /** filters changed, tank refilled, …: what counts as normal starts again for that equipment */
    private void work() {
        List<String> tags = new ArrayList<>();
        JSONArray a = overview.optJSONArray("tags");
        for (int i = 0; a != null && i < a.length(); i++) tags.add(a.optString(i));
        Spinner s = new Spinner(this);
        s.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, tags));
        EditText e = new EditText(this);
        e.setHint("What was done (e.g. filters changed)");
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(20), dp(8), dp(20), 0);
        l.addView(s);
        l.addView(e);
        new AlertDialog.Builder(this).setTitle("Log planned work").setView(l).setNegativeButton("Cancel", null).setPositiveButton("Log", (d, w) -> {
            String t = e.getText().toString().trim();
            if (t.isEmpty() || s.getSelectedItem() == null) { toast("Nothing logged: say what was done"); return; }
            try { change("work", new JSONObject().put("tag", s.getSelectedItem()).put("text", t), "Logged"); } catch (JSONException x) { toast("Not logged"); }
        }).show();
    }

    private void change(String what, JSONObject o, String done) {
        setBusy(true);
        Board.post(this, what, o, (code, a) -> {
            setBusy(false);
            if (code == 200) { show(a); toast(done); } else say(code == 0 ? "Your board can't be reached — nothing changed." : "Not done: " + a.optString("error", "error " + code) + ".", RED);
        });
    }

    // ---- small things ---------------------------------------------------------------------
    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private void setBusy(boolean b) {
        busy = b;
        photo.setEnabled(!b);
        pick.setEnabled(!b);
        ready();
    }

    private void say(String s, int color) {
        status.setText(s);
        status.setTextColor(color);
        status.setVisibility(s == null ? View.GONE : View.VISIBLE);
    }

    private TextView text(String s, float size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private View gap(View v, int top) {
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        l.topMargin = dp(top);
        v.setLayoutParams(l);
        return v;
    }

    private Button button(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(FG);
        GradientDrawable g = new GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(dp(18));
        b.setBackground(g);
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        return b;
    }

    private View layout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(8), dp(12), dp(8));
        TextView title = text("Rounds", 18, FG);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        pick = button("Pick");
        pick.setOnClickListener(v -> pick());
        bar.addView(pick);
        photo = button("Photo");
        photo.setOnClickListener(v -> camera());
        LinearLayout.LayoutParams m = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        m.setMarginStart(dp(8));
        m.setMarginEnd(dp(8));
        bar.addView(photo, m);
        Button more = button("⋯");
        more.setContentDescription("More");
        more.setOnClickListener(this::menu);
        bar.addView(more);
        root.addView(bar);
        status = text(null, 15, GREY);
        status.setPadding(dp(16), dp(4), dp(16), dp(8));
        status.setVisibility(View.GONE);
        root.addView(status);
        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(4), dp(16), dp(24));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return root;
    }
}
