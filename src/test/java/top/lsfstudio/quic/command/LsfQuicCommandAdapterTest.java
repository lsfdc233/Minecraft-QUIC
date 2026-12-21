package top.lsfstudio.quic.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.connection.LsfConnectionContext;
import top.lsfstudio.quic.connection.TransportMode;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsAccess;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsSubcommand;
import top.lsfstudio.quic.diagnostics.LsfRole;
import top.lsfstudio.quic.diagnostics.LsfServiceStatus;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 5C NeoForge adapter tests. They fire the real {@link RegisterCommandsEvent} listener into a
 * real Brigadier {@link CommandDispatcher} and execute the registered tree with a test
 * {@link CommandSourceStack} backed by a recording {@link CommandSource}. No Minecraft server,
 * level, player or network endpoint is created.
 */
class LsfQuicCommandAdapterTest {
    private static final List<String> SUBCOMMANDS = Arrays.stream(LsfDiagnosticsSubcommand.values())
            .map(LsfDiagnosticsSubcommand::commandName).toList();

    @BeforeEach
    void resetBefore() {
        LsfDiagnosticsManager.resetForTests();
    }

    @AfterEach
    void resetAfter() {
        LsfDiagnosticsManager.resetForTests();
    }

    private static CommandDispatcher<CommandSourceStack> fireRegisterCommandsEvent() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        LsfQuicCommand.onRegisterCommands(new RegisterCommandsEvent(dispatcher, null, null));
        return dispatcher;
    }

    @Test
    void registerCommandsEventBuildsTheFourExecutableLiteralsWithoutRequiresGate() throws Exception {
        CommandDispatcher<CommandSourceStack> dispatcher = fireRegisterCommandsEvent();
        CommandNode<CommandSourceStack> root = dispatcher.getRoot().getChild(LsfQuicCommandRuntime.ROOT_COMMAND);
        assertNotNull(root, "/lsfquic was not registered by the RegisterCommandsEvent listener");
        assertTrue(root instanceof LiteralCommandNode<CommandSourceStack>);
        assertEquals(LsfQuicCommandRuntime.ROOT_COMMAND, root.getName());
        assertNotNull(root.getCommand(), "bare /lsfquic should report usage");
        Set<String> names = root.getChildren().stream().map(CommandNode::getName)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        assertEquals(new LinkedHashSet<>(SUBCOMMANDS), names);
        for (String name : SUBCOMMANDS) {
            CommandNode<CommandSourceStack> child = root.getChild(name);
            assertNotNull(child, name);
            assertTrue(child instanceof LiteralCommandNode<CommandSourceStack>);
            assertNotNull(child.getCommand(), name + " has no execute handler");
            assertTrue(child.getChildren().isEmpty(), name + " should not expect arguments");
        }
        // Deliberately no Brigadier .requires predicate: parsing with a level-0 source must still
        // reach each literal so the handler itself emits the uniform DENIED message.
        for (String name : SUBCOMMANDS) {
            RecordingSource source = new RecordingSource();
            var parsed = dispatcher.parse("lsfquic " + name, stack(source, 0));
            assertTrue(parsed.getReader().getRemaining().isEmpty(), name);
            var context = parsed.getContext();
            assertNotNull(context.getCommand(), name + " did not parse to an executable command");
            assertEquals(name, context.getNodes().get(context.getNodes().size() - 1).getNode().getName());
            assertTrue(source.messages.isEmpty(), "parsing must not execute or emit feedback");
        }
    }

    @Test
    void dispatcherEnforcesPermissionMatrixAndDeniedNeverLeaksSensitiveSnapshotData() throws Exception {
        LsfConnectionContext ctx = LsfConnectionContext.negotiating(TransportMode.QUIC_PACKET_V2,
                "very-secret.example.test", 25565, ProtocolLimits.DEFAULT, null);
        LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        ctx.markActive();
        LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "adapter-test", "SECRET_DETAIL");
        LsfDiagnosticsManager.setServiceStatus(
                new LsfServiceStatus(true, 25565, "127.0.0.1", true, true, 1L));
        try {
            CommandDispatcher<CommandSourceStack> dispatcher = fireRegisterCommandsEvent();

            for (int level : new int[] {0, 1}) {
                for (String subcommand : SUBCOMMANDS) {
                    Outcome outcome = execute(dispatcher, subcommand, level);
                    assertEquals(0, outcome.result(), subcommand + " at level " + level);
                    assertEquals(List.of(LsfDiagnosticsAccess.DENIED_MESSAGE), outcome.messages());
                    assertNoSensitiveData(outcome.message());
                }
            }
            for (String adminOnly : List.of("connections", "diagnostics")) {
                Outcome outcome = execute(dispatcher, adminOnly, 2);
                assertEquals(0, outcome.result());
                assertEquals(List.of(LsfDiagnosticsAccess.DENIED_MESSAGE), outcome.messages());
                assertNoSensitiveData(outcome.message());
            }

            Outcome status = execute(dispatcher, "status", 2);
            assertEquals(1, status.result());
            assertEquals(1, status.messages().size(), "feedback goes only to the invoking source");
            assertTrue(status.message().contains("LSF QUIC status"));
            assertTrue(status.message().contains("server: RUNNING"));
            assertTrue(status.message().contains("active quic connections: 1"));
            assertFalse(status.message().contains("very-secret.example.test"));
            assertFalse(status.message().contains("SECRET_DETAIL"));

            Outcome players = execute(dispatcher, "players", 2);
            assertEquals(1, players.result());
            assertEquals("LSF QUIC players (0 mapped)\nnote: "
                    + LsfQuicCommandRuntime.PLAYERS_UNAVAILABLE_NOTE + "\n", players.message());
            assertNoSensitiveData(players.message());

            Outcome connections = execute(dispatcher, "connections", 2);
            assertEquals(0, connections.result(), "connections stays admin-only");
            assertEquals(List.of(LsfDiagnosticsAccess.DENIED_MESSAGE), connections.messages());
            connections = execute(dispatcher, "connections", 3);
            assertEquals(1, connections.result());
            assertTrue(connections.message().contains("very-secret.example.test"));
            assertFalse(connections.message().contains("SECRET_DETAIL"));

            Outcome diagnostics = execute(dispatcher, "diagnostics", 3);
            assertEquals(1, diagnostics.result());
            assertTrue(diagnostics.message().contains("SECRET_DETAIL"));
            assertTrue(diagnostics.message().contains("very-secret.example.test"));

            Outcome owner = execute(dispatcher, "diagnostics", 4);
            assertEquals(1, owner.result());
            assertTrue(owner.message().contains("SECRET_DETAIL"));
        } finally {
            ctx.close();
        }
    }

    @Test
    void bareRootShowsUsageAndUnknownSubcommandIsRejectedByBrigadier() throws Exception {
        CommandDispatcher<CommandSourceStack> dispatcher = fireRegisterCommandsEvent();
        Outcome usage = executeRaw(dispatcher, "lsfquic", 4);
        assertEquals(0, usage.result());
        assertEquals(List.of(LsfQuicCommandRuntime.usageMessage()), usage.messages());
        assertThrows(CommandSyntaxException.class, () -> executeRaw(dispatcher, "lsfquic drop-tables", 4));
    }

    private static void assertNoSensitiveData(String message) {
        assertFalse(message.contains("very-secret"));
        assertFalse(message.contains("SECRET_DETAIL"));
    }

    private record Outcome(int result, List<String> messages) {
        String message() {
            return String.join("\n", messages);
        }
    }

    private static Outcome execute(CommandDispatcher<CommandSourceStack> dispatcher, String subcommand,
                                   int permissionLevel) throws CommandSyntaxException {
        return executeRaw(dispatcher, "lsfquic " + subcommand, permissionLevel);
    }

    private static Outcome executeRaw(CommandDispatcher<CommandSourceStack> dispatcher, String command,
                                      int permissionLevel) throws CommandSyntaxException {
        RecordingSource source = new RecordingSource();
        int result = dispatcher.execute(command, stack(source, permissionLevel));
        return new Outcome(result, source.messages.stream().map(Component::getString).toList());
    }

    private static CommandSourceStack stack(RecordingSource source, int permissionLevel) {
        return new CommandSourceStack(source, Vec3.ZERO, Vec2.ZERO, null,
                permissionLevel, "adapter-test", Component.literal("adapter-test"), null, null);
    }

    /** Minimal CommandSource: no server, level, entity or registry is needed by this feedback path. */
    private static final class RecordingSource implements CommandSource {
        private final List<Component> messages = new ArrayList<>();

        @Override
        public void sendSystemMessage(Component message) {
            messages.add(message);
        }

        @Override
        public boolean acceptsSuccess() {
            return true;
        }

        @Override
        public boolean acceptsFailure() {
            return true;
        }

        @Override
        public boolean shouldInformAdmins() {
            // Must be true so an accidental sendSuccess(..., true) would try to broadcast to admins
            // (and fail in this server-less test) instead of silently looking like one source message.
            return true;
        }
    }
}
