package top.lsfstudio.quic;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.ConfigSpec.CorrectionAction;
import com.electronwill.nightconfig.core.ConfigSpec.CorrectionListener;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import com.electronwill.nightconfig.toml.TomlWriter;
import net.neoforged.fml.config.IConfigSpec;
import net.neoforged.neoforge.common.ModConfigSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.lsfstudio.quic.backpressure.LsfSpillPolicy;
import top.lsfstudio.quic.transport.ServerPinResolver;

import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 6A: schema inventory, defaults, bounds, NeoForge correction/migration and the
 * QuicConfig validation that is reachable without starting an endpoint.
 *
 * <p>These tests use the real {@link QuicConfig#SPEC} and NightConfig correction path
 * ({@code ModConfigSpec.correct}/{@code acceptConfig}) so the behaviour locked in here is
 * the framework behaviour an operator actually gets, not a parallel test-only parser.
 * The field/default/range tables mirror docs/deployment/configuration.md.</p>
 */
class QuicConfigSchemaTest {

    private static final String PIN_A = "a".repeat(64);
    private static final String PIN_B = "b".repeat(64);

    /** Every documented key and its exact default, in TOML document order. */
    private static final Map<String, Object> DEFAULTS = defaults();

    /** Every integer field and its inclusive [min, max] bounds from defineInRange. */
    private static final Map<String, int[]> RANGES = ranges();

    private static Map<String, Object> defaults() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("client.enabled", true);
        m.put("client.prefer_quic", true);
        m.put("client.packet_aware", false);
        m.put("client.multi_stream", false);
        m.put("client.fallback_tcp", true);
        m.put("client.connect_timeout_ms", 1500);
        m.put("client.idle_timeout_ms", 30000);
        m.put("client.trusted_server_pins", List.of());
        m.put("server.enabled", true);
        m.put("server.packet_aware", false);
        m.put("server.multi_stream", false);
        m.put("server.project_remote_address", false);
        m.put("server.integrated_enabled", false);
        m.put("server.bind_address", "0.0.0.0");
        m.put("server.backend_address", "127.0.0.1");
        m.put("server.certificate_path", "lsf_quic/server-cert.pem");
        m.put("server.private_key_path", "lsf_quic/server-key.pem");
        m.put("server.auto_generate_certificate", true);
        m.put("server.handshake_timeout_ms", 3000);
        m.put("server.idle_timeout_ms", 30000);
        m.put("server.max_bidirectional_streams", 1);
        m.put("server.max_connections", 256);
        m.put("server.stream_buffer_bytes", 1048576);
        m.put("server.connection_buffer_bytes", 4194304);
        m.put("multi_stream_spill.enabled", false);
        m.put("multi_stream_spill.directory", "lsf_quic/spool");
        m.put("multi_stream_spill.per_stream_bytes", 8388608);
        m.put("multi_stream_spill.total_bytes", 16777216);
        return Collections.unmodifiableMap(m);
    }

    private static Map<String, int[]> ranges() {
        Map<String, int[]> m = new LinkedHashMap<>();
        m.put("client.connect_timeout_ms", new int[]{100, 30000});
        m.put("client.idle_timeout_ms", new int[]{5000, 300000});
        m.put("server.handshake_timeout_ms", new int[]{250, 30000});
        m.put("server.idle_timeout_ms", new int[]{5000, 300000});
        m.put("server.max_bidirectional_streams", new int[]{1, 64});
        m.put("server.max_connections", new int[]{1, 10000});
        m.put("server.stream_buffer_bytes", new int[]{65536, 16777216});
        m.put("server.connection_buffer_bytes", new int[]{131072, 67108864});
        m.put("multi_stream_spill.per_stream_bytes", new int[]{1024, 536870912});
        m.put("multi_stream_spill.total_bytes", new int[]{1024, 1073741824});
        return Collections.unmodifiableMap(m);
    }

    /** Drops the loaded-config link (and NeoForge's NONE-restart caches) after every test. */
    @AfterEach
    void unloadConfig() {
        QuicConfig.SPEC.acceptConfig(null);
    }

    @Test
    void schemaMatchesDocumentedInventoryAndKeepsConservativeDefaults() {
        Map<String, ModConfigSpec.ValueSpec> specs = leafSpecs();
        assertEquals(DEFAULTS.keySet(), specs.keySet(),
                "QuicConfig field inventory changed: update docs/deployment/configuration.md");
        assertEquals(28, specs.size());
        for (Map.Entry<String, Object> entry : DEFAULTS.entrySet()) {
            ModConfigSpec.ValueSpec spec = specs.get(entry.getKey());
            assertEquals(entry.getValue(), spec.getDefault(), entry.getKey());
            assertNotNull(spec.getComment(), "every field carries a generated TOML comment: " + entry.getKey());
            assertEquals(ModConfigSpec.RestartType.NONE, spec.restartType(),
                    "NeoForge spec reload metadata is NONE for every field: " + entry.getKey());
        }

        // Phase 6A safety defaults that must not be flipped by this task.
        assertEquals(Boolean.FALSE, QuicConfig.SERVER_PROJECT_REMOTE_ADDRESS.getDefault());
        assertEquals(Boolean.FALSE, QuicConfig.MULTI_STREAM_SPILL_ENABLED.getDefault());
        assertEquals(Boolean.FALSE, QuicConfig.CLIENT_PACKET_AWARE.getDefault());
        assertEquals(Boolean.FALSE, QuicConfig.CLIENT_MULTI_STREAM.getDefault());
        assertEquals(Boolean.FALSE, QuicConfig.SERVER_PACKET_AWARE.getDefault());
        assertEquals(Boolean.FALSE, QuicConfig.SERVER_MULTI_STREAM.getDefault());
        assertEquals(Boolean.FALSE, QuicConfig.SERVER_INTEGRATED_ENABLED.getDefault());
        assertEquals(Boolean.TRUE, QuicConfig.CLIENT_FALLBACK_TCP.getDefault());
        assertEquals(List.of(), QuicConfig.CLIENT_TRUSTED_SERVER_PINS.getDefault());

        // Pin verification is unconditional in the TLS manager; the schema must not grow an
        // opt-out switch (no verify/insecure/skip key exists among the 28 documented fields).
        for (String path : specs.keySet()) {
            String key = path.toLowerCase(Locale.ROOT);
            assertFalse(key.contains("verify") || key.contains("verification") || key.contains("insecure")
                    || key.contains("skip_pin") || key.contains("trust_all"),
                    "configuration must not expose a way to disable certificate pin verification: " + path);
        }
    }

    @Test
    void integerRangeMetadataMatchesDocumentedBounds() {
        Map<String, ModConfigSpec.ValueSpec> specs = leafSpecs();
        Set<String> integerFields = new LinkedHashSet<>();
        for (Map.Entry<String, ModConfigSpec.ValueSpec> entry : specs.entrySet()) {
            if (entry.getValue().getDefault() instanceof Integer) {
                integerFields.add(entry.getKey());
            }
        }
        assertEquals(RANGES.keySet(), integerFields);
        for (Map.Entry<String, int[]> entry : RANGES.entrySet()) {
            ModConfigSpec.ValueSpec spec = specs.get(entry.getKey());
            ModConfigSpec.Range<?> range = spec.getRange();
            assertNotNull(range, "missing range metadata: " + entry.getKey());
            int min = entry.getValue()[0];
            int max = entry.getValue()[1];
            assertEquals(Integer.valueOf(min), range.getMin(), entry.getKey());
            assertEquals(Integer.valueOf(max), range.getMax(), entry.getKey());
            assertTrue(spec.test(min), entry.getKey() + " accepts its min");
            assertTrue(spec.test(max), entry.getKey() + " accepts its max");
            if (min > Integer.MIN_VALUE) {
                assertFalse(spec.test(min - 1), entry.getKey() + " rejects min-1");
            }
            if (max < Integer.MAX_VALUE) {
                assertFalse(spec.test(max + 1), entry.getKey() + " rejects max+1");
            }
            int defaultValue = (Integer) spec.getDefault();
            assertTrue(defaultValue >= min && defaultValue <= max, entry.getKey() + " default is inside its range");
        }
    }

    @Test
    void correctionFillsAnEmptyConfigWithDefaultsAndAcceptLoadsThem() {
        CommentedConfig config = CommentedConfig.inMemory();
        assertFalse(QuicConfig.SPEC.isCorrect(config), "an empty config is not correct before the fill step");

        List<Correction> filled = new ArrayList<>();
        int corrected = QuicConfig.SPEC.correct(config, recording(filled));

        assertTrue(corrected > 0, "missing fields are added by the NeoForge correction path");
        assertTrue(QuicConfig.SPEC.isCorrect(config), "the corrected config must be correct on the next start");
        accept(config);

        assertTrue(QuicConfig.SPEC.isLoaded());
        for (Map.Entry<String, Object> entry : DEFAULTS.entrySet()) {
            assertEquals(entry.getValue(), get(config, entry.getKey()), entry.getKey());
        }
        assertEquals(Boolean.FALSE, QuicConfig.SERVER_PROJECT_REMOTE_ADDRESS.get());
        assertEquals(Boolean.FALSE, QuicConfig.MULTI_STREAM_SPILL_ENABLED.get());
        assertEquals(List.of(), QuicConfig.CLIENT_TRUSTED_SERVER_PINS.get());

        // The corrected config is a complete TOML document that round-trips without further correction.
        String toml = writeToml(config);
        assertTrue(toml.contains("[client]"));
        assertTrue(toml.contains("[server]"));
        assertTrue(toml.contains("[multi_stream_spill]"));
        CommentedConfig reparsed = new TomlParser().parse(new StringReader(toml));
        assertTrue(QuicConfig.SPEC.isCorrect(reparsed), "persisted default document must reload cleanly");
        for (Map.Entry<String, Object> entry : DEFAULTS.entrySet()) {
            assertEquals(entry.getValue(), get(reparsed, entry.getKey()), entry.getKey());
        }
    }

    @Test
    void outOfRangeIntegersAreClampedToTheirBoundsWithCorrectionEvidence() {
        for (Map.Entry<String, int[]> entry : RANGES.entrySet()) {
            String path = entry.getKey();
            int min = entry.getValue()[0];
            int max = entry.getValue()[1];

            CommentedConfig below = defaultsConfig();
            set(below, path, min - 1);
            List<Correction> belowEvents = new ArrayList<>();
            assertEquals(1, QuicConfig.SPEC.correct(below, recording(belowEvents)), path);
            assertEquals(min, ((Number) get(below, path)).intValue(), path + " below min is clamped to min");
            assertEquals(1, belowEvents.size());
            assertEquals(CorrectionAction.REPLACE, belowEvents.get(0).action);
            assertEquals(pathParts(path), belowEvents.get(0).path);
            assertEquals(min - 1, ((Number) belowEvents.get(0).before).intValue());
            assertEquals(min, ((Number) belowEvents.get(0).after).intValue());
            assertTrue(QuicConfig.SPEC.isCorrect(below));

            CommentedConfig above = defaultsConfig();
            set(above, path, max + 1);
            List<Correction> aboveEvents = new ArrayList<>();
            assertEquals(1, QuicConfig.SPEC.correct(above, recording(aboveEvents)), path);
            assertEquals(max, ((Number) get(above, path)).intValue(), path + " above max is clamped to max");
            assertEquals(1, aboveEvents.size());
            assertEquals(pathParts(path), aboveEvents.get(0).path);
            assertEquals(max + 1, ((Number) aboveEvents.get(0).before).intValue());
            assertEquals(max, ((Number) aboveEvents.get(0).after).intValue());
            assertTrue(QuicConfig.SPEC.isCorrect(above));
        }
    }

    @Test
    void wrongTypesUnknownKeysAndInvalidPinListElementsAreCorrectedByNeoForge() {
        CommentedConfig config = defaultsConfig();
        set(config, "client.enabled", "not-a-boolean");
        set(config, "server.bind_address", 12345);
        set(config, "legacy_unknown_key", true);
        List<Object> badPinList = new ArrayList<>();
        badPinList.add(42);
        config.set(pathParts("client.trusted_server_pins"), badPinList);
        assertFalse(QuicConfig.SPEC.isCorrect(config));

        List<Correction> events = new ArrayList<>();
        int corrected = QuicConfig.SPEC.correct(config, recording(events));

        assertTrue(corrected >= 4, "wrong types, unknown keys and the bad pin list are all corrected");
        assertEquals(Boolean.TRUE, get(config, "client.enabled"));
        assertEquals("0.0.0.0", get(config, "server.bind_address"));
        assertNull(config.valueMap().get("legacy_unknown_key"), "unknown keys are removed, not preserved");
        assertEquals(List.of(), get(config, "client.trusted_server_pins"),
                "an all-invalid String list falls back to the empty default pin list");
        assertTrue(events.stream().anyMatch(e -> e.action == CorrectionAction.REPLACE
                && e.path.equals(pathParts("client.enabled"))));
        assertTrue(events.stream().anyMatch(e -> e.action == CorrectionAction.REMOVE
                && e.path.equals(pathParts("legacy_unknown_key"))));
        assertTrue(events.stream().anyMatch(e -> e.action == CorrectionAction.REPLACE
                && e.path.equals(pathParts("client.trusted_server_pins"))));
        assertTrue(QuicConfig.SPEC.isCorrect(config));
    }

    @Test
    void legacyConfigKeepsExplicitValuesAndReceivesOnlyMissingDefaults() {
        String legacyToml = legacyConfigToml();
        CommentedConfig config = new TomlParser().parse(new StringReader(legacyToml));
        List<Correction> events = new ArrayList<>();

        int corrected = QuicConfig.SPEC.correct(config, recording(events));

        assertTrue(corrected > 0, "an old-shape config needs migration corrections");
        for (Map.Entry<String, Object> entry : legacyValues().entrySet()) {
            assertEquals(entry.getValue(), get(config, entry.getKey()), "preserved legacy value: " + entry.getKey());
            assertFalse(events.stream().anyMatch(e -> e.path.equals(pathParts(entry.getKey())) && e.action != CorrectionAction.ADD),
                    "existing legacy value must not be replaced/removed: " + entry.getKey());
        }
        for (Map.Entry<String, Object> entry : DEFAULTS.entrySet()) {
            if (legacyValues().containsKey(entry.getKey())) {
                continue;
            }
            assertEquals(entry.getValue(), get(config, entry.getKey()), "new field default: " + entry.getKey());
            assertTrue(events.stream().anyMatch(e -> e.action == CorrectionAction.ADD
                            && e.path.equals(pathParts(entry.getKey())) && entry.getValue().equals(e.after)),
                    "missing field is added by migration: " + entry.getKey());
        }
        assertTrue(QuicConfig.SPEC.isCorrect(config));
        List<Correction> secondPass = new ArrayList<>();
        assertEquals(0, QuicConfig.SPEC.correct(config, recording(secondPass)), "migration is idempotent");
        assertTrue(secondPass.isEmpty());

        accept(config);
        assertEquals(Boolean.FALSE, QuicConfig.CLIENT_ENABLED.get(), "legacy opt-out survives migration");
        assertEquals(Boolean.FALSE, QuicConfig.SERVER_PROJECT_REMOTE_ADDRESS.get(),
                "the new projection field defaults off even for an old config");
        assertEquals(List.of("play.example.com:25565=" + PIN_A), QuicConfig.CLIENT_TRUSTED_SERVER_PINS.get());
    }

    @Test
    void migratedLegacyPinStaysCurrentWhilePreviousOnlyIntentFailsClosed() {
        CommentedConfig config = defaultsConfig();
        config.set(pathParts("client.trusted_server_pins"),
                new ArrayList<>(List.of("play.example.com:25565=" + PIN_A)));
        accept(config);

        ServerPinResolver.Resolution legacy = ServerPinResolver.resolveForEndpoint(
                QuicConfig.CLIENT_TRUSTED_SERVER_PINS.get(), "PLAY.example.com", 25565);
        assertEquals(ServerPinResolver.Status.CONFIGURED, legacy.status(),
                "legacy host:port=HEX entries remain a current pin after load");
        assertTrue(legacy.policy().previousPin().isEmpty());
        assertTrue(legacy.warnings().isEmpty());

        config.set(pathParts("client.trusted_server_pins"),
                new ArrayList<>(List.of("play.example.com:25565=" + PIN_B + ";previous_until=2030-01-01T00:00:00Z")));
        accept(config);
        ServerPinResolver.Resolution misconfigured = ServerPinResolver.resolveForEndpoint(
                QuicConfig.CLIENT_TRUSTED_SERVER_PINS.get(), "play.example.com", 25565);
        assertEquals(ServerPinResolver.Status.MISCONFIGURED, misconfigured.status(),
                "a previous-only endpoint must fail closed even though fallback_tcp defaults to true");
        assertFalse(misconfigured.hasPolicy());
        assertTrue(misconfigured.problem().contains("no usable current pin"));
        assertEquals(Boolean.TRUE, QuicConfig.CLIENT_FALLBACK_TCP.get());
    }

    @Test
    void spillIsDisabledByDefaultAndSkipsCrossFieldValidationWhileDisabled() {
        CommentedConfig config = defaultsConfig();
        accept(config);

        assertFalse(QuicConfig.MULTI_STREAM_SPILL_ENABLED.get());
        assertEquals(LsfSpillPolicy.disabled(), QuicConfig.multiStreamSpillPolicy());

        // Both values are individually inside their schema range but violate per_stream <= total.
        set(config, "multi_stream_spill.per_stream_bytes", 2_000_000);
        set(config, "multi_stream_spill.total_bytes", 1_000_000);
        accept(config);
        assertFalse(QuicConfig.MULTI_STREAM_SPILL_ENABLED.get());
        assertEquals(LsfSpillPolicy.disabled(), QuicConfig.multiStreamSpillPolicy(),
                "the cross-field quota check is only reached when spill is explicitly enabled");
    }

    @Test
    void enabledSpillValidatesQuotasAndDirectoryAtUse(@TempDir Path tempDir) {
        CommentedConfig config = defaultsConfig();
        set(config, "multi_stream_spill.enabled", true);
        set(config, "multi_stream_spill.per_stream_bytes", 2_000_000);
        set(config, "multi_stream_spill.total_bytes", 1_000_000);
        accept(config);

        IllegalArgumentException quota = assertThrows(IllegalArgumentException.class, QuicConfig::multiStreamSpillPolicy);
        assertTrue(quota.getMessage().contains("multi_stream_spill.per_stream_bytes (2000000)"), quota.getMessage());
        assertTrue(quota.getMessage().contains("total_bytes (1000000)"), quota.getMessage());

        set(config, "multi_stream_spill.per_stream_bytes", 8 * 1024 * 1024);
        set(config, "multi_stream_spill.total_bytes", 16 * 1024 * 1024);
        set(config, "multi_stream_spill.directory", "   ");
        accept(config);
        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class, QuicConfig::multiStreamSpillPolicy);
        assertTrue(blank.getMessage().contains("multi_stream_spill.directory must not be blank when spill is enabled"),
                blank.getMessage());

        set(config, "multi_stream_spill.directory", tempDir.resolve("nested/../spool").toString());
        accept(config);
        LsfSpillPolicy policy = QuicConfig.multiStreamSpillPolicy();
        assertTrue(policy.enabled());
        assertEquals(tempDir.resolve("spool").toAbsolutePath().normalize(), policy.directory());
        assertEquals(8L * 1024 * 1024, policy.perStreamBytes());
        assertEquals(16L * 1024 * 1024, policy.totalBytes());
    }

    @Test
    void configPathsResolveRelativeToConfigDirAndNormalise(@TempDir Path tempDir) {
        Path configDir = tempDir.resolve("instance/config");
        assertEquals(configDir.resolve("lsf_quic/server-cert.pem").normalize(),
                QuicConfig.resolveConfigPath(configDir, (String) DEFAULTS.get("server.certificate_path")));
        assertEquals(configDir.resolve("lsf_quic/server-key.pem").normalize(),
                QuicConfig.resolveConfigPath(configDir, (String) DEFAULTS.get("server.private_key_path")));
        assertEquals(configDir.resolve("lsf_quic/spool").normalize(),
                QuicConfig.resolveConfigPath(configDir, (String) DEFAULTS.get("multi_stream_spill.directory")));
        assertEquals(configDir.resolve("lsf_quic/spool").normalize(),
                QuicConfig.resolveConfigPath(configDir, "lsf_quic/../lsf_quic/spool"));

        Path absolute = tempDir.resolve("elsewhere/../certs/server.pem").toAbsolutePath();
        assertEquals(absolute.normalize(), QuicConfig.resolveConfigPath(configDir, absolute.toString()),
                "absolute paths never get the config directory prepended");
        assertEquals(configDir.resolve("  spaced").normalize(),
                QuicConfig.resolveConfigPath(configDir, "  spaced"),
                "path strings are not trimmed or otherwise rewritten");
    }

    // ---- helpers ----------------------------------------------------------------

    private static Map<String, ModConfigSpec.ValueSpec> leafSpecs() {
        Map<String, ModConfigSpec.ValueSpec> out = new LinkedHashMap<>();
        collectSpec(QuicConfig.SPEC.getSpec(), List.of(), out);
        return out;
    }

    private static void collectSpec(UnmodifiableConfig node, List<String> prefix,
                                    Map<String, ModConfigSpec.ValueSpec> out) {
        for (Map.Entry<String, Object> entry : node.valueMap().entrySet()) {
            List<String> path = new ArrayList<>(prefix);
            path.add(entry.getKey());
            Object value = entry.getValue();
            if (value instanceof ModConfigSpec.ValueSpec spec) {
                out.put(String.join(".", path), spec);
            } else if (value instanceof UnmodifiableConfig child) {
                collectSpec(child, path, out);
            } else {
                throw new AssertionError("unexpected spec node at " + path + ": " + value);
            }
        }
    }

    private static List<String> pathParts(String path) {
        return List.of(path.split("\\."));
    }

    private static Object get(CommentedConfig config, String path) {
        return config.get(pathParts(path));
    }

    private static void set(CommentedConfig config, String path, Object value) {
        config.set(pathParts(path), value);
    }

    private static CommentedConfig defaultsConfig() {
        CommentedConfig config = CommentedConfig.inMemory();
        QuicConfig.SPEC.correct(config);
        assertTrue(QuicConfig.SPEC.isCorrect(config), "fixture must start from a fully corrected default config");
        return config;
    }

    private static String writeToml(CommentedConfig config) {
        StringWriter out = new StringWriter();
        new TomlWriter().write(config, out);
        return out.toString();
    }

    private static CorrectionListener recording(List<Correction> sink) {
        return (action, path, before, after) -> sink.add(new Correction(action, List.copyOf(path), before, after));
    }

    private record Correction(CorrectionAction action, List<String> path, Object before, Object after) {
    }

    /**
     * Installs an already-correct config into the real spec so the production getters work.
     * FML seals {@code IConfigSpec.ILoadedConfig} to its package-private
     * {@code net.neoforged.fml.config.LoadedConfig} record, so build that real record
     * reflectively. Save hooks are null on purpose: these tests only accept configs that are
     * already correct, which means the framework never calls {@code save()} here.
     */
    private static void accept(CommentedConfig config) {
        assertTrue(QuicConfig.SPEC.isCorrect(config), "fixture must be corrected before acceptConfig");
        try {
            Class<?> loadedType = Class.forName("net.neoforged.fml.config.LoadedConfig");
            Class<?> modConfigType = Class.forName("net.neoforged.fml.config.ModConfig");
            var ctor = loadedType.getDeclaredConstructor(CommentedConfig.class, Path.class, modConfigType);
            ctor.setAccessible(true);
            IConfigSpec.ILoadedConfig loaded = (IConfigSpec.ILoadedConfig) ctor.newInstance(config, null, null);
            QuicConfig.SPEC.acceptConfig(loaded);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("could not install the real LoadedConfig record for the test", e);
        }
    }

    /** A pre-Phase-2C/4/5D-style file: only the original raw-tunnel fields and a legacy pin. */
    private static String legacyConfigToml() {
        return String.join("\n",
                "[client]",
                "enabled = false",
                "prefer_quic = false",
                "fallback_tcp = false",
                "connect_timeout_ms = 2500",
                "idle_timeout_ms = 45000",
                "trusted_server_pins = [\"play.example.com:25565=" + PIN_A + "\"]",
                "",
                "[server]",
                "enabled = true",
                "bind_address = \"127.0.0.1\"",
                "backend_address = \"127.0.0.1\"",
                "certificate_path = \"certs/server.pem\"",
                "private_key_path = \"certs/server.key\"",
                "auto_generate_certificate = false",
                "handshake_timeout_ms = 5000",
                "idle_timeout_ms = 60000",
                "max_connections = 64",
                "stream_buffer_bytes = 262144",
                "connection_buffer_bytes = 8388608"
        );
    }

    private static Map<String, Object> legacyValues() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("client.enabled", false);
        m.put("client.prefer_quic", false);
        m.put("client.fallback_tcp", false);
        m.put("client.connect_timeout_ms", 2500);
        m.put("client.idle_timeout_ms", 45000);
        m.put("client.trusted_server_pins", List.of("play.example.com:25565=" + PIN_A));
        m.put("server.enabled", true);
        m.put("server.bind_address", "127.0.0.1");
        m.put("server.backend_address", "127.0.0.1");
        m.put("server.certificate_path", "certs/server.pem");
        m.put("server.private_key_path", "certs/server.key");
        m.put("server.auto_generate_certificate", false);
        m.put("server.handshake_timeout_ms", 5000);
        m.put("server.idle_timeout_ms", 60000);
        m.put("server.max_connections", 64);
        m.put("server.stream_buffer_bytes", 262144);
        m.put("server.connection_buffer_bytes", 8388608);
        return Collections.unmodifiableMap(m);
    }
}
