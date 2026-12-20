# LSF QUIC Frame 协议 v2（Phase 2B 基础）

- 状态：**codec 已实现并有单元测试；尚未接入 Minecraft 运行时**。
- 代码：`src/main/java/top/lsfstudio/quic/protocol/v2/`（`FrameCodec`、`FrameDecoder`、`Frame`、`FrameType`、`StreamType`、`ProtocolLimits`、`PacketEnvelope`、`ProtocolVersion`）。
- 基线：`docs/plans/next-phase.md` §3.3 与 `docs/research/minecraft-network-pipeline.md`。
- 不要把这里的 v2 和 QUIC 的 ALPN `lsf-quic/1` 混为一谈：ALPN 只确认 LSF QUIC 传输；具体是否启用 Packet-aware 模式、使用哪个 Frame 版本，属于后续能力协商（HANDSHAKE Frame）的职责。本版不改变 ALPN。

## 1. 设计取舍

1. Frame 是应用层消息边界，不是 QUIC Stream 边界；一条 Steady stream 内连续放多个 Frame，Frame 之间没有外层的长度前缀（只有 Frame 自身的 `payloadLength`；头部有一个固定部分 + 两个 VarInt）。
2. 保留 Phase 2B 所需的最小字段：显式 Frame 类型、逻辑通道、优先级、两条 32 位序号、Packet ID、长度和 Payload。
3. 第一阶段**没有定义任何 Flags**：任何非 0 flags 都按不支持处理，避免接收方猜测压缩/分片语义。压缩由协商层决定是否在 Frame 层另立新版本；不能一端压缩一端不压缩。
4. 编解码器不做 Packet 分类、不维护序列吞吐状态、不做压缩、不做加密；这些分别属于调度、Minecraft 适配和 QUIC TLS。

## 2. Wire 格式（v2）

所有多字节整数都是**大端**无符号；VarInt 是 Minecraft 风格的无符号 LEB128（1–5 字节，低位组在前，最高位表示还有后续，必须使用最短编码）。

| 偏移 | 大小 | 字段 | 类型 | 说明 |
|---:|---:|---|---|---|
| 0 | 2 | Magic | bytes | `0x4C 0x53`，ASCII `LS` |
| 2 | 1 | Version | uint8 | `2` |
| 3 | 1 | FrameType | uint8 | 1=MINECRAFT_PACKET, 2=HANDSHAKE, 3=PING, 4=PONG, 5=GO_AWAY |
| 4 | 1 | Flags | uint8 | 必须为 0；所有位保留 |
| 5 | 1 | StreamType | uint8 | 0=CONTROL, 1=REALTIME, 2=INTERACTION, 3=ENTITY, 4=BULK |
| 6 | 1 | Priority | uint8 | 0=P0（最高）… 3=P3（最低） |
| 7 | 4 | Sequence | uint32 | 每条流、每个方向独立；**有效值 1..0xFFFFFFFF**，0 保留 |
| 11 | 4 | Dependency | uint32 | 0=无依赖；其余值留给 Phase 2D 解释 |
| 15 | var | PacketId | VarInt | MINECRAFT_PACKET 的 wire packet ID；控制帧为 0 |
| 15+var | var | PayloadLength | VarInt | Payload 的字节数（不含头部） |
| … | PayloadLength | Payload | bytes | MINECRAFT_PACKET：Minecraft codec 编码后的 payload；控制帧：由该 FrameType 定义 |

固定头长度是 15 字节；每个 VarInt 最多 5 字节，所以最大头部是 25 字节。

### 2.1 示例

`MINECRAFT_PACKET`，`STREAM=REALTIME`，`priority=0`，`seq=0x01020304`，`dependency=0`，`packetId=42`，payload=`AA BB`：

```text
4C 53 02 01 00 01 00 01 02 03 04 00 00 00 00 2A 02 AA BB
```

### 2.2 字段语义与限制

- **Sequence**：v2 把 0 保留给“未使用/无”，合法序列号是 1..0xFFFFFFFF。递增、回绕、重复检测、乱序处理由 Phase 2D 的 tracker 负责；codec 只拒绝 0 和超出 uint32 的值。回绕时不得使用 0，建议由 tracker 跳过它（规则待 2D 文档冻结）。
- **Dependency**：`0` 表示无依赖。非 0 值在当前 v2 codec 中只是保留字段；其具体参照域（同流、控制流或别的编号）必须在 Phase 2D 的 ordering/dependency 规范中定义。2B 不使用依赖字段，不得声称已经实现跨 Stream 依赖。
- **Priority**：0–3 是应用层调度的提示；QUIC 并不因此给某个包网络级优先。WDRR 和权重属于 2D。
- **StreamType**：这是逻辑通道；2B 的单条物理 Stream 先用 `CONTROL(0)` 承载全部包，2C 再按分类器映射到五条逻辑通道。Frame 格式不绑定“一条逻辑通道必须对应一条 QUIC stream”。
- **FrameType**：只有 MINECRAFT_PACKET 与 Minecraft 包相关。HANDSHAKE/PING/PONG/GO_AWAY 的 Payload 语义尚未定义（2C/2F）；v2 codec 允许这些类型并用不透明 bytes 往返测试。
- **PacketId**：与 payload 中 Minecraft `ProtocolInfo.codec()` 编码出的第一个 VarInt 相同。发送端应从同一个已编码 packet 中提取，避免两处不一致；接收端接入 Minecraft 时必须用当前协议状态校验 packet ID。具体适配接口在 2B 下一步实现。控制帧 packetId 写 0。
- **Payload**：对 MINECRAFT_PACKET，是 Minecraft packet codec 的编码结果（**不含**外层长度前缀，也**不在** Frame 层做 zlib 或 MC cipher）。是否保留 `encoder` 输出的长度前缀由 2B 管道实现决定；本简版 Frame 协议建议只承载 codec 字节本身。

## 3. 非法输入处理

`FrameCodec`/`FrameDecoder` 抛出 `FrameFormatException`，`errorCode()` 为稳定枚举。错误输入必须视为协议错误（2F 中要求关闭该异常 QUIC 会话），不能跳过坏字节继续猜。

| ErrorCode | 触发条件 |
|---|---|
| `BAD_MAGIC` | 第 1/2 字节不是 `L`/`S`；流式解码在拿到坏字节时立即失败 |
| `UNSUPPORTED_VERSION` | 版本不是 2；不尝试兼容未知版本 |
| `UNSUPPORTED_FRAME_TYPE` / `UNSUPPORTED_STREAM_TYPE` | 枚举 ID 未知 |
| `UNSUPPORTED_FLAGS` | flags 非 0 |
| `INVALID_PRIORITY` | priority > 3 |
| `INVALID_SEQUENCE` | sequence = 0 |
| `INVALID_PACKET_ID` | PacketId VarInt 编码出 > Integer.MAX_VALUE 的值 |
| `VARINT_MALFORMED` | 非最短（overlong）VarInt，例如 `80 00` |
| `VARINT_OVERFLOW` | VarInt 超过 5 字节或第 5 字节有高位 |
| `PAYLOAD_TOO_LARGE` | 声明的 PayloadLength 大于 `maxPacketSize`，或编码 payload 超限 |
| `FRAME_TOO_LARGE` | 协议头 + payload 总长度大于 `maxFrameSize`，或编码结果超限 |
| `TRUNCATED_FRAME` | `FrameCodec.decode(byte[])` 收到的输入不足一个完整 Frame |
| `TRAILING_DATA` | `FrameCodec.decode(byte[])` 收到多于一个完整 Frame 或完整 Frame 后仍有缓冲 |

流式 `FrameDecoder.feed` 对“数据未到齐”返回空结果/保留缓冲，不丢字节；但一旦已经从已到达的头部读出“声明长度超过上限”，就立即抛错，不会等到恶意大 payload 全部到达再分配。缓冲区上限是 `maxFrameSize + 最大头部`（25 字节），超限的未完成 Frame 会被拒。

`FrameCodec.decode(byte[])` 只在恰好一个完整 Frame 时成功；流式读取请使用 `FrameDecoder`。两者共享同一解析规则。

## 4. 默认限制（`ProtocolLimits.DEFAULT`）

```text
maxFrameSize            = 1,048,576
maxPacketSize           = 1,048,576
maxPendingFrames        = 4,096
maxConnectionQueuedBytes= 16,777,216
maxStreamQueuedBytes    = 4,194,304
maxDependencyWaitMs     = 250
```

这是方案 §5.4 的开发测试起点，不是生产建议值。当前 codec 强制 maxFrameSize/maxPacketSize；后三项由后续队列/依赖跟踪器使用。限制值在构造 `ProtocolLimits` 时验证（例如 `maxStreamQueuedBytes <= maxConnectionQueuedBytes`）。

**Phase 2C 运行值**：Packet-aware 连接改用 `ProtocolLimits.PACKET_TRANSPORT`：`maxPacketSize = (1<<21)-1 = 2,097,151`、`maxFrameSize = maxPacketSize + FrameCodec.MAX_HEADER_BYTES = 2,097,176`，覆盖完整 Minecraft Varint21 wire packet 区间（因 2C 首轮不安装 vanilla compression，不能用 1 MiB 的开发起点）。`ProtocolLimits.DEFAULT` 保持为 1 MiB 的协议测试/默认值不变。

## 5. Java API（当前实现）

```java
Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0,
        1L, Frame.DEPENDENCY_NONE, packetId, payload);
byte[] wire = FrameCodec.encode(frame);
Frame decoded = FrameCodec.decode(wire);

FrameDecoder streamDecoder = new FrameDecoder(ProtocolLimits.DEFAULT);
List<Frame> frames = streamDecoder.feed(chunk);   // 任意分片；可一次多个 Frame
int waiting = streamDecoder.bufferedBytes();

PacketEnvelope envelope = PacketEnvelope.fromFrame(decoded); // 给后续 PacketTransport 的应用级只读值对象
```

`Frame`/`PacketEnvelope` 对 payload 做防御性拷贝；`equals`/`hashCode` 按内容比较。`Frame` 构造器校验 flags/priority/sequence/dependency/packetId 范围。

## 6. 测试覆盖（本轮新增）

- `FrameCodecTest`：已知 wire 字节布局、所有枚举与优先级往返、边界数字（sequence 1/0xFFFFFFFF、VarInt 边界、int 最大值 packetId）、空 payload、防御性拷贝和字段校验、超限、固定头非法值、截断/多余数据/第二个 Frame、VarInt 溢出/非最短/超大 packetId、不等待完整 payload 就拒绝声明超限、PacketEnvelope 往返、ProtocolLimits 默认值/非法组合。
- `FrameDecoderTest`：逐字节输入、每个切分点、40 个 Frame 随机分块、DirectByteBuffer、多 Frame 一次输入、空输入/重置、早期坏 magic/版本、坏尾部、超限头部早拒绝、枚举解码。

## 7. 明确未做的事

- 未把 Frame 接入 Minecraft pipeline；未完成 `PacketTransport`/`QuicStreamRouter`；未实现多 Stream、级别调度、依赖、合并、压缩标志。
- 未定义 HANDSHAKE/PING/PONG/GO_AWAY payload；未实现能力协商。
- 未对 Frame 层做加密或 MAC；安全依赖 QUIC TLS 1.3 + pin。Frame 自身不能提供认证。
- 未验证与 Minecraft 的 `PacketBundle`、NeoForge `GenericPacketSplitter` 的端到端组合；这属于下一阶段（`docs/research/minecraft-network-pipeline.md` §7）。