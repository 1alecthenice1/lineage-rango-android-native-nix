package lineage.rango.nixbridge;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.LocalSocket;
import android.os.ParcelFileDescriptor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileDescriptor;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * USB devices for Nix programs. Android lets only apps open /dev/bus/usb, after the user
 * allows it in a system dialog; we do that and pass the open file descriptor over the
 * socket (SCM_RIGHTS), so a Nix program can use it through libusb_wrap_sys_device —
 * the same way Termux's termux-usb works.
 *   {"op":"usb_list"}                     → devices (name, vid:pid, maker, product, allowed)
 *   {"op":"usb_open","device":"…"}        → the reply line carries the fd; device = its name
 *                                           (/dev/bus/usb/…) or vid:pid in hex
 * The permission dialog appears on the first open of a device (60 s to answer); Android
 * remembers "allow" only while the device stays plugged in.
 */
final class Usb {
    private Usb() { }

    private static final String GRANT = "lineage.rango.nixbridge.USB_PERMISSION";

    private static String hex(int v) { return String.format(Locale.ROOT, "%04x", v); }

    static JSONObject list(Context app) throws Exception {
        UsbManager um = app.getSystemService(UsbManager.class);
        JSONArray a = new JSONArray();
        for (UsbDevice d : um.getDeviceList().values()) {
            a.put(new JSONObject().put("name", d.getDeviceName())
                    .put("id", hex(d.getVendorId()) + ":" + hex(d.getProductId()))
                    .put("maker", String.valueOf(d.getManufacturerName()))
                    .put("product", String.valueOf(d.getProductName()))
                    .put("class", d.getDeviceClass())
                    .put("allowed", um.hasPermission(d)));
        }
        return new JSONObject().put("ok", true).put("devices", a);
    }

    private static UsbDevice find(UsbManager um, String want) {
        for (UsbDevice d : um.getDeviceList().values()) {
            if (d.getDeviceName().equals(want)
                    || (hex(d.getVendorId()) + ":" + hex(d.getProductId())).equalsIgnoreCase(want)) {
                return d;
            }
        }
        return null;
    }

    /** Asks the user (system dialog) unless already allowed; true if allowed. */
    private static boolean permission(Context app, UsbManager um, UsbDevice d) throws Exception {
        if (um.hasPermission(d)) return true;
        CountDownLatch answered = new CountDownLatch(1);
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { answered.countDown(); }
        };
        app.registerReceiver(r, new IntentFilter(GRANT), Context.RECEIVER_NOT_EXPORTED);
        try {
            // MUTABLE: the system adds the device + the answer to this intent
            um.requestPermission(d, PendingIntent.getBroadcast(app, 0,
                    new Intent(GRANT).setPackage(app.getPackageName()), PendingIntent.FLAG_MUTABLE));
            answered.await(60, TimeUnit.SECONDS);
        } finally {
            app.unregisterReceiver(r);
        }
        return um.hasPermission(d);
    }

    /** Writes the reply line with the device's fd attached. Returns a note for the log. */
    static String open(Context app, JSONObject req, LocalSocket s, OutputStream out) throws Exception {
        UsbManager um = app.getSystemService(UsbManager.class);
        String want = req.getString("device");
        UsbDevice d = find(um, want);
        if (d == null) throw new IllegalArgumentException("no such USB device: " + want);
        if (!permission(app, um, d)) throw new SecurityException("USB access not allowed for " + want);
        UsbDeviceConnection c = um.openDevice(d);
        if (c == null) throw new IllegalStateException("could not open " + want);
        try (ParcelFileDescriptor dup = ParcelFileDescriptor.fromFd(c.getFileDescriptor())) {
            s.setFileDescriptorsForSend(new FileDescriptor[] {dup.getFileDescriptor()});
            out.write((new JSONObject().put("ok", true).put("name", d.getDeviceName())
                    .put("id", hex(d.getVendorId()) + ":" + hex(d.getProductId()))
                    .toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            s.setFileDescriptorsForSend(null);
        } finally {
            c.close();   // the client holds its own copy of the descriptor
        }
        return d.getDeviceName();
    }
}
