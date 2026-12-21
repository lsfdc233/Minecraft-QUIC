package top.lsfstudio.quic.diagnostics;

/**
 * Permission policy for the {@code /lsfquic} command. The levels follow Minecraft's vanilla
 * permission model: 0 everyone, 1 moderators, 2 gamemasters, 3 admins, 4 owners/console. Status
 * and the player list are available to gamemasters (2); connection identifiers and full transport
 * diagnostics require admins (3). This class stays pure logic; the real NeoForge registration lives
 * in {@code top.lsfstudio.quic.command.LsfQuicCommand} and routes through this same policy.
 */
public final class LsfDiagnosticsAccess {
    public static final int LEVEL_GAMEMASTERS = 2;
    public static final int LEVEL_ADMINS = 3;
    public static final String DENIED_MESSAGE = "You do not have permission to run this command.";

    private LsfDiagnosticsAccess() {
    }

    public static int requiredPermissionLevel(LsfDiagnosticsSubcommand subcommand) {
        if (subcommand == null) {
            throw new IllegalArgumentException("subcommand must not be null");
        }
        return switch (subcommand) {
            case STATUS, PLAYERS -> LEVEL_GAMEMASTERS;
            case CONNECTIONS, DIAGNOSTICS -> LEVEL_ADMINS;
        };
    }

    public static boolean isAllowed(LsfDiagnosticsSubcommand subcommand, int permissionLevel) {
        if (subcommand == null) {
            return false;
        }
        return permissionLevel >= requiredPermissionLevel(subcommand);
    }
}
