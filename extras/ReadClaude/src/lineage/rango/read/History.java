package lineage.rango.read;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

/**
 * Optional history (build 28): OFF by default. When on, each finished reading is kept in this
 * app's own files (files/history/<time>.json: time, page count, the text, a 192-px thumbnail of
 * the first page) — at most 100, the oldest go. Delete one (long-press) or all. Never leaves
 * the phone; not in backups (allowBackup false).
 */
final class History {
    private static final int MAX = 100;

    private History() { }

    static boolean enabled(Context c) { return c.getSharedPreferences("read", 0).getBoolean("history", false); }
    static void setEnabled(Context c, boolean on) { c.getSharedPreferences("read", 0).edit().putBoolean("history", on).apply(); }

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), "history");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    static void add(Context c, List<Bitmap> pages, String text) {
        if (!enabled(c) || text.trim().isEmpty() || pages.isEmpty()) return;
        try {
            Bitmap p = pages.get(0);
            float s = 192f / Math.max(p.getWidth(), p.getHeight());
            Bitmap t = Bitmap.createScaledBitmap(p, Math.max(1, Math.round(p.getWidth() * s)), Math.max(1, Math.round(p.getHeight() * s)), true);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            t.compress(Bitmap.CompressFormat.JPEG, 80, b);
            long now = System.currentTimeMillis();
            JSONObject o = new JSONObject().put("time", now).put("pages", pages.size()).put("text", text)
                    .put("thumb", Base64.encodeToString(b.toByteArray(), Base64.NO_WRAP));
            try (FileOutputStream out = new FileOutputStream(new File(dir(c), now + ".json"))) {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            }
            File[] fs = dir(c).listFiles();
            if (fs != null && fs.length > MAX) {
                Arrays.sort(fs, (x, y) -> x.getName().compareTo(y.getName()));
                for (int k = 0; k < fs.length - MAX; k++) fs[k].delete();
            }
        } catch (Exception ignored) { }
    }

    static List<File> all(Context c) {
        File[] fs = dir(c).listFiles();
        List<File> l = new ArrayList<>(fs == null ? new ArrayList<>() : Arrays.asList(fs));
        l.sort((x, y) -> y.getName().compareTo(x.getName()));
        return l;
    }

    static JSONObject read(File f) {
        try (FileInputStream in = new FileInputStream(f)) { return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)); }
        catch (Exception e) { return null; }
    }

    /** the list: thumbnail, date, first line; tap = the reading, long-press = delete */
    public static class Page extends Activity {
        private final List<File> files = new ArrayList<>();
        private BaseAdapter adapter;

        @Override
        protected void onCreate(Bundle state) {
            super.onCreate(state);
            int dp = Math.round(getResources().getDisplayMetrics().density);
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(ReadActivity.BG);
            root.setOnApplyWindowInsetsListener((v, ins) -> {
                Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return WindowInsets.CONSUMED;
            });
            LinearLayout bar = new LinearLayout(this);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(16 * dp, 8 * dp, 12 * dp, 8 * dp);
            TextView title = new TextView(this);
            title.setText("History");
            title.setTextColor(ReadActivity.FG);
            title.setTextSize(18);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button clear = new Button(this);
            clear.setText("Clear all");
            clear.setAllCaps(false);
            clear.setOnClickListener(v -> new AlertDialog.Builder(this).setMessage("Delete all kept readings?")
                    .setPositiveButton("Delete", (d, w) -> { for (File f : all(this)) f.delete(); reload(); })
                    .setNegativeButton("Cancel", null).show());
            bar.addView(clear);
            root.addView(bar);
            TextView hint = new TextView(this);
            hint.setTextColor(ReadActivity.GREY);
            hint.setPadding(16 * dp, 0, 16 * dp, 8 * dp);
            hint.setText(enabled(this) ? "Keep history is on (⋯ menu). Long-press to delete one." : "Keep history is off (⋯ menu): nothing new is kept.");
            root.addView(hint);
            ListView list = new ListView(this);
            list.setDivider(null);
            adapter = new BaseAdapter() {
                @Override public int getCount() { return files.size(); }
                @Override public Object getItem(int p) { return files.get(p); }
                @Override public long getItemId(int p) { return p; }
                @Override public View getView(int p, View cv, ViewGroup parent) {
                    JSONObject o = read(files.get(p));
                    LinearLayout row = new LinearLayout(Page.this);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(16 * dp, 8 * dp, 16 * dp, 8 * dp);
                    ImageView iv = new ImageView(Page.this);
                    if (o != null) {
                        byte[] b = Base64.decode(o.optString("thumb"), Base64.DEFAULT);
                        iv.setImageBitmap(BitmapFactory.decodeByteArray(b, 0, b.length));
                    }
                    row.addView(iv, new LinearLayout.LayoutParams(56 * dp, 56 * dp));
                    TextView t = new TextView(Page.this);
                    t.setTextColor(ReadActivity.FG);
                    t.setPadding(12 * dp, 0, 0, 0);
                    t.setMaxLines(3);
                    if (o != null) {
                        String first = o.optString("text").replaceAll("\\*\\*", "").trim().split("\n", 2)[0];
                        t.setText(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(o.optLong("time")))
                                + (o.optInt("pages") > 1 ? " · " + o.optInt("pages") + " pages" : "") + "\n" + first);
                    }
                    row.addView(t);
                    return row;
                }
            };
            list.setAdapter(adapter);
            list.setOnItemClickListener((pa, v, p, id) -> show(files.get(p)));
            list.setOnItemLongClickListener((pa, v, p, id) -> {
                File f = files.get(p);
                new AlertDialog.Builder(this).setMessage("Delete this reading?")
                        .setPositiveButton("Delete", (d, w) -> { f.delete(); reload(); })
                        .setNegativeButton("Cancel", null).show();
                return true;
            });
            root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            setContentView(root);
            reload();
        }

        private void reload() { files.clear(); files.addAll(all(this)); adapter.notifyDataSetChanged(); }

        private void show(File f) {
            JSONObject o = read(f);
            if (o == null) return;
            TextView t = new TextView(this);
            t.setText(Md.render(o.optString("text"), ReadActivity.GREEN));
            t.setTextColor(ReadActivity.FG);
            t.setTextIsSelectable(true);
            int p = Math.round(20 * getResources().getDisplayMetrics().density);
            t.setPadding(p, p, p, p);
            ScrollView sv = new ScrollView(this);
            sv.addView(t);
            new AlertDialog.Builder(this).setView(sv)
                    .setPositiveButton("Copy", (d, w) -> {
                        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Read with Claude", o.optString("text")));
                        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("Close", null).show();
        }
    }
}
