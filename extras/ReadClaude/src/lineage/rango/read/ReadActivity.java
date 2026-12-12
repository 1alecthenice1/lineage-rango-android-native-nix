package lineage.rango.read;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Read with Claude (build 28, its own app): pick, photograph or share any image — a photo of a
 * sign, menu, label, page or handwriting, or a screenshot ("Read screen" tile) — and get its
 * writing transcribed and translated, then ask follow-up questions. Several pages (pick up to 6,
 * share several, or "Add another page" after a photo) are read as one document. art-ask in
 * Nix-on-Droid finds the writing on the TPU (one page) and asks Claude on the user's own login.
 * Nothing is stored unless "Keep history" is on (History.java, this app's files only).
 */
public class ReadActivity extends Activity {
    private static final String TAG = "ReadClaude";
    // Everforest dark, like the art feed and Workstation
    static final int BG = 0xFF2D353B, BG_CARD = 0xFF343F44, BG_IMAGE = 0xFF3D484D,
            FG = 0xFFD3C6AA, GREY = 0xFF859289, GREEN = 0xFFA7C080;
    private static final int PICK = 1, CAMERA = 2;
    private static final int RED = 0xFFE67E80;

    private ImageView image;
    private TextView status, answer, pagesLabel;
    private EditText question;
    private Button ask;
    private ScrollView scroll;
    private final List<Bitmap> pages = new ArrayList<>();
    private final List<Bitmap> collecting = new ArrayList<>();   // camera pages not read yet
    private final StringBuilder text = new StringBuilder();
    private boolean busy, crop;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(layout());
        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handle(intent);
    }

    private void handle(Intent intent) {
        List<Uri> uris = new ArrayList<>();
        if (intent != null && Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> l = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            if (l != null) uris.addAll(l);
        } else if (intent != null) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (u != null) uris.add(u);
        }
        crop = intent != null && intent.getBooleanExtra("crop", false);   // live camera: a tapped region
        if (!uris.isEmpty()) { load(uris); return; }
        if (pages.isEmpty() && !busy) {                        // from the launcher
            status.setTextColor(GREY);
            status.setText("Pick an image or take a photo — Claude reads and translates the writing in it "
                    + "(signs, menus, labels, pages, handwriting, screenshots). Several pages are read as one document. "
                    + "You can also share images here, or use the “Read screen” quick-settings tile.");
            status.setVisibility(View.VISIBLE);
        }
    }

    private Bitmap decode(Uri uri) {
        try {
            // ImageDecoder applies the EXIF rotation (camera photos); software bitmap so it can
            // be JPEG-compressed; decoded at >= Claude's reading size (Ask.sampleFor)
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), uri), (d, info, src) -> {
                d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                d.setTargetSampleSize(Ask.sampleFor(info.getSize().getWidth(), info.getSize().getHeight()));
            });
        } catch (Exception | OutOfMemoryError e) {
            Log.w(TAG, "image: " + e);
            return null;
        }
    }

    private void load(List<Uri> uris) {
        if (busy) return;
        List<Uri> use = uris.size() > Ask.MAX_PAGES ? uris.subList(0, Ask.MAX_PAGES) : uris;
        if (uris.size() > Ask.MAX_PAGES) Toast.makeText(this, "Reading the first " + Ask.MAX_PAGES + " pages", Toast.LENGTH_SHORT).show();
        reset();
        setBusy(true, use.size() > 1 ? "Opening " + use.size() + " images…" : "Opening the image…");
        new Thread(() -> {
            List<Bitmap> got = new ArrayList<>();
            for (Uri u : use) { Bitmap b = decode(u); if (b != null) got.add(b); }
            runOnUiThread(() -> {
                if (got.isEmpty()) { setBusy(false, null); showError("This image can't be opened."); return; }
                start(got);
            });
        }, "read-decode").start();
    }

    private void reset() {
        text.setLength(0);
        pages.clear();
        render();
        image.setImageDrawable(null);
        pagesLabel.setVisibility(View.GONE);
    }

    private void start(List<Bitmap> got) {
        pages.clear();
        pages.addAll(got);
        image.setImageBitmap(got.get(0));
        pagesLabel.setText(got.size() > 1 ? got.size() + " pages (first shown)" : "");
        pagesLabel.setVisibility(got.size() > 1 ? View.VISIBLE : View.GONE);
        ask.setText("Ask");
        busy = false;
        read(null);
    }

    private void pick() {
        if (busy) return;
        try {
            startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
                    .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, Ask.MAX_PAGES), PICK);
        } catch (RuntimeException e) { Toast.makeText(this, "No photo picker", Toast.LENGTH_SHORT).show(); }
    }

    private void camera() {
        if (busy) return;
        Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                .putExtra(MediaStore.EXTRA_OUTPUT, CaptureProvider.URI)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(ClipData.newRawUri("photo", CaptureProvider.URI));   // carries the grant
        try { startActivityForResult(i, CAMERA); }
        catch (RuntimeException e) { Toast.makeText(this, "No camera app", Toast.LENGTH_SHORT).show(); }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK) {
            if (req == CAMERA && !collecting.isEmpty()) askCollect();   // cancelled the next page
            return;
        }
        if (req == PICK && data != null) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null)
                for (int k = 0; k < data.getClipData().getItemCount(); k++) uris.add(data.getClipData().getItemAt(k).getUri());
            else if (data.getData() != null) uris.add(data.getData());
            collecting.clear();
            crop = false;
            if (!uris.isEmpty()) load(uris);
        } else if (req == CAMERA && CaptureProvider.file(this).length() > 0) {
            crop = false;
            Bitmap b = decode(CaptureProvider.URI);         // the one cache file: decode before the next photo
            if (b == null) { showError("The photo can't be opened."); return; }
            collecting.add(b);
            image.setImageBitmap(b);
            if (collecting.size() >= Ask.MAX_PAGES) { readCollected(); return; }
            askCollect();
        }
    }

    private void askCollect() {
        new AlertDialog.Builder(this)
                .setTitle(collecting.size() == 1 ? "1 page" : collecting.size() + " pages")
                .setPositiveButton("Read now", (d, w) -> readCollected())
                .setNeutralButton("Add another page", (d, w) -> camera())
                .setNegativeButton("Discard", (d, w) -> { collecting.clear(); reset(); })
                .setCancelable(false)
                .show();
    }

    private void readCollected() {
        List<Bitmap> got = new ArrayList<>(collecting);
        collecting.clear();
        reset();
        start(got);
    }

    /** question == null: read the image(s); else a follow-up on the reading so far */
    private void read(String q) {
        if (pages.isEmpty() || busy) return;
        String thread = q != null ? text.toString() : null;
        int before = text.length();
        if (q != null) text.append("\n\n**You:** ").append(q).append("\n\n");
        int start = text.length();
        setBusy(true, q != null ? "Asking…" : pages.size() > 1 ? "Reading " + pages.size() + " pages…" : "Finding the writing and reading it…");
        render();
        Ask.read(this, pages, crop && pages.size() == 1, q, thread, new Ask.Listener() {
            @Override public void delta(String t) {
                if (status.getVisibility() == View.VISIBLE) status.setVisibility(View.GONE);
                text.append(t);
                render();
            }
            @Override public void replace(String t) {
                text.setLength(start);
                delta(t);
            }
            @Override public void done() {
                ask.setText("Ask");
                setBusy(false, null);
                if (q != null) question.setText("");
                render();
                History.add(ReadActivity.this, pages, text.toString());   // only if Keep history is on
            }
            @Override public void error(String m) {
                text.setLength(q != null ? before : start);   // drop the unanswered question
                setBusy(false, null);
                render();
                if (q != null) Toast.makeText(ReadActivity.this, "Claude: " + m, Toast.LENGTH_LONG).show();
                else { showError("Claude: " + m); ask.setText("Retry"); }
            }
        });
    }

    private void render() {
        answer.setText(Md.render(text.toString(), GREEN));
        if (busy) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private void setBusy(boolean b, String msg) {
        busy = b;
        ask.setEnabled(!b && !pages.isEmpty());
        if (msg != null) { status.setTextColor(GREY); status.setText(msg); status.setVisibility(View.VISIBLE); }
        else if (!b) status.setVisibility(View.GONE);
    }

    private void showError(String m) {
        status.setTextColor(RED);
        status.setText(m);
        status.setVisibility(View.VISIBLE);
    }

    private void menu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "Copy");
        pm.getMenu().add(0, 4, 0, "Live camera");
        pm.getMenu().add(0, 2, 0, "History");
        pm.getMenu().add(0, 3, 0, History.enabled(this) ? "Keep history: on" : "Keep history: off");
        pm.getMenu().findItem(1).setEnabled(text.length() > 0 && !busy);
        pm.setOnMenuItemClickListener(mi -> {
            switch (mi.getItemId()) {
                case 1:
                    getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Read with Claude", text.toString()));
                    Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
                    break;
                case 2: startActivity(new Intent(this, History.Page.class)); break;
                case 4: startActivity(new Intent(this, LiveActivity.class)); break;
                default:
                    boolean on = !History.enabled(this);
                    History.setEnabled(this, on);
                    Toast.makeText(this, on ? "Readings are kept on this phone (History)" : "History off — nothing new is kept", Toast.LENGTH_LONG).show();
            }
            return true;
        });
        pm.show();
    }

    // ---- layout ------------------------------------------------------------------------
    private int dp(float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics())); }

    private Button button(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(FG);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BG_CARD);
        bg.setCornerRadius(dp(18));
        b.setBackground(bg);
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setMinHeight(dp(40));
        b.setMinimumHeight(dp(40));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        return b;
    }

    private View layout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v, ins) -> {      // edge-to-edge: keep clear of bars + keyboard
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(8), dp(12), dp(8));
        TextView title = new TextView(this);
        title.setText("Read");
        title.setTextColor(FG);
        title.setTextSize(18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button pickB = button("Pick");
        pickB.setOnClickListener(v -> pick());
        bar.addView(pickB);
        Button photoB = button("Photo");
        photoB.setOnClickListener(v -> camera());
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gap.setMarginStart(dp(8)); gap.setMarginEnd(dp(8));
        bar.addView(photoB, gap);
        Button more = button("⋯");
        more.setOnClickListener(this::menu);
        bar.addView(more);
        root.addView(bar);

        scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), 0, dp(16), dp(16));
        image = new ImageView(this);
        image.setAdjustViewBounds(true);
        image.setMaxHeight(Math.round(getResources().getDisplayMetrics().heightPixels * 0.35f));
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setBackgroundColor(BG_IMAGE);
        body.addView(image, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pagesLabel = new TextView(this);
        pagesLabel.setTextColor(GREY);
        pagesLabel.setTextSize(13);
        pagesLabel.setPadding(0, dp(6), 0, 0);
        pagesLabel.setVisibility(View.GONE);
        body.addView(pagesLabel);
        status = new TextView(this);
        status.setTextColor(GREY);
        status.setTextSize(15);
        status.setPadding(0, dp(12), 0, 0);
        body.addView(status);
        answer = new TextView(this);
        answer.setTextColor(FG);
        answer.setTextSize(16);
        answer.setLineSpacing(0, 1.15f);
        answer.setTextIsSelectable(true);
        answer.setPadding(0, dp(12), 0, 0);
        body.addView(answer);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(6), dp(12), dp(8));
        question = new EditText(this);
        question.setHint("Ask about this image…");
        question.setHintTextColor(GREY);
        question.setTextColor(FG);
        question.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        question.setImeOptions(EditorInfo.IME_ACTION_SEND);
        question.setOnEditorActionListener((v, id, ev) -> { send(); return true; });
        row.addView(question, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ask = button("Ask");
        ask.setEnabled(false);
        ask.setOnClickListener(v -> send());
        row.addView(ask);
        root.addView(row);
        return root;
    }

    private void send() {
        if (busy) return;
        if (text.length() == 0) { read(null); return; }       // the first reading failed: try again
        String q = question.getText().toString().trim();
        if (!q.isEmpty()) read(q);
    }
}
