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
 * <p>The returned policy is derived exclusively from the supplied local config
 * entries. No network input is accepted here or stored: a server that presents an
 * unknown certificate is rejected and can never teach the client a new pin.</p>
 */
public final class ServerPinResolver {

    /** Resolution outcome for one endpoint; {@code policy} is null when no usable current pin exists. */
    public record Resolution(PinRotationPolicy policy, List<String> warnings) {
        public Resolution {
            warnings = List.copyOf(Objects.requireNonNull(warnings, "warnings"));
        }

        public boolean hasPolicy() {
            return policy != null;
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
        if (entries == null || entries.isEmpty()) {
            return new Resolution(null, warnings);
        }
        TrustedPinEntry currentEntry = null;
        TrustedPinEntry previousEntry = null;
        for (Object raw : entries) {
            if (raw == null) {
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
            }
            return new Resolution(null, warnings);
        }
        if (previousEntry == null) {
            return new Resolution(PinRotationPolicy.currentOnly(currentEntry.pin()), warnings);
        }
        if (MessageDigest.isEqual(currentEntry.pin().sha256(), previousEntry.pin().sha256())) {
            warnings.add("previous pin for " + host + ":" + port
                    + " repeats the current fingerprint; ignoring the previous pin");
            return new Resolution(PinRotationPolicy.currentOnly(currentEntry.pin()), warnings);
        }
        return new Resolution(PinRotationPolicy.of(currentEntry.pin(), previousEntry.pin(),
                previousEntry.previousValidUntil()), warnings);
    }
}
