package top.lsfstudio.quic.transport;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable options for {@link QuicClientTransport#connect(String, int, CertificatePin, QuicClientOptions)}.
 * Defaults are suitable for a short-lived Minecraft QUIC connection: 5 s handshake timeout,
 * 30 s idle timeout, no server-initiated streams, IPv4 preferred.
 */
public final class QuicClientOptions {

    public static final String DEFAULT_ALPN = "lsf-quic/1";
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(30);

    private final String alpn;
    private final Duration connectTimeout;
    private final Duration idleTimeout;
    private final int maxPeerInitiatedBidirectionalStreams;
    private final int maxPeerInitiatedUnidirectionalStreams;
    private final boolean preferIpv4;

    private QuicClientOptions(Builder builder) {
        this.alpn = builder.alpn;
        this.connectTimeout = builder.connectTimeout;
        this.idleTimeout = builder.idleTimeout;
        this.maxPeerInitiatedBidirectionalStreams = builder.maxPeerInitiatedBidirectionalStreams;
        this.maxPeerInitiatedUnidirectionalStreams = builder.maxPeerInitiatedUnidirectionalStreams;
        this.preferIpv4 = builder.preferIpv4;
    }

    public static QuicClientOptions defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public String alpn() {
        return alpn;
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    public Duration idleTimeout() {
        return idleTimeout;
    }

    /** Maximum number of streams the server may initiate toward this client. */
    public int maxPeerInitiatedBidirectionalStreams() {
        return maxPeerInitiatedBidirectionalStreams;
    }

    /** Maximum number of unidirectional streams the server may initiate toward this client. */
    public int maxPeerInitiatedUnidirectionalStreams() {
        return maxPeerInitiatedUnidirectionalStreams;
    }

    /** Whether the Kwik client builder should call preferIPv4(). */
    public boolean preferIpv4() {
        return preferIpv4;
    }

    public static final class Builder {
        private String alpn = DEFAULT_ALPN;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration idleTimeout = DEFAULT_IDLE_TIMEOUT;
        private int maxPeerInitiatedBidirectionalStreams = 0;
        private int maxPeerInitiatedUnidirectionalStreams = 0;
        private boolean preferIpv4 = true;

        private Builder() {
        }

        public Builder alpn(String alpn) {
            this.alpn = Objects.requireNonNull(alpn, "alpn");
            return this;
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = Objects.requireNonNull(connectTimeout, "connectTimeout");
            return this;
        }

        public Builder idleTimeout(Duration idleTimeout) {
            this.idleTimeout = Objects.requireNonNull(idleTimeout, "idleTimeout");
            return this;
        }

        public Builder maxPeerInitiatedBidirectionalStreams(int max) {
            this.maxPeerInitiatedBidirectionalStreams = max;
            return this;
        }

        public Builder maxPeerInitiatedUnidirectionalStreams(int max) {
            this.maxPeerInitiatedUnidirectionalStreams = max;
            return this;
        }

        public Builder preferIpv4(boolean preferIpv4) {
            this.preferIpv4 = preferIpv4;
            return this;
        }

        public Builder preferIPv4() {
            this.preferIpv4 = true;
            return this;
        }

        public QuicClientOptions build() {
            if (alpn == null || alpn.isBlank()) {
                throw new IllegalArgumentException("ALPN must not be blank");
            }
            if (connectTimeout.toMillis() < 1) {
                throw new IllegalArgumentException("connectTimeout must be at least 1 ms");
            }
            if (idleTimeout.toMillis() < 10) {
                throw new IllegalArgumentException("idleTimeout must be at least 10 ms");
            }
            if (maxPeerInitiatedBidirectionalStreams < 0) {
                throw new IllegalArgumentException("maxPeerInitiatedBidirectionalStreams must be >= 0");
            }
            if (maxPeerInitiatedUnidirectionalStreams < 0) {
                throw new IllegalArgumentException("maxPeerInitiatedUnidirectionalStreams must be >= 0");
            }
            return new QuicClientOptions(this);
        }
    }
}
