# LSF QUIC Transport：下一阶段实施计划

- 基线：Minecraft 1.21.1 / NeoForge 21.1.264 / Java 21
- 当前版本：0.1.0-alpha.1
- 当前状态：Phase 1 单条 QUIC 双向流透明承载 Minecraft TCP 字节流
- 目标：实现 Packet-aware Transport，再逐步实现五条逻辑 Stream、顺序依赖和优先级调度。

## 1. 当前架构的边界

README 确认当前版本已实现 QUIC 握手、TLS 1.3、SHA-256 证书 pin、单条 QUIC 双向流、TCP 回退，以及客户端和服务端的本机 TCP bridge。Minecraft 原版编码、压缩、加密、登录和模组网络流程仍由原版处理。

当前版本没有实现 Packet 分类、Frame 协议、多 Stream、依赖屏障、WDRR、状态合并和 Youer 核心补丁。

**不能直接把 QUIC Stream 数量从 1 改成 5。** 当前 bridge 看到的是不透明 TCP 字节流，无法判断字节属于移动、攻击、实体更新还是区块数据。将 TCP 字节片段任意分发到多条 Stream，还会破坏 Packet 边界和跨 Stream 因果顺序。

下一阶段必须先实现 Packet-aware Transport。

## 2. 总体路线

| 阶段 | 目标 | 主要交付 |
|---|---|---|
| 2A | 审计 Minecraft / NeoForge / Youer 网络栈 | 有源码证据的调用链和接入点报告 |
| 2B | Packet-aware 单 Stream | Frame 编解码、Packet 适配器 |
| 2C | 五条逻辑 Stream | Stream Router、能力协商 |
| 2D | 顺序、依赖、优先级与背压 | Sequence / Dependency Tracker、WDRR |
| 2E | Youer 集成 | 最小核心补丁或经验证的 Mod 接入 |
| 2F | 稳定性和发布 | 测试矩阵、诊断、兼容说明 |

建议先完成 2A 和 2B。不要在网络栈接入点和加密语义未确认前编写多 Stream 调度。

---

# Phase 2A：源码审计

## 2.1 固定 Youer 源码基线

README 已确认实际服务端 JAR 对应的工作树：

```text
D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat
HEAD:
b85b26e060279efd8f26bcf751b7a59220c262b7
Minecraft: 1.21.1
NeoForge: 21.1.264
Java: 21
```

开发前执行并记录：

```powershell
git rev-parse HEAD
git status --short
git branch --show-current
```

不要将 `Youer-1.21.1` 较早分支或 `Youer` 根目录的 26.3 / Java 25 分支作为本项目的 1.21.1 基线。

## 2.2 追踪四条网络调用链

客户端发送：

```text
游戏逻辑
  -> Connection.send(...)
  -> PacketEncoder
  -> 压缩 / 加密 handler
  -> Netty Channel
  -> TCP Socket
```

服务端接收：

```text
TCP Socket
  -> Netty Channel
  -> 解密 / 解压
  -> PacketDecoder
  -> Connection 收包入口
  -> PacketListener / PacketUtils
  -> Minecraft 线程
```

同时追踪服务端发送和客户端接收的反向链路。对每条链路记录真实文件、方法、调用关系和线程归属，不要把待确认的类名写成已验证注入点。

## 2.3 必须确认的细节

- Packet 发送入口和序列化位置。
- Packet 解码出口和 PacketListener 投递位置。
- Login、Configuration、Play 的状态切换。
- Minecraft 加密 handler 的安装、移除时机。
- 压缩 handler 的安装、移除时机。
- `Connection` 的创建、关闭、异常和超时生命周期。
- Youer 对原版 `Connection`、Netty pipeline 和 listener 的改动。
- 是否能通过 Mod / Mixin 接入；若不能，最小 Youer Patch 应改哪里。

新增：

```text
docs/research/minecraft-network-pipeline.md
```

建议用表格记录：

| 检查项 | 客户端证据 | 服务端证据 | 结论 |
|---|---|---|---|
| Packet 发送入口 | 文件/方法/行号 | 文件/方法/行号 | |
| Packet 序列化 | | | |
| Packet 解码 | | | |
| 加密 handler | | | |
| 压缩 handler | | | |
| PacketListener 投递 | | | |
| 线程模型 | | | |
| Connection 生命周期 | | | |

### Phase 2A 验收

- [ ] 四条调用链都已追踪。
- [ ] Login / Configuration / Play 状态切换已确认。
- [ ] 加密和压缩的启停时机已确认。
- [ ] PacketListener 线程模型已确认。
- [ ] Youer 的差异已记录。
- [ ] 得出明确的 Packet-aware 接入方案。

---

# Phase 2B：Packet-aware 单 Stream

## 3.1 目标

先保留一条 QUIC Stream，但将承载内容从原始 TCP 字节改成有明确边界的 Packet Frame：

```text
Minecraft Packet
  -> Packet 适配器
  -> Frame 编码
  -> 单条 QUIC Stream
  -> Frame 解码
  -> Packet 适配器
  -> 原版 PacketListener
```

这样可以先验证 Packet 编解码和 Minecraft 状态机，再增加 Stream 数量。

## 3.2 必须解决 Minecraft 加密问题

Phase 1 转发原始 TCP 字节，所以能保留原版 Minecraft 加密。Packet-aware 模式必须在加密前取得 Packet 边界；若在加密后的字节流上分类，就无法识别 Packet。

需要先审计并选择方案：

### 方案 A：QUIC TLS 作为传输加密层

保留 Minecraft 在线模式所需的登录身份验证和密钥协商语义；在双方完成登录密钥协商后，确认 Packet-aware 模式能否不再对 QUIC 内部数据重复使用 Minecraft stream cipher。必须验证正版在线模式、离线模式、代理登录和 transfer。

这不等于简单移除 Cipher handler。只有确认登录状态机仍然正确后才能实施。

### 方案 B：保留 Minecraft 加密语义并重新设计 Packet 封装

如果需要保留原版加密，必须设计能恢复 Packet 边界的封装和加密处理。不要自行发明密码协议；优先使用 QUIC TLS / 成熟 AEAD 机制，并进行安全审查。

### 禁止事项

- 未确认在线模式登录语义前，不得直接删除 Minecraft 加密 handler。
- 不得把加密后的 TCP 字节任意切片并分发到多个 Stream。
- 不得让两端采用不同的压缩顺序。
- 不得在证书 pin 校验失败时继续承载登录数据。

建议优先评估方案 A，但必须以源码审计和在线模式测试结果为准。

## 3.3 Frame 格式

建议新增：

```text
lsf-quic-common/
  protocol/
    Frame.java
    FrameCodec.java
    FrameType.java
    ProtocolVersion.java
    PacketEnvelope.java
    ProtocolLimits.java
```

初始字段建议：

| 字段 | 类型 | 含义 |
|---|---|---|
| Magic | 2 bytes | `LS` |
| Version | uint8 | 协议版本 |
| Flags | uint8 | 标志 |
| Stream Type | uint8 | 逻辑通道 |
| Priority | uint8 | 应用层优先级 |
| Sequence | uint32 | 通道内序列号 |
| Dependency | uint32 | 依赖序列号；保留值代表无依赖 |
| Packet ID | VarInt | Minecraft Packet ID |
| Payload Length | VarInt | Payload 长度 |
| Payload | bytes | Packet 编码数据 |

正式冻结协议前还要规定字节序、VarInt 上限、Frame / Packet 最大长度、未知版本和 Flag 处理、Sequence 回绕、依赖超时和错误码。

不要使用 Java 原生对象序列化作为网络协议。

## 3.4 Packet 适配器

可先用以下接口表达职责，实际签名以源码审计为准：

```java
public interface PacketTransport {
    void sendPacket(Packet<?> packet);
    void receiveFrame(PacketEnvelope envelope);
    void close();
}
```

发送侧需要取得协议状态、Packet ID，并按原版规则编码 Payload。接收侧要校验 Frame、协议状态、Packet ID 和长度，再交给原版 Packet 解码及处理流程。

保留原版 PacketListener 和线程投递语义。QUIC EventLoop 不得直接修改世界状态。

### Phase 2B 验收

- [ ] 单 Stream Packet Frame 往返成功。
- [ ] 任意 ByteBuffer 分片、合并均能正确恢复 Frame。
- [ ] Login / Configuration / Play 全流程通过。
- [ ] 在线模式登录通过；未通过不得宣称支持。
- [ ] 压缩启用前后均通过。
- [ ] NeoForge 自定义 Payload 正常。
- [ ] 非法长度、未知版本、截断 Frame 安全处理。
- [ ] EventLoop 与 Minecraft 线程职责明确。
- [ ] 原版 TCP 路径不受影响。

---

# Phase 2C：五条逻辑 Stream

## 4.1 Stream 划分

| Stream | 名称 | 内容 | 初始优先级 |
|---|---|---|---:|
| S0 | Control | 登录 / 配置控制、KeepAlive、断开等 | P0 |
| S1 | Realtime | 玩家移动、输入、关键位置状态 | P0 |
| S2 | Interaction | 攻击、交互、使用物品、操作结果 | P1 |
| S3 | Entity | 实体和玩家状态更新 | P2 |
| S4 | Bulk | 区块、光照、地图、大型数据 | P3 |

区分三个概念：

- QUIC Stream：底层可靠、有序字节流。
- 逻辑通道：项目定义的业务分类。
- Frame：应用层消息。

初期可一条逻辑通道对应一条 QUIC Stream，但协议不要将来只能支持这种映射。

## 4.2 Stream Router

建议新增：

```text
lsf-quic-common/transport/
  StreamType.java
  LogicalStream.java
  StreamRegistry.java

lsf-quic-client/transport/
  QuicStreamRouter.java

lsf-quic-server/transport/
  QuicStreamRouter.java
```

Router 负责 Stream 建立、登记、类型校验、Frame 分发、独立序列号、关闭和异常处理。

建议先建立 Control Stream，完成能力协商后再建立其余四条 Stream。双端确认协议版本和 Stream 集合后，才进入多 Stream 模式。

## 4.3 能力协商

应用层握手至少交换：

```text
protocol_version
supported_stream_types
max_frame_size
max_packet_size
compression_capabilities
feature_flags
client_mod_version
server_mod_version
```

ALPN 只能确认协议标识，不能代替完整的功能协商。

## 4.4 Packet 分类

新增集中式分类器：

```text
lsf-quic-common/routing/
  PacketClassifier.java
  PacketClass.java
  PacketDirection.java
```

分类时考虑发送方向、Login / Configuration / Play 状态、Packet 语义、是否允许覆盖旧快照、是否存在因果依赖。

未明确分类的 Packet 不得自动进入 Bulk。建议先走兼容队列；如果协议不能安全承载，则拒绝启用多 Stream。

### Phase 2C 验收

- [ ] 双端能力协商一致。
- [ ] 五条 Stream 均可建立、收发和关闭。
- [ ] Stream 类型与方向校验有效。
- [ ] Packet 分类表覆盖目标版本实际 Packet。
- [ ] 未知 Packet 有明确兼容策略。
- [ ] 单 Stream 兼容模式仍可用。

---

# Phase 2D：顺序、依赖、调度和背压

## 5.1 顺序语义

QUIC 只保证单条 Stream 内部有序，不保证不同 Stream 之间的全局顺序。

- 同一逻辑通道按 Sequence 检查顺序。
- 不同通道默认不要求全局有序。
- 只有确实存在因果关系的 Packet 才设置 Dependency。
- 不允许 Bulk 无条件阻塞 Realtime。

新增：

```text
lsf-quic-common/ordering/
  SequenceTracker.java
  DependencyTracker.java
  DependencyPolicy.java
```

Tracker 需要支持重复检测、序列号回绕、依赖满足检测、超时、缺失统计和有界等待。

依赖超时后按语义处理：丢弃过期状态、请求重新同步、返回操作失败或关闭异常连接。不要无限等待。

**不要给所有攻击 / 交互 Packet 都绑定最近一次移动 Packet。** 只有经过验证的因果关系才能形成依赖，否则会重新制造跨流阻塞。

## 5.2 WDRR 调度

初始应用层权重建议：

| 通道 | 权重 |
|---|---:|
| Control | 100 |
| Realtime | 80 |
| Interaction | 60 |
| Entity | 30 |
| Bulk | 10 |

使用 Weighted Deficit Round Robin（WDRR），Control 可有有限的快速调度机制。

这些是应用层发送调度权重，不是 QUIC 拥塞控制优先级。必须防止 Control 无限抢占导致 Bulk 饥饿。

需要有：

- 每通道队列上限。
- 每连接总队列上限。
- 最大单次发送量。
- 最大排队时间。
- 丢弃、合并、排队和背压计数。

## 5.3 状态合并

仅允许合并尚未发送且新状态可以语义上覆盖旧状态的快照。

可以评估：玩家移动状态快照、部分实体最新状态快照。

禁止合并：攻击、交互、使用物品、传送确认、逐条执行的操作及有重要副作用的事件。

必须使用显式白名单，不能仅凭 Packet 类相同就覆盖。

## 5.4 背压配置

开发测试起点（不是生产推荐值）：

```toml
[transport]
max_frame_size = 1048576
max_packet_size = 1048576
max_connection_queued_bytes = 16777216
max_stream_queued_bytes = 4194304
max_pending_frames = 4096
max_dependency_wait_ms = 250
```

通过区块包、模组大包和高延迟压测调整。

### Phase 2D 验收

- [ ] 每通道序列号正确。
- [ ] 依赖满足、缺失和超时行为正确。
- [ ] WDRR 权重和公平性测试通过。
- [ ] 不发生持续队列饥饿。
- [ ] 队列上限和背压有效。
- [ ] 状态合并仅作用于白名单快照。
- [ ] 关键操作没有被合并或静默丢弃。

---

# Phase 2E：Youer 集成

## 6.1 原则

优先将 QUIC 协议和大部分实现留在 Mod 中。Youer Patch 只提供 Mod 无法稳定取得的原生网络接入点，不要复制整套 Minecraft 网络栈。

根据 Phase 2A 结果，可能需要：

- 注册 / 创建自定义 Connection Transport。
- 接管 Packet 发送入口。
- 将 Packet 投递到原版 PacketListener。
- 维护远端地址、断开原因和 Connection 生命周期。
- 正确处理服务器关闭、玩家退出和异常。
- 避免 EventLoop 与服务器线程互相阻塞。

以上是需求清单，不是已经确认的 Mixin 目标。

## 6.2 真实 IP

Phase 1 的 loopback backend 会使原版服务端看到 `127.0.0.1`，影响 `prevent-proxy-connections=true` 和依赖真实 IP 的封禁、地区、审计逻辑。

Packet-aware 集成应优先评估让原版 Connection 直接关联 QUIC 会话，避免 loopback TCP backend 丢失远端地址。

若使用 PROXY protocol 或其他地址传递机制，必须确保服务端只信任受控入口，不能允许公网客户端伪造地址。

---

# Phase 2F：安全、回退与诊断

## 7.1 回退策略

| 情况 | 行为 |
|---|---|
| 没有 pin | 直接 TCP |
| UDP 不通 / QUIC 无监听 | 按配置回退 TCP |
| ALPN 不匹配 | 回退 TCP |
| 双端功能不兼容 | 关闭 QUIC 会话，按策略回退 |
| pin 不匹配 / 证书过期 | 拒绝，不自动回退 |
| Frame 非法 | 关闭异常 QUIC 会话 |
| QUIC 会话中途断开 | 新建连接并重新登录，不透明切换同一会话 |

## 7.2 诊断指标

```text
transport = TCP | QUIC
quic_rtt_ms
quic_loss_rate
stream_count
stream_bytes_sent
stream_bytes_received
queue_bytes
queue_delay_ms
frames_dropped
frames_coalesced
dependency_wait_ms
fallback_reason
```

区分 QUIC RTT、应用层排队延迟和 Minecraft tick 延迟，不能混成一个“延迟”数值。

## 7.3 安全要求

- TLS 1.3 和显式 pin 校验。
- 私钥仅在服务端。
- Frame 长度、队列长度、Stream 数量均有上限。
- 校验 Packet ID、协议阶段和依赖。
- 防止重复 Frame、资源耗尽和超大 Payload。
- EventLoop 不直接执行游戏逻辑。
- 日志不得输出私钥或敏感认证数据。

---

# 8. 建议目录结构

在现有 Gradle 多模块基础上逐步增加：

```text
lsf-quic-common/
  protocol/
    Frame.java
    FrameCodec.java
    PacketEnvelope.java
    ProtocolLimits.java
  routing/
    PacketClassifier.java
    PacketClass.java
  ordering/
    SequenceTracker.java
    DependencyTracker.java
  transport/
    StreamType.java
    LogicalStream.java

lsf-quic-client/
  transport/
    PacketTransport.java
    QuicPacketTransport.java
    QuicStreamRouter.java
  integration/
    ClientConnectionAdapter.java
    ClientPacketAdapter.java

lsf-quic-server/
  transport/
    PacketTransport.java
    QuicPacketTransport.java
    QuicStreamRouter.java
  integration/
    ServerConnectionAdapter.java
    ServerPacketAdapter.java

docs/
  research/
    baseline.md
    minecraft-network-pipeline.md
    packet-classification.md
  protocol/
    lsf-quic-v2.md
    frame-format.md
    ordering-and-dependency.md
  testing/
    packet-transport.md
    multistream.md
    performance.md
```

这是建议结构，最终应服从现有 Gradle 模块和真实依赖关系。不要为了匹配文档而大规模搬动 Phase 1 代码。

---

# 9. 测试矩阵

## 9.1 单元测试

- Frame 编码 / 解码往返。
- ByteBuffer 任意分片和多 Frame 连续输入。
- 非法长度、VarInt 溢出。
- Sequence 连续、重复、乱序、回绕。
- Dependency 满足、缺失、超时。
- Packet 分类覆盖。
- WDRR 公平性。
- 队列满和背压。
- 移动快照合并白名单。

## 9.2 集成测试

按顺序测试：

1. QUIC Echo。
2. Packet Frame Echo。
3. Login。
4. Configuration。
5. Play。
6. 玩家移动。
7. 实体更新。
8. 攻击和交互。
9. 区块和光照。
10. NeoForge 自定义 Payload。
11. transfer。
12. 断线、重连和 TCP 回退。

## 9.3 性能对比

至少比较：

- 原版 TCP。
- Phase 1 单 QUIC Stream。
- 多 Stream + Packet 分类 + 调度。

测量 P50 / P95 / P99 应用排队延迟、QUIC RTT、丢包率、区块加载耗时、操作响应、吞吐量、CPU、内存、队列峰值，以及高延迟 / 抖动 / 丢包下的稳定性。

记录网络参数、模组列表、世界规模、玩家数和测试环境。不能只凭主观感受宣称 QUIC 更快。

---

# 10. 建议提交顺序

1. `docs: document minecraft network pipeline` — 完成 2A，不改运行时代码。
2. `feat(protocol): add packet frame codec` — Frame / Codec / Limits 和单元测试。
3. `feat(transport): add packet-aware single stream` — 单流 Packet Frame。
4. `feat(integration): route minecraft packets through quic` — 接入双端 Packet 入口，验证状态机。
5. `feat(protocol): add logical stream negotiation` — 五条 Stream 和能力协商。
6. `feat(scheduler): add stream queues and wdrr` — 队列、WDRR、背压。
7. `feat(ordering): add sequence and dependency tracking` — 跨 Stream 依赖。
8. `feat(gameplay): classify packets and coalesce snapshots` — Packet 分类和快照合并。
9. `feat(youer): integrate native quic transport` — 最小 Youer Patch。
10. `test: add multiplayer and network impairment matrix` — 在线模式、丢包、抖动和性能测试。
11. `release: publish multistream alpha` — 文档、配置和兼容矩阵。

---

# 11. 现在立即做什么

**立即执行 Phase 2A：源码审计。**

先创建 `docs/research/minecraft-network-pipeline.md`，基于 README 指定的 Youer commit `b85b26e060279efd8f26bcf751b7a59220c262b7`，逐项确认：

1. 客户端 `Connection.send` 到 PacketEncoder、加密 handler 和 Channel 的调用链。
2. 服务端 Channel 到 PacketDecoder、Connection、PacketListener 的调用链。
3. Login 阶段加密 handler 的安装时机。
4. 压缩 handler 的安装时机。
5. 在哪里能取得完整 Packet，同时不破坏原版登录状态机。
6. 如何把解码后的 Packet 投递到原版线程模型。
7. 哪些接入点能由 Mod / Mixin 完成，哪些需要 Youer Patch。

Phase 2A 的交付物不是代码，而是一份带源码文件、方法和行号证据的网络栈审计报告，以及确定的 Packet-aware 接入方案。

完成审计后再开始 Phase 2B。这样能避免先写出无法兼容在线模式加密、压缩或 NeoForge 自定义 Payload 的多 Stream 实现。
