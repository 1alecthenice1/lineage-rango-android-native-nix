package lineage.rango.tailnet;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Set;
import java.util.TreeSet;

/** Long-press on the tile: when the tailnet switches on by itself. Built in code (no layouts). */
public class SettingsActivity extends Activity {
    private LinearLayout list;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // no action bar: edge-to-edge (target 36) drew it over the first rows, hiding
        // "Never" and "Always" (build 20); the screen has its own heading
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        Rules.listen(this);
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        root.addView(text("Tailnet starts and stops by itself:", 18));
        SharedPreferences p = Rules.prefs(this);
        RadioGroup g = new RadioGroup(this);
        String[][] modes = {
            {"manual", "Never — only the tile"},
            {"always", "Always (at boot and on every network)"},
            {"networks", "On the networks below, off elsewhere"},
        };
        for (int i = 0; i < modes.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(i + 1);
            r.setText(modes[i][1]);
            r.setChecked(modes[i][0].equals(p.getString("mode", "manual")));
            g.addView(r);
        }
        g.setOnCheckedChangeListener((group, id) -> {
            p.edit().putString("mode", modes[id - 1][0]).remove("override").apply();
            Rules.apply(this, "settings");
        });
        root.addView(g);

        CheckBox mobile = new CheckBox(this);
        mobile.setText("Mobile data");
        mobile.setChecked(p.getBoolean("mobile", false));
        mobile.setOnCheckedChangeListener((v, on) -> {
            p.edit().putBoolean("mobile", on).apply();
            Rules.apply(this, "settings");
        });
        root.addView(mobile);

        root.addView(text("Wi-Fi networks:", 16));
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        Button add = new Button(this);
        String net = Rules.currentNetwork(this);
        String ssid = net.startsWith("wifi:") ? net.substring(5) : "";
        if (ssid.isEmpty() || "<unknown ssid>".equals(ssid)) {
            add.setText("Connect to a Wi-Fi network to add it");
            add.setEnabled(false);
        } else {
            add.setText("Add the current Wi-Fi: " + ssid);
            add.setOnClickListener(v -> {
                Set<String> s = Rules.ssids(this);
                s.add(ssid);
                p.edit().putStringSet("ssids", s).apply();
                refresh();
                Rules.apply(this, "settings");
            });
        }
        root.addView(add);

        root.addView(text("A tap on the tile wins until the network changes. The tailnet is "
                + "off after every reboot unless a rule switches it on. Your VPN app keeps "
                + "running; only tailnet addresses go through the tailnet.", 13));

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        // target 36 = edge-to-edge: without this the first rows sit under the status bar
        // and taps on them partly miss (build 20: "Always" didn't react)
        sv.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsets.CONSUMED;
        });
        sv.setClipToPadding(false);
        setContentView(sv);
        refresh();
    }

    private void refresh() {
        list.removeAllViews();
        Set<String> s = new TreeSet<>(Rules.ssids(this));
        if (s.isEmpty()) list.addView(text("  (none yet)", 14));
        for (String ssid : s) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            TextView t = text(ssid, 15);
            t.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            row.addView(t);
            Button rm = new Button(this);
            rm.setText("Remove");
            rm.setOnClickListener(v -> {
                Set<String> cur = Rules.ssids(this);
                cur.remove(ssid);
                Rules.prefs(this).edit().putStringSet("ssids", cur).apply();
                refresh();
                Rules.apply(this, "settings");
            });
            row.addView(rm);
            list.addView(row);
        }
    }

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setPadding(0, dp(10), 0, dp(4));
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
