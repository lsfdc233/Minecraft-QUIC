package top.lsfstudio.quic.transport;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Client-side leaf-certificate trust policy for one server endpoint.
 *
 * <p>It contains exactly one current pin and optionally one previous pin with a
 * mandatory absolute expiry. The previous pin exists only to bridge a planned
 * certificate rotation: it is accepted strictly before its expiry and rejected
 * afterwards, even if the old certificate itself is still inside its X.509
 * validity window. The current pin never expires on its own (the leaf certificate's
 * own {@code checkValidity()} is still enforced by {@link PinnedTrustManager}).</p>
 *
 * <p>This class is pure and immutable. It has no method that learns, adds or
 * extends a pin from network input: only the local configuration resolver
 * ({@link ServerPinResolver}) and explicit programmatic construction can create a
 * policy.</p>
 */
public final class PinRotationPolicy {

    /** Result of comparing one presented certificate fingerprint with the policy. */
    public enum MatchKind {
        /** The fingerprint matched the current pin. */
        CURRENT,
        /** The fingerprint matched the previous pin and its bounded window is still open. */
        PREVIOUS,
        /** The fingerprint matched the previous pin, but its bounded window has ended. */
        PREVIOUS_EXPIRED,
        /** The fingerprint matched neither pin. */
        NONE
    }

    /** Match outcome and the exact configured pin that it matched (null for {@link MatchKind#NONE}). */
    public record Match(MatchKind kind, CertificatePin pin) {
        public Match {
            Objects.requireNonNull(kind, "kind");
            if ((kind == MatchKind.NONE) != (pin == null)) {
                throw new IllegalArgumentException("A matched pin is present exactly when the match is not NONE");
            }
        }

        /** True for a fingerprint accepted at the match instant (current or active previous). */
        public boolean accepted() {
            return kind == MatchKind.CURRENT || kind == MatchKind.PREVIOUS;
        }
    }

    private final CertificatePin current;
    private final CertificatePin previous;
    private final Instant previousValidUntil;

    private PinRotationPolicy(CertificatePin current, CertificatePin previous, Instant previousValidUntil) {
        this.current = Objects.requireNonNull(current, "current");
        this.previous = previous;
        this.previousValidUntil = previousValidUntil;
    }

    /** Legacy single-pin policy: only the current pin is accepted. */
    public static PinRotationPolicy currentOnly(CertificatePin current) {
        return new PinRotationPolicy(Objects.requireNonNull(current, "current"), null, null);
    }

    /**
     * Builds a two-pin rotation policy: {@code current} is trusted without a rotation
     * deadline, {@code previous} only while {@code now} is strictly before
     * {@code previousValidUntil}. The two fingerprints must differ, because an identical
     * previous pin could never expire: the current match always wins.
     */
    public static PinRotationPolicy of(CertificatePin current, CertificatePin previous, Instant previousValidUntil) {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(previousValidUntil, "previousValidUntil");
        if (MessageDigest.isEqual(current.sha256(), previous.sha256())) {
            throw new IllegalArgumentException("The previous pin must differ from the current pin; a repeated fingerprint would never expire");
        }
        return new PinRotationPolicy(current, previous, previousValidUntil);
    }

    /** The primary pin (always present). */
    public CertificatePin currentPin() {
        return current;
    }

    /** The optional retiring pin accepted only until its expiry. */
    public Optional<CertificatePin> previousPin() {
        return Optional.ofNullable(previous);
    }

    /** The previous pin's exclusive expiry, or empty when no rotation is configured. */
    public Optional<Instant> previousValidUntil() {
        return Optional.ofNullable(previousValidUntil);
    }

    /** True when a previous pin exists and is still accepted at {@code now}. */
    public boolean isPreviousActiveAt(Instant now) {
        Objects.requireNonNull(now, "now");
        return previous != null && now.isBefore(previousValidUntil);
    }

    /**
     * Whether every pin in this policy may be used for the given target. Bound pins
     * require an exact host (case-insensitive) and port match; endpoint-independent
     * pins apply to every target. A policy with one pin bound to another endpoint is
     * rejected as a whole rather than silently dropping that pin.
     */
    public boolean appliesTo(String host, int port) {
        if (!current.appliesTo(host, port)) {
            return false;
        }
        return previous == null || previous.appliesTo(host, port);
    }

    /**
     * Returns an equivalent policy whose pins are endpoint-independent, used after the
     * logical host:port has been validated and resolved to the physical dial target.
     * The previous pin and its expiry are preserved.
     *
     * <p>This deliberately removes the endpoint binding, mirroring the pre-4E bridge pattern
     * of re-creating an unbound pin from the validated logical pin's hex. Callers must have
     * checked {@link #appliesTo(String, int)} for the logical endpoint first; it must never
     * be called on unvalidated user input.</p>
     */
    public PinRotationPolicy withoutEndpointBinding() {
        if (!current.isEndpointBound() && (previous == null || !previous.isEndpointBound())) {
            return this;
        }
        CertificatePin unboundCurrent = current.isEndpointBound() ? CertificatePin.ofHex(current.hex()) : current;
        CertificatePin unboundPrevious = previous == null
                ? null
                : (previous.isEndpointBound() ? CertificatePin.ofHex(previous.hex()) : previous);
        return new PinRotationPolicy(unboundCurrent, unboundPrevious, previousValidUntil);
    }

    /**
     * Evaluates the presented leaf SHA-256 at {@code now}.
     *
     * <p>The current pin is checked first, so a fingerprint that is configured as both
     * (which the factory rejects) would never inherit a previous-pin deadline. A
     * previous-pin fingerprint is accepted strictly before {@code previousValidUntil};
     * at or after that instant it yields {@link MatchKind#PREVIOUS_EXPIRED}, which
     * {@link PinnedTrustManager} turns into a security failure.</p>
     */
    public Match match(byte[] certificateSha256, Instant now) {
        Objects.requireNonNull(now, "now");
        if (certificateSha256 != null) {
            if (current.matchesSha256(certificateSha256)) {
                return new Match(MatchKind.CURRENT, current);
            }
            if (previous != null && previous.matchesSha256(certificateSha256)) {
                return new Match(now.isBefore(previousValidUntil) ? MatchKind.PREVIOUS : MatchKind.PREVIOUS_EXPIRED, previous);
            }
        }
        return new Match(MatchKind.NONE, null);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof PinRotationPolicy that)) return false;
        return current.equals(that.current)
                && Objects.equals(previous, that.previous)
                && Objects.equals(previousValidUntil, that.previousValidUntil);
    }

    @Override
    public int hashCode() {
        return Objects.hash(current, previous, previousValidUntil);
    }

    @Override
    public String toString() {
        return previous == null
                ? "PinRotationPolicy[current=" + current + "]"
                : "PinRotationPolicy[current=" + current + ", previous=" + previous + " until " + previousValidUntil + "]";
    }
}
