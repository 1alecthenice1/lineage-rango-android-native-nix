package lineage.rango.nixbridge;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

/**
 * Things shared INTO Nix-on-Droid (ShareReceiver): each share is a directory
 * files/inbox/<32-hex token>/ with meta.json (action, text, subject, file names + types)
 * and the files. ShareReceiver then asks Nix-on-Droid (RUN_COMMAND, pre-granted) to run
 * ~/.nix-profile/bin/nix-inbox ACTION TOKEN, which fetches them here:
 *   {"op":"inbox","token":T}       → meta + the files' bytes, one after the other
 *   {"op":"inbox_done","token":T}  → delete the copy (else gone after a day)
 * Only the fixed nix-inbox command is ever started, with an action from our own list.
 */
final class Inbox {
    private Inbox() { }

    static final long MAX_BYTES = 2L << 30;   // per share
    static final long KEEP_MS = 24L * 3600 * 1000;
    static final String NIX_HOME = "/data/data/com.termux.nix/files/home";
    static final String PERMISSION = "com.termux.nix.permission.RUN_COMMAND";

    static File dir(Context c) { return new File(c.getFilesDir(), "inbox"); }

    static File share(Context c, String token) throws IOException {
        if (!token.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("bad token");
        File d = new File(dir(c), token);
        if (!new File(d, "meta.json").isFile()) throw new IOException("no such share (older than a day?)");
        return d;
    }

    static String newToken() {
        byte[] rnd = new byte[16];
        new java.security.SecureRandom().nextBytes(rnd);
        StringBuilder t = new StringBuilder();
        for (byte b : rnd) t.append(String.format(Locale.ROOT, "%02x", b));
        return t.toString();
    }

    static void prune(Context c) {
        File[] ds = dir(c).listFiles();
        if (ds == null) return;
        long cut = System.currentTimeMillis() - KEEP_MS;
        for (File d : ds) if (d.lastModified() < cut) delete(d);
    }

    static void delete(File d) {
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) f.delete();
        d.delete();
    }

    /** Streams meta + files; the reply line is written here. */
    static String send(Context app, JSONObject req, OutputStream out) throws Exception {
        File d = share(app, req.getString("token"));
        JSONObject meta = new JSONObject(new String(Files.readAllBytes(new File(d, "meta.json").toPath()),
                StandardCharsets.UTF_8));
        JSONArray files = meta.optJSONArray("files");
        if (files == null) files = new JSONArray();
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.getJSONObject(i);
            f.put("size", new File(d, f.getString("name")).length());
        }
        out.write((meta.put("ok", true).toString() + "\n").getBytes(StandardCharsets.UTF_8));
        byte[] buf = new byte[65536];
        for (int i = 0; i < files.length(); i++) {
            try (InputStream in = new FileInputStream(new File(d, files.getJSONObject(i).getString("name")))) {
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
        }
        out.flush();
        return files.length() + " file(s)";
    }

    static JSONObject done(Context app, JSONObject req) throws Exception {
        delete(share(app, req.getString("token")));
        return new JSONObject().put("ok", true);
    }

    /** Ask Nix-on-Droid to run nix-inbox ACTION TOKEN in the background. */
    static boolean run(Context c, String action, String token) {
        return runCommand(c, "nix-inbox", new String[] {action, token});
    }

    /**
     * Ask Nix-on-Droid to run ~/.nix-profile/bin/CMD ARGS in the background. Only our own
     * fixed command names are passed here (nix-inbox, nix-photo-search); ARGS go to the
     * program as argv, no shell.
     */
    /** RUN_COMMAND intent for a program in Nix-on-Droid's profile (name only, no path). */
    static Intent runIntent(String cmd, String[] args, boolean background) {
        if (cmd.isEmpty() || cmd.contains("/")) throw new IllegalArgumentException("command name only: " + cmd);
        String pkg = Server.NIX_PKG;
        return new Intent(pkg + ".RUN_COMMAND")
                .setClassName(pkg, "com.termux.app.RunCommandService")
                .putExtra(pkg + ".RUN_COMMAND_PATH", NIX_HOME + "/.nix-profile/bin/" + cmd)
                .putExtra(pkg + ".RUN_COMMAND_ARGUMENTS", args)
                .putExtra(pkg + ".RUN_COMMAND_WORKDIR", NIX_HOME)
                .putExtra(pkg + ".RUN_COMMAND_BACKGROUND", background);
    }

    static boolean runCommand(Context c, String cmd, String[] args) {
        if (c.checkSelfPermission(PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Log.w(Server.TAG, "no RUN_COMMAND permission");
            return false;
        }
        try {
            c.startForegroundService(runIntent(cmd, args, true));
            return true;
        } catch (RuntimeException e) {
            Log.w(Server.TAG, "RUN_COMMAND: " + e);
            return false;
        }
    }
}
