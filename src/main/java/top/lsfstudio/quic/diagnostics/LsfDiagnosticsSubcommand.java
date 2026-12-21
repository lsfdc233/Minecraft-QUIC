package top.lsfstudio.quic.diagnostics;

import java.util.Locale;

/** The four Phase 5C subcommands. Parsing is case-insensitive and never touches Minecraft types. */
public enum LsfDiagnosticsSubcommand {
    STATUS("status"),
    PLAYERS("players"),
    CONNECTIONS("connections"),
    DIAGNOSTICS("diagnostics");

    private final String commandName;

    LsfDiagnosticsSubcommand(String commandName) {
        this.commandName = commandName;
    }

    public String commandName() {
        return commandName;
    }

    /** Returns the subcommand or null for an unknown/blank token. */
    public static LsfDiagnosticsSubcommand parse(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (LsfDiagnosticsSubcommand subcommand : values()) {
            if (subcommand.commandName.equals(normalized)) {
                return subcommand;
            }
        }
        return null;
    }
}
