package top.lsfstudio.quic.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsSubcommand;

import java.util.Objects;

/**
 * Real NeoForge command adapter for Phase 5C. It registers the literal command tree
 * {@code /lsfquic status|players|connections|diagnostics} on {@link RegisterCommandsEvent}; all
 * routing, permission thresholds and redaction stay in the pure diagnostics policy classes plus
 * {@link LsfQuicCommandRuntime}. This class is only the Brigadier/CommandSourceStack binding.
 *
 * <p>No Brigadier {@code .requires} predicate is attached: every known subcommand reaches the
 * handler so an insufficient permission level gets the same generic
 * {@link top.lsfstudio.quic.diagnostics.LsfDiagnosticsAccess#DENIED_MESSAGE} regardless of which
 * view or data it would have shown. Success feedback is sent only to the invoking source
 * ({@code sendSuccess(..., false)}), never broadcast to other admins.</p>
 */
public final class LsfQuicCommand {
    private LsfQuicCommand() {
    }

    /** NeoForge event-bus listener entry point; only builds a dispatcher tree and touches no server. */
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        Objects.requireNonNull(event, "event");
        register(event.getDispatcher(), LsfQuicCommandRuntime.serverDefaults());
    }

    static void register(CommandDispatcher<CommandSourceStack> dispatcher, LsfQuicCommandRuntime runtime) {
        Objects.requireNonNull(dispatcher, "dispatcher");
        Objects.requireNonNull(runtime, "runtime");
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(LsfQuicCommandRuntime.ROOT_COMMAND)
                .executes(context -> {
                    context.getSource().sendFailure(Component.literal(LsfQuicCommandRuntime.usageMessage()));
                    return 0;
                });
        for (LsfDiagnosticsSubcommand subcommand : LsfDiagnosticsSubcommand.values()) {
            root.then(Commands.literal(subcommand.commandName())
                    .executes(context -> execute(context.getSource(), subcommand, runtime)));
        }
        dispatcher.register(root);
    }

    private static int execute(CommandSourceStack source, LsfDiagnosticsSubcommand subcommand,
                               LsfQuicCommandRuntime runtime) {
        int permissionLevel = LsfQuicCommandRuntime.effectivePermissionLevel(source::hasPermission);
        LsfQuicCommandRuntime.Feedback feedback = new LsfQuicCommandRuntime.Feedback(
                message -> source.sendSuccess(() -> Component.literal(message), false),
                message -> source.sendFailure(Component.literal(message)));
        return LsfQuicCommandRuntime.reply(subcommand.commandName(), permissionLevel, runtime, feedback);
    }
}
