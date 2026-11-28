package lineage.rango.nixbridge;

import android.app.Activity;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.IsoDep;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

/**
 * "Hold the YubiKey to the back of the phone" — Android reads NFC only for an app in the
 * foreground, so Nfc.session opens this screen; it hands the first ISO-DEP tag (a
 * YubiKey) to the waiting session and closes when the session ends.
 */
public class NfcActivity extends Activity implements NfcAdapter.ReaderCallback {
    static final String EXTRA_ID = "id";

    private Nfc.Session s;
    private TextView text;
    private NfcAdapter nfc;
    private volatile Tag key;   // the YubiKey of this session (for ignore() at the end)

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        s = Nfc.get(String.valueOf(getIntent().getStringExtra(EXTRA_ID)));
        if (s == null || s.over) { finish(); return; }
        // At the end, tell Android to leave this tag alone until it has left the field:
        // otherwise a key still lying on the phone is re-read the moment reader mode
        // stops, as a plain NFC tag — the YubiKey's OTP link opened in the browser
        // (build 17 test, 2026-11-26).
        s.close = () -> runOnUiThread(() -> {
            Tag t = key;
            if (t != null && nfc != null) {
                try { nfc.ignore(t, 1500, null, null); } catch (RuntimeException ignored) { }
            }
            finish();
        });
        nfc = NfcAdapter.getDefaultAdapter(this);
        text = new TextView(this);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        text.setPadding(pad, pad, pad, pad);
        text.setGravity(Gravity.CENTER);
        text.setTextSize(20);
        text.setText(nfc == null ? "This phone has no NFC"
                : !nfc.isEnabled() ? "NFC is off — turn it on in Settings, then try again"
                : "Hold the YubiKey to the back of the phone\n\n(for Nix-on-Droid: decrypt with the YubiKey)");
        setContentView(text);
        if (nfc == null || !nfc.isEnabled()) s.tag.countDown();   // fail the session at once
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (nfc != null && nfc.isEnabled() && s != null && !s.over) {
            nfc.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B
                    | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null);
        }
    }

    @Override
    protected void onPause() {
        // reader mode ends with the foreground; the session keeps its connection until done
        if (nfc != null) nfc.disableReaderMode(this);
        super.onPause();
    }

    @Override
    public void onTagDiscovered(Tag tag) {
        IsoDep iso = IsoDep.get(tag);
        if (iso == null || s == null || s.iso != null) return;
        try {
            iso.connect();
            iso.setTimeout(5000);
            s.iso = iso;
            key = tag;
            runOnUiThread(() -> text.setText("YubiKey connected — keep it there…"));
        } catch (java.io.IOException e) {
            return;   // moved away: wait for the next tap
        }
        s.tag.countDown();
    }

    @Override
    protected void onDestroy() {
        if (s != null) s.tag.countDown();   // closed before a tap: the session gives up
        super.onDestroy();
    }
}
