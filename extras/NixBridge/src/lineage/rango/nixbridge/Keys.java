package lineage.rango.nixbridge;

import android.content.Context;
import android.content.Intent;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;
import android.util.Base64;

import org.json.JSONObject;

import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Keys inside the phone's security chip (Titan M2 = Keystore StrongBox) for the Nix
 * environment (design notes: hardware-backed keys, part 4a):
 *   {"op":"key_create","alias":A}   P-256 signing key, generated in StrongBox, usable only
 *                                   after a fingerprint (or the device PIN) for EVERY
 *                                   signature; invalidated if a new fingerprint is
 *                                   enrolled. Refuses if A exists. → "pub" (X.509 DER, b64)
 *   {"op":"key_pub","alias":A}      → "pub", "strongbox"
 *   {"op":"key_sign","alias":A,"data":b64,"purpose":"…"}
 *                                   opens ConfirmActivity ("Sign in to the build host with the phone
 *                                   key?" + fingerprint); → "sig" (DER ECDSA, SHA-256) or
 *                                   an error ("declined", "timed out")
 * Aliases are kept apart from anything else in our keystore by the "nix-" prefix.
 * The private key never leaves the chip; a background process can't approve the prompt.
 */
final class Keys {
    private Keys() { }

    private static final String STORE = "AndroidKeyStore";
    private static final int MAX_DATA = 64 * 1024;
    private static final long WAIT_S = 45;

    /** A signature waiting for the user (ConfirmActivity fills in sig / error). */
    static final class Pending {
        final Signature sig;
        final byte[] data;
        final String purpose;
        final CountDownLatch done = new CountDownLatch(1);
        volatile byte[] result;
        volatile String error;
        Pending(Signature sig, byte[] data, String purpose) {
            this.sig = sig;
            this.data = data;
            this.purpose = purpose;
        }
    }

    private static final Map<String, Pending> pending = new HashMap<>();

    static Pending take(String id) {
        synchronized (pending) { return pending.remove(id); }
    }

    private static String alias(JSONObject req) {
        String a = req.optString("alias", "");
        if (!a.matches("[a-z0-9_-]{1,32}")) throw new IllegalArgumentException("alias: 1–32 of a-z 0-9 _ -");
        return "nix-" + a;
    }

    private static KeyStore store() throws Exception {
        KeyStore ks = KeyStore.getInstance(STORE);
        ks.load(null);
        return ks;
    }

    private static String pub(Certificate c) {
        return Base64.encodeToString(c.getPublicKey().getEncoded(), Base64.NO_WRAP);
    }

    static JSONObject create(JSONObject req) throws Exception {
        String a = alias(req);
        if (store().containsAlias(a)) throw new IllegalStateException("key exists: " + a.substring(4) + " (not replaced)");
        KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE);
        g.initialize(new KeyGenParameterSpec.Builder(a, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setIsStrongBoxBacked(true)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0,   // 0 = every single use
                        KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .setInvalidatedByBiometricEnrollment(true)
                .build());
        try {
            g.generateKeyPair();
        } catch (StrongBoxUnavailableException e) {
            throw new IllegalStateException("no StrongBox (security chip) on this device — not created");
        }
        return new JSONObject().put("ok", true).put("pub", pub(store().getCertificate(a))).put("strongbox", true);
    }

    static JSONObject publicKey(JSONObject req) throws Exception {
        String a = alias(req);
        Certificate c = store().getCertificate(a);
        if (c == null) throw new IllegalStateException("no key " + a.substring(4));
        return new JSONObject().put("ok", true).put("pub", pub(c));
    }

    static JSONObject sign(Context app, JSONObject req) throws Exception {
        String a = alias(req);
        byte[] data = Base64.decode(req.getString("data"), Base64.DEFAULT);
        if (data.length == 0 || data.length > MAX_DATA) throw new IllegalArgumentException("data: 1 byte – 64 KB");
        String purpose = req.optString("purpose", "").replaceAll("\\p{Cntrl}", " ").trim();
        if (purpose.length() > 80) purpose = purpose.substring(0, 80);
        PrivateKey k = (PrivateKey) store().getKey(a, null);
        if (k == null) throw new IllegalStateException("no key " + a.substring(4));
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(k);   // usable only through the BiometricPrompt in ConfirmActivity
        Pending p = new Pending(s, data, purpose);
        String id = Inbox.newToken();
        synchronized (pending) { pending.put(id, p); }
        try {
            app.startActivity(new Intent(app, ConfirmActivity.class)
                    .putExtra(ConfirmActivity.EXTRA_ID, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_HISTORY));
            if (!p.done.await(WAIT_S, TimeUnit.SECONDS)) throw new IllegalStateException("timed out (no answer on the phone)");
        } finally {
            synchronized (pending) { pending.remove(id); }
        }
        if (p.error != null) throw new IllegalStateException(p.error);
        return new JSONObject().put("ok", true).put("sig", Base64.encodeToString(p.result, Base64.NO_WRAP));
    }
}
