package top.lsfstudio.quic.transport;

import javax.net.ssl.X509TrustManager;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Trust manager that only trusts the exact leaf certificate pinned by SHA-256.
 *
 * <p>It intentionally performs no PKIX chain building and no hostname check: hostname
 * verification is still performed by Kwik/agent15 after this manager returns, unless
 * the caller explicitly disabled it. This class never falls back to the JVM trust store.</p>
 *
 * <p>Every rejection stores a machine-readable {@link Rejection} that can be inspected
 * after Kwik wraps the {@link CertificateException} into an alert, allowing the
 * transport to distinguish a security failure from an ordinary connection failure.</p>
 */
public final class PinnedTrustManager implements X509TrustManager {

    /** Last rejection observed by this manager, if any. */
    public record Rejection(SecurityFailureReason reason, String detail) {
        public Rejection {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(detail, "detail");
        }
    }

    private final CertificatePin pin;
    private final AtomicReference<Rejection> lastRejection = new AtomicReference<>();

    public PinnedTrustManager(CertificatePin pin) {
        this.pin = Objects.requireNonNull(pin, "pin");
    }

    public CertificatePin pin() {
        return pin;
    }

    /** Returns the last rejection, or {@code null} if the latest check passed (or none ran). */
    public Rejection lastRejection() {
        return lastRejection.get();
    }

    /** True when the latest certificate check rejected the server certificate. */
    public boolean rejected() {
        return lastRejection.get() != null;
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        // authType is intentionally ignored. agent15 4.0 always passes "RSA", even for ECDSA certificates.
        lastRejection.set(null);
        if (chain == null || chain.length == 0 || chain[0] == null) {
            throw reject(SecurityFailureReason.NO_SERVER_CERTIFICATE,
                    "server did not present a certificate", null);
        }

        X509Certificate leaf = chain[0];
        byte[] actual;
        try {
            actual = MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded());
        } catch (NoSuchAlgorithmException e) {
            throw reject(SecurityFailureReason.CERTIFICATE_INVALID,
                    "SHA-256 is not available", e);
        } catch (CertificateEncodingException e) {
            throw reject(SecurityFailureReason.CERTIFICATE_INVALID,
                    "cannot encode the server certificate", e);
        }

        byte[] expected = pin.sha256();
        if (!MessageDigest.isEqual(expected, actual)) {
            throw reject(SecurityFailureReason.PIN_MISMATCH,
                    "server certificate SHA-256 fingerprint mismatch: expected " + pin.hex()
                            + " but got " + HexFormat.of().formatHex(actual), null);
        }

        try {
            leaf.checkValidity();
        } catch (CertificateExpiredException e) {
            throw reject(SecurityFailureReason.CERTIFICATE_EXPIRED,
                    "pinned server certificate expired at " + leaf.getNotAfter(), e);
        } catch (CertificateNotYetValidException e) {
            throw reject(SecurityFailureReason.CERTIFICATE_NOT_YET_VALID,
                    "pinned server certificate is not valid before " + leaf.getNotBefore(), e);
        }

        // Success: lastRejection remains null. The caller (agent15) still verifies the hostname.
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        // This manager is only installed on the client side; client certificates are not supported.
        throw new CertificateException("Client certificates are not accepted by this pinned trust manager");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }

    private CertificateException reject(SecurityFailureReason reason, String detail, Throwable cause) {
        lastRejection.set(new Rejection(reason, detail));
        return new CertificateException(detail, cause);
    }
}
