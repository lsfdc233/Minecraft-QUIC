# LSF QUIC 能力协商与兼容策略（1.0 冻结）

> 状态：**Phase 6B 冻结候选（pre-release）**，对应当前 main a03606b + Phase 6B 文档/测试提交。描述的是**实际实现**，不是设想中的未来协议。当前 mod_version 仍为 0.1.0-alpha.1，不代表 1.0.0 已发布。
>
> 配套文档：[Frame v2 冻结线格式](lsf-quic-v2.md)、[版本治理](../development/versioning.md)、[StreamInit/多流路由细节](stream-routing.md)、[变更记录](../../CHANGELOG.md)。

## 1. 结论摘要（先看）

LSF QUIC 1.0 的能力选择只有两层，**没有通用 capability 协商协议**：

1. **ALPN 代际选择**：每个 QUIC Connection 在 TLS 握手时精确选择一个 token——`lsf-quic/1`（raw 隧道）、`lsf-quic/2`（Packet-aware 单流 Frame v2）或 `lsf-quic/3`（五流 Frame v2 + StreamInit v1）。服务器只注册配置允许且自己实现的 token；客户端从高到低逐层用**新的 QUIC Connection**尝试。
2. **`/3` 的 StreamInit 版本/流绑定握手**：在每条逻辑流的首帧 HANDSHAKE 中携带固定 25 字节 StreamInit（InitVersion=1、FrameVersion=2、StreamType、16 字节 ConnectionNonce、Status）；五条流全部 ACCEPT 后进入 READY。它交换的是**版本与流绑定**，不是能力位图或能力列表。

明确不存在（不要在 1.0 文档或测试里假设它们存在）：

- 线上没有 Mod Version、NeoForge Version、Server Implementation Version 的交换或比较；也没有“按最低 Mod 版本降级”的逻辑。Mod 版本升级不必等于 Frame 协议升级。
- 没有能力位图、可选能力列表、未知可选能力忽略规则或“必需能力”标志位；`Flags` 必须为 0，任何非 0 位都是 `UNSUPPORTED_FLAGS`，不是可忽略的未知可选能力。
- 没有在同一 QUIC Connection 内从 `/3` 降级到 `/2` 或 TCP 的机制；每层尝试都是独立的新连接。
- 没有对端版本号字符串、没有版本猜测、没有 TOFU/不安全开关。

因此路线图兼容表在 1.0 的对应关系是：**“能力 = 精确 ALPN token + 固定 Frame/StreamInit 版本枚举”**；“未知可选能力”没有可忽略的通道，遇到未知值一律 fail closed（§6）。Spill/WDRR/Coalescing 是本地能力，不在线上协商（§7）。

## 2. 标识符、配置与 ALPN 表

| ALPN token | 代码枚举/常量 | 内容 | StreamInit | 服务器注册条件（`QuicServerService`） | 客户端尝试条件（`QuicClientBridge`） |
|---|---|---|---|---|---|
| `lsf-quic/1` | `QuicProtocol.ALPN` | Phase 1 原始 Minecraft TCP 字节流隧道（无 Frame v2） | 无 | 服务启动/证书可用时**总是**注册（主 ALPN） | `client.enabled && prefer_quic`、有有效 Pin；未开 packet_aware 或不支持的高层都失败后 |
| `lsf-quic/2` | `QuicProtocol.ALPN_PACKET_V2` | Frame v2，单个 client-initiated bidirectional QUIC stream；仅 `CONTROL`/`priority=0`/`MINECRAFT_PACKET` | 无 | `server.packet_aware=true` | `client.packet_aware=true`，且 /3 未尝试或可回退失败后 |
| `lsf-quic/3` | `QuicProtocol.ALPN_MULTI_STREAM_V2` | Frame v2 + StreamInit v1，五条逻辑流（S0..S4） | 每条流 HANDSHAKE，seq=1 | `server.packet_aware=true && server.multi_stream=true` | `client.packet_aware=true && client.multi_stream=true`，优先于 /2 |

- **ALPN 精确匹配**：客户端每次 QUIC 握手只把一个 token 传给 Kwik（`QuicClientOptions.alpn` → `applicationProtocol`）；服务器为每个已注册 token 绑定独立 handler。一个 token 失败不会进入另一 token 的 handler；必须新建连接重试。没有“客户端在一个握手列出 /3,/2,/1，服务器挑一个”的 offer-list。
- **服务端注册**：开关只影响服务器监听器注册哪些 ALPN，不影响原版 TCP listener。`server.multi_stream=true` 但 `server.packet_aware=false` 时 /3 不会注册（`multiStream = packetAware && SERVER_MULTI_STREAM.get()`），/2 也不会注册。`multi_stream` 开启时 effective `max_bidirectional_streams` 至少 8、connection buffer 至少 8 MiB（启动时会抬高，细节以代码/配置文档为准）。
- **客户端门槛**：`client.enabled=false` 或 `client.prefer_quic=false` → 完全不改写 Minecraft 的 TCP 连接。没有对应 host:port 的 Pin 配置不尝试 QUIC（`fallback_tcp=true` 时走普通 TCP）。`client.multi_stream=true` 只有与 `client.packet_aware=true` 同时成立才尝试 /3；之后即使 /3 失败，只要 `packet_aware=true` 仍会尝试 /2。开关组合的完整配置矩阵与实机证据属于 Phase 5F/6A 的范围，本轮 JUnit 不启动 NeoForge，不宣称所有配置组合都已测。
- 传输模式结果记录为 `TransportMode`：`TCP`、`QUIC_TUNNEL_V1`、`QUIC_PACKET_V2`、`QUIC_MULTISTREAM_V2`。一旦会话建立，模式对本会话不可变。

## 3. 客户端选择顺序（实际流程）

在 Minecraft Login 开始前，客户端只在连接线程/预检阶段执行（伪代码；细节见 `QuicClientBridge.redirectResolvedAddress`）：

```text
if (!client.enabled || !prefer_quic) return plain_TCP
pinSelection := 按进入 Minecraft 的 host:port 解析 trusted_server_pins
  MISCONFIGURED / 仅 previous / 畸形 → 终止（不 QUIC、不 TCP）
  UNCONFIGURED → fallback_tcp ? plain_TCP : 终止
if (client.packet_aware):
    if (client.multi_stream):
        try /3 preflight (ALPN lsf-quic/3, 5x StreamInit)
        if failure is SECURITY or !fallbackAllowed → 终止
    try /2 preflight (ALPN lsf-quic/2)
    if failure is SECURITY or !fallbackAllowed → 终止
try /1 raw tunnel (ALPN lsf-quic/1)
if /1 fails with fallbackAllowed && client.fallback_tcp → plain TCP
else → 终止（不跨模式迁移已有会话）
```

关键点：

- 对 /3、/2 的预检失败，只有 `QuicTransportException` 的 `Category.UNAVAILABLE` 会继续下一层；任何 `QuicSecurityException`（pin 错、previous 过期、证书无效等）或 non-fallback 异常都立即终止且**不**TCP fallback。
- **ALPN 不匹配 / 无监听 / 超时 / 多流 StreamInit 超时或 REJECT** 均表现为可回退的 UNAVAILABLE（具体 `failureKind` 可能不同，见 [lsf-quic-v2.md](lsf-quic-v2.md) §7.3；实测的 ALPN 缺失常是 `QUIC_TIMEOUT`/`NO_QUIC_LISTENER`，不要依赖精确 kind 做策略）。
- 每次尝试都会创建新的 QUIC Connection（新 nonce）；失败尝试不会让其它 ALPN 的服务器 handler 运行。
- 会话建立后，中途断开不会 fallback 到 TCP 或 /2：只关闭旧会话，调用方需要重新连接/重新 Minecraft Login。
- `client.fallback_tcp=false` 只禁止最终明文 TCP 回退（以及未配置 Pin 时直走 TCP），不禁止仍为 QUIC 的 /3→/2→/1 层尝试。
- 当前客户端“协商共同能力”的方式是**依次尝试并接受第一个成功的层**，不是交换版本范围取最大值。服务端不提供 token → 握手失败 → 客户端下一层；这是 1.0 的实际语义。

## 4. StreamInit：`/3` 的带内版本与流绑定门

- 格式：HANDSHAKE Frame，payload 25 字节（Magic `LSIN`、InitVersion=1、MessageType 1/2/3、FrameVersion=2、StreamType 0..4、16 字节 nonce、Status），详见 [lsf-quic-v2.md](lsf-quic-v2.md) §6。帧约束：`flags=0`、`dependency=0`、`packetId=0`、`priority=默认值`、`sequence=1`。
- 流程：客户端在 Login 前对 5 条逻辑流分别发 REQUEST；服务器验证后回 ACCEPT（或可结构化拒绝时回 REJECT）；同 Connection 的五条必须 nonce 相同、每 StreamType 绑定一次；全部 ACCEPT 后双方 READY。收到 ACCEPT 前不发 `MINECRAFT_PACKET`；READY 后重复 HANDSHAKE 是协议错误。
- **实际服务器只发送 3 种 REJECT**：`ALREADY_BOUND`、`NONCE_MISMATCH`、`INVALID_STATE`。其它 5 个非零状态（`UNSUPPORTED_INIT_VERSION`、`UNSUPPORTED_FRAME_VERSION`、`UNSUPPORTED_STREAM_TYPE`、`TOO_MANY_STREAMS`、`INTERNAL_ERROR`）只是保留枚举，当前代码不会生成。
- **畸形或版本不支持的 StreamInit**（InitVersion≠1、FrameVersion≠2、坏 magic/长度/MessageType/Status、seq≠1、priority 不符等）：`StreamInit.decodeFromFrame` 抛 `IllegalArgumentException` → 服务器直接 `abortStream`（`0x51`）；**不回结构化 REJECT、不绑定、不推进 group READY**。客户端在 `connectMultiStream` 得到失败（通常包装为 `QuicUnavailableException(PROTOCOL_INCOMPATIBLE)`，`Category.UNAVAILABLE`，`fallbackAllowed()==true`），可按阶梯继续 /2 或 TCP。若对端返回了带未知 Status/错误字段的响应，`StreamInit.decodeFromFrame` 同样拒绝，不会 ACCEPT。
- 服务端收到客户端合法 REQUEST 但 nonce 不符/重复类型/状态不允许时，REJECT 只拒绝**该新流**，已绑定的流不受影响；该流 graceful FIN 后 abort 读取方向。group 未 READY 前断连由上层清理（见 stream-routing.md）。

## 5. 新旧组合结果（自动测试覆盖）

下表是当前 JUnit 自动验证的**传输层/协议层**结果。测试均为真实 Kwik QUIC 走 loopback UDP 或纯协议状态机测试；不启动 Minecraft/NeoForge，不等于实机兼容性矩阵完成。

| 组合 / 场景 | 预期 | 实际实现与自动证据 |
|---|---|---|
| 新客户端（packet_aware+multi_stream） ↔ 新服务端（packet_aware+multi_stream） | 使用共同最高层 /3 | 五流 StreamInit 完成、READY、断言 5 个 stream、双向帧；`CompatibilityMatrixTest.latestClientAndServerUseFiveStreamV3Path` |
| 新客户端 ↔ 旧服务端（仅 /1，例如旧构建或 `packet_aware=false`） | /3、/2 可回退失败，然后 /1 原始隧道工作 | /3、/2 均 UNAVAILABLE+fallbackAllowed 且 handler 调用为 0；/1 raw echo 成功；`oldServerOnlyOffersV1AndModernClientDowngradesToV1AfterTwoFallbackAllowedFailures` |
| 新客户端 ↔ 旧服务端（/1+/2，`packet_aware=true, multi_stream=false`） | /3 可回退失败 → /2 单流 Frame v2 工作 | /3 失败不触发 v3 handler；/2 握手、Context 模式 `QUIC_PACKET_V2`、Frame echo 正确；`packetV2ServerLetsModernClientFallFromV3ToV2AndPacketFramesStillEcho` |
| 旧 /1 客户端 ↔ 新服务端（/1+/2+/3） | 继续走 /1；不误入 v2/v3 | raw echo 成功，v1Calls=1、v2Calls=0、v3=0；`modernServerStillAcceptsLegacyV1ClientWithRawTunnel` |
| 旧 /2 客户端 ↔ 新服务端 | 继续走 /2；不误入 /3 | /2 Frame echo 成功，v2Calls=1、v3=0；`modernServerStillAcceptsPacketAwareV2Client` |
| 任一层 Pin 错误（v1/v2/v3） | SECURITY、不 fallback、server handler 0 次 | 三层均 `QuicSecurityException(PIN_MISMATCH)`，`fallbackAllowed=false`，所有 handler 0；正确 pin 后仍可服务；`wrongPinIsRejectedAtEveryAlpnLayerWithoutFallbackAndWithoutHandlerInvocation` |
| /3 StreamInit 被对端 REJECT（模拟旧/不同策略服务器返回保留状态 `UNSUPPORTED_INIT_VERSION`） | 客户端得到 UNAVAILABLE/PROTOCOL_INCOMPATIBLE，可继续 /2 | 新测试 `ProtocolVersionRejectionTest.streamInitRejectOnV3FallsBackAsUnavailableAndV2PacketTransportStillWorks`：`failureKind=PROTOCOL_INCOMPATIBLE`、`fallbackAllowed=true`；同客户端随后 /2 echo 成功 |
| 同 ALPN /2 上未知 Frame version（3） | 拒绝为 `UNSUPPORTED_VERSION`，不送帧 | 新测试 `ProtocolVersionRejectionTest.malformedOrUnknownPacketV2FramesAreRejectedByTheCodecWithoutDelivery`（真实 /2 QUIC 流） |
| 同 ALPN /2 上未知 FrameType 99 / Flags 0x80 / StreamType 9 / Priority 4 / Sequence 0 | 各自稳定错误码拒绝，绝不当作未知可选能力忽略 | 同上测试分别断言 `UNSUPPORTED_FRAME_TYPE`、`UNSUPPORTED_FLAGS`、`UNSUPPORTED_STREAM_TYPE`、`INVALID_PRIORITY`、`INVALID_SEQUENCE`；服务器未得到任何已解码帧 |
| 同 ALPN /3 上 StreamInit InitVersion=2 或内嵌 FrameVersion=3 | 新流被 abort、无 ACCEPT/REJECT 字节、不绑定、group 不 READY | 新测试 `ProtocolVersionRejectionTest.unsupportedStreamInitVersionsAbortTheNewStreamWithoutBindingOrReplying`（真实启动 LsfServerStreamGroup） |
| 未知 ALPN token（`lsf-quic/99`） | 握手失败为可用性错误，不调用任何已知 handler | 新测试 `ProtocolVersionRejectionTest.unknownAlpnTokenIsRejectedWithoutSelectingAnyKnownHandler`：UNAVAILABLE+fallbackAllowed，v1/v2/v3 计数均为 0；随后 /2 正常 |
| 未知可选能力 / 未知必需能力 | 见 §6：1.0 无通用可选能力通道；未知值一律拒绝 | 新契约测试 `ProtocolFreezeContractTest` + 上述版本拒绝测试 |

### 5.1 未被本轮自动测试覆盖的兼容性行

- 无 Mod 客户端 ↔ 有 Mod 服务端、有 Mod 客户端 ↔ 无 Mod 服务端（原版 TCP 不受影响的实机行为）：需 Minecraft/NeoForge 进程，本轮未运行；历史 4F 文档已列出这些为未自动验证。
- 真实 NeoForge 配置开关（`client.packet_aware`/`multi_stream`/`fallback_tcp` 等）组合与完整 `QuicClientBridge` TCP 回退路径：未在本轮 JUnit 中执行。新测试只覆盖 `QuicConnectionNegotiator` + ALPN handler/StreamInit 层，不能替代实机或配置层测试。
- 真实 Modpack、真实 PCL/Youer 客户端、公网/NAT/MTU、长时/多玩家/性能：属 Phase 5E/5F/6C/6D，**未验证**。
- 不同实现版本之间的传输层互操作：本仓库只有当前代码；旧/新版本由 ALPN 集合、模拟拒绝策略与保留状态枚举模拟，不是拿两个历史 JAR 实跑。

## 6. 未知能力 / 未知版本策略（1.0 冻结）

### 6.1 线上遇到未知值时的实际行为

| 未知/不支持的东西 | 检查点 | 行为 | 是否可能降级/忽略 |
|---|---|---|---|
| 未知 ALPN token（如 `lsf-quic/99`） | TLS ALPN 选择 | 握手失败，分类为 `UNAVAILABLE`（`fallbackAllowed=true`），不进入任何已注册 handler | 客户端可尝试下一 ALPN 层（新连接）；服务器不猜 |
| 未知 FrameVersion（≠2，如 3 或 1） | Frame 第 3 字节；`FrameDecoder` 拿到即拒 | `UNSUPPORTED_VERSION` → 协议错误，不交给 payload 处理 | 否；不尝试旧/新帧协议 |
| 未知 FrameType（∉1..5） | Frame 头 | `UNSUPPORTED_FRAME_TYPE` | 否 |
| 非 0 Flags（任何保留位） | Frame 头 | `UNSUPPORTED_FLAGS` | 否；没有“未知可选位忽略” |
| 未知 StreamType（∉0..4）或与 /3 绑定不符 | Frame 头 / router | Frame codec 的 `UNSUPPORTED_STREAM_TYPE`；运行期绑定不符同样拒绝 | 否 |
| 非法 Priority（>3 或运行期非默认） | Frame 头 / adapter / router | `INVALID_PRIORITY` 或运行期拒绝 | 否 |
| 未知 StreamInit InitVersion / FrameVersion / MessageType / Status / 长度≠25 / 坏 magic | `StreamInit.decodeFromFrame` | 抛 `IllegalArgumentException`；服务器 abort 该流；客户端视为该次 /3 失败（可回退） | 否；不回 ACCEPT、不忽略扩展字节 |
| 未知的必需能力（若未来有人试图加） | 任何未识别的 token/版本/枚举 | 没有协商成功；连接/流不建立 | 否；不许两端以不同语义继续 |
| 未知的可选能力 | —— | **1.0 不存在可选能力字段/位，因此没有可忽略路径** | 不适用；不得用 `Flags` 位或“未知字段忽略”实现 |

### 6.2 “未知可选能力按规范忽略/禁用”在 1.0 的含义

由于 1.0 的 Frame v2 **没有**可变字段、可选 TLV 或能力位图，本实现没有“未知值但可以安全忽略”的位置。规范选择是保守的：

- 任何不认识的线值（ALPN、FrameVersion、FrameType、StreamType、Flags、StreamInit 版本/枚举）都**拒绝**，而不是猜测其含义。
- 如果未来要增加可选能力（如新的调度/Spill 线格式），必须先定义新的版本化协商入口（新 ALPN token，或新的 Frame/StreamInit 版本 + 双方显式接受规则），并在此文档/版本治理/CHANGELOG 中记录；**不能**把当前保留 Flags 位或未知字段说成“可选，可忽略”。
- “未知必需能力拒绝连接”在 1.0 的体现是：不支持的 ALPN/Frame 版本/StreamInit 版本永远不会进入数据路径；握手/流失败，不存在部分成功。
- 不要声称“任意未来小版本都兼容”。1.0 仅对本文件与 [lsf-quic-v2.md](lsf-quic-v2.md) 列出的冻结值作兼容声明。

### 6.3 未来演进的约束

- 修改既有字段语义/枚举/布局 → 必须提升 FrameVersion（或引入新 ALPN token）；不能复用 `/2`/`/3` 同 token 悄悄改含义。
- 新增传输层能力 → 新 ALPN token（例如下一代 generation），老 token 继续按旧语义服务，直到明确 deprecation/removal。
- 修改 StreamInit 版本 → 新 InitVersion（通常伴随新 ALPN token，因为当前 /3 服务器遇到不支持的 InitVersion 是 abort 而不是结构化 REJECT；客户端可回退但不应把新版本语义塞进 /3）。
- Mod Version 可在同一协议版本内自由升级（bug fix、内部实现、性能、文档）；不得用 Mod Version 判断线上能力。详见 [versioning.md](../development/versioning.md)。

## 7. 本地能力（不协商）与测试边界

| 能力 | 是否有线上标识 | 实际协商/配置 | 1.0 兼容影响 |
|---|---|---|---|
| WDRR 调度 | 无 | 本地 `LsfStreamScheduler`/权重；不传递 | 两端可各自不同；不改变 Frame 头 Priority 固定值 |
| Spill Valve | 无 | 本地 `multi_stream_spill.*`（默认关闭）；每端独立 `MultiStreamRelay.pump` 策略 | 无 wire 变化；一端启用不影响对端解码 |
| 依赖排序 | 仅 Frame v2 的 Dependency 字段（非零 29+3 布局） | /3 固定启用；无“是否支持依赖” capability 位 | 不支持该字段语义的旧 /3 实现不属于 1.0 支持组合；当前只有本仓实现 |
| Coalescing | 无（发送端分配 sequence 前的 staging） | 本地 registry/policy；只对 exact Rot 候选 | 接收端仅看到普通 Frame，无需能力协商 |
| 远端地址投影 | 无（服务端本地 `server.project_remote_address`） | 本地默认 false | 不改线上语义；验证据 Phase 5D 文档，未实机完成 |

### 7.1 本轮自动测试集

- 新增：`ProtocolFreezeContractTest`（5 个契约测试：ALPN/版本/枚举/上限/依赖打包/错误码名称）。
- 新增：`ProtocolVersionRejectionTest`（4 个真实 loopback QUIC 测试：未知 ALPN、/2 非法线值、/3 StreamInit 版本拒绝、/3 REJECT→/2 回退）。
- 既有并保持通过：`CompatibilityMatrixTest`（6 tests）、`QuicConnectionNegotiatorTest`（6 tests）、`FrameCodecTest` / `FrameDecoderTest` / `FrameDecoderHostileInputTest` / `StreamInitTest`、`LsfStreamManagerTest` 等全量测试。

**本轮运行结果（2026-12-22，worktree `.worktrees/p6b-protocol`，JDK 21，Windows，Kwik 0.12.5，`--offline --no-daemon`）：**

- Targeted：`.\gradlew.bat test --offline --no-daemon --console=plain --tests "top.lsfstudio.quic.compat.*" --tests "top.lsfstudio.quic.connection.QuicConnectionNegotiatorTest"` → **21 tests / 4 suites / 0 failures / 0 errors / 0 skipped**（BUILD SUCCESSFUL in 47s；其中 ProtocolFreezeContractTest 5、ProtocolVersionRejectionTest 4、CompatibilityMatrixTest 6、QuicConnectionNegotiatorTest 6）。
- 全量：`.\gradlew.bat cleanTest test --offline --no-daemon --console=plain` → **329 tests / 63 suites / 0 failures / 0 errors / 0 skipped**（BUILD SUCCESSFUL in 2m 19s；相对 a03606b 基线 320 tests/61 suites 新增 9 tests / 2 suites）。
- 仅为 JVM JUnit + 真实 loopback UDP 的 Kwik 测试；**未**启动 Minecraft/NeoForge/Youer，未触碰 25565。全量成功不改变上文“未验证”的范围。

### 7.2 残余与未验证（必须随 1.0 支持声明一起披露）

- 本轮没有在真实 Minecraft/NeoForge/Youer 客户端或服务器上验证任何行为（未启动它们，未触碰 25565）；所有新测试均为 JVM JUnit + loopback Kwik。
- 完整客户端桥（NeoForge URL 改写/loopback/配置组合/真实 TCP 回退）没有新的实机或专门单测；只有 negotiator 与 handler 层的矩阵/拒绝测试。Phase 5E 未完成的真实环境验收仍是 1.0 门槛。
- 真实 Mod 组合、CustomPayload Play 阶段大包往返、Server Transfer、重连/服务端重启等由 5E/5F 跟踪；本文件不宣称已完成。
- 实现限制：5 个保留 StreamInit 状态当前不会由服务器发送；PING/PONG/GO_AWAY 未实现；跨回绕依赖 fail-closed；/2 不解释 dependency；S3/S4 依赖未实现。详见 [lsf-quic-v2.md](lsf-quic-v2.md) §11。
- 未做旧/新历史 JAR 的真实互操作实验；旧/新组合由 ALPN 集与模拟 REJECT 覆盖。
