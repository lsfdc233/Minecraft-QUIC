package top.lsfstudio.quic.stream;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfStreamManagerTest {
    private static final byte[] NONCE = new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
    private static final byte[] OTHER_NONCE = new byte[]{9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9};
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;

    private static LsfStreamManager manager(LsfStreamManager.Role role) {
        return new LsfStreamManager(role, NONCE, LIMITS);
    }

    @Test
    void clientOpensFiveStreamsInOrderAndBecomesReadyAfterFifthAccept() {
        LsfStreamManager client = manager(LsfStreamManager.Role.CLIENT);
        assertEquals(LsfStreamManager.State.INITIALIZING, client.state());
        assertFalse(client.isReady());
        StreamType[] order = {StreamType.CONTROL, StreamType.REALTIME, StreamType.INTERACTION, StreamType.ENTITY, StreamType.BULK};
        for (int i = 0; i < order.length; i++) {
            StreamType type = order[i];
            Frame request = client.beginClientStream(type);
            assertEquals(FrameType.HANDSHAKE, request.frameType());
            assertEquals(type, request.streamType());
            assertEquals(type.defaultPriority(), request.priority());
            assertEquals(1L, request.sequence());
            assertEquals(0, request.packetId());
            assertEquals(Frame.DEPENDENCY_NONE, request.dependency());
            StreamInit decoded = StreamInit.decodeFromFrame(request);
            assertEquals(StreamInit.MessageType.REQUEST, decoded.messageType());
            assertEquals(type, decoded.streamType());
            assertTrue(Arrays.equals(NONCE, decoded.connectionNonce()));
            assertEquals(LsfStreamContext.State.INITIALIZING, client.context(type).state());
            assertFalse(client.isReady(), "must not be READY before all five streams are accepted");

            Frame accept = StreamInit.accept(type, NONCE).toFrame(1L);
            assertTrue(client.acceptServerResponse(type, accept));
            assertEquals(LsfStreamContext.State.OPEN, client.context(type).state());
            assertEquals(2L, client.context(type).expectedInboundSequence());
            assertEquals(i == order.length - 1, client.isReady(), "READY must appear exactly after the fifth accept");
        }
        assertEquals(LsfStreamManager.State.READY, client.state());
        assertEquals(2L, client.context(StreamType.CONTROL).allocateOutboundSequence());
        assertEquals(2L, client.context(StreamType.BULK).allocateOutboundSequence());
        assertThrows(IllegalStateException.class, () -> client.beginClientStream(StreamType.CONTROL));
        client.close();
        assertEquals(LsfStreamManager.State.CLOSED, client.state());
        assertTrue(client.contexts().stream().allMatch(c -> c.state() == LsfStreamContext.State.CLOSED));
        client.close();
    }

    @Test
    void serverAcceptsFiveRequestsRepliesWithAcceptAndRejectsDuplicateAndExtraStreams() {
        LsfStreamManager server = manager(LsfStreamManager.Role.SERVER);
        for (StreamType type : StreamType.values()) {
            Frame request = StreamInit.request(type, NONCE).toFrame(1L);
            Frame reply = server.handleServerRequest(request);
            StreamInit replyMessage = StreamInit.decodeFromFrame(reply);
            assertEquals(StreamInit.MessageType.ACCEPT, replyMessage.messageType());
            assertEquals(StreamInit.Status.OK, replyMessage.status());
            assertEquals(type, replyMessage.streamType());
            assertEquals(1L, reply.sequence());
            assertEquals(type, reply.streamType());
            assertEquals(type.defaultPriority(), reply.priority());
            assertEquals(LsfStreamContext.State.OPEN, server.context(type).state());
            assertEquals(2L, server.context(type).expectedInboundSequence());
            if (type == StreamType.CONTROL) {
                // While the group is still INITIALIZING, a duplicate type gets the specific ALREADY_BOUND reject.
                Frame duplicate = StreamInit.request(StreamType.CONTROL, NONCE).toFrame(1L);
                Frame duplicateReply = server.handleServerRequest(duplicate);
                assertEquals(StreamInit.Status.ALREADY_BOUND, StreamInit.decodeFromFrame(duplicateReply).status());
                assertEquals(LsfStreamContext.State.OPEN, server.context(StreamType.CONTROL).state());
                assertEquals(2L, server.context(StreamType.CONTROL).expectedInboundSequence());
            }
        }
        assertTrue(server.isReady());
        // Data sequence starts at 2 in each direction after the handshake consumed sequence 1.
        assertEquals(2L, server.context(StreamType.CONTROL).allocateOutboundSequence());
        // After all five types are bound, any additional StreamInit is rejected as INVALID_STATE.
        Frame extra = StreamInit.request(StreamType.CONTROL, NONCE).toFrame(1L);
        Frame extraReply = server.handleServerRequest(extra);
        assertEquals(StreamInit.Status.INVALID_STATE, StreamInit.decodeFromFrame(extraReply).status());
        server.close();
    }

    @Test
    void serverRejectsWrongNonceWithoutConsumingTheStreamSlot() {
        LsfStreamManager server = manager(LsfStreamManager.Role.SERVER);
        Frame bad = StreamInit.request(StreamType.REALTIME, OTHER_NONCE).toFrame(1L);
        Frame badReply = server.handleServerRequest(bad);
        assertEquals(StreamInit.Status.NONCE_MISMATCH, StreamInit.decodeFromFrame(badReply).status());
        assertEquals(LsfStreamContext.State.NEW, server.context(StreamType.REALTIME).state());
        Frame good = StreamInit.request(StreamType.REALTIME, NONCE).toFrame(1L);
        Frame goodReply = server.handleServerRequest(good);
        assertEquals(StreamInit.MessageType.ACCEPT, StreamInit.decodeFromFrame(goodReply).messageType());
        assertEquals(LsfStreamContext.State.OPEN, server.context(StreamType.REALTIME).state());
        server.close();
    }

    @Test
    void clientRejectIsolatesOnlyThatStreamAndNeverBecomesReady() {
        LsfStreamManager client = manager(LsfStreamManager.Role.CLIENT);
        Frame begin = client.beginClientStream(StreamType.REALTIME);
        assertEquals(1L, begin.sequence());
        assertFalse(client.acceptServerResponse(StreamType.REALTIME,
                StreamInit.reject(StreamType.REALTIME, NONCE, StreamInit.Status.INTERNAL_ERROR).toFrame(1L)));
        assertEquals(LsfStreamContext.State.REJECTED, client.context(StreamType.REALTIME).state());
        assertFalse(client.isReady());
        assertEquals(StreamType.CONTROL, StreamType.CONTROL);
        assertEquals(LsfStreamContext.State.NEW, client.context(StreamType.CONTROL).state());
        assertThrows(IllegalStateException.class, () -> client.acceptServerResponse(StreamType.REALTIME,
                StreamInit.accept(StreamType.REALTIME, NONCE).toFrame(1L)));
        assertThrows(IllegalStateException.class, () -> client.context(StreamType.REALTIME).allocateOutboundSequence());
        client.close();
    }

    @Test
    void malformedOrMismatchedResponsesAreRejectedWithoutOpeningTheStream() {
        LsfStreamManager client = manager(LsfStreamManager.Role.CLIENT);
        client.beginClientStream(StreamType.INTERACTION);
        assertThrows(IllegalArgumentException.class, () -> client.acceptServerResponse(StreamType.INTERACTION,
                StreamInit.accept(StreamType.ENTITY, NONCE).toFrame(1L)));
        assertThrows(IllegalArgumentException.class, () -> client.acceptServerResponse(StreamType.INTERACTION,
                StreamInit.accept(StreamType.INTERACTION, OTHER_NONCE).toFrame(1L)));
        assertThrows(IllegalArgumentException.class, () -> client.acceptServerResponse(StreamType.INTERACTION,
                StreamInit.request(StreamType.INTERACTION, NONCE).toFrame(1L)));
        assertEquals(LsfStreamContext.State.INITIALIZING, client.context(StreamType.INTERACTION).state());
        client.close();
        assertThrows(IllegalStateException.class, () -> client.beginClientStream(StreamType.CONTROL));

        LsfStreamManager server = manager(LsfStreamManager.Role.SERVER);
        assertThrows(IllegalArgumentException.class, () -> server.handleServerRequest(
                StreamInit.accept(StreamType.CONTROL, NONCE).toFrame(1L)));
        assertThrows(IllegalArgumentException.class, () -> server.handleServerRequest(
                StreamInit.request(StreamType.CONTROL, NONCE).toFrame(2L)));
        server.close();
    }

    @Test
    void closingOneStreamDoesNotCloseTheOthersOrTheManager() {
        LsfStreamManager server = manager(LsfStreamManager.Role.SERVER);
        for (StreamType type : StreamType.values()) {
            server.handleServerRequest(StreamInit.request(type, NONCE).toFrame(1L));
        }
        assertTrue(server.isReady());
        server.closeStream(StreamType.ENTITY);
        assertEquals(LsfStreamContext.State.CLOSED, server.context(StreamType.ENTITY).state());
        for (StreamType type : StreamType.values()) {
            if (type != StreamType.ENTITY) {
                assertEquals(LsfStreamContext.State.OPEN, server.context(type).state(), type.toString());
            }
        }
        assertFalse(server.isReady());
        assertEquals(LsfStreamManager.State.READY, server.state());
        server.close();
        assertEquals(LsfStreamManager.State.CLOSED, server.state());
        assertTrue(server.contexts().stream().allMatch(c -> c.state() == LsfStreamContext.State.CLOSED));
    }

    @Test
    void streamsHaveIndependentSequencesAndWrapWithoutUsingZero() throws Exception {
        LsfStreamManager client = manager(LsfStreamManager.Role.CLIENT);
        for (StreamType type : StreamType.values()) {
            client.beginClientStream(type);
            client.acceptServerResponse(type, StreamInit.accept(type, NONCE).toFrame(1L));
        }
        assertEquals(2L, client.context(StreamType.CONTROL).allocateOutboundSequence());
        assertEquals(2L, client.context(StreamType.ENTITY).allocateOutboundSequence());
        assertEquals(3L, client.context(StreamType.CONTROL).allocateOutboundSequence());
        assertTrue(client.context(StreamType.CONTROL).acceptInboundSequence(2L));
        assertFalse(client.context(StreamType.CONTROL).acceptInboundSequence(4L));
        assertTrue(client.context(StreamType.CONTROL).acceptInboundSequence(3L));
        assertTrue(client.context(StreamType.BULK).acceptInboundSequence(2L));
        forceAtomic(client.context(StreamType.REALTIME), "nextOutboundSequence", Frame.MAX_UINT32);
        assertEquals(Frame.MAX_UINT32, client.context(StreamType.REALTIME).allocateOutboundSequence());
        assertEquals(1L, client.context(StreamType.REALTIME).allocateOutboundSequence());
        forceAtomic(client.context(StreamType.REALTIME), "expectedInboundSequence", Frame.MAX_UINT32);
        assertTrue(client.context(StreamType.REALTIME).acceptInboundSequence(Frame.MAX_UINT32));
        assertTrue(client.context(StreamType.REALTIME).acceptInboundSequence(1L));
        client.close();
    }

    private static void forceAtomic(LsfStreamContext context, String fieldName, long value) throws Exception {
        Field field = LsfStreamContext.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        ((AtomicLong) field.get(context)).set(value);
    }

    @Test
    void constructorAndRoleChecksRejectInvalidUsage() {
        assertThrows(IllegalArgumentException.class, () -> new LsfStreamManager(LsfStreamManager.Role.CLIENT, new byte[15], LIMITS));
        assertThrows(NullPointerException.class, () -> new LsfStreamManager(null, NONCE, LIMITS));
        assertThrows(NullPointerException.class, () -> new LsfStreamManager(LsfStreamManager.Role.CLIENT, NONCE, null));
        LsfStreamManager client = manager(LsfStreamManager.Role.CLIENT);
        assertThrows(NullPointerException.class, () -> client.context(null));
        assertThrows(IllegalStateException.class, () -> client.context(StreamType.CONTROL).allocateOutboundSequence());
        assertThrows(IllegalStateException.class, () -> client.handleServerRequest(StreamInit.request(StreamType.CONTROL, NONCE).toFrame(1L)));
        assertEquals(5, client.contexts().size());
        LsfStreamManager server = manager(LsfStreamManager.Role.SERVER);
        assertThrows(IllegalStateException.class, () -> server.beginClientStream(StreamType.CONTROL));
    }
}