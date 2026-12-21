package top.lsfstudio.quic.connection;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfConnectionContextTest {
    private static LsfConnectionContext context(TransportMode mode, Runnable closeAction) {
        return LsfConnectionContext.negotiating(mode, "play.example.test", 25565, ProtocolLimits.DEFAULT, closeAction);
    }

    @Test
    void modesDescribeTransportCapabilities() {
        assertFalse(TransportMode.TCP.usesQuic());
        assertFalse(TransportMode.TCP.isPacketAware());
        assertTrue(TransportMode.QUIC_TUNNEL_V1.usesQuic());
        assertFalse(TransportMode.QUIC_TUNNEL_V1.isPacketAware());
        assertTrue(TransportMode.QUIC_PACKET_V2.usesQuic());
        assertTrue(TransportMode.QUIC_PACKET_V2.isPacketAware());
    }

    @Test
    void lifecycleIsExplicitAndCloseActionRunsOnce() {
        AtomicInteger closes = new AtomicInteger();
        LsfConnectionContext ctx = context(TransportMode.QUIC_PACKET_V2, closes::incrementAndGet);
        assertEquals(LsfConnectionContext.State.NEGOTIATING, ctx.state());
        assertEquals("play.example.test", ctx.targetHost());
        assertEquals(25565, ctx.targetPort());
        assertEquals(TransportMode.QUIC_PACKET_V2, ctx.mode());
        assertEquals(ProtocolLimits.DEFAULT, ctx.limits());
        ctx.markActive();
        assertTrue(ctx.isActive());
        ctx.markActive(); // idempotent
        assertTrue(ctx.isActive());
        ctx.close();
        assertTrue(ctx.isClosed());
        assertEquals(1, closes.get());
        ctx.close();
        assertEquals(1, closes.get());
        assertThrows(IllegalStateException.class, ctx::markActive);
        assertThrows(IllegalStateException.class, ctx::allocateOutboundSequence);
        assertThrows(IllegalStateException.class, () -> ctx.acceptInboundSequence(1));
    }

    @Test
    void nonPacketAwareModesCannotAllocateFrameSequences() {
        LsfConnectionContext tcp = context(TransportMode.TCP, null);
        LsfConnectionContext tunnel = context(TransportMode.QUIC_TUNNEL_V1, null);
        assertThrows(IllegalStateException.class, tcp::allocateOutboundSequence);
        assertThrows(IllegalStateException.class, tunnel::allocateOutboundSequence);
        assertThrows(IllegalStateException.class, () -> tunnel.acceptInboundSequence(1));
        tcp.close();
        tunnel.close();
    }

    @Test
    void outboundAndInboundSequencesAreIndependentAndStrictlyOrdered() {
        LsfConnectionContext ctx = context(TransportMode.QUIC_PACKET_V2, null);
        ctx.markActive();
        assertEquals(1, ctx.allocateOutboundSequence());
        assertEquals(2, ctx.allocateOutboundSequence());
        assertEquals(1, ctx.expectedInboundSequence());
        assertTrue(ctx.acceptInboundSequence(1));
        assertFalse(ctx.acceptInboundSequence(3));
        assertEquals(2, ctx.expectedInboundSequence(), "a rejected sequence must not advance the expectation");
        assertTrue(ctx.acceptInboundSequence(2));
        assertEquals(3, ctx.allocateOutboundSequence(), "inbound acceptance must not change outbound sequence");
        ctx.close();
    }

    @Test
    void sequenceWrapsFromUint32MaxToOneAndSkipsZero() throws Exception {
        LsfConnectionContext ctx = context(TransportMode.QUIC_PACKET_V2, null);
        ctx.markActive();
        forceAtomic(ctx, "nextOutboundSequence", Frame.MAX_UINT32);
        assertEquals(Frame.MAX_UINT32, ctx.allocateOutboundSequence());
        assertEquals(1, ctx.allocateOutboundSequence());
        assertEquals(2, ctx.allocateOutboundSequence());

        forceAtomic(ctx, "expectedInboundSequence", Frame.MAX_UINT32);
        assertTrue(ctx.acceptInboundSequence(Frame.MAX_UINT32));
        assertTrue(ctx.acceptInboundSequence(1));
        assertFalse(ctx.acceptInboundSequence(0));
        assertTrue(ctx.acceptInboundSequence(2));
        ctx.close();
    }

    private static void forceAtomic(LsfConnectionContext ctx, String field, long value) throws Exception {
        Field f = LsfConnectionContext.class.getDeclaredField(field);
        f.setAccessible(true);
        ((AtomicLong) f.get(ctx)).set(value);
    }

    @Test
    void constructorRejectsInvalidTargetsButAllowsNoCloseAction() {
        assertThrows(IllegalArgumentException.class, () -> LsfConnectionContext.negotiating(
                TransportMode.TCP, "", 25565, ProtocolLimits.DEFAULT, null));
        assertThrows(IllegalArgumentException.class, () -> LsfConnectionContext.negotiating(
                TransportMode.TCP, "host", 0, ProtocolLimits.DEFAULT, null));
        assertThrows(NullPointerException.class, () -> LsfConnectionContext.negotiating(
                null, "host", 25565, ProtocolLimits.DEFAULT, null));
        LsfConnectionContext ctx = context(TransportMode.QUIC_PACKET_V2, null);
        ctx.close(); // must not throw when there is no action
        assertTrue(ctx.isClosed());
    }

    @Test
    void observedInitialServerEndpointIsReadOnlyAndOnlyAvailableThroughItsServerHandoff() {
        InetSocketAddress observed = new InetSocketAddress("203.0.113.9", 54321);
        LsfConnectionContext client = context(TransportMode.QUIC_PACKET_V2, null);
        assertNull(client.remoteAddress(), "client/legacy factory contexts have no server-observed peer");
        client.close();

        LsfConnectionContext server = LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "play.example.test", 25565, ProtocolLimits.DEFAULT, null, observed);
        assertSame(observed, server.remoteAddress());
        server.markActive();
        server.close();
        assertSame(observed, server.remoteAddress(), "the exposed peer is immutable for the context lifetime");

        assertThrows(IllegalArgumentException.class, () -> LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "play.example.test", 25565, ProtocolLimits.DEFAULT, null,
                InetSocketAddress.createUnresolved("not-resolved.invalid", 54321)));
        assertThrows(NullPointerException.class, () -> LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "play.example.test", 25565, ProtocolLimits.DEFAULT, null,
                (InetSocketAddress) null));

        // A local TCP connection only gets a context when its exact loopback source endpoint has
        // been registered. Another ordinary local endpoint must not inherit this peer by IP/port similarity.
        LsfConnectionContextRegistry.clear();
        LsfConnectionContext registered = LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "play.example.test", 25565, ProtocolLimits.DEFAULT, null, observed);
        try {
            InetSocketAddress serverEndpoint = new InetSocketAddress("127.0.0.1", 41001);
            LsfConnectionContextRegistry.registerServerBackend(serverEndpoint, registered);
            assertNull(LsfConnectionContextRegistry.takeServerBackend(
                    new InetSocketAddress("127.0.0.1", 41002)), "an unrelated ordinary loopback TCP connection must not inherit a peer");
            assertNull(LsfConnectionContextRegistry.takeServerBackend(
                    new InetSocketAddress("127.0.0.2", 41001)), "the full loopback endpoint is the key");
            assertSame(registered, LsfConnectionContextRegistry.takeServerBackend(serverEndpoint));
            assertNull(LsfConnectionContextRegistry.takeServerBackend(serverEndpoint), "handoff is one-shot");
        } finally {
            LsfConnectionContextRegistry.clearServerHandoffs();
            registered.close();
        }
    }

    @Test
    void handoffRegistryTakesEachContextExactlyOncePerSide() {
        LsfConnectionContextRegistry.clear();
        LsfConnectionContext client = context(TransportMode.QUIC_PACKET_V2, null);
        LsfConnectionContext server = context(TransportMode.QUIC_PACKET_V2, null);
        try {
            InetSocketAddress clientEndpoint = new InetSocketAddress("127.0.0.1", 40001);
            InetSocketAddress serverEndpoint = new InetSocketAddress("127.0.0.1", 40002);
            LsfConnectionContextRegistry.registerClientLoopback(clientEndpoint, client);
            LsfConnectionContextRegistry.registerServerBackend(serverEndpoint, server);
            assertEquals(1, LsfConnectionContextRegistry.pendingClientHandoffs());
            assertEquals(1, LsfConnectionContextRegistry.pendingServerHandoffs());
            // The complete endpoint is the key: same port on another loopback address must not claim it.
            assertNull(LsfConnectionContextRegistry.takeClientLoopback(new InetSocketAddress("127.0.0.2", 40001)));
            assertSame(client, LsfConnectionContextRegistry.takeClientLoopback(clientEndpoint));
            assertNull(LsfConnectionContextRegistry.takeClientLoopback(clientEndpoint));
            assertSame(server, LsfConnectionContextRegistry.takeServerBackend(serverEndpoint));
            assertNull(LsfConnectionContextRegistry.takeServerBackend(serverEndpoint));
            assertEquals(0, LsfConnectionContextRegistry.pendingClientHandoffs());
            assertEquals(0, LsfConnectionContextRegistry.pendingServerHandoffs());
            LsfConnectionContextRegistry.registerClientLoopback(clientEndpoint, client);
            assertThrows(IllegalStateException.class, () -> LsfConnectionContextRegistry.registerClientLoopback(clientEndpoint, client));
            assertThrows(IllegalArgumentException.class, () -> LsfConnectionContextRegistry.registerClientLoopback(
                    new InetSocketAddress("127.0.0.1", 40004), context(TransportMode.TCP, null)));
            assertThrows(IllegalArgumentException.class, () -> LsfConnectionContextRegistry.registerServerBackend(
                    new InetSocketAddress("127.0.0.1", 0), server));
            assertThrows(IllegalArgumentException.class, () -> LsfConnectionContextRegistry.registerServerBackend(
                    new InetSocketAddress("192.0.2.10", 40005), server));
            assertThrows(IllegalArgumentException.class, () -> LsfConnectionContextRegistry.registerServerBackend(
                    InetSocketAddress.createUnresolved("localhost", 40006), server));
        } finally {
            LsfConnectionContextRegistry.clear();
            client.close();
            server.close();
        }
    }
}