package top.lsfstudio.quic.connection;

import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfFrameInboundLifecycleTest {
    @Test
    void relayManagedChannelInactiveDefersTransportCloseUntilExplicitContextClose() {
        AtomicInteger transportCloses = new AtomicInteger();
        LsfConnectionContext context = LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "play.example.test", 25565,
                ProtocolLimits.PACKET_TRANSPORT, transportCloses::incrementAndGet);
        context.markActive();
        context.deferTransportCloseOnChannelInactive();
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameInboundHandler(context));
        channel.close(); // triggers LsfFrameInboundHandler.channelInactive
        assertTrue(context.isClosed());
        assertEquals(0, transportCloses.get(),
                "relay-owned client context must not close its QUIC session from channelInactive");
        context.close(); // remoteAbort must still work after inactive
        assertEquals(1, transportCloses.get(),
                "explicit context.close() after channelInactive must run the transport close action");
        context.close();
        assertEquals(1, transportCloses.get(), "close action runs at most once");
        channel.finishAndReleaseAll();
    }

    @Test
    void nonRelayContextStillClosesTransportFromChannelInactiveImmediately() {
        AtomicInteger transportCloses = new AtomicInteger();
        LsfConnectionContext context = LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "play.example.test", 25565,
                ProtocolLimits.PACKET_TRANSPORT, transportCloses::incrementAndGet);
        context.markActive();
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameInboundHandler(context));
        channel.close();
        assertTrue(context.isClosed());
        assertEquals(1, transportCloses.get(),
                "server/ordinary contexts keep the original immediate channelInactive close behavior");
        channel.finishAndReleaseAll();
    }
}
