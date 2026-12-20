# Kwik 0.12.5 原始 QUIC 流 API 调研

> 调研对象：`tech.kwik:kwik:0.12.5`（原始 QUIC 双向流，不是 HTTP/3）。
> 验证环境：Windows / JDK 21.0.11（`D:\lsfdc\IDE\jdk-21`），2026-12-20。
> 结论：Kwik 0.12.5 可以直接承载 Minecraft 侧需要的多条长生命周期双向 QUIC 流；API 是阻塞式 `InputStream/OutputStream`，没有 HTTP/3、没有消息分帧、没有自动重连，线程切换和背压必须由调用方处理。

## 0. 先看结论与最关键的坑

1. **服务端接受连接**不是“accept 返回连接”，而是在 ALPN 工厂的 `ApplicationProtocolConnectionFactory.createConnection(String protocol, QuicConnection connection)` 中拿到 `QuicConnection`。
2. **服务端接受双向流**要返回一个 `ApplicationProtocolConnection` 并覆写 `acceptPeerInitiatedStream(QuicStream)`；引擎在首个 STREAM 帧到达时调用它。它不是函数式接口，**不能写成 lambda**。
3. 回调运行在该连接专用的 **单线程 callback executor**（实测线程名 `callbacks-<id>-1`）；阻塞读/写必须转交自有线程池，否则会卡住同连接后续的流回调和 `disconnected` 事件。
4. **服务端 `ServerConnector.builder()` 必须调用 `withLogger(...)`**：0.12.5 的 Builder 的 `log` 字段默认为 `null`，不设置会在 `build()` 时抛 `NullPointerException`（已实测）。
5. 一旦调用 `withConfiguration(custom)`，`ServerConnector` 内置默认配置（max bidi=100 等）会被整体替换；自定义 `ServerConnectionConfig` 的开放流数默认是 **0**，必须显式设置。
6. `ApplicationProtocolSettings.maxTotalPeerInitiatedBidirectionalStreams()` 会覆盖 `ServerConnectionConfig` 里设置的总流数（`merge` 只从协议设置取 total），总流数限制必须在工厂里覆写。
7. 自定义 `X509TrustManager` 只替代证书链验证；**主机名校验仍然开启**。agent15 的 `DefaultHostnameVerifier` 只认 DNS SAN / CN，不认 IP SAN。用 IP 直连自签证书会得到 `CertificateUnknownAlert: servername does not match`，需要 DNS SAN 匹配或在明确理解风险后调用 `noServerHostnameVerification()`。
8. agent15 调用 `checkServerTrusted` 时固定传入 `authType = "RSA"`，即使证书是 ECDSA 也如此；指纹固定逻辑不要依赖 `authType`。
9. `ServerConnector.builder().withPort(0)` 会抛 `IllegalStateException("port number not set")`。要临时端口需自己 `new DatagramSocket(0)` 并 `withSocket`。
10. `QuicStream` 没有 `close()`。`output.close()` 只发该方向的 FIN；`input.close()` 等于 `abortReading(0)`（发送 STOP_SENDING），不是优雅读完。正常收尾是：读完到 `-1`、关闭输出 FIN。
11. `QuicConnection` 上没有 `isConnected()`，只有客户端接口 `QuicClientConnection` 有；服务端工厂只拿得到 `QuicConnection`。
12. 0.12.5 的通用流发送缓冲区固定约 **50 KiB**（`SendBuffer.DEFAULT_MAX_BUFFER_SIZE = 50 * 1024`），没有公开的调大接口；写会真实阻塞。接收窗口由服务端 `ServerConnectionConfig` 的 stream/connection buffer 和客户端的 receive buffer 设置决定。

---

## 1. 调研证据与验证方法

所有源码都真实解包、编译、反编译签名并做了本机端到端回环，不是凭记忆：

| 证据 | 位置 |
|---|---|
| 原始 Kwik 制品（题目给定） | `.research/kwik/kwik-0.12.5.jar`、`.research/kwik/kwik-0.12.5-sources.jar`、`.research/kwik/kwik-0.12.5.pom` |
| Kwik 源码解包 | `.research/quic-researcher/src/tech/kwik/...` |
| agent15 4.0 依赖（按 POM 从 Maven Central 取得） | `.research/quic-researcher/deps/agent15-4.0.jar`、`agent15-4.0.pom`、`agent15-4.0-sources.jar`；源码解包在 `.research/quic-researcher/agent15-src/` |
| hkdf 2.0.0 / siphash 2.0.1 运行期依赖 | `.research/quic-researcher/deps/hkdf-2.0.0.jar`、`.research/quic-researcher/deps/io.whitfin.siphash-2.0.1.jar`（含 POM） |
| `javap -public` 公共签名快照 | `.research/quic-researcher/javap-public.txt`、`.research/quic-researcher/javap-public-nested.txt` |
| 端到端集成探针（自签证书） | `.research/quic-researcher/test/KwikApiProbe.java` → 输出 `.research/quic-researcher/probe-run.log` |
| 背压 / reset / close 行为探针 | `.research/quic-researcher/test/KwikBehaviorProbe.java` → 输出 `.research/quic-researcher/behavior-run.log` |
| 仅用 kwik jar 编译的最小用法 | `.research/quic-researcher/test/MinimalApiCompile.java`（`javac` exit 0） |
| 文档内可直接照抄的完整示例（均已编译通过） | `.research/quic-researcher/test/KwikEchoServer.java`、`.research/quic-researcher/test/KwikEchoClient.java` |
| 测试用自签 keystore（仅测试，不入交付） | `.research/quic-researcher/gen/server.p12`（keytool 生成，CN=localhost，SAN=dns:localhost，19:12:49） |

制品 SHA-256：

- `kwik-0.12.5.jar`：`3070F8B7709066957527093E5B3D995CC8B1EB5A0480D6CCDDA95959CD168AD9`
- `kwik-0.12.5-sources.jar`：`72DC5F7B4FCCE4F8179B4437279AB075213A922F8462F323EAF076FDE8EE5DC8`
- `kwik-0.12.5.pom`：`8E8506AE2A497BA1B083EA22328E3E0CE80AEEE91AC5C45750ADCCB5AC082291`

源码引用格式：`tech/kwik/...:行号` 均指 `.research/quic-researcher/src/tech/kwik/...`；`agent15-src/...` 指 `.research/quic-researcher/agent15-src/...`。

**测试证书声明**：本调研只生成了自签开发证书 `.research/quic-researcher/gen/server.p12`（CN=localhost、SAN=dns:localhost、有效期 30 天、密码 changeit），未使用、未读取、未复制任何真实域名证书或私钥。工作区根下 `ce.lsfstudio.top_nginx` 目录不是本调研创建；本调研的全部写入限于本文件与 `.research/quic-researcher/` 自有临时文件。

---

## 2. 依赖、Java 版本与许可证

### 2.1 坐标

Maven：

~~~xml
<dependency>
  <groupId>tech.kwik</groupId>
  <artifactId>kwik</artifactId>
  <version>0.12.5</version>
</dependency>
~~~

Gradle：

~~~groovy
implementation("tech.kwik:kwik:0.12.5")
~~~

### 2.2 传递依赖与编译/运行 classpath

`kwik-0.12.5.pom` 的 `<dependencies>` 声明三个 **runtime scope** 依赖：

| groupId | artifactId | version | POM scope | 实际作用 |
|---|---|---|---:|---|
| `tech.kwik` | `agent15` | `4.0` | runtime | TLS 1.3 引擎（Kwik 公共 API 也暴露它的 `TlsConstants.CipherSuite` / `NamedGroup` / `AlertDescription`） |
| `at.favre.lib` | `hkdf` | `2.0.0` | runtime | HKDF 密钥派生 |
| `com.io7m.repackage.io.whitfin` | `io.whitfin.siphash` | `2.0.1` | runtime | SipHash（Retry token 等） |

Gradle module metadata（`.research/quic-researcher/deps/kwik-0.12.5.module`）也把三者放在 `runtimeElements`；`apiElements` 不含依赖。实测：

- `javac -cp .research/kwik/kwik-0.12.5.jar ... MinimalApiCompile.java` **只给 kwik jar 即可编译通过**（普通用法不使用 agent15 的枚举类型时）。
- 运行必须同时带 **kwik + agent15 + hkdf + siphash 四个 jar**；端到端探针即使用这四个 jar 在同一 classpath 上成功。
- agent15 的 `META-INF/services/tech.kwik.agent15.engine.KeyExchangeFactory` 是 ServiceLoader 用的。若打包 fat jar / 混淆，要保留并合并 `META-INF/services`，否则密钥交换 Provider 可能消失。最小验证中 classpath 直接放原 jar 即可。
- Kwik 自带 `module-info.java`：模块名 `tech.kwik.core`，`requires tech.kwik.agent15; requires at.favre.lib.hkdf; requires io.whitfin.siphash; requires java.management;`，并 `uses` 上述 `KeyExchangeFactory`；导出 `tech.kwik.core`、`tech.kwik.core.server` 等。Gradle metadata 标注 `org.gradle.jvm.version = 11`，即 Kwik 0.12.5 面向 **Java 11+**；本项目 Java 21 可直接用（实测 JDK 21.0.11）。

### 2.3 许可证（按 POM 原样）

| 组件 | 许可证 | 依据 |
|---|---|---|
| Kwik 0.12.5 | **GNU Lesser General Public License v3 (LGPL-3.0)** | `kwik-0.12.5.pom` `<licenses>` |
| agent15 4.0 | **LGPL-3.0** | `agent15-4.0.pom` |
| hkdf 2.0.0 | **Apache License 2.0** | 其父 POM `at.favre.lib:common-parent:18` 的 `<licenses>`（hkdf POM 继承，无独立 license 标签） |
| io.whitfin.siphash 2.0.1 | **MIT License** | `io.whitfin.siphash-2.0.1.pom` |

说明：kwik / agent15 的 jar 内未发现 LICENSE/NOTICE 文件（仅 MANIFEST、class、module-info、services），许可证信息在 POM。二者均为 LGPL-3.0；模组分发时应保留 notices、以可替换的独立 jar 形式分发（避免把修改后的 LGPL 代码静态混入），并咨询法务确认 LGPL 第 4/5 条的源码与重链接义务。本调研不构成法律意见。

---

## 3. 已用 javap 核对的公共 API 签名（0.12.5）

以下均直接取自 `javap -classpath .research/kwik/kwik-0.12.5.jar -public ...`，完整输出见 `.research/quic-researcher/javap-public.txt` 与 `javap-public-nested.txt`。

### 3.1 客户端

~~~java
public interface QuicClientConnection extends QuicConnection {
    void connect() throws IOException;
    List<QuicStream> connect(List<StreamEarlyData> earlyData) throws IOException;
    void keepAlive(int seconds);
    boolean isConnected();
    List<X509Certificate> getServerCertificateChain();
    boolean migrate(Duration timeout) throws SocketException;
    static QuicClientConnection.Builder newBuilder();

    interface Builder {
        QuicClientConnection build() throws SocketException, UnknownHostException;
        Builder applicationProtocol(String applicationProtocol);
        Builder connectTimeout(Duration duration);
        Builder maxIdleTimeout(Duration duration);
        Builder defaultStreamReceiveBufferSize(Long bufferSize);
        Builder maxOpenPeerInitiatedBidirectionalStreams(int max);
        Builder maxOpenPeerInitiatedUnidirectionalStreams(int max);
        Builder host(String host);
        Builder port(int port);
        Builder uri(URI uri);
        Builder preferIPv4();
        Builder preferIPv6();
        Builder version(QuicConnection.QuicVersion version);
        Builder logger(Logger log);
        Builder customTrustManager(X509TrustManager customTrustManager);
        Builder customTrustStore(KeyStore customTrustStore);
        Builder noServerCertificateCheck();        // 不安全：信任任意证书
        Builder noServerHostnameVerification();    // 仅关闭主机名校验；证书链仍由 trust manager 校验
        Builder socketFactory(DatagramSocketFactory socketFactory);
        // 其余：preferredGroups/supportedGroups/cipherSuite/clientCertificate.../enableDatagramExtension 等
    }
}
~~~

`QuicConnection` 公共方法（`javap` 与源码 `QuicConnection.java` 一致）：

~~~java
public interface QuicConnection extends DatagramExtension {
    QuicConnection.QuicVersion getQuicVersion();
    QuicStream createStream(boolean bidirectional) throws IOException;   // 双方都可调用；客户端主动开流用这里
    void setPeerInitiatedStreamCallback(Consumer<QuicStream> streamConsumer);
    void setConnectionListener(ConnectionListener connectionListener);
    void close();                                                       // 立即 NO_ERROR 关闭
    void closeAndWait();
    void closeAndWait(Duration maxWait);
    void close(QuicConstants.TransportErrorCode applicationError, String errorReason);
    void close(long applicationErrorCode, String errorReason);           // 应用层错误码（62-bit）
    Statistics getStats();
    void setDefaultBidirectionalStreamReceiveBufferSize(long size);
    void setDefaultUnidirectionalStreamReceiveBufferSize(long size);
    // setMaxAllowed* 与 setDefaultStreamReceiveBufferSize 已 @Deprecated，优先用 Builder
}
~~~

**`QuicConnection` 没有 `isConnected()`**；服务端实现对象实际是 `ServerConnectionImpl implements ServerConnection`，可强转为 `ServerConnection` 取 `getInitialRemoteAddress()` / `getInitialClientAddress()`。

### 3.2 流

~~~java
public interface QuicStream {
    InputStream getInputStream();
    OutputStream getOutputStream();
    int getStreamId();
    boolean isUnidirectional();
    default boolean isBidirectional();
    boolean isClientInitiatedBidirectional();
    boolean isServerInitiatedBidirectional();
    void abortReading(long applicationProtocolErrorCode); // 发送 STOP_SENDING
    void resetStream(long applicationProtocolErrorCode);  // 发送 RESET_STREAM
    default void resetStreamAt(long applicationProtocolErrorCode, long reliableSize); // 需扩展支持
}
~~~

### 3.3 服务端

~~~java
public interface ServerConnector extends AutoCloseable {
    void registerApplicationProtocol(String protocol, ApplicationProtocolConnectionFactory protocolConnectionFactory);
    Set<String> getRegisteredApplicationProtocols();
    void start();
    void close();                                   // 停止监听 + 关闭全部连接（最多等 30s）
    static ServerConnector.Builder builder();

    interface Builder {
        Builder withPort(int port);
        Builder withSocket(DatagramSocket socket);
        Builder withKeyStore(KeyStore keyStore, String certificateAlias, char[] privateKeyPassword);
        Builder withKeyStore(KeyStore keyStore, String certificateAlias, char[] privateKeyPassword, String ecCurve);
        @Deprecated Builder withCertificate(InputStream certificateFile, InputStream certificateKeyFile);
        Builder withConfiguration(ServerConnectionConfig configuration);
        Builder withHandshakeTimeout(Duration timeout);    // 默认 30s
        Builder withLogger(Logger log);                    // 0.12.5 必须设置，否则 build() NPE
        Builder withSupportedVersions(List<QuicConnection.QuicVersion> supportedVersions);
        Builder withSupportedVersion(QuicConnection.QuicVersion supportedVersion);
        Builder withSupportedGroups(List<TlsConstants.NamedGroup> namedGroups);
        ServerConnector build() throws SocketException, CertificateException;
    }
}

public interface ApplicationProtocolConnectionFactory extends ApplicationProtocolSettings {
    ApplicationProtocolConnection createConnection(String protocol, QuicConnection quicConnection);
}

public interface ApplicationProtocolConnection {
    default void acceptPeerInitiatedStream(QuicStream stream) {}   // default 方法 → 不是函数式接口
}

public interface ApplicationProtocolSettings {
    static final int NOT_SPECIFIED = -1;
    default int maxConcurrentPeerInitiatedUnidirectionalStreams()   { return NOT_SPECIFIED; }
    default long maxTotalPeerInitiatedUnidirectionalStreams()       { return Long.MAX_VALUE; }
    default int maxConcurrentPeerInitiatedBidirectionalStreams()    { return NOT_SPECIFIED; }
    default long maxTotalPeerInitiatedBidirectionalStreams()        { return Long.MAX_VALUE; }
    default int minUnidirectionalStreamReceiverBufferSize()         { return 5 * 1024; }
    default long maxUnidirectionalStreamReceiverBufferSize()        { return Long.MAX_VALUE; }
    default int minBidirectionalStreamReceiverBufferSize()          { return 5 * 1024; }
    default long maxBidirectionalStreamReceiverBufferSize()         { return Long.MAX_VALUE; }
    default boolean enableDatagramExtension() { return false; }
    default boolean enableReliableStreamReset() { return false; }
}
~~~

### 3.4 `ServerConnectionConfig.Builder`（`javap` 已核对）

~~~java
ServerConnectionConfig.builder()
    .maxIdleTimeout(int milliSeconds) / .maxIdleTimeoutInSeconds(int)
    .maxConnectionBufferSize(long)
    .maxUnidirectionalStreamBufferSize(long)
    .maxBidirectionalStreamBufferSize(long)
    .maxOpenPeerInitiatedUnidirectionalStreams(int)
    .maxOpenPeerInitiatedBidirectionalStreams(int)
    .maxTotalPeerInitiatedUnidirectionalStreams(long)
    .maxTotalPeerInitiatedBidirectionalStreams(long)
    .retryRequired(boolean | RetryRequired)
    .connectionIdLength(int)                      // 4..20，默认 8
    .useStrictSmallestAllowedMaximumDatagramSize(boolean)
    .build();
~~~

---

## 4. 最小服务端（可编译的完整示例）

来源：`.research/quic-researcher/test/KwikEchoServer.java`（已用 JDK 21 `javac` 编译通过）。它做的是原始 QUIC：注册 ALPN、加载 PKCS12、在工厂里接受连接、为每个对端双向流启动独立工作线程并回显到 EOF。

~~~java
import tech.kwik.core.ConnectionListener;
import tech.kwik.core.ConnectionTerminatedEvent;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.log.NullLogger;
import tech.kwik.core.server.ApplicationProtocolConnection;
import tech.kwik.core.server.ApplicationProtocolConnectionFactory;
import tech.kwik.core.server.ServerConnectionConfig;
import tech.kwik.core.server.ServerConnector;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class KwikEchoServer {
    static final String ALPN = "lsf-quic/1";

    public static void main(String[] args) throws Exception {
        char[] password = args[1].toCharArray();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(Path.of(args[0]))) {
            keyStore.load(in, password);
        }
        ExecutorService streamIo = Executors.newCachedThreadPool();

        ServerConnectionConfig config = ServerConnectionConfig.builder()
                .maxIdleTimeout(30_000)
                .maxConnectionBufferSize(2_000_000)
                .maxBidirectionalStreamBufferSize(1_000_000)
                .maxUnidirectionalStreamBufferSize(1_000_000)
                .maxOpenPeerInitiatedBidirectionalStreams(16)
                .maxOpenPeerInitiatedUnidirectionalStreams(0)
                .retryRequired(false)
                .connectionIdLength(8)
                .build();

        ServerConnector connector = ServerConnector.builder()
                .withPort(25565)
                .withKeyStore(keyStore, "server", password)
                .withConfiguration(config)
                .withHandshakeTimeout(Duration.ofSeconds(5))
                .withLogger(new NullLogger())          // 必须：Builder 的 logger 默认 null，不设会 NPE
                .build();

        connector.registerApplicationProtocol(ALPN, new ApplicationProtocolConnectionFactory() {
            @Override public int maxConcurrentPeerInitiatedBidirectionalStreams() { return 16; }
            @Override public int maxConcurrentPeerInitiatedUnidirectionalStreams() { return 0; }
            @Override public long maxTotalPeerInitiatedBidirectionalStreams() { return 64; }
            @Override public long maxTotalPeerInitiatedUnidirectionalStreams() { return 0; }

            @Override
            public ApplicationProtocolConnection createConnection(String protocol, QuicConnection connection) {
                System.out.println("accepted " + protocol + " from "
                        + ((tech.kwik.core.server.ServerConnection) connection).getInitialRemoteAddress());
                connection.setConnectionListener(new ConnectionListener() {
                    @Override
                    public void disconnected(ConnectionTerminatedEvent event) {
                        System.out.println("closed: " + event.closeReason()
                                + " peer=" + event.closedByPeer()
                                + " app=" + event.applicationErrorCode());
                    }
                });
                return new ApplicationProtocolConnection() {       // 不能写 lambda
                    @Override
                    public void acceptPeerInitiatedStream(QuicStream stream) {
                        // 在连接的单线程 callback 上执行：不要在这里做阻塞 IO
                        streamIo.execute(() -> echoAndFinish(stream));
                    }
                };
            }
        });
        connector.start();
        System.out.println("listening on UDP 25565; ALPN=" + connector.getRegisteredApplicationProtocols());
        Thread.currentThread().join(); // 模组里由服务端生命周期持有 connector
    }

    static void echoAndFinish(QuicStream stream) {
        try {
            byte[] data = stream.getInputStream().readAllBytes(); // 读到对端 FIN，返回 -1
            OutputStream out = stream.getOutputStream();
            out.write(data);
            out.flush();
            out.close(); // 仅关闭本方向，发送 FIN
        } catch (IOException e) {
            e.printStackTrace();
        }
    }
}
~~~

关键点：

- `acceptPeerInitiatedStream` **不是**在 `createConnection` 里手动注册的；见 `tech/kwik/core/server/impl/ApplicationProtocolRegistry.java:51-56`：工厂返回非 null 对象后，引擎执行 `quicConnection.setPeerInitiatedStreamCallback(applicationProtocolConnection::acceptPeerInitiatedStream)`。因此如果你在 `createConnection` 内先调用 `setPeerInitiatedStreamCallback(...)`，随后会被框架覆盖。
- 如果 `createConnection` 返回 `null`，引擎不会注册流回调；Javadoc 要求此时必须自己关闭底层 `QuicConnection`（`ApplicationProtocolConnectionFactory.java:28-36`）。
- `createConnection` 在服务端握手完成时调用（`ServerConnectionImpl.java:346-350`），但传入的是已经建立好的 `QuicConnection`；`emit(ConnectionEstablishedEvent)` 在它之前入队，因此**在工厂里才 `setConnectionListener` 收不到 `connected`**，只收得到 `disconnected`（实测 `SERVER1_EVENTS=[disconnected:ImmediateClose:peer=true:app=7:hasError=true]`，无 connected）。把 `createConnection` 本身当作服务端接入通知。
- `createConnection` 执行线程实测为 `receiver-<connectionId>`（服务端连接接收线程），也不要做重活。
- `retryRequired`：0.12.5 的 `ServerConnector.builder()` 默认配置为 RequireRetry=true；自定义配置时请显式设置 `retryRequired(false)`（本调研采用 false；`merge` 在协议设置合并时会保留它）。不要依赖 `null` 行为。

---

## 5. 最小客户端（可编译的完整示例）

来源：`.research/quic-researcher/test/KwikEchoClient.java`（已编译通过；同一套 API 已由 `KwikApiProbe` 在真实 UDP 回环上跑通）。

~~~java
import tech.kwik.core.ConnectionListener;
import tech.kwik.core.ConnectionTerminatedEvent;
import tech.kwik.core.QuicClientConnection;
import tech.kwik.core.QuicStream;

import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HexFormat;

public final class KwikEchoClient {
    static final String ALPN = "lsf-quic/1";

    public static void main(String[] args) throws Exception {
        byte[] expectedSha256 = HexFormat.of().parseHex(args[0]); // 叶子证书 DER 的 SHA-256（64 hex）

        QuicClientConnection connection = QuicClientConnection.newBuilder()
                .host("localhost")                 // 同时用于 DNS 和主机名校验
                .port(25565)
                .preferIPv4()
                .applicationProtocol(ALPN)
                .connectTimeout(Duration.ofSeconds(5))
                .maxIdleTimeout(Duration.ofSeconds(30))
                .maxOpenPeerInitiatedBidirectionalStreams(16)
                .maxOpenPeerInitiatedUnidirectionalStreams(0)
                .customTrustManager(new PinnedTrustManager(expectedSha256))
                // 证书没有匹配的 DNS 名、且明确改为只靠指纹认证时才打开下面一行：
                // .noServerHostnameVerification()
                .build();

        connection.setConnectionListener(new ConnectionListener() {
            @Override
            public void connected(tech.kwik.core.ConnectionEstablishedEvent event) {
                System.out.println("connected");
            }
            @Override
            public void disconnected(ConnectionTerminatedEvent event) {
                System.out.println("disconnected: " + event.closeReason() + " error=" + event.hasError()
                        + " " + event.errorDescription());
            }
        });

        connection.connect(); // 阻塞完成 TLS 1.3 + QUIC 握手；失败/超时抛 ConnectException
        System.out.println("connected=" + connection.isConnected()
                + " serverCertificates=" + connection.getServerCertificateChain().size());

        QuicStream stream = connection.createStream(true); // 客户端发起的双向流（ID 0,4,8,...）
        OutputStream out = stream.getOutputStream();
        out.write("hello from client".getBytes(StandardCharsets.UTF_8));
        out.flush();   // 0.12.5 中 flush() 是 no-op，写入即安排发送
        out.close();   // 半关闭：客户端→服务端方向发 FIN

        InputStream in = stream.getInputStream();
        byte[] reply = in.readAllBytes(); // 阻塞到服务端发 FIN
        System.out.println("reply: " + new String(reply, StandardCharsets.UTF_8));

        connection.close(); // 正常立即关闭（NO_ERROR）；JVM 退出前可用 closeAndWait(Duration)
    }

    static final class PinnedTrustManager implements X509TrustManager {
        private final byte[] expectedSha256;

        PinnedTrustManager(byte[] expectedSha256) {
            this.expectedSha256 = expectedSha256.clone();
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            // agent15 对 RSA/ECDSA 证书都固定传 authType="RSA"：不要靠 authType 分支。
            if (chain == null || chain.length == 0) {
                throw new CertificateException("server sent no certificate");
            }
            try {
                byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                if (!MessageDigest.isEqual(expectedSha256, actual)) {
                    throw new CertificateException("server certificate SHA-256 fingerprint mismatch");
                }
                chain[0].checkValidity();
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new CertificateException("SHA-256 not available", e);
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("client certificates are not accepted");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
~~~

客户端行为要点（源码 + 实测）：

- `connect()` 是同步的，返回即握手完成（除非鉴权后立即被 peer 关闭）；它把 `Connected` 事件提交到该连接的单线程 callback executor 后返回，所以 `connected` listener 回调与 `connect()` 返回的先后没有严格保证，请勿依赖顺序；`connect()` 返回后 `isConnected()==true`（实测 `CLIENT_CONNECTED isConnected=true version=V1 ... certChain=1`）。
- `connect()` 每个对象只能成功调用一次：状态不是 `Created` 时抛 `IllegalStateException`（`QuicClientConnectionImpl.java:386-389`）。握手失败/超时后对象进入 `Failed`，要重连请新建 Builder 对象。
- 客户端默认 `connectTimeout=10_000 ms`（`QuicClientConnectionImpl.java:101`），默认 `maxIdleTimeout=60_000 ms`（:102`），默认允许对端开 3 条 bidi / 3 条 uni 流（:107-108`）。这些默认值都需要按业务覆盖。
- `QuicClientConnection.Builder.host(String)` 不传 `port` 时默认 443（源码 :1859 附近），服务器端口不是 443 时必须显式 `port(...)`。`uri(URI)` 也可同时给 host/port。`host` 为 IP 时同样会拿 IP 字符串做主机名校验。
- `preferIPv4()` 很重要：Windows 上 `localhost` 可能优先解析成 `::1`，而服务端 socket 只绑定 IPv4 时会造成握手超时。服务端 `new DatagramSocket(port)` 未指定地址也可能只绑通配；测试探针用 `new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))` + 客户端 `preferIPv4()` 成功。
- `connect()` 只限制握手。它**不会**设置流的读超时；流读阻塞没有公开超时 API。

---

## 6. 服务端 TLS 证书与私钥加载

### 6.1 推荐：PKCS12 KeyStore + `withKeyStore`

~~~java
KeyStore ks = KeyStore.getInstance("PKCS12");
try (InputStream in = Files.newInputStream(Path.of("server.p12"))) {
    ks.load(in, storePassword); // storePassword 用于解包 keystore
}
ServerConnector connector = ServerConnector.builder()
        .withPort(25565)
        .withKeyStore(ks, "server", keyPassword) // alias 必须存在；password 是私钥密码
        .withLogger(new NullLogger())
        .build();
~~~

- 依据：`ServerConnector.java:74,88`；agent15 `engine/TlsServerEngineFactory.java` 的 `getCertificates` 使用 `keyStore.getCertificateChain(alias)`，`getPrivateKey` 使用 `keyStore.getKey(alias, password)` 并强转 `PrivateKey`。别名不存在会 `IllegalArgumentException("No certificate found for alias ...")`。
- `KeyStore.getCertificateChain(alias)` 必须返回非 null 的链（PKCS12 中正常是 leaf → intermediates）。`ecCurve` 重载是给旧版 EC 曲线识别异常用的，`withKeyStore(ks, alias, pw)` 已足够；不要传 `null` 密码，`withKeyStore` 内部 `Objects.requireNonNull`。

本调研用下面的 keytool 命令生成临时自签 PKCS12（已实测可握手成功，命令写成一行以便复制）：

~~~powershell
& "D:\lsfdc\IDE\jdk-21\bin\keytool.exe" -genkeypair -alias server -keyalg RSA -keysize 2048 -sigalg SHA256withRSA -validity 30 -dname "CN=localhost" -ext "SAN=dns:localhost" -keystore .research\quic-researcher\gen\server.p12 -storetype PKCS12 -storepass changeit -keypass changeit -noprompt
~~~

生产环境：证书/私钥不要进入客户端模组；私钥文件权限收紧；轮换时客户端 pin 需要同步更新（指纹固定的是叶子证书 DER，不是公钥 SPKI，也不是 CA）。如果服务端提供完整链，客户端指纹仍应取 `chain[0]`。

### 6.2 不推荐：已弃用的 `withCertificate(InputStream, InputStream)`

- `ServerConnector.java:71-72` 标了 `@Deprecated`，Javadoc 推荐 `withKeyStore`。
- agent15 4.0 的 `TlsServerEngineFactory(InputStream certificateFile, InputStream certificateKeyFile)` **只解析 RSA PKCS#8 `-----BEGIN PRIVATE KEY-----`**（`readPrivateKey` 固定 `KeyFactory.getInstance("RSA")`），并且 `readCertificates` 用 `"-----END CERTIFICATE-----\n"` 分割、依赖 LF 换行。PKCS#1 `BEGIN RSA PRIVATE KEY`、EC 私钥、CRLF/PEM 变体都可能出问题。因此本项目必须用 `withKeyStore`，不要照抄网上的 `withCertificate` 旧教程。
- 证书公钥支持：RSA，或 EC 曲线 `secp256r1` / `secp384r1` / `secp521r1`；其它类型会在 build 时 `CertificateException`（`TlsServerEngineFactory.preferredSignatureSchemes`）。
- 服务端证书密码不要硬编码，示例中从配置/密钥管理读取。

---

## 7. 自定义 `X509TrustManager` 做 SHA-256 证书指纹固定

### 7.1 实现（已编译并实测）

见第 5 节 `PinnedTrustManager`。要点：

1. 通过 `.customTrustManager(new PinnedTrustManager(pin))` 设置（`QuicClientConnection.java:211` 的 `Builder` 方法；内部 `TlsClientEngineImpl.setTrustManager`）。
2. 证书链顺序：agent15 `CertificateMessage.parseCertificateEntries` 把第一条 CertificateEntry 当 end-entity 并放在 `chain[0]`（`agent15-src/tech/kwik/agent15/handshake/CertificateMessage.java:155-160`）；实测 `getServerCertificateChain().get(0)` 正是自签叶子证书。指纹计算：`MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())`，即 DER 编码的 SHA-256；与 `keytool -list -v` 打印的 `SHA256: 53:A6:...`（去掉冒号、转小写）一致（实测双方均为 `53a6b84d...eafc5`）。
3. 用 `MessageDigest.isEqual` 做常量时间比较；不匹配就 `throw new CertificateException(...)`（不要抛 `RuntimeException`/`IllegalStateException`，agent15 只把 `CertificateException` 规范转换为 `BadCertificateAlert`，见 `TlsClientEngineImpl.java:944-967`）。
4. 由于 `CertificateException` 的文本不会出现在 `connect()` 的异常 message 中（实测只得到 `ConnectException: Handshake error: tech.kwik.agent15.alert.BadCertificateAlert: certificate validation failed`），请在你的 `checkServerTrusted` 内自行记录结构化日志（含 actual/expected 指纹）以便诊断。
5. `authType` 固定为 `"RSA"`：`TlsClientEngineImpl.java:947` 明确调用 `customTrustManager.checkServerTrusted(certificates, "RSA")`，与证书实际算法无关。不要据此选择分支。
6. 自定义 trust manager 时，Kwik 不会再做默认 PKIX 链验证；`checkValidity()` 也不会由 agent15 自动调用。只固定叶子指纹时请自己至少调用 `chain[0].checkValidity()`（示例已做）；若还需校验签发链，应在自己的 manager 内组合 PKIX 校验与 pin。
7. 不要把 `noServerCertificateCheck()` 用于生产：它安装 trust-all manager 并打印 `SECURITY WARNING`；它覆盖证书校验而非设置指纹。不要把它和 `customTrustManager` 混用。
8. `getServerCertificateChain()` 是握手完成后的读取接口，可用于审计/二次断言，但不能替代握手期 pin（握手已结束才可调用）。

### 7.2 主机名校验与 pin 的交互（必读）

- 即使传了 `customTrustManager`，agent15 仍然在 `received(CertificateVerifyMessage)` 中调用 `hostnameVerifier.verify(serverName, serverCertificate)`（`TlsClientEngineImpl.java:744-748`）。默认 verifier 的规则（`agent15-src/tech/kwik/agent15/engine/DefaultHostnameVerifier.java:48-55,63-74`）：
  - 如果证书有 SAN：只匹配 `dNSName`（GeneralName type = 2）条目，支持前缀通配 `*.example.com`；**不匹配 IP SAN（type 7）**。
  - 如果没有任何 SAN 条目，才回退到 Subject DN 的 CN。
- 实测：证书为 `CN=localhost, SAN=dns:localhost`、指纹 pin 正确时，`host("localhost")` 成功；改成 `host("127.0.0.1")` 后 pin 仍正确但握手失败：
  `ConnectException: Handshake error: tech.kwik.agent15.alert.CertificateUnknownAlert: servername does not match`。
- 给 IP 直连且要保留主机名校验：给证书加与 `host(...)` 完全一致的 DNS SAN（例如统一用 `play.example.com` 连接），或让 `host` 使用 SAN 中的 DNS 名。若业务本身就是“只靠精确证书 pin 认证、不关心 DNS 身份”，才在明确评审后调用 `.noServerHostnameVerification()`；此时实测 127.0.0.1 连接成功，并会向 stdout 打印 `SECURITY WARNING: INSECURE configuration!`（由 Kwik 源码打印）。不要同时省略 cert 校验和 hostname 校验。
- 证书轮换时：先让新证书通过服务端部署，再发布新 pin 的客户端；或者把 pin 设计成可配置、可多 pin 的集合（本实现只演示单 pin）。

### 7.3 不使用 pin 时

证书由公共/私有 CA 签发时，可以用 `.customTrustStore(KeyStore)`（内部用 PKIX `TrustManagerFactory`，见 `QuicClientConnectionImpl.java:1941-1953`）或使用 JVM 默认 trust store；同时保留默认主机名校验。不要使用 `noServerCertificateCheck()`。

---

## 8. ALPN 配置

- 客户端：`builder.applicationProtocol("lsf-quic/1")`。该字符串不可为 blank；`build()` 前检查，否则 `IllegalStateException("Application protocol must be set")`（`QuicClientConnectionImpl.java:1713-1719`）。未设置的默认值是 `""`，所以**必须显式设置**。
- 服务端：必须在 `connector.start()` 之前 `connector.registerApplicationProtocol("lsf-quic/1", factory)`；可通过 `connector.getRegisteredApplicationProtocols()` 验证（实测打印 `registered=[lsf-quic/1]`）。
- 选择规则：`ApplicationProtocolRegistry.selectSupportedApplicationProtocol` 用 `LinkedHashMap` 的注册顺序作为服务端偏好，选取 client 提供的协议中第一个服务端已注册的（`ApplicationProtocolRegistry.java:39` 附近；`ServerConnectionImpl.java:360-390`）。要调整偏好，调整 `registerApplicationProtocol` 的调用顺序。服务器注册多个 ALPN 时可以在 `createConnection(protocol, ...)` 的 `protocol` 参数读到最终协商值。
- 两端没有交集：服务端抛 `NoApplicationProtocolAlert` 并中止 TLS 握手。**实测表现**：客户端 `connectTimeout(3s)` 的连接没有立即抛出可读的 ALPN 错误，而是 `ConnectException: Connection timed out after 3000 ms`（客户端未及时收到可诊断的 alert/或未解析）。所以不要依赖异常文本判断 ALPN 配置错误；务必在启动时用 `getRegisteredApplicationProtocols()` 与客户端常量做配置一致性断言，并看客户端/服务端日志。
- 协议字符串必须字节级一致（大小写敏感）。示例仅用 `lsf-quic/1` 做验证，正式名字由项目协议冻结。

---

## 9. 握手超时、空闲超时、KeepAlive、关闭

| 项 | 客户端 API / 默认 | 服务端 API / 默认 | 实测 / 源码依据 |
|---|---|---|---|
| 握手超时 | `connectTimeout(Duration)`，默认 `10_000 ms`；须 >0 ms | `withHandshakeTimeout(Duration)`，默认 `30s`；须为正 | 客户端超时实测：300ms 设置 → elapsed 307ms，抛 `java.net.ConnectException: Connection timed out after 300 ms`；源码 `QuicClientConnectionImpl.java:412-420`。服务端超时：`ServerConnectionImpl.java:200,308-310` 定时器到点 `silentlyCloseConnection(HandshakeTimeout)`，不向客户端发 close；`ServerConnectorImpl.java:73` 默认 30s |
| 空闲超时 | `Builder.maxIdleTimeout(Duration)`，默认 60s，最小 10ms | `ServerConnectionConfig.Builder.maxIdleTimeout(ms)` / `maxIdleTimeoutInSeconds(s)`；服务端默认配置 30s | 生效值 = 两端 max_idle_timeout 的 **min**；若其中一方为 0 则取另一方的 max；两边都为 0/未设则禁用（`QuicConnectionImpl.java:580-600`）。不要一边 30s 一边 60s 却以为有 60s。 |
| KeepAlive | 仅客户端：`connection.keepAlive(int seconds)`，**必须在 `connect()` 成功后调用**，否则 `IllegalStateException` | `QuicConnection` 无 keepAlive 方法 | `QuicClientConnectionImpl.java:484-491`；`KeepAliveActor.java`：按对端 idleTimeout/2 的间隔发送 PING，持续 seconds 秒；若对端 idleTimeout < 2000ms 则不 ping。仅客户端一侧调用即可保持双向活跃。 |
| 立即关闭 | `close()`（NO_ERROR）；`close(long appCode, String reason)`；`close(TransportErrorCode, String)`；`closeAndWait(Duration)` | 同左 | `QuicConnectionImpl.java:951-993`；`close()` 立即入队并 flush；`closeAndWait(Duration)` 忙等直到 `Closed`，最多等 `min(maxWait, 4*PTO)`（故传入很大值也不会无限等）。JVM 退出前才用 wait 版本。 |
| 服务端整体关闭 | — | `ServerConnector.close()`（`AutoCloseable`）；停止接受新连接、关闭所有连接、最多等待 30s 后关 socket/executor | `ServerConnectorImpl.java:474-490` |

实测关闭事件（`probe-run.log`）：

- 客户端 `c1.close(7L, "probe done")` 后，客户端 listener 收到：
  `disconnected:ImmediateClose:peer=false:app=7:hasError=true`；服务端 listener 收到：
  `disconnected:ImmediateClose:peer=true:app=7:hasError=true`。
- `ConnectionListener`（`ConnectionListener.java:26-41`）：`connected(ConnectionEstablishedEvent)`、`stalled(ConnectionStalledEvent)`、`disconnected(ConnectionTerminatedEvent)`；前两个是 default 空实现，只有 `disconnected` 必须实现。回调在连接的单线程 callback executor 上异步执行（`QuicConnectionImpl.java:821-843`）。
- `ConnectionTerminatedEvent` 可读：`closeReason()`（`IdleTimeout, ImmediateClose, StatelessReset, ConnectionLost, HandshakeTimeout, InternalError`）、`closedByPeer()`、`hasError()`、`hasTransportError()`、`hasApplicationError()`、`transportErrorCode()`、`applicationErrorCode()`、`errorDescription()`。注意 `hasApplicationError()` 只判断 app code 是否非 null；源码中 `close(0L, reason)` 也会让它为 true（NO_ERROR transport code 才被过滤）。正常关闭请用无参 `close()` / `closeAndWait()`，应用错误用非零 code 并自行识别。
- 网络断开/对端关闭/空闲超时都会产生 `disconnected` 事件；不要把“close() 已调用”当作对端已确认。关闭后流状态：阻塞中的 `InputStream.read` 会抛 `StreamClosedException("Connection closed")`；后续写会抛 `IOException("output aborted because connection is closed")`（均来自行为探针）。
- 客户端未发任何流量时，服务端 30s 默认空闲超时会断开；Minecraft 长连接应调用 `keepAlive` 或在业务层保证心跳，并显式对齐两端 `maxIdleTimeout`。

---

## 10. 原始双向流语义：接受、读写、半关闭、reset 与异常

### 10.1 建立与接受

- 客户端：`QuicStream s = connection.createStream(true);`（`QuicConnection.java:88-95`）。返回后本地流 ID 已分配，但**对端只有在首个 STREAM 帧（即你写入数据）到达时才知道流存在，才会调用 `acceptPeerInitiatedStream`**。实测 5 条客户端发起双向流 ID 依次为 `0, 4, 8, 12, 16`，服务端回调参数 `isBidirectional()==true`、`isClientInitiatedBidirectional()==true`。
- 服务端：不调用 `createStream` 来“accept”。通过第 4 节工厂返回的 `ApplicationProtocolConnection.acceptPeerInitiatedStream(QuicStream)` 接受。`StreamManager.process` 在收到 peer 发起的流的首个帧时创建 `QuicStreamImpl` 并 `callbackExecutor.submit(() -> peerInitiatedStreamCallback.accept(stream))`（`tech/kwik/core/stream/StreamManager.java:303-305`），所以回调是异步的，可能比首帧处理晚一点。工作线程随后可安全读。
- 服务端也可以主动开流：工厂拿到 `connection` 后（状态已 `Connected`）可调用 `connection.createStream(true)`；客户端需在 Builder 设置足够的 `maxOpenPeerInitiatedBidirectionalStreams` 并把 `setPeerInitiatedStreamCallback(...)` 指到自己的处理逻辑（在 `connect()` 前设置）。本项目“五条双向流由客户端建立”的约定可以完全走 `acceptPeerInitiatedStream`，无需服务端开流。
- 每流都是可靠、有序的**字节流**，没有消息边界。业务需自己在每条流上做长度前缀/帧解码。不要为每个 Minecraft Packet 新建流（5 条长期流更合适）。

### 10.2 读写与半关闭

- `getInputStream()` / `getOutputStream()` 返回阻塞式 Java IO。`OutputStream.flush()` 是 `checkState()` 后空操作，数据在 `write` 时即安排发送（`StreamOutputStreamImpl.java:146-149`）。
- `OutputStream.close()`：把 END_STREAM 标记入发送缓冲并安排发送；只关闭客户端→服务端方向，不影响输入端继续收（`StreamOutputStreamImpl.java:152-158`）。对端 `read()` 读到所有数据后返回 `-1`。
- `InputStream.read()`：有数据返回字节；对端 FIN 且数据读完后返回 `-1`；被对端 RESET 抛 `tech.kwik.core.StreamClosedException("Stream reset by peer")`；连接关闭时抛 `StreamClosedException("Connection closed")`；`InputStream.close()` 覆写为 `abortReading(0)`（发送 STOP_SENDING），之后本地读会抛 `StreamClosedException("Stream closed")`（`StreamInputStreamImpl.java:175-177,223-251`）。因此正常收尾：读到 `-1`（或 `readAllBytes()`），不要提前调 `input.close()`。
- `QuicStream` **没有整体 `close()`**（源码有 TODO 记录，`QuicStreamImpl.java:228`）。当双向流两个方向都关闭（本地输出 FIN 被确认且远端 FIN/ reset 接收完），`QuicStreamImpl.outputClosed()/inputClosed()` 会调用 `StreamManager.streamClosed` 移除流；如果这是 peer 发起的流，还会触发 `MAX_STREAMS` 给对端增加可开流额度（`StreamManager.java:384-409`）。所以半关闭不完整会占着流额度。
- 建议：每流一个读循环 + 有界发送队列（一 writer）；不要多个线程并发写同一个 `OutputStream`（实现注释为 “Thread safety: only use by caller”，`StreamOutputStreamImpl.java:48-50`）；WDRR/优先级调度放在应用层队列，不要假设 QUIC 的 stream priority 有跨实现保证。
- 取消发送：`stream.resetStream(long appCode)`（发 RESET_STREAM，中止该方向；实测对端读抛 `StreamClosedException("Stream reset by peer")`）；取消接收：`stream.abortReading(long appCode)`（发 STOP_SENDING）。若只需取消接收但还继续发，则只调 `abortReading`。两者都是应用层错误码，自己约定范围。`resetStreamAt` 需要 `enableReliableStreamReset()` 且对端支持，默认不可用。

### 10.3 读阻塞的取消陷阱

- `StreamInputStreamImpl.waitForNextFrameTimeout = Long.MAX_VALUE`（`StreamInputStreamImpl.java:44`），没有公开设置读超时的 API。阻塞的 `read()` 不能靠 `Thread.interrupt()` 可靠取消：实现捕获 `InterruptedException` 后只是继续循环等待（:198-204`）。要唤醒阻塞读者，应调用 `stream.abortReading(code)` 或关闭连接（会内部 interrupt 并置 closed/aborted），使 `read()` 抛 `StreamClosedException`（行为探针实测连接 close 后读到 `StreamClosedException: Connection closed`）。
- 因此业务层若需“每流读超时”，请用独立线程 + 上层定时器决定 cancel（调用 `abortReading` / `close`），或改用非阻塞 selector 自建（Kwik 没提供 NIO stream channel 封装）。

---

## 11. 流读写背压（实测 + 源码）

### 11.1 发送方向：写会阻塞

- 通用 `createStream()` 创建的流，`StreamManager` 用 `new QuicStreamImpl(quicVersion, streamId, role, connection, this, flowController, log)`（`StreamManager.java:191`），送进 `StreamOutputStreamImpl` 的 `sendBufferSize` 为 `null`，`SendBuffer` 使用默认 `DEFAULT_MAX_BUFFER_SIZE = 50 * 1024`（`SendBuffer.java:39`）。0.12.5 没有公开的每流发送缓冲大小设置入口。
- `OutputStream.write(byte[],off,len)` 会复制并排队；当 `maxBufferSize - bufferedBytes < len` 时在 `notFull.await()` 阻塞（`SendBuffer.java:82-121`）。大于缓冲区的 write 会被递归拆成半缓冲区大小的小块，每一块都可能阻塞（`StreamOutputStreamImpl.java:94-124`）。`flush()` 不额外等待确认。
- `SendBuffer` 在把数据交给 sending layer 组装 STREAM 帧时就减少 `bufferedBytes`（`SendBuffer.java:154`，由 sender 线程驱动），而不是等 ACK；但若拥塞窗口/对端流控窗口已满，sender 拉不走数据，写线程仍会被堵。这是可靠的背压，不会静默丢数据。
- 流控还会额外限制：受对端 advertised `initial_max_stream_data`/`initial_max_data` 以及动态 `MAX_STREAM_DATA`/`MAX_DATA` 约束。对端不读，接收窗口最终填满；发送方的 send buffer 随后填满，`write` 阻塞。
- **实测**（`behavior-run.log`）：服务端配置 `maxBidirectionalStreamBufferSize=64 KiB`、`maxConnectionBufferSize=128 KiB`，客户端向一条服务端暂不读取的流写 4 MiB（16 KiB × 256 块）：
  - 1.5s 后只接受了 `114,688` 字节（≈ 64 KiB 接收窗 + 50 KiB 发送缓冲 + 帧开销），writer 线程仍存活、无异常；
  - 服务端开始读后，writer 在 `1250 ms` 内写完剩余数据（总 4,194,304 字节）；服务端读到的也是 `4,194,304` 字节。读 → 窗口滑动 → 写解除阻塞的链路成立。
- 被 `resetStream` 或连接关闭打断的阻塞写会抛 `IOException`：实测连接关闭后写得到 `java.io.IOException: output aborted because connection is closed`；线程中断时 `write` 转成 `InterruptedIOException`（`StreamOutputStreamImpl.java:120-123`）。
- 工程建议：不要把 Minecraft 主线程直接放到 `write` 上；为每条流设一个专用的有界队列 writer（或虚拟线程），队列满时向上游施加背压。对 Bulk 流，应用层调度器应限制提交速率（例如 WDRR 权重/令牌桶），不要靠 `flush()`（它不等待）做流控。

### 11.2 接收方向：不读就会反压对端

- 服务端每个流/连接的接收窗由 `ServerConnectionConfig.Builder.maxBidirectionalStreamBufferSize(long)` 与 `maxConnectionBufferSize(long)` 决定；客户端由 `Builder.defaultStreamReceiveBufferSize(Long)` 或连接建立后 `setDefaultBidirectionalStreamReceiveBufferSize(long)` / `setDefaultUnidirectionalStreamReceiveBufferSize(long)` 等决定。初始接收窗口即流缓冲区大小（`StreamInputStreamImpl.java:66-73`）。
- 应用 `read` 后，`updateAllowedFlowControl(bytesRead)` 才把流控额度向前推进并（超过 10% 增量时）发 `MAX_STREAM_DATA`（`StreamInputStreamImpl.java:261-269`）；不读就不会发 `MAX_STREAM_DATA`。同时还有连接级 `MAX_DATA` 共享窗口。
- 客户端 Builder 的 `defaultStreamReceiveBufferSize(Long)` 实测源码只设置 `maxBidirectionalStreamBufferSize(bufferSize)` 和 `maxConnectionBufferSize(10 * bufferSize)`，**不设置**单向流缓冲（`QuicClientConnectionImpl.java:1776-1782`）。若只用双向流没问题；要调 uni 窗口用 `setDefaultUnidirectionalStreamReceiveBufferSize`。服务端 `ServerConnectionConfig.Builder` 的 buffer 必须满足 `maxConnectionBufferSize ≥ maxBidirectionalStreamBufferSize / maxUnidirectionalStreamBufferSize`，否则 `build()` 抛 `IllegalArgumentException`（`ServerConnectionConfigImpl.java:202-209`）。调小接收窗可把内存控制在可预测范围，但要大于首帧/业务批量。
- 流控窗口不是“总内存上限”的全部：发送缓冲/重传缓冲另算；Minecraft 侧建议设置 per-stream + connection 预算并在应用层限制排队字节。

---

## 12. 流数量限制（并发 / 总流数）与相关坑

### 12.1 客户端设置的是“允许对端开多少”

- 客户端 Builder `maxOpenPeerInitiatedBidirectionalStreams(int)` / `maxOpenPeerInitiatedUnidirectionalStreams(int)` 限制的是**对端（服务端）可向客户端发起**的流数；客户端自己 `createStream(true)` 的额度由**服务端**在 transport parameters 中通告。默认客户端允许对端 3 条 bidi、3 条 uni（`QuicClientConnectionImpl.java:107-108`）。本项目如果只由客户端开 5 条流，客户端这两个值设 0 也能开流；若允许服务端回开流，需要设 ≥ 服务端会开的数量。不要把这两个方法误当成“客户端最多开几条流”。
- 客户端没有公开 API 设置“对端总流数上限”，`ClientConnectionConfig.maxTotalPeerInitiated*` 返回 `Long.MAX_VALUE`；只有并发上限可设。

### 12.2 服务端限制必须在配置 + 工厂设置正确

- `ServerConnector.builder().withConfiguration(customConfig)` 会整体替换内置的 `getDefaultConfiguration(true)`（其 bidi=100、uni=10、maxIdle=30s、buffers 1,000,000/10,000,000、retry required=true——见 `ServerConnectorImpl.java:170-181`）。从 `ServerConnectionConfig.builder()` 新建而未设置开放流数时，`maxOpenBidirectionalStreams=0`、`maxOpenUnidirectionalStreams=0`（`ServerConnectionConfigImpl.java:36-43`）→ 客户端将拿不到任何流额度，`createStream` 永久阻塞。请同时设置：
  - `ServerConnectionConfig.Builder.maxOpenPeerInitiatedBidirectionalStreams(16)`（并发上限）；
  - 工厂覆写 `ApplicationProtocolSettings.maxConcurrentPeerInitiatedBidirectionalStreams()` 返回 16（否则 0.12.5 会打 warning 且未来版本会强制要求，见 `ServerConnectionImpl.java:432-439`）；
  - 需要总上限时，覆写 `maxTotalPeerInitiatedBidirectionalStreams()` 返回 64。
- 合并语义（`ServerConnectionConfigImpl.java:109-138`）：最终 bidi 并发上限 = `min(max(protocol.maxConcurrent..., config.maxOpen...), protocol.maxConcurrent...)`（协议返回 `NOT_SPECIFIED=-1` 时退化为配置值）。因此只要工厂返回 16，最终就是 16（即使配置写了 100 也会被 cap 到 16，这是**上限**）；只设配置 16、工厂不覆写则也是 16，但会 warning。
- **总流数坑**：`merge` 中 `maxTotalPeerInitiatedBidirectionalStreams` / Uni 只从协议设置取值，`ServerConnectionConfig.Builder.maxTotal...` 设置的值在 `merge` 时被丢弃（源码 :132-133` 仅传 `protocol.maxTotal...`）。所以总流数限制必须通过工厂的 `ApplicationProtocolSettings` 覆写（例如 64）；否则无论配置写多少，最终都是协议默认 `Long.MAX_VALUE`。我们的探针两处都设置 64，观察结果与工厂返回一致。
- **实测**：服务端通告 16 条 bidi 并发额度；客户端连续 `createStream(true)` 16 次成功且不主动关闭。第 17 次调用在单独线程中 300ms 后仍未返回（`STREAM_17_BLOCKED_WAITING_FOR_CREDIT=true`），说明 `createStream` 在额度耗尽时是阻塞而非抛异常。`StreamManager.createStream(boolean)` 没有公开超时重载：内部 `openBidirectionalStreams.tryAcquire(10_000, DAYS)`（`StreamManager.java:181-210`），且被中断时最终会经由外层包成 `RuntimeException`（不推荐依赖）。额度只有在 peer 发起的流完全关闭后，服务端才会通过 `MAX_STREAMS` 把额度还回来（`StreamManager.java:384-409`）；实测 5 条流先后各自双方关闭，因此 16 的初始额度足以完成 5 次顺序回显。
- 单向流：即使不打算用 uni，也建议设 `maxOpenPeerInitiatedUnidirectionalStreams(0)` 并在工厂返回 0，不要留下默认 0 之外的不确定值；测试里两端都设为 0。服务端还要设置 `maxTotalPeerInitiatedUnidirectionalStreams` 与工厂值一致（0）。
- 粗估内存：服务端每个对端可开 16 条 bidi、per-stream 1,000,000、connection 2,000,000 只是测试值。生产需按玩家数压测调小；记住服务端 per-stream buffer 是*接收窗口*，客户端发送缓冲另有 50 KiB/流。

---

## 13. 线程模型与 Minecraft 集成建议

实测线程名（`probe-run.log`）：

- 服务端 `createConnection`：`receiver-<conn-id>`（连接收包线程）。
- 服务端 `acceptPeerInitiatedStream` 和 `ConnectionListener` 回调：同一条 `callbacks-<conn-id>-1`（每连接 1 线程的 `ThreadPoolExecutor`，`QuicConnectionImpl.java:172-175`；任务队列无界、拒绝策略 `DiscardPolicy`）。
- 服务端连接内部收包：`ServerConnectionThread` 每条连接一个 `connectionReceiverThread`（`ServerConnectionThread.java:59`）；客户端则由 `MultipleAddressReceiver` 接收线程驱动。
- 客户端 `connect()` 在调用者线程阻塞；`connected` / `disconnected` 也走客户端连接的 `callbacks-<id>-1` 线程。

建议（Minecraft 集成）：

1. 维护 `ConcurrentHashMap<QuicConnection, Session>`（或按连接 ID）。在服务端工厂 `createConnection` 中注册会话，在 `ConnectionListener.disconnected` 中移除并唤醒所有阻塞读线程（`close`/`abortAll` 会让读抛 `StreamClosedException`）。
2. `acceptPeerInitiatedStream` 里只做「按首帧/首字节判断流类型 → 校验 → 提交到应用有界队列/专用 executor（Java 21 可用虚拟线程，但需自己有界）」。不要在该回调里做阻塞读/写、数据库、网络 IO；也不要让 callback 线程被耗尽的单线程队列卡死，因为 `disconnected` 也排在这条线程上。
3. 每流使用一条读循环把解析出的完整帧投递到 Minecraft 主线程/既有 PacketListener 调度器（按原版线程语义）。应用层 Writer 串行化每流写；不要在 `acceptPeerInitiatedStream` 或 Minecraft 主线程里直接做可能阻塞的 `OutputStream.write`。
4. 应用层协议：每条流首个 Frame 带协议版本/会话 ID/流类型；长度前缀；对端发起的 uni 流若不在协议内应 `abortReading` / `resetStream` 并计数。`QuicConnection.setMaxAllowed*`/`StreamManager` 不是完全防御，仍需校验流 ID、方向、首帧。
5. 断线/超时：`connectTimeout` 只覆盖握手；后续靠 idleTimeout + `keepAlive` + 应用层心跳。`ConnectionTerminatedEvent.errorDescription()` 可用于日志；抓证书错误要看 `ConnectException` 的 `Handshake error` 文本 + 自己 trust manager 的日志。Java 21 的虚拟线程不是必需的；固定大小的每连接/全局 executor 更容易限制资源。
6. API 是阻塞的，不是 Netty ByteBuf/Channel 模型；没有零拷贝或引用计数。复制发生在 `SendBuffer.write` 和接收 buffer。Bulk 数据应分块、合并写入并做背压，不要逐包 `write` 小字节（`write(int)` 每次分配 1 字节数组，源码自己注释性能差）。
7. 线程安全：`QuicStream` 读写流非为多线程并发使用设计（写出注释写明由 caller 线程使用）；每流一个 reader + 一个 writer；`QuicConnection.createStream` 可在连接建立后从多个线程调用（依赖内部 Semaphore），但业务上最好串行创建。
8. 需要 `enableDatagramExtension()`/`enableReliableStreamReset()` 时两端都要显式启用（工厂的 `ApplicationProtocolSettings` 对应覆写返回 true）；本项目要求可靠双向流，不需要 Datagram 扩展。默认 QUIC 版本 `V1`（`QuicClientConnectionImpl.java:1602`）；`QuicConnection.QuicVersion` 枚举只有 `V1, V2`。两端版本不要随意混用，除非已测。

---

## 14. 实测结果摘要（可复现）

### 14.1 `KwikApiProbe`（`probe-run.log`）

自签 PKCS12：CN=localhost，SAN=dns:localhost；服务端 127.0.0.1 随机端口，客户端 `localhost` + `preferIPv4()`。

~~~text
CERT_SHA256=53a6b84d48bfee52fc93f56625db053d918ff019b38c37b32ea458e6c29eafc5
CERT_SAN=[[2, localhost]]
CONNECTOR_STARTED port=60326 registered=[lsf-quic/1]
SERVER_ACCEPT protocol=lsf-quic/1 thread=receiver-754108831d3c58cb ...
CLIENT_CONNECTED isConnected=true version=V1 ... certChain=1
SERVER_STREAM id=0 bidi=true clientInit=true thread=callbacks-754108831d3c58cb-1
ECHO_OK id=0 ... id=4 ... id=8 ... id=12 ... id=16 ...
SERVER_STREAM_CALLBACK_THREADS=[callbacks-754108831d3c58cb-1]
CLIENT1_EVENTS=[connected, disconnected:ImmediateClose:peer=false:app=7:hasError=true]
SERVER1_EVENTS=[disconnected:ImmediateClose:peer=true:app=7:hasError=true]      # 注意：没有 connected
WRONG_PIN_REJECTED class=java.net.ConnectException message=Handshake error: tech.kwik.agent15.alert.BadCertificateAlert: certificate validation failed isConnected=false
HOSTNAME_MISMATCH_REJECTED class=java.net.ConnectException message=Handshake error: tech.kwik.agent15.alert.CertificateUnknownAlert: servername does not match
SECURITY WARNING: INSECURE configuration! Server hostname verification is disabled...
PIN_WITH_NO_HOSTNAME_VERIFY_OK
ALPN_MISMATCH_REJECTED class=java.net.ConnectException message=Connection timed out after 3000 ms
CONNECT_TIMEOUT_REJECTED class=java.net.ConnectException message=Connection timed out after 300 ms elapsedMs=307
OPENED_STREAMS_WITHOUT_CREDIT_FAILURE=16
STREAM_17_BLOCKED_WAITING_FOR_CREDIT=true
PROBE_DONE
~~~

### 14.2 `KwikBehaviorProbe`（`behavior-run.log`）

服务端 `maxBidirectionalStreamBufferSize=64 KiB`、`maxConnectionBufferSize=128 KiB`；一条流服务端不读时客户端写 4 MiB；另一条流被对端 reset(42)；另一条流在阻塞读时客户端 `close(9,"probe close")`。

~~~text
CONNECTED
SERVER_TAG=B id=0
SERVER_BACKPRESSURE_READ_DELAYED
WRITER_BLOCKED bytesAccepted=114688 alive=true writerError=null
WRITER_RESUMED_AND_FINISHED bytesAccepted=4194304 serverBytes=4194304 resumeMs=1250
SERVER_BACKPRESSURE_READ bytes=4194304 afterReleaseMs=2973
SERVER_TAG=R id=4
SERVER_RESET id=4
READ_AFTER_RESET class=tech.kwik.core.StreamClosedException message=Stream reset by peer
SERVER_TAG=I id=8
READ_AFTER_CONNECT_CLOSE class=tech.kwik.core.StreamClosedException message=Connection closed
WRITE_AFTER_CLOSE class=java.io.IOException message=output aborted because connection is closed
BEHAVIOR_PROBE_DONE
~~~

### 14.3 编译验证

- `javac -cp <kwik jar> MinimalApiCompile.java`：exit 0（证明普通 API 只需 kwik 在编译 classpath；运行仍需 4 jar）。
- `javac` 编译 `KwikApiProbe.java`、`KwikBehaviorProbe.java`、`KwikEchoServer.java`、`KwikEchoClient.java`：全部 exit 0，JDK 21.0.11。
- 首次编译探针发现两处真实 API 约束（不是猜的）：`QuicConnection.isConnected()` 不存在；`ApplicationProtocolConnection` 的 `acceptPeerInitiatedStream` 是 default 方法，**不能**写成 lambda。改为 `new ApplicationProtocolConnection() { ... }` 后编译通过并跑通。
- 首次运行暴露 `ServerConnector.Builder` 未设 `withLogger` 时的 NPE（`ServerConnectorImpl.java:135`）；加 `withLogger(new NullLogger())` 后通过。

### 14.4 复现命令（PowerShell）

~~~powershell
$jdk = "D:\lsfdc\IDE\jdk-21\bin"
$kcp = ".research\kwik\kwik-0.12.5.jar;.research\quic-researcher\deps\agent15-4.0.jar;.research\quic-researcher\deps\hkdf-2.0.0.jar;.research\quic-researcher\deps\io.whitfin.siphash-2.0.1.jar"
& "$jdk\java.exe" -cp ".research\quic-researcher\out;$kcp" KwikApiProbe .research\quic-researcher\gen\server.p12
& "$jdk\java.exe" -cp ".research\quic-researcher\out;$kcp" KwikBehaviorProbe .research\quic-researcher\gen\server.p12
~~~

javap 复核（随时可重跑，全部放一行以避免 PowerShell 续行符）：

~~~powershell
& "D:\lsfdc\IDE\jdk-21\bin\javap.exe" -classpath ".research\kwik\kwik-0.12.5.jar" -public 'tech.kwik.core.QuicClientConnection$Builder' 'tech.kwik.core.QuicConnection' 'tech.kwik.core.QuicStream' 'tech.kwik.core.server.ServerConnector$Builder' 'tech.kwik.core.server.ApplicationProtocolConnectionFactory' 'tech.kwik.core.server.ApplicationProtocolSettings'
~~~

（PowerShell 中带 `$` 的嵌套类名需用单引号，否则 `$Builder` 会被当成变量展开。）

---

## 15. 关键陷阱清单（按踩坑概率排序）

1. `ServerConnector.builder()` 未 `withLogger` → `build()` NPE（`NullLogger` 是 `tech.kwik.core.log.NullLogger`，不是 agent15 的 Logger）。
2. `ApplicationProtocolConnection` 不能 lambda（default 方法）。`ApplicationProtocolConnectionFactory` 也不能 lambda（继承多个 default 设置方法）。
3. 工厂返回的 `ApplicationProtocolConnection` 非 null 时，框架随后覆盖 `setPeerInitiatedStreamCallback` 为 `acceptPeerInitiatedStream`；不要再自行设置回调来“抢”。
4. 服务端在工厂里设 `ConnectionListener` 收不到 `connected`（emit 在工厂调用之前）。把工厂当接入点；`disconnected` 正常收。
5. 自定义 `ServerConnectionConfig` 不设流数 = 0；且 `maxTotal...` 配置值被 `merge` 丢弃，需要工厂覆写。
6. `customTrustManager` + 无匹配 DNS SAN → `CertificateUnknownAlert: servername does not match`；IP SAN 不被 `DefaultHostnameVerifier` 支持；`noServerHostnameVerification()` 会打印安全警告（仅 pin 认证场景评审后使用）。
7. `checkServerTrusted` 的 `authType` 永远是 `"RSA"`；只认 `CertificateException`，别抛 checked 以外的异常。
8. `InputStream.close()` 是 abortReading(0)，会 STOP_SENDING；正常读完到 `-1` 再收尾。`QuicStream` 无 `close()`。
9. `connectTimeout` 只管握手；读无超时；中断阻塞 `read` 不会醒；需 `abortReading`/关闭连接。
10. `createStream` 额度耗尽时阻塞无公开 timeout；对端不读导致写阻塞时写线程会被堵，必须上应用层背压与专用 writer。
11. `OutputStream.flush()` 是 no-op，不能当作“已发送/已确认”；`close()` 发 FIN 也不等于对方读完。要等对端回执/应用层 ACK。
12. ALPN 不匹配实测是 `ConnectException: Connection timed out after ...` 而非可读的 no_application_protocol；配置启动时自检。
13. `withPort(0)` 不允许；测试用 `withSocket(new DatagramSocket(0, InetAddress.getByName("127.0.0.1")))`。`localhost` IPv6 解析问题用 `preferIPv4()` 规避。
14. `close(0L, "ok")` 事件仍 `hasApplicationError()==true`；正常关闭用 `close()` / `closeAndWait()`。`closeAndWait(Duration)` 最多等 `4*PTO`，不要以为可无限等。
15. `defaultStreamReceiveBufferSize(Long)` 客户端只设 bidi 流缓冲和 connection buffer；uni 仍默认。要调 uni 请显式设。服务端 `maxConnectionBufferSize` 必须 ≥ 各流 buffer，否则 build 抛异常。
16. `withCertificate(InputStream,InputStream)` 已弃用且 agent15 4.0 只支持 RSA PKCS#8 PEM（换行符也挑剔）；用 `withKeyStore`。
17. 发送缓冲 50 KiB 固定，无公开 API 调整；一帧/包一条 `write(int)` 极低效。
18. 阻塞 `connect()` 与 `createConnection` 的线程都可能是网络线程；Minecraft 侧切线程，别在服务端 receiver 线程做耗时初始化。

---

## 16. 证据路径索引（可直接打开核对）

- 公共 API：`.research/quic-researcher/javap-public.txt`、`.research/quic-researcher/javap-public-nested.txt`
- 源码（关键行）：
  - 客户端 Builder/默认值：`.research/quic-researcher/src/tech/kwik/core/impl/QuicClientConnectionImpl.java`（101-121, 366-440, 1595-1801, 1941-1965）
  - 连接生命周期与回调节流：`.research/quic-researcher/src/tech/kwik/core/impl/QuicConnectionImpl.java`（172-175, 580-600, 821-843, 951-993, 1027）
  - 服务端默认配置与连接器：`.research/quic-researcher/src/tech/kwik/core/server/impl/ServerConnectorImpl.java`（73, 135, 170-181, 474-490, 512-652）
  - 服务端配置合并/流上限：`.research/quic-researcher/src/tech/kwik/core/server/impl/ServerConnectionConfigImpl.java`（33-46, 109-138, 202-209）
  - 服务端握手完成/工厂/流回调：`.research/quic-researcher/src/tech/kwik/core/server/impl/ServerConnectionImpl.java`（200, 308-310, 314-353, 432-439）
  - ALPN 注册/选择/回调安装：`.research/quic-researcher/src/tech/kwik/core/server/impl/ApplicationProtocolRegistry.java`（39-56）
  - 流创建/额度/回调调度：`.research/quic-researcher/src/tech/kwik/core/stream/StreamManager.java`（181-210, 303-305, 384-409, 508-550）
  - 50 KiB 发送缓冲/阻塞写：`.research/quic-researcher/src/tech/kwik/core/stream/SendBuffer.java`（39, 82-121, 154, 224）
  - 流写 close/flush：`.research/quic-researcher/src/tech/kwik/core/stream/StreamOutputStreamImpl.java`（48-50, 94-167）
  - 流读 EOF/reset/close/读超时：`.research/quic-researcher/src/tech/kwik/core/stream/StreamInputStreamImpl.java`（44-46, 139-251, 261-269）
  - agent15 证书链/verify/hostname/自定义 TM：`.research/quic-researcher/agent15-src/tech/kwik/agent15/engine/impl/TlsClientEngineImpl.java`（719-752, 944-967, 1039-1079）、`agent15-src/tech/kwik/agent15/engine/DefaultHostnameVerifier.java`（37-108）、`agent15-src/tech/kwik/agent15/handshake/CertificateMessage.java`（131-175）
  - TlsServerEngineFactory（keystore/PEM）：`.research/quic-researcher/agent15-src/tech/kwik/agent15/engine/TlsServerEngineFactory.java`
- 运行输出：`.research/quic-researcher/probe-run.log`（19:15:47 完成，2026-12-20）、`.research/quic-researcher/behavior-run.log`（19:17:12）
- 编译验证：`.research/quic-researcher/test/KwikEchoServer.java`、`KwikEchoClient.java`、`MinimalApiCompile.java`、`KwikApiProbe.java`、`KwikBehaviorProbe.java`；class 输出 `.research/quic-researcher/out/`
- 依赖与许可证：`.research/quic-researcher/deps/`（agent15/hkdf/siphash 的 jar+pom、kwik-0.12.5.module、common-parent-18.pom）
- 自签测试证书元数据：`.research/quic-researcher/gen/server.p12`（SHA-256 指纹 `53a6b84d48bfee52fc93f56625db053d918ff019b38c37b32ea458e6c29eafc5`；仅本机测试）

**结论适用范围**：以上行为由 Kwik 0.12.5 / agent15 4.0 源码与 JDK 21.0.11 实测得出。Kwik 版本升级后 `ServerConnector.Builder` 的 logger/流上限/合并语义等实现细节可能变化，升级前请重新跑 `javap` 和本调研的探针。
