# Phase 1 QUIC 传输内核 API 文档（top.lsfstudio.quic.transport）

> 版本：0.1.0-alpha.1 阶段；实现基于 Kwik 0.12.5 + agent15 4.0 + BouncyCastle bcpkix-jdk18on 1.78.1。
> 源码目录：`src/main/java/top/lsfstudio/quic/transport/`；测试目录：`src/test/java/top/lsfstudio/quic/transport/`。
> 本文所有签名与源码一致，测试结果见第 9 节。

## 1. 设计摘要

- **只做原始 QUIC 双向流**（不是 HTTP/3）。每个 `QuicClientSession` 持有一个已建立的 `QuicClientConnection` 和一条已创建的客户端发起双向 `QuicStream`。
- **证书身份 = 显式配置的叶子证书 SHA-256 指纹**。`QuicClientTransport.connect` 安装 `PinnedTrustManager`（指纹常量时间比较 + `checkValidity()`），同时调用 Kwik 的 `noServerHostnameVerification()`，因为服务端证书是首次启动自签、SAN 只有 `localhost/127.0.0.1`，而客户端会用任意公网域名/物理 IP 连接。hostname 不参与身份判断；**从不调用 `noServerCertificateCheck()`**，证书校验始终存在。
- **安全失败与可回退失败分离**：指纹不匹配/证书过期等抛 `QuicSecurityException`（`fallbackAllowed()==false`）；超时/无监听/DNS/ALPN 不匹配等抛 `QuicUnavailableException`（`fallbackAllowed()==true`）。
- **服务端回调绝不阻塞**：Kwik 的 `acceptPeerInitiatedStream` 只做流方向校验并 `executor.execute(...)`，实际业务在注入的 `Consumer<QuicStream>` 中执行。
- **流数量双写**：`ServerConnectionConfig` 与 `ApplicationProtocolConnectionFactory` 的 `maxConcurrent/`maxTotal…Streams` 都由传输层设置；只接受客户端发起的双向流。
- 支持 `port(0)` 随机端口，绑定后 `port()` 返回实际端口；`close()` 幂等释放 UDP 端口。
- 明文/无认证模式不存在于本 API：没有 insecure 开关。

## 2. 类清单

| 类 | 作用 |
|---|---|
| `CertificatePin` | SHA-256 指纹值对象；解析裸 HEX / `host:port=HEX`（IPv6 用 `[::1]:port=HEX`）；可按 host+port 限定；常量时间匹配 |
| `PinnedTrustManager` | `X509TrustManager`：只信任 pin 的叶子证书，校验指纹与有效期，记录可判定的 `Rejection` |
| `SecurityFailureReason` | 安全失败原因枚举 |
| `QuicTls` | BouncyCastle 自签 RSA 2048 证书生成、PEM 保存/读取、内存 PKCS12 KeyStore、指纹十六进制格式化 |
| `QuicServerTransport` | Kwik 服务端封装：绑定 UDP、ALPN、流限制、工厂、方向校验、Executor 分发、close |
| `QuicClientTransport` | 静态入口 `connect(...)` → `QuicClientSession`，失败分类 |
| `QuicClientOptions` | 客户端选项（ALPN/超时/流上限/IPv4 偏好） |
| `QuicClientSession` | `QuicClientConnection connection()` + `QuicStream stream()`，`AutoCloseable` |
| `QuicTransportException` / `QuicSecurityException` / `QuicUnavailableException` | 可判定的失败分类 |

## 3. 公共 API 参考

### 3.1 `CertificatePin`

~~~java
public final class CertificatePin {
    public static final int SHA256_BYTES = 32;

    public static CertificatePin parse(String spec);        // 裸 HEX 或 host:port=HEX
    public static List<CertificatePin> parseAll(String text); // 逗号/分号/换行分隔；# 注释
    public static CertificatePin of(X509Certificate certificate);
    public static CertificatePin ofHex(String hex);
    public static CertificatePin fromSha256(byte[] sha256);
    public static CertificatePin forEndpoint(String host, int port, String hex);

    public String hex();             // 64 个小写十六进制字符
    public byte[] sha256();          // 副本，32 字节
    public String boundHost();       // 未绑定时 null
    public int boundPort();          // 未绑定时 -1
    public boolean isEndpointBound();
    public boolean appliesTo(String host, int port); // 绑定 pin 要求 host 忽略大小写相等且端口相等
    public boolean matchesSha256(byte[] candidate);
    public boolean matches(X509Certificate certificate);
    public static byte[] sha256(X509Certificate certificate);
}
~~~

`parse` 接受的写法：

- 裸指纹：`a1b2...`（64 hex；允许 `:`、空格、`-` 作为分隔，大小写不敏感）。
- `play.example.com:25565=HEX`；IPv6 必须加方括号：`[::1]:25565=HEX`。
- `parse` 不校验调用参数 host；`appliesTo` 负责目标绑定校验。格式错误抛 `IllegalArgumentException`。

### 3.2 `PinnedTrustManager` 与安全失败标记

~~~java
public final class PinnedTrustManager implements X509TrustManager {
    public record Rejection(SecurityFailureReason reason, String detail) {}
    public PinnedTrustManager(CertificatePin pin);
    public CertificatePin pin();
    public Rejection lastRejection();   // 通过则为 null；拒绝时为机器可判定原因 + 详情
    public boolean rejected();
    @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException;
    @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException;
    @Override public X509Certificate[] getAcceptedIssuers();
}
~~~

`SecurityFailureReason` 枚举：

| 值 | 含义 |
|---|---|
| `PIN_SCOPE_MISMATCH` | 配置的 `host:port=HEX` pin 被用于别的端点 |
| `NO_SERVER_CERTIFICATE` | 服务端没有证书 |
| `PIN_MISMATCH` | 叶子证书 `chain[0]` 的 SHA-256 与 pin 不符 |
| `CERTIFICATE_NOT_YET_VALID` | 叶子证书 `notBefore` 未到 |
| `CERTIFICATE_EXPIRED` | 叶子证书已过 `notAfter` |
| `CERTIFICATE_INVALID` | 证书编码/签名校验过程中的其它错误 |
| `HOSTNAME_MISMATCH` | 证书 alert 报告 hostname 不匹配（当前 `connect` 已禁用 hostname 校验，保留给未来严格模式） |

行为细节：

- `checkServerTrusted` 只使用 `chain[0]`（agent15 把 leaf 放在第一个 CertificateEntry），用 `MessageDigest.isEqual` 做常量时间比较；匹配后调用 `leaf.checkValidity()`。
- `authType` 被忽略：agent15 4.0 固定传 `"RSA"`，即使 ECDSA 也一样。
- 拒绝时先写入 `lastRejection()` 再抛 `CertificateException`。Kwik/agent15 会把该异常折叠成 `BadCertificateAlert`，`connect()` 只剩 `ConnectException: Handshake error: ... certificate validation failed`，所以 `QuicClientTransport` 依赖 `trustManager.lastRejection()` 来区分安全失败与可用性失败。
- 成功调用会清除 `lastRejection`（新的一次握手可重用同一个 manager）。本传输每次 `connect` 都新建一个 manager。
- `checkClientTrusted` 直接抛 `CertificateException`（客户端不做双向证书认证）。

### 3.3 `QuicTls`

~~~java
public final class QuicTls {
    public static final String DEFAULT_KEY_ALIAS = "server";
    public static final int RSA_KEY_SIZE = 2048;

    public record KeyMaterial(X509Certificate certificate, PrivateKey privateKey) {
        public byte[] sha256();
        public String sha256Hex();
        public CertificatePin pin();
    }

    public static KeyMaterial generateSelfSigned(String commonName)
            throws GeneralSecurityException, IOException; // 365 天；SAN=commonName
    public static KeyMaterial generateSelfSigned(String commonName, Duration validity)
            throws GeneralSecurityException, IOException;
    public static KeyMaterial generateSelfSigned(String commonName, Duration validity,
                                                 Collection<String> alternativeNames)
            throws GeneralSecurityException, IOException;

    public static void savePem(Path certificatePem, Path privateKeyPem, KeyMaterial material)
            throws IOException;
    public static KeyMaterial loadPem(Path certificatePem, Path privateKeyPem)
            throws IOException, GeneralSecurityException;
    public static KeyStore inMemoryKeyStore(KeyMaterial material, char[] keyPassword)
            throws GeneralSecurityException, IOException;
    public static KeyStore inMemoryKeyStore(KeyMaterial material, String alias, char[] keyPassword)
            throws GeneralSecurityException, IOException;

    public static String sha256Hex(X509Certificate certificate);
    public static String sha256Hex(byte[] data);
}
~~~

- `generateSelfSigned`：JDK `KeyPairGenerator` 生成 RSA 2048；BouncyCastle `JcaX509v3CertificateBuilder` 生成 X.509 v3：`BasicConstraints(false)`、`KeyUsage(digitalSignature|keyEncipherment)`、`ExtendedKeyUsage(id_kp_serverAuth)`、SubjectAlternativeName。CN 总是加入 SAN；`alternativeNames` 追加 DNS 名。IP 字面量同时写成 `iPAddress`（type 7）和 `dNSName`（type 2）——后者是为了兼容 Kwik/agent15 只读 dNSName 的 verifier；由于连接时 hostname 校验已关闭，身份仍由 pin 保证。
- 生成时会用私钥对随机 challenge 做一次 `SHA256withRSA` 签名并验证，防止密钥不匹配。
- `savePem`：证书写 `-----BEGIN CERTIFICATE-----`；私钥写未加密 PKCS#8 `-----BEGIN PRIVATE KEY-----`；在支持 POSIX 的平台上尽力把私钥文件权限设为 `rw-------`（Windows 忽略，需由部署方通过 ACL 保护）。
- `loadPem`：读取 PEM 证书；私钥支持 PKCS#8 `PRIVATE KEY` 与 OpenSSL 常见 `RSA PRIVATE KEY`（PEMKeyPair）。不支持加密私钥。加载后会验证私钥与证书公钥匹配。
- `inMemoryKeyStore`：`KeyStore.getInstance("PKCS12")`，`load(null,null)` 后 `setKeyEntry`；别名默认 `"server"`，仅供 `ServerConnector.withKeyStore` 在内存中使用。
- `KeyMaterial.sha256Hex()` 与 `CertificatePin.hex()` 相同：叶子证书 DER 的 SHA-256，小写 64 hex（等于 `keytool` 输出去掉冒号转小写）。

### 3.4 `QuicServerTransport`

~~~java
public final class QuicServerTransport implements AutoCloseable {
    public static final String DEFAULT_ALPN = "lsf-quic/1";
    public static final int DEFAULT_MAX_BIDIRECTIONAL_STREAMS = 16;
    public static final long DEFAULT_MAX_TOTAL_BIDIRECTIONAL_STREAMS = 64;
    public static final long DEFAULT_MAX_BIDIRECTIONAL_STREAM_BUFFER_SIZE = 1_000_000L;
    public static final long DEFAULT_MAX_UNIDIRECTIONAL_STREAM_BUFFER_SIZE = 65_536L;
    public static final long DEFAULT_MAX_CONNECTION_BUFFER_SIZE = 4_000_000L;
    public static final Duration DEFAULT_HANDSHAKE_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(30);
    public static final long APPLICATION_ERROR_INVALID_STREAM_DIRECTION = 0x51L;
    public static final long APPLICATION_ERROR_STREAM_HANDLER_FAILED = 0x52L;

    public static Builder builder();

    public int port();                         // 绑定后的实际 UDP 端口（port(0) 时特别有用）
    public InetSocketAddress localAddress();
    public String alpn();
    public CertificatePin certificatePin();    // 本服务端证书的指纹，可展示给管理员
    public boolean isClosed();
    @Override public void close();             // 幂等：停止接收、关闭全部连接、释放 socket
}
~~~

`Builder`（链式）：

| 方法 | 默认 | 说明 |
|---|---|---|
| `port(int)` | 必填 | UDP 端口，0 = 随机端口；负数/超界抛 `IllegalArgumentException` |
| `bindAddress(InetAddress)` | `null` = 通配地址 | 建议显式 `InetAddress.getByName("0.0.0.0")` 或配置的绑定地址 |
| `alpn(String)` | `"lsf-quic/1"` | 必须与客户端选项、`QuicProtocol.ALPN` 一致 |
| `keyMaterial(QuicTls.KeyMaterial)` | 必填 | 服务端身份 |
| `executor(Executor)` | 必填 | 流处理线程池；不要传同步 inline executor |
| `streamHandler(Consumer<QuicStream>)` | 必填 | 每条通过校验的流的所有权交给它 |
| `maxBidirectionalStreams(int)` | `16` | 对端并发 bidi 上限（≥1） |
| `maxTotalBidirectionalStreams(long)` | `64` | 生命周期内对端 bidi 总数（≥ 并发上限） |
| `maxBidirectionalStreamBufferSize(long)` | `1_000_000` | 每流接收窗 |
| `maxUnidirectionalStreamBufferSize(long)` | `65_536` | 单向流接收窗（并发 uni 固定 0） |
| `maxConnectionBufferSize(long)` | `4_000_000` | 连接级接收窗，必须 ≥ 两个流缓冲中较大者 |
| `handshakeTimeout(Duration)` | `10s` | Kwik 握手超时 |
| `idleTimeout(Duration)` | `30s` | 传给 `ServerConnectionConfig.maxIdleTimeout`，毫秒数需在 1..`Integer.MAX_VALUE` |
| `start() throws IOException` | — | 校验配置、绑定 UDP、生成内存 KeyStore、构建并启动 `ServerConnector` |

校验/行为：

- 必需字段缺失抛 `IllegalStateException`；数值非法抛 `IllegalArgumentException`；启动 I/O 失败抛 `IOException` 并清理 socket/connector。
- 内部创建 `DatagramSocket(null)` → `bind(new InetSocketAddress(bindAddress, port))`；因为 Kwik 的 `withPort(0)` 会抛异常，因此用自建 socket 走 `withSocket`。**实际端口用 `transport.port()` 读取**。
- `ServerConnector.builder()` 每次都会 `withLogger(new NullLogger())`（0.12.5 不设置会 NPE）。
- `ServerConnectionConfig` 设置：`maxIdleTimeout`、`maxConnectionBufferSize`、两个 stream buffer、`maxOpenPeerInitiatedBidirectionalStreams=maxBidirectionalStreams`、`maxOpenPeerInitiatedUnidirectionalStreams=0`、`maxTotal…`、`retryRequired(false)`、`connectionIdLength(8)`。
- 工厂 `ApplicationProtocolConnectionFactory` 同时覆写 `maxConcurrentPeerInitiatedBidirectionalStreams()` 与 `maxTotalPeerInitiatedBidirectionalStreams()`，以及 uni=0；这是因为 Kwik 0.12.5 的 total 实际只从协议设置取，且并发上限会在合并时被工厂值限制。
- `createConnection` 返回匿名 `ApplicationProtocolConnection`；其 `acceptPeerInitiatedStream(QuicStream)` 转发到内部方法：先判断 `stream.isBidirectional() && stream.isClientInitiatedBidirectional()`，不满足则 `abortReading(code)` + `resetStream(code)`，`code=0x51`；满足则 `executor.execute(() -> streamHandler.accept(stream))`。若 executor 拒绝或 handler 抛出 `Throwable`，双向 `abortReading/resetStream(0x52)`。Kwik 回调线程上只做 O(1) 的工作，不阻塞。
- `close()`：`AtomicBoolean` 保证幂等；调用 `connector.close()`（停止接受新连接、关闭所有连接、最多等 30s），随后 socket 被 connector 关闭；测试验证 close 后可立即在同一端口重新绑定 UDP。
- `NullLogger` 不会输出 Kwik 日志；可在调用方用 SLF4J/日志系统记录 `certificatePin()`、`localAddress()` 等。

### 3.5 客户端：`QuicClientTransport` / `QuicClientOptions` / `QuicClientSession`

~~~java
public final class QuicClientTransport {
    public static QuicClientSession connect(String host, int port, CertificatePin pin)
            throws QuicTransportException;
    public static QuicClientSession connect(String host, int port, CertificatePin pin,
                                            QuicClientOptions options) throws QuicTransportException;
    public static QuicClientSession connect(String host, int port, String pinSpec)
            throws QuicTransportException;
    public static QuicClientSession connect(String host, int port, String pinSpec,
                                            QuicClientOptions options) throws QuicTransportException;
}

public final class QuicClientSession implements AutoCloseable {
    public QuicClientSession(QuicClientConnection connection, QuicStream stream);
    public QuicClientConnection connection();
    public QuicConnection quicConnection();    // 同一对象按 Kwik 基础接口返回
    public QuicStream stream();                // 已创建的客户端发起双向流
    public int streamId();                     // 客户端发起双向流通常为 0,4,8,...
    public boolean isOpen();                   // connection.isConnected()
    @Override public void close();             // 立即 close()，NO_ERROR，非阻塞
    public void closeGracefully(Duration maxWait); // closeAndWait，最多 min(maxWait,4*PTO)
    public void close(long applicationErrorCode, String reason);
}
~~~

`QuicClientOptions`（不可变，Builder）：

| 方法 | 默认 | 说明 |
|---|---|---|
| `alpn(String)` | `"lsf-quic/1"` | 必须非 blank |
| `connectTimeout(Duration)` | `5s` | Kwik 握手超时，≥1ms；超时抛 `QuicUnavailableException` |
| `idleTimeout(Duration)` | `30s` | Kwik `maxIdleTimeout`，≥10ms |
| `maxPeerInitiatedBidirectionalStreams(int)` | `0` | 允许**服务端向客户端**开的 bidi 流数 |
| `maxPeerInitiatedUnidirectionalStreams(int)` | `0` | 允许服务端向客户端开的 uni 流数 |
| `preferIpv4(boolean)` / `preferIPv4()` | `true` | 默认调用 Kwik `preferIPv4()`；Windows 上避免 `localhost` 解析到 `::1` 导致 IPv4 绑定服务端收不到 |
| `defaults()` / `builder()` / `build()` | — | 非法值（非正超时、负数流数、空 ALPN）抛 `IllegalArgumentException` |

`connect(host, port, pin, options)` 执行顺序：

1. 校验 host 非 blank、端口 1..65535；校验 `pin.appliesTo(host, port)`。若 pin 带有 `host:port=` 绑定而目标不匹配，直接抛 `QuicSecurityException(PIN_SCOPE_MISMATCH)`（安全失败，禁止回退，不会发起握手）。
2. 新建 `PinnedTrustManager(pin)`。
3. `QuicClientConnection.newBuilder().host(host).port(port).applicationProtocol(options.alpn()).connectTimeout(...).maxIdleTimeout(...).maxOpenPeerInitiatedBidirectionalStreams(...).maxOpenPeerInitiatedUnidirectionalStreams(...).customTrustManager(trustManager)`，按选项 `preferIPv4()`，并始终 `noServerHostnameVerification()`（只关闭 DNS/CN 匹配，见第 6 节）。**从不调用 `noServerCertificateCheck()`**。
4. `build()` → `connection.connect()`（阻塞握手）→ `connection.createStream(true)`（创建第一条客户端发起双向流）→ 返回 `QuicClientSession`。
5. 任一步 `IOException`：先尽力 `connection.close()` 清理，再分类异常（见 3.6）。非受检异常（`IllegalArgumentException`/`IllegalStateException` 等）清理后原样抛出。
6. 成功后会话由调用者负责 `close()`；`server.close()` 也会关闭该服务端的所有连接。

说明：`connect` 不接收 `hostname` 作为身份依据，`host` 只用于 DNS 解析与 SNI/证书请求目标；身份完全由 pin 决定。`connect(String pinSpec)` 重载会调用 `CertificatePin.parse`；格式非法时的 `IllegalArgumentException` 不包装成 `QuicTransportException`。

### 3.6 异常体系

~~~java
public class QuicTransportException extends IOException {
    public enum Category { SECURITY, UNAVAILABLE }
    public Category category();
    public boolean fallbackAllowed();   // 仅 UNAVAILABLE 为 true
    public boolean isSecurityFailure();
}
public final class QuicSecurityException extends QuicTransportException {
    public QuicSecurityException(SecurityFailureReason reason, String message, Throwable cause);
    public QuicSecurityException(SecurityFailureReason reason, String message);
    public SecurityFailureReason reason();
}
public final class QuicUnavailableException extends QuicTransportException {
    public QuicUnavailableException(String message, Throwable cause);
    public QuicUnavailableException(String message);
}
~~~

分类表（实测）：

| 场景 | 结果 | fallbackAllowed |
|---|---|---:|
| 正确 pin（即使 hostname 与证书 SAN 不同） | 成功，返回 session | — |
| 错误 pin（`PinnedTrustManager` 记录 `PIN_MISMATCH`） | `QuicSecurityException(PIN_MISMATCH)`，`getCause()` 保留 Kwik `ConnectException` | **false** |
| pin 绑定给别的 host/port | `QuicSecurityException(PIN_SCOPE_MISMATCH)`（不发起网络） | **false** |
| 证书过期/未生效/编码错误 | `QuicSecurityException(对应 reason)` | **false** |
| 服务端无监听/静默丢包/握手超时 | `QuicUnavailableException`（`message` 含 `unavailable`；实测 300ms → ~307ms） | true |
| ALPN 两端无交集 | `QuicUnavailableException`（0.12.5 实测客户端表现为 `ConnectException: Connection timed out after ...`） | true |
| DNS 解析失败/`SocketException`/普通握手失败 | `QuicUnavailableException` | true |
| 证书 alert（如 `CertificateUnknownAlert`）但 trust manager 未记录 rejection | `QuicSecurityException(CERTIFICATE_INVALID/HOSTNAME_MISMATCH)` | **false** |

推荐调用方判断（与当前 `QuicClientBridge` 一致）：

~~~java
try {
    QuicClientSession session = QuicClientTransport.connect(dialHost, dialPort, dialPin, options);
    // use session.stream()
} catch (QuicSecurityException e) {
    // 安全失败：禁止回退 TCP，记录 e.reason() 和 e.getMessage()
} catch (QuicTransportException e) {
    if (!e.fallbackAllowed()) { /* 禁止回退 */ }
    else { /* 允许按配置回退原版 TCP */ }
}
~~~

## 4. 最小用法示例

### 4.1 服务端（与 `QuicServerService` 一致）

~~~java
QuicTls.KeyMaterial identity = QuicTls.loadPem(certPath, keyPath);
// 首次启动可改为：
// QuicTls.KeyMaterial identity = QuicTls.generateSelfSigned(
//         "LSF QUIC Server", Duration.ofDays(3650), List.of("localhost", "127.0.0.1"));
// QuicTls.savePem(certPath, keyPath, identity);
// LOGGER.info("client pin line: <server-host>:{}={}", serverPort, identity.sha256Hex());

ExecutorService streamExecutor = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("lsf-quic-server-stream-", 0).factory());

QuicServerTransport transport = QuicServerTransport.builder()
        .port(serverPort)
        .bindAddress(InetAddress.getByName("0.0.0.0"))
        .alpn(QuicProtocol.ALPN)
        .keyMaterial(identity)
        .executor(streamExecutor)
        .streamHandler(QuicServerService::handleStream) // Consumer<QuicStream>
        .maxBidirectionalStreams(1)
        .maxTotalBidirectionalStreams(1)
        .maxBidirectionalStreamBufferSize(1_048_576)
        .maxConnectionBufferSize(4_194_304)
        .handshakeTimeout(Duration.ofMillis(3000))
        .idleTimeout(Duration.ofMillis(30000))
        .start();

int actualPort = transport.port();
CertificatePin serverPin = transport.certificatePin(); // 可发布给管理员
// shutdown: transport.close();
~~~

服务端 handler 内自行执行阻塞读写，因为已运行在注入的 executor 上；它必须处理 `IOException`，并负责读完/关闭流（参考测试里的 echo handler）。

### 4.2 客户端（与 `QuicClientBridge` 的 pin 匹配逻辑配合）

~~~java
// 配置中存 host:port=HEX；按“用户输入的 host + 目标端口”匹配到对应 scoped pin。
CertificatePin logicalPin = findPin(target.host(), target.port());
if (logicalPin == null) { /* 没有 pin：按配置选择 TCP 或拒绝 */ }

QuicClientOptions options = QuicClientOptions.builder()
        .alpn(QuicProtocol.ALPN)
        .connectTimeout(Duration.ofMillis(1500))
        .idleTimeout(Duration.ofMillis(30000))
        .build();

// DNS 已解析成物理目标 IP；身份仍是上面根据逻辑 host:port 选中的那把 pin。
CertificatePin dialPin = CertificatePin.ofHex(logicalPin.hex());

try (QuicClientSession session = QuicClientTransport.connect(dialHost, dialPort, dialPin, options)) {
    InputStream in = session.stream().getInputStream();
    OutputStream out = session.stream().getOutputStream();
    // 原始可靠字节流：自己加长度前缀/协议头
    // ...
    // 正常结束写方向用 out.close() 发 FIN；正常读完 in 到 -1；最后 session.close()。
} catch (QuicSecurityException e) {
    // 禁止 TCP 回退；记录 e.reason()
    LOGGER.error("QUIC identity failure: {} ({})", e.getMessage(), e.reason());
} catch (QuicTransportException e) {
    if (e.fallbackAllowed()) { /* 按配置回退 TCP */ }
    else { /* 禁止回退 */ }
}
~~~

> 如果直接把 `host:port=HEX` 传给 `connect(host, port, pin)`，`appliesTo` 会在握手前检查绑定；匹配才继续。若像 bridge 一样把逻辑地址 pin 与物理目标分开（先按逻辑地址选 pin，再用 IP 直连），需要按上面演示用 `CertificatePin.ofHex(pin.hex())` 去除绑定——此时安全前提是 `findPin` 已严格按用户输入的逻辑 `host:port` 匹配过。

### 4.3 首次启动生成身份与指纹

~~~java
QuicTls.KeyMaterial material = QuicTls.generateSelfSigned(
        "LSF QUIC Server", Duration.ofDays(3650), List.of("localhost", "127.0.0.1"));
QuicTls.savePem(certPath, keyPath, material);
String fingerprintHex = material.sha256Hex(); // 64 hex，客户端配置 host:port=HEX 使用此值
CertificatePin pin = material.pin();
~~~

客户端配置示例：

~~~toml
[client]
trusted_server_pins = ["play.example.com:25565=0123...cdef"]
~~~

## 5. 流与线程语义（接入注意事项）

- **接受流**：Kwik 在 peer 发起流的第一个 STREAM 帧到达后，在连接专属单线程 `callbacks-<id>-1` 上调用 `acceptPeerInitiatedStream`；我们的实现只做轻量方向校验/Executor 投递。实际 `streamHandler` 在注入的 `Executor` 上运行。因此不要向 `streamHandler` 传同步执行器；跨线程访问 Minecraft 状态必须再切回主线程/原版 PacketListener 调度器。
- **方向**：只接受 `isBidirectional() && isClientInitiatedBidirectional()`。单向流/意外方向立即 `abortReading(0x51)` + `resetStream(0x51)`，不调用 handler。服务端配置 uni 并发为 0 并在工厂声明 0，作为第二道防线。
- **流上限**：服务端默认并发 16、总 64；项目当前 `QuicConfig` 默认 Phase 1 为 1/1（每个 QUIC 连接一条流）。超限时客户端的 `createStream` 会阻塞（Kwik 语义，不抛异常）；总流数耗尽后即使旧流关闭也不会再发额度。若需要重开流，应新建 QUIC 连接或调大配置。
- **半关闭**：`OutputStream.close()` 只关闭该流的发送方向（FIN）；`InputStream.read()` 读到 peer FIN 后返回 `-1`；`InputStream.close()` 是 `abortReading(0)` 会发 STOP_SENDING。不要用它当正常收尾；正常收尾 = 读完到 `-1` + `out.close()`。
- **背压**：Kwik 写缓冲约 50 KiB/流（固定）+ 服务端/客户端接收窗。`QuicClientTransport.connect` 创建的流没有单独的写超时；不要把阻塞 `write` 放在 Minecraft 主线程。本传输不改变 Kwik 的背压机制，服务端 buffer 大小由 builder 控制。
- **关闭**：`QuicClientSession.close()` 调 Kwik `connection.close()`，会立即中止所有流；阻塞的 `read` 将抛 `StreamClosedException`（IOException 子类）。`QuicServerTransport.close()` 关闭 connector 并等待其连接关闭（最多 30s，Kwik 行为），幂等。测试确认关闭后可立即重新绑定同一 UDP 端口。
- **超时**：`QuicClientOptions.connectTimeout` 只约束握手；`idleTimeout` 是空闲超时（两端取 min）。0.12.5 的流读没有公开读超时；取消阻塞读要用 `stream.abortReading(...)` 或关闭连接。当前 Phase 1 依赖 QUIC idle timeout + 上层关闭。
- **ALPN**：两端默认都是 `"lsf-quic/1"`；必须与 `QuicProtocol.ALPN` 一致。不匹配在 0.12.5 客户端表现为握手超时报 `QuicUnavailableException`（可回退）。

## 6. 身份校验策略（重要）

1. **身份依据是显式配置的叶子证书 SHA-256 指纹**：`CertificatePin` 在客户端配置中按 `host:port=HEX` 选择，`PinnedTrustManager` 在 TLS 握手证书校验阶段强制匹配。这是方案.md `13.1 允许的“明确配置的证书公钥指纹”路径。
2. **故意关闭 hostname 校验**：`QuicClientTransport.connect` 调用 `noServerHostnameVerification()`。服务端证书首次启动自签，默认 SAN 只有 `localhost/127.0.0.1`；客户端可能通过任意公网域名或解析后的物理 IP 连接。hostname 不是身份依据，因此不应因域名不匹配拒绝正确 pin 的连接。测试 `pinIsTheIdentitySoOtherHostNamesStillConnectWithCorrectPin` 验证：证书仅 `CN/SAN=localhost`、连接 `host=127.0.0.1`、正确 pin → 成功。
3. **没有关闭证书校验**：从不调用 `noServerCertificateCheck()`；`customTrustManager` 始终为 `PinnedTrustManager`。指纹不匹配或证书过期/未生效依旧失败且 `fallbackAllowed()==false`。`checkValidity()` 在 `PinnedTrustManager` 内显式调用（agent15 不会自动调用）。
4. **安全提示**：Kwik 在每次 `noServerHostnameVerification()` 时会向 stdout 打印 `SECURITY WARNING: INSECURE configuration! ...`。这是预期警告，测试输出中会看到；身份由 pin 承担。若未来需要同时校验 hostname（例如改用公网 CA 证书），应新增严格策略而不是删除 pin 检查；当前 API 不提供 insecure 开关。
5. **pin 的签发/保存**：服务端首次启动生成 `server.p12` 等效的 PEM 文件（`server.crt`/`server.key`），管理员把 `material.sha256Hex()` 以 `<服务器地址>:<端口>=<hex>` 配置到客户端 `trusted_server_pins`。私钥不要进入客户端模组；轮换时同步更新 pin。允许配置多个不同 host:port 的 pin；同一个 host:port 配多个时 `QuicClientBridge` 取第一个并告警。

## 7. 测试与验证

测试类：`src/test/java/top/lsfstudio/quic/transport/CertificatePinAndTlsTest.java`、`QuicTransportIntegrationTest.java`。JUnit 5（BOM 5.10.2）。

手跑命令（JDK 21.0.11 + JUnit Platform Console standalone 1.10.2；临时下载 jar 在 `.research/quic-researcher/deps/`）：

~~~powershell
$jdk="D:\lsfdc\IDE\jdk-21\bin"
$cp=".research\quic-researcher\out-transport;.research\quic-researcher\out-transport-test;.research\kwik\kwik-0.12.5.jar;.research\quic-researcher\deps\agent15-4.0.jar;.research\quic-researcher\deps\hkdf-2.0.0.jar;.research\quic-researcher\deps\io.whitfin.siphash-2.0.1.jar;.research\quic-researcher\deps\bcpkix-jdk18on-1.78.1.jar;.research\quic-researcher\deps\bcprov-jdk18on-1.78.1.jar;.research\quic-researcher\deps\bcutil-jdk18on-1.78.1.jar;.research\quic-researcher\deps\junit-platform-console-standalone-1.10.2.jar"
& "D:\lsfdc\IDE\jdk-21\bin\java.exe" -cp $cp org.junit.platform.console.ConsoleLauncher execute --disable-banner --details=summary --select-class top.lsfstudio.quic.transport.CertificatePinAndTlsTest --select-class top.lsfstudio.quic.transport.QuicTransportIntegrationTest
~~~

最近一次手跑结果（日志 `.research/quic-researcher/transport-test-run.log`）：**13 tests found / 13 successful / 0 failed，约 11.8 秒**。

覆盖项：

- `CertificatePinAndTlsTest`（6 个）：裸 HEX/带冒号/scoped host:port/IPv6 解析；列表解析与注释；RSA 2048 自签生成（CN/SAN、SHA-256 与 `KeyMaterial.pin` 一致）；PEM 保存/读取往返（证书+PKCS#8 私钥）、内存 PKCS12 KeyStore 取回 key/cert；IPv4+IPv6/DNS SAN 生成；`PinnedTrustManager` 成功清除 marker、错误 pin 记录 `PIN_MISMATCH`、空链记录 `NO_SERVER_CERTIFICATE`；带空格 CN `"LSF QUIC Server"` + SAN `localhost/127.0.0.1` 的真实服务端生成调用。
- `QuicTransportIntegrationTest`（7 个）：
  1. `echoesMultiMegabytePayloadOverRealKwikBidirectionalStream`：真实本机 UDP Kwik 回环，4,194,441 字节（4 MiB+137）并发双向回声，字节逐一相等，stream id 0。
  2. `pinIsTheIdentitySoOtherHostNamesStillConnectWithCorrectPin`：证书仅 localhost SAN，`host=127.0.0.1` + 正确 pin 成功。
  3. `wrongPinIsASecurityFailureThatForbidsFallback`：错误 pin → `QuicSecurityException(PIN_MISMATCH)`、`fallbackAllowed()==false`；失败后正确 pin 仍可连接；错误端点 pin → `PIN_SCOPE_MISMATCH`、不可回退。
  4. `noListenerIsClassifiedUnavailableAndAllowsFallback`：被占用但静默的 UDP 端口，300ms 握手超时 → `QuicUnavailableException`、`fallbackAllowed()==true`。
  5. `alpnMismatchIsUnavailableForFallbackPurposes`：ALPN 不匹配 → `QuicUnavailableException`、可回退。
  6. `closeStopsSessionAndServerAndReleasesUdpPort`：会话 close → `isOpen()==false`；服务端 close 幂等、端口可立即重新绑定、之后连接得到 `UNAVAILABLE`。
  7. `unsupportedUnidirectionalStreamIsRefusedByTheTransportLimit`：服务端 uni 额度为 0 且方向校验存在，单向流永远不进入 handler。
- 手工 `javac --release 21` 编译 main + test：exit 0（本任务未修改 build.gradle）。Gradle 构建/测试由 lead 统一重跑，最终以 lead 的 `build/test-results/test` 与 `build/reports/tests/test` 为准。

测试输出中的 `SECURITY WARNING: INSECURE configuration! Server hostname verification is disabled...` 是 Kwik 在 `noServerHostnameVerification()` 时的标准输出，不代表 `noServerCertificateCheck()` 或未校验证书。测试仍完整执行 pin + `checkValidity`。

## 8. 与其他包的衔接

- `LsfQuic.ALPN` / `QuicProtocol.ALPN` 当前均为 `"lsf-quic/1"`，与 `QuicServerTransport.DEFAULT_ALPN`、`QuicClientOptions.DEFAULT_ALPN` 相同；调用方仍显式传 `.alpn(QuicProtocol.ALPN)` 以便未来修改。
- `QuicServerService` 已使用 `QuicTls.loadPem` / `generateSelfSigned` / `savePem`、`QuicServerTransport.builder()…start()`、`localAddress()/port()/alpn()/isClosed()/close()`。
- `QuicClientBridge` 已使用 `CertificatePin.parse/isEndpointBound/appliesTo/ofHex/hex`、`QuicClientOptions.builder().alpn().connectTimeout().idleTimeout().build()`、`QuicClientTransport.connect(host, port, pin, options)`、`QuicClientSession.stream()/streamId()/close()/close(appCode,reason)`，并按 `fallbackAllowed()` 分支。
- 其他包不应直接调用 Kwik API；需要新增传输能力时在本包增加方法并更新本文。

## 9. 已知限制与后续事项

- `QuicClientTransport.connect` 总会创建第一条客户端发起双向流；若对端是恶意/错误配置的 QUIC 服务端且通告 `max_streams_bidi=0`，`createStream(true)` 会按 Kwik 语义阻塞。自己的 `QuicServerTransport` 默认/配置都 ≥1，正常路径不会发生；对未知 QUIC 服务端可依赖 `connectTimeout` 只管握手的限制（Kwik 没有公开的 createStream 超时 API），因此在客户端策略上最好只连接配置了 pin 的受信服务端。
- 写侧发送缓冲约 50 KiB 固定是 Kwik 0.12.5 的实现限制；`QuicServerTransport` 的 buffer 配置只影响接收窗口。大流量/多流性能需靠应用层 WDRR/背压（后续 Phase）。
- 服务端目前只接受客户端发起的双向流，不提供服务端主动开流接口；Phase 1 的一条流设计足够；多流 Phase 会在本包扩展。
- `QuicTls` 不生成/解析加密私钥；`savePem` 写出的未加密 PKCS#8 私钥需由部署方文件权限保护（POSIX 上已自动设 0600 尽力而为）。
- `noServerHostnameVerification` 是明确身份策略（仅 pin）；若未来改回 PKI+hostname 校验，需要改动 `QuicClientTransport` 并补充严格模式测试。当前禁止 `noServerCertificateCheck()`。
- 版本升级 Kwik/agent15 后要重跑 `CertificatePinAndTlsTest`、`QuicTransportIntegrationTest` 与 docs/research/kwik-api.md 的探针，尤其 logger/流上限/异常文本行为可能变化。
