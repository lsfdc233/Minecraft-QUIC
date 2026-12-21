package top.lsfstudio.quic.fault;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * Repeatable loopback UDP fault-injection proxy for Phase 4F transport tests.
 *
 * <p><b>What this is:</b> a real, user-space UDP datagram proxy between a QUIC client and a
 * QUIC server on 127.0.0.1. It can add one-way delay (and bounded jitter), drop every
 * N-th datagram deterministically, drop all datagrams ("blackhole") until recovered,
 * alternate between forwarding and blocking on a fixed clock, and cap the datagram byte
 * rate with a token bucket. Faults can be changed while traffic is flowing and every
 * datagram outcome is counted.</p>
 *
 * <p><b>What this is not:</b> it is not a WAN/NAT/MTU/mobile-network emulator, not Linux
 * {@code tc netem}, and not a TCP proxy. It only introduces loss, delay, blocking and
 * byte-rate limits into loopback UDP datagrams. It does not duplicate, fragment, corrupt
 * or shape packets with queues, and it does not model NAT rebinding or MTU discovery.
 * Results from it must be described as "loopback UDP through an in-process fault proxy",
 * never as real public-network or NAT/MTU tests.</p>
 *
 * <p><b>Ordering:</b> with no delay and no jitter, datagrams in each direction are sent in
 * the order they were received. The proxy has no explicit reorder feature, but jitter adds
 * a per-datagram random delay and changing the delay while earlier datagrams are still
 * waiting can let a later datagram overtake an earlier one. Do not rely on ordering in
 * jittered or dynamically-delayed runs.</p>
 *
 * <p><b>Usage:</b> construct with the UDP port of a server bound to 127.0.0.1, then point
 * a client at {@link #port()} instead of the server port. Client-to-server datagrams go
 * through the client-facing socket to the server; server replies go back to the most
 * recent client source address. One client endpoint (one QUIC client socket) per proxy
 * instance; use separate proxies for concurrent clients.</p>
 *
 * <p>All settings are volatile and may be changed at any time. {@link #block()},
 * {@link #recover()}, {@link #setDelayMillis(long)}, {@link #setDropEveryNth(int)},
 * {@link #setIntermittent(long, long)} and {@link #setBandwidthLimit(long, int)} are
 * intentionally independent: for example a delayed packet is still delivered after its
 * delay once the proxy is blocking again (already-admitted datagrams are not recalled).</p>
 */
public final class UdpFaultProxy implements AutoCloseable {
    private static final InetAddress LOOPBACK = loopback();
    private static final int MAX_DATAGRAM = 65_535;

    private final InetSocketAddress serverAddress;
    private final DatagramSocket clientFacing;
    private final DatagramSocket serverFacing;
    private final ScheduledExecutorService delayScheduler;
    private final Thread clientToServerThread;
    private final Thread serverToClientThread;
    private final AtomicReference<InetSocketAddress> lastClient = new AtomicReference<>();

    private volatile boolean closed;

    // Fault settings (all mutable at runtime).
    private volatile long delayMillis;
    private volatile int jitterMillis;
    private volatile int dropEveryNth;
    private volatile boolean blocking;
    private volatile long intermittentPeriodNanos;
    private volatile long intermittentBlockedNanos;
    private volatile long intermittentStartNanos;
    private volatile TokenBucket clientToServerBucket;
    private volatile TokenBucket serverToClientBucket;

    private final AtomicLong lossSequenceClientToServer = new AtomicLong();
    private final AtomicLong lossSequenceServerToClient = new AtomicLong();
    private volatile Counters counters = new Counters();

    /**
     * Starts a pass-through proxy in front of a server at {@code 127.0.0.1:serverPort}.
     *
     * @param serverPort UDP port the real server is bound to on 127.0.0.1
     * @throws IOException if either local UDP socket cannot be bound
     */
    public UdpFaultProxy(int serverPort) throws IOException {
        if (serverPort < 1 || serverPort > 65535) {
            throw new IllegalArgumentException("serverPort must be in 1..65535, got " + serverPort);
        }
        this.serverAddress = new InetSocketAddress(LOOPBACK, serverPort);
        DatagramSocket front = null;
        DatagramSocket back = null;
        try {
            front = new DatagramSocket(new InetSocketAddress(LOOPBACK, 0));
            back = new DatagramSocket(new InetSocketAddress(LOOPBACK, 0));
            enlargeReceiveBuffer(front);
            enlargeReceiveBuffer(back);
        } catch (IOException | RuntimeException e) {
            if (front != null) {
                front.close();
            }
            if (back != null) {
                back.close();
            }
            throw e;
        }
        this.clientFacing = front;
        this.serverFacing = back;
        this.delayScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "udp-fault-proxy-delay");
            thread.setDaemon(true);
            return thread;
        });
        this.clientToServerThread = new Thread(() -> receiveLoop(clientFacing, true), "udp-fault-proxy-c2s");
        this.serverToClientThread = new Thread(() -> receiveLoop(serverFacing, false), "udp-fault-proxy-s2c");
        this.clientToServerThread.setDaemon(true);
        this.serverToClientThread.setDaemon(true);
        this.clientToServerThread.start();
        this.serverToClientThread.start();
    }

    private static InetAddress loopback() {
        try {
            return InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void enlargeReceiveBuffer(DatagramSocket socket) {
        try {
            socket.setReceiveBufferSize(1 << 20);
            socket.setSendBufferSize(1 << 20);
        } catch (SocketException ignored) {
            // Best effort only; the OS default is still sufficient for the tests.
        }
    }

    /** The loopback UDP port a client should dial instead of the server port. */
    public int port() {
        return clientFacing.getLocalPort();
    }

    /** Client-facing local address ({@code 127.0.0.1:port()}). */
    public InetSocketAddress localAddress() {
        return new InetSocketAddress(LOOPBACK, port());
    }

    /** Server loopback UDP port this proxy forwards to. */
    public int serverPort() {
        return serverAddress.getPort();
    }

    // ------------------------------------------------------------------ faults

    /** Adds the same one-way delay to every subsequently admitted datagram in both directions. */
    public UdpFaultProxy setDelayMillis(long delayMillis) {
        if (delayMillis < 0) {
            throw new IllegalArgumentException("delayMillis must be >= 0");
        }
        this.delayMillis = delayMillis;
        return this;
    }

    /** Adds a pseudo-random 0..jitterMillis extra delay to each admitted datagram. */
    public UdpFaultProxy setJitterMillis(int jitterMillis) {
        if (jitterMillis < 0) {
            throw new IllegalArgumentException("jitterMillis must be >= 0");
        }
        this.jitterMillis = jitterMillis;
        return this;
    }

    /**
     * Drops every N-th datagram in each direction (separate counters per direction);
     * {@code 0} disables deterministic loss. Setting a new value restarts both sequences.
     */
    public UdpFaultProxy setDropEveryNth(int n) {
        if (n < 0) {
            throw new IllegalArgumentException("dropEveryNth must be >= 0");
        }
        this.dropEveryNth = n;
        lossSequenceClientToServer.set(0);
        lossSequenceServerToClient.set(0);
        return this;
    }

    /** Drops all datagrams from now on (full UDP blackhole) until {@link #recover()}. */
    public UdpFaultProxy block() {
        this.blocking = true;
        return this;
    }

    /** Stops {@link #block()} so newly arriving datagrams are forwarded again. */
    public UdpFaultProxy recover() {
        this.blocking = false;
        return this;
    }

    /** Whether the explicit {@link #block()} switch is currently on. */
    public boolean isBlocking() {
        return blocking;
    }

    /**
     * Alternates open/blocked windows: starting now, each {@code periodMillis} window is
     * blocked for its first {@code blockedMillis} and open for the rest. Pass zeros (or
     * call {@link #clearIntermittent()}) to disable. Already-admitted delayed datagrams
     * are not recalled.
     */
    public UdpFaultProxy setIntermittent(long periodMillis, long blockedMillis) {
        if (periodMillis < 0 || blockedMillis < 0 || blockedMillis > periodMillis) {
            throw new IllegalArgumentException("require 0 <= blockedMillis <= periodMillis");
        }
        if (periodMillis == 0) {
            return clearIntermittent();
        }
        this.intermittentPeriodNanos = TimeUnit.MILLISECONDS.toNanos(periodMillis);
        this.intermittentBlockedNanos = TimeUnit.MILLISECONDS.toNanos(blockedMillis);
        this.intermittentStartNanos = System.nanoTime();
        return this;
    }

    /** Disables automatic intermittent blocking. */
    public UdpFaultProxy clearIntermittent() {
        this.intermittentPeriodNanos = 0L;
        this.intermittentBlockedNanos = 0L;
        this.intermittentStartNanos = 0L;
        return this;
    }

    /**
     * Caps each direction with a token bucket. Datagrams are admitted only when enough
     * tokens are available; otherwise they are dropped (no shaping queue), so this models
     * a lossy byte-rate cap rather than a tc-style traffic shaper. {@code bytesPerSecond <= 0}
     * disables the cap. Tokens refill continuously with a burst of {@code burstBytes}.
     */
    public UdpFaultProxy setBandwidthLimit(long bytesPerSecond, int burstBytes) {
        if (bytesPerSecond <= 0) {
            clientToServerBucket = null;
            serverToClientBucket = null;
            return this;
        }
        if (burstBytes < 1) {
            throw new IllegalArgumentException("burstBytes must be >= 1 when a bandwidth limit is set");
        }
        clientToServerBucket = new TokenBucket(bytesPerSecond, burstBytes);
        serverToClientBucket = new TokenBucket(bytesPerSecond, burstBytes);
        return this;
    }

    /** Whether a datagram would currently be blocked by explicit or intermittent blocking. */
    public boolean isBlockingNow() {
        if (blocking) {
            return true;
        }
        long period = intermittentPeriodNanos;
        if (period <= 0L) {
            return false;
        }
        long phase = Math.floorMod(System.nanoTime() - intermittentStartNanos, period);
        return phase < intermittentBlockedNanos;
    }

    // ------------------------------------------------------------------ counters

    /** Immutable snapshot of all datagram counters. */
    public record Stats(
            long clientDatagramsReceived,
            long clientDatagramsForwarded,
            long clientDatagramsDropped,
            long serverDatagramsReceived,
            long serverDatagramsForwarded,
            long serverDatagramsDropped,
            long delayedDatagrams,
            long blockedDrops,
            long lossDrops,
            long throttleDrops,
            long bytesForwarded,
            long sendFailures
    ) {
        public long totalReceived() {
            return clientDatagramsReceived + serverDatagramsReceived;
        }

        public long totalForwarded() {
            return clientDatagramsForwarded + serverDatagramsForwarded;
        }

        public long totalDropped() {
            return clientDatagramsDropped + serverDatagramsDropped;
        }
    }

    public Stats stats() {
        Counters snapshot = counters;
        return new Stats(
                snapshot.clientDatagramsReceived.sum(),
                snapshot.clientDatagramsForwarded.sum(),
                snapshot.clientDatagramsDropped.sum(),
                snapshot.serverDatagramsReceived.sum(),
                snapshot.serverDatagramsForwarded.sum(),
                snapshot.serverDatagramsDropped.sum(),
                snapshot.delayedDatagrams.sum(),
                snapshot.blockedDrops.sum(),
                snapshot.lossDrops.sum(),
                snapshot.throttleDrops.sum(),
                snapshot.bytesForwarded.sum(),
                snapshot.sendFailures.sum()
        );
    }

    /** Resets all counters (does not change any fault setting). */
    public void resetStats() {
        counters = new Counters();
    }

    // ------------------------------------------------------------------ internals

    private void receiveLoop(DatagramSocket receiveSocket, boolean fromClient) {
        byte[] buffer = new byte[MAX_DATAGRAM];
        while (!closed) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                receiveSocket.receive(packet);
            } catch (IOException e) {
                if (closed || receiveSocket.isClosed()) {
                    break;
                }
                continue;
            }
            byte[] datagram = Arrays.copyOfRange(packet.getData(), packet.getOffset(),
                    packet.getOffset() + packet.getLength());
            InetSocketAddress source = (InetSocketAddress) packet.getSocketAddress();
            try {
                onDatagram(fromClient, datagram, source);
            } catch (RuntimeException ignored) {
                // A proxy must never die on a malformed peer address or closed socket race.
            }
        }
    }

    private void onDatagram(boolean fromClient, byte[] datagram, InetSocketAddress source) {
        Counters c = counters;
        if (fromClient) {
            c.clientDatagramsReceived.increment();
            lastClient.set(new InetSocketAddress(source.getAddress(), source.getPort()));
        } else {
            c.serverDatagramsReceived.increment();
        }
        if (closed) {
            return;
        }
        if (isBlockingNow()) {
            c.blockedDrops.increment();
            drop(fromClient, c);
            return;
        }
        int everyNth = dropEveryNth;
        if (everyNth > 0) {
            AtomicLong sequence = fromClient ? lossSequenceClientToServer : lossSequenceServerToClient;
            long position = sequence.incrementAndGet();
            if (position % everyNth == 0) {
                c.lossDrops.increment();
                drop(fromClient, c);
                return;
            }
        }
        TokenBucket bucket = fromClient ? clientToServerBucket : serverToClientBucket;
        if (bucket != null && !bucket.tryConsume(datagram.length)) {
            c.throttleDrops.increment();
            drop(fromClient, c);
            return;
        }

        final InetSocketAddress destination;
        final DatagramSocket sendSocket;
        if (fromClient) {
            destination = serverAddress;
            sendSocket = serverFacing;
        } else {
            InetSocketAddress client = lastClient.get();
            if (client == null) {
                c.blockedDrops.increment();
                drop(false, c);
                return;
            }
            destination = client;
            sendSocket = clientFacing;
        }

        int jitter = jitterMillis;
        long wait = delayMillis + (jitter > 0 ? ThreadLocalRandom.current().nextInt(jitter + 1) : 0);
        if (fromClient) {
            c.clientDatagramsForwarded.increment();
        } else {
            c.serverDatagramsForwarded.increment();
        }
        c.bytesForwarded.add(datagram.length);
        if (wait <= 0) {
            send(sendSocket, datagram, destination, c);
        } else {
            c.delayedDatagrams.increment();
            try {
                delayScheduler.schedule(() -> send(sendSocket, datagram, destination, c), wait, TimeUnit.MILLISECONDS);
            } catch (RuntimeException rejected) {
                c.sendFailures.increment();
            }
        }
    }

    private static void drop(boolean fromClient, Counters c) {
        if (fromClient) {
            c.clientDatagramsDropped.increment();
        } else {
            c.serverDatagramsDropped.increment();
        }
    }

    private void send(DatagramSocket socket, byte[] datagram, InetSocketAddress destination, Counters c) {
        if (closed || socket.isClosed()) {
            c.sendFailures.increment();
            return;
        }
        try {
            socket.send(new DatagramPacket(datagram, datagram.length, destination));
        } catch (IOException | RuntimeException e) {
            c.sendFailures.increment();
        }
    }

    /** Stops the proxy, releases both UDP sockets and joins the receiver threads. Idempotent. */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        clientFacing.close();
        serverFacing.close();
        delayScheduler.shutdownNow();
        joinQuietly(clientToServerThread);
        joinQuietly(serverToClientThread);
    }

    private void joinQuietly(Thread thread) {
        if (thread == Thread.currentThread()) {
            return;
        }
        try {
            thread.join(2000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class Counters {
        final LongAdder clientDatagramsReceived = new LongAdder();
        final LongAdder clientDatagramsForwarded = new LongAdder();
        final LongAdder clientDatagramsDropped = new LongAdder();
        final LongAdder serverDatagramsReceived = new LongAdder();
        final LongAdder serverDatagramsForwarded = new LongAdder();
        final LongAdder serverDatagramsDropped = new LongAdder();
        final LongAdder delayedDatagrams = new LongAdder();
        final LongAdder blockedDrops = new LongAdder();
        final LongAdder lossDrops = new LongAdder();
        final LongAdder throttleDrops = new LongAdder();
        final LongAdder bytesForwarded = new LongAdder();
        final LongAdder sendFailures = new LongAdder();
    }

    private static final class TokenBucket {
        private final long bytesPerSecond;
        private final int burstBytes;
        private double tokens;
        private long lastRefillNanos;

        TokenBucket(long bytesPerSecond, int burstBytes) {
            this.bytesPerSecond = Objects.requireNonNull(bytesPerSecond, "bytesPerSecond");
            this.burstBytes = burstBytes;
            this.tokens = burstBytes;
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized boolean tryConsume(int bytes) {
            long now = System.nanoTime();
            long elapsed = now - lastRefillNanos;
            if (elapsed > 0) {
                tokens = Math.min(burstBytes, tokens + (elapsed / 1_000_000_000.0) * bytesPerSecond);
                lastRefillNanos = now;
            }
            if (tokens >= bytes) {
                tokens -= bytes;
                return true;
            }
            return false;
        }
    }
}
