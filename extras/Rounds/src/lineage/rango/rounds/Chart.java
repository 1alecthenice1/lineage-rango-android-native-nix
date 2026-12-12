package lineage.rango.rounds;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

/** One reading over the last four weeks: the line, its limit (dashed red), first and last value. */
final class Chart extends View {
    private final float[] x, y;
    private final double lo, hi;
    private final float dp;
    private final String unit;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    Chart(Context c, JSONObject f) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        JSONArray s = f.optJSONArray("series");
        int n = s == null ? 0 : s.length();
        x = new float[n];
        y = new float[n];
        double x0 = n > 0 ? s.optJSONArray(0).optDouble(0) : 0;
        for (int i = 0; i < n; i++) {
            x[i] = (float) (s.optJSONArray(i).optDouble(0) - x0);
            y[i] = (float) s.optJSONArray(i).optDouble(1);
        }
        lo = f.isNull("lo") ? Double.NaN : f.optDouble("lo");
        hi = f.isNull("hi") ? Double.NaN : f.optDouble("hi");
        unit = f.optString("unit");
        setContentDescription(f.optString("label") + (n > 0 ? ", last " + y[n - 1] + " " + unit : ""));
    }

    @Override protected void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), Math.round(96 * dp));
    }

    @Override protected void onDraw(Canvas c) {
        int n = x.length;
        if (n < 2) return;
        float min = y[0], max = y[0];
        for (float v : y) { min = Math.min(min, v); max = Math.max(max, v); }
        // the limit the line is heading for belongs in the picture
        double limit = Double.isNaN(hi) ? lo : Double.isNaN(lo) || hi - y[n - 1] < y[n - 1] - lo ? hi : lo;
        if (!Double.isNaN(limit)) { min = (float) Math.min(min, limit); max = (float) Math.max(max, limit); }
        float span = Math.max(max - min, 1e-3f), top = 10 * dp, bottom = getHeight() - 20 * dp, right = getWidth() - 8 * dp, left = 8 * dp;
        p.setStyle(Paint.Style.STROKE);
        if (!Double.isNaN(limit)) {
            float ly = bottom - ((float) limit - min) / span * (bottom - top);
            p.setColor(RoundsActivity.RED);
            p.setStrokeWidth(1.5f * dp);
            p.setPathEffect(new DashPathEffect(new float[] {6 * dp, 4 * dp}, 0));
            c.drawLine(left, ly, right, ly, p);
            p.setPathEffect(null);
        }
        Path path = new Path();
        for (int i = 0; i < n; i++) {
            float px = left + x[i] / Math.max(x[n - 1], 1e-3f) * (right - left), py = bottom - (y[i] - min) / span * (bottom - top);
            if (i == 0) path.moveTo(px, py); else path.lineTo(px, py);
        }
        p.setColor(RoundsActivity.GREEN);
        p.setStrokeWidth(2 * dp);
        c.drawPath(path, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(RoundsActivity.GREY);
        p.setTextSize(12 * dp);
        p.setTextAlign(Paint.Align.LEFT);
        c.drawText(Math.round(x[n - 1]) + " days ago: " + y[0], left, getHeight() - 4 * dp, p);
        p.setTextAlign(Paint.Align.RIGHT);
        c.drawText("now " + y[n - 1] + " " + unit + (Double.isNaN(limit) ? "" : " · limit " + (float) limit), right, getHeight() - 4 * dp, p);
    }
}
