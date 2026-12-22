package top.lsfstudio.quic;

import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.fml.loading.FMLPaths;
import top.lsfstudio.quic.backpressure.LsfSpillPolicy;

import java.nio.file.Path;
import java.util.List;

/**
 * Common config shared by the client and server halves of the optional mod.
 *
 * <p>The file is {@code config/lsf_quic-common.toml}. Keeping one file for the
 * first milestone avoids config-sync questions and lets a single dedicated
 * server file describe both endpoints.</p>
 */
public final class QuicConfig {
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.BooleanValue CLIENT_ENABLED;
    public static final ModConfigSpec.BooleanValue CLIENT_PREFER_QUIC;
    public static final ModConfigSpec.BooleanValue CLIENT_PACKET_AWARE;
    public static final ModConfigSpec.BooleanValue CLIENT_MULTI_STREAM;
    public static final ModConfigSpec.BooleanValue CLIENT_FALLBACK_TCP;
    public static final ModConfigSpec.IntValue CLIENT_CONNECT_TIMEOUT_MS;
    public static final ModConfigSpec.IntValue CLIENT_IDLE_TIMEOUT_MS;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> CLIENT_TRUSTED_SERVER_PINS;

    public static final ModConfigSpec.BooleanValue SERVER_ENABLED;
    public static final ModConfigSpec.BooleanValue SERVER_PACKET_AWARE;
    public static final ModConfigSpec.BooleanValue SERVER_MULTI_STREAM;
    public static final ModConfigSpec.BooleanValue SERVER_PROJECT_REMOTE_ADDRESS;
    public static final ModConfigSpec.BooleanValue SERVER_INTEGRATED_ENABLED;
    public static final ModConfigSpec.ConfigValue<String> SERVER_BIND_ADDRESS;
    public static final ModConfigSpec.ConfigValue<String> SERVER_BACKEND_ADDRESS;
    public static final ModConfigSpec.ConfigValue<String> SERVER_CERTIFICATE_PATH;
    public static final ModConfigSpec.ConfigValue<String> SERVER_PRIVATE_KEY_PATH;
    public static final ModConfigSpec.BooleanValue SERVER_AUTO_GENERATE_CERTIFICATE;
    public static final ModConfigSpec.IntValue SERVER_HANDSHAKE_TIMEOUT_MS;
    public static final ModConfigSpec.IntValue SERVER_IDLE_TIMEOUT_MS;
    public static final ModConfigSpec.IntValue SERVER_MAX_BIDIRECTIONAL_STREAMS;
    public static final ModConfigSpec.IntValue SERVER_MAX_CONNECTIONS;
    public static final ModConfigSpec.IntValue SERVER_STREAM_BUFFER_BYTES;
    public static final ModConfigSpec.IntValue SERVER_CONNECTION_BUFFER_BYTES;

    public static final ModConfigSpec.BooleanValue MULTI_STREAM_SPILL_ENABLED;
    public static final ModConfigSpec.ConfigValue<String> MULTI_STREAM_SPILL_DIRECTORY;
    public static final ModConfigSpec.IntValue MULTI_STREAM_SPILL_PER_STREAM_BYTES;
    public static final ModConfigSpec.IntValue MULTI_STREAM_SPILL_TOTAL_BYTES;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();

        builder.comment("Client transport selection. QUIC is only attempted when a matching certificate pin is configured.")
                .push("client");
        CLIENT_ENABLED = builder
                .comment("Enable client-side QUIC transport selection. When false every connection uses plain TCP.")
                .define("enabled", true);
        CLIENT_PREFER_QUIC = builder
                .comment("Try QUIC before TCP for servers that have a configured certificate pin.")
                .define("prefer_quic", true);
        CLIENT_PACKET_AWARE = builder
                .comment("Phase 2C experimental: negotiate the Packet-aware Frame v2 ALPN (lsf-quic/2) before Minecraft Login. Requires a server with server.packet_aware=true. Default false keeps the Phase 1 behavior.")
                .define("packet_aware", false);
        CLIENT_MULTI_STREAM = builder
                .comment("Phase 2D experimental: prefer the five-stream ALPN lsf-quic/3 (requires client.packet_aware, server.packet_aware and server.multi_stream). If multi-stream negotiation is unavailable, the normal Phase 2C/TCP selection path is tried. Default false keeps Phase 2C single-stream behavior.")
                .define("multi_stream", false);
        CLIENT_FALLBACK_TCP = builder
                .comment("Use plain TCP when QUIC is unavailable or fails for a non-security reason. Certificate pin failures never fall back.")
                .define("fallback_tcp", true);
        CLIENT_CONNECT_TIMEOUT_MS = builder
                .comment("QUIC handshake timeout in milliseconds before deciding to use the TCP fallback.")
                .defineInRange("connect_timeout_ms", 1500, 100, 30000);
        CLIENT_IDLE_TIMEOUT_MS = builder
                .comment("QUIC idle timeout in milliseconds.")
                .defineInRange("idle_timeout_ms", 30000, 5000, 300000);
        CLIENT_TRUSTED_SERVER_PINS = builder
                .comment("Pinned server certificate SHA-256 values: host:port=64-hex-chars. Host must match the address entered in Minecraft. Example: 127.0.0.1:25565=AB12... Phase 4E rotation (backward compatible): an optional second entry for the same host:port of the form 'host:port=<old-hex>;previous_until=<ISO-8601 instant with Z or offset>' accepts the old certificate only strictly before that instant, e.g. 2027-01-31T00:00:00Z. At most one current pin and one previous pin are used per endpoint; a previous pin without an expiry is invalid, and legacy entries without previous_until keep meaning a current pin. A previous pin whose window has already ended is still parsed and kept in the policy, but is rejected as PREVIOUS_PIN_EXPIRED at the TLS handshake if the server presents the old certificate (the new certificate still connects via the current pin); it is not a parse-time rejection. A malformed pin entry for this endpoint or a previous-only endpoint configuration fails closed (the bridge refuses before dialing, with no plaintext TCP fallback); only an endpoint with no pin configuration at all keeps the legacy fallback_tcp behaviour. New pins are trusted only after being added to this local config out-of-band; nothing received over QUIC or TCP can add, renew or replace a pin.")
                .defineList("trusted_server_pins", List.of(), () -> "", value -> value instanceof String);
        builder.pop();

        builder.comment("Dedicated server QUIC listener. The vanilla TCP listener stays active.")
                .push("server");
        SERVER_ENABLED = builder
                .comment("Start the QUIC listener on dedicated servers. Disable to opt out without removing the mod.")
                .define("enabled", true);
        SERVER_PACKET_AWARE = builder
                .comment("Phase 2C experimental: additionally register the Packet-aware Frame v2 ALPN (lsf-quic/2) on the QUIC listener. Default false keeps the Phase 1 raw tunnel only.")
                .define("packet_aware", false);
        SERVER_MULTI_STREAM = builder
                .comment("Phase 2D experimental: additionally register the five-stream ALPN lsf-quic/3 when server.packet_aware=true. Multi-stream needs effective max_bidirectional_streams>=8 and connection_buffer_bytes>=8 MiB (raised at startup when configured lower). Default false keeps Phase 2C single-stream behavior.")
                .define("multi_stream", false);
        SERVER_PROJECT_REMOTE_ADDRESS = builder
                .comment("Phase 5D experimental: project the server-observed initial UDP endpoint from an active packet-aware /2 or /3 LsfConnectionContext onto the Minecraft/Youer Connection semantic address (Connection.address, and getRemoteAddress while the context is active). Plain TCP, /1 raw tunnels and connections without an LSF context are never modified. The Netty channel.remoteAddress() (and Spigot raw-address APIs derived from it) is not changed. Default false (opt-in): enable only after validating IP-ban/throttle/online-mode behavior on your server; false keeps the old loopback address semantics without disabling packet-aware transport. See docs/testing-phase5d-projection.md for proxy-forwarding and IPv6 boundaries.")
                .define("project_remote_address", false);
        SERVER_INTEGRATED_ENABLED = builder
                .comment("Also start the listener for the integrated single-player/LAN server. Experimental; disabled by default.")
                .define("integrated_enabled", false);
        SERVER_BIND_ADDRESS = builder
                .comment("UDP bind address for the QUIC endpoint. Use 0.0.0.0 to listen on all interfaces.")
                .define("bind_address", "0.0.0.0");
        SERVER_BACKEND_ADDRESS = builder
                .comment("Loopback address used to hand accepted QUIC sessions to the normal Minecraft TCP listener.")
                .define("backend_address", "127.0.0.1");
        SERVER_CERTIFICATE_PATH = builder
                .comment("PEM certificate path, relative to the config directory unless absolute.")
                .define("certificate_path", "lsf_quic/server-cert.pem");
        SERVER_PRIVATE_KEY_PATH = builder
                .comment("PEM PKCS#8 private key path, relative to the config directory unless absolute.")
                .define("private_key_path", "lsf_quic/server-key.pem");
        SERVER_AUTO_GENERATE_CERTIFICATE = builder
                .comment("Generate a local self-signed certificate and key on first start if they are missing. Clients must still pin its SHA-256 fingerprint.")
                .define("auto_generate_certificate", true);
        SERVER_HANDSHAKE_TIMEOUT_MS = builder
                .comment("Maximum time allowed for a QUIC/TLS handshake.")
                .defineInRange("handshake_timeout_ms", 3000, 250, 30000);
        SERVER_IDLE_TIMEOUT_MS = builder
                .comment("QUIC idle timeout in milliseconds.")
                .defineInRange("idle_timeout_ms", 30000, 5000, 300000);
        SERVER_MAX_BIDIRECTIONAL_STREAMS = builder
                .comment("Maximum concurrent client-initiated bidirectional streams per QUIC connection. Phase 1/2C use one stream; Phase 2D needs at least 5 and, when server.multi_stream=true, the effective value is raised to at least 8 (leaving one stream for an application-level REJECT).")
                .defineInRange("max_bidirectional_streams", 1, 1, 64);
        SERVER_MAX_CONNECTIONS = builder
                .comment("Maximum simultaneously bridged QUIC streams/connections. Further streams are refused without affecting TCP.")
                .defineInRange("max_connections", 256, 1, 10000);
        SERVER_STREAM_BUFFER_BYTES = builder
                .comment("Per-stream receive buffer in bytes. Larger values allow more in-flight data per stream.")
                .defineInRange("stream_buffer_bytes", 1048576, 65536, 16777216);
        SERVER_CONNECTION_BUFFER_BYTES = builder
                .comment("Per-connection total receive buffer in bytes. Phase 2D's five streams share this budget; when server.multi_stream=true the effective value is raised to at least 8 MiB (and capped/stream-clamped so five streams fit).")
                .defineInRange("connection_buffer_bytes", 4194304, 131072, 67108864);
        builder.pop();

        builder.comment("Phase 4 P1 experimental: bounded per-stream spill valve for the multi-stream relay. Disabled by default; when enabled, frames for a saturated stream are appended to a bounded temporary spill file instead of pausing the single upload reader (H1). Files are plaintext, session-local and deleted on close; a full spill quota falls back to the old upload pause.")
                .push("multi_stream_spill");
        MULTI_STREAM_SPILL_ENABLED = builder
                .comment("Enable the bounded per-stream disk spill valve. Default false keeps existing H1 pause-all-upload behaviour.")
                .define("enabled", false);
        MULTI_STREAM_SPILL_DIRECTORY = builder
                .comment("Base directory for temporary per-session spill directories (relative to the config directory unless absolute).")
                .define("directory", "lsf_quic/spool");
        MULTI_STREAM_SPILL_PER_STREAM_BYTES = builder
                .comment("Maximum pending spill bytes per stream, including the 12-byte record header. Must be <= total_bytes.")
                .defineInRange("per_stream_bytes", 8 * 1024 * 1024, 1024, 512 * 1024 * 1024);
        MULTI_STREAM_SPILL_TOTAL_BYTES = builder
                .comment("Maximum pending spill bytes for one session across all five streams, including record headers.")
                .defineInRange("total_bytes", 16 * 1024 * 1024, 1024, 1024 * 1024 * 1024);
        builder.pop();

        SPEC = builder.build();
    }

    private QuicConfig() {
    }

    /** Phase 4 P1 spill policy from the common config; disabled unless explicitly enabled. */
    public static LsfSpillPolicy multiStreamSpillPolicy() {
        if (!MULTI_STREAM_SPILL_ENABLED.get()) {
            return LsfSpillPolicy.disabled();
        }
        String configuredDirectory = MULTI_STREAM_SPILL_DIRECTORY.get();
        if (configuredDirectory == null || configuredDirectory.isBlank()) {
            throw new IllegalArgumentException("multi_stream_spill.directory must not be blank when spill is enabled");
        }
        long perStreamBytes = MULTI_STREAM_SPILL_PER_STREAM_BYTES.get().longValue();
        long totalBytes = MULTI_STREAM_SPILL_TOTAL_BYTES.get().longValue();
        if (perStreamBytes > totalBytes) {
            throw new IllegalArgumentException("multi_stream_spill.per_stream_bytes (" + perStreamBytes
                    + ") must be <= total_bytes (" + totalBytes + ")");
        }
        return LsfSpillPolicy.enabled(resolveConfigPath(configuredDirectory), perStreamBytes, totalBytes);
    }

    public static Path resolveConfigPath(String configured) {
        return resolveConfigPath(FMLPaths.CONFIGDIR.get(), configured);
    }

    /** Pure path-resolution seam: relative values resolve below {@code configDir}; absolute values stay absolute. */
    static Path resolveConfigPath(Path configDir, String configured) {
        Path path = Path.of(configured);
        return path.isAbsolute() ? path.normalize() : configDir.resolve(path).normalize();
    }

    public static Path certificatePath() {
        return resolveConfigPath(SERVER_CERTIFICATE_PATH.get());
    }

    public static Path privateKeyPath() {
        return resolveConfigPath(SERVER_PRIVATE_KEY_PATH.get());
    }
}