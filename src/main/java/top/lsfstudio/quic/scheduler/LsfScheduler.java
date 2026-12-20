package top.lsfstudio.quic.scheduler;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Map;

/**
 * Pure scheduling contract: returns the stream whose head frame should be sent next.
 * The caller owns the queues and must remove exactly the head frame of the returned stream.
 */
public interface LsfScheduler {
    /**
     * @param headFrameSizes size in bytes of the current head frame for each non-empty stream;
     *                       absent or non-positive entries mean the queue is empty
     * @return selected stream, or null when all queues are empty
     */
    StreamType next(Map<StreamType, Integer> headFrameSizes);

    /** Resets all deficits and round state (reconnect / whole-connection reset). */
    void reset();
}
