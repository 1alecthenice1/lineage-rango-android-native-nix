package lineage.rango.artfeed;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * "Find art like this": share a photo (gallery, camera, browser) to the art feed and see
 * the works from your history and favourites that look most like it — the photo's image
 * vector from the NPU model in Nix-on-Droid against the feed's search index.
 * Shows the feed's own view, in search mode.
 */
public class ShareActivity extends Activity implements FeedView.Host {
    private static final int MAX_BYTES = 24 << 20;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Sources.loadKeys(this);
        FeedStore.init(this);
        ImageLoader.init(this);
        setContentView(new FeedView(this, this));
        if (state == null) handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
    }

    private void handle(Intent intent) {
        Uri uri = intent == null ? null : intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        if (uri == null) { finish(); return; }
        new Thread(() -> {
            byte[] photo = null;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                for (int r; in != null && (r = in.read(buf)) > 0 && b.size() < MAX_BYTES; ) b.write(buf, 0, r);
                photo = b.toByteArray();
            } catch (Exception e) {
                Log.w("ArtFeed", "shared photo: " + e);
            }
            byte[] p = photo;
            runOnUiThread(() -> {
                if (p == null || p.length == 0) { finish(); return; }
                FeedStore.get().byImage(p);
            });
        }, "artfeed-share").start();
    }

    @Override
    public void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Log.w("ArtFeed", "open " + url + ": " + e);
        }
    }

    @Override
    public void onBackPressed() {
        FeedStore.get().closeSearch();
        super.onBackPressed();
    }
}
