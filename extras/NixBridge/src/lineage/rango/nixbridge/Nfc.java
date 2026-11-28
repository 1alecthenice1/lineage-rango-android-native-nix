package lineage.rango.nixbridge;

import android.content.Context;
import android.content.Intent;
import android.nfc.tech.IsoDep;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * {"op":"nfc_session"} — the YubiKey's PIV application over NFC for the Nix environment
 * (docs/phone-hardware-keys.md, part 4b: age/sops decryption with the YubiKey).
 * Opens NfcActivity ("Hold the YubiKey to the back of the phone"); once a key is held
 * there the reply is {"ok":true}, then each request line {"apdu":"<hex>"} is answered
 * with {"ok":true,"resp":"<hex incl. SW>"} or {"ok":false,"error":"…"}, until the client
 * closes (or 60 s pass without a command, or the key is taken away).
 *
 * Only a short allowlist of PIV commands passes — enough to read the serial and slot
 * certificates, verify the PIN and do one ECDH in a RETIRED slot (82–95):
 *   SELECT the PIV application (A0 00 00 03 08) only · VERIFY (20) · GENERAL
 *   AUTHENTICATE (87) alg 11 (P-256) in slots 82–95 · GET DATA (CB) of the retired
 *   slots' certificate objects 5FC10D–5FC120 · GET RESPONSE (C0) · GET SERIAL (F8) ·
 *   GET VERSION (FD).
 * So nothing here can touch slot 9c (the Secure Boot keys), generate or import keys,
 * change the PIN/PUK, read the management key, reset PIV, or reach the YubiKey's
 * other applications (FIDO2, OATH, OpenPGP, management).
 */
final class Nfc {
    private Nfc() { }

    private static final byte[] PIV_AID = {(byte) 0xA0, 0x00, 0x00, 0x03, 0x08};
    private static final long WAIT_TAG_S = 60;
    private static final int IDLE_MS = 60_000;

    static final class Session {
        final CountDownLatch tag = new CountDownLatch(1);
        volatile IsoDep iso;
        volatile boolean over;
        volatile Runnable close = () -> { };
    }

    private static final Map<String, Session> sessions = new HashMap<>();

    static Session get(String id) {
        synchronized (sessions) { return sessions.get(id); }
    }

    /** null if allowed, else why not. */
    static String blocked(byte[] a) {
        if (a.length < 4) return "APDU too short";
        int cla = a[0] & 0xff, ins = a[1] & 0xff, p1 = a[2] & 0xff, p2 = a[3] & 0xff;
        if (cla != 0x00) return "only CLA 00";
        switch (ins) {
            case 0xA4: {   // SELECT: by AID, PIV only
                if (p1 != 0x04 || a.length < 5 + PIV_AID.length) return "SELECT: PIV application only";
                for (int i = 0; i < PIV_AID.length; i++) if (a[5 + i] != PIV_AID[i]) return "SELECT: PIV application only";
                return null;
            }
            case 0x20:     // VERIFY (PIN, key reference 80)
                return p1 == 0x00 && p2 == 0x80 ? null : "VERIFY: PIN only";
            case 0x87:     // GENERAL AUTHENTICATE: P-256 in a retired slot
                return p1 == 0x11 && p2 >= 0x82 && p2 <= 0x95 ? null : "GENERAL AUTHENTICATE: P-256 in slots 82–95 only";
            case 0xCB: {   // GET DATA: 5C 03 5F C1 xx with xx = 0D..20 (retired slot certificates)
                if (p1 != 0x3F || p2 != 0xFF || a.length < 10) return "GET DATA: certificates of slots 82–95 only";
                int t = a[7] & 0xff, u = a[8] & 0xff, v = a[9] & 0xff;
                boolean ok = (a[5] & 0xff) == 0x5C && (a[6] & 0xff) == 0x03 && t == 0x5F && u == 0xC1
                        && v >= 0x0D && v <= 0x20;
                return ok ? null : "GET DATA: certificates of slots 82–95 only";
            }
            case 0xC0: case 0xF8: case 0xFD:   // GET RESPONSE, GET SERIAL, GET VERSION
                return null;
            default:
                return String.format("INS %02X not allowed", ins);
        }
    }

    private static byte[] hex(String s) {
        if (s.length() % 2 != 0 || !s.matches("[0-9a-fA-F]*")) throw new IllegalArgumentException("apdu: hex");
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    /** Streams the session; the reply lines are written here. Returns a note for the log. */
    static String session(Context app, android.net.LocalSocket sock, InputStream in, OutputStream out) throws Exception {
        Session s = new Session();
        String id = Inbox.newToken();
        synchronized (sessions) { sessions.put(id, s); }
        int n = 0;
        try {
            app.startActivity(new Intent(app, NfcActivity.class).putExtra(NfcActivity.EXTRA_ID, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_HISTORY));
            if (!s.tag.await(WAIT_TAG_S, TimeUnit.SECONDS) || s.iso == null) {
                throw new IllegalStateException("no YubiKey held to the phone within " + WAIT_TAG_S + " s");
            }
            IsoDep iso = s.iso;
            out.write("{\"ok\":true}\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            sock.setSoTimeout(IDLE_MS);
            String line;
            while ((line = Server.readLine(in)) != null) {
                JSONObject r;
                try {
                    byte[] apdu = hex(new JSONObject(line).getString("apdu"));
                    String why = blocked(apdu);
                    if (why != null) {
                        r = new JSONObject().put("ok", false).put("error", "blocked: " + why);
                    } else {
                        r = new JSONObject().put("ok", true).put("resp", hex(iso.transceive(apdu)));
                        n++;
                    }
                } catch (IOException e) {
                    r = new JSONObject().put("ok", false).put("error", "YubiKey lost (" + e.getMessage() + ")");
                    out.write((r + "\n").getBytes(StandardCharsets.UTF_8));
                    break;
                } catch (Exception e) {
                    r = new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage()));
                }
                out.write((r + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            return n + " APDU(s)";
        } finally {
            s.over = true;
            try { if (s.iso != null) s.iso.close(); } catch (IOException ignored) { }
            s.close.run();
            synchronized (sessions) { sessions.remove(id); }
        }
    }
}
