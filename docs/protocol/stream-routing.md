# Phase 2D — LSF Multi-Stream Routing 协议（设计与验收记录 v1.1）

- 状态：§1–§9 为协议设计/约束；§10–§14 为实现、验收与独立 review 修复记录（2026-12-20 晚）。
- 适用于 Minecraft 1.21.1 / NeoForge 21.1.264 / Youer b85b26e0；Frame 线格式仍是 `docs/protocol/lsf-quic-v2.md` 的 Frame v2。
- 本文只定义 **逻辑五 Stream 的创建、绑定、初始化、生命周期与路由规则**；不做 WDRR、依赖屏障、压缩或状态合并（Phase 3+）。

## 1. 传输能力选择：ALPN

| ALPN | 含义 |
|---|---|
| `lsf-quic/1` | Phase 1 原始 TCP 字节流隧道（不变） |
| `lsf-quic/2` | Phase 2C Packet-aware **单 Stream**，一条 QUIC bidi stream 承载所有 MINECRAFT_PACKET；不变 |
| `lsf-quic/3` | **Phase 2D Multi-Stream**：同一 QUIC Connection 上 5 条逻辑 Stream；本协议 |

客户端在 Minecraft Login 开始前用 ALPN 选定模式；服务器同时注册支持的 ALPN。`lsf-quic/2` 的单流模式必须继续可用，不能被 2D 改变。Pin/证书校验、TLS、ALPN 失败回退规则沿用 Phase 2C：pin/证书错误永不回退；普通不可用可在 Login 前按配置回退。

## 2. 五条逻辑 Stream

| StreamType（wire id） | 名称 | 默认 priority | 主要用途 |
|---:|---|---:|---|
| 0 CONTROL | S0 Control | 0 (P0) | 登录、Configuration、控制、KeepAlive、未分类保守流量（PING/PONG/GO_AWAY 仅预留，2D 未实现） |
| 1 REALTIME | S1 Realtime | 0 (P0) | 玩家输入/移动等实时状态 |
| 2 INTERACTION | S2 Interaction | 1 (P1) | 攻击、交互、使用物品、玩家操作结果 |
| 3 ENTITY | S3 Entity | 2 (P2) | 实体/玩家状态更新 |
| 4 BULK | S4 Bulk | 3 (P3) | 区块、光照、地图等大型数据 |

- `priority` 在本阶段固定为 Stream 的默认值；非默认 priority 在 2D 视为协议错误。真正的带宽调度/WDRR 属于 Phase 3，2D 不实现。
- 一个 QUIC Connection 上，每个方向每种 StreamType 恰好一条逻辑 Stream。全部由 **client-initiated bidirectional** QUIC Stream 承载；本阶段服务器不发起逻辑 Stream。
- QUIC 数值 Stream ID 由 QUIC 栈按标准分配；**它不承载 LSF 语义**。Stream 绑定只看显式 `StreamInit` 消息（§3），不假设两端独立创建后得到相同 ID。

## 3. Stream 初始化协议

### 3.1 消息载体

初始化消息放在 `FrameType.HANDSHAKE (2)` 的 Frame payload 中。每个客户端→服务端 Stream 的**第一帧**及服务端→客户端对同一 Stream 的第一帧使用 HANDSHAKE。payload 固定 25 字节：

| 偏移 | 大小 | 字段 | 规则 |
|---:|---:|---|---|
| 0 | 4 | Magic | ASCII `LSIN` (`4C 53 49 4E`) |
| 4 | 1 | InitVersion | 必须为 1 |
| 5 | 1 | MessageType | 1=REQUEST（客户端），2=ACCEPT（服务端），3=REJECT（服务端） |
| 6 | 1 | FrameVersion | 必须为 2（当前 Frame v2） |
| 7 | 1 | StreamType | 0..4；必须与所在 Frame 的 streamType 字段一致 |
| 8 | 16 | ConnectionNonce | 客户端为本次 QUIC Connection 随机生成的 16 字节值；同一 Connection 的五条 Stream 必须相同 |
| 24 | 1 | Status | REQUEST/ACCEPT=0；REJECT 用错误码（§3.4） |

所有帧字段（HANDSHAKE）约束：`flags=0`、`dependency=0`、`packetId=0`、`priority=StreamType.defaultPriority`、`streamType=StreamInit.StreamType`。每个方向每条 Stream 的 sequence 从 1 开始；**HANDSHAKE 占 sequence=1**，之后第一条 MINECRAFT_PACKET 的 sequence=2。请求和接受分别使用各自方向的 sequence 计数器。

### 3.2 创建与确认流程

1. 客户端在建立 QUIC Connection（ALPN `lsf-quic/3`）后、**Minecraft Login 之前**，生成 16 字节随机 ConnectionNonce，按 S0 CONTROL → S1 REALTIME → S2 INTERACTION → S3 ENTITY → S4 BULK 的顺序创建五条 client-initiated bidirectional QUIC Stream。顺序是确定性的实现行为，不是绑定依据。
2. 对每条 Stream，客户端先发送 HANDSHAKE `REQUEST`（StreamType、nonce、sequence=1），并等待该 Stream 上的 HANDSHAKE `ACCEPT`（相同 StreamType、nonce、status=0、服务端方向 sequence=1）。在收到 ACCEPT 前不得发送 MINECRAFT_PACKET。
3. 服务端在同一个 QUIC Connection（由传输层 `ApplicationProtocolConnection` 实例标识）上接受 Stream。每条新 Stream 在绑定前只允许 HANDSHAKE REQUEST；服务端验证 magic/版本/type/nonce/priority/flags/sequence 后，将该 QUIC Stream 绑定到 group 的 `StreamType`，回 HANDSHAKE ACCEPT。
4. 一个 QUIC Connection 的第一个 REQUEST 定义该 group 的 ConnectionNonce；后续 Stream 的 nonce 必须相同；不同 nonce 的 REQUEST 返回 REJECT `NONCE_MISMATCH`。一个 Connection 不允许出现第二个 group 或第二套五条 Stream。
5. 服务端在五个 StreamType 均绑定后进入 READY，并应在此前准备好后端 Minecraft Connection；客户端只有在五条 Stream 都收到 ACCEPT 后才进入 READY 并开始 Minecraft Login。这样 Login 的第一个包不会早于服务端后端就绪。
6. READY 后：每条 Stream 只能使用其绑定的 StreamType、默认 priority；`MINECRAFT_PACKET` 才能承载包数据。PING/PONG/GO_AWAY 为预留控制帧，2D 的 router/入站 adapter 目前直接拒绝；后续阶段再实现。
7. 任何 Stream 在 init 之后再次出现 HANDSHAKE，或 `streamType`/priority 与绑定不一致，都按协议错误处理。

### 3.3 Stream 状态（每 Stream，每方向）

```text
NEW → INITIALIZING (REQUEST sent/received) → OPEN (ACCEPT received/sent) → CLOSING → CLOSED
                                  └→ REJECTED → CLOSED
```

- `LsfStreamContext` 持独立 `nextOutboundSequence` / `expectedInboundSequence`（从 1 开始，0 保留，0xFFFFFFFF 后回绕到 1）、StreamType、priority、状态；读取/校验错误由上层关闭该 Stream。
- 一条 Stream 关闭只改变它自己的状态，不自动关闭其他 Stream。
- 2D Minecraft 策略：五条 Stream 都属于同一次 Minecraft 会话；若 READY 后任意必要 Stream 异常/提前关闭，缺失的包会破坏游戏语义，因此由上层关闭整个 Minecraft Connection（并清理其余 Stream），**不**尝试用余下四条继续同一会话。这不等同于 manager 把独立关闭传播成自动关闭。

### 3.4 REJECT 错误码

| Status | 含义 | 处理 |
|---:|---|---|
| 0 | OK（REQUEST/ACCEPT） | 继续 |
| 1 | UNSUPPORTED_INIT_VERSION | 只拒该新 Stream；不建立绑定 |
| 2 | UNSUPPORTED_FRAME_VERSION | 同上 |
| 3 | UNSUPPORTED_STREAM_TYPE | 同上 |
| 4 | ALREADY_BOUND | 同一 group 该 StreamType 已绑定；拒绝新 Stream，已有 Stream 不受影响 |
| 5 | TOO_MANY_STREAMS | 本连接/group 已达 5 条逻辑 Stream 或传输上限 |
| 6 | NONCE_MISMATCH | REQUEST nonce 与该 QUIC Connection 已建立的 group 不同 |
| 7 | INVALID_STATE | group 已 READY 或进入关闭流程，不再接受新 Stream |
| 8 | INTERNAL_ERROR | 服务端内部失败；该 Stream 不进入 READY |

REJECT 也通过 HANDSHAKE Frame（MessageType=3、同 StreamType、同 nonce、服务端 sequence=1、status=码）发出，随后只关闭该 Stream：实现先半关闭发送方向（FIN），再 abort 读取方向，**不立即 resetStream**（Kwik reset 会丢弃发送缓冲，可能冲掉尚未被对端读取的 REJECT）。对**畸形/无法解析**的初始化（bad magic/长度/未知 type/sequence 不为 1/priority 错误），服务端不猜、不回显正常响应，直接用传输层 stream error 中止该 Stream；不触及 group 其他 Stream（恶意重复由上层限流/关连接）。

实现现状：服务端当前实际会生成 `ALREADY_BOUND`、`NONCE_MISMATCH`、`INVALID_STATE` 三种 REJECT；`UNSUPPORTED_INIT_VERSION`/`UNSUPPORTED_FRAME_VERSION`/`UNSUPPORTED_STREAM_TYPE`/`TOO_MANY_STREAMS`/`INTERNAL_ERROR` 仅为协议保留枚举，当前在 decode 阶段抛错时直接 abort 该 Stream，不发送 REJECT。

## 4. Frame 路由规则（2D 阶段）

- **出站**：Packet 先经 `LsfPacketClassifier`（方向 × 协议状态 × Packet 类）得到 StreamType；`LsfStreamRouter` 取对应 `LsfStreamContext`，用该 Stream 的 outbound sequence 编 Frame v2；写入绑定到该 StreamType 的 QUIC Stream。未分类/状态不明确的 Packet 默认 S0 CONTROL，绝不凭大小猜。
- **入站**：QUIC Stream 的 StreamType 由绑定上下文给出；Frame decoder 校验 Frame header 与绑定一致；每条 Stream 独立检查 inbound sequence；通过 `LsfPacketDispatcher` 按原顺序交回 Minecraft 的 decoder/dispatcher（不重复调用原版 decode）。
- 同一 Stream 内 QUIC 保证可靠有序；**不同 Stream 之间没有全局顺序**。因此 Classifier 必须保守：具有操作语义、状态切换、Login/Configuration 控制或跨包依赖的包归 S0 CONTROL；只有明确不依赖其他流顺序的类别才分流到 S1–S4。
- `dependency` 字段在 2D 固定为 0；跨 Stream 依赖追踪属于后续阶段。
- 未分类、未知、Login/Configuration 期间的所有 Packet → S0 CONTROL（保守默认）；只有 1.21.1 已确认的 Play 包类才可分到其他 Stream。具体映射由 `LsfPacketClassifier` 与 `docs/research/packet-taxonomy.md` 固化；不能使用忽略方向/状态的全局 packet ID 表。

## 5. 关闭、异常、重建与未知输入

- **正常关闭**：Minecraft 会话结束时关闭五条 Stream 的输出并关闭 QUIC Connection；每个 `LsfStreamContext` 变 CLOSED，释放其排队状态。
- **独立 Stream 关闭**：只把目标 context 标 CLOSED/释放；其他 context 在 manager 层保持不变；上层 policy 按 §3.3 决定关闭整个会话。
- **异常**：stream error/reset/FIN 由 MultiStreamRelay 的 reader 捕获；正常收尾前任何单条远端流提前 EOF/FIN 都会关闭整个会话（本地上传先 EOF 才是 clean 路径）。设计上必须释放 buffer/线程并通知上层；本轮仅做了单元覆盖，未做故障注入与严格泄漏计量（见 §11 与 testing-phase2d §2）。未知/未绑定 Stream 的 Frame 永不进入 Minecraft dispatcher。
- **重建**：不允许在同一个活跃 QUIC Connection / Minecraft 会话内静默重建某条逻辑 Stream（丢包/重排风险）；QUIC 断开后客户端必须建立**新的** QUIC Connection、生成新 nonce、重新创建并初始化五条 Stream，并重新做完整的 Minecraft Login。旧 manager/context 必须关闭丢弃。
- **未知 Stream ID**：QUIC 数值 Stream ID 不是绑定；没有对应 group 绑定或未完成 HANDSHAKE 的 QUIC Stream 不路由到 Minecraft。新的未知 bidi Stream 的首帧不是合法 REQUEST 时，仅中止该 Stream；重复类型/超出五条返回 §3.4。
- **非法 StreamType**：Frame decoder 对未知枚举已拒绝；已知但未绑定/与绑定不一致的类型是协议错误，按 Stream 异常处理，不交给 PacketDispatcher。
- **重复初始化**：已绑定的 Stream 再次 HANDSHAKE，或同 group 重复 StreamType，分别作为协议错误/REJECT `ALREADY_BOUND`（见 §3.4），不改变已绑定 Stream。

## 6. 资源与上限

- 服务端默认保持 `max_bidirectional_streams=1`、`connection_buffer_bytes=4 MiB`（不放大 Phase 1/2C 的资源面）。仅当 `server.multi_stream=true` 时启动把 effective max streams 提高到至少 8（五条流 + 留一条测试拒绝余量），effective connection buffer 至少 `max(8 MiB, 5 × stream_buffer_bytes)` 且不超过 64 MiB；若配置的 per-stream buffer 超过 64 MiB/5，则 effective per-stream 夹紧到 64 MiB/5 并打 WARN。客户端不得在 2D 模式创建超过五条的 LSF 逻辑 Stream。
- 每条 Stream 保留自己的 sequence 与队列上限；沿用 `ProtocolLimits`（2C 的 `PACKET_TRANSPORT`：maxPacketSize=2,097,151、maxFrameSize=2,097,176）；总连接预算仍按连接计，不能把五条 Stream 当作五份独立带宽。
- 服务端 group 以传输层连接实例 + 显式 nonce 关联；不能只依赖猜测的 Stream 数值 ID 或创建顺序。

## 7. 与 Phase 2C 单流模式的关系

- ALPN `lsf-quic/2` 的 2C 单流路径完全保留：它只使用一条 Stream、无 StreamInit，Frame streamType 为 CONTROL、priority 0。
- 2D 多流使用 ALPN `lsf-quic/3`；它使用相同 Frame v2 codec，但额外定义 HANDSHAKE StreamInit 与每 Stream sequence。不会把 2C 连接误当 2D。
- 配置默认保持 2C/单流行为；是否启用多流将作为显式配置，在 Phase 2D 接入时加入（客户端/服务端必须一致）。

## 8. 必须在实现中验证的项

- 传输层能否给同一 QUIC Connection 的各 Stream 提供共同 group identity（Kwik `ApplicationProtocolConnection` 实例或 QuicConnection），以及创建五条 client bidi streams 的阻塞/credit 行为；见 `.research/kwik-multistream-api.md`。
- Packet 类别的真实 1.21.1/NeoForge/Youer 映射与 ID；见 `.research/packet-taxonomy.md`。
- 服务端在发送第五个 ACCEPT 前准备好 backend Minecraft connection 的时序；Login 首包不能丢/不能早于 READY。
- 五条 Stream 的并发读/写、独立异常/关闭与 backend/channel 清理；不能泄漏线程、socket 或 registry handoff。
- 若未实现 2D 的某条验收项，必须如实标注，不得把设计当实现。
## 9. 传输层实现约束（Kwik 0.12.5 核对结果）

- 每个 QUIC Connection 在握手完成时恰好创建一个 `ApplicationProtocolConnection` 实例；`QuicStream` 没有 connection getter，streamId 只在连接内唯一。因此 group 身份必须来自 `createConnection(protocol, QuicConnection)` 的闭包，由 `acceptPeerInitiatedStream(stream)` 把同一个 group 传给上层；不能把 streamId 当全局 key。
- Kwik 可能在更低编号流真正收到数据之前，按 streamId 升序回调 0/4/8/12/16 的 `acceptPeerInitiatedStream`。所以每个 group 要能保存「已接受但尚未收到 HANDSHAKE」的 stream；不能把回调顺序当 StreamInit 顺序，也不能把未初帧的 stream 当绑定完成。
- `createConnection` / `acceptPeerInitiatedStream` 在该连接独有的单线程回调 executor 上运行；回调只能做轻量校验/投递，不能阻塞（流读取/backend connect 必须在专用 executor 线程）。
- 客户端在已连接后串行 `connection.createStream(true)` 五次得到 0/4/8/12/16（标准 4 的倍数），但该顺序不是语义。`createStream` 在 outgoing credit 不足时无限期阻塞；credit 由服务端 transport 参数决定。
- **必须提高服务端并发流上限**：当前 `server.max_bidirectional_streams` 默认 1（同时设置 maxBidirectionalStreams/maxTotalBidirectionalStreams）。2D 至少 5；推荐默认 8（允许六条被应用层测试 TOO_MANY_STREAMS），测试配置也必须改。
- **必须调整连接级接收窗口**：当前默认 `stream_buffer_bytes=1 MiB` ×5 = 5,242,880 > `connection_buffer_bytes=4,194,304`；S4 积压会先耗尽共享连接额度，阻塞 S0。2D 默认将 connection buffer 提到至少 8 MiB（或降低 per-stream 缓冲），并保证每条流 reader 持续消费。
- 单条 stream 只能有一个 reader 和一个 writer；`OutputStream.write` 不能多线程并发调用。每条逻辑流的 QUIC I/O 需要自己的单线程串行写入者。`InputStream.read()` 无数据时无限阻塞且不响应 interrupt；流的取消要用 `abortReading`/`resetStream` 或连接关闭，不要依赖 interrupt。
- 关闭：`output.close()` 只发本方向 FIN；`resetStream` 只重置发送方向；`abortReading` 只终止读方向。不要重复 `abortReading`（Kwik 0.12.5 无幂等守卫）；group 关闭用 `AtomicBoolean` 保证每条流最多一次 abort/reset，最后 `connection.close()`。只有 connection.close()/对端关闭会中止所有流。
## 10. 首版 Packet Classifier allowlist（2D.3 已实现）

- 实现 `top.lsfstudio.quic.stream.LsfPacketClassifier`：纯 Java、按 `ProtocolState × Direction × actual runtime Packet class name` 查表，无 Minecraft 类依赖（便于无需游戏 classpath 的单测）；接线时由 `PacketEncoder` 的 `ProtocolInfo.id()`/`flow()` 映射状态/方向并传入 `packet.getClass()`。不得改成全局 packet-ID 表或按大小分类。
- **非 PLAY（HANDSHAKING / STATUS / LOGIN / CONFIGURATION）→ 全部 S0 CONTROL**；PLAY 下未列入 allowlist 的类（KeepAlive、CustomPayload、未列 vanilla、模组未知类）→ S0 CONTROL。
- PLAY SERVERBOUND → **S1 REALTIME**：`ServerboundMovePlayerPacket.Pos/PosRot/Rot/StatusOnly`、`ServerboundPlayerInputPacket`、`ServerboundAcceptTeleportationPacket`。
- PLAY SERVERBOUND → **S2 INTERACTION**：`ServerboundInteractPacket`、`ServerboundSwingPacket`、`ServerboundUseItemPacket`、`ServerboundUseItemOnPacket`、`ServerboundPlayerActionPacket`。
- PLAY CLIENTBOUND → **S1 REALTIME**：`ClientboundPlayerPositionPacket`（与 accept teleport 配对）。
- PLAY CLIENTBOUND → **S3 ENTITY**：`ClientboundAddEntityPacket`、`AddExperienceOrbPacket`、`AnimatePacket`、`DamageEventPacket`、`EntityEventPacket`、`HurtAnimationPacket`、`MoveEntityPacket.Pos/PosRot/Rot`、`RemoveEntitiesPacket`、`RemoveMobEffectPacket`、`RotateHeadPacket`、`SetEntityDataPacket`、`SetEntityLinkPacket`、`SetEntityMotionPacket`、`SetEquipmentPacket`、`SetPassengersPacket`、`TeleportEntityPacket`、`UpdateAttributesPacket`、`UpdateMobEffectPacket`（包名均为 net.minecraft.network.protocol.game）。
- PLAY CLIENTBOUND → **S4 BULK**：`ClientboundLevelChunkWithLightPacket`、`LightUpdatePacket`、`ChunksBiomesPacket`、`ForgetLevelChunkPacket`、`ChunkBatchStartPacket`、`ChunkBatchFinishedPacket`；PLAY SERVERBOUND → S4：`ServerboundChunkBatchReceivedPacket`。
- 首版不把 BlockUpdate/SectionBlocksUpdate/BlockEntityData 等独立放 S2/S3（与区块顺序耦合），仍走 S0；车辆/PlayerLookAt 等候选也留 S0。
- 已确认的跨流风险（需要集成时显式处理/实测）：bundle 必须整组同流（delimiter + children 全部强制 S0）；Login/Respawn/StartConfiguration 状态切换屏障；S4 chunk vs S3 entity spawn、S0 block update；S1 teleport vs S4 chunk；S0 与 S1–S4 间无全局顺序。未解决前不得声称“多流不会破坏游戏状态”。

## 11. 实现进度（review 修复后，2026-12-20 深夜）

- 核心：`StreamType` 默认 priority；`StreamInit` 25 字节 codec；`LsfStreamContext`/`LsfStreamManager`；`LsfPacketClassifier`；`LsfStreamRouter`；`FrameInputStream`/`FrameStreams`；`LsfOutboundRouting`。
- 传输：connection-aware `QuicServerTransport.ConnectionStreamHandler`（含 `onConnectionClosed`）、`LsfServerStreamGroup`、`QuicClientTransport.connectMultiStream` + `QuicMultiStreamSession`。
- Minecraft 集成：`TransportMode.QUIC_MULTISTREAM_V2` + `LsfConnectionContext.negotiatingMultiStream`；`PacketEncoderMixin` 在 encode HEAD 按真实 ProtocolInfo 状态/方向分类并写 hint；bundle delimiter+children 强制 S0；`LsfFrameInboundHandler`/`LsfFrameOutboundHandler` 的多流分支用 per-stream sequence + `LsfStreamRouter`；`LsfPacketPipeline.onPacketEncoderHead`；自定义 payload 首次按方向分类日志。
- 端到端：`QuicConnectionNegotiator.negotiateMultiStreamV2`；`QuicClientBridge` 多流预检（实现 `/3`→`/2`→TCP 选择路径，未专门实测回退）；`MultiStreamRelay`；`QuicServerService` 按 `QuicConnection` 维护 group，一组一个 backend/context/slot，断连/晚到流清理。
- 资源默认：`QuicConfig` 默认保持 `max_bidirectional_streams=1`、`connection_buffer_bytes=4 MiB`；仅 `server.multi_stream=true` 启动时把 effective 提高到至少 8 / 8 MiB（per-stream > 64 MiB/5 时夹紧并 WARN）；`multi_stream` 默认 false。
- 自动化：最终 clean build `2026-12-20 23:20 clean rebuild；gradlew clean build --no-build-cache 从已提交源码生成最终 JAR；test 任务首次因 Gradle in-progress-results-generic.bin 缺失异常，随后 gradlew test --rerun-tasks --no-build-cache 通过 90 tests，gradlew build 再跑 BUILD SUCCESSFUL`，**90 tests，0 failures/errors**；最终 JAR **9,679,056 bytes**，SHA-256 `856DB1C10BB3D5E699ED58F5C1722C8282218B02F38B79400DEFEE69E33ECAEA`。
- 已实机验证（均在 review 修复前的 feature 构建；clean rebuild 后未重复完整实机）：
  - offline dev client ↔ 隔离 Youer b85b26e0（online-mode=false）：ALPN `lsf-quic/3`、stream 0/4/8/12/16、group streams=5、Login/Configuration/Play、W 移动、`/help`（首轮）、`/summon armor_stand` + `/data get`、`/tp`、左键点击、断开；五条流均承载真实帧。
  - online PCL 正版账号 `LiSFeDCo_` ↔ 隔离 Youer b85b26e0（online-mode=true）：ALPN `/3` + 5 条流登录进服，两端 cipher skip 与 compression skip 均命中；CONFIGURATION 双向 CustomPayload 分类为 CONTROL 后进服成功；五条流均承载真实帧。
  - 2C `/2` 单流与 Phase1 `/1` 原始隧道在 multi-enabled 服务端上实机回归通过（均为 offline dev；2C 用上一版构建，Phase1 用 pre-clean final-build；Phase1 的 Gradle wrapper 因我们断开后强制停止 dev client 而以失败码结束）。
- 逐流事实：offline `CONTROL 24/755, REALTIME 167/7, INTERACTION 1/0, ENTITY 0/14, BULK 46/130`；online `CONTROL 35/977, REALTIME 613/3, INTERACTION 128/0, ENTITY 0/35, BULK 63/209`（client out/in，server 镜像）。**S2 只有 client→server，S3 只有 server→client；其余三条双向。**
- Review 修复（`8ea2d49` + `19a0fa3`）：README/证据审阅发现 overclaim，已按 `docs/testing-phase2d.md` §4 修正；代码 review 的 B1（含插入/断连竞态）、H1/H2/H3/H4、M1、M2、L1 均已处理，新增 bundle/relay/close 回调测试。最终复审 `.research/review-phase2d-rereview2.md` 结论：**代码层面可合并 main，无剩余 Blocker/High**；残余部分验证项与未做的故障注入/压力/性能见 `docs/testing-phase2d.md` §1–§2，**2D 合并不等于这些残余项已完成**。

## 12. 首次端到端实机验证（offline-mode，已通过）

- 环境：Youer 1.21.1-b85b26e0，127.0.0.1:25570，online-mode=false，仅 lsf_quic 0 插件；server.packet_aware=true、server.multi_stream=true；配置 max streams=1 / connection buffer=4 MiB，启动时提高到 effective 8 / 8 MiB（WARN 日志确认）。
- 客户端：普通 NeoForge 21.1.264 dev 客户端；client.packet_aware=true、client.multi_stream=true。Preflight：`ALPN lsf-quic/3; streams={CONTROL=0, REALTIME=4, INTERACTION=8, ENTITY=12, BULK=16}`；服务端：`multi-stream group 1 accepted ... streams=5`。
- 游戏动作：W 移动（F3 z 5007.608→5012.844）、`/summon armor_stand`、`/data get entity`、`/tp Dev 5035 -60 5035`、一次鼠标左键点击。`/help` 来自更早的第一轮 2D run。
- 帧计数（客户端 out/in 与 Youer out/in 完全镜像）：

| Stream | client out | client in | server out | server in |
|---|---:|---:|---:|---:|---:|
| CONTROL | 24 | 755 | 755 | 24 |
| REALTIME | 167 | 7 | 7 | 167 |
| INTERACTION | 1 | 0 | 0 | 1 |
| ENTITY | 0 | 14 | 14 | 0 |
| BULK | 46 | 130 | 130 | 46 |

- 结论：五条逻辑 Stream 都承载了真实 Minecraft 数据；S1 移动、S2 点击、S3 实体、S4 区块/光照、S0 Login/Configuration/Play 控制均符合分类。服务端 group 结束日志为 `closed`；客户端 helper 走了 `MultiStreamRelay` 的 failed=true 分支并记录 `relay error`（pump 当时不打印异常栈，原因未定位；2C 回归同样如此；不能宣称无害）。
- 2C 回归：client.multi_stream=false、packet_aware=true 时，同一服务端以 `ALPN lsf-quic/2 (stream 0)` 登录进服成功；服务端没有创建 multi-stream group。（上一版 9,675,205 JAR）
- 证据：`docs/evidence/multi-stream-youer-offline.log`；截图 `docs/evidence/multi-stream-*.png`；ignored 原始日志 `.research/logs/*-2d-*-success.log` / `*-2c-regression-2d.log`。

## 13. Online-mode 正版验收与 CustomPayload（有限证据）

- 环境：隔离 Youer b85b26e0，`127.0.0.1:25570`，`online-mode=true`（运行设置，不在日志文本中直接打印）、`prevent-proxy-connections=false`，仅 lsf_quic、0 插件；`server.packet_aware=true`、`server.multi_stream=true`，effective max streams=8 / connection buffer=8,388,608。
- 客户端：PCL 启动的普通 1.21.1 / NeoForge 21.1.264，账号 `LiSFeDCo_`（User Authenticator UUID `6a92ebb8-2813-4899-84b9-6e54289f9023`）；`client.packet_aware=true`、`client.multi_stream=true`。
- 客户端：`ALPN lsf-quic/3` preflight streams 0/4/8/12/16；`skipped Minecraft stream cipher setup via setEncryptionKey; Connection.encrypted=true`；`skipped vanilla compression setup (validate=false)`；`custom payload ServerboundCustomPayloadPacket classified as CONTROL (state=CONFIGURATION, flow=SERVERBOUND)`。
- 服务端：`multi-stream group 1 accepted ... streams=5`；`skipped Minecraft stream cipher setup via setupEncryption; Connection.encrypted=true`；`UUID of player LiSFeDCo_ is 6a92...`；`skipped vanilla compression setup (validate=true)`；`custom payload ClientboundCustomPayloadPacket classified as CONTROL (state=CONFIGURATION, flow=CLIENTBOUND)`；`LiSFeDCo_加入了游戏`。
- 五条流计数（客户端 out/in；server 为镜像）：CONTROL 35/977、REALTIME 613/3、INTERACTION 128/0、ENTITY 0/35、BULK 63/209；server 对应 out/in：977/35、3/613、0/128、35/0、209/63。S2 仅 client→server，S3 仅 server→client。
- Disconnect 后 server group 结束 `closed` 并记录 lost connection/退出了游戏；客户端 helper 记录 `relay error`（failed=true；原因未定位）。
- 证据：`docs/evidence/multi-stream-youer-online.log`、`docs/evidence/multi-stream-online-success.png`；原始日志在 ignored `.research/logs/`。账号邮箱未写入仓库。
- **自定义 Payload 仅部分验证**：只有 CONFIGURATION 阶段两方向的分类日志；没有自定义 mod channel、PLAY 阶段 CustomPayload、内容或大包往返断言。仍无 WDRR/依赖屏障/状态合并。

## 14. Independent review 的修复摘要（2026-12-20 深夜）

- Review 基线 `609b7e9`：`.research/review-phase2d.md` 结论为“需修复，不可合并”。修复提交 `8ea2d49`、`19a0fa3`；第一次复审 `.research/review-phase2d-rereview.md` 仍要求修复 B1 窄竞态与 H4 对端正常关闭；第二次复审 `.research/review-phase2d-rereview2.md` 结论为 **代码可合并，无剩余 Blocker/High**。
- 已修复：READY 前断连 group/slot 泄漏 + 晚到流重建（B1）；REJECT 后立即 reset 致 REJECT 丢失（H1，改 graceful FIN）；ACCEPT 写失败后 group 卡死（H2，关 group）；READY 后单流提前 EOF 被忽略（H3，协调五流 FIN 在 500ms grace 内 clean；单流/部分 FIN 超时失败）；多流 per-stream buffer > 64 MiB/5 预算不变量（M1）；默认资源放大到 /1、/2（M2，默认恢复 1/4 MiB，仅 multi effective 提高）；预留控制帧不一致（L1，明确拒绝）。
- 新增/调整测试：`LsfOutboundRoutingTest`（bundle 开闭与子包强制 S0）、`MultiStreamRelayTest`（单流 EOF、五流 EOF、本地先 EOF 的 clean 路径）、connection-close 回调断言、延迟读 REJECT、修正 wrongType 测试命名。
- 文档/证据审阅同时纠正：五条流“双向”的误表述、测试计数 85、bundle 测试、relay error 归因、Phase1 Gradle exit、旧 JAR/commit 时间线、2D fallback 未测、CustomPayload 仅部分验证。
- 仍未做（不得声称已完成）：真实 reset/故障注入与泄漏计量、ACCEPT 写失败注入单测、多玩家/高负载/长时/性能、重连重建、2D→2C/TCP fallback、带插件 Youer。