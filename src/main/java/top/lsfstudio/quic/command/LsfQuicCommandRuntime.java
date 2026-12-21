package top.lsfstudio.quic.command;

import top.lsfstudio.quic.diagnostics.LsfDiagnosticsCommand;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.diagnostics.LsfPlayerStatus;
import top.lsfstudio.quic.diagnostics.LsfTransportMetrics;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

/**
 * Pure (Minecraft-free) runtime, permission-level recovery and feedback routing behind the
 * NeoForge {@code /lsfquic} command. It wires the existing
 * {@link LsfDiagnosticsManager#snapshot()} and the currently unavailable per-player mapping into
 * {@link LsfDiagnosticsCommand#dispatchLazy}. Sampling reads only in-memory state (no disk or
 * network IO, no blocking wait) and is skipped entirely for unknown or denied invocations.
 *
 * <p>The NeoForge adapter {@code LsfQuicCommand} is only a thin Brigadier/source binding over this
 * class, so permission conversion, success/failure feedback routing and all outputs are covered by
 * ordinary JUnit tests without a Minecraft server instance.</p>
 *
 * <p><strong>Player rows boundary:</strong> there is no trustworthy player-to-
 * {@code LsfConnectionContext} mapping in this phase. The production default therefore returns an
 * empty list together with an explicit {@link #PLAYERS_UNAVAILABLE_NOTE}; it never guesses rows
 * from the online player list, connection order or endpoint addresses.</p>
 */
public final class LsfQuicCommandRuntime {
    /** Root literal registered on the server command dispatcher. */
    public static final String ROOT_COMMAND = "lsfquic";
    /** Highest vanilla permission level (owner/console); used only to recover a source's level. */
    public static final int MAX_VANILLA_PERMISSION_LEVEL = 4;
    /** Honest explanation printed by {@code /lsfquic players} until a real player mapping exists. */
    public static final String PLAYERS_UNAVAILABLE_NOTE =
            "per-player transport mapping is not implemented; no player rows are fabricated and this is not an online-player count";

    private final Supplier<LsfTransportMetrics> snapshots;
    private final Supplier<List<LsfPlayerStatus>> players;
    private final String playersNote;

    /** Result receiver seam: allowed views go to success, denied/unknown replies go to failure. */
    record Feedback(Consumer<String> success, Consumer<String> failure) {
        Feedback {
            Objects.requireNonNull(success, "success");
            Objects.requireNonNull(failure, "failure");
        }
    }

    LsfQuicCommandRuntime(Supplier<LsfTransportMetrics> snapshots,
                          Supplier<List<LsfPlayerStatus>> players,
                          String playersNote) {
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
        this.players = Objects.requireNonNull(players, "players");
        this.playersNote = playersNote;
    }

    /** Production wiring: existing in-memory diagnostics snapshot plus an honestly empty players view. */
    public static LsfQuicCommandRuntime serverDefaults() {
        return new LsfQuicCommandRuntime(LsfDiagnosticsManager::snapshot, List::of, PLAYERS_UNAVAILABLE_NOTE);
    }

    /** Parses, enforces {@code LsfDiagnosticsAccess}, samples lazily and formats one subcommand. */
    public LsfDiagnosticsCommand.Result execute(String rawSubcommand, int permissionLevel) {
        return LsfDiagnosticsCommand.dispatchLazy(rawSubcommand, permissionLevel, snapshots, players, playersNote);
    }

    /** Usage line shown for bare {@code /lsfquic} without touching any supplier. */
    static String usageMessage() {
        return "Usage: " + LsfDiagnosticsCommand.usage();
    }

    /**
     * Routes one already-parsed subcommand through this runtime and reports through {@link Feedback}.
     * Returns {@code 1} when the view was allowed and sent, {@code 0} for denied/unknown (failure
     * only). This is the adapter's source-independent routing seam.
     */
    static int reply(String rawSubcommand, int permissionLevel, LsfQuicCommandRuntime runtime, Feedback feedback) {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(feedback, "feedback");
        LsfDiagnosticsCommand.Result result = runtime.execute(rawSubcommand, permissionLevel);
        if (result.allowed()) {
            feedback.success().accept(result.message());
            return 1;
        }
        feedback.failure().accept(result.message());
        return 0;
    }

    /**
     * Recovers the effective vanilla permission level (0..4) from {@code hasPermission(int)}. The
     * diagnostics policy only uses thresholds 2 and 3, but keeping the real level avoids redefining
     * vanilla/NeoForge permission semantics.
     */
    static int effectivePermissionLevel(IntPredicate hasPermission) {
        Objects.requireNonNull(hasPermission, "hasPermission");
        for (int level = MAX_VANILLA_PERMISSION_LEVEL; level >= 0; level--) {
            if (hasPermission.test(level)) {
                return level;
            }
        }
        return 0;
    }
}
