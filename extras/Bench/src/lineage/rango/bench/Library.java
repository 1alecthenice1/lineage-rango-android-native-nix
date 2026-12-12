package lineage.rango.bench;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * The reader's documents on their own board (build 35): manuals, papers, standards — PDFs and web pages, kept there as
 * text only. Plain HTTP inside the encrypted tailnet; the board answers this phone only. Questions about a document go
 * through art-ask like everything for Claude (Ask.document).
 */
final class Library {
    static final String TAG = "Bench";
    static final long MAX_PDF = 60L << 20;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** on the main thread; error == null: worked */
    interface Answer { void got(JSONObject o, String error); }

    private Library() { }

    static void list(Context c, Answer a) { call(c, "", null, null, null, a); }

    static void page(Context c, String id, int page, Answer a) { call(c, "/" + id + "/" + page, null, null, null, a); }

    static void link(Context c, String url, Answer a) { post(c, "link", "url", url, a); }

    static void delete(Context c, String id, Answer a) { post(c, "delete", "id", id, a); }

    static void rename(Context c, String id, String title, Answer a) {
        try {
            call(c, "/rename", new JSONObject().put("id", id).put("title", title).toString().getBytes(StandardCharsets.UTF_8), null, null, a);
        } catch (JSONException e) { a.got(new JSONObject(), "can't send this"); }
    }

    static void pdf(Context c, File f, String name, Answer a) { call(c, "/pdf", null, f, name, a); }

    private static void post(Context c, String what, String key, String value, Answer a) {
        try {
            call(c, "/" + what, new JSONObject().put(key, value).toString().getBytes(StandardCharsets.UTF_8), null, null, a);
        } catch (JSONException e) { a.got(new JSONObject(), "can't send this"); }
    }

    private static void call(Context c, String path, byte[] body, File file, String name, Answer a) {
        String url = "http://" + c.getString(R.string.pro_host) + ":" + c.getResources().getInteger(R.integer.pro_port) + "/v1/docs" + path;
        new Thread(() -> {
            JSONObject o = new JSONObject();
            String err = null;
            HttpURLConnection h = null;
            try {
                h = (HttpURLConnection) new URL(url).openConnection();
                h.setInstanceFollowRedirects(false);
                h.setConnectTimeout(6000);
                h.setReadTimeout(body == null && file == null ? 20_000 : 150_000);
                if (body != null || file != null) {
                    h.setDoOutput(true);
                    h.setRequestProperty("Content-Type", file != null ? "application/pdf" : "application/json");
                    if (name != null) h.setRequestProperty("X-Name", URLEncoder.encode(name, "UTF-8").replace("+", "%20"));
                    h.setFixedLengthStreamingMode(file != null ? file.length() : body.length);
                    try (OutputStream out = h.getOutputStream()) {
                        if (body != null) out.write(body);
                        else try (InputStream in = new FileInputStream(file)) { in.transferTo(out); }
                    }
                }
                int code = h.getResponseCode();
                try (InputStream in = code < 400 ? h.getInputStream() : h.getErrorStream()) {
                    ByteArrayOutputStream b = new ByteArrayOutputStream();
                    if (in != null) in.transferTo(b);
                    o = new JSONObject(b.toString(StandardCharsets.UTF_8));
                }
                if (code != 200) err = o.optString("error", "the board answered " + code);
            } catch (IOException | JSONException e) {
                Log.w(TAG, "library: " + e);
                err = "your board can't be reached (is the tailnet on?)";
            } finally {
                if (h != null) h.disconnect();
            }
            JSONObject fo = o;
            String fe = err;
            MAIN.post(() -> a.got(fo, fe));
        }, "bench-library").start();
    }
}
