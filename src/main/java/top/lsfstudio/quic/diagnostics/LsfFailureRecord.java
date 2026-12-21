package top.lsfstudio.quic.diagnostics;

import java.util.Objects;

/** One bounded recent-failure entry. Details are short machine labels, never exception messages with addresses. */
public record LsfFailureRecord(long timestampMillis, LsfRole role, String source, String detail) {
    public LsfFailureRecord {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(detail, "detail");
    }
}
