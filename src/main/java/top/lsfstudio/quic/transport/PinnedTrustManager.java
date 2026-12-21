package top.lsfstudio.quic.transport;

import javax.net.ssl.X509TrustManager;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Trust manager that only trusts a leaf certificate pinned by SHA-256.
 *
 * <p>Since Phase 4E the trust decision is delegated to an immutable
 * {@link PinRotationPolicy}: the current pin is always accepted for a matching leaf and an
 * optional previous pin is accepted only strictly before its configured expiry. A
 * fingerprint that only matches an expired previous pin is rejected with
 * {@link SecurityFailureReason#PREVIOUS_PIN_EXPIRED}; any other unknown fingerprint is
 * rejected with {@link SecurityFailureReason#PIN_MISMATCH}. Both are security failures
 * and never allow a TCP fallback. A matching certificate must still pass X.509
 * {@code checkValidity()}, so an expired leaf is rejected even through an active pin.</p>
 *
 * <p>It intentionally performs no PKIX chain building and no hostname check: hostname
 * verification is still performed by Kwik/agent15 after this manager returns, unless
 * the caller explicitly disabled it. This class never falls back to the JVM trust store.
 * No network input can add or extend a pin: the policy comes only from local
 * configuration.</p>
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

    private final PinRotationPolicy policy;
    private final Clock clock;
    private final AtomicReference<Rejection> lastRejection = new AtomicReference<>();

    /** Legacy single-pin trust manager: a current-only policy and the system UTC clock. */
    public PinnedTrustManager(CertificatePin pin) {
        this(PinRotationPolicy.currentOnly(pin));
    }

    /** Creates a rotating trust manager using the system UTC clock. */
    public PinnedTrustManager(PinRotationPolicy policy) {
        this(policy, Clock.systemUTC());
    }

    /** Creates a rotating trust manager with an explicit clock (used for deterministic expiry checks). */
    public PinnedTrustManager(PinRotationPolicy policy, Clock clock) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The current pin of the policy (compatible with the single-pin API). */
    public CertificatePin pin() {
        return policy.currentPin();
    }

    /** The complete current-plus-optional-previous policy evaluated by this manager. */
    public PinRotationPolicy policy() {
        return policy;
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

        Instant now = clock.instant();
        PinRotationPolicy.Match match = policy.match(actual, now);
        String actualHex = HexFormat.of().formatHex(actual);
        if (match.kind() == PinRotationPolicy.MatchKind.PREVIOUS_EXPIRED) {
            throw reject(SecurityFailureReason.PREVIOUS_PIN_EXPIRED,
                    "previous certificate pin " + match.pin().hex() + " expired at "
                            + policy.previousValidUntil().orElseThrow() + " (checked at " + now
                            + "): presented certificate matches only the expired previous pin, SHA-256 "
                            + actualHex, null);
        }
        if (!match.accepted()) {
            String previousText = policy.previousPin()
                    .map(previous -> ", or previous " + previous.hex() + " accepted only before "
                            + policy.previousValidUntil().orElseThrow())
                    .orElse("");
            throw reject(SecurityFailureReason.PIN_MISMATCH,
                    "server certificate SHA-256 fingerprint mismatch: expected current "
                            + policy.currentPin().hex() + previousText + " but got " + actualHex
                            + ". If the server certificate was legitimately rotated, add the new pin to "
                            + "client.trusted_server_pins through a trusted out-of-band channel; a pin is never "
                            + "learned from this connection.", null);
        }
        // CURRENT or an active PREVIOUS: the leaf must still be inside its X.509 validity window.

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
