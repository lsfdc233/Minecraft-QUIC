package top.lsfstudio.quic.diagnostics;

import java.util.List;
import java.util.Objects;

/**
 * Pure Phase 5C command handler logic: subcommand parsing, permission gate and formatting. A
 * future NeoForge {@code RegisterCommandsEvent} adapter only has to call
 * {@link #dispatch(String, int, LsfTransportMetrics, List)} with the CommandSourceStack permission
 * level and send {@link Result#message()} back. No Minecraft or NeoForge class is referenced here,
 * so the whole policy/format path is covered by ordinary unit tests.
 */
public final class LsfDiagnosticsCommand {
    /** Handler result. When {@code allowed} is false the message is a generic constant. */
    public record Result(boolean allowed, String message) {
    }

    private LsfDiagnosticsCommand() {
    }

    public static Result dispatch(String rawSubcommand, int permissionLevel, LsfTransportMetrics snapshot,
                                  List<LsfPlayerStatus> players) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(players, "players");
        LsfDiagnosticsSubcommand subcommand = LsfDiagnosticsSubcommand.parse(rawSubcommand);
        if (subcommand == null) {
            return new Result(false, "Unknown LSF QUIC subcommand. Usage: " + usage());
        }
        if (!LsfDiagnosticsAccess.isAllowed(subcommand, permissionLevel)) {
            return new Result(false, LsfDiagnosticsAccess.DENIED_MESSAGE);
        }
        String message = switch (subcommand) {
            case STATUS -> LsfDiagnosticsFormatter.formatStatus(snapshot);
            case PLAYERS -> LsfDiagnosticsFormatter.formatPlayers(players);
            case CONNECTIONS -> LsfDiagnosticsFormatter.formatConnections(snapshot);
            case DIAGNOSTICS -> LsfDiagnosticsFormatter.formatDiagnostics(snapshot);
        };
        return new Result(true, message);
    }

    public static String usage() {
        return "/lsfquic status|players|connections|diagnostics";
    }
}
