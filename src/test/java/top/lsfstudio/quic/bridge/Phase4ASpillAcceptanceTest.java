package top.lsfstudio.quic.bridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import top.lsfstudio.quic.backpressure.LsfSpillPolicy;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 4A spill-acceptance harness tests (task-21). Three automated load groups drive real
 * MultiStreamRelay instances over real loopback TCP stream sockets with real Frame v2 wire bytes
 * and a permit-controlled BULK consumer: single-session load, concurrent multi-session spill,
 * and long-running partial-drain churn. Each group writes its measured evidence log under
 * docs/evidence/ and asserts the relay's real spill metrics (appendedFrames>0, deliveredFrames>0,
 * pendingBytes=0), per-stream FIFO integrity (no loss/duplication), REALTIME progress while BULK
 * is blocked, bounded spill files (<= quota), and cleanup after the session ends.
 */
class Phase4ASpillAcceptanceTest {
    private static final Path EVIDENCE_DIR = Path.of("docs", "evidence");
    private static final ProtocolLimits MEDIUM_LIMITS = new ProtocolLimits(64 * 1024, 64 * 1024, 4096,
            4L * 1024 * 1024, 1L * 1024 * 1024, 250L);

    @Test
    @Timeout(60)
    void singleSessionLoadTriggersSpillPreservesFifoAndCleansUp(@TempDir Path spillDir) throws Exception {
        long started = System.nanoTime();
        ProtocolLimits limits = ProtocolLimits.PACKET_TRANSPORT;
        long perStreamQuota = 4L * 1024 * 1024;
        long totalQuota = 8L * 1024 * 1024;
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(spillDir, perStreamQuota, totalQuota);
        int bulkFrames = 1500;
        int bulkPayload = 4096;
        int realtimeFrames = 20;
        int realtimePayload = 128;
        List<String> log = header("single-session load", limits, policy);
        log.add("scenario=1 real loopback session; BULK writer permit-blocked; " + bulkFrames + " BULK x "
                + bulkPayload + "B + " + realtimeFrames + " REALTIME x " + realtimePayload + "B");
        boolean passed = false;
        String failureText = null;
        try (SpillAcceptanceHarness.Session session = new SpillAcceptanceHarness.Session(
                "load-single", limits, policy, bulkPayload, realtimePayload)) {
            session.start();
            assertTrue(session.latestMetrics().enabled(), "package-private observer must report spill enabled");
            log.add("phase=start spillObserverEnabled=true");
            long sendStart = System.nanoTime();
            session.sendBulkBatch(2, bulkFrames);
            long sendDone = System.nanoTime();
            assertTrue(session.awaitSpillAppended(1, 15000), "BULK backlog must reach the spill valve");
            long spillReady = System.nanoTime();
            SpillAcceptanceHarness.FileScan midScan = SpillAcceptanceHarness.scanSpillFiles(spillDir);
            assertTrue(midScan.sessionDirs() == 1, "one session spill directory expected: " + scanLine(midScan));
            assertTrue(midScan.files() > 0, "spill file must exist on disk while BULK is blocked: " + scanLine(midScan));
            assertTrue(midScan.maxFileBytes() <= perStreamQuota,
                    "actual on-disk lane file exceeded per-stream quota: " + scanLine(midScan));
            assertTrue(midScan.totalBytes() <= totalQuota,
                    "actual on-disk spill bytes exceeded total quota: " + scanLine(midScan));
            log.add("phase=spill-ready afterSendMs=" + ms(sendDone - sendStart) + " afterStartMs="
                    + ms(spillReady - started) + " scan=" + scanLine(midScan));
            log.add("phase=spill-ready metrics: " + metricsLine(session));
            for (int i = 0; i < realtimeFrames; i++) {
                session.sendRealtimeFrame(2 + i);
            }
            assertTrue(session.awaitRealtimeReceived(realtimeFrames, 10000),
                    "REALTIME frames must progress while BULK is blocked/spilled");
            long realtimeDone = System.nanoTime();
            LatencyStats realtimeLatency = latencyStats(session, session.realtimeRecords());
            assertEquals(0, session.bulkReceivedCount(),
                    "no BULK frame may be delivered while its writer is permit-blocked");
            assertFalse(session.remoteAborted(), "blocked BULK with spill must not abort the session");
            log.add("phase=realtime-while-blocked received=" + realtimeFrames + " afterSpillReadyMs="
                    + ms(realtimeDone - spillReady) + " latency=" + latencyLine(realtimeLatency)
                    + " bulkReceived=" + session.bulkReceivedCount());
            log.add("phase=realtime-while-blocked metrics: " + metricsLine(session));
            session.finishLocalInput();
            long releaseStart = System.nanoTime();
            session.releaseAllBulkWrites();
            assertTrue(session.awaitBulkReceived(bulkFrames, 20000), "all BULK frames must drain after release");
            session.awaitBulkEof(10000);
            session.awaitRealtimeEof(10000);
            session.closeRemoteWriters();
            boolean failed = session.awaitPump(15000);
            long drained = System.nanoTime();
            assertFalse(failed, "pump must end cleanly after spill drain");
            assertFalse(session.remoteAborted(), "clean run must not call remoteAbort");
            List<SpillAcceptanceHarness.ReceivedFrame> bulk = session.bulkRecords();
            verifyBulkFifo(bulk, bulkFrames, bulkPayload);
            verifyRealtimeFifo(session.realtimeRecords(), realtimeFrames, realtimePayload);
            MultiStreamRelay.SpillMetrics finalMetrics = session.latestMetrics();
            assertTrue(finalMetrics.appendedFrames() > 0, "appendedFrames>0 required");
            assertTrue(finalMetrics.deliveredFrames() > 0, "deliveredFrames>0 required");
            assertEquals(finalMetrics.appendedFrames(), finalMetrics.deliveredFrames(), "appended=delivered frames");
            assertEquals(finalMetrics.appendedBytes(), finalMetrics.deliveredBytes(), "appended=delivered bytes");
            assertEquals(0L, finalMetrics.pendingBytes(), "pendingBytes=0 required after drain");
            assertEquals(0L, finalMetrics.pendingFrames(), "pendingFrames=0 required after drain");
            assertEquals(0L, finalMetrics.totalFileBytes(), "spill file bytes must be 0 after drain");
            assertTrue(finalMetrics.truncations() > 0, "drained lanes must truncate their spill files");
            assertTrue(session.peakMaxFileBytes() <= perStreamQuota,
                    "peak lane spill file must stay <= per-stream quota: " + session.peakMaxFileBytes());
            assertTrue(session.peakTotalFileBytes() <= totalQuota,
                    "peak spill files must stay <= total quota: " + session.peakTotalFileBytes());
            assertTrue(session.peakPendingBytes() <= totalQuota,
                    "peak pending spill bytes must stay <= total quota: " + session.peakPendingBytes());
            SpillAcceptanceHarness.FileScan endScan = SpillAcceptanceHarness.scanSpillFiles(spillDir);
            assertEquals(0, endScan.sessionDirs(), "session spill directory must be removed");
            assertEquals(0, endScan.files(), "no spill files may remain after cleanup");
            log.add("phase=after-drain bulkReceived=" + bulk.size() + " realtimeReceived="
                    + session.realtimeRecords().size() + " drainMs=" + ms(drained - releaseStart));
            log.add("phase=after-drain metrics: " + metricsLine(session));
            log.add("phase=cleanup " + scanLine(endScan));
            log.add("RESULT=PASS");
            log.add("SUMMARY appendedFrames=" + finalMetrics.appendedFrames() + " appendedBytes="
                    + finalMetrics.appendedBytes() + " deliveredFrames=" + finalMetrics.deliveredFrames()
                    + " deliveredBytes=" + finalMetrics.deliveredBytes() + " pendingBytes="
                    + finalMetrics.pendingBytes() + " truncations=" + finalMetrics.truncations()
                    + " peakPendingBytes=" + session.peakPendingBytes() + " peakMaxFileBytes="
                    + session.peakMaxFileBytes() + " peakTotalFileBytes=" + session.peakTotalFileBytes()
                    + " spillPhaseMs=" + ms(releaseStart - spillReady) + " drainMs=" + ms(drained - releaseStart)
                    + " totalMs=" + ms(drained - started) + " realtimeLatency=" + latencyLine(realtimeLatency));
            passed = true;
        } catch (Throwable failure) {
            failureText = failure.toString();
            log.add("RESULT=FAIL " + failureText);
            throw failure;
        } finally {
            if (!passed) {
                log.add("SUMMARY_FAILED=" + failureText);
            }
            writeEvidence("spill-load-test.log", log);
        }
    }

    @Test
    @Timeout(75)
    void multiSessionConcurrentSpillStaysBoundedAndCleansUp(@TempDir Path spillBase) throws Exception {
        long started = System.nanoTime();
        int sessionCount = 8;
        ProtocolLimits limits = MEDIUM_LIMITS;
        long perStreamQuota = 2L * 1024 * 1024;
        long totalQuota = 4L * 1024 * 1024;
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(spillBase, perStreamQuota, totalQuota);
        int bulkFrames = 360;
        int bulkPayload = 4096;
        int realtimeFrames = 4;
        int realtimePayload = 128;
        List<String> log = header("multi-session concurrent spill (multiplayer equivalent)", limits, policy);
        log.add("scenario=" + sessionCount + " concurrent sessions (" + (sessionCount * 5) + " logical streams); "
                + "each session: " + bulkFrames + " BULK x " + bulkPayload + "B + " + realtimeFrames
                + " REALTIME x " + realtimePayload + "B; per-session quotas are " + perStreamQuota + "/" + totalQuota);
        List<SpillAcceptanceHarness.Session> sessions = new ArrayList<>();
        ExecutorService drivers = Executors.newFixedThreadPool(sessionCount, r -> {
            Thread thread = new Thread(r, "phase4a-multi-driver");
            thread.setDaemon(true);
            return thread;
        });
        CountDownLatch spilledAll = new CountDownLatch(sessionCount);
        CountDownLatch spillScanDone = new CountDownLatch(1);
        CountDownLatch realtimeAll = new CountDownLatch(sessionCount);
        CountDownLatch realtimeScanDone = new CountDownLatch(1);
        CountDownLatch releaseBulk = new CountDownLatch(1);
        boolean passed = false;
        String failureText = null;
        try {
            for (int i = 0; i < sessionCount; i++) {
                SpillAcceptanceHarness.Session session = new SpillAcceptanceHarness.Session(
                        "multi-" + i, limits, policy, bulkPayload, realtimePayload);
                sessions.add(session);
                session.start();
            }
            List<Future<MultiOutcome>> futures = new ArrayList<>();
            for (int i = 0; i < sessionCount; i++) {
                final int index = i;
                final SpillAcceptanceHarness.Session session = sessions.get(i);
                futures.add(drivers.submit(() -> runMultiSession(index, session, bulkFrames, realtimeFrames,
                        perStreamQuota, totalQuota, spilledAll, spillScanDone, realtimeAll, realtimeScanDone,
                        releaseBulk)));
            }
            assertTrue(spilledAll.await(30, TimeUnit.SECONDS), "all sessions must enter spill within 30 s");
            SpillAcceptanceHarness.FileScan spillScan = SpillAcceptanceHarness.scanSpillFiles(spillBase);
            assertEquals(sessionCount, spillScan.sessionDirs(),
                    "all concurrent session spill directories expected: " + scanLine(spillScan));
            assertTrue(spillScan.files() >= sessionCount, "each session must have a BULK spill file: " + scanLine(spillScan));
            assertTrue(spillScan.maxFileBytes() <= perStreamQuota,
                    "concurrent lane file exceeded per-stream quota: " + scanLine(spillScan));
            assertTrue(spillScan.totalBytes() <= (long) sessionCount * totalQuota,
                    "concurrent aggregate spill bytes exceeded sessions*quota: " + scanLine(spillScan));
            for (Map.Entry<String, Long> entry : spillScan.perDirBytes().entrySet()) {
                assertTrue(entry.getValue() <= totalQuota,
                        "session " + entry.getKey() + " exceeded total quota: " + entry.getValue());
            }
            log.add("phase=all-spilled atMs=" + ms(System.nanoTime() - started) + " scan=" + scanLine(spillScan));
            spillScanDone.countDown();
            assertTrue(realtimeAll.await(30, TimeUnit.SECONDS),
                    "all sessions must receive REALTIME while their BULK writer is blocked");
            SpillAcceptanceHarness.FileScan realtimeScan = SpillAcceptanceHarness.scanSpillFiles(spillBase);
            assertEquals(sessionCount, realtimeScan.sessionDirs(), "spill dirs must persist while BULK blocked");
            assertTrue(realtimeScan.maxFileBytes() <= perStreamQuota,
                    "lane file exceeded quota during REALTIME phase: " + scanLine(realtimeScan));
            assertTrue(realtimeScan.totalBytes() <= (long) sessionCount * totalQuota,
                    "aggregate spill bytes exceeded sessions*quota: " + scanLine(realtimeScan));
            for (Map.Entry<String, Long> entry : realtimeScan.perDirBytes().entrySet()) {
                assertTrue(entry.getValue() <= totalQuota,
                        "session " + entry.getKey() + " exceeded total quota after REALTIME: " + entry.getValue());
            }
            log.add("phase=all-realtime-received atMs=" + ms(System.nanoTime() - started) + " scan="
                    + scanLine(realtimeScan));
            realtimeScanDone.countDown();
            releaseBulk.countDown();
            List<MultiOutcome> outcomes = new ArrayList<>();
            for (Future<MultiOutcome> future : futures) {
                outcomes.add(future.get(45, TimeUnit.SECONDS));
            }
            outcomes.sort(Comparator.comparingInt(MultiOutcome::index));
            long appendedFrames = 0L;
            long appendedBytes = 0L;
            long deliveredFrames = 0L;
            long deliveredBytes = 0L;
            long peakPendingBytes = 0L;
            long peakMaxFileBytes = 0L;
            long peakAggregateFileBytes = 0L;
            double worstRealtimeMaxMs = 0.0;
            for (MultiOutcome outcome : outcomes) {
                appendedFrames += outcome.appendedFrames();
                appendedBytes += outcome.appendedBytes();
                deliveredFrames += outcome.deliveredFrames();
                deliveredBytes += outcome.deliveredBytes();
                peakPendingBytes = Math.max(peakPendingBytes, outcome.peakPendingBytes());
                peakMaxFileBytes = Math.max(peakMaxFileBytes, outcome.peakMaxFileBytes());
                peakAggregateFileBytes += outcome.peakTotalFileBytes();
                worstRealtimeMaxMs = Math.max(worstRealtimeMaxMs, outcome.realtimeLatency().maxMs());
                assertTrue(outcome.appendedFrames() > 0 && outcome.deliveredFrames() > 0,
                        "each session must really spill and deliver: " + outcome);
                assertTrue(outcome.peakMaxFileBytes() <= perStreamQuota && outcome.peakTotalFileBytes() <= totalQuota,
                        "each session must stay within spill quotas: " + outcome);
                log.add("session=" + outcome.index() + " spillReadyMs=" + outcome.spillReadyMs()
                        + " realtimeMs=" + outcome.realtimeMs() + " releaseMs=" + outcome.releaseMs()
                        + " doneMs=" + outcome.doneMs() + " appendedFrames=" + outcome.appendedFrames()
                        + " appendedBytes=" + outcome.appendedBytes() + " deliveredFrames=" + outcome.deliveredFrames()
                        + " deliveredBytes=" + outcome.deliveredBytes() + " pendingBytes=" + outcome.pendingBytes()
                        + " peakPendingBytes=" + outcome.peakPendingBytes() + " peakPendingFrames="
                        + outcome.peakPendingFrames() + " peakMaxFileBytes=" + outcome.peakMaxFileBytes()
                        + " peakTotalFileBytes=" + outcome.peakTotalFileBytes() + " compactions="
                        + outcome.compactions() + " truncations=" + outcome.truncations() + " latency="
                        + latencyLine(outcome.realtimeLatency()));
            }
            assertEquals(appendedFrames, deliveredFrames, "aggregate appended=delivered frames");
            assertEquals(appendedBytes, deliveredBytes, "aggregate appended=delivered bytes");
            assertTrue(peakAggregateFileBytes <= (long) sessionCount * totalQuota);
            SpillAcceptanceHarness.FileScan endScan = SpillAcceptanceHarness.scanSpillFiles(spillBase);
            assertEquals(0, endScan.sessionDirs(), "all session spill directories must be removed");
            assertEquals(0, endScan.files(), "all spill files must be removed after concurrent cleanup");
            log.add("phase=cleanup " + scanLine(endScan));
            log.add("RESULT=PASS");
            log.add("SUMMARY sessions=" + sessionCount + " appendedFrames=" + appendedFrames + " appendedBytes="
                    + appendedBytes + " deliveredFrames=" + deliveredFrames + " deliveredBytes=" + deliveredBytes
                    + " peakPendingBytes=" + peakPendingBytes + " peakMaxFileBytes=" + peakMaxFileBytes
                    + " peakAggregateSessionFileBytes=" + peakAggregateFileBytes + " worstRealtimeMaxMs="
                    + fmt(worstRealtimeMaxMs) + " totalMs=" + ms(System.nanoTime() - started));
            passed = true;
        } catch (Throwable failure) {
            failureText = failure.toString();
            log.add("RESULT=FAIL " + failureText);
            throw failure;
        } finally {
            spillScanDone.countDown();
            realtimeScanDone.countDown();
            releaseBulk.countDown();
            for (SpillAcceptanceHarness.Session session : sessions) {
                session.close();
            }
            drivers.shutdownNow();
            if (!passed) {
                log.add("SUMMARY_FAILED=" + failureText);
            }
            writeEvidence("spill-multiplayer-test.log", log);
        }
    }

    private static MultiOutcome runMultiSession(int index, SpillAcceptanceHarness.Session session,
            int bulkFrames, int realtimeFrames, long perStreamQuota, long totalQuota,
            CountDownLatch spilledAll, CountDownLatch spillScanDone, CountDownLatch realtimeAll,
            CountDownLatch realtimeScanDone, CountDownLatch releaseBulk) throws Exception {
        long taskStart = System.nanoTime();
        session.sendBulkBatch(2, bulkFrames);
        assertTrue(session.awaitSpillAppended(1, 20000), "session " + index + " must append spill");
        long spillReady = System.nanoTime();
        spilledAll.countDown();
        assertTrue(spilledAll.await(30, TimeUnit.SECONDS), "barrier spilledAll");
        assertTrue(spillScanDone.await(30, TimeUnit.SECONDS), "barrier spillScanDone");
        for (int i = 0; i < realtimeFrames; i++) {
            session.sendRealtimeFrame(2 + i);
        }
        assertTrue(session.awaitRealtimeReceived(realtimeFrames, 15000),
                "session " + index + " REALTIME must progress while BULK blocked");
        long realtimeDone = System.nanoTime();
        assertEquals(0, session.bulkReceivedCount(), "BULK must still be blocked in session " + index);
        assertFalse(session.remoteAborted(), "session " + index + " must not abort");
        realtimeAll.countDown();
        assertTrue(realtimeAll.await(30, TimeUnit.SECONDS), "barrier realtimeAll");
        assertTrue(realtimeScanDone.await(30, TimeUnit.SECONDS), "barrier realtimeScanDone");
        assertTrue(releaseBulk.await(30, TimeUnit.SECONDS), "barrier releaseBulk");
        long release = System.nanoTime();
        session.finishLocalInput();
        session.releaseAllBulkWrites();
        assertTrue(session.awaitBulkReceived(bulkFrames, 20000), "session " + index + " BULK must drain");
        session.awaitBulkEof(15000);
        session.awaitRealtimeEof(15000);
        session.closeRemoteWriters();
        boolean failed = session.awaitPump(15000);
        long done = System.nanoTime();
        assertFalse(failed, "session " + index + " pump must finish cleanly");
        assertFalse(session.remoteAborted(), "session " + index + " clean run must not abort");
        verifyBulkFifo(session.bulkRecords(), bulkFrames, session.bulkPayloadLength);
        verifyRealtimeFifo(session.realtimeRecords(), realtimeFrames, session.realtimePayloadLength);
        MultiStreamRelay.SpillMetrics metrics = session.latestMetrics();
        assertTrue(metrics.enabled() && metrics.appendedFrames() > 0 && metrics.deliveredFrames() > 0,
                "session " + index + " must really spill/deliver: " + metrics);
        assertEquals(metrics.appendedFrames(), metrics.deliveredFrames(), "session " + index + " appended=delivered");
        assertEquals(metrics.appendedBytes(), metrics.deliveredBytes(), "session " + index + " byte conservation");
        assertEquals(0L, metrics.pendingBytes(), "session " + index + " pending=0");
        assertEquals(0L, metrics.pendingFrames(), "session " + index + " pendingFrames=0");
        assertTrue(session.peakMaxFileBytes() <= perStreamQuota,
                "session " + index + " peak lane file quota: " + session.peakMaxFileBytes());
        assertTrue(session.peakTotalFileBytes() <= totalQuota,
                "session " + index + " peak total file quota: " + session.peakTotalFileBytes());
        LatencyStats latency = latencyStats(session, session.realtimeRecords());
        return new MultiOutcome(index, ms(spillReady - taskStart), ms(realtimeDone - taskStart),
                ms(release - taskStart), ms(done - taskStart), metrics.appendedFrames(), metrics.appendedBytes(),
                metrics.deliveredFrames(), metrics.deliveredBytes(), metrics.pendingBytes(),
                session.peakPendingBytes(), session.peakPendingFrames(), session.peakMaxFileBytes(),
                session.peakTotalFileBytes(), metrics.compactions(), metrics.truncations(), latency);
    }

    @Test
    @Timeout(75)
    void longRunningPartialDrainChurnKeepsSpillFilesBoundedAndFifoIntact(@TempDir Path spillDir)
            throws Exception {
        long started = System.nanoTime();
        ProtocolLimits limits = MEDIUM_LIMITS;
        long perStreamQuota = 1L * 1024 * 1024;
        long totalQuota = 2L * 1024 * 1024;
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(spillDir, perStreamQuota, totalQuota);
        int bulkPayload = 1024;
        int realtimePayload = 128;
        int initialBulk = 1000;
        int rounds = 300;
        int addPerRound = 40;
        int drainPerRound = 40;
        long bulkRecordBytes = FrameCodec.encode(SpillAcceptanceHarness.bulkFrame(2, bulkPayload), limits).length
                + 12L;
        List<String> log = header("long-running partial-drain spill churn", limits, policy);
        log.add("scenario=1 session; initialBulk=" + initialBulk + " x " + bulkPayload + "B; rounds=" + rounds
                + "; addPerRound=" + addPerRound + "; drainPerRound=" + drainPerRound
                + "; BULK permit-gated with partial drains so the spill lane never reaches empty during the loop;"
                + " REALTIME sent every round; bulkRecordBytes=" + bulkRecordBytes);
        boolean passed = false;
        String failureText = null;
        try (SpillAcceptanceHarness.Session session = new SpillAcceptanceHarness.Session(
                "churn-long", limits, policy, bulkPayload, realtimePayload)) {
            session.start();
            long t0 = System.nanoTime();
            session.sendBulkBatch(2, initialBulk);
            int nextBulkSequence = 2 + initialBulk;
            int nextRealtimeSequence = 2;
            assertTrue(session.awaitSpillAppended(1, 15000), "initial backlog must trigger spill");
            long spillReady = System.nanoTime();
            session.sendRealtimeFrame(nextRealtimeSequence++);
            int realtimeSent = 1;
            assertTrue(session.awaitRealtimeReceived(realtimeSent, 10000), "initial REALTIME must pass spill");
            log.add("phase=initial-spill afterMs=" + ms(spillReady - t0) + " metrics: " + metricsLine(session));
            int extraDrains = 0;
            for (int round = 0; round < rounds; round++) {
                // Guard the quota deterministically: wait for enough spill headroom before adding the batch.
                int guard = 0;
                while (session.latestMetrics().pendingBytes() + addPerRound * bulkRecordBytes
                        > perStreamQuota - 4 * bulkRecordBytes) {
                    assertTrue(++guard <= 20, "round " + round + ": could not free headroom, pending="
                            + session.latestMetrics().pendingBytes());
                    int before = session.bulkReceivedCount();
                    session.allowBulkWrites(20);
                    assertTrue(session.awaitBulkReceived(before + 20, 10000),
                            "round " + round + " guard drain timed out");
                    extraDrains++;
                }
                session.sendBulkBatch(nextBulkSequence, addPerRound);
                nextBulkSequence += addPerRound;
                session.sendRealtimeFrame(nextRealtimeSequence++);
                realtimeSent++;
                assertTrue(session.awaitRealtimeReceived(realtimeSent, 10000),
                        "round " + round + ": REALTIME must pass while spill pending > 0");
                assertTrue(session.latestMetrics().pendingBytes() > 0L,
                        "round " + round + ": spill lane must stay partially pending during churn");
                int before = session.bulkReceivedCount();
                session.allowBulkWrites(drainPerRound);
                assertTrue(session.awaitBulkReceived(before + drainPerRound, 10000),
                        "round " + round + ": partial drain must deliver " + drainPerRound + " BULK frames");
                MultiStreamRelay.SpillMetrics m = session.latestMetrics();
                assertTrue(m.maxFileBytes() <= perStreamQuota,
                        "round " + round + ": lane file exceeded per-stream quota: " + metricsLine(session));
                assertTrue(m.totalFileBytes() <= totalQuota,
                        "round " + round + ": total file exceeded total quota: " + metricsLine(session));
                assertTrue(m.pendingBytes() <= totalQuota,
                        "round " + round + ": pending exceeded total quota: " + metricsLine(session));
                if (round % 5 == 0 || round == rounds - 1) {
                    SpillAcceptanceHarness.FileScan scan = SpillAcceptanceHarness.scanSpillFiles(spillDir);
                    assertEquals(1, scan.sessionDirs(), "round " + round + ": one session dir expected");
                    assertTrue(scan.maxFileBytes() <= perStreamQuota,
                            "round " + round + ": actual file exceeded per-stream quota: " + scanLine(scan));
                    assertTrue(scan.totalBytes() <= totalQuota,
                            "round " + round + ": actual total file exceeded total quota: " + scanLine(scan));
                    log.add("round=" + round + " sentBulk=" + (nextBulkSequence - 2) + " receivedBulk="
                            + session.bulkReceivedCount() + " realtimeReceived=" + session.realtimeReceivedCount()
                            + " extraDrainPermits=" + extraDrains + " scan=" + scanLine(scan) + " metrics: "
                            + metricsLine(session));
                }
            }
            int totalBulkProduced = nextBulkSequence - 2;
            int totalRealtimeProduced = nextRealtimeSequence - 2;
            assertEquals(realtimeSent, totalRealtimeProduced);
            session.finishLocalInput();
            session.releaseAllBulkWrites();
            long release = System.nanoTime();
            assertTrue(session.awaitBulkReceived(totalBulkProduced, 30000),
                    "all " + totalBulkProduced + " churn BULK frames must eventually drain");
            session.awaitBulkEof(15000);
            session.awaitRealtimeEof(15000);
            session.closeRemoteWriters();
            boolean failed = session.awaitPump(15000);
            long done = System.nanoTime();
            assertFalse(failed, "long churn pump must end cleanly");
            assertFalse(session.remoteAborted(), "long churn must not abort");
            verifyBulkFifo(session.bulkRecords(), totalBulkProduced, bulkPayload);
            verifyRealtimeFifo(session.realtimeRecords(), totalRealtimeProduced, realtimePayload);
            MultiStreamRelay.SpillMetrics finalMetrics = session.latestMetrics();
            assertTrue(finalMetrics.appendedFrames() > 0 && finalMetrics.deliveredFrames() > 0,
                    "churn must really append and deliver spill frames");
            assertEquals(finalMetrics.appendedFrames(), finalMetrics.deliveredFrames(), "churn appended=delivered");
            assertEquals(finalMetrics.appendedBytes(), finalMetrics.deliveredBytes(), "churn byte conservation");
            assertEquals(0L, finalMetrics.pendingBytes(), "churn pendingBytes=0 after drain");
            assertEquals(0L, finalMetrics.pendingFrames(), "churn pendingFrames=0 after drain");
            assertEquals(0L, finalMetrics.totalFileBytes(), "churn spill bytes=0 after drain");
            assertTrue(finalMetrics.compactions() > 0L,
                    "partial-drain churn must compact spill files at least once: " + finalMetrics);
            assertTrue(finalMetrics.truncations() > 0L, "final drain must truncate lanes");
            assertTrue(finalMetrics.appendedBytes() > perStreamQuota,
                    "cumulative churn bytes must exceed per-stream quota to prove file recycling: "
                            + finalMetrics.appendedBytes());
            assertTrue(session.peakMaxFileBytes() <= perStreamQuota,
                    "peak lane spill file must stay <= per-stream quota: " + session.peakMaxFileBytes());
            assertTrue(session.peakTotalFileBytes() <= totalQuota,
                    "peak total spill bytes must stay <= total quota: " + session.peakTotalFileBytes());
            assertTrue(session.peakPendingBytes() <= totalQuota);
            SpillAcceptanceHarness.FileScan endScan = SpillAcceptanceHarness.scanSpillFiles(spillDir);
            assertEquals(0, endScan.sessionDirs(), "churn spill directory must be removed");
            assertEquals(0, endScan.files(), "churn spill files must be removed");
            LatencyStats latency = latencyStats(session, session.realtimeRecords());
            log.add("phase=after-drain bulkReceived=" + totalBulkProduced + " realtimeReceived="
                    + totalRealtimeProduced + " drainMs=" + ms(done - release) + " realtimeLatency="
                    + latencyLine(latency));
            log.add("phase=after-drain metrics: " + metricsLine(session));
            log.add("phase=cleanup " + scanLine(endScan));
            log.add("RESULT=PASS");
            log.add("SUMMARY rounds=" + rounds + " bulkFramesProduced=" + totalBulkProduced + " bulkFramesReceived="
                    + session.bulkRecords().size() + " realtimeFrames=" + totalRealtimeProduced
                    + " appendedFrames=" + finalMetrics.appendedFrames() + " appendedBytes="
                    + finalMetrics.appendedBytes() + " deliveredFrames=" + finalMetrics.deliveredFrames()
                    + " deliveredBytes=" + finalMetrics.deliveredBytes() + " pendingBytes="
                    + finalMetrics.pendingBytes() + " compactions=" + finalMetrics.compactions()
                    + " truncations=" + finalMetrics.truncations() + " peakPendingBytes="
                    + session.peakPendingBytes() + " peakPendingFrames=" + session.peakPendingFrames()
                    + " peakMaxFileBytes=" + session.peakMaxFileBytes() + " peakTotalFileBytes="
                    + session.peakTotalFileBytes() + " extraDrainPermits=" + extraDrains + " churnMs="
                    + ms(release - spillReady) + " drainMs=" + ms(done - release) + " totalMs="
                    + ms(done - started));
            passed = true;
        } catch (Throwable failure) {
            failureText = failure.toString();
            log.add("RESULT=FAIL " + failureText);
            throw failure;
        } finally {
            if (!passed) {
                log.add("SUMMARY_FAILED=" + failureText);
            }
            writeEvidence("spill-long-running-test.log", log);
        }
    }

    // ---------- shared verification/logging helpers ----------

    private static List<String> header(String scenario, ProtocolLimits limits, LsfSpillPolicy policy) {
        List<String> lines = new ArrayList<>();
        lines.add("# Phase 4A spill acceptance — " + scenario);
        lines.add("timestamp=" + Instant.now());
        lines.add("jvm=" + System.getProperty("java.version") + " os=" + System.getProperty("os.name"));
        lines.add("limits=" + limits);
        lines.add("spillPolicy=" + policy);
        lines.add("mode=automated harness; real MultiStreamRelay + real loopback TCP stream sockets + real Frame v2 wire bytes");
        return lines;
    }

    private static void writeEvidence(String fileName, List<String> lines) throws IOException {
        Files.createDirectories(EVIDENCE_DIR);
        Files.writeString(EVIDENCE_DIR.resolve(fileName), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
    }

    private static void verifyBulkFifo(List<SpillAcceptanceHarness.ReceivedFrame> records, int expectedCount,
                                       int payloadLength) {
        assertEquals(expectedCount, records.size(), "BULK frame count must match produced (no loss/duplication)");
        for (int i = 0; i < expectedCount; i++) {
            SpillAcceptanceHarness.ReceivedFrame record = records.get(i);
            assertEquals(2L + i, record.sequence(), "BULK per-stream sequence must be FIFO contiguous at index " + i);
            assertArrayEquals(SpillAcceptanceHarness.payloadFor(i, payloadLength), record.payload(),
                    "BULK payload mismatch at index " + i);
        }
    }

    private static void verifyRealtimeFifo(List<SpillAcceptanceHarness.ReceivedFrame> records, int expectedCount,
                                           int payloadLength) {
        assertEquals(expectedCount, records.size(), "REALTIME frame count must match produced");
        for (int i = 0; i < expectedCount; i++) {
            SpillAcceptanceHarness.ReceivedFrame record = records.get(i);
            long sequence = 2L + i;
            assertEquals(sequence, record.sequence(), "REALTIME sequence must be FIFO contiguous at index " + i);
            assertArrayEquals(SpillAcceptanceHarness.payloadFor((int) sequence, payloadLength), record.payload(),
                    "REALTIME payload mismatch at index " + i);
        }
    }

    private static LatencyStats latencyStats(SpillAcceptanceHarness.Session session,
                                             List<SpillAcceptanceHarness.ReceivedFrame> records) {
        if (records.isEmpty()) {
            return new LatencyStats(0, 0.0, 0.0, 0.0, 0.0, 0.0);
        }
        long[] nanos = new long[records.size()];
        long sum = 0L;
        for (int i = 0; i < records.size(); i++) {
            SpillAcceptanceHarness.ReceivedFrame record = records.get(i);
            Long sentAt = session.realtimeSentNanos(record.sequence());
            assertNotNull(sentAt, "missing send timestamp for REALTIME seq " + record.sequence());
            long latency = Math.max(0L, record.receivedNanos() - sentAt);
            nanos[i] = latency;
            sum += latency;
        }
        Arrays.sort(nanos);
        int p50index = Math.min(nanos.length - 1, (int) Math.ceil(nanos.length * 0.50) - 1);
        int p99index = Math.min(nanos.length - 1, (int) Math.ceil(nanos.length * 0.99) - 1);
        return new LatencyStats(nanos.length, nanos[0] / 1e6, sum / (double) nanos.length / 1e6,
                nanos[Math.max(0, p50index)] / 1e6, nanos[Math.max(0, p99index)] / 1e6, nanos[nanos.length - 1] / 1e6);
    }

    private static String latencyLine(LatencyStats stats) {
        return String.format(Locale.ROOT, "count=%d minMs=%.2f avgMs=%.2f p50Ms=%.2f p99Ms=%.2f maxMs=%.2f",
                stats.count(), stats.minMs(), stats.avgMs(), stats.p50Ms(), stats.p99Ms(), stats.maxMs());
    }

    private static String scanLine(SpillAcceptanceHarness.FileScan scan) {
        return "sessionDirs=" + scan.sessionDirs() + " files=" + scan.files() + " totalBytes="
                + scan.totalBytes() + " maxFileBytes=" + scan.maxFileBytes() + " perDirBytes=" + scan.perDirBytes();
    }

    private static String metricsLine(SpillAcceptanceHarness.Session session) {
        MultiStreamRelay.SpillMetrics m = session.latestMetrics();
        return "enabled=" + m.enabled() + " appendedFrames=" + m.appendedFrames() + " appendedBytes="
                + m.appendedBytes() + " deliveredFrames=" + m.deliveredFrames() + " deliveredBytes="
                + m.deliveredBytes() + " pendingBytes=" + m.pendingBytes() + " pendingFrames=" + m.pendingFrames()
                + " totalFileBytes=" + m.totalFileBytes() + " maxFileBytes=" + m.maxFileBytes()
                + " compactions=" + m.compactions() + " truncations=" + m.truncations()
                + " peakPendingBytes=" + session.peakPendingBytes() + " peakPendingFrames="
                + session.peakPendingFrames() + " peakTotalFileBytes=" + session.peakTotalFileBytes()
                + " peakMaxFileBytes=" + session.peakMaxFileBytes();
    }

    private static double ms(long nanos) {
        return nanos / 1_000_000.0;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private record LatencyStats(int count, double minMs, double avgMs, double p50Ms, double p99Ms, double maxMs) {
    }

    private record MultiOutcome(int index, double spillReadyMs, double realtimeMs, double releaseMs, double doneMs,
                                long appendedFrames, long appendedBytes, long deliveredFrames, long deliveredBytes,
                                long pendingBytes, long peakPendingBytes, long peakPendingFrames,
                                long peakMaxFileBytes, long peakTotalFileBytes, long compactions, long truncations,
                                LatencyStats realtimeLatency) {
    }
}
