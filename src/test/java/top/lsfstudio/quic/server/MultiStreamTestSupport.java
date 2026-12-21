package top.lsfstudio.quic.server;

import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.server.ServerConnection;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.FrameStreams;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Deterministic fake Kwik connection/streams shared by the QuicServerService tests.
 * The QUIC interfaces are large, so java.lang.reflect.Proxy keeps the fakes honest about
 * only implementing what the production code under test actually calls. The connection
 * also implements ServerConnection so the production server handlers can read the
 * Kwik-observed initial remote endpoint exactly as they do for a real server connection.
 */
final class MultiStreamTestSupport {
    static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    static final byte[] NONCE = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    private MultiStreamTestSupport() {
    }

    static byte[] requestBytes(StreamType type, byte[] nonce) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            FrameStreams.writeFrameAndFlush(bytes, StreamInit.request(type, nonce).toFrame(1L), LIMITS);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    static FakeStream requestStream(StreamType type, byte[] nonce, OutputStream output) {
        return new FakeStream(requestBytes(type, nonce), output, type.ordinal() * 4);
    }

    /** Decodes the single HANDSHAKE ACCEPT frame the server wrote for a stream. */
    static void assertAccept(ByteArrayOutputStream output, StreamType expectedType) {
        try {
            FrameInputStream reader = new FrameInputStream(new ByteArrayInputStream(output.toByteArray()), LIMITS);
            Frame frame = reader.readRequired();
            StreamInit init = StreamInit.decodeFromFrame(frame);
            assertEquals(StreamInit.MessageType.ACCEPT, init.messageType(), "expected ACCEPT for " + expectedType);
            assertSame(expectedType, init.streamType());
            assertArrayEquals(NONCE, init.connectionNonce());
            assertNull(reader.readFrame(), "unexpected bytes after the ACCEPT frame");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static final class FakeConnection {
        final List<Long> closeCodes = new CopyOnWriteArrayList<>();
        final List<String> closeReasons = new CopyOnWriteArrayList<>();
        final AtomicInteger hashCalls = new AtomicInteger();
        /** Optional hook invoked from hashCode() with the 1-based call number. */
        volatile IntConsumer hashCodeHook;
        volatile InetSocketAddress remoteAddress =
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 54321);
        final QuicConnection proxy;

        FakeConnection() {
            this.proxy = (QuicConnection) Proxy.newProxyInstance(
                    QuicConnection.class.getClassLoader(),
                    new Class<?>[]{QuicConnection.class, ServerConnection.class},
                    this::invoke);
        }

        private Object invoke(Object unusedProxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "close" -> {
                    if (args == null || args.length == 0) {
                        closeCodes.add(0L);
                        closeReasons.add("close()");
                    } else {
                        Object code = args[0];
                        closeCodes.add(code instanceof Number number ? number.longValue() : -1L);
                        closeReasons.add(String.valueOf(args[1]));
                    }
                    return null;
                }
                case "getInitialRemoteAddress" -> {
                    return remoteAddress;
                }
                case "getInitialClientAddress" -> {
                    InetSocketAddress address = remoteAddress;
                    return address == null ? null : address.getAddress();
                }
                case "hashCode" -> {
                    int call = hashCalls.incrementAndGet();
                    IntConsumer hook = hashCodeHook;
                    if (hook != null) {
                        hook.accept(call);
                    }
                    return System.identityHashCode(proxy);
                }
                case "equals" -> {
                    return proxy == args[0];
                }
                case "toString" -> {
                    return "FakeQuicConnection@" + Integer.toHexString(System.identityHashCode(proxy));
                }
                default -> {
                    return defaultValue(method.getReturnType());
                }
            }
        }
    }

    static final class FakeStream {
        final byte[] inputBytes;
        final OutputStream output;
        final int streamId;
        final AtomicInteger inputOpens = new AtomicInteger();
        final List<Long> resetCodes = new CopyOnWriteArrayList<>();
        final List<Long> abortReadingCodes = new CopyOnWriteArrayList<>();
        final QuicStream proxy;

        FakeStream(byte[] inputBytes, OutputStream output, int streamId) {
            this.inputBytes = Arrays.copyOf(inputBytes, inputBytes.length);
            this.output = output;
            this.streamId = streamId;
            this.proxy = (QuicStream) Proxy.newProxyInstance(
                    QuicStream.class.getClassLoader(),
                    new Class<?>[]{QuicStream.class},
                    this::invoke);
        }

        boolean aborted() {
            return !resetCodes.isEmpty() || !abortReadingCodes.isEmpty();
        }

        private Object invoke(Object unusedProxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getInputStream" -> {
                    inputOpens.incrementAndGet();
                    return new ByteArrayInputStream(inputBytes);
                }
                case "getOutputStream" -> {
                    return output;
                }
                case "resetStream" -> {
                    resetCodes.add((Long) args[0]);
                    return null;
                }
                case "abortReading" -> {
                    abortReadingCodes.add((Long) args[0]);
                    return null;
                }
                case "getStreamId" -> {
                    return streamId;
                }
                case "isUnidirectional" -> {
                    return false;
                }
                case "isClientInitiatedBidirectional" -> {
                    return true;
                }
                case "isServerInitiatedBidirectional" -> {
                    return false;
                }
                case "isBidirectional" -> {
                    return true;
                }
                case "hashCode" -> {
                    return System.identityHashCode(proxy);
                }
                case "equals" -> {
                    return proxy == args[0];
                }
                case "toString" -> {
                    return "FakeQuicStream[id=" + streamId + "]";
                }
                default -> {
                    return defaultValue(method.getReturnType());
                }
            }
        }
    }

    /** OutputStream whose write (or flush) throws IOException on the first ACCEPT frame. */
    static final class FailingOutputStream extends OutputStream {
        static final String MESSAGE = "injected ACCEPT write failure";
        final boolean failOnFlush;
        final AtomicInteger writeAttempts = new AtomicInteger();
        final AtomicInteger flushAttempts = new AtomicInteger();

        FailingOutputStream(boolean failOnFlush) {
            this.failOnFlush = failOnFlush;
        }

        @Override
        public void write(int value) throws IOException {
            writeAttempts.incrementAndGet();
            if (!failOnFlush) {
                throw new IOException(MESSAGE);
            }
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            writeAttempts.incrementAndGet();
            if (!failOnFlush) {
                throw new IOException(MESSAGE);
            }
        }

        @Override
        public void flush() throws IOException {
            flushAttempts.incrementAndGet();
            if (failOnFlush) {
                throw new IOException(MESSAGE);
            }
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == float.class) {
            return 0.0f;
        }
        if (type == double.class) {
            return 0.0d;
        }
        return null;
    }
}
