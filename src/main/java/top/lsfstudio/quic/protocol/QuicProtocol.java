package top.lsfstudio.quic.protocol;

/** Wire-level identifiers shared by both halves. No Minecraft/NeoForge imports. */
public final class QuicProtocol {
    /** Human-readable protocol identifier from the design document. */
    public static final String NAME = "LSF-QUIC/1";
    public static final int VERSION = 1;
    /** TLS ALPN token. A mismatch makes the TLS handshake fail, which is a normal TCP-fallback case. */
    public static final String ALPN = "lsf-quic/1";

    private QuicProtocol() {
    }
}
