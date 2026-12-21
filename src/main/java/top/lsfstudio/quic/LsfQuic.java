package top.lsfstudio.quic;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.lsfstudio.quic.command.LsfQuicCommand;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.server.QuicServerService;

/**
 * LSF QUIC Transport - an optional, two-sided NeoForge mod for Minecraft 1.21.1.
 *
 * <p>The Phase 1 raw tunnel keeps Minecraft's pipeline untouched and falls back to
 * vanilla TCP when QUIC is unavailable. Phase 2C adds an experimental, opt-in
 * Packet-aware mode (ALPN {@code lsf-quic/2}) that wraps wire-level Minecraft
 * packets in LSF Frame v2; it is disabled by default in both configs.</p>
 */
@Mod(LsfQuic.MOD_ID)
public final class LsfQuic {
    public static final String MOD_ID = "lsf_quic";
    public static final String PROTOCOL_ID = QuicProtocol.NAME;
    public static final String ALPN = QuicProtocol.ALPN;
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    public LsfQuic(IEventBus modEventBus, ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.COMMON, QuicConfig.SPEC);
        NeoForge.EVENT_BUS.addListener(LsfQuicCommand::onRegisterCommands);
        NeoForge.EVENT_BUS.addListener(QuicServerService::onServerStarting);
        NeoForge.EVENT_BUS.addListener(QuicServerService::onServerStopping);
        NeoForge.EVENT_BUS.addListener(QuicServerService::onServerStopped);
        LOGGER.info("LSF QUIC Transport loaded: {} (Phase 1 tunnel + opt-in Phase 2C packet-aware Frame v2)", QuicProtocol.NAME);
    }
}
