package top.lsfstudio.quic.diagnostics;

/** On-demand sampler of one relay's diagnostics. Must not perform IO or block indefinitely. */
@FunctionalInterface
public interface LsfRelayMetricsSource {
    LsfRelayMetrics sample();
}
