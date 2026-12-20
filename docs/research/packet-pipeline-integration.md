# Phase 2C.1：Packet-aware pipeline 集成点

- 范围：实现 Frame v2 单流 Packet-aware 模式前的四向插入方案；**不改运行时行为**（本文件只是设计 + 证据）。
- 依据：`docs/research/minecraft-network-pipeline.md`、`docs/plans/phase-2c-to-release.md` §3。
- 源码记号沿用网络栈审计：**N** = 普通 NeoForge 21.1.264 源码（`neoforge-21.1.264-sources.jar` 解包）；**Y** = Youer b85b26e0 的 server 工作树。行号以审计时的源码为准。

## 0. 决定摘要

1. 2C 单流模式使用**独立的 ALPN `lsf-quic/2`**（Packet-aware Frame v2）与 Phase 1 的 `lsf-quic/1`（原始 TCP tunnel）区分。服务器同时注册两个 ALPN。ALPN 交集失败就是普通不可用；PIN/证书错误仍然不回退。HANDSHAKE Frame 的 payload 继续留空/未定义（以后做细粒度能力时再用）；v2 的版本与能力入口目前由 ALPN + Frame header 的 Version 字段给出。
2. **不重写 PacketEncoder/PacketDecoder/ProtocolInfo/协议切换**。只在它们的外侧增加 Frame 适配：出站取 `prepender` 后的 `[VarInt length][encoded packet]`，入站还原成同样的 vanilla frame 后交回 `splitter`。
3. 出站 Adapter 用 `addBefore("prepender", "lsf_frame_out")`；入站 Adapter 用 `addBefore("splitter", "lsf_frame_in")`。这两个 handler 名在原版 Login/Configuration/Play 切换、NeoForge filter 注入时都**不会被替换**。
4. Packet-aware 连接在 channelActive（Login 之前）安装上下文和 Adapter；**不安装** `encrypt/decrypt`、`compress/decompress`。普通 TCP 和 `lsf-quic/1` tunnel 完全保持原行为。
5. 通过 QUIC TLS + certificate pin 供加密与身份；保留 Minecraft 的登录身份交换（`ServerboundKeyPacket`/`hasJoinedServer`/`joinServer`），在 `setupEncryption` 层只跳过 stream cipher handler 的安装，并把 `Connection.encrypted` 设为 true 以保留 `isEncrypted()` 对安全聊天/UI 的语义。

## 1. 基线的实际 handler 顺序

`Connection.configureSerialization`（N:Connection.java:533-542）先按 receiving/sending 添加 `splitter`、`FlowControlHandler`、`inbound_config/decoder`、`prepender`、`outbound_config/encoder`；协议切换用 `UnconfiguredPipelineHandler` 在**原位置**把 handler 替换为 `PacketDecoder`/`PacketEncoder`（N:UnconfiguredPipelineHandler.java:16-33）。后续 `addBefore/addAfter` 相对 `splitter`/`prepender` 的插入如下。

**普通客户端在 Login 后已启用 compression + encryption、NeoForge filter 已注入时的 head→tail 物理顺序**：

```text
timeout → decrypt → splitter → decompress → flow_control → decoder → bundler → encrypt → prepender → compress → encoder → [neoforge:vanilla_filter / neoforge:splitter] → unbundler → hackfix → packet_handler
```

- 这是源码推导的顺序（N:Connection.java:533-542, 573-577, 607-629, 246-274；N:NetworkFilters.java:26-49,63；N:HandlerNames.java:3-19）。关键点：**Netty outbound 是 tail→head**，所以 `NetworkFilters` 的 addAfter("encoder") 使它**先于 encoder** 执行；`compress` 的 addAfter("prepender") 使它在出站路径上先于 prepender（物理上在 prepender 后）。
- 入站方向（head→tail）：`decrypt` → `splitter` → `decompress` → `flow_control` → `decoder` → `bundler` → `packet_handler`。
- 出站方向（tail→head）：`packet_handler` → `hackfix` → `unbundler` → NeoForge filters → `encoder` → `compress` → `prepender` → `encrypt` → socket。
- **本方案不改这个顺序的任何已有 handler**，只在 Packet-aware 连接上让 `encrypt/decrypt`、`compress/decompress` 不出现，并加自己的两个 handler。

### 1.1 Packet-aware 连接的目标顺序

- 初始 `configureSerialization` + `configurePacketHandler`：`timeout, splitter, flow_control, inbound, prepender, outbound, hackfix, packet_handler`（bundle 相关的 handler 在协议切换时插入）。
- `addBefore("prepender", "lsf_frame_out")` 和 `addBefore("splitter", "lsf_frame_in")` 后，Play 协议（bundlerInfo 非空）时 bundler 由 `setupInboundProtocol` 的 `addAfter("decoder")` 插入、unbundler 由 `setupOutboundProtocol` 的 `addAfter("encoder")` 插入。**最终物理 head→tail 顺序**：

```text
timeout → lsf_frame_in → splitter → flow_control → decoder → bundler → lsf_frame_out → prepender → encoder → [neoforge filters] → unbundler → hackfix → packet_handler
```

（Packet-aware 连接没有 `encrypt/decrypt`、`compress/decompress`；当 bundle 信息为 null 时没有 bundler/unbundler。）

- **入站真正执行 read 的方向（head→tail）**：`timeout → lsf_frame_in → splitter → flow_control → decoder → bundler → packet_handler`。
- **出站真正执行 write 的方向（tail→head）**：`packet_handler → hackfix → unbundler → NeoForge filters → encoder → prepender → lsf_frame_out → socket`。关键点是 **encoder → prepender → lsf_frame_out**；物理上 `lsf_frame_out` 在 prepender 之前一格的索引，但 outbound 反向遍历所以最后才经过它。
- 这些位置**与协议切换无关**：`setupInboundProtocol`/`setupOutboundProtocol` 只替换 `inbound/outbound` 占位或 `decoder/encoder`；`prepender`/`splitter` 从不被替换。NeoForge `NetworkFilters` 的重注入只围绕 `encoder`。因此不需要在每次 protocol switch 重新装 Adapter。
- 已排除“insert after encoder”的方案：encoder 在协议切换时替换，且 NeoForge filter 也 addAfter encoder 动态重注入，顺序和生命周期都不稳定。
## 2. 四个方向的精确数据流

### 2.1 客户端出站

```text
Connection.send(Packet)                                   N:Connection.java:328-343
→ sendPacket 在 channel.eventLoop 排 doSendPacket             N:354-364
→ pipeline: hackfix → unbundler → filters → PacketEncoder     N:363-380, 533-542, 258-276
→ prepender： [VarInt length][packetId VarInt + payload]     N:540; Varint21LengthFieldPrepender
→ lsf_frame_out：解析长度+packetId，构造 Frame v2            ← 本方案
→ socket（loopback TCP）→ QUIC stream
```

- `lsf_frame_out` 是 outbound-only 的 `ChannelOutboundHandlerAdapter`，安装在 `addBefore("prepender", ...)` 之后（Netty 语义：实际在 prepender 之后执行）。
- 它收到 prepender 的输出：一个 ByteBuf 内应恰为 `[VarInt length][encodedPacket]`。读 length、检查剩余字节数一致、从 encodedPacket 第一个 VarInt 取 `packetId`；Frame = `MINECRAFT_PACKET, flags 0, CONTROL, priority 0, sequence=context.allocateOutboundSequence(), dependency 0, packetId, payload=encodedPacket`。`FrameCodec.encode` 的字节通过 `ctx.write` 走向 socket；不要再次经过 prepender。
- `PacketEncoder` 仍然执行原版 `ProtocolInfo.codec().encode`、`ProtocolSwapHandler.handleOutboundTerminalPacket`、`PacketSendListener` 回调 —— 这些都不被绕过（N:PacketEncoder.java:20-47, 41）。
- NeoForge `GenericPacketSplitter` 等在此位置之前已完成，因此 Frame 看到的是分片后的 wire packets，不需要重做 split 语义；size 超限由 `FrameCodec`/`ProtocolLimits` 报错，2C 默认 `maxPacketSize=1MiB`，若大包未压缩超限，应读配置而不是悄悄放行。

### 2.2 服务端入站

```text
UDP QUIC stream → server bridge → loopback TCP → Netty channel
→ timeout → lsf_frame_in：FrameDecoder → 校验 → 还原 [length][encodedPacket]
→ splitter（原版 VarInt21FrameDecoder）→ flow_control → decoder → bundler → packet_handler
→ Connection.channelRead0 → PacketListener.handle → PacketUtils 主线程投递
```

- `lsf_frame_in` 为 inbound-only 的 `ByteToMessageDecoder`，安装 `addBefore("splitter", ...)`。它只接收 raw LSF bytes，绝不能先让 splitter 看到 LSF bytes（magic `LS` 会被当成长度 VarInt 解读）。
- 对每个解码 Frame：要求 `frameType == MINECRAFT_PACKET`、`streamType == CONTROL`、`priority == 0`；校验 payload 的首个 VarInt 等于 frame.packetId；**最后**才提交入站 sequence（见 §4），这样任何被拒绝的 Frame 都不会推进期望序列；组装 `[VarInt(payload.length)][payload]` 的 vanilla 外层帧并 `ctx.fireChannelRead`，由原版 splitter 继续拆掉长度前缀。
- 于是原版 `PacketDecoder` 不需要修改，也不需要把 Frame payload 再走一次 `PacketEncoder/PacketDecoder` 之外的 codec；不会重复调用原版编码/解码。
- Frame 格式错误直接抛 `FrameFormatException` → `DecoderException`/exceptionCaught → 连接断开；不要跳字节继续。

### 2.3 服务端出站

和 2.1 完全对称：`Connection.send → PacketEncoder → prepender → lsf_frame_out → loopback → server bridge → QUIC stream`。

### 2.4 客户端入站

和 2.2 完全对称：`QUIC stream → client bridge → loopback → lsf_frame_in → splitter → decoder → Connection.channelRead0 (event loop) → ClientPacketListener / PacketUtils`。

## 3. Cipher / Compression / NeoForge filter 的处理

### 3.1 Cipher

- **普通客户端**：正常调用链是 `ClientHandshakePacketListenerImpl.handleHello → ServerboundKeyPacket 成功回调 → Connection.setEncryptionKey(Cipher,Cipher)`（N:ClientHandshake...:111-151；N:Connection.java:573-577），它设 `encrypted=true` 并在 `splitter` 前/`prepender` 前加 `decrypt/encrypt`。
- **Youer 服务端**：`ServerLoginPacketListenerImpl.handleKey → Connection.setupEncryption(SecretKey)`（Y:ServerLoginPacketListenerImpl.java:289-309，Y:Connection.java:736-749），用 VelocityCipher 插同样两个 handler。
- 2C 对 packet-aware context 的 Mixin：在 `Connection.setEncryptionKey`（正常客户端；也用 require=0 兼容非 Youer 的普通服务端）与 `Connection.setupEncryption(SecretKey)`（Youer 服务端）HEAD `cancellable`；仅当 context 是 QUIC_PACKET_V2 时，`encrypted=true`（shadow field）后 cancel。不要再加 cipher handler。
- `encrypted` 标志必须设 true：`ClientPacketListener` 依据 `isEncrypted()` 准备 profile key pair/安全聊天（N:ClientPacketListener.java:449-451, 2467-2471）；`PlayerTabOverlay` 也读取它（N:PlayerTabOverlay.java:146）。把它设 true 只是保留“在线模式语义”，并非真的在用 MC cipher；真实加密由 QUIC TLS 完成。
- 普通 TCP 和 `QUIC_TUNNEL_V1` 的连接**不在** packet-aware context 中，Mixin 必须原样放行；安全 pin 失败不能走这条路径。
- 在线模式账号验证的 `joinServer/hasJoinedServer` 和 `ServerboundKeyPacket` 的交换仍完整保留；只是不安装后续的 stream cipher handler。
- 注意：这是方案 A，必须在普通 NeoForge 21.1.264 客户端 × Youer online-mode 实服上验证后才能宣称支持。Youer 树里客户端 `setEncryption` 被注释的差异按 2A 记录处理，不能用 Youer 客户端源码推断普通客户端。

### 3.2 Compression

- 第一轮 **Packet-aware 连接完全不安装** `compress/decompress`：在 `Connection.setupCompression(int,boolean)` HEAD，若 context 为 QUIC_PACKET_V2 则直接 cancel（不安装、不移除，也不改变 vanilla state）。服务端/客户端即便发 Compression 包，两端都不安装 handler，保持无压缩流。
- 必须对两端同时如此：如果只跳过一端，`splitter` 后字节会一节是压缩一节是原始，会在 `compression` 处立即失败。
- 这一步仅首轮；后续若要压缩，必须新建协商 flag 并在 **LSF Frame 层**统一处理（和在 decoder 之后还是之前无关），不能只在某一端取消。普通 TCP 仍使用原版 zlib 路径。
- `setupCompression` 在正常客户端（N:Connection.java:607-629）与 Youer 服务端（Y:Connection.java:788-813）同名同签名，简单 @Inject(cancellable) 即可；压缩包本身仍是原版登录 packet，正常由我们的 Frame 通道承载。

### 3.3 NeoForge filter / splitter / bundler

- 不修改 `NetworkFilters`；其 `neoforge:vanilla_filter` / `neoforge:splitter` 在 encoder 前运行（§1）。`GenericPacketSplitter` 的拆包由它自己完成，接收端 reassembly 是 payload handler 逻辑，仍走原版路径。
- `PacketBundleUnpacker`/`PacketBundlePacker`（unbundler/bundler）也保留原版；我们的出站 handler 在 prepender 之后，因此看到的是 bundle 展开后的 packet；入站 handler 在 splitter 之前，把 wire packet 投入后由 bundler 聚合。
- `ProtocolSwapHandler` 的 terminal packet 逻辑在 PacketEncoder/Decoder 内部，不被替换。**不能以自定义 PacketEncoder 重新实现 codec 来替代它**。

## 4. 连接上下文与安装时序

### 4.1 每连接上下文

- `LsfConnectionContext`：mode（TCP / QUIC_TUNNEL_V1 / QUIC_PACKET_V2）、目标 host/port、状态（NEGOTIATING → ACTIVE → CLOSED）、Frame 出站 sequence 计数器、入站期望 sequence、limits、close action。**不放在静态全局供 packet 路径查询**；协商成功的临时句柄由下面的 handoff registry 交给 Netty Channel，之后存入 channel 的 `AttributeKey` 并随 Channel 关闭而关闭。
- `TransportMode.TCP` 与 `QUIC_TUNNEL_V1` 不安装 LSF adapter；保持 Phase 1 原路径。
- 每条连接独立 sequence，从 1 开始，每 Frame 递增，0xFFFFFFFF 后回到 1（0 保留）。入站期望序列 `acceptInboundSequence(seq)` 在 `lsf_frame_in` 中校验；同一 Stream 内 QUIC 已保序，若不对应视为协议错误。
- 连接关闭：channelInactive/exception → context.close() → 若有关闭回调则关 QUIC session/stream；不可恢复的 QUIC 断开不尝试复用游戏会话（只允许重新完整连接）。

### 4.2 客户端 pre-connect（在任何 Minecraft Login 之前）

1. `ConnectScreen` 记录逻辑 host:port（现有 Phase 1 Mixin）。`Connection.connect` 的 outbound 连接线程上，`QuicClientBridge` 先做 **QUIC v2 preflight**：`QuicClientTransport.connect(dialHost, dialPort, pin, options{alpn=lsf-quic/2})`。超时/无监听/ALPN 不支持 → 按配置进入 Phase1 tunnel 或普通 TCP；`QuicSecurityException`（pin/证书）→ 直接失败，不回退。
2. 成功才创建 loopback ServerSocket；**此时才**返回 loopback 地址给 `Connection.connect`，所以 Minecraft 的 Login 在此之前不会开始。把 `LsfConnectionContext(mode=QUIC_PACKET_V2, session)` 注册为 `clientLoopbackPort → context` transient handoff。
3. `Connection.channelActive` 之后（仍在任何 Packet 读写之前）：Mixin 根据 `remoteAddress.getPort()` 取走 context，存入 channel attribute，并安装 `lsf_frame_out`/`lsf_frame_in`；标记 `context.markActive()`。接受本地 TCP 的 tunnel 线程随后把 loopback socket 的字节用 StreamRelay 连到已经建好的 QUIC stream；**不**在这里负责加密/应用协议。
4. `Connection.setEncryptionKey` / `setupCompression` Mixin 用 channel 上的 context 判定是否跳过。
5. 失败清理：协商失败要关闭预建 QUIC session（如果已开）、移除 handoff、恢复 / 回退；不能留半初始化连接。

### 4.3 服务端 ALPN v2 与 context 绑定

1. `QuicServerService` 的 listener 在主 ALPN `lsf-quic/1` 之外再注册 `lsf-quic/2`；`lsf-quic/2` 的 stream handler 是新的 Packet-aware gateway，**不是** Phase 1 的 raw 字节 relay。
2. 服务器接受 v2 stream 后，为它创建 `LsfConnectionContext(QUIC_PACKET_V2)`：绑定一个 `Socket backend`（先把 backend.bind(127.0.0.1:0) 得到本地 source port，再把这个 `sourcePort → context` 登记 transient handoff，再 `connect(127.0.0.1:serverPort)`），让原版 `ServerConnectionListener` 产生正常 Connection；gateway 然后才 pump stream↔backend bytes（这些 bytes 是 LSF Frames，由 Packet-aware 的 server pipeline 处理）。
3. 服务端 `Connection.channelActive`（同一个 common Mixin）根据 `remoteAddress.getPort() == backend.sourcePort` 取走 context、附到 channel、安装两个 LSF adapter。此时 `ServerHandshakePacketListenerImpl` 还没收到第一个 Packet。
4. 服务端也有 `setupEncryption`/`setupCompression` 的同一 context 判断。所有未命中的连接（普通 TCP、Phase1 v1）完全不变。
5. `QuicServerService.stop` 时关闭 endpoints/所有 backend sockets/contexts；handoff 若未被取走需清理（TTL 或停止时清理）。

## 5. 回退/安全边界

- Fallback 只发生在 **Minecraft Login 开始前**：QUIC v2 不可用 →（可选 Phase1 tunnel）→ TCP。开始登录后（Adapter 已装/已有 packet 发出）绝不能换传输、重放或用 TCP 继续原会话。
- 证书 pin 错误、TLS 身份错误、Frame/sequence 格式错误 → 关连接；不得作为普通不可用回退 TCP。
- ALPN 不匹配（服务器只支持 v1/TCP）属于能力不匹配，可按配置切换；不要在不确认 policy 的情况下一律把任何 handshake 失败当安全失败。
- 帧大小/长度/序列任何异常不可跳过继续；`FrameFormatException` 是协议错误。

## 6. 2C 第一轮实施清单（状态更新于 2026-12-20）

- [x] `TransportMode`、`LsfConnectionContext`（含独立进出站 sequence、状态机、close action）与 `LsfConnectionContextRegistry`；
- [x] pre-connect v2 negotiation + 多 ALPN server support（ALPN `lsf-quic/2`；未定义 HANDSHAKE payload）；
- [x] channelActive context handoff + `lsf_frame_out`/`lsf_frame_in` Adapter 安装；
- [x] Frame v2 + PacketId/sequence 校验（序列在全部字段校验通过后才提交）；`LsfFrameAdapterTest` 5 个 EmbeddedChannel 测试；
- [x] `setEncryptionKey`/`setupEncryption` 条件跳过，`encrypted=true`；`setupCompression` 条件跳过（代码已实现；online-mode 下的跳过尚未实机验证）；
- [ ] 完整验收矩阵：Login/Configuration/Play **已通过 offline dev smoke**；移动、`/list` 已过；NeoForge payload 专项、玩家交互、区块/传送、pin 错实机回退、UDP 不可用实机回退、中途异常断开**仍未做**；
- [ ] 普通 NeoForge 客户端 × **Youer online-mode 实服**测试（未通过前不宣称支持）；
- [x] 全量回归：48 个测试全部通过（Phase 1 13 + Frame v2 20 + Phase 2C 15）；

## 7. 已确认与未确认（设计时记录 + 实施后更新）

设计时已确认（源码证据）：上面的顺序/安装点/取消时机均来自源码；`splitter`/`prepender` 的生命周期与 `encoder`/`decoder` 不同；`encrypted` 标志的使用点已列出。

实施后新确认（2026-12-20，普通 NeoForge dev 客户端 ↔ 普通 NeoForge dev 服务端，offline-mode）：

- `channelActive` 时 runtime handler 列表显示 `lsf_frame_in` 紧跟 `splitter`、`lsf_frame_out` 紧跟 `prepender`：客户端 `[timeout, lsf_frame_in, splitter, FlowControlHandler#0, inbound_config, lsf_frame_out, prepender, encoder, hackfix, packet_handler]`；服务端同类（在协议 setup 前，`outbound_config` 尚未换成 encoder）。完整列表见 `docs/evidence/packet-aware-smoke.log`。
- offline-mode 下 Login → Configuration → Play 成功进入世界，**`setupCompression` 在两端都没有造成不一致**（若一端安装、一端不安装，Login 后的压缩切换会断开）；但这不等价于实测 online-mode cipher 路径。
- 进服后 F3 坐标移动与 `/list` 返回证明 serverbound/clientbound Play 包都能通过 Frame v2。

仍未确认（必须靠后续测试）：

- 普通客户端/Youer 服务端走 skip-cipher 后，online-mode 的全部登录、ProfileKeyPair/安全聊天、ServerTransfer、PlayerTabOverlay 是否完全正常；Youer 的 `setupEncryption(SecretKey)` 注入分支是否与普通 NeoForge 的 `setEncryptionKey` 一样生效。
- Youer 实服 JAR、Paper 插件 `ChannelInitializeListener`、`legacy_query` 等与 adapter 插点是否兼容。
- 大量区块包在无压缩 1MiB 上限下是否需要调高 limits；本次仅进入已有世界，没有专门测试从远处传送/大区块传输。
- NeoForge `NetworkFilters` 专项（generic splitter / custom payload）与更多 Play 包类别的覆盖。

## 8. 实施记录（2026-12-20）

- 代码：`LsfFrameOutboundHandler`、`LsfFrameInboundHandler`、`LsfPacketPipeline`、`VarInts`（`top.lsfstudio.quic.connection`）；`ConnectionIntegrationMixin`（common mixin）；`QuicClientBridge` 的 `tryPacketAwarePreflight`/`servePacketAware`；`QuicServerService.handlePacketAwareStream`；`QuicConfig.CLIENT_PACKET_AWARE`/`SERVER_PACKET_AWARE`（默认 false）；`QuicServerTransport.Builder.additionalProtocol`；`LsfQuic` 启动日志。
- 测试：`LsfFrameAdapterTest` 5、`LsfConnectionContextTest` 7、`QuicConnectionNegotiatorTest` 3，全量 48 个测试 0 失败。测试暴露并修复了“inbound sequence 在 packetId 校验前被提交”的状态推进 bug。
- 实测：见 `docs/testing.md` §7.3、`docs/evidence/packet-aware-smoke.log`、截图 `docs/evidence/packet-aware-f3-moved.png` / `packet-aware-play-list.png`。
- 边界：本次是普通 NeoForge dev server（非 Youer），`online-mode=false`；没有正版账号，也没有测生产 JAR、性能、多 Stream/WDRR。完整限制清单见 `docs/testing.md` §7.4。
