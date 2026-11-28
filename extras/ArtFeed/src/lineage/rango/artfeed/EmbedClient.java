package lineage.rango.artfeed;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Embeddings from the NPU model that Nix-on-Droid keeps loaded (a small tpu-embed server
 * on LiteRT-LM's embedding engine): EmbeddingGemma 2 text+vision on the Tensor G5, text and
 * images in one 768-dim space, normalized (cosine = dot product).
 * Abstract Unix socket @lineage.rango.tpu-embed; our sepolicy (patches/system/sepolicy
 * 0003) lets priv_app connect to nix_app, and the server accepts only priv_app peers
 * besides itself. Requests: "T <text>\n", "B <n>\n" + n bytes of an encoded image;
 * answer per request: little-endian uint32 dimension (0 = failed) + that many floats.
 * Not running (exited after 10 idle minutes, or still loading, ~1 s) → IOException;
 * NixStarter starts it.
 */
final class EmbedClient {
    static final String SOCKET = "lineage.rango.tpu-embed";
    private static final int TIMEOUT_MS = 30_000;

    private EmbedClient() { }

    private static LocalSocket open() throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(TIMEOUT_MS);
            return s;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    /** True if the server answers right now (cheap: connect + close). */
    static boolean available() {
        try (LocalSocket s = open()) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** One vector per text (null where the server couldn't embed it). */
    static List<float[]> texts(List<String> texts) throws IOException {
        try (LocalSocket s = open()) {
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            for (String t : texts) {
                String line = "T " + t.replace('\n', ' ').replace('\r', ' ') + "\n";
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
            s.shutdownOutput();
            DataInputStream in = new DataInputStream(s.getInputStream());
            List<float[]> res = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i++) res.add(readVector(in));
            return res;
        }
    }

    static float[] text(String t) throws IOException {
        return texts(java.util.Collections.singletonList(t)).get(0);
    }

    static float[] image(byte[] encoded) throws IOException {
        try (LocalSocket s = open()) {
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            out.write(("B " + encoded.length + "\n").getBytes(StandardCharsets.US_ASCII));
            out.write(encoded);
            out.flush();
            s.shutdownOutput();
            return readVector(new DataInputStream(s.getInputStream()));
        }
    }

    private static float[] readVector(DataInputStream in) throws IOException {
        byte[] h = new byte[4];
        in.readFully(h);
        int dim = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (dim <= 0) return null;
        if (dim > 4096) throw new IOException("bad dimension " + dim);
        byte[] b = new byte[dim * 4];
        in.readFully(b);
        float[] v = new float[dim];
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(v);
        return v;
    }

    static float dot(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        float s = 0;
        for (int i = 0; i < n; i++) s += a[i] * b[i];
        return s;
    }
}
