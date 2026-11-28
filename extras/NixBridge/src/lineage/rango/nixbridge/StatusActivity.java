package lineage.rango.nixbridge;

import android.app.Activity;
import android.os.Bundle;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Shows whether the bridge serves and its last requests (no launcher icon). Started with
 * extra {@link #ASK} = a runtime permission, it first asks the user for it (the bridge
 * runs in the background and can't show the permission dialog itself).
 */
public class StatusActivity extends Activity {
    static final String ASK = "ask";
    static final String ASK_ALL = "ask_all";   // several permissions in one dialog

    @Override
    protected void onResume() {
        super.onResume();
        TextView t = new TextView(this);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        t.setPadding(pad, pad, pad, pad);
        t.setTextIsSelectable(true);
        StringBuilder b = new StringBuilder("Nix bridge\n").append(Server.status).append("\n\nRecent requests:\n");
        for (String r : Server.recent()) b.append(r).append('\n');
        t.setText(b);
        ScrollView v = new ScrollView(this);
        v.addView(t);
        setContentView(v);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String ask = getIntent().getStringExtra(ASK);
        if (ask != null && checkSelfPermission(ask) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {ask}, 1);
        }
        String[] all = getIntent().getStringArrayExtra(ASK_ALL);
        if (all != null) requestPermissions(all, 2);
    }
}
