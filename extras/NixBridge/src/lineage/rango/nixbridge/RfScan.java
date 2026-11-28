package lineage.rango.nixbridge;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Looper;
import android.telephony.CellIdentity;
import android.telephony.CellIdentityGsm;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityNr;
import android.telephony.CellIdentityWcdma;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.CellSignalStrength;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthNr;
import android.telephony.TelephonyManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * {"op":"rfscan","seconds":N,"classic":bool?,"p2p":bool?} — man-made radio around the
 * phone (roadmap step 6), passively, as much as its radios report:
 *   "wifi"    per BSS: bssid, ssid, MHz + centre frequencies, width, dBm, standard,
 *             security capabilities, Passpoint/RTT flags, MLO, and the raw information
 *             elements ("ies": [[id, idExt, hex], …]) — the Nix side decodes WPS
 *             (maker/model/serial/device name), country, BSS load, vendor IEs, AP names
 *   "ble"     per advertiser over N s (max 60): address + type, name, dBm last/max,
 *             tx power, PHYs, legacy/extended, SID, connectable, count, and the raw
 *             advertisement ("adv" hex: appearance, service data, manufacturer data …)
 *   "classic" Bluetooth BR/EDR discovery (~12 s): name, address, class of device, dBm
 *   "p2p"     Wi-Fi Direct peers (~10 s): name, address, primary/secondary device type
 *             (WPS category), capabilities, Miracast info
 *   "cells"   every cell: type, registered, operator codes, area + cell id, channel,
 *             band(s), bandwidth, signal (RSRP/RSRQ/SINR…), timing advance
 * Nothing is transmitted to the devices beyond the standard scan/discovery requests the
 * phone makes anyway. Results go only to the Nix side; permissions asked on first use.
 */
final class RfScan {
    private RfScan() { }

    private static final String[] PERMS = {Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.NEARBY_WIFI_DEVICES};

    static boolean permitted(Context c) {
        for (String p : PERMS) if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    private static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    /**
     * {"op":"blewatch","address":"AA:BB:…","contains":"hex"?,"seconds":N≤300} — build 20, for `rfscan --hunt`:
     * streams one line per advertisement of that address {"t":ms,"dbm":N} plus a tick
     * {"t":ms} every second, until N s pass or the client hangs up. Listen-only, nothing kept.
     */
    static String watch(Context app, JSONObject req, java.io.OutputStream out) throws Exception {
        if (!permitted(app)) throw new IllegalStateException("location + nearby devices not allowed yet — run rfscan once");
        String want = req.optString("address", "").toUpperCase(java.util.Locale.ROOT);
        // contains: hex fragment of the advertisement (beacon id / name) — follows a device
        // whose address rotates
        String contains = req.optString("contains", "").toLowerCase(java.util.Locale.ROOT);
        if (want.isEmpty() && contains.isEmpty()) throw new IllegalArgumentException("address or contains needed");
        int seconds = Math.max(5, Math.min(300, req.optInt("seconds", 120)));
        BluetoothAdapter ba = app.getSystemService(BluetoothManager.class).getAdapter();
        if (ba == null || !ba.isEnabled()) throw new IllegalStateException("Bluetooth is off");
        BluetoothLeScanner sc = ba.getBluetoothLeScanner();
        java.util.concurrent.LinkedBlockingQueue<String> q = new java.util.concurrent.LinkedBlockingQueue<>();
        ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                boolean hit = !want.isEmpty() && want.equals(r.getDevice().getAddress());
                if (!hit && !contains.isEmpty() && r.getScanRecord() != null) {
                    hit = hex(r.getScanRecord().getBytes()).toLowerCase(java.util.Locale.ROOT).contains(contains);
                }
                if (!hit) return;
                try {
                    q.offer(new JSONObject().put("t", System.currentTimeMillis()).put("dbm", r.getRssi()).toString());
                } catch (Exception ignored) { }
            }
        };
        sc.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setLegacy(false).build(), cb);
        int lines = 0;
        try {
            out.write((new JSONObject().put("ok", true).put("address", want).toString() + "\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.flush();
            long end = System.currentTimeMillis() + seconds * 1000L, tick = 0;
            while (System.currentTimeMillis() < end) {
                String line = q.poll(200, TimeUnit.MILLISECONDS);
                long now = System.currentTimeMillis();
                if (line == null && now - tick >= 1000) {
                    line = new JSONObject().put("t", now).toString();
                    tick = now;
                }
                if (line == null) continue;
                out.write((line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));   // throws when the client left
                out.flush();
                lines++;
            }
        } catch (java.io.IOException gone) {
            // client hung up (Ctrl-C): just stop
        } finally {
            sc.stopScan(cb);
        }
        return "blewatch " + lines + " lines";
    }

    static JSONObject run(Context app, JSONObject req) throws Exception {
        if (!permitted(app)) {
            app.startActivity(new Intent(app, StatusActivity.class).putExtra(StatusActivity.ASK_ALL, PERMS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            throw new IllegalStateException("location + nearby devices not allowed yet — answer the dialog on the screen, then run it again");
        }
        int seconds = Math.max(2, Math.min(60, req.optInt("seconds", 10)));
        boolean classic = req.optBoolean("classic", true), p2p = req.optBoolean("p2p", true);
        JSONObject out = new JSONObject().put("ok", true).put("seconds", seconds);

        // ── Wi-Fi scan request (results read at the end) + BLE scan for N s ──
        WifiManager wm = app.getSystemService(WifiManager.class);
        CountDownLatch wifiDone = new CountDownLatch(1);
        BroadcastReceiver wr = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { wifiDone.countDown(); }
        };
        app.registerReceiver(wr, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), Context.RECEIVER_NOT_EXPORTED);
        boolean fresh = wm.isWifiEnabled() && wm.startScan();
        Map<String, JSONObject> ble = new HashMap<>();
        BluetoothAdapter ba = app.getSystemService(BluetoothManager.class).getAdapter();
        boolean btOn = ba != null && ba.isEnabled();
        BluetoothLeScanner sc = btOn ? ba.getBluetoothLeScanner() : null;
        ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                try {
                    synchronized (ble) {
                        BluetoothDevice d = r.getDevice();
                        String a = d.getAddress();
                        JSONObject o = ble.get(a);
                        if (o == null) {
                            o = new JSONObject().put("address", a).put("count", 0).put("max_dbm", -999)
                                    .put("address_type", d.getAddressType());
                            ble.put(a, o);
                        }
                        JSONArray samples = o.optJSONArray("rssi");   // build 20: all samples (median, spread)
                        if (samples == null) { samples = new JSONArray(); o.put("rssi", samples); }
                        if (samples.length() < 200) samples.put(r.getRssi());
                        o.put("count", o.getInt("count") + 1).put("dbm", r.getRssi())
                                .put("max_dbm", Math.max(o.getInt("max_dbm"), r.getRssi()))
                                .put("connectable", r.isConnectable()).put("legacy", r.isLegacy())
                                .put("phy", r.getPrimaryPhy()).put("phy2", r.getSecondaryPhy());
                        if (r.getTxPower() != ScanResult.TX_POWER_NOT_PRESENT) o.put("tx_power", r.getTxPower());
                        if (r.getAdvertisingSid() != ScanResult.SID_NOT_PRESENT) o.put("sid", r.getAdvertisingSid());
                        if (r.getPeriodicAdvertisingInterval() != ScanResult.PERIODIC_INTERVAL_NOT_PRESENT) {
                            o.put("periodic_ms", r.getPeriodicAdvertisingInterval() * 1.25);
                        }
                        ScanRecord rec = r.getScanRecord();
                        if (rec != null) {
                            if (rec.getDeviceName() != null) o.put("name", rec.getDeviceName());
                            // keep the longest advertisement seen (scan responses add data)
                            String adv = hex(rec.getBytes());
                            if (adv.length() > o.optString("adv").length()) o.put("adv", adv);
                        }
                    }
                } catch (Exception ignored) { }
            }
        };
        if (sc != null) {
            sc.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setLegacy(false).build(), cb);   // legacy=false: also extended advertising
        }
        try {
            Thread.sleep(seconds * 1000L);
            if (fresh) wifiDone.await(5, TimeUnit.SECONDS);
        } finally {
            if (sc != null) sc.stopScan(cb);
            app.unregisterReceiver(wr);
        }
        JSONArray wifi = new JSONArray();
        for (android.net.wifi.ScanResult s : wm.getScanResults()) {
            JSONObject o = new JSONObject().put("bssid", s.BSSID)
                    .put("ssid", s.getWifiSsid() == null ? "" : s.getWifiSsid().toString().replaceAll("^\"|\"$", ""))
                    .put("mhz", s.frequency).put("center0", s.centerFreq0).put("center1", s.centerFreq1)
                    .put("width", s.channelWidth).put("dbm", s.level).put("standard", s.getWifiStandard())
                    .put("caps", s.capabilities).put("rtt", s.is80211mcResponder())
                    .put("passpoint", s.isPasspointNetwork())
                    .put("age_s", (android.os.SystemClock.elapsedRealtime() * 1000 - s.timestamp) / 1_000_000);
            if (s.operatorFriendlyName != null) o.put("operator", s.operatorFriendlyName.toString());
            if (s.venueName != null) o.put("venue", s.venueName.toString());
            if (s.getApMldMacAddress() != null) o.put("mld", s.getApMldMacAddress().toString()).put("mlo_link", s.getApMloLinkId());
            JSONArray ies = new JSONArray();
            for (android.net.wifi.ScanResult.InformationElement ie : s.getInformationElements()) {
                java.nio.ByteBuffer bb = ie.getBytes();
                byte[] b = new byte[bb.remaining()];
                bb.duplicate().get(b);
                ies.put(new JSONArray().put(ie.getId()).put(ie.getIdExt()).put(hex(b)));
            }
            o.put("ies", ies);
            wifi.put(o);
        }
        JSONArray bl = new JSONArray();
        synchronized (ble) { for (JSONObject o : ble.values()) bl.put(o); }
        out.put("wifi_fresh", fresh).put("wifi", wifi).put("ble", bl);

        // ── classic Bluetooth discovery (BR/EDR inquiry, ~12 s) ──
        JSONArray cl = new JSONArray();
        if (classic && btOn) {
            Map<String, JSONObject> found = new HashMap<>();
            CountDownLatch done = new CountDownLatch(1);
            BroadcastReceiver br = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(i.getAction())) { done.countDown(); return; }
                    BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                    if (d == null) return;
                    try {
                        JSONObject o = new JSONObject().put("address", d.getAddress())
                                .put("dbm", i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE))
                                .put("type", d.getType());
                        String n = i.getStringExtra(BluetoothDevice.EXTRA_NAME);
                        if (n != null) o.put("name", n);
                        BluetoothClass k = i.getParcelableExtra(BluetoothDevice.EXTRA_CLASS, BluetoothClass.class);
                        if (k != null) o.put("cod", k.hashCode());   // the 24-bit class of device
                        synchronized (found) { found.put(d.getAddress(), o); }
                    } catch (Exception ignored) { }
                }
            };
            IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_FOUND);
            f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            app.registerReceiver(br, f, Context.RECEIVER_EXPORTED);   // sent by the Bluetooth stack
            try {
                if (ba.startDiscovery()) done.await(20, TimeUnit.SECONDS);
            } finally {
                ba.cancelDiscovery();
                app.unregisterReceiver(br);
            }
            synchronized (found) { for (JSONObject o : found.values()) cl.put(o); }
        }
        out.put("classic", cl);

        // ── Wi-Fi Direct peers (~10 s) ──
        JSONArray peers = new JSONArray();
        WifiP2pManager pm = app.getSystemService(WifiP2pManager.class);
        if (p2p && pm != null && wm.isWifiEnabled()) {
            WifiP2pManager.Channel ch = pm.initialize(app, Looper.getMainLooper(), null);
            CountDownLatch started = new CountDownLatch(1);
            pm.discoverPeers(ch, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { started.countDown(); }
                @Override public void onFailure(int reason) { started.countDown(); }
            });
            started.await(3, TimeUnit.SECONDS);
            Thread.sleep(10_000);
            CountDownLatch got = new CountDownLatch(1);
            pm.requestPeers(ch, list -> {
                try {
                    for (WifiP2pDevice d : list.getDeviceList()) {
                        JSONObject o = new JSONObject().put("name", d.deviceName).put("address", d.deviceAddress)
                                .put("primary_type", d.primaryDeviceType).put("secondary_type", String.valueOf(d.secondaryDeviceType))
                                .put("group_owner", d.isGroupOwner()).put("wps_pbc", d.wpsPbcSupported())
                                .put("wps_display", d.wpsDisplaySupported()).put("wps_keypad", d.wpsKeypadSupported());
                        if (d.getWfdInfo() != null) o.put("miracast", d.getWfdInfo().toString());
                        peers.put(o);
                    }
                } catch (Exception ignored) { }
                got.countDown();
            });
            got.await(3, TimeUnit.SECONDS);
            pm.stopPeerDiscovery(ch, null);
            ch.close();
        }
        out.put("p2p", peers);

        // ── cells ──
        JSONArray cells = new JSONArray();
        List<CellInfo> ci = app.getSystemService(TelephonyManager.class).getAllCellInfo();
        if (ci != null) {
            for (CellInfo c : ci) {
                CellSignalStrength ss = c.getCellSignalStrength();
                CellIdentity id = c.getCellIdentity();
                JSONObject o = new JSONObject().put("registered", c.isRegistered())
                        .put("dbm", ss.getDbm()).put("level", ss.getLevel());
                if (c instanceof CellInfoLte) {
                    CellIdentityLte l = (CellIdentityLte) id;
                    CellSignalStrengthLte s = ((CellInfoLte) c).getCellSignalStrength();
                    o.put("type", "LTE").put("mcc", l.getMccString()).put("mnc", l.getMncString())
                            .put("tac", l.getTac()).put("ci", l.getCi()).put("pci", l.getPci())
                            .put("earfcn", l.getEarfcn()).put("bands", new JSONArray(l.getBands()))
                            .put("bandwidth_khz", l.getBandwidth())
                            .put("rsrp", s.getRsrp()).put("rsrq", s.getRsrq()).put("rssnr", s.getRssnr())
                            .put("cqi", s.getCqi()).put("ta", s.getTimingAdvance());
                } else if (c instanceof CellInfoNr) {
                    CellIdentityNr n = (CellIdentityNr) id;
                    CellSignalStrengthNr s = (CellSignalStrengthNr) ((CellInfoNr) c).getCellSignalStrength();
                    o.put("type", "NR").put("mcc", n.getMccString()).put("mnc", n.getMncString())
                            .put("tac", n.getTac()).put("nci", n.getNci()).put("pci", n.getPci())
                            .put("nrarfcn", n.getNrarfcn()).put("bands", new JSONArray(n.getBands()))
                            .put("ss_rsrp", s.getSsRsrp()).put("ss_rsrq", s.getSsRsrq()).put("ss_sinr", s.getSsSinr())
                            .put("ta", s.getTimingAdvanceMicros());
                } else if (c instanceof CellInfoWcdma) {
                    CellIdentityWcdma w = (CellIdentityWcdma) id;
                    o.put("type", "WCDMA").put("mcc", w.getMccString()).put("mnc", w.getMncString())
                            .put("lac", w.getLac()).put("cid", w.getCid()).put("psc", w.getPsc()).put("uarfcn", w.getUarfcn());
                } else if (c instanceof CellInfoGsm) {
                    CellIdentityGsm g = (CellIdentityGsm) id;
                    o.put("type", "GSM").put("mcc", g.getMccString()).put("mnc", g.getMncString())
                            .put("lac", g.getLac()).put("cid", g.getCid()).put("arfcn", g.getArfcn()).put("bsic", g.getBsic());
                } else {
                    o.put("type", c.getClass().getSimpleName().replace("CellInfo", ""));
                }
                CharSequence op = id.getOperatorAlphaShort();
                if (op != null) o.put("operator", op.toString());
                cells.put(o);
            }
        }
        return out.put("cells", cells);
    }
}
