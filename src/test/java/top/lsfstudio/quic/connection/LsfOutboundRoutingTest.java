package top.lsfstudio.quic.connection;

import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfOutboundRoutingTest {
    @Test
    void bundleDelimiterAndAllChildrenStayControlUntilClosingDelimiter() {
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            // Opening delimiter.
            LsfOutboundRouting.recordSelection(channel, true, StreamType.BULK);
            assertTrue(LsfOutboundRouting.isBundleOpen(channel));
            assertEquals(StreamType.CONTROL, LsfOutboundRouting.takeSelection(channel));
            // Children with non-CONTROL classifications are forced to S0 while the bundle is open.
            LsfOutboundRouting.recordSelection(channel, false, StreamType.REALTIME);
            assertEquals(StreamType.CONTROL, LsfOutboundRouting.takeSelection(channel));
            LsfOutboundRouting.recordSelection(channel, false, StreamType.ENTITY);
            assertEquals(StreamType.CONTROL, LsfOutboundRouting.takeSelection(channel));
            LsfOutboundRouting.recordSelection(channel, false, StreamType.BULK);
            assertEquals(StreamType.CONTROL, LsfOutboundRouting.takeSelection(channel));
            // Closing delimiter is also CONTROL and closes bundle mode.
            LsfOutboundRouting.recordSelection(channel, true, StreamType.BULK);
            assertFalse(LsfOutboundRouting.isBundleOpen(channel));
            assertEquals(StreamType.CONTROL, LsfOutboundRouting.takeSelection(channel));
            // Normal classification resumes after the bundle.
            LsfOutboundRouting.recordSelection(channel, false, StreamType.REALTIME);
            assertEquals(StreamType.REALTIME, LsfOutboundRouting.takeSelection(channel));
            LsfOutboundRouting.recordSelection(channel, false, StreamType.BULK);
            assertEquals(StreamType.BULK, LsfOutboundRouting.takeSelection(channel));
            // Null/unknown classification falls back to CONTROL; no hint also means CONTROL.
            LsfOutboundRouting.recordSelection(channel, false, null);
            assertEquals(StreamType.CONTROL, LsfOutboundRouting.takeSelection(channel));
            assertEquals(StreamType.CONTROL, LsfOutboundRouting.takeSelection(channel));
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void openingDelimiterWithoutClosingKeepsFollowingPacketsOnControl() {
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            LsfOutboundRouting.recordSelection(channel, true, StreamType.REALTIME);
            assertEquals(StreamType.CONTROL, LsfOutboundRouting.takeSelection(channel));
            LsfOutboundRouting.recordSelection(channel, false, StreamType.REALTIME);
            assertEquals(StreamType.CONTROL, LsfOutboundRouting.takeSelection(channel));
            assertTrue(LsfOutboundRouting.isBundleOpen(channel));
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
