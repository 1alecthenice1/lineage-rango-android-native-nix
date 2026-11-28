package org.conscrypt;

/**
 * Stand-in for Conscrypt's provider, for signing natively on ARM (steps/sign-native.sh).
 * signapk.jar's ONLY use of Conscrypt is Security.insertProviderAt(new OpenSSLProvider(), 1)
 * — a speed-up — and Conscrypt's JNI library exists only for x86 (no ARM build on Maven).
 * This empty provider takes its place on the classpath, so the JDK's own providers
 * (+ the BouncyCastle signapk adds) do the work. RSA PKCS#1 v1.5 and SHA-256 are
 * deterministic: APK (v3) and whole-file (-w) signatures came out byte-identical to the
 * production path (x86 JVM + Conscrypt in the signing container), 2026-11-25.
 */
public final class OpenSSLProvider extends java.security.Provider {
    public OpenSSLProvider() {
        super("ConscryptStandIn", "1.0", "empty stand-in; JDK providers do the work");
    }
}
