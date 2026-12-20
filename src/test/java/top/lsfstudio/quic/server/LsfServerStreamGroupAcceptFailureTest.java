package top.lsfstudio.quic.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;
import top.lsfstudio.quic.stream.LsfStreamManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * H2 regression coverage at the LsfServerStreamGroup boundary: the fifth StreamInit REQUEST
 * promotes the manager to READY before its ACCEPT is written, so a write/flush IOException
 * must close the whole group (never leave a READY manager with an incomplete handshake).
 */
class LsfServerStreamGroupAcceptFailureTest {
    private static final byte[] NONCE = MultiStreamTestSupport.NONCE;

    @Test
    @Timeout(10)
    void fifthAcceptWriteFailureClosesGroupFailsReadyFutureAndClosesConnection() throws Exception {
        assertFifthAcceptFailureClosesGroup(false);
    }

    @Test
    @Timeout(10)
    void fifthAcceptFlushFailureClosesGroupFailsReadyFutureAndClosesConnection() throws Exception {
        assertFifthAcceptFailureClosesGroup(true);
    }

    private static void assertFifthAcceptFailureClosesGroup(boolean failOnFlush) throws Exception {
        MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
        LsfServerStreamGroup group = new LsfServerStreamGroup(connection.proxy, ProtocolLimits.PACKET_TRANSPORT);
        StreamType[] types = StreamType.values();
        List<ByteArrayOutputStream> acceptedOutputs = new ArrayList<>();
        for (int i = 0; i < types.length - 1; i++) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            acceptedOutputs.add(output);
            group.acceptStream(MultiStreamTestSupport.requestStream(types[i], NONCE, output).proxy);
            assertFalse(group.isClosed());
            assertFalse(group.isReady(), "only " + (i + 1) + " of five streams are bound");
            assertFalse(group.readyFuture().isDone(), "readyFuture must wait for the fifth stream");
            assertNull(group.stream(types[types.length - 1]));
            MultiStreamTestSupport.assertAccept(output, types[i]);
        }
        assertEquals(4, group.streams().size());
        assertTrue(connection.closeCodes.isEmpty());

        MultiStreamTestSupport.FailingOutputStream failing =
                new MultiStreamTestSupport.FailingOutputStream(failOnFlush);
        group.acceptStream(MultiStreamTestSupport.requestStream(types[types.length - 1], NONCE, failing).proxy);

        assertTrue(group.isClosed(), "a failed fifth ACCEPT must close the whole group");
        assertFalse(group.isReady());
        assertTrue(group.readyFuture().isCompletedExceptionally(), "readyFuture must not stay incomplete");
        ExecutionException readyError = assertThrows(ExecutionException.class,
                () -> group.readyFuture().get(1, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, readyError.getCause());
        assertEquals(List.of(LsfServerStreamGroup.PROTOCOL_ERROR), connection.closeCodes);
        assertEquals(List.of("failed to write StreamInit ACCEPT"), connection.closeReasons);
        assertEquals(1, failing.writeAttempts.get(), "the fifth ACCEPT must be attempted exactly once");
        assertEquals(failOnFlush ? 1 : 0, failing.flushAttempts.get());
        assertEquals(LsfStreamManager.State.CLOSED, group.manager().state(),
                "the manager promoted to READY while decoding the fifth REQUEST must be closed too");

        // Late streams are rejected before any output is written and cannot recover the group.
        ByteArrayOutputStream lateOutput = new ByteArrayOutputStream();
        MultiStreamTestSupport.FakeStream late = MultiStreamTestSupport.requestStream(types[0], NONCE, lateOutput);
        group.acceptStream(late.proxy);
        assertTrue(late.aborted());
        assertEquals(0, late.inputOpens.get());
        assertEquals(0, lateOutput.size());
        assertTrue(group.readyFuture().isCompletedExceptionally());
        assertEquals(1, connection.closeCodes.size(), "close is idempotent");
    }

    @Test
    @Timeout(10)
    void eofAndTruncatedInitOnlyAbortTheirOwnStreamsAndGroupCloseStillFailsReady() throws Exception {
        MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
        LsfServerStreamGroup group = new LsfServerStreamGroup(connection.proxy, ProtocolLimits.PACKET_TRANSPORT);
        ByteArrayOutputStream controlOutput = new ByteArrayOutputStream();
        group.acceptStream(MultiStreamTestSupport.requestStream(StreamType.CONTROL, NONCE, controlOutput).proxy);
        assertFalse(group.isClosed());
        assertEquals(1, group.streams().size());
        MultiStreamTestSupport.assertAccept(controlOutput, StreamType.CONTROL);

        ByteArrayOutputStream eofOutput = new ByteArrayOutputStream();
        MultiStreamTestSupport.FakeStream eof = new MultiStreamTestSupport.FakeStream(new byte[0], eofOutput, 44);
        group.acceptStream(eof.proxy);
        assertTrue(eof.aborted(), "clean EOF before StreamInit must abort that stream");
        assertEquals(0, eofOutput.size());
        assertFalse(group.isClosed(), "faulty handshake stream must not damage the already bound stream");
        assertFalse(group.readyFuture().isDone());
        assertEquals(1, group.streams().size());
        assertTrue(connection.closeCodes.isEmpty());

        ByteArrayOutputStream truncatedOutput = new ByteArrayOutputStream();
        MultiStreamTestSupport.FakeStream truncated =
                new MultiStreamTestSupport.FakeStream(new byte[]{0x7f, 0x01, 0x02}, truncatedOutput, 48);
        group.acceptStream(truncated.proxy);
        assertTrue(truncated.aborted(), "truncated first frame must abort that stream");
        assertEquals(0, truncatedOutput.size());
        assertFalse(group.isClosed());
        assertFalse(group.readyFuture().isDone());
        assertEquals(1, group.streams().size());
        assertTrue(connection.closeCodes.isEmpty());

        group.close();
        assertTrue(group.isClosed());
        assertTrue(group.readyFuture().isCompletedExceptionally());
        assertEquals(List.of(0L), connection.closeCodes);
        assertEquals(List.of("server stream group closed"), connection.closeReasons);
    }
}
