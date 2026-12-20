package top.lsfstudio.quic.bridge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.lsfstudio.quic.backpressure.LsfBackpressureController;
import top.lsfstudio.quic.backpressure.LsfFlowController;
import top.lsfstudio.quic.backpressure.LsfQueuedFrame;
import top.lsfstudio.quic.backpressure.LsfQueueManager;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
    private static final Duration DEFAULT_WRITER_STALL_TIMEOUT = Duration.ofSeconds(30);
    /** Real-wiring dependency wait is intentionally larger than the 250 ms pure-core default. */
    private static final long RELAY_DEPENDENCY_TIMEOUT_NANOS = Duration.ofSeconds(5).toNanos();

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
                DEFAULT_WRITER_STALL_TIMEOUT);
    }

    /** Package-private overload allowing deterministic short writer-stall timeout tests. */
    static boolean pump(Socket local,
                        Map<StreamType, FrameInputStream> remoteReaders,
                        Map<StreamType, OutputStream> remoteOutputs,
                        ProtocolLimits limits,
                        Runnable remoteAbort,
                        String threadName,
                        Duration writerStallTimeout) {
        Objects.requireNonNull(local, "local");
        Objects.requireNonNull(remoteReaders, "remoteReaders");
        Objects.requireNonNull(remoteOutputs, "remoteOutputs");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(threadName, "threadName");
        Objects.requireNonNull(writerStallTimeout, "writerStallTimeout");
        if (writerStallTimeout.isZero() || writerStallTimeout.isNegative()) {
            throw new IllegalArgumentException("writerStallTimeout must be positive");
        }
        long writerStallNanos = writerStallTimeout.toNanos();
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
        int threadCount = 1 + 1 + 1 + 1 + StreamType.values().length + StreamType.values().length; // upload + scheduler + writer stall watchdog + ordering timeout watchdog + 5 writers + 5 downloads
        CountDownLatch finished = new CountDownLatch(threadCount);
        OutputStream localOut;
        try {
            localOut = local.getOutputStream();
        } catch (IOException e) {
            LOGGER.warn("LSF QUIC multi-stream relay {} could not open the local socket output: {}", threadName, e.toString());
            closeQuietly(local);
            runQuietly(abort);
            return true;
        }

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
                RELAY_DEPENDENCY_TIMEOUT_NANOS, limits.maxPendingFrames(), limits.maxPendingFrames());
        LsfPacketOrderingManager<Frame> inboundOrdering =
                new LsfPacketOrderingManager<>(limits, relayDependencyTracker);
        boolean[] inboundOrderingPrimed = new boolean[StreamType.values().length];
        final Object inboundWriteLock = new Object();
        AtomicInteger downloadsDone = new AtomicInteger();
        AtomicLong inboundDependencyFrames = new AtomicLong();
        AtomicLong inboundDeliveredFrames = new AtomicLong();
        EnumMap<StreamType, ArrayDeque<LsfQueuedFrame>> mailboxes = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Long> mailboxBytes = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Long> writeStartedNanos = new EnumMap<>(StreamType.class);
        for (StreamType type : StreamType.values()) {
            mailboxes.put(type, new ArrayDeque<>());
            mailboxBytes.put(type, 0L);
            writeStartedNanos.put(type, 0L);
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

        // ---- Upload reader: local Frame v2 stream -> byte-bounded per-stream queues (never QUIC IO). ----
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
                    LsfQueueManager.OfferResult result = queues.offer(frame);
                    if (result != LsfQueueManager.OfferResult.ACCEPTED) {
                        LOGGER.warn("LSF QUIC multi-stream relay {} outbound queue rejected {}: {}",
                                threadName, frame.streamType(), result);
                        throw new IOException("Outbound queue rejected frame: " + result);
                    }
                    synchronized (lock) {
                        lock.notifyAll(); // wake the scheduler for the new queue head
                        while (!failed.get()
                                && (queues.queuedBytes(frame.streamType()) >= backpressure.perStreamHighWatermarkBytes()
                                || queues.totalQueuedBytes() >= backpressure.totalHighWatermarkBytes())) {
                            // Stop reading the loopback socket until writers drain below the high watermark;
                            // this is cooperative backpressure to the Minecraft pipeline, not a silent drop.
                            lock.wait(50L);
                        }
                    }
                }
                localEof.set(true);
                synchronized (lock) {
                    localInputDone.set(true);
                    lock.notifyAll();
                    // Do not FIN any stream until every queued frame handed to a writer was written.
                    while (!failed.get() && hasPendingOutbound(queues, mailboxes)) {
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
                while (true) {
                    synchronized (lock) {
                        while (!failed.get()) {
                            if (localInputDone.get() && !hasPendingOutbound(queues, mailboxes)) {
                                return;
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
                            mailboxes.get(selected).addLast(entry);
                            mailboxBytes.put(selected, mailboxBytes.get(selected) + entry.wireSize());
                            if (mailboxIsFull(mailboxes.get(selected), mailboxBytes.get(selected))) {
                                flow.blockStream(selected);
                            }
                            lock.notifyAll(); // upload backpressure wait + selected writer mailbox wait
                        }
                        return; // failed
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
                                synchronized (lock) {
                                    while (mailboxes.get(type).isEmpty()) {
                                        // After local EOF the scheduler may still need to move queued
                                        // frames into this mailbox; only exit once ALL outbound work is gone.
                                        if (failed.get() || (localInputDone.get()
                                                && !hasPendingOutbound(queues, mailboxes))) {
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
                                    writeStartedNanos.put(type, 0L);
                                    mailboxes.get(type).pollFirst();
                                    long remaining = mailboxBytes.get(type) - entry.wireSize();
                                    mailboxBytes.put(type, remaining);
                                    if (flow.isStreamBlocked(type) && !mailboxIsFull(mailboxes.get(type), remaining)) {
                                        flow.unblockStream(type);
                                    }
                                    lock.notifyAll();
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
            try {
                while (true) {
                    synchronized (lock) {
                        while (!failed.get()) {
                            long now = System.nanoTime();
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
                            if (localInputDone.get() && !hasPendingOutbound(queues, mailboxes)) {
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
        }
    }

    private static boolean mailboxIsFull(ArrayDeque<LsfQueuedFrame> mailbox, long bytes) {
        return mailbox.size() >= MAILBOX_MAX_FRAMES || bytes >= MAILBOX_MAX_BYTES;
    }

    /** Caller must hold the relay lock while checking/waiting on the outbound drain state. */
    private static boolean hasPendingOutbound(LsfQueueManager queues,
                                              EnumMap<StreamType, ArrayDeque<LsfQueuedFrame>> mailboxes) {
        if (!queues.isEmpty()) {
            return true;
        }
        for (ArrayDeque<LsfQueuedFrame> mailbox : mailboxes.values()) {
            if (!mailbox.isEmpty()) {
                return true;
            }
        }
        return false;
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