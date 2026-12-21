package top.lsfstudio.quic.backpressure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure-Java tests for the bounded per-stream spill files used by the Phase 4 P1 valve. */
class LsfStreamSpillTest {

    @Test
    void appendPeekPollPreserveFifoAndEnforceBothQuotas(@TempDir Path tempDir) throws Exception {
        long recordSize = LsfStreamSpill.recordSize(8);
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(tempDir, recordSize * 2, recordSize * 3);
        byte[] a = {1, 2, 3, 4, 5, 6, 7, 8};
        byte[] b = {9, 8, 7, 6, 5, 4, 3, 2};
        Path sessionDir;
        try (LsfStreamSpill spill = LsfStreamSpill.open(policy, 64)) {
            sessionDir = spill.sessionDirectory();
            assertTrue(Files.isDirectory(sessionDir));
            assertEquals(LsfStreamSpill.AppendResult.APPENDED, spill.tryAppend(StreamType.BULK, a, 100L));
            assertEquals(LsfStreamSpill.AppendResult.APPENDED, spill.tryAppend(StreamType.BULK, b, 200L));
            assertEquals(LsfStreamSpill.AppendResult.PER_STREAM_QUOTA, spill.tryAppend(StreamType.BULK, a, 300L));
            assertEquals(LsfStreamSpill.AppendResult.APPENDED, spill.tryAppend(StreamType.REALTIME, b, 400L));
            assertEquals(LsfStreamSpill.AppendResult.TOTAL_QUOTA, spill.tryAppend(StreamType.ENTITY, a, 500L));
            assertTrue(spill.hasPending(StreamType.BULK));
            assertEquals(recordSize * 2, spill.pendingBytes(StreamType.BULK));
            assertEquals(recordSize * 3, spill.totalPendingBytes());
            assertEquals(8, spill.peekNextWireLength(StreamType.BULK));

            LsfStreamSpill.Record first = spill.poll(StreamType.BULK);
            assertArrayEquals(a, first.wireBytes());
            assertEquals(100L, first.enqueueNanos());
            assertEquals(recordSize, spill.pendingBytes(StreamType.BULK));
            assertEquals(recordSize * 2, spill.totalPendingBytes());
            // Polling the oldest record frees exactly one record of total quota.
            assertEquals(LsfStreamSpill.AppendResult.APPENDED, spill.tryAppend(StreamType.ENTITY, a, 600L));

            LsfStreamSpill.Record second = spill.poll(StreamType.BULK);
            assertArrayEquals(b, second.wireBytes());
            assertEquals(200L, second.enqueueNanos());
            assertFalse(spill.hasPending(StreamType.BULK));
            assertEquals(-1, spill.peekNextWireLength(StreamType.BULK));
            assertNull(spill.poll(StreamType.BULK));

            LsfStreamSpill.Record realtime = spill.poll(StreamType.REALTIME);
            assertArrayEquals(b, realtime.wireBytes());
            assertEquals(400L, realtime.enqueueNanos());
            LsfStreamSpill.Record entity = spill.poll(StreamType.ENTITY);
            assertArrayEquals(a, entity.wireBytes());
            assertEquals(600L, entity.enqueueNanos());
            assertNull(spill.poll(StreamType.ENTITY));
            assertEquals(0L, spill.totalPendingBytes());
            assertEquals(4L, spill.appendedFrames());
            assertEquals(4L, spill.deliveredFrames());
            assertEquals(recordSize * 4, spill.appendedBytes());
            assertEquals(recordSize * 4, spill.deliveredBytes());
        }
        assertFalse(Files.exists(sessionDir), "close must remove the session spill directory");
    }

    @Test
    void closeDeletesFilesAndRejectsFurtherAppendOrPoll(@TempDir Path tempDir) throws Exception {
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(tempDir, 1024, 2048);
        LsfStreamSpill spill = LsfStreamSpill.open(policy, 64);
        Path sessionDir = spill.sessionDirectory();
        assertTrue(sessionDir.startsWith(tempDir));
        assertEquals(LsfStreamSpill.AppendResult.APPENDED,
                spill.tryAppend(StreamType.BULK, new byte[]{1, 2, 3}, 42L));
        try (var entries = Files.list(sessionDir)) {
            assertEquals(1L, entries.count(), "one lane file must exist after the first append");
        }
        spill.close();
        assertFalse(Files.exists(sessionDir), "close must delete lane files and the session directory");
        spill.close(); // idempotent
        assertThrows(IOException.class, () -> spill.tryAppend(StreamType.BULK, new byte[]{1}, 1L));
        assertThrows(IOException.class, () -> spill.poll(StreamType.BULK));
    }

    @Test
    void truncatedRecordHeaderFailsClosed(@TempDir Path tempDir) throws Exception {
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(tempDir, 1024, 2048);
        try (LsfStreamSpill spill = LsfStreamSpill.open(policy, 64)) {
            assertEquals(LsfStreamSpill.AppendResult.APPENDED,
                    spill.tryAppend(StreamType.BULK, new byte[8], 1L));
            Path laneFile;
            try (var entries = Files.list(spill.sessionDirectory())) {
                laneFile = entries.findFirst().orElseThrow();
            }
            try (RandomAccessFile corrupted = new RandomAccessFile(laneFile.toFile(), "rw")) {
                corrupted.setLength(4);
            }
            assertThrows(IOException.class, () -> spill.peekNextWireLength(StreamType.BULK));
            assertThrows(IOException.class, () -> spill.poll(StreamType.BULK));
        }
    }

    @Test
    void policyAndWireLengthValidation(@TempDir Path tempDir) throws Exception {
        assertFalse(LsfSpillPolicy.disabled().enabled());
        assertThrows(IllegalArgumentException.class, () -> LsfSpillPolicy.enabled(tempDir, 10, 5));
        assertThrows(IllegalArgumentException.class, () -> LsfSpillPolicy.enabled(tempDir, 0, 5));
        assertThrows(IllegalArgumentException.class, () -> LsfSpillPolicy.enabled(Path.of("   "), 1024, 2048));
        assertThrows(IllegalArgumentException.class,
                () -> LsfStreamSpill.open(LsfSpillPolicy.disabled(), 8));
        try (LsfStreamSpill spill = LsfStreamSpill.open(LsfSpillPolicy.enabled(tempDir, 1024, 2048), 8)) {
            assertThrows(IllegalArgumentException.class,
                    () -> spill.tryAppend(StreamType.BULK, new byte[9], 1L));
            assertThrows(IllegalArgumentException.class,
                    () -> spill.tryAppend(StreamType.BULK, new byte[0], 1L));
            assertEquals(20L, LsfStreamSpill.recordSize(8));
        }
    }

    @Test
    void closeReportsDeleteFailureAndRetrySucceedsAfterExternalHandleRelease(@TempDir Path tempDir) throws Exception {
        LsfStreamSpill spill = LsfStreamSpill.open(LsfSpillPolicy.enabled(tempDir, 1024, 2048), 64);
        try {
            assertEquals(LsfStreamSpill.AppendResult.APPENDED, spill.tryAppend(StreamType.BULK, new byte[8], 1L));
            Path laneFile;
            try (var entries = Files.list(spill.sessionDirectory())) {
                laneFile = entries.findFirst().orElseThrow();
            }
            try (var blocker = java.nio.channels.FileChannel.open(laneFile, java.nio.file.StandardOpenOption.READ)) {
                spill.close();
                if (Files.exists(laneFile)) {
                    // Windows holds the file until the external handle is closed; the delete must be
                    // reported instead of silently claimed complete, and close() must not throw.
                    assertTrue(spill.cleanupFailures() > 0);
                    assertFalse(spill.cleanupComplete());
                } else {
                    // Filesystems that allow deleting an open file: complete on the first attempt.
                    assertTrue(spill.cleanupComplete());
                }
            }
            if (!spill.cleanupComplete()) {
                spill.close();
                assertTrue(spill.cleanupComplete(), "retry after releasing the handle must finish cleanup");
                assertFalse(Files.exists(laneFile));
                assertFalse(Files.exists(spill.sessionDirectory()));
            }
        } finally {
            spill.close();
        }
    }

    @Test
    void drainedLaneTruncatesFileSoChurnDoesNotGrowUnbounded(@TempDir Path tempDir) throws Exception {
        try (LsfStreamSpill spill = LsfStreamSpill.open(LsfSpillPolicy.enabled(tempDir, 1024, 2048), 64)) {
            byte[] wire = new byte[64];
            for (int i = 0; i < 2000; i++) {
                assertEquals(LsfStreamSpill.AppendResult.APPENDED, spill.tryAppend(StreamType.BULK, wire, i));
                assertTrue(spill.poll(StreamType.BULK) != null);
            }
            assertEquals(0L, spill.totalPendingBytes());
            try (var files = Files.list(spill.sessionDirectory())) {
                long spillFiles = 0;
                long maxLength = 0;
                for (Path path : files.toList()) {
                    if (path.getFileName().toString().endsWith(".spill")) {
                        spillFiles++;
                        maxLength = Math.max(maxLength, Files.size(path));
                    }
                }
                assertTrue(spillFiles > 0);
                assertTrue(maxLength <= LsfStreamSpill.recordSize(64),
                        "drained spill file must be truncated; maxLength=" + maxLength);
            }
        }
    }

    @Test
    void partialDrainChurnCompactsFilesToStayWithinPerStreamAndTotalQuota(@TempDir Path tempDir) throws Exception {
        long recordSize = LsfStreamSpill.recordSize(64);
        long perStreamQuota = recordSize * 8;
        long totalQuota = recordSize * 10;
        try (LsfStreamSpill spill = LsfStreamSpill.open(
                LsfSpillPolicy.enabled(tempDir, perStreamQuota, totalQuota), 64)) {
            int bulkProduced = 0;
            int realtimeProduced = 100;
            for (int i = 0; i < 7; i++) {
                assertEquals(LsfStreamSpill.AppendResult.APPENDED,
                        spill.tryAppend(StreamType.BULK, markerWire(bulkProduced++), i));
            }
            for (int i = 0; i < 3; i++) {
                assertEquals(LsfStreamSpill.AppendResult.APPENDED,
                        spill.tryAppend(StreamType.REALTIME, markerWire(realtimeProduced++), i));
            }
            assertEquals(totalQuota, spill.totalPendingBytes());
            assertTrue(spill.totalFileBytes() <= totalQuota);
            int bulkConsumed = 0;
            int realtimeConsumed = 100;
            for (int round = 0; round < 1500; round++) {
                LsfStreamSpill.Record bulk = spill.poll(StreamType.BULK);
                assertArrayEquals(markerWire(bulkConsumed++), bulk.wireBytes(),
                        "BULK FIFO mismatch after partial drain at round " + round);
                assertEquals(LsfStreamSpill.AppendResult.APPENDED,
                        spill.tryAppend(StreamType.BULK, markerWire(bulkProduced++), bulkProduced));
                LsfStreamSpill.Record realtime = spill.poll(StreamType.REALTIME);
                assertArrayEquals(markerWire(realtimeConsumed++), realtime.wireBytes(),
                        "REALTIME FIFO mismatch after partial drain at round " + round);
                assertEquals(LsfStreamSpill.AppendResult.APPENDED,
                        spill.tryAppend(StreamType.REALTIME, markerWire(realtimeProduced++), realtimeProduced));
                assertTrue(spill.pendingBytes(StreamType.BULK) <= perStreamQuota);
                assertTrue(spill.pendingBytes(StreamType.REALTIME) <= perStreamQuota);
                assertTrue(spill.totalPendingBytes() <= totalQuota);
                assertTrue(spill.totalFileBytes() <= totalQuota,
                        "total spill file bytes exceeded quota at round " + round);
                assertTrue(spill.maxFileBytes() <= perStreamQuota,
                        "lane spill file exceeded quota at round " + round);
                if (round % 100 == 0) {
                    long actualFiles = 0L;
                    long actualTotal = 0L;
                    long actualMax = 0L;
                    try (var files = Files.list(spill.sessionDirectory())) {
                        for (Path path : files.toList()) {
                            if (path.getFileName().toString().endsWith(".spill")) {
                                long size = Files.size(path);
                                actualFiles++;
                                actualTotal += size;
                                actualMax = Math.max(actualMax, size);
                            }
                        }
                    }
                    assertEquals(2L, actualFiles, "both churning spill lanes should have files");
                    assertTrue(actualMax <= perStreamQuota,
                            "on-disk lane size exceeded quota at round " + round + ": " + actualMax);
                    assertTrue(actualTotal <= totalQuota,
                            "on-disk total spill size exceeded quota at round " + round + ": " + actualTotal);
                }
            }
            // Both lanes kept pending records throughout: this is the case the drain-only
            // truncate path did not cover (consumed prefixes must be compacted too).
            assertTrue(spill.pendingBytes(StreamType.BULK) > 0L);
            assertTrue(spill.pendingBytes(StreamType.REALTIME) > 0L);
            assertTrue(spill.stats().compactions() > 0L, "partial-drain churn must compact at least one lane file");
            assertTrue(spill.appendedBytes() > totalQuota,
                    "cumulative churn bytes must exceed quota; this is what proves file recycling");
        }
    }

    private static byte[] markerWire(int marker) {
        byte[] wire = new byte[64];
        wire[0] = (byte) marker;
        wire[1] = (byte) (marker >>> 8);
        return wire;
    }
}