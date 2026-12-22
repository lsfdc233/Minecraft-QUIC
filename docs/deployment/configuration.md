# LSF QUIC 配置参考（Phase 6A）

> 基线：`main` `a03606b`。本文逐项来自真实的 `QuicConfig.SPEC`（NeoForge `ModConfigSpec`）和实际消费代码，
> 不是旧路线图中的示例 TOML。28 个字段的名称、默认值、整数范围由
> `src/test/java/top/lsfstudio/quic/QuicConfigSchemaTest.java` 锁定；以后修改 `QuicConfig` 时必须同步更新本文。

## 1. 配置文件、归属与职责

- 只注册了**一个 COMMON 配置**：`LsfQuic` 调用 `modContainer.registerConfig(ModConfig.Type.COMMON, QuicConfig.SPEC)`。
- 文件位置：`<游戏实例目录>/config/lsf_quic-common.toml`（专用服在服务端实例的 `config/` 下，客户端在客户端实例的 `config/` 下）。
- **客户端和服务端没有拆成两个文件**：同一文件用 `[client]`、`[server]`、`[multi_stream_spill]` 三段区分职责。
  服务端不读取 `[client]`；客户端不读取 `[server]`；`[multi_stream_spill]` 两端的 multi-stream relay 都会读取。
  配置不会由服务端同步/下发给客户端，Pin 也只存在于客户端本地配置。
- 当前**没有 `config_version` / schema version 字段，也没有自定义迁移器**；迁移由 NeoForge `ModConfigSpec` 的纠正流程完成（见 §6）。
- 没有运输模式枚举、QUIC 端口、scheduler 权重、frame/队列上限的配置键；这些由代码常量或 `server-port` 决定（见 §7）。
- 首次启动时 NeoForge 会创建默认配置文件（含每个字段的注释、Default、Range）。默认配置的完整性测试见 §8。

### 1.1 有效传输选择（没有单独的 `transport_mode` 开关）

`client.enabled`、`client.prefer_quic`、`client.packet_aware`、`client.multi_stream`、`client.fallback_tcp` 与 Pin 配置共同决定一次连接：

1. `client.enabled=false` 或 `client.prefer_quic=false`：不拦截连接，直接使用原版 TCP。
2. 目标 `host:port` 没有 Pin：`fallback_tcp=true` 时使用普通 TCP；`fallback_tcp=false` 时拒绝连接。
3. 目标有 Pin 配置但无可用 current Pin（只有 previous、或该端点的条目畸形）：**fail closed，无论如何都不回退 TCP**。
4. 有可用 Pin 且 `client.packet_aware=false`：尝试 pinned QUIC 原始隧道（ALPN `lsf-quic/1`）；非安全故障才按 `fallback_tcp` 决定是否改走 TCP。
5. `client.packet_aware=true`：先尝试 `/2`；若 `client.multi_stream=true` 则先尝试 `/3`，不可用时依次退回 `/2`、`/1`、TCP（后两者同样只对非安全故障生效）。
6. 任何证书/Pin 安全失败（`QuicSecurityException`）都不会回退 TCP；QUIC 会话建立后的 relay 失败也不会中途改走 TCP。

## 2. 生效与重启/重连语义

NeoForge spec 里**所有 28 个字段的 `RestartType` 都是 `NONE`**（测试断言），因此 NeoForge 允许热加载值；但实际代码只在特定时机读取：

| 读取时机 | 字段 | 实际要求 |
|---|---|---|
| 服务端 `ServerStartingEvent` 时只读一次 | `server.enabled`、`server.integrated_enabled`、`server.bind_address`、`server.backend_address`、`server.certificate_path`、`server.private_key_path`、`server.auto_generate_certificate`、`server.packet_aware`、`server.multi_stream`、`server.handshake_timeout_ms`、`server.idle_timeout_ms`、`server.max_bidirectional_streams`、`server.max_connections`、`server.stream_buffer_bytes`、`server.connection_buffer_bytes` | **修改后需要停止并重启服务端**；监听器、ALPN、证书、信号量、缓冲区不会在运行中重建。运行中把 `server.enabled` 改为 false 不会停掉已启动的监听器。 |
| 每次新的客户端连接尝试时读取 | `client.*` 全部字段 | 下一次连接生效，**不需要重启客户端进程**；已有 QUIC 会话不受影响。 |
| 动态读取 | `server.project_remote_address` | 在连接激活时（`ConnectionIntegrationMixin.channelActive`）以及每次 `getRemoteAddress()` 时读取。关闭只停止后续覆盖，已经写入的 `Connection.address` 不会回滚；变更建议放在维护窗口并重连。 |
| 每个新的 multi-stream 会话建立时读取 | `multi_stream_spill.*`（由 `QuicConfig.multiStreamSpillPolicy()` 在每次 `MultiStreamRelay.pump` 启动时求值） | 新会话生效，已有会话保留启动时的策略；不需要重启服务端。 |

表内“需要重启”是**实际生效**要求。没有做真实 NeoForge 配置热重载的端到端测试；以上读取点来自源码审计。

## 3. `[client]` 字段

本文件没有字段重命名或别名：升级时已有合法值保留，缺失字段补默认值，安全相关的迁移见 §6.5。

| 键 | 类型 | 默认 | 合法范围 | 归属 / 读取时机 | 重启要求 | 安全影响、约束与备注 |
|---|---|---|---|---|---|---|
| `client.enabled` | boolean | `true` | `true`/`false` | 仅客户端 bridge，每次连接 | 下一次连接生效 | 总开关。false 时不拦截任何连接，全部走原版 TCP；不会关闭服务端监听。 |
| `client.prefer_quic` | boolean | `true` | `true`/`false` | 仅客户端 bridge，每次连接 | 下一次连接生效 | false 时即使有 Pin 也不尝试 QUIC（退化为 TCP）。 |
| `client.packet_aware` | boolean | `false` | `true`/`false` | 仅客户端 bridge，每次连接 | 下一次连接生效 | 实验性 `/2` Frame v2 ALPN。需要服务端 `server.packet_aware=true`；服务端不支持时属于可回退的非安全故障，会继续尝试 `/1`/TCP（受 `fallback_tcp` 约束）。 |
| `client.multi_stream` | boolean | `false` | `true`/`false` | 仅客户端 bridge，每次连接 | 下一次连接生效 | 仅当 `client.packet_aware=true` 时才有作用；优先 `/3`。要求服务端 `server.packet_aware=true` 且 `server.multi_stream=true`；协商失败按 `/2`→`/1`→TCP 顺序尝试。无静态交叉校验。 |
| `client.fallback_tcp` | boolean | `true` | `true`/`false` | 仅客户端 bridge，每次连接 | 下一次连接生效 | 只控制**非安全**故障的 TCP 回退。证书/Pin 失败或端点只有 previous/畸形 Pin 时总是 fail closed，**不受此开关影响**。未配置 Pin 时 true 走 TCP，false 直接拒绝。 |
| `client.connect_timeout_ms` | int | `1500` | `100..30000` | 仅客户端 bridge，每次连接 | 下一次连接生效 | QUIC 握手/预检超时；超时后按上述回退规则处理。不是 TCP fallback 的连接超时（后者硬编码 5000 ms，见 §7）。 |
| `client.idle_timeout_ms` | int | `30000` | `5000..300000` | 客户端 QUIC 会话，每次连接 | 下一次连接生效 | QUIC idle timeout。与服务端 `server.idle_timeout_ms` 没有代码强制关系，建议两端相同（或客户端不更长）。 |
| `client.trusted_server_pins` | string 列表 | `[]` | 见 §3.1 | 仅客户端，每次连接尝试 | 下一次连接生效 | 唯一的信任根。SHA-256 指纹按 `host:port` 绑定；**没有关闭 Pin 校验的配置键**。默认空列表表示“没有配置 Pin”，此时不会尝试未校验的 QUIC。 |

### 3.1 `client.trusted_server_pins` 语法与规则

- 每项形如 `host:port=<64 位十六进制 SHA-256 指纹>`；这是 **current** Pin（旧配置的普通行语义不变，仍为 current）。
  指纹来自服务端证书 DER 的 SHA-256（小写十六进制，可带 `:`/`-`/空格分隔）。
- 计划轮换时，同一端点可再写一条 **previous**：`host:port=<old-hex>;previous_until=<带 Z 或 offset 的 ISO-8601 时刻>`，例如 `2027-01-31T00:00:00Z`。
  `previous_until` 必填；只在 `now < previous_until`（严格早于）接受旧证书，到期后旧证书是 `PREVIOUS_PIN_EXPIRED` 安全失败。
- 每端点最多使用一个 current 和一个 previous；按配置顺序第一个 current / 第一个 previous 生效，后续重复项只告警。
  previous 与 current 指纹相同会被忽略；只有 previous 没有 current 属于 MISCONFIGURED。
- `host` 必须按玩家在 Minecraft 多人游戏界面输入的 `host:port` 写（主机名大小写不敏感、端口精确匹配；IPv6 主机需写 `[::1]:25565=HEX`）。
  不绑定端点的裸指纹条目会被忽略并告警。
- 该端点的畸形条目（坏指纹、坏属性、缺 `previous_until`、无时区的时间等）会导致该端点 fail closed（拨号前拒绝，无明文 TCP 回退）。
  无法归属到任何端点的垃圾条目只告警；其他端点的坏条目不污染本端点。
- 已过期的 previous 仍留在解析后的 policy 中，只有旧证书真的出现时才在 TLS 握手拒绝，不会在加载时拒绝（新证书仍可由 current 正常连接）。
- Pin 只通过可信带外渠道写入本地文件；QUIC/TCP 网络输入不能新增、续期或替换 Pin。
- 该列表在 schema 层只校验“每个元素是 String”，具体格式由 `ServerPinResolver`/`TrustedPinEntry` 在连接时校验；格式错误不会在加载时抛异常，而是导致该端点 fail closed。

## 4. `[server]` 字段

同样无重命名：这一段的旧显式值在迁移时保留，新增字段使用 §4 表中默认值（`project_remote_address` 等保持保守默认）。

| 键 | 类型 | 默认 | 合法范围 | 归属 / 读取时机 | 重启要求 | 安全影响、约束与备注 |
|---|---|---|---|---|---|---|
| `server.enabled` | boolean | `true` | `true`/`false` | 服务端监听，启动时 | 需重启服务端 | 专用服默认启动 QUIC 监听；false 不启动监听（仍保留 TCP）。默认 true 意味着只要安装模组就会监听 UDP，需配合防火墙/`bind_address`。运行中改 false 不会停止现有监听器。 |
| `server.packet_aware` | boolean | `false` | `true`/`false` | 服务端监听，启动时 | 需重启服务端 | 额外注册 `/2` ALPN；永远保留 `/1` 原始隧道。客户端的 `client.packet_aware` 才决定它是否请求 `/2`。 |
| `server.multi_stream` | boolean | `false` | `true`/`false` | 服务端监听，启动时 | 需重启服务端 | 仅当 `server.packet_aware=true` 时有效（实际 `multiStream = packet_aware && server.multi_stream`）；额外注册 `/3` 五流 ALPN。生效时会在内存中提升流数/缓冲区（见 §6.2），不会回写 TOML。 |
| `server.project_remote_address` | boolean | `false` | `true`/`false` | 服务端 Mixin 与地址投影；连接激活时及每次 `getRemoteAddress()` | 动态；建议维护窗口重连 | **Phase 5D 实验性 opt-in，默认 false**。只对活跃的 `/2`、`/3` LSF 上下文把服务端观测到的初始 UDP 端点投影到 Minecraft/Youer 的语义地址（`Connection.address` 与活跃期间的 `getRemoteAddress()`）；TCP、`/1` 原始隧道和无 LSF 上下文的连接永不修改；Netty `channel.remoteAddress()` 不变。开启前必须验证 IP ban/限流/online-mode 行为。未完成实机验收前保持 false。 |
| `server.integrated_enabled` | boolean | `false` | `true`/`false` | 服务端监听，启动时 | 需重启服务端 | 仅单人/局域网集成服务器相关：专用服忽略。false 时跳过集成服务器；true 时也为集成服务器启动监听（实验性）。 |
| `server.bind_address` | string | `"0.0.0.0"` | 任意主机名/IP 字符串 | 服务端监听，启动时 | 需重启服务端 | QUIC 的 UDP 绑定地址，`InetAddress.getByName` 解析。`0.0.0.0` 监听所有接口；建议在公网用防火墙限制。无 schema 校验：非法地址在启动时抛错 → 记录错误、QUIC 不启动，TCP 继续。**UDP 端口没有独立配置键**：使用 `server-port`/`server.getPort()`（1..65535）；`server-port=0` 不受支持并会禁用 QUIC。 |
| `server.backend_address` | string | `"127.0.0.1"` | 任意主机名/IP 字符串 | 服务端监听，启动时 | 需重启服务端 | 接收 QUIC 会话后回接到原版 Minecraft TCP 监听的本机地址。默认只应保持回环；代码不做“必须是回环”的校验，改成非回环会把本地明文交接发到外部并可导致桥接失败。地址不可达时单会话失败并记日志，TCP 不受影响。 |
| `server.certificate_path` | string | `"lsf_quic/server-cert.pem"` | 任意路径字符串 | 服务端启动加载证书时 | 需重启服务端 | PEM X.509 证书。相对路径相对**配置目录**（通常是 `config/`）解析，绝对路径保持不变，二者都会 `normalize()`。不做 `~`/环境变量展开。只存在证书或只存在密钥都算错误：记录错误并禁用 QUIC（TCP 仍可用）。文件存在时按原样加载，启动后替换磁盘证书不会热生效。 |
| `server.private_key_path` | string | `"lsf_quic/server-key.pem"` | 任意路径字符串 | 服务端启动加载私钥时 | 需重启服务端 | PEM 私钥（支持未加密 PKCS#8；PKCS#1 RSA 可读；加密私钥不支持）。相对/绝对路径规则同证书。与证书不匹配或内容非法 → QUIC 启动失败禁用，TCP 继续。**私钥内容绝不写入日志**。自动生成时在支持 POSIX 权限的文件系统上尽力设为 `rw-------`；Windows/不支持的文件系统不设置 ACL；已存在私钥的权限不检查，需运维自行保护。 |
| `server.auto_generate_certificate` | boolean | `true` | `true`/`false` | 服务端启动，决定是否生成证书时 | 需重启服务端 | 仅当证书和私钥**都缺失**时有效：true 生成自签 RSA 证书（固定 3650 天，SAN 为 localhost、127.0.0.1），之后客户端仍需固定其指纹；false 时报错并禁用 QUIC。只有其中一个文件缺失时无论此值如何都报错。没有自动续期或轮换 UI。 |
| `server.handshake_timeout_ms` | int | `3000` | `250..30000` | 服务端监听，启动时 | 需重启服务端 | 单个 QUIC/TLS 握手的最长时间。与 `client.connect_timeout_ms` 没有强制交叉约束；客户端超时更短时可能先触发客户端的回退处理。 |
| `server.idle_timeout_ms` | int | `30000` | `5000..300000` | 服务端监听，启动时 | 需重启服务端 | 服务端 QUIC endpoint 的 idle timeout。与客户端 `client.idle_timeout_ms` 独立，无强制关系；建议两端一致。 |
| `server.max_bidirectional_streams` | int | `1` | `1..64` | 服务端监听，启动时 | 需重启服务端 | 每连接客户端发起的双向流上限（同时用于 max total）。`/1` 和 `/2` 默认 1 条即可。启用多流时 effective 至少 8（多留一条给应用层 REJECT），见 §6.2。 |
| `server.max_connections` | int | `256` | `1..10000` | 服务端监听，启动时 | 需重启服务端 | 公平信号量：限制同时桥接的 QUIC 流/连接。`/1`、`/2` 每条流占一个许可；`/3` 每个连接组占一个许可。超限拒绝新流/连接并告警，不影响 TCP。 |
| `server.stream_buffer_bytes` | int | `1048576` | `65536..16777216` | 服务端监听，启动时 | 需重启服务端 | Kwik 每流接收缓冲。启用多流时若超过 `floor(64 MiB / 5) = 13421772` 会被夹到该值并告警；不启用多流时原值生效。 |
| `server.connection_buffer_bytes` | int | `4194304` | `131072..67108864` | 服务端监听，启动时 | 需重启服务端 | Kwik 每连接总接收缓冲。启用多流时 effective = `max(配置值, 8 MiB, 5 × effective stream_buffer_bytes)`（只会提高不会降低），调整只发生内存中并记 WARN。 |

## 5. `[multi_stream_spill]` 字段

整个段在旧配置中缺失时会按默认值补齐（`enabled=false`）；旧配置若已有显式值则保留。

| 键 | 类型 | 默认 | 合法范围 | 归属 / 读取时机 | 重启要求 | 安全影响、约束与备注 |
|---|---|---|---|---|---|---|
| `multi_stream_spill.enabled` | boolean | `false` | `true`/`false` | 客户端与服务端 multi-stream relay，每个新 `/3` 会话开始时 | 新会话生效 | **opt-in，默认关闭**。关闭时保持 H1 的内存队列+上传暂停行为。仅 `/3` 五流 relay 使用；`/1`、`/2` 不读取。开启后溢写内容是**明文**临时文件。是否默认开启要等 4A 实测/磁盘风险/真实负载评估，本版本保持 false。 |
| `multi_stream_spill.directory` | string | `"lsf_quic/spool"` | 任意路径字符串；启用时不得为空白 | 同上 | 新会话生效 | 相对配置目录或绝对路径解析并 `normalize()`；**不做 trim、`~` 展开或环境变量展开**。仅在 `enabled=true` 且会话启动时**才**检查空白/创建目录（`Files.createDirectories` 后创建 session 临时子目录）。目录不可写/创建失败会让该 relay 会话失败并记日志；不检查目录权限。每个会话的临时文件在关闭时尽力删除，Windows 句柄占用时可能残留，需要运维清理。 |
| `multi_stream_spill.per_stream_bytes` | int | `8388608`（8 MiB） | `1024..536870912` | 同上 | 新会话生效 | 每流待处理（pending）spill 配额，**包括 12 字节记录头**（4 字节长度 + 8 字节入队时间）。**spill 启用时必须 `<= total_bytes`**，否则 `QuicConfig.multiStreamSpillPolicy()` 抛 `IllegalArgumentException`（见 §6.1）。配额满不会丢失帧：回退为旧的 upload pause。 |
| `multi_stream_spill.total_bytes` | int | `16777216`（16 MiB） | `1024..1073741824` | 同上 | 新会话生效 | 单个会话跨五个 stream 的 pending spill 总配额（含记录头），**必须 `>= per_stream_bytes`**。**没有 server-wide 全局 spill 配额**：并发 N 个会话时磁盘上界约为 N × total_bytes（实现还会通过 compaction/truncate 防止长期 churn 无界增长）。 |

## 6. 配置校验、路径与迁移行为

### 6.1 加载与 `ModConfigSpec` 纠正（真实行为）

NeoForge 在加载时调用 `ModConfigSpec.correct(CommentedConfig)`；它**不是严格拒绝型解析器**：

| 输入 | 实际行为 | 证据 |
|---|---|---|
| 缺失字段/整段缺失 | 补入该字段的默认值（缺失的段会创建），标记为 ADD；随后保存文件 | `correctionFillsAnEmptyConfigWithDefaultsAndAcceptLoadsThem`、`legacyConfigKeepsExplicitValuesAndReceivesOnlyMissingDefaults` |
| 未知键（例如旧自定义键） | 删除，不保留、不报错退出，标记为 REMOVE | `wrongTypesUnknownKeysAndInvalidPinListElementsAreCorrectedByNeoForge` |
| 枚举值类型写错（如 boolean 写字符串） | 替换为默认值（REPLACE） | 同上 |
| 整数越界 | **夹到最近的合法边界**（min 或 max），不是报错拒绝；`ModConfigSpec.correct` 的 listener 能看到 old/new，但当前 NeoForge `ConfigTracker` 只记录一条通用的 `Configuration file ... is not correct. Correcting` 日志，不会逐键打印错误 | `outOfRangeIntegersAreClampedToTheirBoundsWithCorrectionEvidence` |
| `trusted_server_pins` 元素不是字符串 | 无效元素被丢弃；如果全被丢弃则回到空列表默认值（危险类型错误可能让端点变成 UNCONFIGURED） | `wrongTypesUnknownKeysAndInvalidPinListElementsAreCorrectedByNeoForge` |
| `trusted_server_pins` 元素是字符串但格式错 | 保留原字符串；加载不抛错；连接时由 resolver 归因，该端点 fail closed（见 §3.1） | `migratedLegacyPinStaysCurrentWhilePreviousOnlyIntentFailsClosed` + pin 测试 |
| spill `enabled=false` 且 `per_stream_bytes > total_bytes` | 不校验、不报错（返回 disabled） | `spillIsDisabledByDefaultAndSkipsCrossFieldValidationWhileDisabled` |
| spill `enabled=true` 且 `per_stream_bytes > total_bytes` | 到会话使用点才由 `multiStreamSpillPolicy()` 抛带字段名和数值的 `IllegalArgumentException`；该会话失败并记日志，不修改配置文件 | `enabledSpillValidatesQuotasAndDirectoryAtUse` |
| spill `enabled=true` 且 `directory` 空白 | 到会话使用点才抛 `... multi_stream_spill.directory must not be blank when spill is enabled` | 同上 |
| 路径/地址格式非法、目录不可写、证书错误 | 加载期不校验；启动服务端时出现错误 → 记录错误并禁用 QUIC，TCP 继续；运行期 spill/地址错误 → 该会话失败。不会让 Java 进程崩溃 | 源码审计（`QuicServerService.start` catch、`MultiStreamRelay.pump`） |

因此工程建议：修改配置后查看日志中是否有 `Configuration file ... is not correct. Correcting`，并手工核对关键布尔值是否被写错；升级后对比安全相关字段（尤其 Pin 与 projection/spill）。

### 6.2 多流有效资源预算（内存中的 effective 值）

仅当 `server.packet_aware=true && server.multi_stream=true` 时，启动时调用 `QuicServerService.effectiveMultiStreamConfig(...)`：

- `effective max_bidirectional_streams = max(配置值, 8)`（低于 8 时告警）；
- `effective stream_buffer_bytes = min(配置值, floor(64 MiB / 5)) = min(配置值, 13421772)`（超出时告警）；
- `effective connection_buffer_bytes = max(配置值, 8 MiB, 5 × effective stream_buffer_bytes)`（低于时告警）；
- 这些值只作用于 Kwik endpoint 参数，**不回写 TOML**。不启用多流时所有值原样使用。

既有单测 `QuicServerServiceBufferConfigTest` 覆盖边界/不变量；默认 `multi_stream=false` 的旧配置不受影响。

### 6.3 路径规范与目录权限

- 路径解析 seam：`QuicConfig.resolveConfigPath(configDir, configured)`；相对路径相对 `configDir`，绝对路径保持绝对，一律 `normalize()`（折叠 `.`/`..`）。字符串本身不 trim、不展开 `~`/环境变量。Windows 使用 `java.nio.file.Path` 的 Windows 规则（反斜杠是分隔符；尾随空格/点等非法路径会在解析时抛 `InvalidPathException`）；Linux 按 POSIX 规则，反斜杠只是普通字符。跨平台配置建议一律使用 `/` 相对路径。测试在 Windows 上运行；Linux 仅靠同一 JDK `Path` 语义保证，未在 Linux CI 实测。
- 证书/私钥：新建时用 `Files.createDirectories(parent)`；新私钥在 POSIX 文件系统上尽力设 `rw-------`（设置失败被忽略）；Windows ACL 不设置、对已有私钥不检查权限。现有文件只读，不自动修复权限。
- Spill：启用且会话启动时才 `Files.createDirectories(directory)` 并建 `lsf-quic-spool-*` 会话目录，使用系统默认权限（无额外收紧）；文件为明文；关闭时 best-effort 删除，失败计数但仍可能残留目录。未实现全局配额或自动清理器。

### 6.4 日志与敏感信息

- 配置里没有密码/私钥内容字段；私钥只在单独 PEM 文件里，不在日志/配置中输出。
- Pin 是证书 DER 的 SHA-256 指纹（公开可验证的信任锚，不是私钥）；服务端启动日志会打印证书指纹和 pin 配置提示，客户端对畸形 Pin 的告警可能回显原始条目，便于运维定位。
- 路径、地址、证书指纹等可能出现在日志。不要把口令写进路径或自定义未知键（未知键还会被删除）。
- 若发生配置纠正，`ModConfigSpec` 的 correction 流程可能拿到旧值/新值；当前 FML 正常加载只在上述通用日志提示，不逐键输出；本项目未新增配置审计日志。Pin 永不从网络学习。

### 6.5 旧配置迁移

没有显式版本号或自定义 migrator；迁移行为就是 §6.1 的 NeoForge 纠正流程，且保留所有仍然合法的旧值。测试用一个“Phase 2C/4/5D 之前形状”的 TOML fixture（只有原始 raw-tunnel 字段和旧式 Pin）验证：

- 显式值（如 `client.enabled=false`、`client.fallback_tcp=false`、证书路径、超时、`trusted_server_pins` 旧语法）原样保留，不被新默认值覆盖；
- 缺失的新字段补入各自默认值：`client.packet_aware=false`、`client.multi_stream=false`、`server.packet_aware=false`、`server.multi_stream=false`、`server.project_remote_address=false`、`server.integrated_enabled=false`、`server.max_bidirectional_streams=1` 以及整个 `[multi_stream_spill]` 默认段；
- 第二次纠正为 0 项（幂等），纠正后的配置可直接 `acceptConfig` 加载；
- 旧 Pin 行 `host:port=HEX` 仍是 current Pin；对于只配置了 previous 的端点，resolver 仍给出 MISCONFIGURED/fail closed（即使 `fallback_tcp` 默认 true）。

升级建议：先备份 `config/lsf_quic-common.toml` 和证书/私钥；升级后重启服务端一次；确认日志中 QUIC listener 状态和证书指纹；逐项检查安全字段（`server.project_remote_address`、`multi_stream_spill.enabled`、`trusted_server_pins`）；若旧配置由人工加了未知键，它们会被移除。降级到不认识新键的旧版本同样会被旧版 NeoForge 纠正并删除新键，因此降级前保留备份并阅读对应版本说明。

## 7. 不是配置键的边界（代码常量）

以下值由代码固定或来自 `server.properties`，修改 `lsf_quic-common.toml` 不会改变它们：

| 项目 | 值 / 行为 | 说明 |
|---|---|---|
| QUIC 监听端口 | `server.getPort()`（`server-port`），1..65535 | 没有单独的 QUIC 端口字段；UDP 与 TCP 使用同一个数字端口。`server-port=0` 会告警并禁用 QUIC（TCP 不受影响）。防火墙需放行 UDP `server-port`。 |
| ALPN | `/1`=`lsf-quic/1`（raw tunnel，总是注册）；`/2`=`lsf-quic/2`（packet-aware）；`/3`=`lsf-quic/3`（五流） | `/2` 需 `server.packet_aware`；`/3` 需 `server.packet_aware && server.multi_stream`。 |
| 多流 scheduler 权重 | `CONTROL=100, REALTIME=80, INTERACTION=60, ENTITY=30, BULK=10`；base quantum=256 字节 | `LsfSchedulingPolicy.initial()` 硬编码，无配置入口。 |
| Frame/Packet 协议上限（PACKET_TRANSPORT） | maxFrameSize=`2,097,176`（2^21−1 + 25 字节头）；maxPacketSize=`2,097,151`；maxPendingFrames=`4096`；maxStreamQueuedBytes=`4,194,304`；maxConnectionQueuedBytes=`16,777,216`；maxDependencyWaitMs=`250` | 见 `ProtocolLimits.PACKET_TRANSPORT`；`maxDependencyWaitMs` 是 core 默认；真实 relay 的依赖等待为 `max(5 秒, writer-stall + 5 秒)`（默认 writer-stall=30 秒时即 35 秒），不是配置项。 |
| 队列与背压 | 每流队列 4 MiB、每连接总队列 16 MiB；高水位比例 0.75（3 MiB / 12 MiB）；每流 writer mailbox 最多 4 帧 / 1 MiB；writer stall 30 秒 | `MultiStreamRelay`/`LsfQueueManager`/`LsfBackpressureController` 固定；不存在无界队列配置。队列满时暂停上传或按会话失败，不静默丢游戏数据。spill 配额是额外 opt-in 的磁盘上界，不等同这些内存上限。 |
| 其他等待上界 | loopback 接受 30 秒；TCP fallback connect 5 秒；回接本地 TCP 5 秒 | 硬编码；避免无限等待。 |
| Kwik 连接迁移 JVM 属性 | `tech.kwik.server.connection-migration.enabled` 默认 false | **不得设为 true**：`QuicServerService.initialRemoteAddress` 在它为 true 时 fail closed，`/2`、`/3` 桥接会失败。不是 TOML 配置，不要写进 `lsf_quic-common.toml`。 |

## 8. 默认值的安全理由与测试证据

- `server.project_remote_address=false`：Phase 5D 地址投影仍是 opt-in，尚无实机验收结论；关闭不影响 `/2`、`/3` 传输正常使用。
- `multi_stream_spill.enabled=false`：4A 的磁盘/负载证据还不够改为默认开启；保持显式 opt-in，并保留 per-stream/per-session 配额检查。
- Pin 校验不可关闭：schema 28 个键里没有任何 verify/insecure/skip 开关；无 Pin 时只是不发起 QUIC（回到 TCP 语义），不会发起未校验的 QUIC；畸形/previous-only 端点始终 fail closed。
- `server.enabled=true`、`server.bind_address=0.0.0.0`、`auto_generate_certificate=true` 是既有基线：安装即监听并可在缺证书时生成自签身份。这**不等于**开放访问：客户端仍必须带外固定 Pin；公网请限制 UDP、必要时 `server.enabled=false`、限制 `bind_address`。
- `packet_aware`/`multi_stream`/`integrated_enabled` 默认 false：实验能力不默认开启；`client.fallback_tcp=true` 仅为可用性，安全失败永不回退。
- 数值默认均为有界值：握手/空闲/连接/缓冲/配额都在 §3–§5 的范围内；默认内 `max_connections=256`、每流/每连接缓冲 1 MiB/4 MiB、spill 8 MiB/16 MiB 不含无界增长。

自动测试：

- `QuicConfigSchemaTest`（新增 10 个测试）：28 键完整清单/默认值/注释/RestartType NONE；整数范围与越界夹值；空配置补全、TOML round-trip；错类型/未知键/非字符串 Pin 元素纠正；旧配置迁移与幂等；旧 Pin 仍 current 且 previous-only fail closed；spill 默认关闭/关闭时跳过交叉检查/启用时配额与空白目录校验；相对/绝对路径规范化。测试使用真实 `QuicConfig.SPEC` 与真实 `net.neoforged.fml.config.LoadedConfig`（FML 将该接口 sealed 到内部 record，测试通过反射构造它来挂载已纠正配置）。
- 既有：`QuicServerServiceBufferConfigTest`（多流 effective 预算 7 项）、`LsfAddressProjectionTest`（投影配置默认 false）、`PinRotationPolicyTest` 与 `QuicClientBridgePinRoutingTest`（Pin 解析/轮换/fail-closed）、`LsfStreamSpillTest` 与 `Phase4ASpillAcceptanceTest`（配额、清理、FIFO 有界）。
- 目标测试与全量 `gradlew test` 通过记录由实现提交/交接报告给出；本文不记录构建时间戳。

## 9. 残余风险与未覆盖

1. 没有 `config_version` 字段、没有显式版本化迁移器或降级迁移；迁移依赖 NeoForge 的“补默认/删未知/夹值”纠正，无法表达字段重命名或语义变更。
2. NeoForge 对越界整数**夹值而不是启动失败**，且正常加载不逐键输出错误；对安全关键布尔值虽没有“关闭 Pin 校验”的开关，但写错类型可能被重置为默认（例如 projection 变回 false、spill 变回 false）。未实现更严格的 fail-fast 校验，避免改变现有行为。
3. 交叉约束（spill `per_stream_bytes <= total_bytes`）只在 `enabled=true` 且实际启动 multi-stream 会话时检查；配置错误表现为会话失败/日志而非启动时拒绝。多流缓冲/流数只是内存 effective 调整，不回写配置；没有单独配置启动时校验。
4. 路径可写性、目录权限、证书/密钥路径权限不在加载时或启动时显式验证；失败时才报错。Windows ACL 未加固、已存在私钥权限未检查；Linux 路径只按 JDK 语义推断，未在 Linux CI 实测。
5. 无 server-wide 全局 spill 配额或自动清理器；并发会话乘以 `total_bytes` 是磁盘上界，plaintext 临时文件清理为 best-effort（Windows 占用可能残留）。
6. 配置热重载/重启语义来自源码阅读，没有启动真实服务端验证 NeoForge 文件监听热更新；`RestartType.NONE` 与字段读取时机是分别测试/审计的。
7. 日志隐私没有专门的敏感字段审计测试；已知 Pin 指纹/路径/端点可进入日志，私钥不进入日志；若运维在路径或其他值里放入秘密，NeoForge 通用纠正日志不保证屏蔽。
8. 客户端/服务端仍是单一 common 文件（不是独立配置文件）；这是现状，未在本任务拆分，避免破坏现有配置兼容性。
