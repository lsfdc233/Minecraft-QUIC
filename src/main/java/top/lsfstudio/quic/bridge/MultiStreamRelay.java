package top.lsfstudio.quic.bridge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameFormatException;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.FrameStreams;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 2D frame-aware pump between ONE loopback Minecraft TCP socket and the five
 * logical QUIC streams of one session/group. The local socket still carries the
 * ordinary concatenated LSF Frame v2 byte stream produced/consumed by the Minecraft
 * pipeline adapters. Each QUIC stream keeps its own ordered byte stream; inbound frames
 * are written to the local socket atomically under one lock.
 */
public final class MultiStreamRelay {
    private static final Logger LOGGER = LoggerFactory.getLogger("lsf_quic");
    private static final long RELAY_ERROR = 0x50L;

    private MultiStreamRelay() {
    }

    /**
     * @param local          loopback Minecraft TCP socket
     * @param remoteReaders  one FrameInputStream per StreamType (may contain handshake read-ahead)
     * @param remoteOutputs  one QUIC OutputStream per StreamType
     * @param limits         ProtocolLimits for encoding forwarded frames
     * @param remoteAbort    closes the QUIC connection/group to unblock readers; must be idempotent
     * @return true when a relay error closed the session (not a clean local EOF/disconnect)
     */
    public static boolean pump(Socket local,
                               Map<StreamType, FrameInputStream> remoteReaders,
                               Map<StreamType, OutputStream> remoteOutputs,
                               ProtocolLimits limits,
                               Runnable remoteAbort,
                               String threadName) {
        Objects.requireNonNull(local, "local");
        Objects.requireNonNull(remoteReaders, "remoteReaders");
        Objects.requireNonNull(remoteOutputs, "remoteOutputs");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(threadName, "threadName");
        EnumMap<StreamType, FrameInputStream> readers = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, OutputStream> outputs = new EnumMap<>(StreamType.class);
        for (StreamType type : StreamType.values()) {
            readers.put(type, Objects.requireNonNull(remoteReaders.get(type), "reader for " + type));
            outputs.put(type, Objects.requireNonNull(remoteOutputs.get(type), "output for " + type));
        }
        Runnable abort = remoteAbort == null ? () -> { } : remoteAbort;
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicBoolean localEof = new AtomicBoolean(false);
        CountDownLatch finished = new CountDownLatch(1 + StreamType.values().length);
        OutputStream localOut;
        try {
            localOut = local.getOutputStream();
        } catch (IOException e) {
            LOGGER.warn("LSF QUIC multi-stream relay {} could not open the local socket output: {}", threadName, e.toString());
            closeQuietly(local);
            runQuietly(abort);
            return true;
        }
        Runnable fail = () -> {
            if (failed.compareAndSet(false, true)) {
                closeQuietly(local);
                runQuietly(abort);
            }
        };

        Thread upload = Thread.ofPlatform().daemon().name(threadName + "-upload").unstarted(() -> {
            try {
                FrameInputStream localIn = new FrameInputStream(local.getInputStream(), limits);
                while (true) {
                    Frame frame = localIn.readFrame();
                    if (frame == null) {
                        break;
                    }
                    if (frame.frameType() != FrameType.MINECRAFT_PACKET) {
                        throw new IOException("Multi-stream relay only forwards MINECRAFT_PACKET frames, got "
                                + frame.frameType());
                    }
                    OutputStream target = outputs.get(frame.streamType());
                    FrameStreams.writeFrame(target, frame, limits);
                    target.flush();
                }
                localEof.set(true);
                // Local side finished: half-close every logical stream output (FIN), leaving
                // the remote-to-local readers alive until the peer closes its side.
                for (OutputStream target : outputs.values()) {
                    try {
                        target.close();
                    } catch (IOException ignored) {
                        // The peer/connection may already be closed; this is a cleanup path.
                    }
                }
            } catch (Throwable t) {
                LOGGER.warn("LSF QUIC multi-stream relay {} upload failed: {}", threadName, t.toString(), t);
                fail.run();
            } finally {
                finished.countDown();
            }
        });

        Thread[] downloads = new Thread[StreamType.values().length];
        for (StreamType type : StreamType.values()) {
            FrameInputStream reader = readers.get(type);
            Thread download = Thread.ofPlatform().daemon().name(threadName + "-" + type.name().toLowerCase())
                    .unstarted(() -> {
                        try {
                            while (true) {
                                Frame frame = reader.readFrame();
                                if (frame == null) {
                                    // A local upload EOF (user disconnect/teardown) is the only clean
                                    // half-close path: upload first sets localEof and FINs all remote
                                    // outputs. Before that normal local close, ANY single remote stream
                                    // EOF/early FIN means a required logical stream is gone; per
                                    // docs/protocol/stream-routing.md §3.3 the whole Minecraft session
                                    // must close instead of silently continuing with four streams.
                                    if (localEof.get()) {
                                        return;
                                    }
                                    throw new IOException("Peer closed its " + type
                                            + " stream before the local session teardown");
                                }
                                if (frame.frameType() != FrameType.MINECRAFT_PACKET) {
                                    throw new IOException("Peer sent non-MINECRAFT_PACKET on " + type + ": "
                                            + frame.frameType());
                                }
                                if (frame.streamType() != type) {
                                    throw new IOException("Frame streamType " + frame.streamType()
                                            + " arrived on the logical stream bound to " + type);
                                }
                                byte[] wire;
                                try {
                                    wire = FrameCodec.encode(frame, limits);
                                } catch (FrameFormatException e) {
                                    throw new IOException("Cannot re-encode inbound frame: " + e.getMessage(), e);
                                }
                                synchronized (localOut) {
                                    localOut.write(wire);
                                    localOut.flush();
                                }
                            }
                        } catch (Throwable t) {
                            LOGGER.warn("LSF QUIC multi-stream relay {} download stream {} failed: {}", threadName, type, t.toString(), t);
                            fail.run();
                        } finally {
                            finished.countDown();
                        }
                    });
            downloads[type.ordinal()] = download;
        }

        try {
            upload.start();
            for (Thread download : downloads) {
                download.start();
            }
            finished.await();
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