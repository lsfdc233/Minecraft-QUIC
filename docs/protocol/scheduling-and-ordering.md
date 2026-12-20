# Phase 3 — 调度、背压、依赖与安全合并（设计稿）

- 状态：Phase 3.1 设计；实现按切片推进，未完成。
- 前置：Phase 2D 多流已合并 main（`c6e0eae`；2C/2D 验收见 `docs/testing-phase2d.md`）。
- 本阶段目标来自 `docs/plans/phase-2c-to-release.md` §5（WDRR、backpressure、coalescing、sequence/dependency）。

## 1. 当前问题（Phase 2D 遗留）

- **单一 upload 线程串行写五条 Kwik stream**：`MultiStreamRelay` 从本地 loopback 读取一帧就同步写对应 stream 的 OutputStream；Kwik SendBuffer 默认约 50 KiB，S4 Bulk 流控/慢消费阻塞时会挡住后续 S0/S1 帧读取，形成跨流发送 HOL（2D review Medium M3）。
- 五条 stream 共享同一 QUIC Connection 的拥塞控制与 MAX_DATA 窗口，不是五份独立带宽。
- 跨 Stream 没有全局顺序/依赖机制；2D 的 S4 区块、S3 实体、S0 方块更新/状态切换、S1 teleport 有乱序风险。
- 2D 没有按字节的待发送队列上界、过期/等待指标或安全合并。

## 2. WDRR 调度（3.1 / 3.2）

### 2.1 类
- `LsfSchedulingPolicy`：初始权重 S0 100 / S1 80 / S2 60 / S3 30 / S4 10；`quantumBytes = weight × baseQuantumBytes`。base 可配置；核心默认只提供初始值，调优留实机（本轮 3.2 核心默认 base=256 bytes）。
- `LsfDeficitState`：每条 Stream 的待用字节 deficit（有符号 long，允许一次超预算帧后为负并偿还）。
- `LsfScheduler`：`StreamType next(Map<StreamType,Integer> headFrameSizes)` 与 `reset()`；不拥有队列、不做 IO。
- `LsfStreamScheduler`：WDRR 实现，每次调用只选择一个可发送的队首 StreamType；调用者随后取走该队首并写该 stream 的独立 writer。

### 2.2 算法（WDRR 核心，3.2 实现）
1. 无任何非空队列：清空全部 deficit/cursor 并返回 null。
2. 新 round 开始时，对每个非空队列 `deficit[type] += quantumBytes(type)`，空队列 deficit 归零；cursor 从 S0 开始依次访问。
3. 对 cursor 处非空队列，若 `deficit > 0` 且（`deficit >= headBytes` 或 当前只有这一条非空队列），选择它并 `deficit -= headBytes`；cursor 保持在该 stream，下次仍在同 round 中检查下一帧（同样预算内可发多帧）。
4. 若 deficit<=0，或 deficit>0 但 headBytes 大于 deficit 且还有其他非空队列（本轮预算不足），cursor 前进到下一条 stream。
5. 走完 S0→S4 后结束 round；下次调用开始新 round 加 quantum。
6. 单活跃队列：即使队首帧大于 quantum，也允许在 deficit>0 时发一帧使 deficit 转负；随后自动积累若干 round 直到再次 >0。全空闲时 reset。

性质：权重决定每 round 的字节预算比例；小帧按字节公平分配；大帧可在多轮积累后或以负 deficit 发一帧；任何非空低优先级队列不会永久饥饿。预算字节 ≠ 线速保证，QUIC 共享拥塞/流控与网络本身仍决定实际吞吐（Phase 3 只做发送机会选择与队列上界）。

### 2.3 接入点（3.3b 已接入 `MultiStreamRelay`）
- upload 读线程现在只解析本地 Frame 并 `offer` 到五条字节有界队列，不再写 QUIC；硬限拒绝会关闭会话（不丢帧）。
- scheduler 线程用 `LsfStreamScheduler` 从非 flow-blocked 的非空队列中选 stream，将已预编码的 `LsfQueuedFrame` 交给该 stream 的**有界 mailbox**（最多 4 帧 / 1 MiB）；每个 stream 各有一个 writer 线程做阻塞 `write+flush`。mailbox 达上限时对 `LsfFlowController` 标记该 stream blocked，writer 消费后解除，因此一个 stream 的 Kwik 写阻塞不会挡住其他 stream 的 scheduler 准入。**但这不是端到端非 HOL 保证**：若该 writer 持续阻塞，其队列增到高水位后 upload 会停读本地 socket，所有流一起暂停（review H1 已指出并实测）；writer 超过 30s stall watchdog 会调用 fail→remoteAbort（前提 remoteAbort 能解除该写阻塞；测试中有覆写超时的确定性用例）；超时前的持续阻塞仍会让 upload 停读所有流。
- upload 在每流/总队列达到 75% 高水位时暂停读取本地 socket（合作式 TCP 背压，待 writer drain 后由同一 lock 唤醒）；`poll`/writer 成功完成后才允许 early FIN。**默认高水位约 3 MiB/流、12 MiB/总（受配置与 custom limits 影响）**；达到后会连带暂停其他流，非 HOL 只在有界缓冲内成立。
- 2D teardown 仍保持：本地 EOF 是 clean initiator（必须等 queues+mailboxes 全空再 FIN 五个输出）；对端协调五流 FIN 在 500ms grace 内 clean；单流/部分 FIN 超时或异常 → fail。
- **边界**：这是 WDRR 的准入/交接调度，不是严格线速调度：五个 writer 可以同时在不同 Kwik stream 上写，实际 wire interleaving 仍受 Kwik SendBuffer/拥塞控制影响。mailbox 容量、暂停门限和调度 weights 仍需实机/压力调优；目前没有实机或吞吐证据。**H1 高水位问题未改代码**：非 HOL 仅在 mailbox+队列有界缓冲内；超过约 3 MiB/流或 12 MiB/总后 upload 停读所有流。writer 超过默认固定 30s 的 stall watchdog 会通过 fail→remoteAbort 关闭会话（前提 abort 能解除阻塞；无配置项/无动态阈值），所以 H1 的“高水位连带停读”仍在，但不是永久无超时。接收端 ordering 已由 Phase 3.7 relay 接入（见 §3.7）；coalescing 仍未接入。

### 2.3b Phase 4 P1：有界 per-stream spill valve（已实现，默认关闭）

- 以上 §2.3 的 H1 描述在**默认关闭 spill**时仍成立（除先判后放修复）。`QuicConfig` common `[multi_stream_spill]`：`enabled=false`（默认）、`directory="lsf_quic/spool"`、`per_stream_bytes=8388608`、`total_bytes=16777216`；client/server `MultiStreamRelay.pump` 传 `QuicConfig.multiStreamSpillPolicy()`。
- 启用后：upload 先判内存准入（`memoryAdmissible`，不再 offer 后判高水位）；若某流/总内存放不下该帧，则把已编码的 Frame wire bytes 追加到该流有界 spill 临时文件（记录含 12B 头），upload 继续读；每流/全 session 配额有界（记录计入配额）。`spill-refill` 线程按 FIFO 回填内存队列；对一条流一旦有未回填 spill，新帧只能续写 spill 尾部（sticky FIFO），不会越过队列中的老帧；不重分配/不改 sequence、dependency、coalescing、Minecraft pipeline。
- `hasPendingOutbound` 计入 spill：本地 EOF 后必须等 spill+queues+mailboxes 全空才 FIN 五流；失败/正常退出 `finally` 关闭并删除本 session 的 spill 文件（明文临时数据，不恢复）。spill 配额满 → 回退旧行为暂停 upload（不丢帧、不 fail）；磁盘/IO/截断异常 → fail-closed。
- 启用 spill 时 writer watchdog 改为**连接级无进展超时**（任一 writer 完成一帧刷新进度；仍有 pending 且全部流无进展 ≥ timeout 才 fail）；默认关闭时仍是原 per-writer 30s 语义。接收端 dependency timeout 5s 不变。
- 先判后放修复：合法大帧在队列处于 [limit−wire, highwater) 时不再被 `REJECTED_STREAM_LIMIT` 关会话（等待或写入 spill）；原 relay hard-limit rejection 测试改写为 wait 用例；`LsfQueueManager.offer` 直调 rejection 语义保留。
- 边界（未宣称解决）：只承诺 relay 自有内存+磁盘配额；Minecraft→loopback 的 Netty `ChannelOutboundBuffer` 仍可无界（`Connection.send` 不检查 isWritable）；5 流仍共享 QUIC 连接级 MAX_DATA/拥塞控制，入站仍单 localSocket+锁；无 server-wide spill 配额；尚无高负载/多玩家/长时/实机验收。测试：188 tests（35 类）通过，见 `docs/testing-phase4.md` §6.3。

## 3. Backpressure / 队列（3.3）

- `LsfQueueManager`（3.3 纯核心已实现）：五条 per-stream 队列；按**编码后 wire bytes** 计并保留帧数/age 诊断。默认草案每流 4 MiB、总 16 MiB（constructor 可配，要求 total ≥ per-stream；5 条流共享总预算）；`offer` 在超限时返回 REJECTED_FRAME_TOO_LARGE / REJECTED_STREAM_LIMIT / REJECTED_TOTAL_LIMIT 且不修改队列；不静默丢弃。
- `LsfBackpressureController`（3.3 纯核心已实现）：`evaluate(type, frameBytes)` 返回 ACCEPT / DELAY / REJECT；默认高水位为硬上限 75%（可配比例），高于等于高水位或连接不可写→DELAY，投影超硬限或单帧超限→REJECT；调用者不得丢数据。
- `LsfFlowController`（3.3 纯核心已实现）：连接 writable + 每 Stream blocked 状态（`blockStream`/`unblockStream`/`isWritable`）；writer 写阻塞/连接 `MAX_DATA` 受限时暂缓该 stream，不阻塞其他 stream。`LsfQueueManager` 提供 `totalQueuedBytes`、`queuedFrames`、`oldestAgeNanos` 等字节/队龄诊断；**没有自动过期/剔除实现**（`oldestAgeNanos` 主线尚无调用者）。
- 默认 4 MiB/流、16 MiB/总连接是工程草案（并不是 QUIC 窗口值；`MultiStreamRelay` 当前使用 `ProtocolLimits.maxStreamQueuedBytes/maxConnectionQueuedBytes`）；实机调优前不要当性能承诺。`MultiStreamRelay` 现已用这些高水位暂停 upload 读取，并在 `offer` 硬限拒绝时关闭会话；mailbox 1 MiB/4 帧的 flow-block 已接线。**`LsfBackpressureController.evaluate` 的 ACCEPT/DELAY/REJECT 纯决策接口尚无线上调用者**（上传只用其高水位 getter）；未做实机压力验证。

## 4. Sequence 与 Dependency（3.4，已交付纯核心）

### 4.1 Dependency 字段编码（Phase 3 约定，尚未写入发送端）

- Frame v2 的 `dependency` 是 uint32，`0` 仍表示无依赖。Phase 3 约定把**被依赖的目标 Frame** 打包为：bits 31..29 = `StreamType.ordinal()`（0..4）；bits 28..0 = 目标在**同方向**的 per-stream sequence（1..0x1FFFFFFF）。例：依赖 S1 REALTIME 的 seq=7 → `1<<29 | 7`。
- `LsfFrameRef` 封装 `(StreamType, sequence)`：`dependencyId()` 编码，`fromDependency(long)` 解码；非法 stream ordinal（5..7）、目标 seq=0、0 或超 uint32 一律拒绝。目标 sequence > 0x1FFFFFFF 时 `dependencyId()` 直接抛错（**不截断**；发送端不得给这种帧设依赖）。
- Dependency 只在**同一方向的接收序列**内有意义：接收端 S→C 与 C→S 各自维护 tracker；重连/重建必须 reset。目标必须是 sender 已发送的 prior frame；接收端允许目标尚未到达（in-flight），但有界等待。
- **注意：此编码目前只有纯核心+单测；PacketEncoder/Classifier 尚未为任何真实 Packet 设置 dependency，实机仍全部为 0。**把哪些包标依赖（例如 S2 交互→S1 位置）是下一步接线工作，不能在未做前声称跨流依赖已生效。

### 4.2 `LsfSequenceTracker`（已实现）

- 每条 Stream × 方向（OUTBOUND / INBOUND）独立 next 值，初始 1；`reserveOutbound` 返回旧值并推进；`acceptInbound` 仅 ACCEPTED 时推进。
- `acceptInbound` 返回 ACCEPTED / DUPLICATE（小于 expected）/ OUT_OF_ORDER（大于 expected）/ INVALID_SEQUENCE（0 或 >0xFFFFFFFF）；后三者都不推进状态，由上层关闭会话。
- 两侧 wrap 都是 0xFFFFFFFF→1，0 永不出现；`setNext` 仅用于测试/受控 reset；`reset(stream)`、`reconnect()` 重置。`LsfStreamContext` 的 2D 序列仍独立存在，尚未改为委托本 tracker。

### 4.3 `LsfDependencyTracker`（已实现）

- `await(frame, dependency, nowNanos)`：dependency=0 或目标已在有界 delivered history → READY；否则检查自依赖/重复等待/循环/等待数上限后登记，返回 WAITED。
- 循环检测沿 pending 依赖链（A→B→…）找到自身时抛 `IllegalArgumentException`，不改 pending；自依赖/非法编码同样立即拒绝。依赖目标缺失（尚未到达）则等待；超时由 `expire(now)` 返回并移除；`cancel(frame)` 可取消单个等待。
- `satisfy(target, now)` 记录已交付并返回因它变为 ready 的等待者；等待者移除 pending 后由调用者交付并再次 satisfy，实现级联。已交付历史默认上限 `maxPendingFrames`（这是有界缓存，旧目标会被逐出）。`LsfPacketOrderingManager` 另外维护每流 `deliveredCount` 已交付水位，作为“目标是否已交付”的权威判定，因此 tracker 历史逐出后队列中旧目标的依赖仍正确满足（B1 修复，Phase 3 收尾复审）。**不要仅依赖 tracker 的 `isSatisfied`/`isDelivered` 判断旧目标**；tracker 的缓存只用于其 waiter 生命周期。
- 上限/超时来自 `ProtocolLimits.maxPendingFrames` 与 `maxDependencyWaitMs`（默认 4096 / 250 ms，仅测试起点，不是生产建议）；可通过构造函数注入更小值。`reset()` 清空等待、历史与所有状态（重连）。

### 4.4 `LsfPacketOrderingManager<T>`（已实现）

- 接收端纯状态机：`submit(frameRef, dependency, payload, nowNanos)` 先校验 dependency 编码与**同 Stream 目标必须严格小于本帧 sequence**（自依赖/未来同流目标立即抛错），再通过 `LsfSequenceTracker.acceptInbound` 校验序号；然后进入每条 Stream 的 FIFO 等待队列。
- 只允许每条 Stream 的队首登记 dependency；被阻塞队首之后的同流帧即使 dependency=0 也必须继续排队，从而保持同 Stream 的顺序不被绕过。
- `drain` 在无阻塞帧时按序释放：对于每个 Stream 的队首，如果 dependency=0 或已满足即交付，并 `satisfy` 本帧；交付顺序可能跨 Stream（返回列表就是安全执行顺序）。依赖刚被满足的队列会在同一轮/下一轮 release。
- `pendingFrames` 超过 limits.maxPendingFrames 时在下一次 submit 抛 `OrderingException`（不接受新帧）；重复/缺号序号、invalid dependency、循环、等待超时同样抛 `OrderingException`。**任何 OrderingException 都表示调用者必须关闭/重置会话**，不可跳过失败帧继续；`reset()` 清空队列、序列期望、dependency 状态（重连）。
- `checkTimeouts(nowNanos)` 可单独检查超时；超时后仍保留未交付队列，调用者应关闭/重置。

### 4.5 尚未完成（不得声称已验收）

- Phase 3.7 已接线上：`LsfStreamRouter` 为 outbound hot 流（S0/S1/S2）写上一已分配 hot 帧 dependency（同流跳过）；`MultiStreamRelay` 的 download 线程在 `inboundWriteLock` 内调用共享 `LsfPacketOrderingManager` 并按其交付列表写 local socket（与 `LsfFrameInboundHandler` 的 context sequence 验证兼容；初始数据从 seq 2 起用 `primeInboundStream` 对齐）。范围是 S0/S1/S2 hot 流因果链（覆盖同 tick S0 先决）；S3/S4 与 hot 流间、epoch/chunk 依赖仍未解决。
- 未把 `LsfStreamContext` 的现有序号检查迁移/委托给 tracker；两者目前并存（2D context 仍在线上工作，纯核心未影响它）。
- Phase3 研究快照时尚无真实 Packet dependency；此后 Phase3.7 §3.7 已接 S0/S1/S2 hot 因果链并双向实机验证（S3/S4 与 hot 流之间仍未表达），高负载/性能验收仍未完成。

## 5. 安全 Packet Coalescing（3.5，已交付纯核心）

### 5.1 语义白名单（deny-by-default）

- `LsfPacketSemantics` 枚举显式定义可覆盖快照类别：PLAYER_POSITION_SNAPSHOT、PLAYER_POSITION_ROTATION_SNAPSHOT、PLAYER_ROTATION_SNAPSHOT、ENTITY_POSITION_SNAPSHOT、ENTITY_POSITION_ROTATION_SNAPSHOT、ENTITY_ROTATION_SNAPSHOT。攻击、交互、使用物品、传送确认、一次性操作和有先后关系的状态变更不属于这些类别，**永不登记**。
- `LsfPacketSemanticRegistry`：精确键 = `packetClass` 的 Class 身份 + Direction + ProtocolState，值为明确语义。子类、同名类、类似类名都不匹配；**不使用 contains('Move')/contains('Position') 或 class 名称字符串启发式**。未登记 = 不可合并。
- **当前 registry 默认为空，没有任何生产 Packet 注册**：本轮只交付白名单/策略/缓冲语义与测试，不把任何真实 MC Packet 标为可合并。接入时必须逐个类验证 payload 语义与 vanilla 行为后再注册。

### 5.2 `LsfCoalescingPolicy`（已实现）

- 仅当 queued 与 incoming 的 StreamType、精确 packetClass、Direction、ProtocolState、slotKey 全部相同，且 registry 查到的语义都存在并相等时返回 true；否则 false。slotKey 由语义层明确给出（如 player、entity:42），不从类名猜。
- 即使两个不同类登记为同一语义枚举，也因精确 Class 必须相同而不可互相替换。

### 5.3 `LsfPacketCoalescer<T>`（Phase 3.7 已接 outbound pre-sequence staging）

- 只拥有**尚未分配 Frame sequence 的 staging 队列**（按 StreamType 分区）；`offer(descriptor, payload, now)` 只会尝试替换该 Stream 队列的**队尾**，条件由 policy 判定。
- 只替换队尾保证不会跨过中间包/攻击/交互/其他 slot 移动新状态，也不会改变已排队顺序；不匹配或未登记的操作一律 APPENDED，**不丢弃**。替换成功后队尾保留同一位置，payload/时间戳更新，旧快照被替代。
- `poll(type)` 之后该包离开 staging，永不再参与合并（sent 不可召回）；`reset()` 清空。提供 pending/peekTail 诊断。
- **关键接线约束**：合并必须在 Frame sequence 分配之前完成；一旦已经分配到 Frame/进入 QUIC 队列，删除旧帧会制造同流 sequence gap。Phase 3.7 `LsfFrameOutboundHandler` 已实现 staging：只对 exact ClientboundMoveEntityPacket.Rot 候选入队，slotKey=entityId+onGround，非候选先 flush；同 turn 同槽 tail 替换后只分配一个 sequence；pending 默认容量1024（handler32）。仍无真实高频合并证据。
- **实测范围**：纯 Java 单测覆盖：未登记但类名含 Move/Position 的包绝不合并、攻击/交互类不可合并、中间非合并操作打断队尾合并且不丢失、不同 slot/stream 不合并、poll 后不可替换、精确 Class/方向/state/语义匹配、reset。没有真实游戏 Packet 注册，也没有实机验证。

## 6. 验收与边界（§5.7）

- 目标（部分未达成/未验收）：WDRR 调度正常、低优先级不永久饥饿、Realtime 不被 Bulk 长阻塞（**默认仅限有界缓冲内，见 H1；Phase 4 P1 启用 `multi_stream_spill` 后单流内存高水位转有界 spill，配额满仍回退暂停；高负载/实机未验收**）、队列有字节上限、背压正常、合并走语义白名单、不可合并操作不丢失、Sequence 校验（核心已有）、跨 Stream 依赖（未接线）、高负载游戏状态一致（未验收）。
- 非目标/本阶段不做：Phase4 的连接恢复、复杂 TLS/安全全项；WDRR 不承诺真实带宽比例或比 TCP 快。
- 当前已接入 WDRR/队列/背压/flow 到 `MultiStreamRelay` 的 upload→scheduler→per-stream writer 路径（3.3b）；没有接入 QUIC 级非阻塞发送 API、coalescing、连续 MAX_DATA 事件或高负载/长时/多玩家验证；接收端 ordering 已在 Phase 3.7 接入 hot 流因果链（见 §3.7）。**不能宣称线速 WDRR 公平性、整体性能或背压已完成验收**。H1（默认配置）：持续阻塞 writer + 高水位会停读全部 upload；writer 有默认 30s stall watchdog（fail→remoteAbort，必要前提是 abort 能解除 writer 阻塞），在超时前仍全部停读，不能称为严格非 HOL。Phase 4 P1 已实现默认关闭的有界 per-stream spill valve（§2.3b）：启用后解除 relay upload 的单流高水位连带停读（直到 spill 配额），spill 模式 watchdog 改连接级无进展；仍未做高负载/多玩家/长时/实机验收。

## 7. 已交付纯核心（3.2 + 3.3 + 3.4 + 3.5，2026-12-20 晚）

- **3.2 调度**：`top.lsfstudio.quic.scheduler.LsfSchedulingPolicy`、`LsfDeficitState`、`LsfScheduler`、`LsfStreamScheduler` 纯 Java 核心；7 个单测覆盖默认权重、每权重字节预算、多帧轮转、单活跃大帧进度、低优先级不饥饿、空队列复位、reset。
- **3.3 队列/背压/flow 核心**：`top.lsfstudio.quic.backpressure.LsfQueuedFrame`、`LsfQueueManager`（4 MiB/流、16 MiB/总草案默认；encode-on-offer；按字节计数/限额）、`LsfBackpressureController`（高水位 75%）、`LsfFlowController`（连接+单流 writable/blocked）；9 个单测覆盖 FIFO/字节释放、每流/总超限拒绝不改状态、超大帧拒绝、水位 DELAY、硬限 REJECT、不可写 DELAY、flow 状态、clear/age。
- **3.3b 接线（本轮）**：`MultiStreamRelay.pump` 的 upload 已改成 queue-only reader（高水位 75% 合作式暂停、硬限拒绝关会话）；scheduler 线程用 WDRR 选择非 blocked 队首；每 stream 独立 writer；mailbox 4 帧/1 MiB 满则 flow.block，写完后解除；本地 EOF 先等 queues+mailboxes 全空再关闭五个输出，writer 仅当 localInputDone 且全局 outbound 清零才退出（避免 EOF 期间 scheduler 还没交接完就退出 writer 的竞态）。新增 relay 测试：BULK writer 被人为阻塞时 REALTIME 仍能被写出并读到；本地 EOF + BULK 仍阻塞时排队的 REALTIME 也能在解除后写完且 teardown clean。既有 3 个 2D teardown 测试仍通过。
- **未接入/未验证**：没有使用 Kwik 非阻塞 API 或真实 MAX_DATA/可写事件；每 stream writer 并行写，WDRR 只是准入/交接顺序（非严格线速）；无实机、长时间、多玩家、单流大量积压或高丢包验证；Phase 3.7 已接 S0/S1/S2 hot 流因果链（sender+relay receiver）；coalescing、S3/S4与hot流间和 epoch/chunk 依赖仍未接线上，严格验收仍无。
- **3.4 补充（Phase3 历史快照）**：`top.lsfstudio.quic.ordering.LsfFrameRef`、`LsfSequenceTracker`、`LsfDependencyTracker`、`LsfPacketOrderingManager<T>` 纯核心与 17 个单测；当时不在线上路径。Phase3.7 §3.7 已把 ordering manager 接 relay 入站并让 sender 写非零 dependency。
- **3.5 补充**：`top.lsfstudio.quic.coalescing.LsfPacketSemantics`、`LsfPacketDescriptor`、`LsfPacketSemanticRegistry`、`LsfCoalescingPolicy`、`LsfPendingPacket<T>`、`LsfPacketCoalescer<T>` 纯核心与 10 个单测；registry 无生产注册，未接线上 staging/sequence。

## 3.7 Phase 3.7 真实依赖 pilot（已验证）

- outbound `LsfStreamRouter.newOutboundPacketFrame`: 对 hot 流（CONTROL/REALTIME/INTERACTION）新帧，记录上一个已分配 hot 帧 `lastHotOutboundFrame`；若跨流则 `dependency=prev.dependencyId()`，同流跳过但更新；ENTITY/BULK 不设置。29-bit 目标不可编码时 fail-closed 抛错。本链恢复 S0/S1/S2 原始发送顺序，覆盖同 tick S0 先决。
- receiver `MultiStreamRelay.pump`: 每条 download 线程从 seq 2 开始（`primeInboundStream`，handshake seq1 已消费）；`inboundWriteLock` 内 `submit` + 写 localOut，避免另一线程看到依赖已满足后抢写；timeout watchdog 每25ms `checkTimeouts`，未解决依赖5s→fail；全部 remote EOF 仍有 pending 且非 local EOF → fail。
- 适用边界：仅 hot 流因果链，**不声称** S3/S4 与 hot 流之间、epoch、chunk 或完整游戏结果安全；coalescing 见 §3.8。
- 实机：2026-12-21 01:38–01:39（初版 S2→S1 单边试点，后续 hot 链变更新版需重跑）offline isolated Youer 25570，dev client /3，W+left click(ServerboundSwingPacket)→Disconnect；server relay `inboundOrderedFrames=160, inboundDependencyFrames=1`、INTERACTION inFrames=1；client relay 同时 clean；证据 `docs/evidence/phase3.7-dependency-wire-smoke.log` + `.png`。

## 3.8 Phase 3.7 Rot pre-sequence coalescing（已接）

- `LsfCoalescingRuntime` 唯一注册 exact `ClientboundMoveEntityPacket.Rot` + CLIENTBOUND PLAY → ENTITY_ROTATION_SNAPSHOT；纯单测无 MC class 时为空 deny（真实 runtime load 时 size=1）。
- `PacketEncoderMixin`/`LsfPacketPipeline` HEAD 记录 exact class candidate；`LsfFrameOutboundHandler` 从 encoded payload 构造 slotKey `entity:<id>:ground:<0|1>`，只把候选放入 `LsfPacketCoalescer` staging；flush 才分配 sequence。非候选先 flush pending；不同 entity/onGround 或 intervening 操作不合并；旧/新 ChannelPromise 聚合到最终帧。
- `LsfPacketCoalescer` maxPendingFrames=1024 默认（可调），容量满新 append fail、同 tail replace 允许；handler=32 满先 flush。
- 范围/限制：只影响 Rot 绝对角表现快照；不涵盖 Pos/PosRot 差分链；同 turn 内连续同槽才可合并，真实收益/实机合并证据仍待验证。