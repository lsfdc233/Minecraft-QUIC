package top.lsfstudio.quic.server;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.server.QuicServerService.EffectiveMultiStreamConfig;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1 regression coverage for the effective multi-stream receive-buffer budget. The pure
 * package-private helper extracted from QuicServerService.start() keeps the production clamp
 * logic testable without starting an endpoint or initializing NeoForge config.
 */
class QuicServerServiceBufferConfigTest {
    private static final int STREAMS = StreamType.values().length;
    private static final int MIN_CONCURRENT = 8;
    private static final long MIB = 1024L * 1024L;
    private static final long MIN_CONNECTION = 8L * MIB;
    private static final long MAX_CONNECTION = 64L * MIB;
    private static final long MAX_STREAM = MAX_CONNECTION / STREAMS;

    @Test
    void sixteenMibStreamBufferIsClampedToSixtyFourMibOverFiveWithFullConnectionBudget() {
        EffectiveMultiStreamConfig effective =
                QuicServerService.effectiveMultiStreamConfig(true, 8, 16L * MIB, 64L * MIB);
        assertAll("16 MiB stream / 64 MiB connection multi-stream budget",
                () -> assertEquals(13_421_772L, MAX_STREAM, "64 MiB / five streams"),
                () -> assertEquals(MAX_STREAM, effective.streamBufferBytes()),
                () -> assertEquals(64L * MIB, effective.connectionBufferBytes()),
                () -> assertEquals(8, effective.maxBidirectionalStreams()),
                () -> assertTrue(effective.streamBufferBytes() <= MAX_STREAM),
                () -> assertTrue(effective.connectionBufferBytes() >= effective.streamBufferBytes() * STREAMS),
                () -> assertTrue(effective.connectionBufferBytes() <= MAX_CONNECTION));
    }

    @Test
    void worstCaseSixteenMibStreamAndFourMibConnectionStillSatisfyInvariants() {
        EffectiveMultiStreamConfig effective =
                QuicServerService.effectiveMultiStreamConfig(true, 1, 16L * MIB, 4L * MIB);
        assertEquals(8, effective.maxBidirectionalStreams());
        assertEquals(MAX_STREAM, effective.streamBufferBytes());
        assertEquals(MAX_STREAM * STREAMS, effective.connectionBufferBytes());
        assertEquals(67_108_860L, effective.connectionBufferBytes(), "5 * floor(64 MiB / 5)");
        assertTrue(effective.connectionBufferBytes() >= MIN_CONNECTION);
        assertTrue(effective.connectionBufferBytes() >= effective.streamBufferBytes() * STREAMS);
        assertTrue(effective.connectionBufferBytes() <= MAX_CONNECTION);
        assertTrue(effective.streamBufferBytes() <= MAX_STREAM);
    }

    @Test
    void multiStreamRaisesStreamCountAndConnectionFloorWithoutInflatingStreamBuffer() {
        EffectiveMultiStreamConfig effective =
                QuicServerService.effectiveMultiStreamConfig(true, 1, 1L * MIB, 4L * MIB);
        assertEquals(8, effective.maxBidirectionalStreams());
        assertEquals(1L * MIB, effective.streamBufferBytes());
        assertEquals(8L * MIB, effective.connectionBufferBytes());
    }

    @Test
    void multiStreamRaisesConnectionToFiveTimesStreamAboveTheEightMibFloor() {
        EffectiveMultiStreamConfig effective =
                QuicServerService.effectiveMultiStreamConfig(true, 8, 4L * MIB, 8L * MIB);
        assertEquals(8, effective.maxBidirectionalStreams());
        assertEquals(4L * MIB, effective.streamBufferBytes());
        assertEquals(20L * MIB, effective.connectionBufferBytes());
        assertTrue(effective.connectionBufferBytes() >= effective.streamBufferBytes() * STREAMS);
        assertTrue(effective.connectionBufferBytes() <= MAX_CONNECTION);
    }

    @Test
    void streamBufferIsOnlyClampedAboveSixtyFourMibOverFive() {
        EffectiveMultiStreamConfig atLimit =
                QuicServerService.effectiveMultiStreamConfig(true, 8, MAX_STREAM, 64L * MIB);
        assertEquals(MAX_STREAM, atLimit.streamBufferBytes());
        assertEquals(64L * MIB, atLimit.connectionBufferBytes());

        EffectiveMultiStreamConfig overLimit =
                QuicServerService.effectiveMultiStreamConfig(true, 8, MAX_STREAM + 1, 64L * MIB);
        assertEquals(MAX_STREAM, overLimit.streamBufferBytes());
        assertEquals(64L * MIB, overLimit.connectionBufferBytes());
    }

    @Test
    void legacyConfigurationsAreUnchangedWhenMultiStreamIsDisabled() {
        EffectiveMultiStreamConfig low =
                QuicServerService.effectiveMultiStreamConfig(false, 1, 16L * MIB, 4L * MIB);
        assertEquals(1, low.maxBidirectionalStreams());
        assertEquals(16L * MIB, low.streamBufferBytes());
        assertEquals(4L * MIB, low.connectionBufferBytes());

        EffectiveMultiStreamConfig high =
                QuicServerService.effectiveMultiStreamConfig(false, 8, MAX_STREAM + 1, 64L * MIB);
        assertEquals(8, high.maxBidirectionalStreams());
        assertEquals(MAX_STREAM + 1, high.streamBufferBytes());
        assertEquals(64L * MIB, high.connectionBufferBytes());
    }

    @Test
    void invariantsHoldAcrossTheConfiguredBoundaryMatrix() {
        int[] streamCounts = {1, 7, 8, 64};
        long[] streamBuffers = {65_536L, 1L * MIB, 4L * MIB, MAX_STREAM - 1, MAX_STREAM, MAX_STREAM + 1, 16L * MIB};
        long[] connectionBuffers = {131_072L, 4L * MIB, 8L * MIB, 16L * MIB, 64L * MIB};
        for (int configuredMaxStreams : streamCounts) {
            for (long configuredStream : streamBuffers) {
                for (long configuredConnection : connectionBuffers) {
                    String scenario = "maxStreams=" + configuredMaxStreams + ", stream=" + configuredStream
                            + ", connection=" + configuredConnection;
                    EffectiveMultiStreamConfig effective = QuicServerService.effectiveMultiStreamConfig(
                            true, configuredMaxStreams, configuredStream, configuredConnection);
                    assertEquals(Math.max(MIN_CONCURRENT, configuredMaxStreams),
                            effective.maxBidirectionalStreams(), scenario);
                    assertTrue(effective.streamBufferBytes() <= MAX_STREAM, scenario);
                    assertTrue(effective.streamBufferBytes() <= configuredStream, scenario);
                    assertTrue(effective.connectionBufferBytes() >= MIN_CONNECTION, scenario);
                    assertTrue(effective.connectionBufferBytes() >= effective.streamBufferBytes() * STREAMS, scenario);
                    assertTrue(effective.connectionBufferBytes() <= MAX_CONNECTION, scenario);
                    assertTrue(effective.connectionBufferBytes() >= configuredConnection, scenario);
                }
            }
        }
    }
}
