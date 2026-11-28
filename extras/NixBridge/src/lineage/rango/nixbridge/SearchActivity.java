package lineage.rango.nixbridge;

import android.app.Activity;
import android.content.ContentUris;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.LruCache;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * "Photo search": your photos by meaning, on the phone's NPU. The search runs in the Nix
 * environment (tpu-search: EmbeddingGemma 2 on the Tensor TPU, index of DCIM/Pictures):
 * we ask Nix-on-Droid (RUN_COMMAND, pre-granted) to run
 *   ~/.nix-profile/bin/nix-photo-search TOKEN QUERY       (text query)
 *   ~/.nix-profile/bin/nix-inbox similar TOKEN            (from Share → "Find photos like this")
 * and it answers through the bridge socket ({"op":"results","token":T,"items":[…]}),
 * which hands the list to the waiting screen. Tap: open in the gallery; long press: share.
 * The query only travels inside the phone.
 */
public class SearchActivity extends Activity {
    static final String EXTRA_TOKEN = "token";   // results already on the way (share → similar)

    // results waiting for a screen: token → listener (Server.results calls deliver)
    private static final Map<String, SearchActivity> waiting = new HashMap<>();

    /** Called by Server for {"op":"results"}; false if no screen waits for this token. */
    static boolean deliver(String token, JSONObject msg) {
        SearchActivity a;
        synchronized (waiting) { a = waiting.remove(token); }
        if (a == null) return false;
        a.main.post(() -> a.show(msg));
        return true;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final LruCache<String, Bitmap> thumbs = new LruCache<String, Bitmap>(
            (int) (Runtime.getRuntime().maxMemory() / 8)) {
        @Override protected int sizeOf(String k, Bitmap b) { return b.getAllocationByteCount(); }
    };
    private final List<String> paths = new ArrayList<>();
    private TextView info;
    private EditText box;
    private BaseAdapter adapter;
    private String token;
    private int cell;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (12 * dp);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        // edge-to-edge (target SDK 36): keep our padding and add the system bars' insets
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            android.graphics.Insets b = ins.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.ime());
            v.setPadding(pad + b.left, pad + b.top, pad + b.right, pad + b.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        box = new EditText(this);
        box.setHint("Describe a photo — \"dog on a beach\", \"receipt\", \"sunset\"…");
        box.setSingleLine(true);
        box.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        box.setOnEditorActionListener((v, id, ev) -> {
            if (id == EditorInfo.IME_ACTION_SEARCH
                    || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER && ev.getAction() == KeyEvent.ACTION_DOWN)) {
                search(box.getText().toString().trim());
                return true;
            }
            return false;
        });
        info = new TextView(this);
        info.setPadding(0, pad / 2, 0, pad / 2);
        GridView grid = new GridView(this);
        int cols = getResources().getConfiguration().screenWidthDp >= 600 ? 5 : 3;
        grid.setNumColumns(cols);
        grid.setHorizontalSpacing((int) (4 * dp));
        grid.setVerticalSpacing((int) (4 * dp));
        cell = (getResources().getDisplayMetrics().widthPixels - 2 * pad) / cols;
        adapter = new BaseAdapter() {
            @Override public int getCount() { return paths.size(); }
            @Override public Object getItem(int i) { return paths.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View old, ViewGroup parent) {
                ImageView v = old instanceof ImageView ? (ImageView) old : new ImageView(SearchActivity.this);
                v.setLayoutParams(new AbsListView.LayoutParams(cell, cell));
                v.setScaleType(ImageView.ScaleType.CENTER_CROP);
                load(paths.get(i), v);
                return v;
            }
        };
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, i, id) -> open(paths.get(i), Intent.ACTION_VIEW));
        grid.setOnItemLongClickListener((p, v, i, id) -> { open(paths.get(i), Intent.ACTION_SEND); return true; });
        root.addView(box);
        root.addView(info);
        root.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        String t = getIntent().getStringExtra(EXTRA_TOKEN);
        if (t != null && t.matches("[0-9a-f]{32}")) {
            box.setHint("Photos like the one you shared");
            wait(t, "Finding photos like the shared one…");
        } else {
            info.setText("Search runs on the phone's NPU in Nix-on-Droid. Index new photos there: tpu-search index photos");
        }
    }

    @Override
    protected void onDestroy() {
        synchronized (waiting) { waiting.values().remove(this); }
        pool.shutdownNow();
        super.onDestroy();
    }

    private void search(String q) {
        if (q.isEmpty()) return;
        String t = Inbox.newToken();
        if (!Inbox.runCommand(this, "nix-photo-search", new String[] {t, q})) {
            info.setText("Nix-on-Droid can't be asked (not installed, or RUN_COMMAND not granted)");
            return;
        }
        wait(t, "Searching…");
    }

    private void wait(String t, String msg) {
        synchronized (waiting) {
            if (token != null) waiting.remove(token);
            waiting.put(t, this);
        }
        token = t;
        info.setText(msg);
        paths.clear();
        adapter.notifyDataSetChanged();
        main.postDelayed(() -> {
            boolean still;
            synchronized (waiting) { still = waiting.get(t) == this; }
            if (still) info.setText("No answer from Nix-on-Droid after 60 s — open it once, or check: tpu-search photos \"test\"");
        }, 60_000);
    }

    private void show(JSONObject msg) {
        String err = msg.optString("error", "");
        JSONArray items = msg.optJSONArray("items");
        paths.clear();
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it != null && !it.optString("path").isEmpty()) paths.add(it.optString("path"));
        }
        adapter.notifyDataSetChanged();
        info.setText(!err.isEmpty() ? err : paths.isEmpty() ? "Nothing found" : paths.size() + " photos, best first");
    }

    private void load(String path, ImageView v) {
        v.setTag(path);
        Bitmap hit = thumbs.get(path);
        v.setImageBitmap(hit);
        if (hit != null) return;
        int size = cell;
        pool.execute(() -> {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int s = 1;
            while (o.outWidth / (s * 2) >= size && o.outHeight / (s * 2) >= size) s *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = s;
            Bitmap b = BitmapFactory.decodeFile(path, o);
            if (b == null) return;
            thumbs.put(path, b);
            main.post(() -> { if (path.equals(v.getTag())) v.setImageBitmap(b); });
        });
    }

    /** Media-store uri of an image path (the gallery and share targets need one). */
    private Uri uri(String path) {
        try (Cursor c = getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[] {MediaStore.Images.Media._ID}, MediaStore.Images.Media.DATA + "=?",
                new String[] {path}, null)) {
            if (c != null && c.moveToFirst()) {
                return ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0));
            }
        }
        return null;
    }

    private void open(String path, String action) {
        Uri u = uri(path);
        if (u == null) { info.setText("Not in the media index yet: " + path); return; }
        Intent i = new Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (Intent.ACTION_SEND.equals(action)) {
            i.setType("image/*").putExtra(Intent.EXTRA_STREAM, u);
            startActivity(Intent.createChooser(i, null));
        } else {
            startActivity(i.setDataAndType(u, "image/*"));
        }
    }
}
