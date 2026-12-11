package lineage.rango.nixbridge;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * "What's new" after an update (build 28): on the first boot of a new build (ro.build.date.utc
 * changed) one notification; tapping it shows res/raw/whatsnew.md, written per build
 * (prebuild-check: its "# Build N" must match the build's boot-animation seed).
 */
public class WhatsNew extends BroadcastReceiver {
    private static final String TAG = "NixBridge";
    private static final String CHANNEL = "updates";
    private static final int NOTE = 2801;

    @Override
    public void onReceive(Context c, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        android.content.SharedPreferences p = c.getSharedPreferences("whatsnew", Context.MODE_PRIVATE);
        long built = Build.TIME;
        if (p.getLong("seen", 0) == built) return;
        p.edit().putLong("seen", built).apply();
        String md = read(c);
        if (md.isEmpty()) return;
        String title = md.split("\n", 2)[0].replaceFirst("^#\\s*", "").trim();
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Updates", NotificationManager.IMPORTANCE_DEFAULT));
        PendingIntent open = PendingIntent.getActivity(c, 0, new Intent(c, Page.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(NOTE, new Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("What's new: " + title)
                .setContentText("Tap to see what this update brings")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build());
        Log.i(TAG, "what's new: " + title);
    }

    static String read(Context c) {
        int id = c.getResources().getIdentifier("whatsnew", "raw", c.getPackageName());   // no R class in the dev build
        if (id == 0) return "";
        try (InputStream in = c.getResources().openRawResource(id)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    /** the notes, Everforest, # / ## headings and "- " lists */
    public static class Page extends Activity {
        @Override
        protected void onCreate(Bundle state) {
            super.onCreate(state);
            float dp = getResources().getDisplayMetrics().density;
            SpannableStringBuilder b = new SpannableStringBuilder();
            for (String line : read(this).split("\n")) {
                int s = b.length();
                if (line.startsWith("## ")) {
                    b.append("\n").append(line.substring(3)).append("\n");
                    b.setSpan(new StyleSpan(Typeface.BOLD), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    b.setSpan(new ForegroundColorSpan(0xFFA7C080), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else if (line.startsWith("# ")) {
                    b.append(line.substring(2)).append("\n");
                    b.setSpan(new StyleSpan(Typeface.BOLD), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    b.setSpan(new RelativeSizeSpan(1.5f), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else if (line.startsWith("- ")) {
                    b.append("• ").append(line.substring(2)).append("\n");
                } else {
                    b.append(line).append("\n");
                }
            }
            TextView t = new TextView(this);
            t.setText(b);
            t.setTextColor(0xFFD3C6AA);
            t.setTextSize(16);
            t.setLineSpacing(0, 1.2f);
            t.setTextIsSelectable(true);
            int p = (int) (22 * dp);
            t.setPadding(p, p, p, p);
            ScrollView sv = new ScrollView(this);
            sv.setBackgroundColor(0xFF2D353B);
            sv.setFitsSystemWindows(true);
            sv.addView(t);
            setContentView(sv);
        }
    }
}
