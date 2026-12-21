package top.lsfstudio.quic.diagnostics;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Pure text formatter for Phase 5A snapshots and the Phase 5C status/players/connections/diagnostics
 * views. It only reads the immutable snapshot passed in: no Minecraft types, no IO, no mutable
 * state. Output is plain ASCII with stable keys so it can be diffed and unit-tested.
 */
public final class LsfDiagnosticsFormatter {
    private LsfDiagnosticsFormatter() {
    }

    public static String formatStatus(LsfTransportMetrics metrics) {
        Objects.requireNonNull(metrics, "metrics");
        StringBuilder out = new StringBuilder();
        out.append("LSF QUIC status\n");
        appendService(out, metrics.service());
        out.append("active quic connections: ").append(metrics.activeConnections()).append('\n');
        out.append("connections created: ").append(metrics.totalConnectionsCreated())
                .append(", closed: ").append(metrics.totalConnectionsClosed()).append('\n');
        out.append("fallback count: ").append(metrics.fallbackCount());
        appendFallbackBreakdown(out, metrics.fallbacksByReason());
        out.append('\n');
        out.append("reconnect count: ").append(metrics.reconnectCount()).append('\n');
        return out.toString();
    }

    public static String formatConnections(LsfTransportMetrics metrics) {
        Objects.requireNonNull(metrics, "metrics");
        StringBuilder out = new StringBuilder();
        out.append("LSF QUIC connections (").append(metrics.activeConnections()).append(" active)\n");
        if (metrics.connections().isEmpty()) {
            out.append("(none)\n");
            return out.toString();
        }
        for (LsfConnectionSnapshot connection : metrics.connections()) {
            appendConnectionSummary(out, connection);
        }
        return out.toString();
    }

    public static String formatDiagnostics(LsfTransportMetrics metrics) {
        Objects.requireNonNull(metrics, "metrics");
        StringBuilder out = new StringBuilder();
        out.append("LSF QUIC diagnostics\n");
        out.append("-- service --\n");
        appendService(out, metrics.service());
        out.append("connections created: ").append(metrics.totalConnectionsCreated())
                .append(", closed: ").append(metrics.totalConnectionsClosed()).append('\n');
        out.append("fallback count: ").append(metrics.fallbackCount());
        appendFallbackBreakdown(out, metrics.fallbacksByReason());
        out.append('\n');
        out.append("reconnect count: ").append(metrics.reconnectCount()).append('\n');
        out.append("-- aggregate --\n");
        out.append("queued: ").append(metrics.totalQueuedBytes()).append(" B / ")
                .append(metrics.totalQueuedFrames()).append(" frames; mailbox: ")
                .append(metrics.totalMailboxBytes()).append(" B / ")
                .append(metrics.totalMailboxFrames()).append(" frames\n");
        out.append("spill pending: ").append(metrics.totalSpillPendingBytes()).append(" B / ")
                .append(metrics.totalSpillPendingFrames()).append(" frames; spill file: ")
                .append(metrics.totalSpillFileBytes()).append(" B; dependency pending: ")
                .append(metrics.totalDependencyPending()).append('\n');
        out.append("tx: ").append(metrics.totalFramesSent()).append(" frames / ")
                .append(metrics.totalBytesSent()).append(" B; rx: ")
                .append(metrics.totalFramesReceived()).append(" frames / ")
                .append(metrics.totalBytesReceived()).append(" B\n");
        out.append("congestion state: n/a (Kwik 0.12.5 exposes no congestion-controller state)\n");
        out.append("note: SERVER backend= is the local Minecraft listener endpoint (not the remote client); reconnect=n/a for non-client rows\n");
        out.append("-- connections (").append(metrics.activeConnections()).append(") --\n");
        if (metrics.connections().isEmpty()) {
            out.append("(none)\n");
        }
        for (LsfConnectionSnapshot connection : metrics.connections()) {
            appendConnectionDetail(out, connection);
        }
        out.append("-- recent failures (").append(metrics.recentFailures().size()).append(") --\n");
        if (metrics.recentFailures().isEmpty()) {
            out.append("(none)\n");
        }
        for (LsfFailureRecord failure : metrics.recentFailures()) {
            out.append(Instant.ofEpochMilli(failure.timestampMillis())).append(" [")
                    .append(failure.role()).append("] ").append(failure.source()).append(": ")
                    .append(failure.detail()).append('\n');
        }
        return out.toString();
    }

    public static String formatPlayers(List<LsfPlayerStatus> players) {
        return formatPlayers(players, null);
    }

    /**
     * Player view with an explicit provenance/unavailability note. When {@code mappingNote} is
     * non-null, the heading count is labelled "mapped" (not "online") and the note is emitted as a
     * final {@code note:} line. This prevents the intentionally unmapped server default from
     * presenting zero rows as a real online-player count.
     */
    public static String formatPlayers(List<LsfPlayerStatus> players, String mappingNote) {
        Objects.requireNonNull(players, "players");
        StringBuilder out = new StringBuilder();
        out.append("LSF QUIC players (").append(players.size())
                .append(mappingNote == null ? " online" : " mapped").append(")\n");
        for (LsfPlayerStatus player : players) {
            out.append(player.name()).append(": mode=").append(player.transportMode())
                    .append(" quicState=").append(player.quicState()).append('\n');
        }
        if (mappingNote != null) {
            out.append("note: ").append(mappingNote).append('\n');
        }
        return out.toString();
    }

    private static void appendService(StringBuilder out, LsfServiceStatus service) {
        if (service.running()) {
            String bind = service.bindAddress() == null || service.bindAddress().isBlank()
                    ? "0.0.0.0" : service.bindAddress();
            out.append("server: RUNNING\n");
            out.append("listen: udp://").append(bind).append(':').append(service.listenPort())
                    .append(" (packet_aware=").append(service.packetAware())
                    .append(", multi_stream=").append(service.multiStream()).append(")\n");
        } else {
            out.append("server: STOPPED\n");
            out.append("listen: -\n");
        }
    }

    private static void appendFallbackBreakdown(StringBuilder out, Map<LsfFallbackReason, Long> byReason) {
        if (byReason == null || byReason.isEmpty()) {
            return;
        }
        boolean any = false;
        StringBuilder parts = new StringBuilder();
        for (LsfFallbackReason reason : LsfFallbackReason.values()) {
            long count = byReason.getOrDefault(reason, 0L);
            if (count <= 0L) {
                continue;
            }
            if (any) {
                parts.append(", ");
            }
            parts.append(reason.name()).append('=').append(count);
            any = true;
        }
        if (any) {
            out.append(" {").append(parts).append('}');
        }
    }

    private static void appendConnectionSummary(StringBuilder out, LsfConnectionSnapshot c) {
        appendConnectionHeader(out, c);
        appendQuicLine(out, c.quic());
        LsfRelayMetrics relay = c.relay();
        out.append("  tx: ").append(relay.outboundFrames()).append(" frames / ")
                .append(relay.outboundBytes()).append(" B (avg ")
                .append(String.format(Locale.ROOT, "%.1f", c.averageOutboundFramesPerSecond()))
                .append(" fps); rx: ").append(relay.inboundFrames()).append(" frames / ")
                .append(relay.inboundBytes()).append(" B\n");
        out.append("  queue: ").append(relay.queuedBytes()).append(" B / ")
                .append(relay.queuedFrames()).append(" frames (oldest ")
                .append(relay.queueOldestAgeNanos() / 1_000_000L).append(" ms); mailbox: ")
                .append(relay.mailboxBytes()).append(" B / ").append(relay.mailboxFrames())
                .append(" frames; dependency pending: ").append(relay.dependencyPending()).append('\n');
        out.append("  spill: pending ").append(relay.spillPendingBytes()).append(" B / ")
                .append(relay.spillPendingFrames()).append(" frames, file ")
                .append(relay.spillFileBytes()).append(" B, appended ")
                .append(relay.spillAppendedBytes()).append(" B, delivered ")
                .append(relay.spillDeliveredBytes()).append(" B, compactions=")
                .append(relay.spillCompactions()).append(", truncations=")
                .append(relay.spillTruncations()).append('\n');
        out.append("  streams: ");
        boolean first = true;
        for (StreamType type : StreamType.values()) {
            if (!first) {
                out.append(", ");
            }
            out.append(streamLabel(type)).append('=').append(relay.stream(type).state());
            first = false;
        }
        out.append('\n');
    }

    private static void appendConnectionDetail(StringBuilder out, LsfConnectionSnapshot c) {
        appendConnectionHeader(out, c);
        appendQuicLine(out, c.quic());
        LsfRelayMetrics relay = c.relay();
        out.append("  tx: ").append(relay.outboundFrames()).append(" frames / ")
                .append(relay.outboundBytes()).append(" B (avg ")
                .append(String.format(Locale.ROOT, "%.1f", c.averageOutboundFramesPerSecond()))
                .append(" fps); rx: ").append(relay.inboundFrames()).append(" frames / ")
                .append(relay.inboundBytes()).append(" B; scheduled: ")
                .append(relay.scheduledFrames()).append(" frames\n");
        out.append("  queue: ").append(relay.queuedBytes()).append(" B / ")
                .append(relay.queuedFrames()).append(" frames (oldest ")
                .append(relay.queueOldestAgeNanos() / 1_000_000L).append(" ms); mailbox: ")
                .append(relay.mailboxBytes()).append(" B / ").append(relay.mailboxFrames())
                .append(" frames; dependency pending: ").append(relay.dependencyPending())
                .append(" (frames with dependency: ")
                .append(relay.dependencyFramesWithDependency()).append(")\n");
        out.append("  spill: enabled=").append(relay.spillEnabled()).append(", pending ")
                .append(relay.spillPendingBytes()).append(" B / ")
                .append(relay.spillPendingFrames()).append(" frames, file ")
                .append(relay.spillFileBytes()).append(" B (max lane ")
                .append(relay.spillMaxFileBytes()).append(" B), appended ")
                .append(relay.spillAppendedFrames()).append(" frames / ")
                .append(relay.spillAppendedBytes()).append(" B, delivered ")
                .append(relay.spillDeliveredFrames()).append(" frames / ")
                .append(relay.spillDeliveredBytes()).append(" B, compactions=")
                .append(relay.spillCompactions()).append(", truncations=")
                .append(relay.spillTruncations()).append('\n');
        for (StreamType type : StreamType.values()) {
            LsfStreamMetrics s = relay.stream(type);
            out.append("  ").append(streamLabel(type))
                    .append(" state=").append(s.state())
                    .append(" queue=").append(s.queuedBytes()).append(" B/").append(s.queuedFrames()).append('f')
                    .append(" queueDelay=").append(s.queueOldestAgeNanos() / 1_000_000L).append("ms")
                    .append(" mailbox=").append(s.mailboxBytes()).append(" B/").append(s.mailboxFrames()).append('f')
                    .append(" blocked=").append(s.flowBlocked())
                    .append(" deficit=").append(s.schedulerDeficitBytes()).append('B')
                    .append(" scheduled=").append(s.scheduledFrames())
                    .append(" spill=").append(s.spillPendingBytes()).append(" B/").append(s.spillPendingFrames()).append('f')
                    .append(" dependencyPending=").append(s.dependencyPending())
                    .append(" tx=").append(s.outboundBytes()).append(" B/").append(s.outboundFrames()).append('f')
                    .append(" rx=").append(s.inboundBytes()).append(" B/").append(s.inboundFrames()).append('f')
                    .append('\n');
        }
    }

    private static void appendConnectionHeader(StringBuilder out, LsfConnectionSnapshot c) {
        out.append('#').append(c.id()).append(' ').append(c.role()).append(' ').append(c.mode())
                .append(' ').append(c.state());
        if (c.role() == LsfRole.SERVER) {
            out.append(" backend=").append(c.targetHost()).append(':').append(c.targetPort());
        } else {
            out.append(" target=").append(c.targetHost()).append(':').append(c.targetPort());
        }
        out.append(" age=").append(c.ageMillis()).append("ms reconnect=");
        if (c.role() == LsfRole.CLIENT) {
            out.append(c.reconnectOrdinal());
        } else {
            out.append("n/a");
        }
        out.append('\n');
    }

    private static void appendQuicLine(StringBuilder out, LsfQuicStats quic) {
        if (quic.available()) {
            out.append("  rtt: ").append(quic.smoothedRttMillis()).append(" ms (var=")
                    .append(quic.rttVarianceMillis()).append(" ms, latest=")
                    .append(quic.latestRttMillis()).append(" ms); loss: ")
                    .append(quic.lostPackets()).append('/').append(quic.packetsSent())
                    .append(" packets (").append(quic.lossRatePerMille()).append(" per mille); ")
                    .append("datagrams=").append(quic.datagramsSent()).append(", quicBytesSent=")
                    .append(quic.bytesSent()).append(", efficiency=")
                    .append(String.format(Locale.ROOT, "%.1f", quic.efficiencyPercent()))
                    .append("%; congestion: n/a\n");
        } else {
            out.append("  rtt: n/a; loss: n/a; congestion: n/a (QUIC statistics unavailable)\n");
        }
    }

    private static String streamLabel(StreamType type) {
        return "S" + type.wireId() + " " + type.displayName();
    }
}
