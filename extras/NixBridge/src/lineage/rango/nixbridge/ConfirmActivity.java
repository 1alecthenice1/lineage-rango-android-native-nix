package lineage.rango.nixbridge;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Bundle;
import android.os.CancellationSignal;

/**
 * The confirmation for a hardware-key signature (Keys.sign): Android's own fingerprint
 * dialog, bound to the one Signature object (CryptoObject) — the chip signs only after
 * the user authenticates, and only this request. Dialog-themed, no history; the text
 * says what the Nix side asked for ("Sign in to the build host with the phone key?"), which the
 * user should match against what they just did.
 */
public class ConfirmActivity extends Activity {
    static final String EXTRA_ID = "id";

    private Keys.Pending p;
    private final CancellationSignal cancel = new CancellationSignal();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        p = Keys.take(String.valueOf(getIntent().getStringExtra(EXTRA_ID)));
        if (p == null) { finish(); return; }
        String what = p.purpose.isEmpty() ? "a request from Nix-on-Droid" : p.purpose;
        new BiometricPrompt.Builder(this)
                .setTitle("Use the phone key?")
                .setSubtitle(what)
                .setDescription("Nix-on-Droid asks to sign with the key in the security chip. "
                        + "Approve only if you just started this.")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                        | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build()
                .authenticate(new BiometricPrompt.CryptoObject(p.sig), cancel, getMainExecutor(),
                        new BiometricPrompt.AuthenticationCallback() {
                            @Override
                            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                                try {
                                    p.sig.update(p.data);
                                    p.result = p.sig.sign();
                                } catch (Exception e) {
                                    p.error = "signing failed: " + e.getMessage();
                                }
                                finishWith();
                            }

                            @Override
                            public void onAuthenticationError(int code, CharSequence msg) {
                                p.error = "declined (" + msg + ")";
                                finishWith();
                            }
                        });
    }

    private void finishWith() {
        p.done.countDown();
        finish();
    }

    @Override
    protected void onDestroy() {
        if (p != null && p.done.getCount() > 0) {
            cancel.cancel();
            p.error = "declined (closed)";
            p.done.countDown();
        }
        super.onDestroy();
    }
}
