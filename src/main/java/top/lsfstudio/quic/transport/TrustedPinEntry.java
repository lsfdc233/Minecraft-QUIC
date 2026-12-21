package top.lsfstudio.quic.transport;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

/**
 * One configured entry of {@code client.trusted_server_pins}.
 *
 * <p>A plain legacy entry is a <em>current</em> pin: {@code host:port=HEX}
 * (a bare {@code HEX} value is also accepted by {@link CertificatePin#parse(String)} but
 * is rejected by the client config resolver because it is not endpoint-bound).</p>
 *
 * <p>Phase 4E adds an optional, mandatory-expiry <em>previous</em> pin form:</p>
 *
 * <pre>
 * host:port=HEX;previous_until=2027-01-15T00:00:00Z
 * </pre>
 *
 * <p>The previous pin is accepted only strictly before the given ISO-8601 instant with
 * an explicit offset (for example {@code Z} or {@code +08:00}). Any other attribute,
 * an empty attribute, a duplicate {@code previous_until} or a timestamp without an
 * offset is rejected instead of silently degrading to a permanently trusted current
 * pin. The expiry is evaluated on every TLS handshake by {@link PinnedTrustManager};
 * it is never extended automatically and nothing received from the network can add,
 * renew or replace an entry.</p>
 */
public final class TrustedPinEntry {

    /** Role of a pin in the bounded two-pin rotation scheme. */
    public enum Role {
        /** The primary pin; trusted for as long as its certificate is valid. */
        CURRENT,
        /** The retiring pin; additionally bounded by {@link #previousValidUntil()}. */
        PREVIOUS
    }

    private final CertificatePin pin;
    private final Role role;
    private final Instant previousValidUntil;

    private TrustedPinEntry(CertificatePin pin, Role role, Instant previousValidUntil) {
        this.pin = Objects.requireNonNull(pin, "pin");
        this.role = Objects.requireNonNull(role, "role");
        this.previousValidUntil = previousValidUntil;
    }

    /** Creates a current (non-expiring) pin entry. */
    public static TrustedPinEntry current(CertificatePin pin) {
        return new TrustedPinEntry(pin, Role.CURRENT, null);
    }

    /**
     * Creates a previous pin entry. The pin is only accepted strictly before
     * {@code previousValidUntil}; the expiry is mandatory and never null.
     */
    public static TrustedPinEntry previous(CertificatePin pin, Instant previousValidUntil) {
        return new TrustedPinEntry(pin, Role.PREVIOUS, Objects.requireNonNull(previousValidUntil, "previousValidUntil"));
    }

    /**
     * Parses one configured pin entry.
     *
     * @throws IllegalArgumentException when the pin or the optional {@code previous_until}
     *                                  attribute is malformed, or an unknown attribute is present
     */
    public static TrustedPinEntry parse(String spec) {
        Objects.requireNonNull(spec, "spec");
        String text = spec.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Certificate pin entry must not be blank");
        }
        String[] parts = text.split(";", -1);
        CertificatePin pin = CertificatePin.parse(parts[0].trim());
        if (parts.length == 1) {
            return current(pin);
        }
        Instant previousUntil = null;
        for (int i = 1; i < parts.length; i++) {
            String attribute = parts[i].trim();
            if (attribute.isEmpty()) {
                throw new IllegalArgumentException("Empty certificate pin attribute in: " + spec);
            }
            int equals = attribute.indexOf('=');
            if (equals <= 0 || equals == attribute.length() - 1) {
                throw new IllegalArgumentException("Malformed certificate pin attribute '" + attribute + "' in: " + spec);
            }
            String name = attribute.substring(0, equals).trim();
            String value = attribute.substring(equals + 1).trim();
            if (!"previous_until".equals(name)) {
                throw new IllegalArgumentException("Unsupported certificate pin attribute '" + name
                        + "' in: " + spec + " (only previous_until is supported)");
            }
            if (previousUntil != null) {
                throw new IllegalArgumentException("Duplicate previous_until attribute in: " + spec);
            }
            try {
                previousUntil = OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
            } catch (DateTimeException e) {
                throw new IllegalArgumentException("Invalid previous_until instant (ISO-8601 with explicit offset or Z required): "
                        + value + " in: " + spec, e);
            }
        }
        return previous(pin, previousUntil);
    }

    /** The SHA-256 fingerprint and optional endpoint binding. */
    public CertificatePin pin() {
        return pin;
    }

    public Role role() {
        return role;
    }

    public boolean isPrevious() {
        return role == Role.PREVIOUS;
    }

    /**
     * The instant at which this previous pin stops being accepted (strictly-before
     * semantics), or {@code null} for a current pin.
     */
    public Instant previousValidUntil() {
        return previousValidUntil;
    }

    /** True only for a previous pin whose bounded window has not ended at {@code now}. */
    public boolean isPreviousActiveAt(Instant now) {
        Objects.requireNonNull(now, "now");
        return role == Role.PREVIOUS && now.isBefore(previousValidUntil);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof TrustedPinEntry that)) return false;
        return role == that.role
                && pin.equals(that.pin)
                && Objects.equals(previousValidUntil, that.previousValidUntil);
    }

    @Override
    public int hashCode() {
        return Objects.hash(pin, role, previousValidUntil);
    }

    @Override
    public String toString() {
        return role == Role.CURRENT
                ? "TrustedPinEntry[current " + pin + "]"
                : "TrustedPinEntry[previous " + pin + " until " + previousValidUntil + "]";
    }
}
