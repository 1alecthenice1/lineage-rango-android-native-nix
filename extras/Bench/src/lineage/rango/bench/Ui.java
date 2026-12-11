package lineage.rango.bench;

import android.content.Context;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.TextView;

/** Everforest dark, like the art feed, Workstation and Read with Claude. */
final class Ui {
    static final int BG = 0xFF2D353B, BG_CARD = 0xFF343F44, BG_RAISED = 0xFF3D484D,
            FG = 0xFFD3C6AA, GREY = 0xFF859289, GREEN = 0xFFA7C080, AQUA = 0xFF83C092,
            YELLOW = 0xFFDBBC7F, RED = 0xFFE67E80, BLUE = 0xFF7FBBB3;

    private Ui() { }

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable round(int color, float radiusDp, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    static Button button(Context c, String label) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(FG);
        b.setTextSize(14);
        b.setBackground(round(BG_CARD, 18, c));
        b.setPadding(dp(c, 14), 0, dp(c, 14), 0);
        b.setMinHeight(dp(c, 38));
        b.setMinimumHeight(dp(c, 38));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        return b;
    }

    /** a filter chip; selected = green outline + green text */
    static TextView chip(Context c, String label, boolean on) {
        TextView t = new TextView(c);
        t.setText(label);
        t.setTextSize(14);
        t.setPadding(dp(c, 14), dp(c, 7), dp(c, 14), dp(c, 7));
        style(c, t, on);
        return t;
    }

    static void style(Context c, TextView t, boolean on) {
        GradientDrawable d = round(on ? BG_RAISED : BG_CARD, 16, c);
        if (on) d.setStroke(dp(c, 1.5f), GREEN);
        t.setBackground(d);
        t.setTextColor(on ? GREEN : FG);
        t.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    static TextView text(Context c, float sp, int color) {
        TextView t = new TextView(c);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    /** edge-to-edge: keep clear of system bars, cutout and keyboard */
    static void insets(View root) {
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
    }

    static String age(long t) {
        long m = Math.max(0, System.currentTimeMillis() - t) / 60_000;
        if (m < 60) return m + " min";
        if (m < 48 * 60) return (m / 60) + " h";
        if (m < 60 * 24 * 60) return (m / 1440) + " d";
        return (m / 43200) + " mo";
    }
}
