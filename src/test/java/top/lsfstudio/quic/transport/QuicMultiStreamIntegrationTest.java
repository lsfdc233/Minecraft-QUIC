package top.lsfstudio.quic.transport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.FrameStreams;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;

import java.net.InetAddress;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 2D transport/StreamInit integration over real Kwik UDP sockets. It deliberately
 * stops at Frame-level traffic (no Minecraft pipeline yet): five streams must be
 * created on one QUIC connection, explicitly initialized, grouped by connection identity,
 * and carry data on their independently sequenced logical streams.
 */
class QuicMultiStreamIntegrationTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static InetAddress loopback;
    private static QuicTls.KeyMaterial identity;

    @BeforeAll
    static void setUp() throws Exception {
        loopback = InetAddress.getByName("127.0.0.1");
        identity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));
    }

    @Test
    @Timeout(60)
    void initializesFiveStreamsOnOneConnectionGroupsThemAndRoutesFrameDataPerStream() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "multistream-test-worker");
            thread.setDaemon(true);
            return thread;
        });
        Map<QuicConnection, LsfServerStreamGroup> groups = new ConcurrentHashMap<>();
        java.util.Set<QuicConnection> closedOwners = ConcurrentHashMap.newKeySet();
        java.util.concurrent.atomic.AtomicInteger closeEvents = new java.util.concurrent.atomic.AtomicInteger();
        QuicServerTransport transport = null;
        QuicMultiStreamSession session = null;
        try {
            transport = QuicServerTransport.builder()
                    .port(0)
                    .bindAddress(loopback)
                    .alpn("lsf-test-legacy/1")
                    .keyMaterial(identity)
                    .executor(executor)
                    .streamHandler(stream -> { })
                    .additionalProtocol(QuicProtocol.ALPN_MULTI_STREAM_V2, new QuicServerTransport.ConnectionStreamHandler() {
                        @Override
                        public void accept(QuicConnection connection, QuicStream stream) {
                            LsfServerStreamGroup group = groups.computeIfAbsent(connection,
                                    c -> new LsfServerStreamGroup(c, LIMITS));
                            group.acceptStream(stream);
                        }

                        @Override
                        public void onConnectionClosed(QuicConnection connection) {
                            closedOwners.add(connection);
                            closeEvents.incrementAndGet();
                        }
                    })
                    .maxBidirectionalStreams(8)
                    .maxTotalBidirectionalStreams(8)
                    .handshakeTimeout(Duration.ofSeconds(3))
                    .idleTimeout(Duration.ofSeconds(20))
                    .start();
            QuicClientOptions options = QuicClientOptions.builder()
                    .alpn(QuicProtocol.ALPN_MULTI_STREAM_V2)
                    .connectTimeout(Duration.ofSeconds(3))
                    .idleTimeout(Duration.ofSeconds(20))
                    .build();
            session = QuicClientTransport.connectMultiStream("localhost", transport.port(), identity.pin(),
                    options, LIMITS, Duration.ofSeconds(10));
            assertTrue(session.isOpen());
            assertTrue(session.manager().isReady(), "client manager must be READY after five ACCEPTs");
            assertEquals(5, session.streams().size());
            assertEquals(Map.of(StreamType.CONTROL, 0, StreamType.REALTIME, 4, StreamType.INTERACTION, 8,
                    StreamType.ENTITY, 12, StreamType.BULK, 16), session.streamIds());

            assertEquals(1, groups.size(), "all five streams must be grouped under one QUIC connection");
            LsfServerStreamGroup group = groups.values().iterator().next();
            assertTrue(group.awaitReady(Duration.ofSeconds(5)), "server group must become READY");
            assertTrue(group.isReady());
            assertEquals(5, group.streams().size());
            assertEquals(5, group.manager().contexts().size());
            for (StreamType type : StreamType.values()) {
                assertNotNull(group.stream(type), "server missing stream " + type);
                assertEquals(session.streamId(type), group.stream(type).getStreamId());
                assertEquals(StreamType.CONTROL == type || StreamType.REALTIME == type ? 0 :
                        (type == StreamType.INTERACTION ? 1 : (type == StreamType.ENTITY ? 2 : 3)), type.defaultPriority());
            }

            // Client -> server on S4 Bulk: data frame sequence starts at 2 (handshake consumed 1).
            Frame bulk = session.router().newOutboundPacketFrame(StreamType.BULK, 0x27, new byte[]{0x27, 1, 2, 3});
            assertEquals(2L, bulk.sequence());
            assertEquals(3, bulk.priority());
            session.writeFrame(bulk);
            Frame receivedBulk = group.input(StreamType.BULK).readRequired();
            assertEquals(bulk, receivedBulk);
            assertEquals(StreamType.BULK, group.router().validateInboundData(StreamType.BULK, receivedBulk).streamType());
            assertTrue(group.manager().context(StreamType.BULK).acceptInboundSequence(receivedBulk.sequence()));
            assertFalse(group.manager().context(StreamType.BULK).acceptInboundSequence(2L), "duplicate sequence must be rejected");

            // Server -> client on S3 Entity, independently sequenced at 2 as well.
            Frame entity = group.router().newOutboundPacketFrame(StreamType.ENTITY, 0x58, new byte[]{0x58, 9});
            assertEquals(2L, entity.sequence());
            FrameStreams.writeFrameAndFlush(group.stream(StreamType.ENTITY).getOutputStream(), entity, LIMITS);
            Frame receivedEntity = session.input(StreamType.ENTITY).readRequired();
            assertEquals(entity, receivedEntity);
            assertEquals(StreamType.ENTITY, session.router().validateInboundData(StreamType.ENTITY, receivedEntity).streamType());
            assertTrue(session.manager().context(StreamType.ENTITY).acceptInboundSequence(receivedEntity.sequence()));

            // A sixth stream is allowed by transport credit (8) but must be rejected at the protocol layer.
            QuicStream extra = session.connection().createStream(true);
            Frame extraRequest = StreamInit.request(StreamType.CONTROL, session.manager().connectionNonce()).toFrame(1L);
            FrameStreams.writeFrameAndFlush(extra.getOutputStream(), extraRequest, LIMITS);
            FrameInputStream extraInput = new FrameInputStream(extra.getInputStream(), LIMITS);
            // Delay reading the structured REJECT: an immediate resetStream of the send direction
            // could otherwise discard the queued HANDSHAKE REJECT and race this assertion.
            Thread.sleep(250);
            StreamInit extraReply = StreamInit.decodeFromFrame(extraInput.readRequired());
            assertEquals(StreamInit.MessageType.REJECT, extraReply.messageType());
            assertEquals(StreamInit.Status.INVALID_STATE, extraReply.status());
            assertTrue(group.isReady(), "rejecting the extra stream must not damage the ready group");
            assertEquals(5, group.streams().size());

            // Closing the connection must fire the connection-aware close callback exactly once
            // for the owner object shared by all five stream callbacks.
            QuicConnection owner = groups.keySet().iterator().next();
            session.close();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (closeEvents.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            assertEquals(1, closeEvents.get(), "onConnectionClosed must fire once for this QUIC connection");
            assertTrue(closedOwners.contains(owner), "close callback must receive the same connection owner object");
            group.close();
            session = null;
        } finally {
            if (session != null) {
                session.close();
            }
            if (transport != null) {
                transport.close();
            }
            executor.shutdownNow();
        }
    }
}