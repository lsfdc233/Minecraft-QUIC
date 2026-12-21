package top.lsfstudio.quic.transport;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransportFailureKindTest {
    @Test
    void exceptionConstructorsCarryExplicitOrSecurityReasonDerivedKind() {
        assertEquals(TransportFailureKind.PIN_MISMATCH,
                new QuicSecurityException(SecurityFailureReason.PIN_MISMATCH, "pin").failureKind());
        assertEquals(TransportFailureKind.PIN_MISMATCH,
                new QuicSecurityException(SecurityFailureReason.PIN_SCOPE_MISMATCH, "scope").failureKind());
        assertEquals(TransportFailureKind.CERTIFICATE_INVALID,
                new QuicSecurityException(SecurityFailureReason.HOSTNAME_MISMATCH, "name").failureKind());
        assertFalse(new QuicSecurityException(SecurityFailureReason.PIN_MISMATCH, "pin").fallbackAllowed());
        QuicUnavailableException explicit = new QuicUnavailableException(
                TransportFailureKind.QUIC_TIMEOUT, "timeout during StreamInit");
        assertEquals(TransportFailureKind.QUIC_TIMEOUT, explicit.failureKind());
        assertEquals(QuicTransportException.Category.UNAVAILABLE, explicit.category());
        assertTrue(explicit.fallbackAllowed());
    }

    @Test
    void classifierUsesPreciseKindOnlyWhenIoEvidenceProvidesIt() {
        assertEquals(TransportFailureKind.ALPN_MISMATCH,
                QuicClientTransport.classifyUnavailableKind(new IOException("TLS: no application protocol negotiated")));
        assertEquals(TransportFailureKind.QUIC_TIMEOUT,
                QuicClientTransport.classifyUnavailableKind(new SocketTimeoutException("read timed out")));
        assertEquals(TransportFailureKind.QUIC_TIMEOUT,
                QuicClientTransport.classifyUnavailableKind(new IOException("Connection timed out after 500 ms")));
        assertEquals(TransportFailureKind.NO_QUIC_LISTENER,
                QuicClientTransport.classifyUnavailableKind(new ConnectException("Connection refused")));
        assertEquals(TransportFailureKind.REMOTE_CLOSED,
                QuicClientTransport.classifyUnavailableKind(new IOException("peer closed connection")));
        assertEquals(TransportFailureKind.TLS_HANDSHAKE_FAILED,
                QuicClientTransport.classifyUnavailableKind(new IOException("handshake failed")));
        assertEquals(TransportFailureKind.NETWORK_UNAVAILABLE,
                QuicClientTransport.classifyUnavailableKind(new IOException("unrecognised transport failure")));
    }
}
