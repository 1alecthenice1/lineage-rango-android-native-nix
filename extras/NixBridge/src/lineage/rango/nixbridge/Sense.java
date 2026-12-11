package lineage.rango.nixbridge;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.GnssAutomaticGainControl;
import android.location.GnssMeasurementsEvent;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Handler;
import android.os.HandlerThread;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * {"op":"sense","seconds":N} → {"ok":true} then one JSON line per second until N (max
 * 600) or the client closes: the natural/RF environment for skylog (roadmap step 6):
 *   "mag"     magnetic field µT [x,y,z] (calibrated)     "mag_raw" [x,y,z, bias x,y,z]
 *   "hpa"     air pressure                               "lux"     light
 *   "sats"    [[constellation, svid, C/N0 dB-Hz, elevation°, azimuth°, used, MHz], …]
 *   "agc"     [[constellation, MHz, level dB], …]   receiver gain per band (RF energy)
 * The GNSS receiver must run to see satellites, so GPS location updates are requested —
 * but the fixes are dropped here: **no position ever leaves the bridge**. Location
 * permission is asked on first use (StatusActivity), Android shows its location
 * indicator while it runs, and so does our notification. One session at a time.
 */
final class Sense {
    private Sense() { }

    private static final int NOTE_ID = 2;
    private static volatile boolean busy;

    private static final class Latest {
        float[] mag, magRaw;
        float hpa = Float.NaN, lux = Float.NaN;
        GnssStatus status;
        java.util.List<GnssAutomaticGainControl> agc;
    }

    static String run(Context app, JSONObject req, OutputStream out) throws Exception {
        if (app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            app.startActivity(new Intent(app, StatusActivity.class)
                    .putExtra(StatusActivity.ASK, Manifest.permission.ACCESS_FINE_LOCATION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            throw new IllegalStateException("location not allowed yet (needed to switch the GNSS receiver on; "
                    + "no position is recorded) — answer the dialog on the screen, then run it again");
        }
        synchronized (Sense.class) {
            if (busy) throw new IllegalStateException("already sensing");
            busy = true;
        }
        int seconds = Math.max(1, Math.min(600, req.optInt("seconds", 60)));
        HandlerThread ht = new HandlerThread("nixbridge-sense");
        ht.start();
        Handler h = new Handler(ht.getLooper());
        Latest l = new Latest();
        SensorManager sm = app.getSystemService(SensorManager.class);
        LocationManager lm = app.getSystemService(LocationManager.class);
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        SensorEventListener sl = new SensorEventListener() {
            @Override public void onSensorChanged(SensorEvent e) {
                synchronized (l) {
                    switch (e.sensor.getType()) {
                        case Sensor.TYPE_MAGNETIC_FIELD: l.mag = e.values.clone(); break;
                        case Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED: l.magRaw = e.values.clone(); break;
                        case Sensor.TYPE_PRESSURE: l.hpa = e.values[0]; break;
                        case Sensor.TYPE_LIGHT: l.lux = e.values[0]; break;
                        default: break;
                    }
                }
            }
            @Override public void onAccuracyChanged(Sensor s, int a) { }
        };
        LocationListener ignore = (Location loc) -> { };   // position deliberately dropped
        GnssStatus.Callback gs = new GnssStatus.Callback() {
            @Override public void onSatelliteStatusChanged(GnssStatus s) { synchronized (l) { l.status = s; } }
        };
        GnssMeasurementsEvent.Callback gm = new GnssMeasurementsEvent.Callback() {
            @Override public void onGnssMeasurementsReceived(GnssMeasurementsEvent e) {
                synchronized (l) { l.agc = new java.util.ArrayList<>(e.getGnssAutomaticGainControls()); }
            }
        };
        try {
            for (int t : new int[] {Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED,
                    Sensor.TYPE_PRESSURE, Sensor.TYPE_LIGHT}) {
                Sensor s = sm.getDefaultSensor(t);
                if (s != null) sm.registerListener(sl, s, 200_000, h);
            }
            boolean gnss = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            if (gnss) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, ignore, ht.getLooper());
                lm.registerGnssStatusCallback(gs, h);
                lm.registerGnssMeasurementsCallback(gm, h);
            }
            nm.notify(NOTE_ID, new Notification.Builder(app, Server.CHANNEL)
                    .setSmallIcon(app.getResources().getIdentifier("ic_tile_skylog", "drawable", app.getPackageName()))
                    .setContentTitle("Sky & field logger")
                    .setContentText("GNSS + magnetometer for Nix-on-Droid, " + seconds + " s — no position kept")
                    .setOngoing(true).build());
            out.write((new JSONObject().put("ok", true).put("gnss", gnss).toString() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            int sent = 0;
            for (; sent < seconds; sent++) {
                Thread.sleep(1000);
                JSONObject line = new JSONObject().put("t", System.currentTimeMillis());
                synchronized (l) {
                    if (l.mag != null) line.put("mag", arr(l.mag, 3));
                    if (l.magRaw != null) line.put("mag_raw", arr(l.magRaw, 6));
                    if (!Float.isNaN(l.hpa)) line.put("hpa", round(l.hpa, 2));
                    if (!Float.isNaN(l.lux)) line.put("lux", round(l.lux, 1));
                    if (l.status != null) line.put("sats", sats(l.status));
                    if (l.agc != null) {
                        JSONArray a = new JSONArray();
                        for (GnssAutomaticGainControl g : l.agc) {
                            a.put(new JSONArray().put(g.getConstellationType())
                                    .put(Math.round(g.getCarrierFrequencyHz() / 1e5) / 10.0).put(round((float) g.getLevelDb(), 2)));
                        }
                        line.put("agc", a);
                    }
                }
                try {
                    out.write((line.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException gone) {
                    break;
                }
            }
            return sent + " s" + (gnss ? "" : " (GNSS off: location is switched off)");
        } finally {
            sm.unregisterListener(sl);
            lm.removeUpdates(ignore);
            lm.unregisterGnssStatusCallback(gs);
            lm.unregisterGnssMeasurementsCallback(gm);
            nm.cancel(NOTE_ID);
            ht.quitSafely();
            busy = false;
        }
    }

    private static JSONArray sats(GnssStatus s) throws Exception {
        JSONArray a = new JSONArray();
        for (int i = 0; i < s.getSatelliteCount(); i++) {
            a.put(new JSONArray().put(s.getConstellationType(i)).put(s.getSvid(i))
                    .put(round(s.getCn0DbHz(i), 1)).put(round(s.getElevationDegrees(i), 1))
                    .put(round(s.getAzimuthDegrees(i), 1)).put(s.usedInFix(i))
                    .put(s.hasCarrierFrequencyHz(i) ? Math.round(s.getCarrierFrequencyHz(i) / 1e5) / 10.0 : 0));
        }
        return a;
    }

    private static JSONArray arr(float[] v, int n) throws Exception {
        JSONArray a = new JSONArray();
        for (int i = 0; i < Math.min(n, v.length); i++) a.put(round(v[i], 3));
        return a;
    }

    private static double round(float v, int d) {
        double m = Math.pow(10, d);
        return Math.round(v * m) / m;
    }
}
