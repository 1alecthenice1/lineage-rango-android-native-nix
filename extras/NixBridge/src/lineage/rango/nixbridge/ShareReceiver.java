package lineage.rango.nixbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * "Share → Nix inbox": offers the actions that fit what was shared, copies it into the
 * bridge's inbox (the sender's read grant only lasts while we're open) and has
 * Nix-on-Droid run nix-inbox ACTION TOKEN, which fetches it and reports by notification.
 *   save        always: into ~/inbox/<date>/ in Nix-on-Droid
 *   transcribe  audio or video: whisper → clipboard + notification
 *   similar     photos: your photos that look like it (tpu-search on the NPU)
 *   summarize   text or a text file: short summary on the NPU
 */
public class ShareReceiver extends Activity {
    private final List<Uri> uris = new ArrayList<>();
    private String text = "", subject = "";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent in = getIntent();
        String action = in.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            if (l != null) uris.addAll(l);
        }
        CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
        text = t == null ? "" : t.toString();
        String s = in.getStringExtra(Intent.EXTRA_SUBJECT);
        subject = s == null ? "" : s;
        if (uris.isEmpty() && text.isEmpty()) {
            finish();
            return;
        }
        boolean audio = false, image = false, textFile = false;
        for (Uri u : uris) {
            String m = String.valueOf(getContentResolver().getType(u));
            audio |= m.startsWith("audio/") || m.startsWith("video/");
            image |= m.startsWith("image/");
            textFile |= m.startsWith("text/");
        }
        List<String> labels = new ArrayList<>(), actions = new ArrayList<>();
        labels.add("Save to the Nix inbox"); actions.add("save");
        if (audio) { labels.add("Transcribe (whisper)"); actions.add("transcribe"); }
        if (image) { labels.add("Find photos like this"); actions.add("similar"); }
        if ((uris.isEmpty() && !text.isEmpty()) || textFile) { labels.add("Summarize"); actions.add("summarize"); }
        new AlertDialog.Builder(this)
                .setTitle("Nix-on-Droid")
                .setItems(labels.toArray(new String[0]), (d, w) -> start(actions.get(w)))
                .setOnCancelListener(d -> finish())
                .show();
    }

    private void start(String action) {
        AlertDialog wait = new AlertDialog.Builder(this).setMessage("Copying…").setCancelable(false).show();
        new Thread(() -> {
            String msg;
            try {
                String token = copy(action);
                if ("similar".equals(action)) {
                    // results come back to the Photo search screen (it waits for this token)
                    startActivity(new Intent(this, SearchActivity.class)
                            .putExtra(SearchActivity.EXTRA_TOKEN, token));
                }
                msg = Inbox.run(this, action, token) ? "Sent to Nix-on-Droid"
                        : "Copied, but Nix-on-Droid can't be asked to run it (RUN_COMMAND not granted)";
            } catch (Exception e) {
                Log.w(Server.TAG, "share in", e);
                msg = "Nix inbox: " + e.getMessage();
            }
            String m = msg;
            runOnUiThread(() -> {
                wait.dismiss();
                Toast.makeText(this, m, Toast.LENGTH_SHORT).show();
                finish();
            });
        }, "nixbridge-inbox").start();
    }

    private String copy(String action) throws Exception {
        Inbox.prune(this);
        String token = Inbox.newToken();
        File d = new File(Inbox.dir(this), token);
        if (!d.mkdirs()) throw new IOException("can't create the inbox");
        JSONArray files = new JSONArray();
        long total = 0;
        byte[] buf = new byte[65536];
        try {
            for (Uri u : uris) {
                String name = unique(d, displayName(u));
                try (InputStream in = getContentResolver().openInputStream(u);
                     OutputStream out = new FileOutputStream(new File(d, name))) {
                    if (in == null) throw new IOException("can't read " + u);
                    for (int n; (n = in.read(buf)) > 0; ) {
                        total += n;
                        if (total > Inbox.MAX_BYTES) throw new IOException("too large (max 2 GB per share)");
                        out.write(buf, 0, n);
                    }
                }
                files.put(new JSONObject().put("name", name)
                        .put("mime", String.valueOf(getContentResolver().getType(u))));
            }
            JSONObject meta = new JSONObject().put("action", action).put("text", text)
                    .put("subject", subject).put("files", files)
                    .put("time", System.currentTimeMillis() / 1000);
            try (OutputStream o = new FileOutputStream(new File(d, "meta.json"))) {
                o.write(meta.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Inbox.delete(d);
            throw e;
        }
        return token;
    }

    private String displayName(Uri u) {
        String name = null;
        try (Cursor c = getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) name = c.getString(0);
        } catch (RuntimeException ignored) { }
        if (name == null) name = u.getLastPathSegment();
        name = name == null ? "" : new File(name).getName().replaceAll("[\\p{Cntrl}/\\\\]", "_").trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.equals("meta.json")) name = "file";
        return name;
    }

    private static String unique(File d, String name) {
        if (!new File(d, name).exists()) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; ; i++) if (!new File(d, base + "-" + i + ext).exists()) return base + "-" + i + ext;
    }
}
