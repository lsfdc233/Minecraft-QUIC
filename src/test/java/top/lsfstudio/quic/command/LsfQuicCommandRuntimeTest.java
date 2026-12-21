package top.lsfstudio.quic.command;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.connection.LsfConnectionContext;
import top.lsfstudio.quic.connection.TransportMode;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsAccess;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsCommand;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsFormatter;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsSubcommand;
import top.lsfstudio.quic.diagnostics.LsfPlayerStatus;
import top.lsfstudio.quic.diagnostics.LsfRole;
import top.lsfstudio.quic.diagnostics.LsfServiceStatus;
import top.lsfstudio.quic.diagnostics.LsfTransportMetrics;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;

import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 5C runtime tests: lazy sampling, reuse of the existing permission/policy and formatters,
 * and the honest server default for the unmapped players view. No Minecraft server is involved.
 */
class LsfQuicCommandRuntimeTest {
    private static final List<String> SUBCOMMANDS = List.of("status", "players", "connections", "diagnostics");

    @BeforeEach
    void resetBefore() {
        LsfDiagnosticsManager.resetForTests();
    }

    @AfterEach
    void resetAfter() {
        LsfDiagnosticsManager.resetForTests();
    }

    private static LsfTransportMetrics sensitiveSnapshot() {
        LsfConnectionContext ctx = LsfConnectionContext.negotiating(TransportMode.QUIC_PACKET_V2,
                "very-secret.example.test", 25565, ProtocolLimits.DEFAULT, null);
        LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        ctx.markActive();
        LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "runtime-test", "SECRET_DETAIL");
        LsfDiagnosticsManager.setServiceStatus(new LsfServiceStatus(true, 25565, "127.0.0.1", true, true, 1L));
        LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
        ctx.close();
        return snapshot;
    }

    @Test
    void deniedAndUnknownSubcommandsNeverSampleOrLeak() {
        LsfTransportMetrics snapshot = sensitiveSnapshot();
        AtomicInteger snapshotCalls = new AtomicInteger();
        AtomicInteger playerCalls = new AtomicInteger();
        List<LsfPlayerStatus> secretPlayers = List.of(
                new LsfPlayerStatus("SecretPlayerName", "QUIC_MULTISTREAM_V2", "ACTIVE"));
        LsfQuicCommandRuntime runtime = new LsfQuicCommandRuntime(
                () -> { snapshotCalls.incrementAndGet(); return snapshot; },
                () -> { playerCalls.incrementAndGet(); return secretPlayers; },
                null);

        for (String subcommand : SUBCOMMANDS) {
            int required = LsfDiagnosticsAccess.requiredPermissionLevel(LsfDiagnosticsSubcommand.parse(subcommand));
            for (int level = 0; level < required; level++) {
                LsfDiagnosticsCommand.Result result = runtime.execute(subcommand, level);
                assertFalse(result.allowed(), subcommand + " at level " + level);
                assertEquals(LsfDiagnosticsAccess.DENIED_MESSAGE, result.message());
                assertFalse(result.message().contains("very-secret"));
                assertFalse(result.message().contains("SECRET_DETAIL"));
                assertFalse(result.message().contains("SecretPlayerName"));
            }
        }
        assertEquals(0, snapshotCalls.get(), "denied calls must not build a snapshot");
        assertEquals(0, playerCalls.get(), "denied calls must not read player rows");

        for (String raw : new String[] {null, "", "drop-tables"}) {
            LsfDiagnosticsCommand.Result result = runtime.execute(raw, 4);
            assertFalse(result.allowed());
            assertTrue(result.message().contains("Unknown LSF QUIC subcommand"));
            assertTrue(result.message().contains(LsfDiagnosticsCommand.usage()));
        }
        assertEquals(0, snapshotCalls.get(), "unknown calls must not build a snapshot");
        assertEquals(0, playerCalls.get(), "unknown calls must not read player rows");
    }

    @Test
    void allowedSubcommandsSampleOnlyTheirOwnSourceAndReuseExistingFormatters() {
        LsfTransportMetrics snapshot = sensitiveSnapshot();
        List<LsfPlayerStatus> players = List.of(
                new LsfPlayerStatus("Alice", "QUIC_PACKET_V2", "ACTIVE"));
        AtomicInteger snapshotCalls = new AtomicInteger();
        AtomicInteger playerCalls = new AtomicInteger();
        LsfQuicCommandRuntime runtime = new LsfQuicCommandRuntime(
                () -> { snapshotCalls.incrementAndGet(); return snapshot; },
                () -> { playerCalls.incrementAndGet(); return players; },
                null);

        LsfDiagnosticsCommand.Result status = runtime.execute(" STATUS ", 2);
        assertTrue(status.allowed());
        assertEquals(LsfDiagnosticsFormatter.formatStatus(snapshot), status.message());
        assertFalse(status.message().contains("very-secret.example.test"));
        assertEquals(1, snapshotCalls.get());
        assertEquals(0, playerCalls.get(), "status does not need player rows");

        LsfDiagnosticsCommand.Result playersResult = runtime.execute("players", 2);
        assertTrue(playersResult.allowed());
        assertEquals(LsfDiagnosticsFormatter.formatPlayers(players), playersResult.message());
        assertTrue(playersResult.message().contains("Alice: mode=QUIC_PACKET_V2 quicState=ACTIVE"));
        assertEquals(1, snapshotCalls.get(), "players does not need a transport snapshot");
        assertEquals(1, playerCalls.get());

        LsfDiagnosticsCommand.Result connectionsDenied = runtime.execute("connections", 2);
        assertFalse(connectionsDenied.allowed());
        assertEquals(LsfDiagnosticsAccess.DENIED_MESSAGE, connectionsDenied.message());
        assertEquals(1, snapshotCalls.get());
        assertEquals(1, playerCalls.get());

        LsfDiagnosticsCommand.Result connections = runtime.execute("CONNECTIONS", 3);
        assertTrue(connections.allowed());
        assertEquals(LsfDiagnosticsFormatter.formatConnections(snapshot), connections.message());
        assertTrue(connections.message().contains("very-secret.example.test"));
        assertEquals(2, snapshotCalls.get());
        assertEquals(1, playerCalls.get());

        LsfDiagnosticsCommand.Result diagnostics = runtime.execute("diagnostics", 4);
        assertTrue(diagnostics.allowed());
        assertEquals(LsfDiagnosticsFormatter.formatDiagnostics(snapshot), diagnostics.message());
        assertTrue(diagnostics.message().contains("SECRET_DETAIL"));
        assertEquals(3, snapshotCalls.get());
        assertEquals(1, playerCalls.get(), "only players ever reads the player source");
    }

    @Test
    void playerNoteChangesHeadingAndAddsTrailingExplanation() {
        List<LsfPlayerStatus> players = List.of(
                new LsfPlayerStatus("Alice", "QUIC_MULTISTREAM_V2", "ACTIVE"),
                new LsfPlayerStatus("Bob", "TCP", "NOT_QUIC"));
        String mapped = LsfDiagnosticsFormatter.formatPlayers(players, "injected test roster");
        assertTrue(mapped.startsWith("LSF QUIC players (2 mapped)\n"));
        assertTrue(mapped.contains("Alice: mode=QUIC_MULTISTREAM_V2 quicState=ACTIVE"));
        assertTrue(mapped.endsWith("note: injected test roster\n"));
        String plain = LsfDiagnosticsFormatter.formatPlayers(players);
        assertTrue(plain.startsWith("LSF QUIC players (2 online)\n"), "legacy format stays unchanged");
        assertFalse(plain.contains("note:"));

        LsfQuicCommandRuntime runtime = new LsfQuicCommandRuntime(
                () -> sensitiveSnapshot(), () -> players, "injected test roster");
        LsfDiagnosticsCommand.Result result = runtime.execute("players", 2);
        assertTrue(result.allowed());
        assertTrue(result.message().startsWith("LSF QUIC players (2 mapped)\n"));
        assertTrue(result.message().endsWith("note: injected test roster\n"));
    }

    @Test
    void serverDefaultsUseLiveManagerSnapshotAndHonestUnmappedPlayersView() {
        LsfQuicCommandRuntime runtime = LsfQuicCommandRuntime.serverDefaults();
        LsfConnectionContext ctx = LsfConnectionContext.negotiating(TransportMode.QUIC_PACKET_V2,
                "very-secret.example.test", 25565, ProtocolLimits.DEFAULT, null);
        LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        ctx.markActive();
        try {
            LsfDiagnosticsCommand.Result status = runtime.execute("status", 2);
            assertTrue(status.allowed());
            assertTrue(status.message().contains("LSF QUIC status"));
            assertTrue(status.message().contains("server: STOPPED"), "manager state is read live, not cached");
            assertTrue(status.message().contains("active quic connections: 1"));
            assertFalse(status.message().contains("very-secret"));

            LsfDiagnosticsCommand.Result players = runtime.execute("players", 2);
            assertTrue(players.allowed());
            assertEquals("LSF QUIC players (0 mapped)\nnote: " + LsfQuicCommandRuntime.PLAYERS_UNAVAILABLE_NOTE + "\n",
                    players.message());
            assertTrue(players.message().contains("not an online-player count"));
            assertFalse(players.message().contains("(0 online)"), "zero rows must not be presented as a real online count");
            assertFalse(players.message().contains("very-secret"));
            assertFalse(players.message().contains(ctx.id() + ":"), "no fabricated row from a connection");

            LsfDiagnosticsCommand.Result connections = runtime.execute("connections", 3);
            assertTrue(connections.allowed());
            assertTrue(connections.message().contains("very-secret.example.test"));
        } finally {
            ctx.close();
        }
    }

    @Test
    void effectivePermissionLevelRecoversHighestGrantedVanillaLevel() {
        assertEquals(4, LsfQuicCommandRuntime.effectivePermissionLevel(level -> true));
        assertEquals(3, LsfQuicCommandRuntime.effectivePermissionLevel(level -> level <= 3));
        assertEquals(2, LsfQuicCommandRuntime.effectivePermissionLevel(level -> level <= 2));
        assertEquals(1, LsfQuicCommandRuntime.effectivePermissionLevel(level -> level <= 1));
        assertEquals(0, LsfQuicCommandRuntime.effectivePermissionLevel(level -> false));
        assertEquals(4, LsfQuicCommandRuntime.MAX_VANILLA_PERMISSION_LEVEL);
        assertEquals("lsfquic", LsfQuicCommandRuntime.ROOT_COMMAND);
        assertEquals("Usage: /lsfquic status|players|connections|diagnostics", LsfQuicCommandRuntime.usageMessage());
    }

    @Test
    void adapterReplyRoutesAllowedViewsToSuccessAndDenialsToFailure() {
        LsfTransportMetrics snapshot = sensitiveSnapshot();
        LsfQuicCommandRuntime runtime = new LsfQuicCommandRuntime(() -> snapshot, List::of, null);
        List<String> success = new ArrayList<>();
        List<String> failure = new ArrayList<>();
        LsfQuicCommandRuntime.Feedback feedback = new LsfQuicCommandRuntime.Feedback(success::add, failure::add);

        assertEquals(1, LsfQuicCommandRuntime.reply("status", 2, runtime, feedback));
        assertEquals(List.of(LsfDiagnosticsFormatter.formatStatus(snapshot)), success);
        assertTrue(failure.isEmpty());

        assertEquals(0, LsfQuicCommandRuntime.reply("diagnostics", 2, runtime, feedback));
        assertEquals(List.of(LsfDiagnosticsAccess.DENIED_MESSAGE), failure);
        assertEquals(1, success.size(), "denied reply must not reach the success consumer");
        assertFalse(failure.get(0).contains("very-secret"));
        assertFalse(failure.get(0).contains("SECRET_DETAIL"));

        assertEquals(0, LsfQuicCommandRuntime.reply("drop-tables", 4, runtime, feedback));
        assertEquals(2, failure.size());
        assertTrue(failure.get(1).contains("Unknown LSF QUIC subcommand"));
        assertEquals(1, success.size());
    }
}
