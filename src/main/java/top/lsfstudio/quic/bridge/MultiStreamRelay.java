package top.lsfstudio.quic.bridge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.lsfstudio.quic.backpressure.LsfBackpressureController;
import top.lsfstudio.quic.backpressure.LsfFlowController;
import top.lsfstudio.quic.backpressure.LsfQueuedFrame;
import top.lsfstudio.quic.backpressure.LsfQueueManager;
import top.lsfstudio.quic.backpressure.LsfSpillPolicy;
import top.lsfstudio.quic.backpressure.LsfStreamSpill;
import top.lsfstudio.quic.diagnostics.LsfConnectionMetrics;
import top.lsfstudio.quic.diagnostics.LsfRelayMetrics;
import top.lsfstudio.quic.diagnostics.LsfRelayMetricsSource;
import top.lsfstudio.quic.diagnostics.LsfStreamMetrics;
import top.lsfstudio.quic.ordering.LsfDependencyTracker;
import top.lsfstudio.quic.ordering.LsfFrameRef;
import top.lsfstudio.quic.ordering.LsfPacketOrderingManager;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameFormatException;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.scheduler.LsfSchedulingPolicy;
import top.lsfstudio.quic.scheduler.LsfStreamScheduler;
import top.lsfstudio.quic.stream.FrameInputStream;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Phase 2D/3 frame-aware pump between ONE loopback Minecraft TCP socket and the five logical
 * QUIC streams of one session/group. The local socket still carries the ordinary concatenated
 * LSF Frame v2 byte stream produced/consumed by the Minecraft pipeline adapters.
 *
 * <p>Phase 3 integration: the upload reader only decodes local frames and offers them to
 * byte-bounded per-stream queues; it never blocks on a QUIC OutputStream. A scheduler thread
 * chooses the next stream with LsfStreamScheduler (WDRR) and hands one queued frame to that
 * stream's bounded mailbox. Each stream has its own writer thread, so a blocking Kwik send
 * buffer on S4 cannot stop S0/S1 from progressing. LsfFlowController records mailbox pressure.
 * Inbound QUIC readers still write to the local socket under one lock.</p>
 *
 * <p>2D teardown contract is preserved: local upload EOF is the clean initiator (drain all
 * queued/writer frames, then FIN all five outputs); a peer-initiated teardown is clean only
 * when all five FINs arrive within the grace window; a lone/short FIN fails the session.</p>
 */
public final class MultiStreamRelay {
    private static final Logger LOGGER = LoggerFactory.getLogger("lsf_quic");
    private static final long RELAY_ERROR = 0x50L;
    /** A peer-initiated teardown sends five FINs; allow this bounded window for them to arrive together. */
    private static final long REMOTE_EOF_GRACE_MILLIS = 500L;
    /** Bounded handoff buffer between the scheduler and one per-stream blocking writer. */
    private static final int MAILBOX_MAX_FRAMES = 4;
    private static final long MAILBOX_MAX_BYTES = 1024L * 1024L;
    /** A writer stuck in OutputStream.write/flush longer than this fails the session. */
    static final Duration DEFAULT_WRITER_STALL_TIMEOUT = Duration.ofSeconds(30);
    /** Minimum real-wiring dependency wait (larger than the 250 ms pure-core default). */
    static final long RELAY_DEPENDENCY_TIMEOUT_NANOS = Duration.ofSeconds(5).toNanos();
    /** Extra receiver wait after the writer-stall budget so the sender's watchdog can fail first. */
    private static final long RELAY_DEPENDENCY_TIMEOUT_MARGIN_NANOS = Duration.ofSeconds(5).toNanos();

    /**
     * Receiver dependency wait for a relay using the given writer-stall budget. It must outlast the
     * sender-side stall watchdog (plus a scheduling margin); otherwise a healthy-but-slow writer
     * can be failed by the receiver's dependency timeout before the sender detects the stall.
     */
    static long relayDependencyTimeoutNanos(Duration writerStallTimeout) {
        long writerBudget = Objects.requireNonNull(writerStallTimeout, "writerStallTimeout").toNanos();
        long timeout = writerBudget > Long.MAX_VALUE - RELAY_DEPENDENCY_TIMEOUT_MARGIN_NANOS
                ? Long.MAX_VALUE : writerBudget + RELAY_DEPENDENCY_TIMEOUT_MARGIN_NANOS;
        return Math.max(RELAY_DEPENDENCY_TIMEOUT_NANOS, timeout);
    }

    /**
     * Package-private point-in-time spill counters for Phase 4A acceptance harnesses. Production
     * callers never pass an observer; values mirror LsfStreamSpill.Stats plus the enabled flag.
     */
    record SpillMetrics(boolean enabled, long appendedFrames, long appendedBytes,
                        long deliveredFrames, long deliveredBytes, long pendingBytes, long pendingFrames,
                        long totalFileBytes, long maxFileBytes, long compactions, long truncations) {
        static SpillMetrics disabled() {
            return new SpillMetrics(false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
        }
    }

    /**
     * Package-private Phase 3 acceptance sample of one scheduler-to-mailbox admission.
     * {@code mailboxesAfter} is the selected stream's mailbox depth immediately after admission.
     */
    record SchedulerHandoff(long index, StreamType stream, int frameBytes, int mailboxFramesAfter) {
    }

    /** Package-private Phase 3 acceptance sample after a writer finished write+flush and polled its mailbox. */
    record WriterCompletion(StreamType stream, int frameBytes, int mailboxFramesAfter) {
    }

    /**
     * Optional package-private diagnostic observer (null for every production call). Callbacks run
     * synchronously on relay threads and never while the relay lock is held. Deterministic
     * acceptance tests may gate the scheduler thread inside onSchedulerReady/onSchedulerHandoff and
     * wake it from another thread; production callers pass null, leaving the relay unchanged.
     */
    interface RelayProgressObserver {
        /** Called once at scheduler-thread start, before the first scheduling decision. */
        default void onSchedulerReady() { }

        /** Called after a queue head was admitted to the selected stream mailbox (outside the relay lock). */
        default void onSchedulerHandoff(SchedulerHandoff handoff) { }

        /** Called after a writer completed write+flush and polled the mailbox (outside the relay lock). */
        default void onWriterCompleted(WriterCompletion completion) { }

        /** Called by the upload reader once all local frames were admitted and local EOF was observed. */
        default void onUploadEof() { }
    }

    private MultiStreamRelay() {
    }

    /**
     * @param local          loopback Minecraft TCP socket
     * @param remoteReaders  one FrameInputStream per StreamType (may contain handshake read-ahead)
     * @param remoteOutputs  one QUIC OutputStream per StreamType
     * @param limits         ProtocolLimits for encoding forwarded frames and queue bounds
     * @param remoteAbort    closes the QUIC connection/group to unblock readers AND any blocked writer;
     *                       must be idempotent. A writer stalled beyond the stall timeout fails the
     *                       session through this abort path (default 30 s, package-private override
     *                       exists for deterministic tests).
     * @return true when a relay error closed the session (not a clean local EOF/disconnect)
     */
    public static boolean pump(Socket local,
                               Map<StreamType, FrameInputStream> remoteReaders,
                               Map<StreamType, OutputStream> remoteOutputs,
                               ProtocolLimits limits,
                               Runnable remoteAbort,
                               String threadName) {
        return pump(local, remoteReaders, remoteOutputs, limits, remoteAbort, threadName,
                DEFAULT_WRITER_STALL_TIMEOUT, LsfSpillPolicy.disabled());
    }

    /** Phase 4 P1 overload: production callers pass the configured (default-disabled) spill policy. */
    public static boolean pump(Socket local,
                               Map<StreamType, FrameInputStream> remoteReaders,
                               Map<StreamType, OutputStream> remoteOutputs,
                               ProtocolLimits limits,
                               Runnable remoteAbort,
                               String threadName,
                               LsfSpillPolicy spillPolicy) {
        return pump(local, remoteReaders, remoteOutputs, limits, remoteAbort, threadName,
                DEFAULT_WRITER_STALL_TIMEOUT, spillPolicy);
    }

    /** Phase 5A: production overload that attaches in-memory diagnostics for exactly this connection. */
    public static boolean pump(Socket local,
                               Map<StreamType, FrameInputStream> remoteReaders,
                               Map<StreamType, OutputStream> remoteOutputs,
                               ProtocolLimits limits,
                               Runnable remoteAbort,
                               String threadName,
                               LsfSpillPolicy spillPolicy,
                               LsfConnectionMetrics diagnostics) {
        return pump(local, remoteReaders, remoteOutputs, limits, remoteAbort, threadName,
                DEFAULT_WRITER_STALL_TIMEOUT, spillPolicy, null, null, diagnostics);
    }

    /** Package-private overload allowing deterministic short writer-stall timeout tests. */
    static boolean pump(Socket local,
                        Map<StreamType, FrameInputStream> remoteReaders,
                        Map<StreamType, OutputStream> remoteOutputs,
                        ProtocolLimits limits,
                        Runnable remoteAbort,
                        String threadName,
                        Duration writerStallTimeout) {
        return pump(local, remoteReaders, remoteOutputs, limits, remoteAbort, threadName,
                writerStallTimeout, LsfSpillPolicy.disabled());
    }

    /** Package-private overload for deterministic spill + writer-stall timeout tests. */
    static boolean pump(Socket local,
                        Map<StreamType, FrameInputStream> remoteReaders,
                        Map<StreamType, OutputStream> remoteOutputs,
                        ProtocolLimits limits,
                        Runnable remoteAbort,
                        String threadName,
                        Duration writerStallTimeout,
                        LsfSpillPolicy spillPolicy) {
        return pump(local, remoteReaders, remoteOutputs, limits, remoteAbort, threadName,
                writerStallTimeout, spillPolicy, null);
    }

    /**
     * Package-private acceptance/diagnostic overload. When {@code spillObserver} is non-null it is
     * called synchronously (must be cheap/non-blocking) with a snapshot after spill changes and
     * once before the pump returns. Production callers pass null, leaving the default path unchanged.
     */
    static boolean pump(Socket local,
                        Map<StreamType, FrameInputStream> remoteReaders,
                        Map<StreamType, OutputStream> remoteOutputs,
                        ProtocolLimits limits,
                        Runnable remoteAbort,
                        String threadName,
                        Duration writerStallTimeout,
                        LsfSpillPolicy spillPolicy,
                        Consumer<SpillMetrics> spillObserver) {
        return pump(local, remoteReaders, remoteOutputs, limits, remoteAbort, threadName,
                writerStallTimeout, spillPolicy, spillObserver, null);
    }

    /**
     * Package-private Phase 3 acceptance overload adding a scheduler/writer progress observer.
     * {@code progressObserver} may be null; production callers use the public overloads above.
     */
    static boolean pump(Socket local,
                        Map<StreamType, FrameInputStream> remoteReaders,
                        Map<StreamType, OutputStream> remoteOutputs,
                        ProtocolLimits limits,
                        Runnable remoteAbort,
                        String threadName,
                        Duration writerStallTimeout,
                        LsfSpillPolicy spillPolicy,
                        Consumer<SpillMetrics> spillObserver,
                        RelayProgressObserver progressObserver) {
        return pump(local, remoteReaders, remoteOutputs, limits, remoteAbort, threadName,
                writerStallTimeout, spillPolicy, spillObserver, progressObserver, null);
    }

    /**
     * Phase 5A master: the existing acceptance observers plus an optional per-connection diagnostics
     * sink. Both observers and {@code diagnostics} may be null; production callers use the public
     * overloads above, leaving the default path unchanged.
     */
    static boolean pump(Socket local,
                        Map<StreamType, FrameInputStream> remoteReaders,
                        Map<StreamType, OutputStream> remoteOutputs,
                        ProtocolLimits limits,
                        Runnable remoteAbort,
                        String threadName,
                        Duration writerStallTimeout,
                        LsfSpillPolicy spillPolicy,
                        Consumer<SpillMetrics> spillObserver,
                        RelayProgressObserver progressObserver,
                        LsfConnectionMetrics diagnostics) {
        Objects.requireNonNull(local, "local");
        Objects.requireNonNull(remoteReaders, "remoteReaders");
        Objects.requireNonNull(remoteOutputs, "remoteOutputs");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(threadName, "threadName");
        Objects.requireNonNull(writerStallTimeout, "writerStallTimeout");
        Objects.requireNonNull(spillPolicy, "spillPolicy");
        if (writerStallTimeout.isZero() || writerStallTimeout.isNegative()) {
            throw new IllegalArgumentException("writerStallTimeout must be positive");
        }
        long writerStallNanos = writerStallTimeout.toNanos();
        long relayDependencyTimeout = relayDependencyTimeoutNanos(writerStallTimeout);
        EnumMap<StreamType, FrameInputStream> readers = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, OutputStream> outputs = new EnumMap<>(StreamType.class);
        for (StreamType type : StreamType.values()) {
            readers.put(type, Objects.requireNonNull(remoteReaders.get(type), "reader for " + type));
            outputs.put(type, Objects.requireNonNull(remoteOutputs.get(type), "output for " + type));
        }
        Runnable abort = remoteAbort == null ? () -> { } : remoteAbort;
        final Object lock = new Object();
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicBoolean localEof = new AtomicBoolean(false);
        AtomicBoolean localInputDone = new AtomicBoolean(false);
        AtomicInteger remoteEofCount = new AtomicInteger();
        AtomicBoolean remoteEofWatchdogStarted = new AtomicBoolean(false);
        OutputStream localOut;
        try {
            localOut = local.getOutputStream();
        } catch (IOException e) {
            LOGGER.warn("LSF QUIC multi-stream relay {} could not open the local socket output: {}", threadName, e.toString());
            closeQuietly(local);
            runQuietly(abort);
            return true;
        }

        LsfStreamSpill openedSpill = null;
        if (spillPolicy.enabled()) {
            try {
                openedSpill = LsfStreamSpill.open(spillPolicy, limits.maxFrameSize());
                LOGGER.info("LSF QUIC multi-stream relay {} spill valve enabled: dir={}, perStreamBytes={}, totalBytes={}",
                        threadName, openedSpill.sessionDirectory(), spillPolicy.perStreamBytes(), spillPolicy.totalBytes());
            } catch (IOException | RuntimeException spillOpenFailure) {
                LOGGER.warn("LSF QUIC multi-stream relay {} could not open spill valve: {}",
                        threadName, spillOpenFailure.toString(), spillOpenFailure);
                closeQuietly(local);
                runQuietly(abort);
                return true;
            }
        }
        final LsfStreamSpill spill = openedSpill;
        if (spillObserver != null) {
            spillObserver.accept(snapshotSpillMetrics(spill));
        }
        int threadCount = 1 + 1 + 1 + 1 + StreamType.values().length + StreamType.values().length
                + (spill != null ? 1 : 0); // upload + scheduler + 2 watchdogs + 5 writers + 5 downloads + optional spill refill
        CountDownLatch finished = new CountDownLatch(threadCount);

        // Custom ProtocolLimits may allow a frame larger than the stream queue budget. The
        // relay must at least be able to queue one valid maximum-size frame (fail closed only
        // on genuine budget violations, not on an internally inconsistent limits combination).
        long streamQueueLimit = Math.max(limits.maxStreamQueuedBytes(), (long) limits.maxFrameSize());
        long totalQueueLimit = Math.max(limits.maxConnectionQueuedBytes(), streamQueueLimit);
        LsfQueueManager queues = new LsfQueueManager(limits, streamQueueLimit, totalQueueLimit);
        LsfBackpressureController backpressure = new LsfBackpressureController(queues);
        LsfFlowController flow = new LsfFlowController();
        LsfStreamScheduler scheduler = new LsfStreamScheduler(LsfSchedulingPolicy.initial());
        // Phase 3.7: inbound receiver ordering is wired here. Download threads submit decoded
        // frames to one shared manager under inboundWriteLock, so dependency release order and
        // local-socket write order are the same linear order. No payload is written twice.
        LsfDependencyTracker relayDependencyTracker = new LsfDependencyTracker(
                relayDependencyTimeout, limits.maxPendingFrames(), limits.maxPendingFrames());
        LsfPacketOrderingManager<Frame> inboundOrdering =
                new LsfPacketOrderingManager<>(limits, relayDependencyTracker);
        boolean[] inboundOrderingPrimed = new boolean[StreamType.values().length];
        final Object inboundWriteLock = new Object();
        AtomicInteger downloadsDone = new AtomicInteger();
        AtomicLong inboundDependencyFrames = new AtomicLong();
        AtomicLong inboundDeliveredFrames = new AtomicLong();
        // Phase 4 P1: when the spill valve is enabled, writer-stall detection is connection-wide
        // "no outbound progress" rather than per-writer elapsed time, so a slow stream sitting on
        // legitimate QUIC backpressure does not fail the whole session while other streams progress.
        AtomicLong lastOutboundProgressNanos = new AtomicLong(System.nanoTime());
        EnumMap<StreamType, ArrayDeque<LsfQueuedFrame>> mailboxes = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Long> mailboxBytes = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Long> writeStartedNanos = new EnumMap<>(StreamType.class);
        for (StreamType type : StreamType.values()) {
            mailboxes.put(type, new ArrayDeque<>());
            mailboxBytes.put(type, 0L);
            writeStartedNanos.put(type, 0L);
        }

        // Phase 5A: optional on-demand sampler over this relay's in-memory state. It is attached
        // to the per-connection metrics handle and disappears when the connection context closes.
        final RelayDiagnostics relayDiagnostics = diagnostics == null ? null
                : new RelayDiagnostics(lock, queues, flow, scheduler, inboundOrdering, inboundDependencyFrames,
                        mailboxes, mailboxBytes, spill);
        if (diagnostics != null) {
            diagnostics.attachRelay(relayDiagnostics);
        }

        Runnable fail = () -> {
            if (failed.compareAndSet(false, true)) {
                closeQuietly(local);
                runQuietly(abort);
                synchronized (lock) {
                    lock.notifyAll();
                }
            }
        };

        // ---- Upload reader: local Frame v2 stream -> per-stream memory queues, with an optional
        // bounded spill valve. It still never performs QUIC IO. ----
        Thread upload = Thread.ofPlatform().daemon().name(threadName + "-upload").unstarted(() -> {
            try {
                FrameInputStream localIn = new FrameInputStream(local.getInputStream(), limits);
                while (!failed.get()) {
                    Frame frame = localIn.readFrame();
                    if (frame == null) {
                        break;
                    }
                    if (frame.frameType() != FrameType.MINECRAFT_PACKET) {
                        throw new IOException("Multi-stream relay only forwards MINECRAFT_PACKET frames, got "
                                + frame.frameType());
                    }
                    byte[] wire = FrameCodec.encode(frame, limits);
                    StreamType frameType = frame.streamType();
                    boolean admitted = false;
                    synchronized (lock) {
                        while (!failed.get() && !admitted) {
                            long now = System.nanoTime();
                            // Sticky per-stream FIFO: while older frames of this stream are in the
                            // spill file, newer frames must join the spill tail, even if the memory
                            // queue has room again. Refill only appends to the memory-queue tail.
                            if (spill != null && spill.hasPending(frameType)) {
                                if (spill.tryAppend(frameType, wire, now) == LsfStreamSpill.AppendResult.APPENDED) {
                                    admitted = true;
                                } else {
                                    lock.wait(50L); // spill quota full: fall back to pausing upload
                                }
                                continue;
                            }
                            // Pre-admission check (before offer): a frame only goes to memory when it
                            // fits the soft watermarks and hard limits. An empty stream/total may admit
                            // one oversized-but-valid frame, preserving the old single-frame progress.
                            if (memoryAdmissible(frameType, wire.length, queues, backpressure)) {
                                LsfQueueManager.OfferResult result = queues.offerEncoded(frame, wire, now);
                                if (result != LsfQueueManager.OfferResult.ACCEPTED) {
                                    LOGGER.warn("LSF QUIC multi-stream relay {} outbound queue rejected {}: {}",
                                            threadName, frameType, result);
                                    throw new IOException("Outbound queue rejected frame: " + result);
                                }
                                admitted = true;
                            } else if (spill != null) {
                                if (spill.tryAppend(frameType, wire, now) == LsfStreamSpill.AppendResult.APPENDED) {
                                    admitted = true;
                                } else {
                                    lock.wait(50L); // per-stream/total spill quota full: pause upload
                                }
                            } else {
                                // Spill disabled: keep this frame on the upload thread's stack (at most
                                // one maxFrameSize), wait for writers to drain, then re-check admission.
                                lock.wait(50L);
                            }
                        }
                        if (admitted) {
                            lock.notifyAll(); // wake scheduler / spill refill
                            if (spillObserver != null) {
                                spillObserver.accept(snapshotSpillMetrics(spill));
                            }
                        }
                    }
                    if (!admitted) {
                        break; // failed while waiting
                    }
                }
                localEof.set(true);
                if (progressObserver != null) {
                    // All local frames were read and admitted by now; deterministic tests wait on this
                    // before letting the scheduler make its first decision.
                    progressObserver.onUploadEof();
                }
                synchronized (lock) {
                    localInputDone.set(true);
                    lock.notifyAll();
                    // Do not FIN any stream until every queued, mailed or spilled frame was written.
                    while (!failed.get() && hasPendingOutbound(queues, mailboxes, spill)) {
                        lock.wait(50L);
                    }
                }
                if (!failed.get()) {
                    // Local side finished: half-close every logical stream output (FIN), leaving
                    // the remote-to-local readers alive until the peer closes its side.
                    for (OutputStream target : outputs.values()) {
                        try {
                            target.close();
                        } catch (IOException ignored) {
                            // The peer/connection may already be closed; this is a cleanup path.
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail.run();
            } catch (Throwable t) {
                LOGGER.warn("LSF QUIC multi-stream relay {} upload failed: {}", threadName, t.toString(), t);
                fail.run();
            } finally {
                finished.countDown();
            }
        });

        // ---- Scheduler: WDRR selects the next stream among non-flow-blocked queues, then hands
        // one pre-encoded frame to that stream's bounded mailbox. Writers own blocking IO. ----
        Thread schedulerThread = Thread.ofPlatform().daemon().name(threadName + "-scheduler").unstarted(() -> {
            try {
                if (progressObserver != null) {
                    progressObserver.onSchedulerReady();
                }
                long handoffIndex = 0L;
                while (true) {
                    StreamType handedOff = null;
                    int handedOffBytes = 0;
                    int handedOffMailboxFrames = 0;
                    boolean drained = false;
                    synchronized (lock) {
                        while (!failed.get()) {
                            if (localInputDone.get() && !hasPendingOutbound(queues, mailboxes, spill)) {
                                drained = true;
                                break;
                            }
                            EnumMap<StreamType, Integer> candidates = new EnumMap<>(StreamType.class);
                            for (StreamType type : StreamType.values()) {
                                if (!flow.isWritable(type)) {
                                    continue;
                                }
                                int headSize = queues.headSize(type);
                                if (headSize > 0) {
                                    candidates.put(type, headSize);
                                }
                            }
                            if (candidates.isEmpty()) {
                                lock.wait(50L);
                                continue;
                            }
                            StreamType selected = scheduler.next(candidates);
                            if (selected == null) {
                                lock.wait(50L);
                                continue;
                            }
                            LsfQueuedFrame entry = queues.pollEntry(selected);
                            if (entry == null) {
                                continue;
                            }
                            if (relayDiagnostics != null) {
                                relayDiagnostics.recordScheduled(selected);
                            }
                            mailboxes.get(selected).addLast(entry);
                            mailboxBytes.put(selected, mailboxBytes.get(selected) + entry.wireSize());
                            if (mailboxIsFull(mailboxes.get(selected), mailboxBytes.get(selected))) {
                                flow.blockStream(selected);
                            }
                            lock.notifyAll(); // upload backpressure wait + selected writer mailbox wait
                            handedOff = selected;
                            handedOffBytes = entry.wireSize();
                            handedOffMailboxFrames = mailboxes.get(selected).size();
                            break; // release the relay lock before optional observer/test gating
                        }
                    }
                    if (drained || handedOff == null) {
                        return; // all outbound work drained, or failed
                    }
                    if (progressObserver != null) {
                        // Called outside the relay lock so a test observer may gate the scheduler thread
                        // until the writer consumed the just-admitted mailbox frame, without deadlocking it.
                        progressObserver.onSchedulerHandoff(new SchedulerHandoff(handoffIndex++, handedOff,
                                handedOffBytes, handedOffMailboxFrames));
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail.run();
            } catch (Throwable t) {
                LOGGER.warn("LSF QUIC multi-stream relay {} scheduler failed: {}", threadName, t.toString(), t);
                fail.run();
            } finally {
                finished.countDown();
            }
        });

        // ---- One writer per stream: the only code that blocks writing that stream's QUIC output.
        // The current frame stays counted in the mailbox until its write+flush completes, so
        // upload cannot close outputs/FIN early and pendingOutbound stays exact. ----
        Thread[] writers = new Thread[StreamType.values().length];
        for (StreamType type : StreamType.values()) {
            Thread writer = Thread.ofPlatform().daemon().name(threadName + "-writer-" + type.name().toLowerCase())
                    .unstarted(() -> {
                        try {
                            while (true) {
                                LsfQueuedFrame entry;
                                int mailboxFramesAfterCompletion;
                                synchronized (lock) {
                                    while (mailboxes.get(type).isEmpty()) {
                                        // After local EOF the scheduler may still need to move queued
                                        // frames into this mailbox; only exit once ALL outbound work is gone.
                                        if (failed.get() || (localInputDone.get()
                                                && !hasPendingOutbound(queues, mailboxes, spill))) {
                                            return;
                                        }
                                        lock.wait(50L);
                                    }
                                    if (failed.get()) {
                                        return;
                                    }
                                    entry = mailboxes.get(type).peekFirst();
                                    writeStartedNanos.put(type, System.nanoTime());
                                }
                                OutputStream target = outputs.get(type);
                                target.write(entry.wireBytes()); // blocking allowed for THIS stream only
                                target.flush();
                                synchronized (lock) {
                                    lastOutboundProgressNanos.set(System.nanoTime());
                                    if (relayDiagnostics != null) {
                                        relayDiagnostics.recordOutboundWritten(type, entry.wireSize());
                                    }
                                    writeStartedNanos.put(type, 0L);
                                    mailboxes.get(type).pollFirst();
                                    long remaining = mailboxBytes.get(type) - entry.wireSize();
                                    mailboxBytes.put(type, remaining);
                                    if (flow.isStreamBlocked(type) && !mailboxIsFull(mailboxes.get(type), remaining)) {
                                        flow.unblockStream(type);
                                    }
                                    mailboxFramesAfterCompletion = mailboxes.get(type).size();
                                    lock.notifyAll();
                                }
                                if (progressObserver != null) {
                                    progressObserver.onWriterCompleted(new WriterCompletion(type, entry.wireSize(),
                                            mailboxFramesAfterCompletion));
                                }
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            fail.run();
                        } catch (Throwable t) {
                            LOGGER.warn("LSF QUIC multi-stream relay {} writer for {} failed: {}",
                                    threadName, type, t.toString(), t);
                            fail.run();
                        } finally {
                            finished.countDown();
                        }
                    });
            writers[type.ordinal()] = writer;
        }

        // ---- Spill refill: move FIFO records from the bounded spill files back into the memory
        // queues whenever admission fits. Only exists when the spill valve is enabled. ----
        Thread spillRefill = null;
        if (spill != null) {
            spillRefill = Thread.ofPlatform().daemon().name(threadName + "-spill-refill").unstarted(() -> {
                try {
                    while (true) {
                        boolean didWork = false;
                        synchronized (lock) {
                            if (failed.get()) {
                                return;
                            }
                            if (localInputDone.get() && !hasPendingOutbound(queues, mailboxes, spill)) {
                                return;
                            }
                            for (StreamType type : StreamType.values()) {
                                if (!spill.hasPending(type)) {
                                    continue;
                                }
                                int nextWireLength = spill.peekNextWireLength(type);
                                if (nextWireLength < 0
                                        || !memoryAdmissible(type, nextWireLength, queues, backpressure)) {
                                    continue;
                                }
                                LsfStreamSpill.Record record = spill.poll(type);
                                if (record == null) {
                                    continue;
                                }
                                Frame restored;
                                try {
                                    restored = FrameCodec.decode(record.wireBytes(), limits);
                                } catch (FrameFormatException e) {
                                    throw new IOException("Cannot decode spilled frame: " + e.getMessage(), e);
                                }
                                if (restored.frameType() != FrameType.MINECRAFT_PACKET
                                        || restored.streamType() != type) {
                                    throw new IOException("Spilled frame does not match lane " + type + ": " + restored);
                                }
                                LsfQueueManager.OfferResult accepted = queues.offerEncoded(
                                        restored, record.wireBytes(), record.enqueueNanos());
                                if (accepted != LsfQueueManager.OfferResult.ACCEPTED) {
                                    throw new IOException("Spill refill rejected by queue: " + accepted);
                                }
                                didWork = true;
                            }
                            if (didWork) {
                                lock.notifyAll(); // scheduler sees a new queue head; upload quota waiters wake
                                if (spillObserver != null) {
                                    spillObserver.accept(snapshotSpillMetrics(spill));
                                }
                            } else {
                                lock.wait(20L); // also woken early when writers/scheduler drain memory
                            }
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    fail.run();
                } catch (Throwable t) {
                    LOGGER.warn("LSF QUIC multi-stream relay {} spill refill failed: {}", threadName, t.toString(), t);
                    fail.run();
                } finally {
                    finished.countDown();
                }
            });
        }

        // ---- Downloads: unchanged 2D ordering/teardown behavior for remote -> local frames. ----
        Thread[] downloads = new Thread[StreamType.values().length];
        for (StreamType type : StreamType.values()) {
            FrameInputStream reader = readers.get(type);
            Thread download = Thread.ofPlatform().daemon().name(threadName + "-" + type.name().toLowerCase())
                    .unstarted(() -> {
                        try {
                            while (true) {
                                Frame frame = reader.readFrame();
                                if (frame == null) {
                                    // Local upload EOF first: this side initiated teardown; subsequent
                                    // remote FINs are expected and already clean.
                                    if (localEof.get()) {
                                        return;
                                    }
                                    // Peer-initiated teardown sends FINs on all five required streams.
                                    // Accept that only when all five arrive within a short bounded grace
                                    // window. A lone/partial FIN must tear down the whole session before
                                    // the remaining four streams can silently lose data.
                                    int ended = remoteEofCount.incrementAndGet();
                                    if (ended == StreamType.values().length) {
                                        try {
                                            local.shutdownOutput();
                                        } catch (IOException ignored) {
                                        }
                                        return;
                                    }
                                    if (remoteEofWatchdogStarted.compareAndSet(false, true)) {
                                        Thread.ofPlatform().daemon().name(threadName + "-remote-eof-watchdog").start(() -> {
                                            try {
                                                Thread.sleep(REMOTE_EOF_GRACE_MILLIS);
                                            } catch (InterruptedException interrupted) {
                                                Thread.currentThread().interrupt();
                                                return;
                                            }
                                            if (!localEof.get() && remoteEofCount.get() < StreamType.values().length) {
                                                LOGGER.warn("LSF QUIC multi-stream relay {} remote streams ended only {}/5 within {} ms; closing the session",
                                                        threadName, remoteEofCount.get(), REMOTE_EOF_GRACE_MILLIS);
                                                fail.run();
                                            }
                                        });
                                    }
                                    return;
                                }
                                if (frame.frameType() != FrameType.MINECRAFT_PACKET) {
                                    throw new IOException("Peer sent non-MINECRAFT_PACKET on " + type + ": "
                                            + frame.frameType());
                                }
                                if (frame.streamType() != type) {
                                    throw new IOException("Frame streamType " + frame.streamType()
                                            + " arrived on the logical stream bound to " + type);
                                }
                                // Receiver ordering/dependency wiring: one shared manager, one lock with
                                // local-socket writes. Submit and write of all newly delivered frames happen
                                // atomically with respect to other download threads, so another thread cannot
                                // observe a satisfied dependency and write its dependent frame first.
                                synchronized (inboundWriteLock) {
                                    if (!inboundOrderingPrimed[type.ordinal()]) {
                                        // 2D StreamInit already consumed sequence 1 on every stream; first data is 2.
                                        inboundOrdering.primeInboundStream(type, 2L);
                                        inboundOrderingPrimed[type.ordinal()] = true;
                                    }
                                    List<LsfPacketOrderingManager.Delivered<Frame>> delivered;
                                    try {
                                        delivered = inboundOrdering.submit(new LsfFrameRef(type, frame.sequence()),
                                                frame.dependency(), frame, System.nanoTime());
                                    } catch (RuntimeException orderingFailure) {
                                        throw new IOException("Inbound ordering rejected " + frame + ": "
                                                + orderingFailure.getMessage(), orderingFailure);
                                    }
                                    if (frame.dependency() != Frame.DEPENDENCY_NONE) {
                                        inboundDependencyFrames.incrementAndGet();
                                    }
                                    inboundDeliveredFrames.addAndGet(delivered.size());
                                    for (LsfPacketOrderingManager.Delivered<Frame> delivery : delivered) {
                                        Frame ready = delivery.payload();
                                        byte[] wire;
                                        try {
                                            wire = FrameCodec.encode(ready, limits);
                                        } catch (FrameFormatException e) {
                                            throw new IOException("Cannot re-encode inbound frame: " + e.getMessage(), e);
                                        }
                                        try {
                                            localOut.write(wire);
                                            localOut.flush();
                                            if (relayDiagnostics != null) {
                                                relayDiagnostics.recordInboundDelivered(ready.streamType(), wire.length);
                                            }
                                        } catch (IOException localWriteFailure) {
                                            // The local Minecraft peer may close its receive side right after
                                            // initiating a normal Disconnect. Only a local output-write failure
                                            // after local EOF is expected teardown; protocol/decoder errors below
                                            // still fail the session.
                                            if (localEof.get() && !failed.get()) {
                                                LOGGER.debug("LSF QUIC multi-stream relay {} download stream {} stopped writing after local EOF: {}",
                                                        threadName, type, localWriteFailure.toString());
                                                return;
                                            }
                                            throw localWriteFailure;
                                        }
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            LOGGER.warn("LSF QUIC multi-stream relay {} download stream {} failed: {}", threadName, type, t.toString(), t);
                            fail.run();
                        } finally {
                            downloadsDone.incrementAndGet();
                            finished.countDown();
                        }
                    });
            downloads[type.ordinal()] = download;
        }

        // ---- Writer stall watchdog: a blocked Kwik OutputStream must not hang the session forever. ----
        Thread stallWatchdog = Thread.ofPlatform().daemon().name(threadName + "-writer-watchdog").unstarted(() -> {
            boolean wasPendingOutbound = false;
            try {
                while (true) {
                    synchronized (lock) {
                        while (!failed.get()) {
                            long now = System.nanoTime();
                            if (spill != null) {
                                // P1 spill mode: blocked-on-backpressure writers are legitimate while
                                // some other writer keeps completing frames. Fail only when outbound work
                                // remains and no writer has made progress for the whole timeout window.
                                boolean pendingOutbound = hasPendingOutbound(queues, mailboxes, spill);
                                if (pendingOutbound && !wasPendingOutbound) {
                                    // New outbound work starts a fresh no-progress window; an idle
                                    // connection's stale progress timestamp must not fail its first frame.
                                    lastOutboundProgressNanos.set(now);
                                }
                                wasPendingOutbound = pendingOutbound;
                                if (pendingOutbound) {
                                    long noProgressNanos = now - lastOutboundProgressNanos.get();
                                    if (noProgressNanos >= writerStallNanos) {
                                        LOGGER.warn("LSF QUIC multi-stream relay {} outbound made no progress for {} ms (limit {} ms); closing session",
                                                threadName, noProgressNanos / 1_000_000L, writerStallNanos / 1_000_000L);
                                        fail.run();
                                        return;
                                    }
                                }
                                if (localInputDone.get() && !pendingOutbound) {
                                    return;
                                }
                                lock.wait(50L);
                                continue;
                            }
                            // Default (spill disabled): pre-P1 per-writer timeout, unchanged.
                            StreamType stalled = null;
                            long longest = 0L;
                            for (StreamType type : StreamType.values()) {
                                long started = writeStartedNanos.get(type);
                                if (started == 0L) {
                                    continue;
                                }
                                long elapsed = now - started;
                                if (elapsed >= writerStallNanos && elapsed > longest) {
                                    longest = elapsed;
                                    stalled = type;
                                }
                            }
                            if (stalled != null) {
                                LOGGER.warn("LSF QUIC multi-stream relay {} writer for {} stalled for {} ms (limit {} ms); closing session",
                                        threadName, stalled, longest / 1_000_000L, writerStallNanos / 1_000_000L);
                                fail.run();
                                return;
                            }
                            if (localInputDone.get() && !hasPendingOutbound(queues, mailboxes, spill)) {
                                return;
                            }
                            lock.wait(50L);
                        }
                        return; // failed
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail.run();
            } catch (Throwable t) {
                LOGGER.warn("LSF QUIC multi-stream relay {} writer watchdog failed: {}", threadName, t.toString(), t);
                fail.run();
            } finally {
                finished.countDown();
            }
        });

        // ---- Inbound dependency timeout watchdog: every 25 ms check waiting deps. ----
        Thread orderingTimeoutWatchdog = Thread.ofPlatform().daemon()
                .name(threadName + "-ordering-timeout-watchdog").unstarted(() -> {
            try {
                while (!failed.get()) {
                    try {
                        inboundOrdering.checkTimeouts(System.nanoTime());
                    } catch (RuntimeException orderingTimeout) {
                        LOGGER.warn("LSF QUIC multi-stream relay {} inbound ordering timeout: {}",
                                threadName, orderingTimeout.toString());
                        fail.run();
                        return;
                    }
                    if (downloadsDone.get() == StreamType.values().length) {
                        if (!failed.get() && inboundOrdering.pendingFrames() > 0 && !localEof.get()) {
                            LOGGER.warn("LSF QUIC multi-stream relay {} has {} inbound frames still waiting after all remote streams ended; failing closed",
                                    threadName, inboundOrdering.pendingFrames());
                            fail.run();
                        }
                        return;
                    }
                    Thread.sleep(25L);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail.run();
            } catch (Throwable t) {
                LOGGER.warn("LSF QUIC multi-stream relay {} ordering timeout watchdog failed: {}",
                        threadName, t.toString(), t);
                fail.run();
            } finally {
                finished.countDown();
            }
        });

        try {
            orderingTimeoutWatchdog.start();
            stallWatchdog.start();
            schedulerThread.start();
            if (spillRefill != null) {
                spillRefill.start();
            }
            for (Thread writer : writers) {
                writer.start();
            }
            for (Thread download : downloads) {
                download.start();
            }
            upload.start();
            finished.await();
            LOGGER.info("LSF QUIC multi-stream relay {} ended ({}): inboundOrderedFrames={}, inboundDependencyFrames={}",
                    threadName, failed.get() ? "failed" : "clean", inboundDeliveredFrames.get(), inboundDependencyFrames.get());
            if (spill != null) {
                LOGGER.info("LSF QUIC multi-stream relay {} spill summary: appendedFrames={}, deliveredFrames={}, pendingBytes={}",
                        threadName, spill.appendedFrames(), spill.deliveredFrames(), spill.totalPendingBytes());
            }
            if (spillObserver != null) {
                spillObserver.accept(snapshotSpillMetrics(spill));
            }
            if (localEof.get() && !failed.get()) {
                try {
                    local.shutdownOutput();
                } catch (IOException ignored) {
                }
            }
            return failed.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail.run();
            return true;
        } catch (RuntimeException e) {
            fail.run();
            return true;
        } finally {
            if (spill != null) {
                spill.close();
            }
        }
    }

    /**
     * Phase 5A on-demand sampler over one relay's in-memory state. {@link #sample()} holds the relay
     * lock for the whole read so queue, mailbox, flow, scheduler, spill and ordering gauges are
     * observed together; the relay never holds that lock across blocking QUIC IO.
     *
     * <p>Counter lock timing: {@code recordScheduled} (scheduler thread) and
     * {@code recordOutboundWritten} (writer thread) run while the relay lock is already held, so
     * they are ordered with those gauges. {@code recordInboundDelivered} (download thread) runs
     * under {@code inboundWriteLock}, outside the relay lock, so the inbound frame/byte counters
     * can advance by one in-flight delivery relative to a snapshot; ordering gauges are still read
     * safely because {@code inboundOrdering} uses its own monitor while the relay lock is held.
     * All counters are atomic and monotonic; that bounded skew is the documented weak consistency
     * of an on-demand diagnostics snapshot. {@code sample()} performs no IO or logging; apart
     * from the returned immutable snapshot it allocates only short-lived record/array objects.</p>
     */
    static final class RelayDiagnostics implements LsfRelayMetricsSource {
        private final Object lock;
        private final LsfQueueManager queues;
        private final LsfFlowController flow;
        private final LsfStreamScheduler scheduler;
        private final LsfPacketOrderingManager<Frame> inboundOrdering;
        private final AtomicLong dependencyFrames;
        private final EnumMap<StreamType, ArrayDeque<LsfQueuedFrame>> mailboxes;
        private final EnumMap<StreamType, Long> mailboxBytes;
        private final LsfStreamSpill spill;
        private final AtomicLongArray outboundFrames = new AtomicLongArray(StreamType.values().length);
        private final AtomicLongArray outboundBytes = new AtomicLongArray(StreamType.values().length);
        private final AtomicLongArray inboundFrames = new AtomicLongArray(StreamType.values().length);
        private final AtomicLongArray inboundBytes = new AtomicLongArray(StreamType.values().length);
        private final AtomicLongArray scheduledFrames = new AtomicLongArray(StreamType.values().length);

        RelayDiagnostics(Object lock, LsfQueueManager queues, LsfFlowController flow, LsfStreamScheduler scheduler,
                         LsfPacketOrderingManager<Frame> inboundOrdering, AtomicLong dependencyFrames,
                         EnumMap<StreamType, ArrayDeque<LsfQueuedFrame>> mailboxes,
                         EnumMap<StreamType, Long> mailboxBytes, LsfStreamSpill spill) {
            this.lock = lock;
            this.queues = queues;
            this.flow = flow;
            this.scheduler = scheduler;
            this.inboundOrdering = inboundOrdering;
            this.dependencyFrames = dependencyFrames;
            this.mailboxes = mailboxes;
            this.mailboxBytes = mailboxBytes;
            this.spill = spill;
        }

        void recordScheduled(StreamType type) {
            scheduledFrames.incrementAndGet(type.ordinal());
        }

        void recordOutboundWritten(StreamType type, int wireBytes) {
            outboundFrames.incrementAndGet(type.ordinal());
            outboundBytes.addAndGet(type.ordinal(), wireBytes);
        }

        void recordInboundDelivered(StreamType type, int wireBytes) {
            inboundFrames.incrementAndGet(type.ordinal());
            inboundBytes.addAndGet(type.ordinal(), wireBytes);
        }

        @Override
        public LsfRelayMetrics sample() {
            synchronized (lock) {
                long now = System.nanoTime();
                LsfStreamSpill.Stats spillStats = spill == null ? null : spill.stats();
                LsfStreamMetrics[] streams = new LsfStreamMetrics[StreamType.values().length];
                long totalOutboundFrames = 0L;
                long totalOutboundBytes = 0L;
                long totalInboundFrames = 0L;
                long totalInboundBytes = 0L;
                long totalQueuedBytes = 0L;
                long totalQueuedFrames = 0L;
                long oldestQueueAgeNanos = 0L;
                long totalMailboxFrames = 0L;
                long totalMailboxBytes = 0L;
                long totalScheduledFrames = 0L;
                long totalDependencyPending = 0L;
                for (StreamType type : StreamType.values()) {
                    int index = type.ordinal();
                    long queuedBytes = queues.queuedBytes(type);
                    long queuedFrames = queues.queuedFrames(type);
                    long oldestAgeNanos = queues.oldestAgeNanos(type, now);
                    long mailboxFrameCount = mailboxes.get(type).size();
                    long mailboxByteCount = mailboxBytes.get(type);
                    boolean blocked = flow.isStreamBlocked(type);
                    long deficit = scheduler.deficit(type);
                    long spillPendingBytes = spill == null ? 0L : spill.pendingBytes(type);
                    long spillPendingFrames = spill == null ? 0L : spill.pendingFrames(type);
                    long dependencyPending = inboundOrdering.pendingForStream(type);
                    long outFrames = outboundFrames.get(index);
                    long outBytes = outboundBytes.get(index);
                    long inFrames = inboundFrames.get(index);
                    long inBytes = inboundBytes.get(index);
                    long scheduled = scheduledFrames.get(index);
                    streams[index] = new LsfStreamMetrics(type, queuedBytes, queuedFrames, oldestAgeNanos,
                            mailboxFrameCount, mailboxByteCount, blocked, deficit, scheduled,
                            spillPendingBytes, spillPendingFrames, dependencyPending,
                            outFrames, outBytes, inFrames, inBytes);
                    totalOutboundFrames += outFrames;
                    totalOutboundBytes += outBytes;
                    totalInboundFrames += inFrames;
                    totalInboundBytes += inBytes;
                    totalQueuedBytes += queuedBytes;
                    totalQueuedFrames += queuedFrames;
                    oldestQueueAgeNanos = Math.max(oldestQueueAgeNanos, oldestAgeNanos);
                    totalMailboxFrames += mailboxFrameCount;
                    totalMailboxBytes += mailboxByteCount;
                    totalScheduledFrames += scheduled;
                    totalDependencyPending += dependencyPending;
                }
                return new LsfRelayMetrics(
                        spill != null,
                        totalOutboundFrames, totalOutboundBytes, totalInboundFrames, totalInboundBytes,
                        totalQueuedBytes, totalQueuedFrames, oldestQueueAgeNanos,
                        totalMailboxFrames, totalMailboxBytes, totalScheduledFrames,
                        spillStats == null ? 0L : spillStats.pendingBytes(),
                        spillStats == null ? 0L : spillStats.pendingFrames(),
                        spillStats == null ? 0L : spillStats.totalFileBytes(),
                        spillStats == null ? 0L : spillStats.maxFileBytes(),
                        spillStats == null ? 0L : spillStats.appendedFrames(),
                        spillStats == null ? 0L : spillStats.appendedBytes(),
                        spillStats == null ? 0L : spillStats.deliveredFrames(),
                        spillStats == null ? 0L : spillStats.deliveredBytes(),
                        spillStats == null ? 0L : spillStats.compactions(),
                        spillStats == null ? 0L : spillStats.truncations(),
                        totalDependencyPending,
                        dependencyFrames.get(),
                        List.of(streams));
            }
        }
    }

    private static boolean mailboxIsFull(ArrayDeque<LsfQueuedFrame> mailbox, long bytes) {
        return mailbox.size() >= MAILBOX_MAX_FRAMES || bytes >= MAILBOX_MAX_BYTES;
    }

    /** Caller must hold the relay lock while checking/waiting on the outbound drain state. */
    private static boolean hasPendingOutbound(LsfQueueManager queues,
                                              EnumMap<StreamType, ArrayDeque<LsfQueuedFrame>> mailboxes,
                                              LsfStreamSpill spill) {
        if (!queues.isEmpty()) {
            return true;
        }
        for (ArrayDeque<LsfQueuedFrame> mailbox : mailboxes.values()) {
            if (!mailbox.isEmpty()) {
                return true;
            }
        }
        return spill != null && spill.hasPendingAny();
    }

    private static SpillMetrics snapshotSpillMetrics(LsfStreamSpill spill) {
        if (spill == null) {
            return SpillMetrics.disabled();
        }
        LsfStreamSpill.Stats stats = spill.stats();
        return new SpillMetrics(true, stats.appendedFrames(), stats.appendedBytes(),
                stats.deliveredFrames(), stats.deliveredBytes(), stats.pendingBytes(), stats.pendingFrames(),
                stats.totalFileBytes(), stats.maxFileBytes(), stats.compactions(), stats.truncations());
    }

    /**
     * Pre-admission rule shared by the upload reader and spill refill. A frame may enter a memory
     * queue when it fits the hard byte limits and does not cross a soft high watermark; a queue or
     * total that is still empty may admit one oversized-but-valid frame (preserving single-frame
     * progress when custom limits make maxFrameSize larger than a watermark).
     * Caller must hold the relay lock (so the check-then-offer sequence is atomic).
     */
    private static boolean memoryAdmissible(StreamType type, int wireSize, LsfQueueManager queues,
                                            LsfBackpressureController backpressure) {
        long streamBytes = queues.queuedBytes(type);
        long totalBytes = queues.totalQueuedBytes();
        if (streamBytes + wireSize > queues.perStreamLimitBytes()
                || totalBytes + wireSize > queues.totalLimitBytes()) {
            return false;
        }
        if (streamBytes != 0L && streamBytes + wireSize > backpressure.perStreamHighWatermarkBytes()) {
            return false;
        }
        return totalBytes == 0L || totalBytes + wireSize <= backpressure.totalHighWatermarkBytes();
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static void runQuietly(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ignored) {
        }
    }
}
