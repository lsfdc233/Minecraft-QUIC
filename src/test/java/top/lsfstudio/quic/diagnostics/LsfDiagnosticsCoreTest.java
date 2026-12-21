package top.lsfstudio.quic.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.connection.LsfConnectionContext;
import top.lsfstudio.quic.connection.TransportMode;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.transport.QuicSecurityException;
import top.lsfstudio.quic.transport.QuicTransportException;
import top.lsfstudio.quic.transport.SecurityFailureReason;
import top.lsfstudio.quic.transport.TransportFailureKind;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Phase 5A registry/snapshot/reconnect tests plus Phase 5C format and permission logic tests. */
class LsfDiagnosticsCoreTest {
    @BeforeEach
    void resetBefore() {
        LsfDiagnosticsManager.resetForTests();
    }

    @AfterEach
    void resetAfter() {
        LsfDiagnosticsManager.resetForTests();
    }

    private static LsfConnectionContext context(String host, int port) {
        return LsfConnectionContext.negotiating(TransportMode.QUIC_PACKET_V2, host, port,
                ProtocolLimits.DEFAULT, null);
    }

    private static LsfRelayMetrics relay(long outFrames, long outBytes, long inFrames, long inBytes,
                                         long queuedBytes, long queuedFrames,
                                         long spillPendingBytes, long spillPendingFrames) {
        LsfStreamMetrics[] streams = new LsfStreamMetrics[StreamType.values().length];
        for (StreamType type : StreamType.values()) {
            streams[type.ordinal()] = LsfStreamMetrics.empty(type);
        }
        long dependencyPending = spillPendingBytes > 0L ? 1L : 0L;
        streams[StreamType.REALTIME.ordinal()] = new LsfStreamMetrics(StreamType.REALTIME,
                queuedBytes, queuedFrames, 5_000_000L, 1L, 30L, true, 123L, 4L,
                spillPendingBytes, spillPendingFrames, dependencyPending, outFrames, outBytes, inFrames, inBytes);
        long spillFileBytes = spillPendingBytes > 0 ? spillPendingBytes + 11 : 0L;
        return new LsfRelayMetrics(spillPendingBytes > 0, outFrames, outBytes, inFrames, inBytes,
                queuedBytes, queuedFrames, 5_000_000L, 1L, 30L, 4L,
                spillPendingBytes, spillPendingFrames, spillFileBytes, spillPendingBytes,
                1L, spillPendingBytes, 1L, spillPendingBytes, 0L, 0L, dependencyPending, dependencyPending, List.of(streams));
    }

    private static LsfQuicStats quic(int smoothedRtt, long lost, long sent) {
        return new LsfQuicStats(true, smoothedRtt, 3, 10, lost, sent, 7, 1000L, 800L, 95.5d);
    }

    @Test
    void snapshotSeparatesConcurrentConnectionsAndAggregatesTotals() {
        LsfConnectionContext a = context("alpha.example.test", 25565);
        LsfConnectionContext b = context("beta.example.test", 25566);
        LsfConnectionMetrics metricsA = LsfDiagnosticsManager.attachContext(a, LsfRole.CLIENT);
        LsfConnectionMetrics metricsB = LsfDiagnosticsManager.attachContext(b, LsfRole.SERVER);
        LsfRelayMetrics relayA = relay(3, 300, 2, 200, 123, 2, 77, 1);
        LsfRelayMetrics relayB = relay(1, 50, 4, 400, 0, 0, 0, 0);
        metricsA.attachRelay(() -> relayA);
        metricsA.attachQuicStats(() -> quic(12, 2, 40));
        metricsB.attachRelay(() -> relayB);
        metricsB.attachQuicStats(() -> quic(44, 0, 9));

        a.markActive();
        b.markActive();

        LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
        assertEquals(2, snapshot.activeConnections());
        assertEquals(2L, snapshot.totalConnectionsCreated());
        assertEquals(0L, snapshot.totalConnectionsClosed());
        LsfConnectionSnapshot first = snapshot.connections().get(0);
        LsfConnectionSnapshot second = snapshot.connections().get(1);
        assertEquals(a.id(), first.id());
        assertEquals(b.id(), second.id());
        assertEquals(LsfRole.CLIENT, first.role());
        assertEquals(LsfRole.SERVER, second.role());
        assertEquals("ACTIVE", first.state());
        assertEquals("alpha.example.test", first.targetHost());
        assertEquals(25565, first.targetPort());
        assertEquals("beta.example.test", second.targetHost());
        assertEquals(25566, second.targetPort());
        assertEquals(12, first.quic().smoothedRttMillis());
        assertEquals(44, second.quic().smoothedRttMillis());
        assertEquals(3L, first.relay().outboundFrames());
        assertEquals(1L, second.relay().outboundFrames());
        assertEquals(123L, first.relay().queuedBytes());
        assertEquals(0L, second.relay().queuedBytes());
        assertEquals(77L, first.relay().spillPendingBytes());
        assertEquals(0L, second.relay().spillPendingBytes());
        assertEquals(1L, first.relay().stream(StreamType.REALTIME).spillPendingFrames());
        assertEquals(0L, first.relay().stream(StreamType.BULK).spillPendingFrames());
        assertEquals(3L + 1L, snapshot.totalFramesSent());
        assertEquals(300L + 50L, snapshot.totalBytesSent());
        assertEquals(2L + 4L, snapshot.totalFramesReceived());
        assertEquals(200L + 400L, snapshot.totalBytesReceived());
        assertEquals(123L, snapshot.totalQueuedBytes());
        assertEquals(2L, snapshot.totalQueuedFrames());
        assertEquals(77L, snapshot.totalSpillPendingBytes());
        assertEquals(1L, snapshot.totalSpillPendingFrames());
        assertEquals(88L, snapshot.totalSpillFileBytes());
        assertEquals(1L, snapshot.totalDependencyPending());
        assertEquals(4L + 4L, snapshot.totalScheduledFrames());
        a.close();
        b.close();
    }

    @Test
    void closingOneContextRemovesOnlyItsOwnEntryAndCountsOnce() {
        LsfConnectionContext a = context("alpha.example.test", 25565);
        LsfConnectionContext b = context("beta.example.test", 25565);
        LsfConnectionMetrics metricsA = LsfDiagnosticsManager.attachContext(a, LsfRole.CLIENT);
        LsfDiagnosticsManager.attachContext(b, LsfRole.CLIENT);
        assertSame(metricsA, LsfDiagnosticsManager.metricsFor(a.id()));
        a.markActive();
        b.markActive();
        assertEquals(2, LsfDiagnosticsManager.snapshot().activeConnections());

        a.close();
        LsfTransportMetrics afterFirstClose = LsfDiagnosticsManager.snapshot();
        assertEquals(1, afterFirstClose.activeConnections());
        assertEquals(b.id(), afterFirstClose.connections().get(0).id());
        assertEquals(2L, afterFirstClose.totalConnectionsCreated());
        assertEquals(1L, afterFirstClose.totalConnectionsClosed());
        assertNull(LsfDiagnosticsManager.metricsFor(a.id()));

        a.close();
        assertEquals(1L, LsfDiagnosticsManager.snapshot().totalConnectionsClosed(),
                "a repeated close must not double count");
        b.close();
        LsfTransportMetrics empty = LsfDiagnosticsManager.snapshot();
        assertEquals(0, empty.activeConnections());
        assertEquals(2L, empty.totalConnectionsClosed());
    }

    @Test
    void contextStateTransitionsAreVisibleInSnapshots() {
        LsfConnectionContext ctx = context("state.example.test", 25565);
        LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        assertEquals("NEGOTIATING", LsfDiagnosticsManager.snapshot().connections().get(0).state());
        ctx.markActive();
        assertEquals("ACTIVE", LsfDiagnosticsManager.snapshot().connections().get(0).state());
        ctx.close();
        assertEquals(0, LsfDiagnosticsManager.snapshot().activeConnections());
    }

    @Test
    void unknownRoleAndFailedSamplersDegradeWithoutBreakingTheSnapshot() {
        LsfConnectionContext ctx = context("broken.example.test", 25565);
        LsfConnectionMetrics metrics = LsfDiagnosticsManager.attachContext(ctx, LsfRole.UNKNOWN);
        metrics.attachRelay(() -> {
            throw new IllegalStateException("relay sampler exploded");
        });
        metrics.attachQuicStats(() -> {
            throw new IllegalStateException("stats sampler exploded");
        });
        LsfConnectionSnapshot connection = LsfDiagnosticsManager.snapshot().connections().get(0);
        assertEquals(LsfRole.UNKNOWN, connection.role());
        assertFalse(connection.quic().available());
        assertEquals(0L, connection.relay().outboundFrames());
        assertEquals(5, connection.relay().streams().size());
        assertEquals("IDLE", connection.relay().stream(StreamType.REALTIME).state());
        ctx.close();
    }

    @Test
    void fallbackReasonsAreCountedSeparatelyAndTotalsAddUp() {
        LsfDiagnosticsManager.recordFallback(LsfFallbackReason.NO_PIN);
        LsfDiagnosticsManager.recordFallback(LsfFallbackReason.NO_PIN);
        LsfDiagnosticsManager.recordFallback(LsfFallbackReason.PREFLIGHT_UNAVAILABLE);
        LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
        assertEquals(3L, snapshot.fallbackCount());
        assertEquals(2L, snapshot.fallbacksByReason().get(LsfFallbackReason.NO_PIN));
        assertEquals(1L, snapshot.fallbacksByReason().get(LsfFallbackReason.PREFLIGHT_UNAVAILABLE));
        assertEquals(0L, snapshot.fallbacksByReason().get(LsfFallbackReason.UNRESOLVED_ENDPOINT));
        assertEquals(0L, snapshot.fallbacksByReason().get(LsfFallbackReason.BRIDGE_SETUP_FAILED));
        assertEquals(0L, snapshot.fallbacksByReason().get(LsfFallbackReason.UNEXPECTED_PRE_SESSION_FAILURE));
    }

    @Test
    void recentFailuresAreBoundedAndKeepTheNewestEntries() {
        for (int i = 0; i < 40; i++) {
            LsfDiagnosticsManager.recordFailure(i % 2 == 0 ? LsfRole.CLIENT : LsfRole.SERVER,
                    "source-" + (i % 3), "detail-" + i);
        }
        List<LsfFailureRecord> failures = LsfDiagnosticsManager.snapshot().recentFailures();
        assertEquals(LsfDiagnosticsManager.MAX_RECENT_FAILURES, failures.size());
        assertEquals("detail-8", failures.get(0).detail());
        assertEquals("detail-39", failures.get(failures.size() - 1).detail());
        assertEquals(LsfRole.SERVER, failures.get(failures.size() - 1).role());
        assertEquals("source-0", failures.get(failures.size() - 1).source());
        assertTrue(failures.get(failures.size() - 1).timestampMillis() > 0L);
        assertTrue(failures.stream().noneMatch(f -> f.detail().equals("detail-0")));
    }

    @Test
    void reconnectOrdinalTracksLogicalEndpointsCaseInsensitively() {
        assertEquals(1, LsfDiagnosticsManager.recordClientSessionEstablished("Play.Example.Test", 25565));
        assertEquals(2, LsfDiagnosticsManager.recordClientSessionEstablished(" play.example.test ", 25565));
        assertEquals(1L, LsfDiagnosticsManager.snapshot().reconnectCount());
        assertEquals(1, LsfDiagnosticsManager.recordClientSessionEstablished("play.example.test", 25566),
                "a different port is a different logical endpoint");
        assertEquals(1L, LsfDiagnosticsManager.snapshot().reconnectCount());
        assertEquals(3, LsfDiagnosticsManager.recordClientSessionEstablished("play.example.test", 25565));
        assertEquals(2L, LsfDiagnosticsManager.snapshot().reconnectCount());
        assertEquals(1, LsfDiagnosticsManager.recordClientSessionEstablished("", 25565));
        assertEquals(1, LsfDiagnosticsManager.recordClientSessionEstablished("host", 0));
        assertEquals(2L, LsfDiagnosticsManager.snapshot().reconnectCount());

        LsfConnectionContext ctx = context("play.example.test", 25565);
        LsfConnectionMetrics metrics = LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        metrics.setReconnectOrdinal(3);
        assertEquals(3, LsfDiagnosticsManager.snapshot().connections().get(0).reconnectOrdinal());
        assertThrows(IllegalArgumentException.class, () -> metrics.setReconnectOrdinal(0));
        ctx.close();
    }

    @Test
    void reconnectTrackerIsBoundedLru() {
        LsfReconnectTracker tracker = new LsfReconnectTracker(2);
        assertEquals(1, tracker.recordEstablished("a:1"));
        assertEquals(1, tracker.recordEstablished("b:1"));
        assertEquals(2, tracker.recordEstablished("a:1"));
        assertEquals(1, tracker.recordEstablished("c:1"));
        assertEquals(2, tracker.trackedEndpoints());
        assertEquals(1, tracker.recordEstablished("b:1"), "b was evicted and is a fresh session again");
        assertEquals(2, tracker.trackedEndpoints());
        tracker.reset();
        assertEquals(0, tracker.trackedEndpoints());
        assertEquals(1, tracker.recordEstablished("a:1"));
        assertThrows(IllegalArgumentException.class, () -> new LsfReconnectTracker(0));
    }

    @Test
    void serviceStatusIsCarriedAndResetToStopped() {
        LsfDiagnosticsManager.setServiceStatus(new LsfServiceStatus(true, 25565, "0.0.0.0", true, true, 42L));
        LsfServiceStatus status = LsfDiagnosticsManager.snapshot().service();
        assertTrue(status.running());
        assertEquals(25565, status.listenPort());
        assertEquals("0.0.0.0", status.bindAddress());
        assertTrue(status.packetAware());
        assertTrue(status.multiStream());
        long beforeReset = System.currentTimeMillis();
        LsfDiagnosticsManager.resetForTests();
        LsfServiceStatus stopped = LsfDiagnosticsManager.snapshot().service();
        assertFalse(stopped.running());
        assertEquals(-1, stopped.listenPort());
        assertEquals("", stopped.bindAddress());
        assertFalse(stopped.packetAware());
        assertFalse(stopped.multiStream());
        assertTrue(stopped.changedAtMillis() >= beforeReset, "stopped status uses a real current timestamp, not 0");
        assertTrue(stopped.changedAtMillis() <= System.currentTimeMillis());

        long beforeFactory = System.currentTimeMillis();
        LsfServiceStatus factory = LsfServiceStatus.stopped();
        assertTrue(factory.changedAtMillis() >= beforeFactory);
        assertTrue(factory.changedAtMillis() <= System.currentTimeMillis());
    }

    @Test
    void serverRowsShowLocalBackendAndReconnectNotApplicable() {
        LsfConnectionContext ctx = context("127.0.0.1", 25565);
        LsfDiagnosticsManager.attachContext(ctx, LsfRole.SERVER);
        ctx.markActive();
        LsfConnectionSnapshot server = LsfDiagnosticsManager.snapshot().connections().get(0);
        assertEquals(LsfRole.SERVER, server.role());
        assertEquals("127.0.0.1", server.targetHost());
        assertEquals(25565, server.targetPort());
        assertEquals(1, server.reconnectOrdinal(), "the record keeps its internal default; meaning is client-only");

        LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
        String connections = LsfDiagnosticsFormatter.formatConnections(snapshot);
        assertTrue(connections.contains("#" + ctx.id() + " SERVER QUIC_PACKET_V2 ACTIVE backend=127.0.0.1:25565"));
        assertTrue(connections.contains("reconnect=n/a"));
        assertFalse(connections.contains("target=127.0.0.1"));
        assertFalse(connections.contains("reconnect=1"));
        String diagnostics = LsfDiagnosticsFormatter.formatDiagnostics(snapshot);
        assertTrue(diagnostics.contains("backend=127.0.0.1:25565"));
        assertTrue(diagnostics.contains("reconnect=n/a"));
        assertTrue(diagnostics.contains("note: SERVER backend= is the local Minecraft listener endpoint"));
        assertEquals(0L, snapshot.reconnectCount(), "server rows never contribute to client reconnect count");
        ctx.close();
    }

    private static final class TestUnavailableException extends QuicTransportException {
        TestUnavailableException(TransportFailureKind kind) {
            super(Category.UNAVAILABLE, kind, "message very-secret.example.test must not leak", null);
        }
    }

    @Test
    void failureLabelsAreStableOneTokenStringsAndNeverIncludeMessages() {
        assertEquals("QUIC_TIMEOUT", LsfDiagnosticsManager.failureLabel(
                new TestUnavailableException(TransportFailureKind.QUIC_TIMEOUT)));
        assertEquals("SECURITY_PIN_MISMATCH", LsfDiagnosticsManager.failureLabel(
                new QuicSecurityException(SecurityFailureReason.PIN_MISMATCH, "very-secret.example.test")));
        assertEquals("IOException", LsfDiagnosticsManager.failureLabel(new IOException("very-secret.example.test")));
        assertEquals("RuntimeException", LsfDiagnosticsManager.failureLabel(new RuntimeException("very-secret.example.test")));
        assertEquals("UNKNOWN_ERROR", LsfDiagnosticsManager.failureLabel(new RuntimeException() { }));
        assertEquals("IOException", LsfDiagnosticsManager.failureLabel(
                new CompletionException(new IOException("wrapped"))), "CompletionException is unwrapped");
        assertFalse(LsfDiagnosticsManager.failureLabel(new IOException("very-secret.example.test"))
                .contains("very-secret"), "labels never carry exception messages");
        assertThrows(NullPointerException.class, () -> LsfDiagnosticsManager.failureLabel(null));
    }

    @Test
    void concurrentCloseNeverPublishesClosedStateInsideTheActiveSnapshot() throws Exception {
        ExecutorService closer = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "diag-close-race");
            thread.setDaemon(true);
            return thread;
        });
        try {
            for (int i = 0; i < 300; i++) {
                LsfConnectionContext ctx = context("race-" + i + ".example.test", 25565);
                LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
                ctx.markActive();
                CountDownLatch start = new CountDownLatch(1);
                Future<?> closing = closer.submit(() -> {
                    start.await();
                    ctx.close();
                    return null;
                });
                start.countDown();
                for (int sample = 0; sample < 8; sample++) {
                    LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
                    // M1 regression: snapshot reads the lifecycle state exactly once. A context that
                    // closes during the scan is either omitted or published with its real non-CLOSED
                    // state; it must never appear as CLOSED among activeConnections.
                    for (LsfConnectionSnapshot connection : snapshot.connections()) {
                        assertFalse("CLOSED".equals(connection.state()),
                                "CLOSED context must never be counted as an active connection");
                        assertTrue("ACTIVE".equals(connection.state()) || "NEGOTIATING".equals(connection.state()));
                    }
                }
                closing.get(5, TimeUnit.SECONDS);
                LsfTransportMetrics after = LsfDiagnosticsManager.snapshot();
                assertFalse(after.connections().stream().anyMatch(connection -> connection.id() == ctx.id()));
            }
        } finally {
            closer.shutdownNow();
        }
    }

    @Test
    void derivedMetricsAndStreamStatesAreComputedFromSnapshotValues() {
        LsfQuicStats stats = quic(12, 2, 40);
        assertEquals(50L, stats.lossRatePerMille());
        assertEquals(0L, LsfQuicStats.unavailable().lossRatePerMille());
        assertFalse(LsfQuicStats.unavailable().available());

        LsfStreamMetrics idle = LsfStreamMetrics.empty(StreamType.CONTROL);
        assertEquals("IDLE", idle.state());
        LsfStreamMetrics queued = withStream(idle, 1, 0, 0, 0, false);
        assertEquals("QUEUED", queued.state());
        LsfStreamMetrics writing = withStream(idle, 0, 1, 0, 0, false);
        assertEquals("WRITING", writing.state());
        LsfStreamMetrics spilled = withStream(idle, 0, 0, 2, 0, false);
        assertEquals("SPILLED", spilled.state());
        LsfStreamMetrics waiting = withStream(idle, 0, 0, 0, 1, false);
        assertEquals("WAITING_DEPENDENCY", waiting.state());
        LsfStreamMetrics blocked = withStream(idle, 1, 1, 1, 1, true);
        assertEquals("FLOW_BLOCKED", blocked.state());

        LsfRelayMetrics relay = relay(10, 1000, 0, 0, 0, 0, 0, 0);
        LsfConnectionSnapshot snapshot = new LsfConnectionSnapshot(1L, LsfRole.CLIENT,
                TransportMode.QUIC_PACKET_V2, "ACTIVE", "h", 25565, 2000L, 1, relay, stats);
        assertEquals(5.0d, snapshot.averageOutboundFramesPerSecond(), 1e-9d);
        LsfConnectionSnapshot zeroAge = new LsfConnectionSnapshot(2L, LsfRole.CLIENT,
                TransportMode.QUIC_PACKET_V2, "ACTIVE", "h", 25565, 0L, 1, relay, stats);
        assertEquals(0.0d, zeroAge.averageOutboundFramesPerSecond(), 1e-9d);
    }

    private static LsfStreamMetrics withStream(LsfStreamMetrics base, long queuedFrames, long mailboxFrames,
                                              long spillPendingFrames, long dependencyPending, boolean blocked) {
        return new LsfStreamMetrics(base.type(), base.queuedBytes(), queuedFrames, base.queueOldestAgeNanos(),
                mailboxFrames, base.mailboxBytes(), blocked, base.schedulerDeficitBytes(), base.scheduledFrames(),
                base.spillPendingBytes(), spillPendingFrames, dependencyPending,
                base.outboundFrames(), base.outboundBytes(), base.inboundFrames(), base.inboundBytes());
    }

    @Test
    void formatterCoversStatusConnectionsAndDiagnosticsSections() {
        LsfDiagnosticsManager.setServiceStatus(new LsfServiceStatus(true, 25565, "127.0.0.1", true, true, 1L));
        LsfConnectionContext ctx = context("very-secret.example.test", 25565);
        LsfConnectionMetrics metrics = LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        LsfRelayMetrics rich = relay(10, 1000, 4, 400, 123, 2, 77, 1);
        metrics.attachRelay(() -> rich);
        metrics.attachQuicStats(() -> quic(12, 2, 40));
        metrics.setReconnectOrdinal(2);
        ctx.markActive();
        LsfDiagnosticsManager.recordFallback(LsfFallbackReason.NO_PIN);
        LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "unit-test-source", "UNIT_TEST_DETAIL");

        LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
        String status = LsfDiagnosticsFormatter.formatStatus(snapshot);
        assertTrue(status.contains("LSF QUIC status"));
        assertTrue(status.contains("server: RUNNING"));
        assertTrue(status.contains("listen: udp://127.0.0.1:25565 (packet_aware=true, multi_stream=true)"));
        assertTrue(status.contains("active quic connections: 1"));
        assertTrue(status.contains("fallback count: 1 {NO_PIN=1}"));
        assertTrue(status.contains("reconnect count: 0"));

        String connections = LsfDiagnosticsFormatter.formatConnections(snapshot);
        assertTrue(connections.contains("#" + ctx.id() + " CLIENT QUIC_PACKET_V2 ACTIVE target=very-secret.example.test:25565"));
        assertTrue(connections.contains("reconnect=2"));
        assertTrue(connections.contains("rtt: 12 ms (var=3 ms, latest=10 ms)"));
        assertTrue(connections.contains("loss: 2/40 packets (50 per mille)"));
        assertTrue(connections.contains("queue: 123 B / 2 frames (oldest 5 ms)"));
        assertTrue(connections.contains("mailbox: 30 B / 1 frames"));
        assertTrue(connections.contains("dependency pending: 1"));
        assertTrue(connections.contains("spill: pending 77 B / 1 frames, file 88 B"));
        assertTrue(connections.contains("S1 Realtime=FLOW_BLOCKED"));
        assertTrue(connections.contains("S0 Control=IDLE"));

        String diagnostics = LsfDiagnosticsFormatter.formatDiagnostics(snapshot);
        assertTrue(diagnostics.contains("-- service --"));
        assertTrue(diagnostics.contains("-- aggregate --"));
        assertTrue(diagnostics.contains("queued: 123 B / 2 frames; mailbox: 30 B / 1 frames"));
        assertTrue(diagnostics.contains("spill pending: 77 B / 1 frames; spill file: 88 B; dependency pending: 1"));
        assertTrue(diagnostics.contains("tx: 10 frames / 1000 B; rx: 4 frames / 400 B"));
        assertTrue(diagnostics.contains("congestion state: n/a"));
        assertTrue(diagnostics.contains("-- connections (1) --"));
        assertTrue(diagnostics.contains("note: SERVER backend= is the local Minecraft listener endpoint"));
        assertTrue(diagnostics.contains("S1 Realtime state=FLOW_BLOCKED queue=123 B/2f queueDelay=5ms"));
        assertTrue(diagnostics.contains("deficit=123B scheduled=4 spill=77 B/1f dependencyPending=1 tx=1000 B/10f rx=400 B/4f"));
        assertTrue(diagnostics.contains("S0 Control state=IDLE"));
        assertTrue(diagnostics.contains("S4 Bulk state=IDLE"));
        assertTrue(diagnostics.contains("-- recent failures (1) --"));
        assertTrue(diagnostics.contains("[CLIENT] unit-test-source: UNIT_TEST_DETAIL"));
        ctx.close();
    }

    @Test
    void formatterHandlesEmptyStoppedAndPlayersViews() {
        LsfTransportMetrics empty = LsfDiagnosticsManager.snapshot();
        String status = LsfDiagnosticsFormatter.formatStatus(empty);
        assertTrue(status.contains("server: STOPPED"));
        assertTrue(status.contains("listen: -"));
        assertTrue(status.contains("active quic connections: 0"));
        String connections = LsfDiagnosticsFormatter.formatConnections(empty);
        assertTrue(connections.contains("LSF QUIC connections (0 active)"));
        assertTrue(connections.contains("(none)"));
        String diagnostics = LsfDiagnosticsFormatter.formatDiagnostics(empty);
        assertTrue(diagnostics.contains("-- connections (0) --"));
        assertTrue(diagnostics.contains("-- recent failures (0) --"));

        String players = LsfDiagnosticsFormatter.formatPlayers(List.of(
                new LsfPlayerStatus("Alice", "QUIC_MULTISTREAM_V2", "ACTIVE"),
                new LsfPlayerStatus("Bob", "TCP", "NOT_QUIC")));
        assertTrue(players.contains("LSF QUIC players (2 online)"));
        assertTrue(players.contains("Alice: mode=QUIC_MULTISTREAM_V2 quicState=ACTIVE"));
        assertTrue(players.contains("Bob: mode=TCP quicState=NOT_QUIC"));
        assertEquals("LSF QUIC players (0 online)\n", LsfDiagnosticsFormatter.formatPlayers(List.of()));
    }

    @Test
    void permissionPolicyRequiresGamemasterOrAdminLevel() {
        assertTrue(LsfDiagnosticsAccess.isAllowed(LsfDiagnosticsSubcommand.STATUS, 2));
        assertTrue(LsfDiagnosticsAccess.isAllowed(LsfDiagnosticsSubcommand.PLAYERS, 2));
        assertFalse(LsfDiagnosticsAccess.isAllowed(LsfDiagnosticsSubcommand.STATUS, 1));
        assertFalse(LsfDiagnosticsAccess.isAllowed(LsfDiagnosticsSubcommand.PLAYERS, 1));
        assertFalse(LsfDiagnosticsAccess.isAllowed(LsfDiagnosticsSubcommand.CONNECTIONS, 2));
        assertFalse(LsfDiagnosticsAccess.isAllowed(LsfDiagnosticsSubcommand.DIAGNOSTICS, 2));
        assertTrue(LsfDiagnosticsAccess.isAllowed(LsfDiagnosticsSubcommand.CONNECTIONS, 3));
        assertTrue(LsfDiagnosticsAccess.isAllowed(LsfDiagnosticsSubcommand.DIAGNOSTICS, 3));
        assertTrue(LsfDiagnosticsAccess.isAllowed(LsfDiagnosticsSubcommand.DIAGNOSTICS, 4));
        assertFalse(LsfDiagnosticsAccess.isAllowed(null, 4));
        assertEquals(2, LsfDiagnosticsAccess.requiredPermissionLevel(LsfDiagnosticsSubcommand.STATUS));
        assertEquals(2, LsfDiagnosticsAccess.requiredPermissionLevel(LsfDiagnosticsSubcommand.PLAYERS));
        assertEquals(3, LsfDiagnosticsAccess.requiredPermissionLevel(LsfDiagnosticsSubcommand.CONNECTIONS));
        assertEquals(3, LsfDiagnosticsAccess.requiredPermissionLevel(LsfDiagnosticsSubcommand.DIAGNOSTICS));
        assertThrows(IllegalArgumentException.class, () -> LsfDiagnosticsAccess.requiredPermissionLevel(null));
    }

    @Test
    void deniedCommandNeverFormatsOrLeaksSensitiveSnapshotData() {
        LsfTransportMetrics snapshot = sensitiveSnapshot();
        for (String subcommand : List.of("status", "players", "connections", "diagnostics")) {
            LsfDiagnosticsCommand.Result denied = LsfDiagnosticsCommand.dispatch(subcommand, 0, snapshot,
                    List.of(new LsfPlayerStatus("SecretPlayerName", "QUIC_MULTISTREAM_V2", "ACTIVE")));
            assertFalse(denied.allowed(), subcommand);
            assertEquals(LsfDiagnosticsAccess.DENIED_MESSAGE, denied.message());
            assertFalse(denied.message().contains("very-secret"));
            assertFalse(denied.message().contains("SECRET_DETAIL"));
            assertFalse(denied.message().contains("SecretPlayerName"));
        }
        LsfDiagnosticsCommand.Result levelTwoDiagnostics = LsfDiagnosticsCommand.dispatch("diagnostics", 2, snapshot, List.of());
        assertFalse(levelTwoDiagnostics.allowed(), "admin-only detail must stay hidden from gamemasters");
        assertEquals(LsfDiagnosticsAccess.DENIED_MESSAGE, levelTwoDiagnostics.message());
        assertFalse(LsfDiagnosticsCommand.dispatch("connections", 2, snapshot, List.of()).allowed());
        assertTrue(LsfDiagnosticsCommand.dispatch("status", 2, snapshot, List.of()).allowed());
        assertTrue(LsfDiagnosticsCommand.dispatch(" PLAYERS ", 2, snapshot,
                List.of(new LsfPlayerStatus("Alice", "TCP", "NOT_QUIC"))).allowed());
    }

    @Test
    void allowedCommandsReturnTheRightFormatterOutputAndUnknownSubcommandsAreRejected() {
        LsfTransportMetrics snapshot = sensitiveSnapshot();
        List<LsfPlayerStatus> players = List.of(new LsfPlayerStatus("Alice", "QUIC_PACKET_V2", "ACTIVE"));
        LsfDiagnosticsCommand.Result status = LsfDiagnosticsCommand.dispatch("STATUS", 2, snapshot, players);
        assertTrue(status.allowed());
        assertEquals(LsfDiagnosticsFormatter.formatStatus(snapshot), status.message());
        assertTrue(status.message().contains("very-secret") == false, "status never lists per-connection targets");
        LsfDiagnosticsCommand.Result connections = LsfDiagnosticsCommand.dispatch("connections", 3, snapshot, players);
        assertTrue(connections.allowed());
        assertTrue(connections.message().contains("very-secret.example.test"));
        LsfDiagnosticsCommand.Result diagnostics = LsfDiagnosticsCommand.dispatch("diagnostics", 4, snapshot, players);
        assertTrue(diagnostics.allowed());
        assertTrue(diagnostics.message().contains("SECRET_DETAIL"));
        LsfDiagnosticsCommand.Result playersResult = LsfDiagnosticsCommand.dispatch("players", 2, snapshot, players);
        assertTrue(playersResult.allowed());
        assertTrue(playersResult.message().contains("Alice: mode=QUIC_PACKET_V2 quicState=ACTIVE"));

        LsfDiagnosticsCommand.Result unknown = LsfDiagnosticsCommand.dispatch("drop-tables", 4, snapshot, players);
        assertFalse(unknown.allowed());
        assertTrue(unknown.message().contains("Unknown LSF QUIC subcommand"));
        assertTrue(unknown.message().contains(LsfDiagnosticsCommand.usage()));
        assertFalse(LsfDiagnosticsCommand.dispatch(null, 4, snapshot, players).allowed());
        assertTrue(LsfDiagnosticsCommand.dispatch(null, 4, snapshot, players).message().contains("Unknown"));
        assertNull(LsfDiagnosticsSubcommand.parse("nope"));
        assertEquals(LsfDiagnosticsSubcommand.PLAYERS, LsfDiagnosticsSubcommand.parse(" Players "));
    }

    private static LsfTransportMetrics sensitiveSnapshot() {
        LsfDiagnosticsManager.resetForTests();
        LsfConnectionContext ctx = context("very-secret.example.test", 25565);
        LsfConnectionMetrics metrics = LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        metrics.attachRelay(() -> relay(1, 100, 0, 0, 0, 0, 0, 0));
        metrics.attachQuicStats(() -> quic(5, 0, 10));
        ctx.markActive();
        LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "sensitive-test", "SECRET_DETAIL");
        LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
        ctx.close();
        return snapshot;
    }
}