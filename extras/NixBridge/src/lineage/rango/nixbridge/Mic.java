package lineage.rango.nixbridge;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * {"op":"record","seconds":N} → {"ok":true,"rate":16000,"channels":1,"bits":16} and then
 * raw 16-bit little-endian PCM until N seconds (max 3600) have passed, the client closes
 * the connection, or the user taps Stop in the notification. 16 kHz mono = what whisper
 * wants. Visible while it runs: Android's microphone indicator and our ongoing
 * notification. RECORD_AUDIO is not pre-granted: the first request opens the permission
 * dialog (StatusActivity) and fails; the user allows it once (Settings can take it back).
 * One recording at a time.
 */
final class Mic {
    private Mic() { }

    static final int RATE = 16000;
    private static final String STOP = "lineage.rango.nixbridge.STOP_RECORDING";
    private static final int NOTE_ID = 1;
    private static volatile boolean busy, stop;

    static boolean permitted(Context app) {
        return app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Opens the permission dialog (StatusActivity asks), returns the error to send. */
    static String askPermission(Context app) {
        app.startActivity(new Intent(app, StatusActivity.class)
                .putExtra(StatusActivity.ASK, Manifest.permission.RECORD_AUDIO)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        return "microphone not allowed yet — answer the dialog on the screen, then run it again";
    }

    /** Streams the recording; the reply line is written here. Returns a note for the log. */
    static String record(Context app, JSONObject req, OutputStream out) throws Exception {
        if (!permitted(app)) throw new IllegalStateException(askPermission(app));
        synchronized (Mic.class) {
            if (busy) throw new IllegalStateException("already recording");
            busy = true;
            stop = false;
        }
        int seconds = Math.max(1, Math.min(3600, req.optInt("seconds", 60)));
        BroadcastReceiver onStop = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { stop = true; }
        };
        app.registerReceiver(onStop, new IntentFilter(STOP), Context.RECEIVER_NOT_EXPORTED);
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        AudioRecord rec = null;
        long bytes = 0;
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(min, RATE * 2 / 2));   // ≥ 0.5 s
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IOException("microphone not available");
            }
            PendingIntent stopIntent = PendingIntent.getBroadcast(app, 0,
                    new Intent(STOP).setPackage(app.getPackageName()), PendingIntent.FLAG_IMMUTABLE);
            nm.notify(NOTE_ID, new Notification.Builder(app, Server.CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("Recording for Nix-on-Droid")
                    .setContentText("up to " + seconds + " s — tap Stop to end")
                    .setOngoing(true)
                    .setContentIntent(stopIntent)
                    .addAction(new Notification.Action.Builder(null, "Stop", stopIntent).build())
                    .build());
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IOException("recording did not start (microphone in use or blocked)");
            }
            out.write((new JSONObject().put("ok", true).put("rate", RATE).put("channels", 1)
                    .put("bits", 16).toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            byte[] buf = new byte[RATE / 5 * 2];   // 0.2 s
            long want = (long) seconds * RATE * 2;
            while (bytes < want && !stop) {
                int n = rec.read(buf, 0, (int) Math.min(buf.length, want - bytes));
                if (n < 0) break;   // the stream already runs: just end it
                try {
                    out.write(buf, 0, n);
                } catch (IOException gone) {
                    break;   // the client stopped (Ctrl-C)
                }
                bytes += n;
            }
            return String.format(java.util.Locale.ROOT, "%.1f s%s", bytes / (2.0 * RATE),
                    stop ? " (stopped)" : "");
        } finally {
            if (rec != null) {
                try { rec.stop(); } catch (IllegalStateException ignored) { }
                rec.release();
            }
            nm.cancel(NOTE_ID);
            app.unregisterReceiver(onStop);
            busy = false;
        }
    }
}
