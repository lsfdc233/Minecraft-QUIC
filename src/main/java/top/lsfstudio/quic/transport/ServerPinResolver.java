package top.lsfstudio.quic.transport;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure resolver for the client's {@code trusted_server_pins} list. It keeps the
 * legacy meaning of {@code host:port=HEX} (one current pin per endpoint) and adds an
 * optional, time-bounded previous pin via
 * {@code host:port=HEX;previous_until=<ISO-8601 instant>}.
 *
 * <p>Rules per endpoint:</p>
 * <ul>
 *   <li>Entries for other endpoints are ignored silently; malformed entries and
 *       endpoint-independent pins are ignored with a warning, exactly like the
 *       pre-4E client bridge.</li>
 *   <li>The first current pin in config order wins; later current pins are ignored
 *       with a warning (the legacy first-one-wins behaviour).</li>
 *   <li>The first previous pin in config order wins; later previous pins are ignored
 *       with a warning. A previous pin is only usable together with a current pin.</li>
 *   <li>A previous pin that repeats the current fingerprint is redundant and ignored
 *       with a warning; keeping it could mislead an operator into thinking the pin
 *       expires when the current match would always win.</li>
 * </ul>
 *
 * <p><strong>Fail-closed misconfiguration (Phase 4E review follow-up):</strong> if at
 * least one pin entry targets this endpoint (a valid previous-only entry, or a malformed
 * entry whose endpoint prefix addresses this host:port) but no usable current pin exists,
 * the result is {@link Status#MISCONFIGURED} instead of "no pin configured". Callers
 * must then refuse the connection without any plaintext TCP fallback. Only an endpoint
 * with no attributable pin intent at all is {@link Status#UNCONFIGURED}, which keeps the
 * legacy no-pin-then-TCP behaviour. Malformed entries that cannot be attributed to any
 * endpoint (for example bare hex or a spec without host:port) remain warnings only.</p>
 *
 * <p>The returned policy is derived exclusively from the supplied local config
 * entries. No network input is accepted here or stored: a server that presents an
 * unknown certificate is rejected and can never teach the client a new pin.</p>
 */
public final class ServerPinResolver {

    /** Classification of the local pin configuration for one logical endpoint. */
    public enum Status {
        /** A usable current pin (and optionally a previous pin) exists. */
        CONFIGURED,
        /** No pin entry targets this endpoint at all: legacy "no pin configured" behaviour. */
        UNCONFIGURED,
        /** This endpoint has pin-configuration intent but no usable current pin: fail closed, never TCP. */
        MISCONFIGURED
    }

    /**
     * Resolution outcome. {@code policy} is non-null only for {@link Status#CONFIGURED};
     * {@code problem} is non-null only for {@link Status#MISCONFIGURED} and is safe to log
     * (it contains only endpoint names and public configuration text, never private material).
     */
    public record Resolution(PinRotationPolicy policy, List<String> warnings, Status status, String problem) {
        public Resolution {
            Objects.requireNonNull(status, "status");
            warnings = List.copyOf(Objects.requireNonNull(warnings, "warnings"));
            if ((status == Status.CONFIGURED) != (policy != null)) {
                throw new IllegalArgumentException("policy must be present exactly for CONFIGURED resolutions");
            }
            if ((status == Status.MISCONFIGURED) != (problem != null)) {
                throw new IllegalArgumentException("problem must be present exactly for MISCONFIGURED resolutions");
            }
        }

        public boolean hasPolicy() {
            return policy != null;
        }

        public boolean isMisconfigured() {
            return status == Status.MISCONFIGURED;
        }
    }

    private ServerPinResolver() {
    }

    /** Resolves the local config entries that apply to the logical {@code host:port}. */
    public static Resolution resolveForEndpoint(List<? extends String> entries, String host, int port) {
        Objects.requireNonNull(host, "host");
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port must be in 1..65535, got " + port);
        }
        List<String> warnings = new ArrayList<>();
        List<String> endpointProblems = new ArrayList<>();
        if (entries == null || entries.isEmpty()) {
            return new Resolution(null, warnings, Status.UNCONFIGURED, null);
        }
        TrustedPinEntry currentEntry = null;
        TrustedPinEntry previousEntry = null;
        for (Object raw : entries) {
            if (raw == null) {
                // Keep the pre-4E observable warning for a null list element.
                warnings.add("ignoring invalid client pin entry 'null': entry is null");
                continue;
            }
            String spec = String.valueOf(raw).trim();
            if (spec.isEmpty()) {
                continue;
            }
            TrustedPinEntry entry;
            try {
                entry = TrustedPinEntry.parse(spec);
            } catch (RuntimeException e) {
                warnings.add("ignoring invalid client pin entry '" + spec + "': " + e.getMessage());
                if (CertificatePin.endpointScopeMatches(spec, host, port)) {
                    endpointProblems.add("malformed pin entry for " + host + ":" + port + " ('" + spec + "')");
                }
                continue;
            }
            CertificatePin pin = entry.pin();
            if (!pin.isEndpointBound()) {
                warnings.add("ignoring endpoint-independent pin; bind it as <host>:<port>=<sha256>");
                continue;
            }
            if (!pin.appliesTo(host, port)) {
                continue;
            }
            if (entry.role() == TrustedPinEntry.Role.CURRENT) {
                if (currentEntry == null) {
                    currentEntry = entry;
                } else {
                    warnings.add("multiple current pins configured for " + host + ":" + port + "; using the first one");
                }
            } else {
                if (previousEntry == null) {
                    previousEntry = entry;
                } else {
                    warnings.add("multiple previous pins configured for " + host + ":" + port + "; using the first one");
                }
            }
        }
        if (currentEntry == null) {
            if (previousEntry != null) {
                warnings.add("previous pin configured for " + host + ":" + port
                        + " without a current pin; ignoring the previous pin");
                endpointProblems.add("only a previous pin is configured for " + host + ":" + port);
            }
            if (!endpointProblems.isEmpty()) {
                String problem = "certificate pin configuration for " + host + ":" + port
                        + " has no usable current pin: " + String.join("; ", endpointProblems);
                return new Resolution(null, warnings, Status.MISCONFIGURED, problem);
            }
            return new Resolution(null, warnings, Status.UNCONFIGURED, null);
        }
        try {
            if (previousEntry == null) {
                return new Resolution(PinRotationPolicy.currentOnly(currentEntry.pin()), warnings, Status.CONFIGURED, null);
            }
            if (MessageDigest.isEqual(currentEntry.pin().sha256(), previousEntry.pin().sha256())) {
                warnings.add("previous pin for " + host + ":" + port
                        + " repeats the current fingerprint; ignoring the previous pin");
                return new Resolution(PinRotationPolicy.currentOnly(currentEntry.pin()), warnings, Status.CONFIGURED, null);
            }
            return new Resolution(PinRotationPolicy.of(currentEntry.pin(), previousEntry.pin(),
                    previousEntry.previousValidUntil()), warnings, Status.CONFIGURED, null);
        } catch (RuntimeException e) {
            // A valid current pin exists but the combined policy could not be built: never
            // let this surface as an exception that a bridge might mistake for unavailability.
            warnings.add("could not build certificate pin policy for " + host + ":" + port + ": " + e.getMessage());
            return new Resolution(null, warnings, Status.MISCONFIGURED,
                    "certificate pin configuration for " + host + ":" + port + " is invalid: " + e.getMessage());
        }
    }
}
