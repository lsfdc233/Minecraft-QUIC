package top.lsfstudio.quic.transport;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * A SHA-256 certificate fingerprint pin, optionally scoped to a host and port.
 *
 * <p>Supported text forms are a bare fingerprint ({@code 64 hex chars}, optionally
 * separated by colons, spaces or dashes) and {@code host:port=HEX}
 * (IPv6 hosts must be bracketed, e.g. {@code [::1]:25565=HEX}).</p>
 *
 * <p>This class parses only a single pin value; it does not understand the Phase 4E
 * rotation suffix {@code ;previous_until=...} (that grammar lives in {@link TrustedPinEntry}).
 * It contains no trust-store logic. The fingerprint is enforced during the TLS handshake
 * by {@link PinnedTrustManager}; a mismatch is a security failure.</p>
 */
public final class CertificatePin {
    /** SHA-256 digest length in bytes. */
    public static final int SHA256_BYTES = 32;

    private final String boundHost;
    private final int boundPort;
    private final byte[] sha256;
    private final String hex;

    private CertificatePin(String boundHost, int boundPort, byte[] sha256) {
        if (sha256 == null || sha256.length != SHA256_BYTES) {
            throw new IllegalArgumentException("SHA-256 fingerprint must be exactly " + SHA256_BYTES + " bytes");
        }
        this.boundHost = boundHost;
        this.boundPort = boundPort;
        this.sha256 = sha256.clone();
        this.hex = HexFormat.of().formatHex(this.sha256);
    }

    /** Creates an endpoint-independent pin for the given certificate's SHA-256 fingerprint. */
    public static CertificatePin of(X509Certificate certificate) {
        Objects.requireNonNull(certificate, "certificate");
        return new CertificatePin(null, -1, sha256(certificate));
    }

    /** Creates an endpoint-independent pin from raw SHA-256 bytes. */
    public static CertificatePin fromSha256(byte[] sha256) {
        return new CertificatePin(null, -1, sha256);
    }

    /** Creates an endpoint-independent pin from a hex fingerprint. */
    public static CertificatePin ofHex(String hex) {
        return new CertificatePin(null, -1, parseHex(hex));
    }

    /** Creates a pin bound to the given host and port. */
    public static CertificatePin forEndpoint(String host, int port, String hex) {
        String normalizedHost = requireHost(host);
        requirePort(port);
        return new CertificatePin(normalizedHost, port, parseHex(hex));
    }

    /**
     * Parses either a bare hex fingerprint or a {@code host:port=HEX} entry.
     *
     * @throws IllegalArgumentException when the input is not a valid pin specification
     */
    public static CertificatePin parse(String spec) {
        Objects.requireNonNull(spec, "spec");
        String text = spec.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Certificate pin must not be blank");
        }
        int equals = text.lastIndexOf('=');
        if (equals >= 0) {
            String endpoint = text.substring(0, equals).trim();
            String fingerprint = text.substring(equals + 1).trim();
            if (endpoint.indexOf('=') >= 0) {
                throw new IllegalArgumentException("Malformed certificate pin: " + spec);
            }
            Endpoint parsed = parseEndpoint(endpoint, spec);
            return new CertificatePin(parsed.host(), parsed.port(), parseHex(fingerprint));
        }
        return new CertificatePin(null, -1, parseHex(text));
    }

    /**
     * Parses a comma / semicolon / newline separated list of pin specifications.
     * Blank entries and lines starting with {@code #} are ignored.
     */
    public static List<CertificatePin> parseAll(String text) {
        Objects.requireNonNull(text, "text");
        List<CertificatePin> result = new ArrayList<>();
        for (String raw : text.split("[,\\n\\r;]+")) {
            String entry = raw.trim();
            if (entry.isEmpty() || entry.startsWith("#")) {
                continue;
            }
            result.add(parse(entry));
        }
        return List.copyOf(result);
    }

    /** SHA-256 of the DER encoding of the certificate. */
    public static byte[] sha256(X509Certificate certificate) {
        Objects.requireNonNull(certificate, "certificate");
        try {
            return MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java runtime", e);
        } catch (CertificateEncodingException e) {
            throw new IllegalArgumentException("Cannot encode certificate", e);
        }
    }

    /** Returns a lowercase 64-character SHA-256 fingerprint. */
    public String hex() {
        return hex;
    }

    /** Returns a copy of the raw SHA-256 fingerprint. */
    public byte[] sha256() {
        return sha256.clone();
    }

    /** Returns the host this pin is bound to, or {@code null} for an endpoint-independent pin. */
    public String boundHost() {
        return boundHost;
    }

    /** Returns the port this pin is bound to, or {@code -1} for an endpoint-independent pin. */
    public int boundPort() {
        return boundPort;
    }

    public boolean isEndpointBound() {
        return boundHost != null;
    }

    /**
     * Whether this pin may be used for the given target. An endpoint-independent
     * pin applies to every host; a bound pin requires an exact case-insensitive
     * host and exact port match.
     */
    public boolean appliesTo(String host, int port) {
        if (host == null) {
            return false;
        }
        if (boundHost == null) {
            return true;
        }
        return boundHost.equalsIgnoreCase(host.trim()) && boundPort == port;
    }

    /** Constant-time comparison against a SHA-256 fingerprint. */
    public boolean matchesSha256(byte[] candidate) {
        return candidate != null && MessageDigest.isEqual(sha256, candidate);
    }

    /** Computes the SHA-256 of the certificate DER and compares it in constant time. */
    public boolean matches(X509Certificate certificate) {
        return certificate != null && matchesSha256(sha256(certificate));
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof CertificatePin that)) return false;
        return boundPort == that.boundPort
                && Objects.equals(boundHost, that.boundHost)
                && Arrays.equals(sha256, that.sha256);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(boundHost, boundPort);
        return 31 * result + Arrays.hashCode(sha256);
    }

    @Override
    public String toString() {
        return boundHost == null ? "CertificatePin[" + hex + "]" : "CertificatePin[" + boundHost + ":" + boundPort + "=" + hex + "]";
    }

    private static byte[] parseHex(String raw) {
        Objects.requireNonNull(raw, "hex");
        String compact = raw.trim().toLowerCase(Locale.ROOT)
                .replace(":", "").replace(" ", "").replace("-", "");
        if (compact.length() != SHA256_BYTES * 2) {
            throw new IllegalArgumentException("SHA-256 fingerprint must contain 64 hex characters");
        }
        try {
            return HexFormat.of().parseHex(compact);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid SHA-256 fingerprint hex: " + raw, e);
        }
    }

    /**
     * Attribution-only helper for the pin-config resolver: whether the endpoint prefix of
     * {@code spec} addresses {@code host:port}, without requiring the fingerprint or its
     * attributes to be valid. It is used solely to fail closed when an entry for this
     * endpoint is malformed and no usable current pin exists; it is never a trust decision.
     */
    static boolean endpointScopeMatches(String spec, String host, int port) {
        if (spec == null || host == null) {
            return false;
        }
        String text = spec.trim();
        int semicolon = text.indexOf(';');
        if (semicolon >= 0) {
            text = text.substring(0, semicolon).trim();
        }
        int equals = text.lastIndexOf('=');
        String endpoint = (equals > 0 ? text.substring(0, equals) : text).trim();
        if (endpoint.isEmpty()) {
            return false;
        }
        try {
            Endpoint parsed = parseEndpoint(endpoint, spec);
            return parsed.host().equalsIgnoreCase(host.trim()) && parsed.port() == port;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Endpoint parseEndpoint(String endpoint, String original) {
        String host;
        String portText;
        if (endpoint.startsWith("[")) {
            int close = endpoint.indexOf(']');
            if (close < 0 || close + 1 >= endpoint.length() || endpoint.charAt(close + 1) != ':') {
                throw new IllegalArgumentException("Malformed IPv6 pin endpoint (expected [host]:port): " + original);
            }
            host = endpoint.substring(1, close);
            portText = endpoint.substring(close + 2);
        } else {
            int colon = endpoint.lastIndexOf(':');
            if (colon <= 0 || endpoint.indexOf(':') != colon) {
                throw new IllegalArgumentException("Certificate pin endpoint must be host:port (bracket IPv6 hosts): " + original);
            }
            host = endpoint.substring(0, colon);
            portText = endpoint.substring(colon + 1);
        }
        int port;
        try {
            port = Integer.parseInt(portText.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port in certificate pin: " + original, e);
        }
        requirePort(port);
        return new Endpoint(requireHost(host), port);
    }

    private static String requireHost(String host) {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("Certificate pin host must not be blank");
        }
        return host.trim();
    }

    private static void requirePort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Certificate pin port must be in 1..65535, got " + port);
        }
    }

    private record Endpoint(String host, int port) {
    }
}
