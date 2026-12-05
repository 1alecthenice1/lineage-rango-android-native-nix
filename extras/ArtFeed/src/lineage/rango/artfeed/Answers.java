package lineage.rango.artfeed;

import android.content.Context;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Claude's finished answers per artwork + question ("<key>|about", "<key>|read"), kept in the
 *  app's files (newest 300), so asking again costs nothing from the user's Claude plan. */
final class Answers {
    private static final int MAX = 300;
    private static final Map<String, String> MAP = new LinkedHashMap<>(16, 0.75f, true);
    private static File file;

    private Answers() { }

    static synchronized void init(Context c) {
        if (file != null) return;
        file = new File(c.getFilesDir(), "claude-answers.json");
        try {
            if (file.exists()) {
                JSONObject o = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                    String k = it.next();
                    MAP.put(k, o.getString(k));
                }
            }
        } catch (IOException | JSONException e) {
            Log.w(ClaudeAsk.TAG, "answers: " + e);
        }
    }

    static synchronized String get(String key) { return MAP.get(key); }

    static synchronized void put(String key, String text) {
        MAP.put(key, text);
        while (MAP.size() > MAX) {
            Iterator<String> it = MAP.keySet().iterator();
            it.next();
            it.remove();
        }
        save();
    }

    static synchronized void remove(String key) { if (MAP.remove(key) != null) save(); }

    private static void save() {
        if (file == null) return;
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : MAP.entrySet()) o.put(e.getKey(), e.getValue());
            File tmp = new File(file.getPath() + ".tmp");
            try (FileOutputStream f = new FileOutputStream(tmp)) { f.write(o.toString().getBytes(StandardCharsets.UTF_8)); }
            if (!tmp.renameTo(file)) Log.w(ClaudeAsk.TAG, "answers: rename failed");
        } catch (IOException | JSONException e) {
            Log.w(ClaudeAsk.TAG, "answers: " + e);
        }
    }
}
