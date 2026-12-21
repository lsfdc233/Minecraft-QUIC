package top.lsfstudio.quic.diagnostics;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Pure Phase 5C command handler logic: subcommand parsing, permission gate and formatting. The
 * NeoForge {@code RegisterCommandsEvent} adapter in {@code top.lsfstudio.quic.command.LsfQuicCommand}
 * calls this class with the CommandSourceStack permission level and sends {@link Result#message()}
 * back. No Minecraft or NeoForge class is referenced here, so the whole policy/format path is
 * covered by ordinary unit tests.
 */
public final class LsfDiagnosticsCommand {
    /** Handler result. When {@code allowed} is false the message is a generic constant or usage text. */
    public record Result(boolean allowed, String message) {
    }

    private LsfDiagnosticsCommand() {
    }

    public static Result dispatch(String rawSubcommand, int permissionLevel, LsfTransportMetrics snapshot,
                                  List<LsfPlayerStatus> players) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(players, "players");
        return dispatchLazy(rawSubcommand, permissionLevel, () -> snapshot, () -> players, null);
    }

    /**
     * Lazy variant used by the real command adapter. Parsing and the permission gate run before any
     * supplier is touched, so denied or unknown invocations neither sample a snapshot nor allocate
     * player rows. Only the selected view is sampled: {@code players} is invoked only for the
     * {@code players} subcommand, and {@code snapshotSupplier} only for the other three views.
     *
     * @param playerMappingNote when non-null, the players view heading says "mapped" instead of
     *                          "online" and a trailing {@code note:} line explains provenance (for
     *                          the current server default, why the view is intentionally empty)
     */
    public static Result dispatchLazy(String rawSubcommand, int permissionLevel,
                                      Supplier<LsfTransportMetrics> snapshotSupplier,
                                      Supplier<List<LsfPlayerStatus>> playersSupplier,
                                      String playerMappingNote) {
        Objects.requireNonNull(snapshotSupplier, "snapshotSupplier");
        Objects.requireNonNull(playersSupplier, "playersSupplier");
        LsfDiagnosticsSubcommand subcommand = LsfDiagnosticsSubcommand.parse(rawSubcommand);
        if (subcommand == null) {
            return new Result(false, "Unknown LSF QUIC subcommand. Usage: " + usage());
        }
        if (!LsfDiagnosticsAccess.isAllowed(subcommand, permissionLevel)) {
            return new Result(false, LsfDiagnosticsAccess.DENIED_MESSAGE);
        }
        String message = switch (subcommand) {
            case STATUS -> LsfDiagnosticsFormatter.formatStatus(
                    Objects.requireNonNull(snapshotSupplier.get(), "snapshot supplier returned null"));
            case PLAYERS -> LsfDiagnosticsFormatter.formatPlayers(
                    Objects.requireNonNull(playersSupplier.get(), "players supplier returned null"),
                    playerMappingNote);
            case CONNECTIONS -> LsfDiagnosticsFormatter.formatConnections(
                    Objects.requireNonNull(snapshotSupplier.get(), "snapshot supplier returned null"));
            case DIAGNOSTICS -> LsfDiagnosticsFormatter.formatDiagnostics(
                    Objects.requireNonNull(snapshotSupplier.get(), "snapshot supplier returned null"));
        };
        return new Result(true, message);
    }

    public static String usage() {
        return "/lsfquic status|players|connections|diagnostics";
    }
}
