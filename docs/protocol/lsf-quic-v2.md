# LSF QUIC Frame 协议 v2（1.0 协议冻结基线）

> 状态：**Phase 6B 冻结候选（pre-release）**。本文对应当前 main a03606b 加上 Phase 6B 文档/测试提交的实际实现，目标是冻结 1.0 的 Frame v2 线格式与兼容行为；**不代表 1.0.0 已发布**（gradle.properties 的 mod_version 当前仍为 0.1.0-alpha.1）。
>
> 相关文档：[能力协商与兼容策略](capability-negotiation.md)、[版本治理](../development/versioning.md)、[StreamInit/多流路由细节](stream-routing.md)、[调度/依赖/合并细节](scheduling-and-ordering.md)、[变更记录](../../CHANGELOG.md)。
>
> 标记约定：**已实现** = 当前生产代码路径存在；**已自动测试** = 有 JUnit 覆盖；**未实现/未验证** = 不构成 1.0 支持声明。Phase 6B 只改文档与测试，**没有改生产代码或线格式**（相对 a03606b）。

## 1. 分层与标识（先读）

LSF QUIC 1.0 有几种互相独立、不能互相推导的标识：

| 层 | 标识 | 当前冻结值 | 代码位置 | 说明 |
|---|---|---|---|---|
| 传输选择 | ALPN | `lsf-quic/1`、`lsf-quic/2`、`lsf-quic/3` | `QuicProtocol.ALPN*` | 精确 token；代际能力选择，不是数字协商 |
| Frame 协议 | FrameVersion | `2` | `ProtocolVersion.CURRENT`（MIN/MAX 都是 2） | 每个 Frame 的第 3 字节；不是 ALPN 后缀数字 |
| StreamInit | InitVersion | `1` | `StreamInit.SUPPORTED_VERSION`（`QuicProtocol.STREAM_INIT_VERSION` 也是 1） | 仅 ALPN `lsf-quic/3` 的 HANDSHAKE payload 内 |
| StreamInit | 嵌入的 FrameVersion | `2` | 固定检查 `ProtocolVersion.CURRENT` | 与 Frame 头版本必须一致 |
| 依赖编码 | Dependency 打包布局 | 29 位目标序号 + 3 位 StreamType | `LsfFrameRef` | Phase 3.7 起使用的非零值语义；不是独立版本号 |
| Minecraft | 游戏版本 | 1.21.1 | `gradle.properties` / `neoforge.mods.toml` | 不在 LSF 线上传输 |
| NeoForge | 加载器 | 21.1.264 | 同上 | 不在 LSF 线上传输 |
| 模组 | Mod Version | 0.1.0-alpha.1 | `gradle.properties`、`neoforge.mods.toml` | **不在线上传输**；升级 Mod 不改变协议版本 |
| 依赖库 | Kwik | 0.12.5 | `build.gradle` | 打包依赖；不算协议版本 |

关键事实：

- **不要把 ALPN 的 `/2`、`/3` 与 Frame v2 混淆**：ALPN `lsf-quic/2`（Packet-aware 单流）和 `lsf-quic/3`（五逻辑流）使用**同一个** Frame v2。
- 线上没有 Mod 版本、NeoForge 版本、Youer 版本或“Server Implementation Version”的握手字段。兼容性只由 ALPN token、FrameVersion、StreamInit InitVersion/FrameVersion 以及帧内枚举决定，不由 Mod 版本号比较决定。
- `lsf-quic/1` 是 Phase 1 原始 TCP 字节流隧道：它不承载 Frame v2，也没有 StreamInit。把 /1 说成“Frame v1”是不准确的。

## 2. Frame v2 线格式（冻结）

所有多字节整数都是**大端无符号**。VarInt 是 Minecraft 风格无符号 LEB128：1–5 字节，低位组在前，最高位表示还有后续，**必须最短编码**（例如 `80 00` 非法）。Frame 由头部（固定 15 字节 + 两个 VarInt）和 payload 组成，**Frame 之间没有额外长度前缀**；Frame 的 PayloadLength 给出边界。

| 偏移 | 大小 | 字段 | 类型 | 冻结值 / 约束 |
|---:|---:|---|---|---|
| 0 | 2 | Magic | bytes | `4C 53`（ASCII `LS`） |
| 2 | 1 | Version | uint8 | 必须为 `2`；其他值立即 `UNSUPPORTED_VERSION` |
| 3 | 1 | FrameType | uint8 | 1=MINECRAFT_PACKET，2=HANDSHAKE，3=PING，4=PONG，5=GO_AWAY |
| 4 | 1 | Flags | uint8 | **必须为 0（0x00）**；所有位保留，没有任何可选位 |
| 5 | 1 | StreamType | uint8 | 0=CONTROL，1=REALTIME，2=INTERACTION，3=ENTITY，4=BULK |
| 6 | 1 | Priority | uint8 | 0..3；0 最高、3 最低 |
| 7 | 4 | Sequence | uint32 | 每条逻辑流、每个方向独立；有效值 1..0xFFFFFFFF，**0 永久保留且非法** |
| 11 | 4 | Dependency | uint32 | 0=无依赖；非零值按 §5 的 29+3 位打包解释 |
| 15 | var | PacketId | VarInt | 非负 int（≤ Integer.MAX_VALUE）；控制帧固定 0；语义见 §2.2 |
| 15+var | var | PayloadLength | VarInt | payload 字节数（不含头部）；受 maxPacketSize 与 maxFrameSize 约束 |
| … | PayloadLength | Payload | bytes | MINECRAFT_PACKET：编码后的 Minecraft 包；HANDSHAKE：StreamInit；其他见 §3 |

固定头 `FrameCodec.FIXED_HEADER_SIZE = 15` 字节；每个 VarInt 最多 5 字节，所以最大头 `FrameCodec.MAX_HEADER_BYTES = 25` 字节。合法值且未超限时总帧长最大 = `maxFrameSize`。

最小示例（`MINECRAFT_PACKET`，REALTIME，priority=0，seq=0x01020304，dependency=0，packetId=42，payload=`AA BB`）：

```text
4C 53 02 01 00 01 00 01 02 03 04 00 00 00 00 2A 02 AA BB
```

该示例只展示字节布局；payload 并不以 packetId=42 的 VarInt 开头，不是可交给 Minecraft 的真实包（真实路径会由 adapter 以 `INVALID_PACKET_ID` 拒绝）。

### 2.1 未知值与扩展位

1.0 **没有**可选标志位、TLV 扩展、未知字段跳过或“保留供将来忽略”的位：

| 输入 | 处理（已自动测试） |
|---|---|
| 版本 ≠ 2 | `UNSUPPORTED_VERSION`；不尝试 v1/v3 或猜测 |
| FrameType ∉ 1..5 | `UNSUPPORTED_FRAME_TYPE` |
| Flags ≠ 0（任何一位） | `UNSUPPORTED_FLAGS`；不存在“可忽略的未知可选位” |
| StreamType ∉ 0..4 | `UNSUPPORTED_STREAM_TYPE` |
| Priority > 3 | `INVALID_PRIORITY` |
| Sequence = 0 | `INVALID_SEQUENCE` |
| VarInt 非最短编码 | `VARINT_MALFORMED` |
| VarInt 超 5 字节 / 第 5 字节高 4 位非零 | `VARINT_OVERFLOW` |
| PacketId > Integer.MAX_VALUE | `INVALID_PACKET_ID` |
| 声明 PayloadLength > maxPacketSize | `PAYLOAD_TOO_LARGE` |
| 头部 + 声明 payload > maxFrameSize | `FRAME_TOO_LARGE` |

任何一项都是**协议错误**：`FrameDecoder` 抛 `FrameFormatException`；流式调用方（`FrameInputStream`/Netty adapter/relay）必须失败并关闭该流或会话，**不能跳过坏字节继续猜测**。当前实现里没有“未知可选能力按规范忽略”的线上通道；如果未来需要可选能力，必须新增 ALPN token 或 Frame/StreamInit 版本（见 [capability-negotiation.md](capability-negotiation.md)），**不得**复用保留的 Flags 位或偷偷改变既有字段语义。

### 2.2 字段语义与运行期约束

- **MINECRAFT_PACKET payload**：是 Minecraft codec 编码的完整包字节，**不含**外层长度前缀；它以该包的 packet-id VarInt 开头。发送端从同一个编码缓冲区解析出 packetId 写进帧头；接收端在 `/2`、`/3` 数据路径都会检查 payload 非空、packet-id VarInt 可解析且与帧头 `packetId` 一致，否则以 `INVALID_PACKET_ID` 拒绝。
- **FrameType 运行期约束**：
  - `/2`（ALPN `lsf-quic/2`，单流）实际上只接受 `MINECRAFT_PACKET`、`StreamType=CONTROL`、`priority=0`；其他值在 `LsfFrameInboundHandler` 被拒（错误码见 §7）。`/2` 没有 StreamInit，也不使用 HANDSHAKE。
  - `/3`（ALPN `lsf-quic/3`，五流）在每条流完成 StreamInit 后只接受 `MINECRAFT_PACKET`；`streamType` 必须与该 QUIC 流绑定的 StreamType 一致，`priority` 必须等于该 StreamType 的默认 priority（CONTROL=0、REALTIME=0、INTERACTION=1、ENTITY=2、BULK=3），否则 router 拒绝。`HANDSHAKE` 只能作为每条流第一帧的 StreamInit；重复出现按协议错误处理。
  - `PING` / `PONG` / `GO_AWAY`：**codec 可往返，但运行期数据路径未实现并直接拒绝**（`/2` 与 `/3` 都不接受）。它们的 payload 语义没有定义；`GO_AWAY` 的注释只是设计意图，不可发送。不要把它们当 KeepAlive 或关闭握手。
- **Priority**：Frame 头里是 0..3；1.0 实际只允许固定默认值（见上）。WDRR 权重是本地调度策略，不在线上；改权重不改 Frame 格式。
- **StreamType**：是逻辑通道，不等同于 QUIC 数值 stream id。`/3` 的绑定只来自 StreamInit（§6）；`/2` 固定 CONTROL。
- **Dependency**：见 §5。

### 2.3 上限与 profile

`ProtocolLimits` 有两组常量；**限制不在线上协商**，由两端各自配置/常量决定：

| Profile | maxPacketSize | maxFrameSize | maxPendingFrames | maxConnectionQueuedBytes | maxStreamQueuedBytes | maxDependencyWaitMs |
|---|---:|---:|---:|---:|---:|---:|
| `ProtocolLimits.DEFAULT`（codec 默认/单测起点） | 1,048,576 | 1,048,576 | 4,096 | 16,777,216 | 4,194,304 | 250 |
| `ProtocolLimits.PACKET_TRANSPORT`（**/2、/3 生产路径使用**） | 2,097,151（`(1<<21)-1`） | 2,097,176（= maxPacketSize + 25） | 4,096 | 16,777,216 | 4,194,304 | 250 |

- 生产路径（`QuicConnectionNegotiator` 的 `/2`、`/3` 入口及 `QuicServerService`）传的都是 `PACKET_TRANSPORT`；它覆盖 Minecraft VarInt21 包长上限，因为 Packet-aware 模式跳过原版压缩。
- 编码超限抛 `PAYLOAD_TOO_LARGE` / `FRAME_TOO_LARGE`（不截断）；解码在看到头部里声明的超限长度时立即拒绝，不等 payload 到齐（`FrameDecoder` 最多缓冲 `maxFrameSize + 25` 字节）。
- 两个端点的 `ProtocolLimits` 不一致时没有协商；接收端用自己的限制判断，超限即协议错误。因此**改变生产 profile 的数值是线格式兼容性变更**，必须按 [versioning.md](../development/versioning.md) 处理。
- 后四项（队列、pending、依赖等待）在纯核心/relay 中的实际用法见 §5；`maxDependencyWaitMs=250` 并不是 relay 线上实际使用的等待（见 §5.3）。

## 3. FrameType 支持矩阵

| ID | 名称 | codec | `/2` 生产数据路径 | `/3` 生产数据路径 | payload |
|---:|---|---|---|---|---|
| 1 | MINECRAFT_PACKET | 支持 | 唯一接受的数据帧 | 初始化后唯一接受的数据帧 | Minecraft 编码包（含 packetId VarInt） |
| 2 | HANDSHAKE | 支持 | 拒绝（`UNSUPPORTED_FRAME_TYPE`） | 仅每条流首帧、seq=1 的 StreamInit（§6） | 25 字节 StreamInit |
| 3 | PING | 可往返 | 拒绝 | 拒绝 | 未定义；未实现 |
| 4 | PONG | 可往返 | 拒绝 | 拒绝 | 未定义；未实现 |
| 5 | GO_AWAY | 可往返 | 拒绝 | 拒绝 | 未定义；未实现 |

注：`FrameType.HANDSHAKE` 的旧 Javadoc 仍写着 “Capability negotiation”；**实际实现中它只承载 StreamInit v1**（仅 `/3`）。1.0 没有通用的 HANDSHAKE 能力列表/版本列表协议。`FrameType.values()` 与 wire id 的完整映射被 `ProtocolFreezeContractTest` 锁定。

## 4. Sequence、顺序与回绕（冻结）

- Sequence 是 uint32，合法范围 **1..0xFFFFFFFF**；0 永不出现（保留给“无依赖/无序号”的语义，但 Sequence 为 0 直接拒绝）。
- **每条逻辑流、每个方向独立**计数：
  - `/2` 只有一条逻辑流（CONTROL）：客户端→服务端和服务端→客户端各自从 1 开始，第一条数据帧 seq=1。
  - `/3` 每条 StreamType 在每个方向独立从 1 开始；**StreamInit HANDSHAKE 占 seq=1**，第一条 `MINECRAFT_PACKET` 的 seq=2。请求与接受各用自己方向的计数器。
- 接收端严格期望“下一个”值（不跳号、不容忍重复、不容忍乱序/回放）。QUIC 在单条流内已保证可靠有序；发现不等即协议错误并关闭/失败会话，不跳过该帧继续。
- **回绕**：`0xFFFFFFFF → 1`，跳过 0。`LsfConnectionContext`（/2）与 `LsfStreamContext` / `LsfSequenceTracker`（/3）都按此规则。回绕不是重置，也不会重新使用 0。
- **回绕后的 Dependency 限制**：Dependency 只编码 29 位目标序号（§5），无法区分旧的已交付帧与回绕后同序号的新帧。接收端 ordering 在已交付水位达到 `0xFFFFFFFF` 后对任何非零 dependency 直接 fail-closed（抛出 ordering 错误，要求重连/reset）；发送端在 hot 链前驱序号 > `0x1FFFFFFF` 时无法编码也 fail-closed。不能把回绕后的序号误当已满足依赖。
- **重建/重连**：不允许在同一活跃 QUIC Connection 内静默重建逻辑流、重置计数器或续用旧 nonce。连接断开后必须建立**新 QUIC Connection**、新 ConnectionNonce、重新 StreamInit 五流，并重新走完整 Minecraft Login；旧的 manager/context 丢弃。单条逻辑流关闭不会自动关其它流，但 Minecraft policy 在 READY 后遇到必要流异常会关闭整个会话（见 stream-routing.md）。

## 5. Dependency 字段（Phase 3.7 冻结编码；未实现项也明确列出）

### 5.1 编码

- `0` = 无依赖（`Frame.DEPENDENCY_NONE`）。
- 非零 uint32 的冻结布局（`LsfFrameRef`）：
  - **bits 31..29** = 目标 StreamType 的 **wireId**（0..4；与当前枚举 ordinal 相同，但以 wireId 为准）。
  - **bits 28..0** = 目标帧在**同一方向**的 per-stream sequence（1..0x1FFFFFFF）。
  - 例：依赖 S1 REALTIME 的 seq=7 → `(1 << 29) | 7 = 0x20000007`；S4 BULK seq=1 → `0x80000001`。
- 非法：StreamType 位为 5..7；目标 sequence 为 0；编码 > uint32；自依赖/循环；同流目标 sequence ≥ 本帧 sequence。`LsfFrameRef.dependencyId()` 对 > 0x1FFFFFFF 的序号直接抛错（不截断）。
- 这是 **1.0 唯一**的非零 Dependency 解释；其他解释无效。Codec 只检查它是 uint32，语义校验在 router/ordering。

### 5.2 实际发送与接收（不要夸大）

- **`/2` 单流**：发送端写 `dependency=0`。接收 adapter 不解释 dependency；codec 允许任意 uint32。非零值在 `/2` 不具语义，**不得依赖**。
- **`/3` 发送端**：只有 hot 流（CONTROL/REALTIME/INTERACTION）由 `LsfStreamRouter.newOutboundPacketFrame` 写入依赖——目标是“上一次已分配的 hot 帧”，仅在跨流时写入；同流前驱跳过（同流顺序由序号保证）。ENTITY/BULK 不写依赖（0）。这恢复了 S0/S1/S2 的原始发送先后关系，**不包含** S3/S4 与 hot 流之间、epoch、chunk 或完整游戏状态因果关系。
- **`/3` 接收端**：`LsfStreamRouter.validateInboundData` 校验非零 dependency 能解码、且同流目标严格早于本帧；`MultiStreamRelay` 把解码帧交给共享的 `LsfPacketOrderingManager`（带依赖跟踪与超时），按“每条流保序 + 依赖满足”交付给本地 Minecraft socket。任何 ordering 错误（非法依赖、重复/缺号序号、循环、pending 上限、超时、回绕歧义）都抛 `OrderingException` → 失败并关闭会话；**不静默丢弃等待帧**。
- 仅允许每条流队首登记依赖；队首等待时其后的同流帧也排队，避免后帧绕过队首。已交付历史的权威判断是每流 delivered 水位，不是有限的 tracker delivered history。

### 5.3 超时、上限与失败（实际值）

| 参数 | 纯核心默认（`ProtocolLimits.DEFAULT` / `PACKET_TRANSPORT` 构造） | 生产 relay（`MultiStreamRelay`） |
|---|---|---|
| 依赖等待超时 | `maxDependencyWaitMs = 250 ms` | `max(5 s, writerStallTimeout + 5 s)`；默认 `writerStallTimeout=30 s` ⇒ **35 s**；watchdog 每 25 ms 检查 |
| pending 帧上限 | `maxPendingFrames = 4096` | 4096（来自 `PACKET_TRANSPORT`） |
| 已交付历史上限 | `maxPendingFrames`（有界缓存，仅 tracker 内部） | 4096；manager 的 delivered 水位是权威 |

- 超时到期：`LsfPacketOrderingManager.checkTimeouts` 抛 `OrderingException("Dependency wait exceeded ...")` → relay 失败，记录 relay 错误并关闭相关 QUIC 会话；不继续游戏会话。
- 依赖目标尚未到达可以等待（in-flight）；目标在交付历史/水位内则立即满足；级联依赖在同一轮释放。
- `MultiStreamRelay` 默认 writer stall 30 s 不能通过 QuicConfig 调整（无配置项）；以上是当前代码值，不是建议调优值。
- 未实现：S3/S4 与 hot 流间、epoch/chunk 依赖、多先决；这些不要写成已支持。未验证：高负载/多玩家/长时/性能下的依赖行为（既有 smoke 只在隔离测试服做有限验证，见 docs/testing-phase3-final.md）。

## 6. StreamInit v1 与五条逻辑流（仅 ALPN lsf-quic/3）

`/3` 在 Minecraft Login 之前，为每条逻辑流在其 QUIC 流的**首帧**交换一个 HANDSHAKE Frame，payload 固定 25 字节：

| 偏移 | 大小 | 字段 | 冻结规则 |
|---:|---:|---|---|
| 0 | 4 | Magic | ASCII `LSIN`（`4C 53 49 4E`） |
| 4 | 1 | InitVersion | 必须为 `1`；其他值 decode 抛 `IllegalArgumentException` |
| 5 | 1 | MessageType | 1=REQUEST（客户端→服务端），2=ACCEPT（服务端→客户端），3=REJECT（服务端→客户端） |
| 6 | 1 | FrameVersion | 必须为 `2`（当前 Frame 版本） |
| 7 | 1 | StreamType | 0..4，必须与所在 Frame 的 `streamType` 一致 |
| 8 | 16 | ConnectionNonce | 客户端为本次 QUIC Connection 随机生成的 16 字节；同 Connection 的五条流必须相同 |
| 24 | 1 | Status | REQUEST/ACCEPT 必须为 0（OK）；REJECT 必须为非 0 状态码（§6.2） |

HANDSHAKE 帧约束：`flags=0`、`dependency=0`、`packetId=0`、`priority=StreamType.defaultPriority()`、`streamType=StreamInit.streamType()`、`sequence=1`（该方向）；`StreamInit.decodeFromFrame` 逐项校验。payload 必须恰好 25 字节；多/少字节、坏 magic、未知枚举都拒绝（不会忽略未知扩展字节）。

### 6.1 流程与不变量

1. 客户端 QUIC 握手（ALPN `lsf-quic/3`）后创建 5 条 client-initiated bidirectional Stream（惯例顺序 S0→S4，仅诊断用途；**绑定绝不依赖 QUIC stream id 或创建顺序**）。
2. 每条流发送 HANDSHAKE REQUEST，等待同流 HANDSHAKE ACCEPT；收到 ACCEPT 前不得发 `MINECRAFT_PACKET`。客户端只在五条都 ACCEPT 后进入 READY 并开始 Minecraft Login。
3. 服务端每条新流第一帧必须是合法 StreamInit REQUEST；第一个 REQUEST 的 nonce 定义该 Connection 的 group nonce；后续 nonce 必须相同；同一 Connection 只允许一组五流、每个 StreamType 只绑定一次。
4. 五条全部绑定后才 READY；服务端 READY 后准备后端 Minecraft Connection 再让 Login 继续（时序细节见 stream-routing.md §3）。
5. READY 后重复 HANDSHAKE 或 streamType/priority 不一致均按协议错误；不在同 Connection 静默重建。

StreamInit/manager 的生产实现：`LsfStreamManager`、`LsfStreamContext`、`LsfServerStreamGroup`、`QuicClientTransport.connectMultiStream`、`QuicMultiStreamSession`。

### 6.2 REJECT 状态码（wire 值冻结）

| Status | 名称 | 当前服务器是否实际发出 | 含义/处理 |
|---:|---|---|---|
| 0 | OK | REQUEST/ACCEPT 用 | 成功 |
| 1 | UNSUPPORTED_INIT_VERSION | **否**（保留；decode 先抛错→直接 abort 该流） | 只拒该流，不绑定 |
| 2 | UNSUPPORTED_FRAME_VERSION | **否**（同 1） | 只拒该流，不绑定 |
| 3 | UNSUPPORTED_STREAM_TYPE | **否**（同 1） | 只拒该流，不绑定 |
| 4 | ALREADY_BOUND | 是 | 同 group 中该 StreamType 已绑定；拒新流，旧流不受影响 |
| 5 | TOO_MANY_STREAMS | **否**（保留；超过 QUIC 流上限由传输层拒，未知类型 decode 先拒） | 保留 |
| 6 | NONCE_MISMATCH | 是 | REQUEST nonce 与该 Connection 已建立 group 不同；拒该流 |
| 7 | INVALID_STATE | 是 | group 已 READY 或 CLOSED，不再接受新流 |
| 8 | INTERNAL_ERROR | **否**（保留；当前代码路径没有生成点） | 保留 |

- 结构化 REJECT 通过 HANDSHAKE（MessageType=3、同 StreamType/nonce、服务端 seq=1、status=码）发送，然后对**该流**发送方向 FIN、再 abort 读取方向（不立即 reset 发送方向，避免丢掉未读的 REJECT）。**当前解码/校验失败**（bad magic、长度错、未知 type/status、版本不支持、seq 错、priority 错等）时服务器不回显正常响应：`StreamInit.decodeFromFrame` 抛 `IllegalArgumentException`，`LsfServerStreamGroup.acceptStream` 直接 `abortStream`（QUIC stream error 0x51），该流不绑定，group 其它流不受影响、不进入 READY。客户端收到 REJECT 会在 `connectMultiStream` 里变成可回退的 `QuicUnavailableException(PROTOCOL_INCOMPATIBLE)`（见 capability-negotiation.md）。
- 一个实现限制：`UNSUPPORTED_INIT_VERSION` / `UNSUPPORTED_FRAME_VERSION` 等声明了但当前服务器不会以 REJECT 返回（未来若需要必须同时更新实现、测试与文档）。

## 7. 错误码、failure kind 与失败传播

### 7.1 `FrameFormatException.ErrorCode`（稳定字符串枚举，自动测试锁定）

| ErrorCode | 触发（当前实现） |
|---|---|
| `BAD_MAGIC` | 字节 0/1 不是 `L`/`S`（流式解码拿到坏字节立即失败） |
| `UNSUPPORTED_VERSION` | 第 3 字节 ≠ 2（拿到该字节即失败；不等待完整帧） |
| `UNSUPPORTED_FRAME_TYPE` | FrameType ∉ 1..5；或运行期 adapter/router 看到不允许的帧类型（如 /2 的 HANDSHAKE） |
| `UNSUPPORTED_FLAGS` | flags ≠ 0 |
| `UNSUPPORTED_STREAM_TYPE` | StreamType ∉ 0..4；或 `/3` 的 `LsfFrameInboundHandler` 把 `streamRouter.validateInboundData` 的 RuntimeException（绑定流类型不符、priority 不符、非法 dependency 编码、重复 HANDSHAKE 等）统一包装为这个码 |
| `INVALID_PRIORITY` | priority > 3；或 `/2` 运行期 priority≠0。`/3` 的 priority 不符经 adapter 包装会表现为 `UNSUPPORTED_STREAM_TYPE` |
| `INVALID_SEQUENCE` | 帧头 sequence = 0；或 adapter 的入站序号校验不匹配也复用此码；`FrameCodec.writeUInt32` 对越界 uint32 也抛此码 |
| `INVALID_DEPENDENCY` | 枚举存在，`Frame` 构造器拒绝 dependency<0 或 >uint32；**线上 uint32 永远在范围内，decoder 这一分支实际不可达**。语义非法依赖由 router/ordering 拒绝 |
| `INVALID_PACKET_ID` | 帧头 packetId VarInt > Integer.MAX_VALUE；或 /2、/3 adapter 发现 payload 为空 / packetId 与 payload 首个 VarInt 不一致 |
| `VARINT_MALFORMED` | 非最短 VarInt（如 `80 00`） |
| `VARINT_OVERFLOW` | VarInt 超 5 字节或第 5 字节高位非法 |
| `FRAME_TOO_LARGE` | 声明总长或编码结果 > maxFrameSize；或缓冲达上限仍无完整帧 |
| `PAYLOAD_TOO_LARGE` | 声明或实际 payload > maxPacketSize |
| `TRUNCATED_FRAME` | `FrameCodec.decode(byte[])` 输入不足一个完整 Frame（流式 `FrameDecoder.feed` 返回未完成状态而非此码） |
| `TRAILING_DATA` | `FrameCodec.decode(byte[])` 输入多于恰好一个完整 Frame |

`FrameCodec.decode(byte[])` 只接受恰好一个完整 Frame；流式请用 `FrameDecoder`。任何上述协议错误都是**失败信号**，不是可跳过的噪声。

### 7.2 QUIC 应用错误码（当前实现值）

| 值 | 名称/常量 | 用途（当前代码） |
|---:|---|---|
| 0x50 (80) | `RELAY_ERROR`（各 relay 调用点常量） | 会话 relay 失败、group 清理/服务停止、executor 拒绝等连接/组关闭 |
| 0x51 (81) | `PROTOCOL_ERROR` / `LsfServerStreamGroup.PROTOCOL_ERROR`（也等于 `QuicServerTransport.APPLICATION_ERROR_INVALID_STREAM_DIRECTION`） | 畸形 StreamInit/非法流方向的 stream abort、ACCEPT 写失败关组、relay abort |
| 0 | 正常关闭 | `close()` 无参/正常路径 |

这些是 QUIC CONNECTION_CLOSE/STREAM reset 上的应用错误码，不是 Frame 头字段；0x51 被多个用途复用，不要拿它做细粒度原因判定。诊断日志/快照里的失败标签（如 `RELAY_ERROR`）是字符串，不是线上协议。

### 7.3 传输失败种类（`TransportFailureKind`）与 fallback 权限

`QuicTransportException` 的 **Category 决定** `fallbackAllowed()`：只有 `UNAVAILABLE` 返回 true；`SECURITY` 永远 false。`failureKind()` 不覆盖 category。

| failureKind | 通常归属 Category | fallbackAllowed | 产生/说明 |
|---|---|---:|---|
| `NETWORK_UNAVAILABLE` | UNAVAILABLE | true | DNS/socket 等普通不可用；未分类默认 |
| `QUIC_TIMEOUT` | UNAVAILABLE | true | 握手超时；多流 StreamInit 超时 |
| `NO_QUIC_LISTENER` | UNAVAILABLE | true | 无监听/connection refused |
| `TLS_HANDSHAKE_FAILED` | UNAVAILABLE | true | 非 pin/证书告警的普通 TLS 握手失败（若被认定为 pin/证书错误则变成 SECURITY） |
| `ALPN_MISMATCH` | UNAVAILABLE | true | 按异常文本 best-effort 归类；**实测 Windows/agent15 上未提供 ALPN 也可能表现为 QUIC_TIMEOUT 或 NO_QUIC_LISTENER**，不要依赖精确 kind 做策略 |
| `PROTOCOL_INCOMPATIBLE` | UNAVAILABLE | **true** | `connectMultiStream` 的 StreamInit 失败/REJECT 等 ExecutionException 包装；属于可回退到 /2 或 TCP 层 |
| `REMOTE_CLOSED` | UNAVAILABLE | true | 对端关闭类文本 |
| `CERTIFICATE_INVALID` | SECURITY | false | 非 PIN_MISMATCH 的证书错误（过期、未生效、无效、主机名等由 `QuicSecurityException` 映射） |
| `PIN_MISMATCH` | SECURITY | false | `PIN_MISMATCH`、`PIN_SCOPE_MISMATCH`、`PREVIOUS_PIN_EXPIRED` 统一映射 |
| `UNKNOWN` | 取决于异常类别 | 取决于类别 | 默认 kind |

`QuicSecurityException.reason()` 的冻结值：`PIN_SCOPE_MISMATCH`、`NO_SERVER_CERTIFICATE`、`PIN_MISMATCH`、`PREVIOUS_PIN_EXPIRED`、`CERTIFICATE_NOT_YET_VALID`、`CERTIFICATE_EXPIRED`、`CERTIFICATE_INVALID`、`HOSTNAME_MISMATCH`；前三者与 `PREVIOUS_PIN_EXPIRED` 映射到 failureKind `PIN_MISMATCH`，其余映射到 `CERTIFICATE_INVALID`（见上表与 QuicSecurityException）。`HOSTNAME_MISMATCH` 仍是 SECURITY（当前 pin 模式关闭 DNS/CN 匹配，此值用于证书告警分类）。

## 8. Pin current/previous 轮换与 fallback 规则（1.0 冻结策略）

### 8.1 Pin

- 身份 = 服务端叶子证书 **DER 的 SHA-256**（64 hex），**不是** CA/PKI 链、不是 hostname。TLS 1.3；pin 模式关闭 DNS/CN 匹配但仍校验 X.509 有效期/生效期；不提供 insecure/TOFU 开关。
- 每个逻辑端点 `host:port` 恰好 **1 个 current Pin + 至多 1 个 previous Pin**：
  - `host:port=HEX` → current（无轮换期限；仍受证书自身 X.509 有效期约束）。
  - `host:port=HEX;previous_until=<带 Z/offset 的 ISO-8601>` → previous，仅在 `now < previous_until`（严格早于）时接受；`now >= previous_until` 时即使证书未过期也拒绝。
  - current 优先匹配；同一指纹同时为 current/previous 在 policy 工厂被拒绝。previous 必须带到期时间、没有默认永久宽限。
- 未知指纹 → `PIN_MISMATCH`；只命中过期 previous → `PREVIOUS_PIN_EXPIRED`（failureKind 仍是 PIN_MISMATCH、SECURITY、不 fallback）；策略 pin 不匹配逻辑端点 → `PIN_SCOPE_MISMATCH`；证书过期/未生效 → `CERTIFICATE_EXPIRED` / `CERTIFICATE_NOT_YET_VALID`。以上全部 SECURITY，**绝不能 TCP fallback**。
- 没有线上 Pin 学习/更新：策略不可变；不信任未认证连接提供的指纹；更新只能带外修改本地 `client.trusted_server_pins`。端点有 Pin 配置意图但无可用 current（previous-only、畸形条目）→ fail-closed（`MISCONFIGURED`），拨号前拒绝，即使 `fallback_tcp=true` 也不走明文 TCP；完全未配置 Pin 的端点按 `fallback_tcp` 决定走原版 TCP 或拒绝。
- 逻辑地址解析到物理地址时，previous 与到期时刻原样保留（`withoutEndpointBinding()`）；不会因 IP 直连丢失过期约束。服务端一次只有一套证书/私钥，没有双证书热切换；轮换步骤见 docs/testing-phase4e-pin.md。

### 8.2 Fallback 阶梯

客户端桥（`QuicClientBridge`）在 Minecraft Login 之前按配置做传输选择；每次尝试都是**新的 QUIC Connection**，不是同一连接内协议降级：

1. `client.enabled=false` 或 `client.prefer_quic=false` → 不改写原版 TCP。
2. 没有 Pin 配置：`fallback_tcp=true` → 记录 `NO_PIN` 并走原版 TCP；`fallback_tcp=false` → 拒绝。Pin 配置畸形/仅有 previous → 立即拒绝，不 QUIC、不 TCP。
3. `client.packet_aware=true` 且 `client.multi_stream=true` → 先试 ALPN `lsf-quic/3`（五流 StreamInit）。仅当失败为 `QuicTransportException` 且 `fallbackAllowed()==true` 才继续；`QuicSecurityException` 或 non-fallback 异常立即终止。
4. 若 /3 未尝试或可回退失败 →（`packet_aware=true` 时）试 `lsf-quic/2`（单流 Frame v2）；同样只有 `UNAVAILABLE` 可继续。
5. 否则走 ALPN `lsf-quic/1` 原始隧道（Phase 1）。不能回退的 QUIC 安全错误立即终止；可回退失败且 `fallback_tcp=true` 时才走原版 TCP；`fallback_tcp=false` 时最终失败（不回退 TCP）。
6. **会话建立后不再 fallback**：QUIC 会话中途断开只关闭旧会话，下一次连接要重新建新 QUIC 会话、新 nonce、重新 StreamInit、重新 Minecraft Login；不把旧 Packet/序号透明迁移到 TCP 或另一模式。
7. `fallback_tcp=false` 不禁止尝试 /3→/2→/1 这些仍为 QUIC 的层；它禁止的是最终明文 TCP 回退（以及未配置 Pin 时的直走 TCP）。

规则：**Pin / 证书 / security 失败绝不回退，也不能被用来绕过认证**；回退只用于普通可用性失败（`Category.UNAVAILABLE`），且必须遵守上述阶梯。实际测试覆盖见 [capability-negotiation.md](capability-negotiation.md)；完整 Minecraft 实机 fallback 仍按 Phase 5E 的未完成项处理，不把 loopback 协商测试当作公网/实机验收。

## 9. 调度、Spill 与 Coalescing：没有线上 capability 标识

1.0 冻结事实：**WDRR、Spill、Coalescing 都没有能力位、握手字段或 ALPN token**。它们是端点本地实现行为，不改变 Frame v2 字节，也不要求对端配置一致或协商。

| 能力 | 线上表示 | 是否协商 | 当前边界 |
|---|---|---|---|
| WDRR 调度 | 无（本地 scheduler） | 否 | 权重 100/80/60/30/10、base quantum 256 B 仅本地；`Priority` 头字段仍是固定默认值；不代表线速公平，实机性能未验收 |
| Spill Valve | 无（本地 relay 的临时文件） | 否 | 默认关闭；`multi_stream_spill.*` 本地配置；不改 sequence/dependency/coalescing；一端开一端不开不破坏线格式；配额/磁盘行为见 docs/testing-phase4-spill.md |
| Dependency 排序 | Frame v2 的 Dependency 字段（非零 29+3 布局） | 否（/3 固定行为） | 只有 /3 的 S0/S1/S2 hot 链；S3/S4 等未实现；没有“可选依赖能力”位 |
| Coalescing | 无（发送端在分配 sequence 前的 staging） | 否 | 仅 exact `ClientboundMoveEntityPacket.Rot`（CLIENTBOUND PLAY）且同 turn 同槽可合并；无新 wire type/flag；接收端无需额外能力（按普通 Frame 处理）；收益未验证 |

因此路线图中的“不支持 Spill 不协商该能力”在当前实现中体现为：**没有可协商的 Spill 能力**，本端未启用就只是不启用本地 spill，线格式不变。若将来要把某项变成线上可选能力，必须新增版本化协商机制，不能用 Flags 位暗中扩展。

## 10. 兼容性摘要（细节与测试见 capability-negotiation.md）

| 场景 | 结果 |
|---|---|
| 新客户端 + 新服务端 | 优先 /3 五流；按共同 ALPN 层协商；失败逐层到 /2、/1、TCP（受配置/安全约束） |
| 新客户端 + 旧服务端（只 /1） | /3、/2 可回退失败，然后 /1 原始隧道可用（已自动测试） |
| 新客户端 + 旧服务端（/1+/2） | /3 可回退失败后 /2 Frame v2 可用（已自动测试） |
| 旧 /1 客户端 + 新服务端 | 仍走 /1；不进 v2/v3 handler（已自动测试） |
| 旧 /2 客户端 + 新服务端 | 仍走 /2；不进 v3 handler（已自动测试） |
| 同一 ALPN 但 Frame 版本/类型/Flags/StreamType/Priority/Sequence 非法 | `UNSUPPORTED_*` 等稳定错误码拒绝；不当作可选能力忽略（已自动测试） |
| /3 StreamInit init/frame 版本不支持 | 该流被 abort、不绑定、group 不 READY（已自动测试）；当前服务器不发结构化 REJECT |
| /3 被 REJECT（模拟旧/不同策略服务器） | 客户端得到 UNAVAILABLE/PROTOCOL_INCOMPATIBLE，可继续 /2（已自动测试，REJECT 场景为测试服务器模拟） |
| 未知 ALPN token | 可用性失败，不调用任何已知 handler（已自动测试） |
| 未知可选能力 / 未知必需能力 | **没有通用能力协商字段可选择忽略**；未知值一律拒绝，不建立错误语义的会话 |

## 11. 明确未实现 / 未验证 / 限制

- **未实现**：PING/PONG/GO_AWAY 的 payload 与处理；通用 capability negotiation；Flags 扩展位；Frame 级压缩/加密/MAC（安全依赖 QUIC TLS 1.3 + pin）；流内重连/静默重建；S3/S4 与 hot 流间、epoch/chunk/多先决依赖；`UNSUPPORTED_INIT_VERSION` 等 5 个 StreamInit 状态的服务端发送；依赖目标跨回绕的区分。
- **未验证**：本轮 Phase 6B 只跑 JVM/JUnit 与 loopback Kwik，不启动 Minecraft/NeoForge/Youer、不碰 25565；没有真实游戏内客户端、Mod 组合、真实公网/NAT/MTU、长时/高负载/多玩家证据。真实完整 fallback 路径（含 `QuicClientBridge` 配置层）按 Phase 5E/5F 未完成项保留，不能用新单测宣称完成。
- **已有限定**：`QuicClientBridge` 的完整 /3→/2→/1→TCP 配置路径仍缺专门单测/实机证据（本轮新增的是 negotiator + ALPN handler 层测试）；`/3` 的真实部署默认仍要求显式开启 `packet_aware` 和 `multi_stream`；1.0 正式版本号/发布流程未在本阶段改动。

## 12. 自动测试与冻结契约

- 契约锁定：`ProtocolFreezeContractTest`（wire 常量、枚举 ID、限制、依赖打包、序列回绕、错误码名称）。
- 真实 loopback QUIC：`ProtocolVersionRejectionTest`（未知 ALPN、/2 的非法帧版本/类型/Flags/StreamType/Priority/Sequence、/3 不支持 StreamInit 版本、/3 REJECT→/2 回退）。
- 既有且继续运行：`CompatibilityMatrixTest`（新旧 ALPN 组合、pin 错误各层）、`FrameCodecTest` / `FrameDecoderTest` / `StreamInitTest` / `FrameDecoderHostileInputTest`、`QuicConnectionNegotiatorTest`、`LsfStreamManagerTest` 等。
- 运行命令（在隔离 worktree 中，离线也可）：

```powershell
$env:JAVA_HOME = 'D:\lsfdc\IDE\jdk-21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat test --offline --no-daemon --console=plain --tests "top.lsfstudio.quic.compat.*" --tests "top.lsfstudio.quic.connection.QuicConnectionNegotiatorTest"
.\gradlew.bat cleanTest test --offline --no-daemon --console=plain
```

本轮执行结果、全量计数与残余见 [capability-negotiation.md](capability-negotiation.md) §7 与对应提交说明；不把本轮自动测试结果写成 Minecraft 实机验收。

## 13. 变更控制

本文件是 1.0 冻结基线。任何对线格式、枚举 ID、字段语义、Flags、限制、Dependency 解释、StreamInit 布局/状态、ALPN token、Pin/fallback 策略的修改，必须同步：

1. 更新 [versioning.md](../development/versioning.md) 规定的版本常量（如适用）与 [CHANGELOG.md](../../CHANGELOG.md)；
2. 更新本文与 [capability-negotiation.md](capability-negotiation.md)；
3. 增加/修改 `ProtocolFreezeContractTest` 与兼容性/版本拒绝测试；
4. 运行 targeted 与全量测试，并披露未验证项。

未经版本升级不得悄悄改变既有字段语义（见 [versioning.md](../development/versioning.md)）。
