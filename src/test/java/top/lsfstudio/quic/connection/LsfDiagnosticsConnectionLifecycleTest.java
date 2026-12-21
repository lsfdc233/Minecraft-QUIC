package top.lsfstudio.quic.connection;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.diagnostics.LsfRole;
import top.lsfstudio.quic.diagnostics.LsfTransportMetrics;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies the Phase 5A disconnect contract on the real context lifecycle hooks. */
class LsfDiagnosticsConnectionLifecycleTest {
    @BeforeEach
    void resetBefore() {
        LsfDiagnosticsManager.resetForTests();
    }

    @AfterEach
    void resetAfter() {
        LsfDiagnosticsManager.resetForTests();
    }

    @Test
    void contextCloseUnregistersItsDiagnosticsEntry() {
        LsfConnectionContext ctx = LsfConnectionContext.negotiating(TransportMode.QUIC_PACKET_V2,
                "lifecycle.example.test", 25565, ProtocolLimits.DEFAULT, null);
        LsfDiagnosticsManager.attachContext(ctx, LsfRole.SERVER);
        ctx.markActive();
        assertEquals(1, LsfDiagnosticsManager.snapshot().activeConnections());
        ctx.close();
        LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
        assertEquals(0, snapshot.activeConnections());
        assertEquals(1L, snapshot.totalConnectionsClosed());
        assertNull(LsfDiagnosticsManager.metricsFor(ctx.id()));
        ctx.close();
        assertEquals(1L, LsfDiagnosticsManager.snapshot().totalConnectionsClosed());
    }

    @Test
    void deferredRelayChannelInactiveClearsDiagnosticsBeforeTransportClose() {
        LsfConnectionContext ctx = LsfConnectionContext.negotiating(TransportMode.QUIC_PACKET_V2,
                "lifecycle.example.test", 25565, ProtocolLimits.DEFAULT, null);
        LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        ctx.deferTransportCloseOnChannelInactive();
        ctx.markActive();
        assertEquals(1, LsfDiagnosticsManager.snapshot().activeConnections());

        ctx.onChannelInactive();
        assertTrue(ctx.isClosed(), "the Minecraft pipeline context is closed immediately");
        LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
        assertEquals(0, snapshot.activeConnections(), "a disconnected channel must not linger in admin output");
        assertEquals(1L, snapshot.totalConnectionsClosed());
        assertFalse(snapshot.connections().stream().anyMatch(c -> c.id() == ctx.id()));

        ctx.close();
        assertEquals(1L, LsfDiagnosticsManager.snapshot().totalConnectionsClosed(),
                "the later explicit transport close must not double count");
    }
}
