package lineage.rango.rounds;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** The edge service on the board (/v1/rounds…): it answers this phone only. */
final class Board {
    static final String TAG = "Rounds";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int MAX_ANSWER = 4 << 20;

    /** on the main thread; code 0 = not reachable */
    interface Answer { void got(int code, JSONObject body); }

    private Board() { }

    static void get(Context c, Answer a) { call(c, "", null, null, a); }

    static void post(Context c, String what, JSONObject body, Answer a) {
        call(c, "/" + what, body.toString().getBytes(StandardCharsets.UTF_8), "application/json", a);
    }

    static void sheet(Context c, byte[] jpeg, Answer a) { call(c, "/read", jpeg, "image/jpeg", a); }

    private static void call(Context c, String path, byte[] body, String type, Answer a) {
        String url = "http://" + c.getString(R.string.pro_host) + ":" + c.getResources().getInteger(R.integer.pro_port) + "/v1/rounds" + path;
        new Thread(() -> {
            int code = 0;
            JSONObject out = new JSONObject();
            HttpURLConnection h = null;
            try {
                h = (HttpURLConnection) new URL(url).openConnection();
                h.setInstanceFollowRedirects(false);
                h.setConnectTimeout(5000);
                h.setReadTimeout(body != null && body.length > 100_000 ? 60_000 : 15_000);
                if (body != null) {
                    h.setDoOutput(true);
                    h.setRequestProperty("Content-Type", type);
                    h.setFixedLengthStreamingMode(body.length);
                    try (OutputStream o = h.getOutputStream()) { o.write(body); }
                }
                int got = h.getResponseCode();
                try (InputStream in = got < 400 ? h.getInputStream() : h.getErrorStream()) {
                    out = new JSONObject(text(in));
                }
                code = got;
            } catch (IOException | JSONException e) {
                Log.w(TAG, "board: " + e);
            } finally {
                if (h != null) h.disconnect();
            }
            int fcode = code;
            JSONObject fout = out;
            MAIN.post(() -> a.got(fcode, fout));
        }, "rounds-board").start();
    }

    private static String text(InputStream in) throws IOException {
        if (in == null) return "{}";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) > 0; ) {
            b.write(buf, 0, n);
            if (b.size() > MAX_ANSWER) throw new IOException("answer too long");
        }
        return b.toString(StandardCharsets.UTF_8);
    }
}
