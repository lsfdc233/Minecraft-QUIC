package top.lsfstudio.quic.connection;

import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.AttributeKey;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.QuicConfig;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.stream.LsfStreamManager;
import top.lsfstudio.quic.stream.LsfStreamRouter;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 5D contract tests for the server-side semantic address projection. The Mixin itself is
 * only transformed in a real Minecraft runtime; these tests exercise the exact decision/lookup
 * seam it calls and the reflective field write against the real NeoForge 1.21.1 Connection
 * class on the test classpath, plus an EmbeddedChannel running the real one-shot handoff.
 */
class LsfAddressProjectionTest {
    private static final byte[] NONCE = new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    @AfterEach
    void clearHandoffs() {
        LsfConnectionContextRegistry.clear();
    }

    private static LsfConnectionContext activeSingle(InetSocketAddress peer) {
        LsfConnectionContext context = LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "backend.internal", 25565, ProtocolLimits.DEFAULT, null, peer);
        context.markActive();
        return context;
    }

    private static LsfConnectionContext activeMulti(InetSocketAddress peer) {
        LsfStreamManager manager = new LsfStreamManager(LsfStreamManager.Role.CLIENT, NONCE, ProtocolLimits.PACKET_TRANSPORT);
        LsfConnectionContext context = LsfConnectionContext.negotiatingMultiStream(
                "backend.internal", 25565, ProtocolLimits.PACKET_TRANSPORT, new LsfStreamRouter(manager), null, peer);
        context.markActive();
        return context;
    }

    @SuppressWarnings("unchecked")
    private static AttributeKey<LsfConnectionContext> contextKey() throws Exception {
        Field field = LsfPacketPipeline.class.getDeclaredField("CONTEXT_KEY");
        field.setAccessible(true);
        return (AttributeKey<LsfConnectionContext>) field.get(null);
    }

    private static void attachChannel(Connection connection, EmbeddedChannel channel) throws Exception {
        Field field = Connection.class.getDeclaredField("channel");
        field.setAccessible(true);
        field.set(connection, channel);
    }

    private static void setAddressField(Connection connection, SocketAddress address) throws Exception {
        Field field = Connection.class.getDeclaredField("address");
        field.setAccessible(true);
        field.set(connection, address);
    }

    private static EmbeddedChannel channelWithRemote(SocketAddress remote) {
        EmbeddedChannel channel = new EmbeddedChannel() {
            @Override
            public SocketAddress remoteAddress() {
                return remote;
            }
        };
        channel.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
        channel.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());
        return channel;
    }

    @Test
    void candidateRequiresActivePacketAwareContextWithObservedPeer() {
        InetSocketAddress peer = new InetSocketAddress("203.0.113.17", 42424);
        assertNull(LsfAddressProjection.projectionCandidate(null));

        LsfConnectionContext legacy = LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "backend.internal", 25565, ProtocolLimits.DEFAULT, null);
        legacy.markActive();
        assertNull(LsfAddressProjection.projectionCandidate(legacy), "a client/legacy context has no observed peer");
        legacy.close();

        LsfConnectionContext single = activeSingle(peer);
        assertSame(peer, LsfAddressProjection.projectionCandidate(single));
        single.close();

        LsfConnectionContext multi = activeMulti(peer);
        assertSame(peer, LsfAddressProjection.projectionCandidate(multi));
        multi.close();

        LsfConnectionContext negotiating = LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "backend.internal", 25565, ProtocolLimits.DEFAULT, null, peer);
        assertNull(LsfAddressProjection.projectionCandidate(negotiating), "NEGOTIATING context is not usable yet");
        negotiating.markActive();
        negotiating.close();
        assertNull(LsfAddressProjection.projectionCandidate(negotiating), "CLOSED context is never projected");

        LsfConnectionContext rawWithPeer = LsfConnectionContext.negotiating(
                TransportMode.QUIC_TUNNEL_V1, "backend.internal", 25565, ProtocolLimits.DEFAULT, null, peer);
        rawWithPeer.markActive();
        assertNull(LsfAddressProjection.projectionCandidate(rawWithPeer), "the /1 raw tunnel is not packet-aware");
        rawWithPeer.close();

        LsfConnectionContext tcpWithPeer = LsfConnectionContext.negotiating(
                TransportMode.TCP, "backend.internal", 25565, ProtocolLimits.DEFAULT, null, peer);
        tcpWithPeer.markActive();
        assertNull(LsfAddressProjection.projectionCandidate(tcpWithPeer), "plain TCP is never projected");
        tcpWithPeer.close();
    }

    @Test
    void candidateDefensivelyRejectsUnresolvedPeer() throws Exception {
        LsfConnectionContext context = activeSingle(new InetSocketAddress("203.0.113.18", 42425));
        Field remote = LsfConnectionContext.class.getDeclaredField("remoteAddress");
        remote.setAccessible(true);
        remote.set(context, InetSocketAddress.createUnresolved("attacker.invalid", 12345));
        assertNull(LsfAddressProjection.projectionCandidate(context));
        context.close();
    }

    @Test
    void realHandoffInstallThenProjectionWorksForSingleAndMultiStreamContexts() throws Exception {
        for (TransportMode mode : List.of(TransportMode.QUIC_PACKET_V2, TransportMode.QUIC_MULTISTREAM_V2)) {
            boolean multi = mode.isMultiStream();
            InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", multi ? 42102 : 42101);
            InetSocketAddress peer = new InetSocketAddress("203.0.113.29", multi ? 45455 : 45454);
            LsfConnectionContext context = multi ? activeMulti(peer) : activeSingle(peer);
            EmbeddedChannel channel = channelWithRemote(endpoint);
            Connection connection = new Connection(PacketFlow.SERVERBOUND);
            attachChannel(connection, channel);
            try {
                LsfConnectionContextRegistry.registerServerBackend(endpoint, context);
                LsfPacketPipeline.onChannelActive(connection);
                assertSame(context, LsfPacketPipeline.context(channel), "the real one-shot handoff installs its context");
                assertEquals(0, LsfConnectionContextRegistry.pendingServerHandoffs());
                // The physical Netty remote address remains the loopback backend endpoint.
                assertSame(endpoint, channel.remoteAddress());
                assertTrue(LsfAddressProjection.project(connection));
                assertSame(peer, connection.getRemoteAddress());
                assertSame(endpoint, channel.remoteAddress(), "raw channel.remoteAddress() is never rewritten");
                assertTrue(connection.getLoggableAddress(true).contains("203.0.113.29"),
                        "loggable address reads Connection.address and now sees the observed peer");
                channel.finishAndReleaseAll();
                assertTrue(context.isClosed(), "closing the channel closes the installed context");
            } finally {
                if (!context.isClosed()) {
                    context.close();
                }
                if (channel.isOpen()) {
                    channel.finishAndReleaseAll();
                }
            }
        }
    }

    @Test
    void ordinaryLoopbackConnectionWithoutMatchingHandoffIsNeverModified() throws Exception {
        InetSocketAddress pendingEndpoint = new InetSocketAddress("127.0.0.1", 43001);
        InetSocketAddress otherLoopbackEndpoint = new InetSocketAddress("127.0.0.1", 43002);
        InetSocketAddress peer = new InetSocketAddress("203.0.113.30", 46000);
        LsfConnectionContext context = activeSingle(peer);
        EmbeddedChannel channel = channelWithRemote(otherLoopbackEndpoint);
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        attachChannel(connection, channel);
        setAddressField(connection, otherLoopbackEndpoint);
        try {
            LsfConnectionContextRegistry.registerServerBackend(pendingEndpoint, context);
            LsfPacketPipeline.onChannelActive(connection);
            assertNull(LsfPacketPipeline.context(channel), "another loopback endpoint must not take the pending handoff");
            assertEquals(1, LsfConnectionContextRegistry.pendingServerHandoffs(), "the one-shot handoff stays pending");
            assertNull(LsfAddressProjection.observedRemoteAddress(connection));
            assertFalse(LsfAddressProjection.project(connection));
            assertSame(otherLoopbackEndpoint, connection.getRemoteAddress(), "ordinary TCP address is unchanged");
        } finally {
            context.close();
            if (channel.isOpen()) {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void plainConnectionWithoutContextAndClientboundConnectionAreNeverProjected() throws Exception {
        Connection plain = new Connection(PacketFlow.SERVERBOUND);
        EmbeddedChannel plainChannel = new EmbeddedChannel();
        attachChannel(plain, plainChannel);
        try {
            assertNull(LsfAddressProjection.observedRemoteAddress(plain));
            assertFalse(LsfAddressProjection.project(plain));
            assertNull(plain.getRemoteAddress());
        } finally {
            plainChannel.finishAndReleaseAll();
        }

        InetSocketAddress peer = new InetSocketAddress("203.0.113.31", 46001);
        LsfConnectionContext context = activeSingle(peer);
        EmbeddedChannel clientChannel = channelWithRemote(new InetSocketAddress("127.0.0.1", 43003));
        Connection clientbound = new Connection(PacketFlow.CLIENTBOUND);
        attachChannel(clientbound, clientChannel);
        clientChannel.attr(contextKey()).set(context);
        try {
            assertNull(LsfAddressProjection.observedRemoteAddress(clientbound), "projection is server-side only");
            assertFalse(LsfAddressProjection.project(clientbound));
            assertNull(clientbound.getRemoteAddress());
        } finally {
            context.close();
            clientChannel.finishAndReleaseAll();
        }
    }

    @Test
    void activeContextLookupWinsOverLaterAddressWritesAndStopsAfterClose() throws Exception {
        InetSocketAddress peer = new InetSocketAddress("203.0.113.32", 46002);
        InetSocketAddress spoofed = new InetSocketAddress("203.0.113.250", 5555);
        LsfConnectionContext context = activeSingle(peer);
        EmbeddedChannel channel = channelWithRemote(new InetSocketAddress("127.0.0.1", 43004));
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        attachChannel(connection, channel);
        channel.attr(contextKey()).set(context);
        try {
            assertTrue(LsfAddressProjection.project(connection));
            assertSame(peer, connection.getRemoteAddress());
            // Simulate a later Youer proxy-forwarding write to the public address field.
            setAddressField(connection, spoofed);
            // The Mixin's HEAD lookup (require=0) uses this seam to keep logical reads on the observed peer
            // while the context is active; after close it falls through to the normal getter.
            assertSame(peer, LsfAddressProjection.observedRemoteAddress(connection));
            context.close();
            assertNull(LsfAddressProjection.observedRemoteAddress(connection));
        } finally {
            context.close();
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void projectionConfigIsAnEnabledServerOptOut() {
        assertEquals(List.of("server", "project_remote_address"), QuicConfig.SERVER_PROJECT_REMOTE_ADDRESS.getPath());
        assertEquals(Boolean.TRUE, QuicConfig.SERVER_PROJECT_REMOTE_ADDRESS.getDefault());
    }
}

