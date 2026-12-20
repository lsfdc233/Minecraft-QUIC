package top.lsfstudio.quic.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bidirectional byte pump between a local Minecraft TCP socket and a QUIC stream
 * (or a fallback remote TCP socket).  The implementation preserves TCP half-close
 * semantics: EOF on one direction propagates a FIN to the peer, while the other
 * direction can keep flowing.  It deliberately does not use a thread pool so one
 * stuck bridge can never starve unrelated connections.
 */
public final class StreamRelay {
    private static final int BUFFER_SIZE = 16 * 1024;

    private StreamRelay() {
    }

    /**
     * Pumps bytes until both directions reach EOF or either side fails.
     *
     * @param local          accepted/outbound loopback TCP socket used by Minecraft
     * @param remoteIn       bytes coming from QUIC stream input or fallback remote socket
     * @param remoteOut      QUIC stream output or fallback remote socket output
     * @param remoteHalfClose called when local input reached EOF; must half-close remoteOut (FIN) without closing remoteIn
     * @param remoteAbort    called on failure to unblock remoteIn; must be idempotent
     * @param threadName     diagnostic thread-name prefix
     * @return true when either direction failed (not a clean EOF)
     */
    public static boolean pump(
            Socket local,
            InputStream remoteIn,
            OutputStream remoteOut,
            Runnable remoteHalfClose,
            Runnable remoteAbort,
            String threadName
    ) {
        AtomicBoolean failed = new AtomicBoolean(false);
        CountDownLatch finished = new CountDownLatch(2);

        Runnable fail = () -> {
            if (failed.compareAndSet(false, true)) {
                closeQuietly(local);
                runQuietly(remoteAbort);
            }
        };

        Thread upstream = Thread.ofPlatform()
                .daemon()
                .name(threadName + "-c2s")
                .unstarted(() -> {
                    try {
                        copy(local.getInputStream(), remoteOut);
                        remoteOut.flush();
                        runQuietly(remoteHalfClose);
                    } catch (Throwable t) {
                        fail.run();
                    } finally {
                        finished.countDown();
                    }
                });
        Thread downstream = Thread.ofPlatform()
                .daemon()
                .name(threadName + "-s2c")
                .unstarted(() -> {
                    try {
                        copy(remoteIn, local.getOutputStream());
                        local.getOutputStream().flush();
                        try {
                            local.shutdownOutput();
                        } catch (IOException ignored) {
                            // The peer may already have closed; this direction is finished regardless.
                        }
                    } catch (Throwable t) {
                        fail.run();
                    } finally {
                        finished.countDown();
                    }
                });

        upstream.start();
        downstream.start();
        try {
            finished.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail.run();
        }
        return failed.get();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (read > 0) {
                out.write(buffer, 0, read);
            }
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Throwable ignored) {
        }
    }

    private static void runQuietly(Runnable action) {
        try {
            action.run();
        } catch (Throwable ignored) {
        }
    }
}
