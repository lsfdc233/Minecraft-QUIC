package top.lsfstudio.quic.protocol.v2;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamInitTest {
    private static final byte[] NONCE = HexFormat.of().parseHex("000102030405060708090a0b0c0d0e0f");

    @Test
    void encodesTheDocumentedFixedWireLayout() {
        StreamInit request = StreamInit.request(StreamType.BULK, NONCE);
        assertEquals("4c53494e01010204000102030405060708090a0b0c0d0e0f00", HexFormat.of().formatHex(request.encode()));
        assertEquals(25, request.encode().length);
        assertEquals(StreamInit.MessageType.REQUEST, request.messageType());
        assertEquals(StreamType.BULK, request.streamType());
        assertEquals(StreamInit.Status.OK, request.status());
        assertArrayEquals(NONCE, request.connectionNonce());
    }

    @Test
    void roundTripsEveryStreamTypeAndResponseKind() {
        for (StreamType type : StreamType.values()) {
            StreamInit request = StreamInit.request(type, NONCE);
            assertEquals(request, StreamInit.decode(request.encode()));
            StreamInit accept = StreamInit.accept(type, NONCE);
            assertEquals(accept, StreamInit.decode(accept.encode()));
            StreamInit reject = StreamInit.reject(type, NONCE, StreamInit.Status.ALREADY_BOUND);
            assertEquals(reject, StreamInit.decode(reject.encode()));
            assertEquals(StreamInit.MessageType.ACCEPT, accept.messageType());
            assertEquals(StreamInit.MessageType.REJECT, reject.messageType());
        }
    }

    @Test
    void convertsToHandshakeFrameWithFixedFieldsAndValidatesOnDecode() {
        StreamInit accept = StreamInit.accept(StreamType.INTERACTION, NONCE);
        Frame frame = accept.toFrame(1L);
        assertEquals(FrameType.HANDSHAKE, frame.frameType());
        assertEquals(StreamType.INTERACTION, frame.streamType());
        assertEquals(StreamType.INTERACTION.defaultPriority(), frame.priority());
        assertEquals(1L, frame.sequence());
        assertEquals(Frame.DEPENDENCY_NONE, frame.dependency());
        assertEquals(0, frame.packetId());
        assertEquals(accept, StreamInit.decodeFromFrame(frame));

        assertThrows(IllegalArgumentException.class, () -> StreamInit.decodeFromFrame(accept.toFrame(2L)));
        Frame wrongPriority = new Frame(FrameType.HANDSHAKE, 0, StreamType.INTERACTION, 0, 1L, 0, 0, accept.encode());
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decodeFromFrame(wrongPriority));
        Frame wrongStreamType = new Frame(FrameType.HANDSHAKE, 0, StreamType.BULK, StreamType.BULK.defaultPriority(), 1L, 0, 0, accept.encode());
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decodeFromFrame(wrongStreamType));
        Frame badPacketId = new Frame(FrameType.HANDSHAKE, 0, StreamType.INTERACTION, 1, 1L, 0, 7, accept.encode());
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decodeFromFrame(badPacketId));
        Frame badDependency = new Frame(FrameType.HANDSHAKE, 0, StreamType.INTERACTION, 1, 1L, 9, 0, accept.encode());
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decodeFromFrame(badDependency));
        Frame ping = new Frame(FrameType.PING, 0, StreamType.CONTROL, 0, 1L, 0, 0, new byte[0]);
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decodeFromFrame(ping));
    }

    @Test
    void rejectsMalformedPayloads() {
        byte[] good = StreamInit.request(StreamType.CONTROL, NONCE).encode();
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(Arrays.copyOf(good, 24)));
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(Arrays.copyOf(good, 26)));
        byte[] badMagic = good.clone(); badMagic[0] = 0;
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(badMagic));
        byte[] badInit = good.clone(); badInit[4] = 2;
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(badInit));
        byte[] badMessage = good.clone(); badMessage[5] = 9;
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(badMessage));
        byte[] badFrameVersion = good.clone(); badFrameVersion[6] = 3;
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(badFrameVersion));
        byte[] badStreamType = good.clone(); badStreamType[7] = 9;
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(badStreamType));
        byte[] badStatus = good.clone(); badStatus[24] = 99;
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(badStatus));
        byte[] requestWithError = good.clone(); requestWithError[24] = 1;
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(requestWithError));
        byte[] rejectOk = StreamInit.reject(StreamType.CONTROL, NONCE, StreamInit.Status.INVALID_STATE).encode().clone();
        rejectOk[24] = 0;
        assertThrows(IllegalArgumentException.class, () -> StreamInit.decode(rejectOk));
    }

    @Test
    void validatesConstructorArgumentsAndDefensivelyCopiesNonce() {
        assertThrows(IllegalArgumentException.class, () -> StreamInit.request(StreamType.CONTROL, new byte[15]));
        assertThrows(IllegalArgumentException.class, () -> StreamInit.reject(StreamType.CONTROL, NONCE, StreamInit.Status.OK));
        assertThrows(NullPointerException.class, () -> StreamInit.accept(null, NONCE));
        StreamInit message = StreamInit.request(StreamType.REALTIME, NONCE);
        byte[] exposed = message.connectionNonce();
        exposed[0] = 99;
        assertEquals(0, message.connectionNonce()[0], "connectionNonce() must return a defensive copy");
        assertEquals(message, StreamInit.request(StreamType.REALTIME, NONCE));
        assertEquals(message.hashCode(), StreamInit.request(StreamType.REALTIME, NONCE).hashCode());
        assertNotEquals(message, StreamInit.request(StreamType.ENTITY, NONCE));
        assertTrue(StreamType.BULK.defaultPriority() == 3 && StreamType.CONTROL.defaultPriority() == 0);
    }
}