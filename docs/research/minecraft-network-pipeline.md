# Minecraft 1.21.1 / NeoForge 21.1.264 / Youer b85b26e0 网络栈审计（Phase 2A）

- 日期：2026-12-20
- 目标版本：Minecraft 1.21.1、NeoForge 21.1.264、Java 21、Youer commit `b85b26e060279efd8f26bcf751b7a59220c262b7`
- 性质：**静态源码审计**，给出 Packet-aware 单流的接入结论与风险；不是“已实现 Packet-aware”的声明。本轮没有测 online-mode 登录。
- 依据：`docs/plans/next-phase.md` 的 Phase 2A 清单。

## 0. 证据来源（两端不是同一套源码！）

| 记号 | 范围 | 位置 |
|---|---|---|
| **N** | **普通 NeoForge 21.1.264 客户端/通用 Minecraft 源码** | `build/moddev/artifacts/neoforge-21.1.264-sources.jar`，本次解包在 `.research/mc-pipeline/neoforge-src/` |
| **Y** | **Youer b85b26e0 服务端实际源码**（Paper/Purpur/NeoForge 合并后的补丁树） | `D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat\projects\youer\src\main\java\` |
| **P** | Youer 相对上游的补丁文件 | 同上工作树 `patches/net/minecraft/...` |

**为什么必须分开看**：玩家实际运行的是普通 NeoForge 客户端 + Youer 服务端；Youer 源码树里的 `client/...` 类只是其裁剪/合并树的一部分，包含 Youer 自己改过的客户端逻辑。本审计发现一个具体差异：

- 普通 NeoForge 客户端：`N:net/minecraft/client/multiplayer/ClientHandshakePacketListenerImpl.java:149-151` 的 `setEncryption()` 会发送 `ServerboundKeyPacket`，并在成功回调里调用 `connection.setEncryptionKey(cipher, cipher1)`。
- Youer 树中的同名文件：`Y:net/minecraft/client/multiplayer/ClientHandshakePacketListenerImpl.java:149-152` 中 `this.connection.send(serverboundkeypacket, ... setEncryptionKey ...)` **被注释掉了**（行 151 是注释），只保留 `switchState(ENCRYPTING)`。
- 结论：**不能拿 Youer 树的 client 文件判断普通客户端在线模式行为**；在线模式测试必须用普通 NeoForge 21.1.264 客户端。该 Youer 客户端差异是否只影响 integrated server、以及是否会让 Youer 自己的客户端无法做在线加密，本轮未做运行验证，列为 2B 前必须确认项。

其他已确认基线：Youer `gradle.properties` 为 `minecraft_version=1.21.1`、`neoforge_version=21.1.264`、`java_version=21`；实际 JAR 与工作树构建产物 SHA-256 相同（见 `docs/research/baseline.md`）。

## 1. 结论速览

1. **原版 Netty pipeline 是 Packet → 字节层的边界。** `PacketEncoder` 是唯一把 `Packet<?>` 变成 Minecraft 字节（packet ID + payload）的地方；`PacketDecoder` 是反向唯一把完整字节变回 `Packet<?>` 的地方。完整 `Packet<?>` 只在 encoder 之前和 decoder 之后存在。
2. **加密/压缩发生在 Packet 编码之后。** 普通在线模式登录后，先加 `decrypt`/`encrypt`（在 splitter 之前、prepender 之前）；得到 Compression 阈值后再加 `decompress`/`compress`。因此，**任何在 Phase 1 的“加密 TCP 字节流”上解析 packet 的方案都拿不到 Packet 边界**；不能把 Phase 1 loopback bridge 直接改成多 Stream。
3. **最干净的可观察点**：出站 `PacketEncoder` 之前（拿到经过 NeoForge 解包/分片过滤后的 Packet）；入站 `Connection.channelRead0` 之前（解码后的 Packet）。`PacketEncoder.getProtocolInfo()` 与 `Connection.getInboundProtocol()` 提供当前状态的 `ProtocolInfo`，其 `codec()` 可编解码。
4. **方案 A（QUIC TLS 承担载荷加密）是 2B 唯一现实的起点**：必须保留登录身份交换（公钥/挑战/`ServerboundKeyPacket`、`hasJoinedServer`/`joinServer`），只对已标记为 LSF-QUIC 的连接**跳过安装 Minecraft stream cipher handler**，同时保留原版状态机、协议 codec 和 PacketListener。不要删掉登录步骤，不要全服无差别取消加密。
5. **推荐 2B 实现边界**：保留 vanilla `PacketEncoder`/`PacketDecoder` 和全部协议切换逻辑，把**它们产出的字节**换成 LSF Frame 承载；不要重写 Packet 注册表，也不要自己实现 MC packet ID 表。最小可行实验是：在标记的 QUIC 连接上不安装 `encrypt/decrypt`（以及首版不安装 MC zlib 压缩 handler），由 QUIC TLS 加密、QUIC 流承载 LSF 帧；通过 QUIC 读线程必须把数据交回 connection 的 Netty event loop。
6. **Phase 1 的 loopback bridge 有一个时序问题必须先解决**：目前客户端是在本机 TCP 已接受、Minecraft 已开始按普通 TCP 方式读取之后才尝试 QUIC。Packet-aware 模式必须在任何 Hello 字节发出之前确定；否则拿不到“已建立 QUIC 的干净连接”。建议将 QUIC 建连/能力确认前移为连接前 preflight，或在不成功的早期分支完全保持 vanilla TCP（不能中途换编解码格式）。
7. **Youer 的额外风险**：Velocity native cipher/compressor 的 handler 名与位置不变，但 `pendingProtocolPackets`、packet limiter、proxy protocol、Paper 插件 `ChannelInitializeListener` 均可影响 pipeline。Mod-only Mixin 方案原则上可行（普通客户端和 Youer 服务端都能注入），但必须先做 online-mode 真实 Youer 服务端测试；Youer Patch 只在需要取得稳定 transport/事件接入点时再加，不应复制整套网络栈。

## 2. 四条网络调用链（源码证据）

### 2.1 客户端发送：逻辑 → Packet → 字节 → TCP

```text
ServerPlay/ClientPlay/其他代码
  -> Connection.send(Packet<?>[, listener][, flush])              N: Connection.java:328-343
  -> sendPacket(...) 在 channel.eventLoop 上排队                       N: Connection.java:354-361
  -> doSendPacket -> channel.write/writeAndFlush(Packet)             N: Connection.java:363-380
  -> [packet_handler -> unbundler -> neoforge filters]               N: Connection.java:524-531, 258-276
  -> PacketEncoder.encode -> protocolInfo.codec().encode(ByteBuf, Packet)  N: PacketEncoder.java:20-42
  -> [compress] -> prepender -> [encrypt] -> socket                  N: Connection.java:533-542, 573-577, 607-629
  -> Netty channel -> TCP socket
```

- `Connection.send(Packet)` 的全部三条重载和 `sendPacket`/`doSendPacket` 见 `N:Connection.java:328-380`。`sendPacket` 明确检查/切换到 `channel.eventLoop()`，所以**实际的写、编码和后续 outbound handler 都在 Netty event loop**（N:354-360）。
- `doSendPacket` 的 `ChannelFuture` 成功/失败会驱动 `PacketSendListener`（N:365-379）；若我们绕过 `Channel.writeAndFlush`，必须自己给等价的 future/listener 语义，否则依赖 onSuccess/onFailure 的状态转换（例如 login→config 的完成回调）会坏。
- `configureSerialization` 初始添加 `splitter`、`flow_control`、`inbound_config/decoder`、`prepender`、`outbound_config/encoder`（N:Connection.java:533-542）。
- 协议切换时，`UnconfiguredPipelineHandler.setupInboundProtocol` 把占位 handler（名字仍是 `inbound_config` 或 `decoder`）**替换**成新的 `PacketDecoder(protocolInfo)`；出站同理换成新的 `PacketEncoder`（N:UnconfiguredPipelineHandler.java:16-33；N:Connection.java:235-255, 258-283）。**不能缓存旧 ProtocolInfo。**
- `PacketEncoder` 用当前 `ProtocolInfo` 的 `codec().encode(buf, packet)` 写出 packet ID+payload；`getProtocolInfo()` 是 public（N:PacketEncoder.java:20-47）。
- `PacketEncoder` 结束时的 `ProtocolSwapHandler.handleOutboundTerminalPacket`（N:PacketEncoder.java:41）以及 `PacketSendListener` 是换状态/断开逻辑的一部分，不可无视。

**NeoForge 插在 encoder 之前的过滤器（关键新增发现）**

- `NetworkFilters.injectIfNecessary` 在每次 `setupOutboundProtocol` 的 bundler 安装之后执行（N:Connection.java:271-274）。它把 `neoforge:vanilla_filter` 和 `neoforge:splitter` **addAfter("encoder")**（N:net/neoforged/neoforge/network/filters/NetworkFilters.java:26-49）。
- Netty outbound 是 **tail→head** 遍历，所以这些 filter 在 encoder **之前**运行。`GenericPacketSplitter` 是 `MessageToMessageEncoder<Packet<?>>`，对超大自定义 payload 调 `encoder.getProtocolInfo().codec().encode` 后拆成多个 `SplitPacketPayload` Packet（N:.../GenericPacketSplitter.java:42, 62, 83-135）。
- 含义：如果 Packet-aware 钩子放在 `Connection.send`/`packet_handler` 出口，它看到的是**过滤/解包前的原始 Packet**；后续 NeoForge 可能把大包拆成多个包。若放在 `encoder` 入口（filter 之后），看到的是**真正要编码的 wire-level Packet**。两种“Packet 边界”不能混用。若自行拆包/合包，必须保留 `neoforge:splitter` 的语义和重注入时机。

### 2.2 服务端接收：TCP → 字节 → Packet → 线程投递

```text
ServerConnectionListener.childHandler ChannelInitializer
  -> pipeline: timeout, [legacy_query], splitter, flow_control, ...
  -> Connection.configureSerialization(... SERVERBOUND ...)        Y: ServerConnectionListener.java:116-132
  -> Connection.configurePacketHandler -> hackfix, packet_handler   Y: ServerConnectionListener.java:164; Connection.java:687-694
  -> [decrypt] -> splitter -> [decompress] -> flow_control
  -> PacketDecoder.decode -> protocolInfo.codec().decode(ByteBuf)    N: PacketDecoder.java:23-56
  -> [bundler] -> packet_handler (Connection) -> channelRead0       N: Connection.java:183-204
  -> genericsFtw(packet, listener) -> Packet.handle(listener)
  -> PacketUtils.ensureRunningOnSameThread -> server main thread
```

- 服务端初始 pipeline 初始化在 Youer `Y:net/minecraft/server/network/ServerConnectionListener.java:116-166`：`timeout` read handler、`legacy_query`、`Connection.configureSerialization(SERVERBOUND)`、`Connection.configurePacketHandler`、handshake listener，最后 `ChannelInitializeListenerHolder.callListeners`（Paper 插件可再插 handler，Y:166）。
- `PacketDecoder.decode` 直接调用 `protocolInfo.codec().decode(ByteBuf)`，成功后把 Packet 加入 `out` 列表（N:PacketDecoder.java:23-56）。`inboundProtocol` 由 `Connection.setupInboundProtocol` 设置，且 `getInboundProtocol()` 是 public（N:Connection.java:240, 669-671）。
- 解码后的 Packet 从 pipeline 的最后 handler `packet_handler`（就是 Connection 本身）进入 `channelRead0`（N:Connection.java:183-204，配置在 N:524-531）。这里调用 `packetListener.shouldHandleMessage(packet)` → `packet.handle(listener)`（N:189-192）。
- `PacketUtils.ensureRunningOnSameThread`（N:PacketUtils.java:21-40）：若当前线程不是目标 `BlockableEventLoop` 线程，会把 `packet.handle(listener)` 用 `executeIfPossible` 投递到主线程并抛 `RunningOnDifferentThreadException`；`Connection.channelRead0` 专门吞掉该 marker（N:192-193）。Youer 的版本在投递任务里多了 `processedDisconnect` 保护（Y:PacketUtils.java:24）。**所以 QUIC 读线程不能直接调用 PacketListener.handle / 世界逻辑。** 应先回 `connection.channel.eventLoop()`，并让代码走与原版相同的线程切换/异常路径。

### 2.3 服务端发送 / 客户端接收（反向链）

- 服务端发送同样走 `Y:Connection.send -> sendPacket -> doSendPacket -> channel.writeAndFlush(Packet)`，编码/压缩/加密 handler 与客户端对称（只是 flow 方向相反）。
- 客户端接收初始 pipeline 在 `N:Connection.connect()` 的 `ChannelInitializer` 里：`timeout` → `configureSerialization(CLIENTBOUND)` → `configurePacketHandler`（N:Connection.java:501-513）；解码后同样到 `Connection.channelRead0`，再交给 `ClientPacketListener` / 客户端 handler。
- 客户端 Play 配置的入口见 `N:ClientConfigurationPacketListenerImpl.handleConfigurationFinished`（N:.../ClientConfigurationPacketListenerImpl.java:125-161）：先 `setupInboundProtocol(GameProtocols.CLIENTBOUND_TEMPLATE...)`，再发 FinishConfiguration，再 `setupOutboundProtocol(GameProtocols.SERVERBOUND_TEMPLATE...)`。

### 2.4 Pipeline 物理顺序（读源码得出的静态顺序）

下面是普通客户端在 **Login 后启用 encryption、随后启用 compression、NeoForge filters 已注入**时，按 head→tail 的静态推导顺序（`setupCompression`/`setEncryptionKey` 用 `addBefore`/`addAfter` 的语义推导；2B 前应在真实连接上打一份 pipeline dump 验证）：

```text
timeout → decrypt → splitter → decompress → flow_control → decoder → bundler → encrypt → prepender → compress → encoder → [neoforge:vanilla_filter / neoforge:splitter] → unbundler → hackfix → packet_handler
```

- 入站（head→tail）：`decrypt` 先解整条字节流 → `splitter` 拆长度前缀帧 → `decompress` → `flow_control` → `decoder` → `bundler` → `packet_handler`。
- 出站（tail→head）：`packet_handler` → `hackfix` → `unbundler` → NeoForge filters → `encoder` → `compress` → `prepender` → `encrypt` → socket。
- handler 名常量在 `N:net/minecraft/network/HandlerNames.java:3-19`；压缩名 `decompress`/`compress`，加解密名 `decrypt`/`encrypt`，帧前缀名 `splitter`/`prepender`。
- `bundler`/`unbundler` 只在 `ProtocolInfo.bundlerInfo() != null` 时，由 `setupInboundProtocol` / `setupOutboundProtocol` 在 decoder/encoder 之后添加（N:Connection.java:246-252, 265-275）。`unbundler` 会把 bundle 展成多个 wire Packet；`bundler` 会把解码后的 bundle 内容重新聚合后交给 packet_handler。
- **网络 filter 的注入顺序同样是动态的**：每次出站协议切换都会 remove 旧的 `DynamicChannelHandler` 再 addAfter(`encoder`)，因此任何“固定 addAfter encoder”的钩子都可能与 NeoForge 的 filter 顺序/生命周期冲突（N:NetworkFilters.java:26-63）。

## 3. 登录、Configuration、Play 与加密/压缩启停

### 3.1 状态切换（普通客户端 + Youer 服务端）

| 步骤 | 普通客户端证据 | Youer 服务端证据 |
|---|---|---|
| 初始 pipeline | `configureSerialization`；`initiateServerboundConnection` 先 setInbound、发 `ClientIntentionPacket`、再 setOutbound（N:Connection.java:309-325） | `ServerConnectionListener` 建 pipeline（Y:ServerConnectionListener.java:116-166） |
| Login Hello/Key | `handleHello` 生成 secret、发起 `joinServer`；`setEncryption` 发送 KeyPacket 后回调 `setEncryptionKey`（N:ClientHandshakePacketListenerImpl.java:111-152） | `handleKey` 验证 challenge、派生 secret、`setupEncryption`、异步 `hasJoinedServer`（Y:ServerLoginPacketListenerImpl.java:289-309） |
| 登录取证/接受 | —— | `startClientVerification` 等；压缩包发送并 `thenRun(setupCompression)`（N:ServerLoginPacketListenerImpl.java:144-150；Y:247/270） |
| Login → Configuration | handleGameProfile: setupInbound(Configuration CLIENTBOUND)、send LoginAcknowledged、setupOutbound(Configuration SERVERBOUND)（N:ClientHandshakePacketListenerImpl.java:177-205） | handleLoginAcknowledgement: setupOutbound(Configuration CLIENTBOUND)、setupInbound(Configuration SERVERBOUND)、startConfiguration（N:ServerLoginPacketListenerImpl.java:234-244；Y:442-448） |
| Configuration → Play（客户端） | handleConfigurationFinished: setInbound(Game CLIENTBOUND)、发 FinishConfiguration、setOutbound(Game SERVERBOUND)（N:ClientConfigurationPacketListenerImpl.java:125-161） | —— |
| Configuration → Play（服务端） | —— | handleConfigurationFinished: setOutbound(Game CLIENTBOUND)、PlayerList.placeNewPlayer；placeNewPlayer 中 setInbound(Game SERVERBOUND)（N:ServerConfigurationPacketListenerImpl.java:163-194；Y:PlayerList.java:239-242） |
| 解绑/关闭 | channelInactive/exceptionCaught → disconnect；tick/handleDisconnection（N:Connection.java:631-646 等） | 同名方法 + Youer `pendingProtocolPackets.clear()`（Y:Connection.java:815-852） |

补充：`ClientIntentionPacket` 在 `setupOutboundProtocol(SERVERBOUND LOGIN)` **之前**通过 `sendPacket` 直接发送（N:Connection.java:318-322）；`initiateServerboundConnection` 是 `STATUS`、`LOGIN`、`transfer` 共用入口（N:Connection.java:295-325）。因此任何绕过 `Connection` 写路径的 Packet-aware 实现都必须特别处理 “outbound protocol 尚未配置时的第一个 packet”。

### 3.2 加密 handler 的安装/移除

- **普通客户端**：`ClientHandshakePacketListenerImpl.setEncryption` 把 `connection.send(serverboundkeypacket, PacketSendListener.thenRun(() -> connection.setEncryptionKey(cipher, cipher1)))` 作为 login KeyPacket 的成功回调（N:ClientHandshakePacketListenerImpl.java:149-151）。`Connection.setEncryptionKey` 设 `encrypted=true` 并 `addBefore("splitter","decrypt", CipherDecoder)`、`addBefore("prepender","encrypt", CipherEncoder)`（N:Connection.java:573-577）。
- **Youer 服务端**：`ServerLoginPacketListenerImpl.handleKey` 调用 `this.connection.setupEncryption(secretkey)`（Y:ServerLoginPacketListenerImpl.java:306）；`Connection.setupEncryption` 用 VelocityCipher 创建 decrypt/encrypt 后以同样名字/位置插入（Y:Connection.java:736-749）。
- 加密只**添加**，代码中未见移除；是双向、跨字节连续的状态（`CipherDecoder`/`CipherEncoder` 基于 `Cipher`/Velocity cipher 对流式 ByteBuf 作 `update`）。一旦安装，`splitter` 之前看到的都是 ciphertext；从 ciphertext 中无法判断 MC packet 边界。
- **Youer 客户端源码差异**：Y 的 `ClientHandshakePacketListenerImpl.setEncryption` 注释掉了发送/回调（Y:149-152）。不能将此作为普通客户端事实。普通客户端在本轮开发 smoke 中与 Youer 服务端离线模式正常；在线模式尚未实测。
- 如果采用方案 A：要分别用 Mixin 拦截/条件化 `N:Connection.setEncryptionKey`（普通客户端）与 `Y:Connection.setupEncryption`（Youer 服务端），仅对标记为 LSF-QUIC 的连接跳过 cipher 安装。**不要修改 challenge/secret/`hasJoinedServer`/`joinServer` 流程**：登录认证仍靠它们；只是把 payload 加密交给 QUIC TLS。

### 3.3 压缩 handler 的安装/移除

- 普通客户端收到 `ClientboundLoginCompressionPacket` 后调用 `connection.setupCompression(threshold,false)`（N:ClientHandshakePacketListenerImpl.java:229-233）。
- 普通服务端在登录发送压缩包（N:ServerLoginPacketListenerImpl.java:144-150）；Youer 服务端同样（Y:247/270），只是 `validateDecompressed` 传 true。
- `setupCompression(threshold >= 0)`：`decompress` addAfter("splitter")、`compress` addAfter("prepender")（N:Connection.java:607-629；Y:788-813 用 VelocityCompressor）。`threshold < 0` 时移除这两个 handler（N:620-628）。
- 压缩是每 packet frame 的 zlib（`CompressionEncoder`/`Decoder`，N:CompressionEncoder.java:20-49, N:CompressionDecoder.java:26-48）；它在加密**之内**：入站 decrypt→…→decompress→decoder；出站 encoder→compress→prepender→encrypt。**两端必须同一顺序/同一 threshold，不能一端启用一端不启用。**
- 方案 A 的 2B 最小路径建议：对 QUIC 标记连接不安装原版 `compress/decompress`，由 QUIC TLS 加密 + LSF Frame 层承载未压缩的 MC codec 字节；在日志/协商中明确该模式。若需要压缩，必须在 LSF 层定义 `COMPRESSED` flag 并在两端按同一规则处理，**不要**一边用原版压缩一边用自定义压缩。必须分别用 `online-mode` 和 `network-compression-threshold` 的开启/关闭组合验证。

## 4. 真正可用的 Packet-aware 接入点

### 4.1 我们不能用 Phase 1 bridge 直接看 Packet

Phase 1 在 client 与 server 两端都是 raw TCP loopback 字节流（`QuicClientBridge`/`QuicServerService`）。在登录后，流被 ciphertext 覆盖，且压缩/加密 handler 位于 socket 与 Packet codec 之间；bridge 没有 key、也不应重复实现 cipher。**把当前 bridge 的 1 条 QUIC stream 改成 5 条、再按字节切片分发不可行**：跨 stream 会打乱 packet 边界，且 cipher 的字节流状态不能拆。

### 4.2 可观察的 Packet 边界

| 观察点 | 能看到什么 | 优点 | 代价/约束 |
|---|---|---|---|
| `Connection.send` / `doSendPacket`（N:328-380） | 任何 `Packet<?>`，在写 channel 前 | Mixin 简单；拿到对象 | **在 NeoForge filters/unbundler 之前**；大自定义包还没被 split；`ChannelFuture`/listener 语义不在；不能转发原 channel 后重入 |
| `PacketEncoder.encode` 入口（N:PacketEncoder.java:20-42） | 经过 filter/unbundler 后的 wire-level Packet | 有 `getProtocolInfo()`；就是原版编码输入 | 需要替换/拦截 encoder，处理 `PacketSendListener`、flush；`PacketEncoder` 每次协议切换被替换 |
| `PacketDecoder.decode` 出口（N:PacketDecoder.java:23-56） | `Packet<?>`（但尚未过 bundler） | 原版 codec 已完成 decode；可验证 packet type | decoder 每次协议切换被替换；在 bundler 之前 |
| `Connection.channelRead0`（N:183-204）→ packet_handler | 经 bundler 后、准备交给 listener 的逻辑 Packet | 最接近原版新 Packet 入口；`getInboundProtocol()` 可用 | 要回到 connection event loop 才能调用/投递；必须保持 RunningOnDifferentThread 语义 |
| `PacketUtils.ensureRunningOnSameThread` | 真正的线程投递入口 | 原版线程语义 | 只能在主线程/或投递后执行；不能在 QUIC 读线程直接调用 |

**推荐的 2B 单流边界**（先实现最小、可验证版本，再接 Play）：

1. **保留** vanilla `PacketEncoder`、`PacketDecoder`、`ProtocolInfo` codec、`UnconfiguredPipelineHandler` 的协议切换、PacketListener。不自己重写 packet ID 表。
2. 对标记为 QUIC 的连接：跳过 `encrypt/decrypt` handler（方案 A）；首版跳过 `compress/decompress`。
3. 在已有本地 TCP（loopback）上，用 LSF Frame 取代裸的 Minecraft framed bytes：在 `prepender` **之后的 outbound 视图**（即物理 `addBefore("prepender", ...)`）接入一个 LSF 帧写出 handler，把 `[VarInt length][encoded packet bytes]` 包成一条 LSF Frame（Frame 中 Packet ID 从 encoded packet 首个 VarInt 提取，payload 可保持原 encoded bytes）；在 `splitter` 之后（`addAfter("splitter", ...)`）接入 LSF 帧解码 handler，校验 Frame 并把 `[encoded packet bytes]` 重新送进 `decoder`。
   - 关键：handler 名称/相对位置必须避开 `prepender`/`splitter`、NeoForge filters、bundler 的动态增删；要实现为可重复注入/持久 handler（不要依赖只在启动时 `addLast` 一次）。
   - 若后续要自己只处理“packet ID+payload”而不是保留 vanilla 长度前缀层，可在 `encoder` 入口/`decoder` 出口（真正 wire Packet 边界）做自定义 MessageToMessageCodec；但必须先解决与 NeoForge filters 的顺序。
4. **入站**：LSF 读线程完成 Frame 校验后，把解码得到的 vanilla bytes 通过 `connection.channel.eventLoop().execute(...)` 注入到 inbound pipeline（等价于 `pipeline.fireChannelRead` 的合适位置），让原版 `PacketDecoder`→bundler→packet_handler→PacketListener/PacketUtils 执行；**不得**直接跨线程调用 `PacketListener.handle`。
5. **握手/回退**：Packet-aware 必须在进入 Minecraft 登录前选定（建立连接 preflight）。若 QUIC 建连/能力失败而走 TCP，就完全保持原版 pipeline，不能先开始一个 LSF 模式再回退。现有 Phase 1 的“先让游戏连本机，再在 tunnel 线程尝试 QUIC”的顺序不适用于 2B，需要改造（例如 preflight 成功后才让客户端开始连接；或在失败分支关闭 local socket 并让 ConnectScreen 重试普通 TCP，仍不可混用两种流格式）。
6. **真实 IP/Youer**：Phase 1 loopback 进入 Minecraft 的 `Connection.address` 仍是 127.0.0.1；2B 若继续使用 loopback 作为本地帧承载，这个问题仍在。可在之后将 QUIC 会话的 remote address 注入原版 `Connection.address`（需要 Mixin/Youer 原生接入点），或保留 loopback 但记录 KNOWN 限制；不要允许公网客户端伪造 PROXY 地址。

### 4.3 方案 A 与方案 B 的取舍

| 方案 | 可行性依据 | 主要风险 | 结论 |
|---|---|---|---|
| **A：QUIC TLS 承担载荷加密，登录身份交换保留** | cipher 安装是 `Connection.setEncryptionKey/setupEncryption` 的独立步骤（N:573-577 / Y:736-749）；login 命中 `joinServer`/`hasJoinedServer`（N:ClientHandshake...:130-146；Y:ServerLogin...:289-309）与该步骤可解耦；QUIC 已做 TLS 1.3 与 pin（Phase 1 已测） | 需对普通客户端 Mixin + Youer 服务端 Mixin；正版 online-mode 未实测；Youer 客户端源码异常；代理登录/Velocity 转发、transfer 可能依赖原版加密顺序；未加密的 MC 字节在进程内可见（本机 loopback） | **推荐先做 A 的最小可验证实现**，在线模式通过前不宣称支持 |
| B：保留 MC stream cipher 再叠 LSF frame 层 | 不改变安全模型；原版在线模式完全兼容 | cipher 是连续字节流；要取得 Packet 边界必须在 cipher 之前保存/重建边界（需新封装+安全审查）；等同于自造 record 层；不能在现有 bridge 上做 | 2B 不选；除非 A 在线模式被证伪，并且有专门密码学评审 |

> 禁止：在未确认 online-mode 登录语义前直接取消 MC 加密；在 ciphertext 上切 packet；两端使用不一致压缩；pin 失败后还承载登录数据。

## 5. 线程模型、生命周期与需要保持的不变量

- **出站**：`Connection.send` 可从任意线程调用；未连接时进 `pendingActions`；连接后 `sendPacket` 若不在 `channel.eventLoop()` 就 `execute`（N:354-360），所以实际 `doSendPacket`/`PacketEncoder`/channel writes 都在 Netty event loop。新传输若用独立 QUIC 线程，需用有界队列把任务投递到同一 event loop，并保持每连接 FIFO；不能从游戏线程直接阻塞写 QUIC。
- **入站**：Netty event loop 执行 decoder 和 `channelRead0`；通过 `PacketUtils.ensureRunningOnSameThread` 把游戏逻辑投递到服务器主线程/客户端线程（N:21-40）；`Connection.channelRead0` 捕获 `RunningOnDifferentThreadException`。QUIC 读线程应把完整字节/Packet 交回 event loop，而不是直接 `handle`。
- **ChannelFuture/listeners**：`Connection.doSendPacket` 的 `ChannelFuture` 成功/失败驱动 `PacketSendListener`（N:365-379）；PacketBundle/ProtocolSwap 转换依赖 `ProtocolSwapHandler`（N:PacketEncoder.java:41, PacketDecoder.java:55）。替换 Channel/encoder 会让这些语义丢失，必须有等价回调。
- **生命周期**：client `Connection.connect` 建 pipeline 后 `channelActive` 设 `channel`/`address` 并登记 NeoForge ConnectionUtils（N:118-125；Youer 对应 Y:157-169）；`channelInactive` 产生 endOfStream；`exceptionCaught` 处理异常/断开/超时（N:178-...）；`tick` 调 listener.tick、处理 `handleDisconnection`（N:631-646）。服务端连接由 `ServerConnectionListener` 创建、加入 pending 列表；正常关闭由 `disconnect` → channel close → channelInactive 驱动。任何替换 transport 必须补齐这些入口/出口。
- **Pipeline 动态性**：协议切换替换 `decoder`/`encoder`；每个出站协议切换重新注入/移除 NeoForge `DynamicChannelHandler`；Paper 插件可监听 channel 初始化后再改 pipeline（Y:ServerConnectionListener.java:166）。插入位置和 handler 生命周期必须与此兼容。

## 6. Youer 相对上游的主要差异（与网络相关）

| 位置 | Youer 差异 | 对 2B 的影响 |
|---|---|---|
| `Y:Connection.java` 87-123, 138-151 等 | Paper packet limiter、`mohist$isClosing`、`getPlayer()`、`haProxyAddress`、`virtualHost` 等字段 | `channelRead0` 里有额外限流/状态分支（Y:254-325）；绕过 pipeline 直调 `packet.handle` 会绕过这些保护，不可行 |
| `Y:Connection.java:23, 408-422, 504-506` | `pendingProtocolPackets` 在协议切换期间排队发送包，并在切换后 flush | 说明原版也在意 protocol switch 的 flush 时机；Packet-aware 的发送队列必须与其配合，不能简单在 channel 上即时 write |
| `Y:Connection.java:736-749, 788-813` + `Cipher*/Compression*` | 改用 Velocity native cipher/compression | 方案 A 的“跳过 cipher 安装”需针对 `setupEncryption`（不是 `setEncryptionKey`）；handler 名/位置不变 |
| `Y:ServerConnectionListener.java:132-166` | Paper proxy protocol 可改写 `Connection.address`；`ChannelInitializeListenerHolder` 可插 handler | handler 注入不能假定 pipeline 只有 vanilla set；代理地址本来就有自己的信任问题 |
| `Y:PacketUtils.java:24` | 投递任务前检查 `processedDisconnect` | 自己投递游戏逻辑时应保留等价保护，或走 vanilla `PacketUtils` |
| `Y:ClientHandshakePacketListenerImpl.java:149-152` | `setEncryption` 发送/回调被注释 | **不是普通客户端行为**；必须确认该文件是否仅用于 integrated/捆绑客户端，不能用于在线模式结论 |
| `Y:ServerLoginPacketListenerImpl.java:247,270` | 压缩包发送处（with thenRun setupCompression） | 与普通服务端相同语义，仅压缩实现换 Velocity；测试必须用 Youer 实跑 |
| `Y:ServerConnectionListener.java:111-114` | 启动日志 “Using Velocity cipher/compression” | 真实 Youer 服务端运行测试需要确认 native 库可用 |

## 7. 给 Phase 2B 的实施顺序与验证门槛

1. **先验证方案 A 的登录前提**（不写多流）：用普通 NeoForge 客户端连接 Youer 服务端，对标记连接跳过 cipher，保留 login key exchange/身份验证；测 online-mode 正版账号、离线、`network-compression-threshold=-1`/有阈值。未过 cannot claim。
2. **再加 LSF 帧层**：先用真实 pipeline 的 `PacketEncoder`/`PacketDecoder` 代码路径，在标记 QUIC 连接上做单流 Frame 编码/解码。先做内存 echo 再上真实连接。Frame 字段按 `docs/protocol/lsf-quic-v2.md`（本阶段另写）；Frame 编解码测试用任意 ByteBuffer 分片/合并、截断、非法长度/版本/flag、VarInt 溢出。
3. **最后接登录/Configuration/Play 状态切换**：不要替换 `setupInboundProtocol`/`setupOutboundProtocol` 逻辑；利用现有 ProtocolInfo/handler 替换。`ClientIntentionPacket` 在 outbound 协议建立前发送的特例必须单独处理（N:318-322）。
4. **保持原版 TCP 路径不回归**：所有跳 cipher/压缩/帧层的行为必须限定于“已确认 QUIC 且包感知协商成功”的连接。
5. 2C+（多 Stream、WDRR、依赖）必须等 2B 真实双端跑通后再做；当前不做。

## 8. 未确认 / 待运行验证（不得当作已证实）

- 没有实测普通 NeoForge 21.1.264 客户端 × Youer 实服在 **online-mode** 下跳过 MC cipher 后的完整登录；包括代理登录、Velocity、transfer、聊天签名等。
- Youer 树的 `ClientHandshakePacketListenerImpl.setEncryption` 注释的用途与影响范围未确认（很可能仅 integrated/内部，需验证）。
- 静态推导的 pipeline 物理顺序需在真实连接上用运行时 dump 复核（本审计未运行调试注入）。
- 原版压缩 handler 对 Packet-aware 的影响：建议 2B 跳过；若决定保留，必须做到两端顺序一致并重新验证。
- Packet-aware 与 Phase 1 loopback bridge 的连接前协商顺序只是架构建议，尚未实现。
- 16 个/其他 Mod 的 Mixin 冲突、Paper 插件在 `ChannelInitializeListener` 里修改 pipeline 的兼容性未测。

## 9. 文件索引（关键源码）

- `N:net/minecraft/network/Connection.java` — send/sendPacket/doSendPacket 328-380；channelRead0 183-204；setupInbound/Outbound 235-283；configureSerialization/PacketHandler 524-542；setEncryptionKey 573-577；setupCompression 607-629；getInboundProtocol 669-671。
- `N:net/minecraft/network/PacketEncoder.java` — encode 20-42；getProtocolInfo 45-47。
- `N:net/minecraft/network/PacketDecoder.java` — decode 23-56。
- `N:net/minecraft/network/ProtocolInfo.java` — codec() 等 13-23。
- `N:net/minecraft/network/UnconfiguredPipelineHandler.java` — replace decoder/encoder 16-33。
- `N:net/minecraft/network/CompressionEncoder.java`、`CompressionDecoder.java` — 每 packet 压缩方向/阈值。
- `N:net/minecraft/network/protocol/PacketUtils.java:21-40` — 投递与线程切换。
- `N:net/minecraft/client/multiplayer/ClientHandshakePacketListenerImpl.java:111-152,177-205,229-233` — 客户端登录/加密/配置切换。
- `N:net/minecraft/client/multiplayer/ClientConfigurationPacketListenerImpl.java:125-161` — 客户端配置→Play。
- `N:net/minecraft/server/network/ServerLoginPacketListenerImpl.java:140-164,234-244` — 服务端压缩/Login→Config。
- `N:net/minecraft/server/network/ServerConfigurationPacketListenerImpl.java:163-194` — 服务端配置→Play。
- `N:net/neoforged/neoforge/network/filters/NetworkFilters.java:26-63`、`GenericPacketSplitter.java:42-135` — encoder 前过滤器与拆包。
- `Y:net/minecraft/network/Connection.java:687-694,736-749,788-813,815-852` — Youer pipeline/加密/压缩/关闭。
- `Y:net/minecraft/server/network/ServerConnectionListener.java:116-166` — 服务端 pipeline/代理协议/插件注入点。
- `Y:net/minecraft/server/players/PlayerList.java:239-242` — 服务端 Play inbound 协议设置。
- `Y:net/minecraft/server/network/ServerLoginPacketListenerImpl.java:247,270,289-309,442-448` — 压缩/Key/切换。
- `Y:net/minecraft/server/network/ServerConfigurationPacketListenerImpl.java:163-194` — 服务端配置→Play。
