LSF QUIC Transport — 从 Phase 2C 到正式发布的完整开发路线图
项目：LSF QUIC Transport (lsf_quic)
目标平台：Minecraft 1.21.1 / NeoForge 21.1.264 / Java 21
当前版本：0.1.0-alpha.1
当前进度：Phase 1、Phase 2A、Phase 2B 已完成
下一阶段：Phase 2C — Packet-aware QUIC Connection Integration

本文将剩余开发工作划分为 Phase 2C、2D、3、4、5、6，以及最终发布阶段。

路线遵循以下原则：
1. 先实现正确的 Packet-aware 传输，再实现多 Stream。
2. 先保证协议可靠性，再实现调度和性能优化。
3. 先保证普通 NeoForge 与 Youer 兼容，再开发核心定制功能。
4. 任何性能优化都不能破坏 Minecraft Packet 的语义和顺序依赖。
5. 每个阶段都必须有独立测试、Git 提交和验收标准。
一、当前项目基线
1.1 已完成内容
阶段	内容	状态
Phase 1	QUIC 单流透明 TCP Bridge	完成
Phase 2A	Minecraft / NeoForge 网络栈审计	完成
Phase 2B	Frame v2 协议与 Codec	完成
Phase 2C	Packet-aware QUIC 集成	待开发
Phase 2D	多逻辑 Stream	未开始
Phase 3	调度、优先级与流量控制	未开始
Phase 4	可靠性、安全性与兼容性	未开始
Phase 5	诊断系统与 Youer 集成	未开始
Phase 6	生产级完善	未开始
Release	正式发布	未开始
1.2 当前技术基线
- Minecraft：1.21.1
- NeoForge：21.1.264
- Java：21
- Youer：b85b26e0
- Youer 源码工作树：
D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat


- Youer HEAD：
b85b26e060279efd8f26bcf751b7a59220c262b7


- Frame v2：已完成 Codec 和 Decoder。
- 当前测试：33 个测试全部通过。
- 当前 JAR SHA-256：
99E0FAC3E03D2CAD175E486E2289E9FE0330F7C53364C78AEBF4DE4D99215DB9


后续阶段应以此为基线，不要混用其他 Youer 工作树或 Minecraft 版本的构建产物。
二、整体架构目标
最终目标不是简单地将 TCP 替换成 QUIC，而是构建一个能够理解 Minecraft Packet 语义的多 Stream 传输层。
2.1 最终数据架构
                 Minecraft Networking
                          │
                          ▼
                 Packet Classification
                          │
                          ▼
                  Packet Envelope
                          │
                          ▼
                    Frame v2
                          │
                          ▼
                    Stream Router
                          │
             ┌────────────┼────────────┐
             │            │            │
             ▼            ▼            ▼
         S0 Control   S1 Realtime   S2 Interaction
             │            │            │
             └────────────┼────────────┘
                          │
                  S3 Entity / S4 Bulk
                          │
                          ▼
                    WDRR Scheduler
                          │
                          ▼
                   QUIC Transport
                          │
                          ▼
                    UDP / Network


接收方向：
                    UDP / Network
                          │
                          ▼
                     QUIC Session
                          │
                          ▼
                   QUIC Stream Router
                          │
                          ▼
                     Frame Decoder
                          │
                          ▼
                 Dependency Tracker
                          │
                          ▼
                  Packet Reassembler
                          │
                          ▼
                 Minecraft Dispatcher
                          │
                          ▼
                  PacketListener


注意：最终架构中的调度器不应破坏 QUIC Stream 自身的可靠、有序传输语义。不同 Stream 之间没有天然的全局顺序，跨 Stream 依赖必须由应用层解决。
2.2 最终五条逻辑 Stream
Stream	名称	主要用途	优先级
S0	Control	登录、控制、KeepAlive、断开	P0
S1	Realtime	玩家移动、输入、关键位置状态	P0
S2	Interaction	攻击、交互、使用物品、操作结果	P1
S3	Entity	实体与玩家状态更新	P2
S4	Bulk	区块、光照、地图及大型数据	P3
这五条 Stream 是逻辑分类，不代表所有 Packet 都可以任意迁移。

Packet 分类必须考虑协议状态、Packet 依赖、方向以及游戏语义。
三、Phase 2C — Packet-aware QUIC Connection Integration
下一阶段：立即开始
3.1 阶段目标
将 Phase 2B 的 Frame v2 Codec 接入 Minecraft 网络栈。

最终实现：
- QUIC 在 Minecraft Login 开始前完成选择。
- 建立独立的 Packet-aware Connection。
- 单条 QUIC Stream 传输 Frame v2。
- Minecraft Packet 能够正确封装、解封装。
- Login、Configuration、Play 全流程正常。
- 普通 NeoForge 客户端可以连接 Youer online-mode 实服。
3.2 2C.1 — Pipeline 集成方案
首先完成：
docs/research/packet-pipeline-integration.md


明确：
- 客户端出站 Adapter 插入位置。
- 客户端入站 Adapter 插入位置。
- 服务端出站 Adapter 插入位置。
- 服务端入站 Adapter 插入位置。
- Cipher 的处理位置。
- Compression 的处理位置。
- NeoForge splitter / vanilla_filter 的处理方式。
必须明确每个 handler 的实际执行顺序，不允许仅凭名称猜测。
3.3 2C.2 — 连接前协商
实现：
TransportMode
LsfConnectionContext
QuicConnectionNegotiator


连接流程：
Resolve Target
     │
     ▼
Read Pin Configuration
     │
     ▼
QUIC Handshake
     │
     ▼
TLS 1.3 Validation
     │
     ▼
Certificate Pin Validation
     │
     ▼
ALPN Validation
     │
     ▼
Frame v2 Capability Negotiation
     │
     ▼
Select TransportMode
     │
     ▼
Start Minecraft Login


要求：
- QUIC 不可用时可以按配置回退 TCP。
- Pin 错误不得回退 TCP。
- 协商失败不得留下半初始化的 Connection。
- QUIC 中途断开不能直接切换 TCP 继续原会话，必须完整重新连接。
3.4 2C.3 — Packet Adapter
实现三个核心职责：
LsfPacketOutboundAdapter
LsfFrameInboundAdapter
LsfPacketDispatcher


出站：
Minecraft Packet
      │
      ▼
Protocol State
      │
      ▼
Packet ID
      │
      ▼
Packet Payload
      │
      ▼
PacketEnvelope
      │
      ▼
Frame v2
      │
      ▼
QUIC Stream


入站：
QUIC Stream
      │
      ▼
Frame Decoder
      │
      ▼
Frame Validation
      │
      ▼
PacketEnvelope
      │
      ▼
Protocol State Validation
      │
      ▼
Minecraft Packet Decoder
      │
      ▼
Original Packet Dispatch


不要重复调用 Minecraft PacketEncoder 或 PacketDecoder。
3.5 2C.4 — Cipher 与 Compression
采用 Phase 2A 推荐的方案 A：
- 保留在线身份验证与密钥协商。
- Packet-aware QUIC 连接不安装 Minecraft stream cipher handler。
- 使用 QUIC TLS 1.3 负责传输加密。
- 普通 TCP 连接继续使用原版加密逻辑。
Compression 单独处理：

第一轮先建立可验证的无压缩 Packet-aware 路径。

第二轮再验证 Compression 的正确插入位置和处理顺序。

不要同时修改加密、压缩、Packet 边界和线程模型。
3.6 2C.5 — 测试
至少覆盖：
- Frame Echo。
- Packet Envelope Echo。
- Login。
- Configuration。
- NeoForge Payload。
- Play。
- 玩家移动。
- 实体更新。
- 攻击和交互。
- 区块加载。
- 正常退出。
- Pin 错误。
- UDP 不可用。
- QUIC 中途断开。
3.7 Phase 2C 验收
- [ ] QUIC 在 Login 开始前完成协商。
- [ ] Connection 上下文正确绑定。
- [ ] Frame v2 真正承载 Minecraft Packet。
- [ ] 单条 QUIC Stream 双向正常。
- [ ] Login / Configuration / Play 正常。
- [ ] 普通 NeoForge 21.1.264 客户端通过 Youer online-mode 实测。
- [ ] NeoForge Payload 正常。
- [ ] Cipher 分流正确。
- [ ] Compression 处理策略明确。
- [ ] Phase 1 回归测试通过。
- [ ] 原版 TCP 不受影响。
建议提交：
docs: document packet pipeline integration points
feat(client): add pre-connect quic negotiation
feat(connection): add per-connection transport context
feat(server): negotiate packet transport v2
feat(network): add packet-aware frame adapters
feat(network): integrate outbound packet frames
feat(network): integrate inbound packet frames
feat(network): bypass minecraft cipher for quic packet mode
test: verify online mode against youer


四、Phase 2D — Multi-Stream Transport
4.1 阶段目标
将 Phase 2C 的单条 QUIC Stream 扩展为五条逻辑 Stream。

本阶段只解决：
- Stream 创建。
- Stream ID 管理。
- Stream Router。
- Packet 分类。
- Stream 绑定。
- 基本的多 Stream 接收与发送。
暂时不做复杂 WDRR 调度和状态合并。
4.2 2D.1 — Stream 协议设计
新增：
docs/protocol/stream-routing.md


定义：
- Stream 类型。
- Stream 创建时机。
- Stream 生命周期。
- Stream ID 绑定规则。
- Stream 初始化确认。
- Stream 关闭行为。
- Stream 重建行为。
- 未知 Stream 处理方式。
建议每个 QUIC Connection 内建立五条逻辑 Stream。
QUIC Connection
      │
      ├── S0 Control
      │
      ├── S1 Realtime
      │
      ├── S2 Interaction
      │
      ├── S3 Entity
      │
      └── S4 Bulk


QUIC 双向 Stream 具有独立的可靠、有序字节流语义。

Stream ID 的具体分配规则应由客户端和服务端共同确定，不要假设两端可以独立随意创建后得到相同 ID。
4.3 2D.2 — Stream Router
新增：
LsfStreamRouter
LsfStreamContext
LsfStreamManager


主要职责：
类	职责
LsfStreamRouter	根据 Frame 类型选择 Stream
LsfStreamContext	保存 Stream 状态
LsfStreamManager	创建、关闭和管理 Stream
必须支持：
- Stream 创建。
- Stream 初始化。
- Stream 关闭。
- Stream 异常。
- Stream 重连后的重建。
- 未知 Stream ID。
- 非法 Stream 类型。
- 重复初始化。
4.4 2D.3 — Packet Classifier
新增：
LsfPacketClassifier


职责：

根据 Minecraft Packet 的语义决定传输 Stream。

不能仅根据 Packet 大小分类。

例如：
Packet 类型	目标 Stream
KeepAlive	S0
登录与配置控制	S0
玩家移动	S1
攻击实体	S2
使用物品	S2
实体状态更新	S3
区块数据	S4
光照数据	S4
具体 Packet ID 必须根据 Minecraft 1.21.1 的协议定义和实际 Packet 类确认。

分类还必须区分：
- 客户端到服务端。
- 服务端到客户端。
- Login。
- Configuration。
- Play。
不要建立一张不区分方向和协议状态的全局 Packet ID 映射表。
4.5 2D.4 — 多 Stream 数据处理
实现：
Packet
  │
  ▼
Packet Classifier
  │
  ▼
Stream Router
  │
  ▼
Frame v2
  │
  ▼
Selected QUIC Stream


接收端：
QUIC Stream
  │
  ▼
Stream Type
  │
  ▼
Frame Decoder
  │
  ▼
Packet Dispatcher


需要验证不同 Stream 并行传输不会破坏游戏状态。
4.6 Phase 2D 验收
- [ ] 五条逻辑 Stream 可以正常创建。
- [ ] 双端 Stream 映射一致。
- [ ] Packet Classifier 正确。
- [ ] Packet 进入正确 Stream。
- [ ] Stream 独立关闭不会误关闭其他 Stream。
- [ ] 单条 Stream 异常不会造成资源泄漏。
- [ ] 多 Stream 并发收发正常。
- [ ] Login / Configuration / Play 正常。
- [ ] 自定义 Payload 正常。
- [ ] Phase 2C 单流模式仍可用。
建议提交：
feat(protocol): define logical stream routing
feat(transport): implement stream manager
feat(transport): implement stream router
feat(network): add packet classifier
feat(network): route packets across logical streams
test: verify multi-stream transport


五、Phase 3 — Scheduling、优先级与流量控制
5.1 阶段目标
解决多 Stream 之间的带宽竞争问题。

QUIC Stream 可以独立传输，但共享底层 QUIC Connection 的拥塞控制和网络路径。

因此，建立五条 Stream 并不意味着它们拥有五份独立带宽。

Phase 3 负责决定：
- 哪些数据优先发送。
- 每条 Stream 获得多少发送机会。
- 大型区块数据如何避免挤占实时交互。
- 队列满载时如何处理。
- 哪些 Packet 可以安全合并。
5.2 3.1 — WDRR Scheduler
建议采用 Weighted Deficit Round Robin。

初始权重：
Stream	权重	用途
S0 Control	100	控制与关键状态
S1 Realtime	80	实时输入
S2 Interaction	60	交互操作
S3 Entity	30	实体更新
S4 Bulk	10	大型数据
这些是初始调度权重，不代表固定带宽百分比。

新增：
LsfScheduler
LsfStreamScheduler
LsfDeficitState
LsfSchedulingPolicy


5.3 3.2 — 调度原则
                 Scheduler
                     │
          ┌──────────┼──────────┐
          │          │          │
          ▼          ▼          ▼
       Control   Realtime   Interaction
          │          │          │
          └──────────┼──────────┘
                     │
               Entity / Bulk
                     │
                     ▼
                  QUIC I/O


建议规则：
1. S0 必须尽量及时发送。
2. S1 不能被大型 Bulk Packet 长时间阻塞。
3. S2 需要保证操作事件完整性。
4. S3 允许在一定条件下延后。
5. S4 使用剩余调度机会。
不要让 S0 永远无条件占用发送机会，否则高负载下其他 Stream 可能饥饿。

需要通过 Deficit 累积与公平调度保证低优先级 Stream 仍有发送机会。
5.4 3.3 — Backpressure
新增：
LsfBackpressureController
LsfQueueManager
LsfFlowController


需要监控：
- 每条 Stream 待发送 Frame 数量。
- 每条 Stream 待发送字节数。
- QUIC 可写状态。
- 网络拥塞情况。
- 队列等待时间。
- Packet 过期时间。
建议先实现基于字节数的队列上限。

不要仅限制 Frame 数量，因为不同 Frame 大小可能相差很大。
5.5 3.4 — Packet Coalescing
只允许合并尚未发送且语义允许覆盖的状态快照。

允许研究：
- 玩家移动状态快照。
- 可覆盖的实体状态更新。
- 可覆盖的某些位置或旋转状态。
禁止合并：
- 攻击。
- 交互。
- 使用物品。
- 传送确认。
- 必须逐次执行的操作。
- 具有明确先后关系的状态变更。
建议新增：
LsfPacketCoalescer
LsfCoalescingPolicy
LsfPacketSemanticRegistry


每种可合并 Packet 都必须有明确的语义定义。

不能只凭 Packet 类名包含 Move 或 Position 就认定可以合并。
5.6 3.5 — Sequence 与 Dependency
新增：
LsfSequenceTracker
LsfDependencyTracker
LsfPacketOrderingManager


必须解决：
- 同一 Stream 内顺序。
- 不同 Stream 间依赖。
- 双向 Sequence 独立计数。
- 重连后的 Sequence 重置。
- Sequence 溢出处理。
- 重复或非法 Frame。
- 依赖目标不存在。
- 依赖超时。
例如：
S1: 玩家位置更新
       │
       ▼
S2: 依赖该位置的交互


接收端不能因为 S2 先到达，就提前执行依赖尚未满足的交互。

依赖关系必须明确且有界，不能无限等待。
5.7 Phase 3 验收
- [ ] WDRR 调度正常。
- [ ] 低优先级 Stream 不会永久饥饿。
- [ ] Realtime 不会被 Bulk 长时间阻塞。
- [ ] 队列有明确容量限制。
- [ ] Backpressure 正常。
- [ ] 可合并 Packet 经过语义白名单。
- [ ] 不可合并操作不会丢失。
- [ ] Sequence 校验正常。
- [ ] 跨 Stream 依赖正常。
- [ ] 高负载下游戏状态一致。
建议提交：
feat(scheduler): implement weighted deficit round robin
feat(transport): add stream backpressure
feat(network): add packet sequence tracking
feat(network): add cross-stream dependency tracking
feat(network): add safe packet coalescing
test: verify scheduling fairness and ordering


六、Phase 4 — Reliability、Security 与 Compatibility
6.1 阶段目标
从功能原型转变为可长期运行的传输系统。

本阶段不再重点增加新功能，而是验证异常情况、攻击面和兼容性。
6.2 4.1 — QUIC 生命周期管理
新增或完善：
LsfConnectionLifecycle
LsfTransportRecovery
LsfSessionManager


处理：
- QUIC Connection 关闭。
- UDP 网络中断。
- 服务端重启。
- 客户端网络切换。
- Stream reset。
- TLS 错误。
- KeepAlive 超时。
- 客户端退出。
- 服务端停止。
- 玩家断开。
- 连接迁移。
必须区分：

QUIC 连接恢复 和 Minecraft 游戏会话恢复。

QUIC Connection 恢复不代表 Minecraft 会话可以自动恢复。

如果 Minecraft 连接已经丢失，需要重新建立 Minecraft Connection 和游戏会话。
6.3 4.2 — 协议安全
完善：
- Frame Magic。
- Protocol Version。
- Frame Type。
- Stream Type。
- Payload Length。
- VarInt。
- Sequence。
- Dependency。
- Flags。
- Packet ID。
增加限制：
最大 Frame 长度
最大 Packet 长度
最大待处理 Frame 数
最大待处理字节数
最大依赖等待数量
最大 Stream 数量
握手超时
Frame 读取超时
连接空闲超时


所有网络输入都必须经过校验。

不要相信客户端发送的 Packet 分类或优先级。

服务端必须独立验证协议状态和 Packet 合法性。
6.4 4.3 — Pin 与证书安全
完善：
- 证书生成。
- 指纹计算。
- Pin 配置存储。
- Pin 更新。
- Pin 轮换。
- 多证书兼容。
- 证书过期处理。
- 证书替换检测。
- 安全错误与普通连接失败的区分。
特别注意：

不能把所有 QUIC 连接失败都归类成普通网络错误。

错误分类至少包括：
NETWORK_UNAVAILABLE
QUIC_TIMEOUT
NO_QUIC_LISTENER
TLS_HANDSHAKE_FAILED
CERTIFICATE_INVALID
PIN_MISMATCH
ALPN_MISMATCH
PROTOCOL_INCOMPATIBLE
REMOTE_CLOSED


Pin 错误不能触发静默 TCP 回退。
6.5 4.4 — 兼容性测试
至少覆盖：
环境	测试内容
双端安装	QUIC 正常
仅客户端安装	不影响普通 TCP
仅服务端安装	不影响普通客户端
双端未安装	原版连接
UDP 不可用	TCP fallback
Pin 错误	拒绝 QUIC
不同 Mod 组合	Payload 兼容
Server Transfer	连接生命周期
在线模式	正版验证
离线模式	连接兼容性
如果客户端与服务端的 Mod 版本不同，需要明确协议兼容策略。

不能假设不同版本的 Frame v2 一定兼容。
6.6 4.5 — 故障注入
模拟：
- 高延迟。
- 抖动。
- 丢包。
- 带宽限制。
- UDP 阻断。
- QUIC Stream Reset。
- 服务端强制关闭。
- 大量并发连接。
- 超大 Frame。
- 非法 VarInt。
- 乱序跨 Stream 依赖。
- 大量未完成 Packet。
建议建立独立测试配置，避免将故障注入逻辑带入正常生产运行。
6.7 Phase 4 验收
- [ ] 所有异常路径可以正常关闭资源。
- [ ] 无无限增长队列。
- [ ] 无明显连接和 Stream 泄漏。
- [ ] Pin 错误处理正确。
- [ ] 恶意 Frame 输入不会导致崩溃。
- [ ] 断线后 Minecraft 会话处理正确。
- [ ] 双端不同版本行为明确。
- [ ] 兼容性矩阵完成。
- [ ] 故障注入测试通过。
七、Phase 5 — Diagnostics 与 Youer Integration
7.1 阶段目标
让系统具备可观察性，并解决 Youer 实际部署中的问题。

这一阶段要特别关注：
- 实际网络延迟。
- Stream 传输状态。
- 调度公平性。
- Packet 队列积压。
- 连接失败原因。
- 服务端真实玩家 IP。
7.2 5.1 — 诊断数据采集
新增：
LsfTransportMetrics
LsfConnectionMetrics
LsfStreamMetrics
LsfSchedulerMetrics
LsfDiagnosticsManager


建议采集：
指标	说明
RTT	QUIC 往返时间
Loss	丢包情况
Congestion	拥塞状态
Bytes Sent	发送字节
Bytes Received	接收字节
Queue Size	队列大小
Queue Delay	排队延迟
Stream State	Stream 状态
Frame Rate	Frame 发送频率
Fallback Count	TCP 回退次数
Reconnect Count	重连次数
还可以采集各类 Packet 的：
- 数量。
- 字节数。
- 平均大小。
- 排队时间。
- 发送等待时间。
注意：不要在高频 Packet 路径中频繁写磁盘或输出大量日志。
7.3 5.2 — 客户端诊断界面
建议实现：
LsfDiagnosticsScreen
LsfConnectionOverlay
LsfStreamView
LsfDiagnosticsFormatter


诊断界面至少显示：
LSF QUIC Transport

Connection
  Mode: QUIC_PACKET_V2
  RTT: xx ms
  State: Connected

Streams
  S0 Control
  S1 Realtime
  S2 Interaction
  S3 Entity
  S4 Bulk

Scheduler
  Active Streams
  Queue Size
  Pending Bytes

Network
  Bytes Sent
  Bytes Received
  Packet Loss
  Reconnect Count


建议同时提供简洁版 HUD 和完整诊断页面。

完整诊断页面不应依赖持续输出大量文本。
7.4 5.3 — 服务端诊断
服务端应能查看：
- 当前 QUIC 在线玩家。
- 玩家使用的 TransportMode。
- 每条 Stream 状态。
- 每玩家队列占用。
- QUIC RTT。
- 连接失败原因。
- TCP fallback 次数。
- 资源占用。
建议提供：
/lsfquic status
/lsfquic players
/lsfquic connections
/lsfquic diagnostics


具体命令系统需要适配目标 NeoForge / Youer 环境。
7.5 5.4 — Youer 真实 IP 与代理问题
Phase 1 的一个已知限制是：

服务端通过本机 TCP Bridge 看到的玩家地址可能是 127.0.0.1。

这会影响：
- prevent-proxy-connections=true。
- IP 白名单。
- 封禁系统。
- 地理位置相关插件。
- 日志审计。
- 依赖真实远端地址的服务端逻辑。
Phase 5 需要专门解决这个问题。

建议优先评估：
1. 是否能在 Youer 网络层保留远端地址。
2. 是否能通过专用 Connection 地址上下文传递远端信息。
3. 是否需要 Youer 核心补丁。
4. 是否需要明确的代理信任机制。
不能仅靠修改日志显示的 IP 解决。

必须确保安全判断、封禁和访问控制使用的地址语义正确。
7.6 5.5 — Youer 核心集成
源码基线：
D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat


需要研究：
- Youer Connection 生命周期。
- 登录流程。
- 玩家真实地址。
- Packet Listener。
- 在线模式。
- 自定义 Payload。
- Server Transfer。
- 服务端停止流程。
核心补丁应尽量小，优先使用独立 Mod 可实现的方式。

如果必须修改 Youer：
- 独立分支。
- 独立提交。
- 记录准确 HEAD。
- 记录 Patch。
- 记录构建产物 SHA-256。
- 不要将其他版本的补丁直接移植。
7.7 Phase 5 验收
- [ ] 客户端可以查看 QUIC 状态。
- [ ] 五条 Stream 状态可观察。
- [ ] 调度器状态可观察。
- [ ] RTT 与传输数据统计正确。
- [ ] 服务端能够查询连接状态。
- [ ] 诊断功能不会显著影响网络性能。
- [ ] Youer 真实 IP 问题有明确解决方案。
- [ ] Youer online-mode 完整测试通过。
- [ ] 核心补丁与 Mod 版本有明确兼容关系。
八、Phase 6 — Production Hardening
8.1 阶段目标
把项目从实验性 Alpha 原型提升到可部署、可维护、可升级的正式产品。

重点不是继续增加复杂功能，而是处理发布、配置、安全、性能和运维。
8.2 6.1 — 配置系统完善
统一客户端和服务端配置。

建议配置结构：
[general]
enabled = true
transport_mode = "auto"
tcp_fallback = true

[quic]
enabled = true
handshake_timeout_ms = 3000
idle_timeout_ms = 30000
keep_alive = true

[security]
verify_certificate = true
require_pin = true

[packet_transport]
enabled = true
protocol_version = 2

[scheduler]
enabled = true
algorithm = "wdrr"

[scheduler.weights]
control = 100
realtime = 80
interaction = 60
entity = 30
bulk = 10

[limits]
max_frame_size = 1048576
max_packet_size = 1048576
max_pending_frames = 4096
max_queued_bytes_per_connection = 16777216


这是推荐配置结构，实际字段应以代码中的配置 Schema 为准。

要求：
- 首次启动自动生成配置。
- 配置缺失时有合理默认值。
- 非法配置有清晰错误提示。
- 配置修改后明确哪些项目需要重启。
- 客户端和服务端配置职责分离。
- 旧版本配置能够迁移。
8.3 6.2 — 证书管理完善
实现：
- 服务端证书自动生成。
- 证书有效期管理。
- 证书更新。
- Pin 轮换。
- 旧证书过渡。
- 证书备份。
- 证书丢失处理。
- 安全告警。
建议设计双 Pin 过渡机制：
Current Pin
Previous Pin


但必须限制旧 Pin 的有效期，不能永久接受历史证书。

证书更新必须考虑已有客户端如何安全获得新 Pin。
8.4 6.3 — 性能优化
进行有数据依据的优化。

重点：
- Frame Codec 分配次数。
- ByteBuffer 复用。
- Packet Payload 拷贝次数。
- QUIC Stream 写入批次。
- Scheduler 调度开销。
- Packet Classifier 查询开销。
- 队列锁竞争。
- EventLoop 负载。
- GC 压力。
建议建立独立 Benchmark：
benchmarks/
  frame-codec/
  packet-envelope/
  stream-router/
  scheduler/
  packet-coalescing/


至少比较：
测试	目的
TCP 原版	基准
QUIC 单流	传输基准
QUIC 多流	多 Stream 开销
QUIC + WDRR	调度开销
QUIC + Coalescing	状态合并收益
高延迟网络	实际体验
高丢包网络	稳定性
不要只比较吞吐量。

需要重点观察：
- 玩家操作响应时间。
- 移动更新延迟。
- 区块加载速度。
- 高负载下的尾延迟。
- 服务端 TPS。
- 客户端帧率。
- CPU 与内存开销。
QUIC 不保证所有网络条件下都比 TCP 快。

项目需要通过真实测试证明它在哪些场景下有优势。
8.5 6.4 — 兼容性与版本管理
定义：
Minecraft Version
Mod Version
Frame Protocol Version
Transport Capability Version
Server Implementation Version


不要将 Mod 版本和 Frame 协议版本混为一谈。

例如：
Mod Version: 1.0.0
Frame Protocol: 2
Transport Capability: 1


这样未来可以在不改变 Mod 主版本的情况下扩展协议能力。

需要明确：
- 客户端新、服务端旧。
- 客户端旧、服务端新。
- 不支持 Frame v2。
- 不支持多 Stream。
- 不支持 WDRR。
- 不支持某项可选能力。
协商时应优先选择双方共同支持的能力。
8.6 6.5 — 文档完善
最终文档结构建议：
docs/
  architecture/
    overview.md
    connection-lifecycle.md
    packet-pipeline.md
    stream-architecture.md
    scheduler.md
    threading-model.md

  protocol/
    frame-v2.md
    packet-envelope.md
    stream-routing.md
    capability-negotiation.md
    dependency-model.md

  security/
    tls.md
    certificate-pinning.md
    certificate-rotation.md
    threat-model.md

  deployment/
    client-installation.md
    server-installation.md
    firewall.md
    troubleshooting.md
    youer-integration.md

  testing/
    unit-tests.md
    integration-tests.md
    online-mode.md
    compatibility-matrix.md
    performance-benchmarks.md
    fault-injection.md

  development/
    build.md
    contributing.md
    release-process.md


8.7 Phase 6 验收
- [ ] 配置系统稳定。
- [ ] 证书管理完善。
- [ ] Pin 轮换机制完成。
- [ ] 性能测试完成。
- [ ] 协议能力协商完善。
- [ ] 兼容性矩阵完整。
- [ ] 文档完整。
- [ ] 无已知严重资源泄漏。
- [ ] 长时间运行稳定。
- [ ] 能够从旧版本升级。
九、Release — 正式发布
9.1 发布前冻结
建议在正式发布前创建：
release/1.0.0


或者使用 Git Tag：
git tag -a v1.0.0 -m "LSF QUIC Transport 1.0.0"


发布前必须确认：
git status --short
git log --oneline -20
.\gradlew.bat clean build


工作区必须干净。
9.2 发布产物
建议提供：
release/
  lsf_quic-1.0.0.jar

  checksums.txt

  README.md
  CHANGELOG.md
  LICENSE

  THIRD_PARTY_NOTICES.md


如果项目需要为不同平台提供独立原生库，还需要根据实际 Native 依赖生成对应平台的发布包。

当前实现采用的 QUIC 库和依赖打包方式应以实际 Gradle 配置为准，不要提前假设需要自行编译某种 Native 库。
9.3 发布前测试
测试	必须通过
Windows 客户端	是
Linux 服务端	是
普通 NeoForge 客户端	是
Youer 服务端	是
Online-mode	是
TCP fallback	是
Pin 错误拒绝	是
多 Stream	是
WDRR	是
高负载测试	是
长时间运行	是
断线重连	是
Server Transfer	是
9.4 版本规划
建议：
版本	目标
0.1.x-alpha	Phase 1 / Frame v2
0.2.x-alpha	Packet-aware 单流
0.3.x-alpha	五条逻辑 Stream
0.4.x-alpha	WDRR、Backpressure、Coalescing
0.5.x-beta	可靠性与安全完善
0.6.x-beta	诊断与 Youer 集成
0.9.x-rc	生产候选版本
1.0.0	正式发布
这些版本号是建议，不要求每个 Phase 对应一个版本。
十、全项目 Git 分支与提交策略
建议保持 main 始终可构建。

分支：
main
 │
 ├── feature/phase-2c-packet-transport
 │
 ├── feature/phase-2d-multi-stream
 │
 ├── feature/phase-3-scheduler
 │
 ├── feature/phase-4-reliability
 │
 ├── feature/phase-5-diagnostics
 │
 └── feature/phase-6-production


每个阶段完成后合并回 main。

建议每个阶段都保留：
阶段设计文档
阶段实现提交
阶段测试报告
阶段验收记录


Git 提交规范
建议使用 Conventional Commits：
feat:
fix:
refactor:
perf:
test:
docs:
build:
security:


例如：
feat(network): implement packet-aware transport
fix(protocol): reject malformed packet envelopes
perf(scheduler): reduce stream scheduling allocations
test(transport): verify reconnect lifecycle
docs(release): document production deployment


不要把一个阶段的所有修改塞进一个超大提交。
十一、全项目最终验收标准
正式发布前，需要满足以下条件。
11.1 功能
- [ ] 普通 TCP 可用。
- [ ] QUIC 可用。
- [ ] TCP fallback 可用。
- [ ] 证书 pin 校验正常。
- [ ] Frame v2 正常。
- [ ] Packet-aware 模式正常。
- [ ] 五条逻辑 Stream 正常。
- [ ] WDRR 正常。
- [ ] Backpressure 正常。
- [ ] Dependency Tracker 正常。
- [ ] 安全状态合并正常。
- [ ] 诊断系统正常。
11.2 Minecraft 兼容性
- [ ] Login。
- [ ] Configuration。
- [ ] Play。
- [ ] NeoForge Custom Payload。
- [ ] 玩家移动。
- [ ] 实体更新。
- [ ] 攻击和交互。
- [ ] 区块和光照。
- [ ] 容器操作。
- [ ] Server Transfer。
- [ ] 正常退出。
- [ ] 在线模式验证。
11.3 安全性
- [ ] TLS 1.3。
- [ ] Pin 验证。
- [ ] 非法 Frame 拒绝。
- [ ] 长度限制。
- [ ] 队列限制。
- [ ] Stream 数量限制。
- [ ] 超时管理。
- [ ] 证书轮换。
- [ ] 安全错误不回退 TCP。
- [ ] 不信任客户端自行声明的 Packet 优先级。
11.4 稳定性
- [ ] 无持续内存增长。
- [ ] 无明显线程泄漏。
- [ ] 无 QUIC Session 泄漏。
- [ ] 无 Stream 泄漏。
- [ ] 断线清理正确。
- [ ] 服务端重启处理正确。
- [ ] 长时间运行稳定。
- [ ] 高负载下游戏状态一致。
11.5 性能
- [ ] 与 TCP 有完整对照数据。
- [ ] RTT 有统计。
- [ ] Packet 排队延迟有统计。
- [ ] 多 Stream 公平性有测试。
- [ ] 高延迟场景有测试。
- [ ] 丢包场景有测试。
- [ ] 大型区块传输不明显阻塞实时操作。
- [ ] 服务端 TPS 没有不可接受的下降。
十二、建议开发顺序总览
- Phase 1 — QUIC Tunnel
  
  单条 QUIC Stream 透明 TCP 转发。
- Phase 2A — Network Audit
  
  审计 Minecraft、NeoForge、Youer 网络栈。
- Phase 2B — Frame v2
  
  完成 Frame Codec、Decoder、测试。
- Phase 2C — Packet-aware Integration
  
  单流 Frame v2 接入 Minecraft Packet Pipeline。
- Phase 2D — Multi-Stream
  
  五条逻辑 Stream、Router、Packet Classifier。
- Phase 3 — Scheduling
  
  WDRR、Backpressure、Sequence、Dependency、Coalescing。
- Phase 4 — Reliability & Security
  
  连接恢复、协议安全、证书管理、故障注入。
- Phase 5 — Diagnostics & Youer
  
  诊断 UI、服务端统计、真实 IP、Youer 集成。
- Phase 6 — Production
  
  配置、性能、兼容性、文档和长期稳定性。
- Release 1.0.0
  
  正式发布、版本冻结、校验和及部署文档。
十三、现在应该执行的第一批任务
不要一次让 AI 编程代理同时完成整个 Phase 2C。

先建立分支：
git switch main
git pull --ff-only
git switch -c feature/phase-2c-packet-transport
git status --short


然后按照这个顺序推进：
顺序	任务	交付物
1	审计当前源码与现有类	审计记录
2	明确四个方向的 Pipeline 插入位置	packet-pipeline-integration.md
3	实现 TransportMode	连接模式管理
4	实现 Connection Context	生命周期管理
5	实现连接前 QUIC 协商	QUIC / TCP 选择
6	实现 Frame v2 Packet Adapter	Packet 封装与解封装
7	接入 Cipher 分流	QUIC TLS 传输加密
8	测试 Login / Configuration / Play	集成测试报告
9	测试 Youer online-mode	在线模式报告
10	回归 Phase 1	回归测试报告
第一批不要实现五条 Stream，也不要实现 WDRR。
给 AI 编程代理的阶段性约束
下面这段可以作为后续开发任务的通用要求：
项目：LSF QUIC Transport

目标环境：
- Minecraft 1.21.1
- NeoForge 21.1.264
- Java 21
- 当前项目版本 0.1.0-alpha.1

开发要求：

1. 修改代码前必须检查当前 Git 分支、HEAD 和工作区状态。
2. 必须阅读现有 README、方案文档和网络栈审计文档。
3. 不允许凭空假设 Minecraft / NeoForge API。
4. 不允许在未经验证的情况下修改 Packet Pipeline。
5. 不允许破坏现有 Phase 1 TCP / QUIC Tunnel。
6. 不允许使用全局变量代替 Connection 生命周期上下文。
7. QUIC EventLoop 不得直接执行 Minecraft 游戏逻辑。
8. 不允许无界队列。
9. 不允许丢弃具有操作语义的 Packet。
10. 不允许将 Pin 错误作为普通 QUIC 失败进行 TCP fallback。
11. 每个阶段必须独立构建和测试。
12. 每次完成后更新相关文档。
13. 不得把未测试的功能标记为已完成。
14. 不得修改与当前阶段无关的功能。
15. 如果发现现有设计与源码不一致，先报告差异，再决定修改方案。

当前任务：
只实施当前指定 Phase，不提前开发后续阶段。

交付：
- 修改文件列表
- 架构变化
- 测试结果
- 已知限制
- Git commit
- 构建产物 SHA-256


最终建议：把 Phase 2C 当成整个项目最重要的技术关口。 它决定了 Frame v2 能否真正接管 Minecraft Packet。如果单流 Packet-aware 传输没有可靠通过普通 NeoForge 客户端到 Youer online-mode 服务端的完整测试，后续五条 Stream、WDRR 和状态合并都没有可靠的基础。