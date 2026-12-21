# Phase 3 最终补验 — 确定性集成/验收测试

> 日期：2026-12-22（Asia/Hong_Kong）  
> 基线：`main` `f1c8f99`（203 tests / 37 suites）；功能提交 `c8fe885`；随后按 lead 指示合并当时最新 `main` `ef85b3b`（Phase 4D/4E/4F/5 等）  
> 分支：`feature/p3-final-team`，独立 worktree `.worktrees/p3-final`（未 push）  
> 本轮新增：**6 个测试类 / 16 个测试**（另 1 个包内测试 harness）  
> 全量结果：在 `f1c8f99` 上 clean 全跑 **219 tests / 43 suites**；合并 `ef85b3b` 后全量 **287 tests / 55 suites**；均 0 failures / 0 errors / 0 skipped（见 §7）  
> **结论边界：补验通过 ≠ Phase 3 全量验收。** 严格线速 WDRR、真实 Kwik/网络拥塞与延迟、真实游戏内 coalescing 收益、S3/S4 语义依赖、端到端无 HOL 均未证明，逐项见 §6。

本文件只记录本轮补验新增的确定性测试、实测数字、明确边界与未完成项。历史 Phase 3 / 3.7 证据仍见 [testing-phase3.md](testing-phase3.md)；本文件不修改 README 或 `docs/testing-phase4.md`。

## 1. 改动范围

### 1.1 生产代码：仅增加 package-private 可观测挂点（无协议/调度语义变更）

| 文件 | 改动 | 说明 |
|---|---|---|
| `src/main/java/top/lsfstudio/quic/bridge/MultiStreamRelay.java` | 新增 `SchedulerHandoff` / `WriterCompletion` / `RelayProgressObserver`；新增 10 参 progress-observer convenience 与 11 参 master 两个 package-private `pump` 重载（合并 `ef85b3b` 后 master 同时接收 `Consumer<SpillMetrics> spillObserver`、`RelayProgressObserver progressObserver`、`LsfConnectionMetrics diagnostics`；原有 public/package-private 重载以 `null` 转调） | `RelayProgressObserver` 的 `onSchedulerReady` / `onUploadEof` / `onSchedulerHandoff` / `onWriterCompleted` 均在 relay 锁之外调用；生产调用方传 `null`。`DEFAULT_WRITER_STALL_TIMEOUT`、`RELAY_DEPENDENCY_TIMEOUT_NANOS` 仅放宽为 package-private 供测试读取常量。**Phase 5 `relayDiagnostics` 的 `recordScheduled` / `recordOutboundWritten` / `recordInboundDelivered` 调用全部保留**（见 §7.3）。 |
| `src/main/java/top/lsfstudio/quic/bridge/MultiStreamRelay.java` | 调度线程循环从“整段 `synchronized(lock)` 内连续交接”改为“每次交接后释放并重新获取锁，可选 observer 在锁外调用” | 选择/`scheduler.next`/deficit 扣费/`queues.pollEntry`/mailbox 入队/flow-block/notify 逻辑逐行保留。**这是锁粒度变化**：使测试能门控调度线程而不阻塞 writer，生产路径也会经过新的循环结构；全量 219 tests 回归通过，但**未做性能/竞争压力计量**，不宣称性能等价已测。 |
| `src/main/java/top/lsfstudio/quic/connection/LsfFrameOutboundHandler.java` | 新增 3 个 handler 内计数（`stagedOffers` / `replacedOffers` / `emittedFrames`）及 package-private `CoalescingCounters coalescingCounters()` | 只在 `stage()` 接受/替换时及 `flushPending()` 实际 `ctx.write` 时计数；不改变 staging/flush/promise/容量行为。 |

未修改任何调度权重、mailbox/高水位/硬限、依赖 29-bit 编码、Rot 注册/slotKey、spill 或协议行为；未改 README、`docs/testing-phase4.md`、`docs/testing-phase3.md`。

### 1.2 新增测试与 harness

- `src/test/java/top/lsfstudio/quic/scheduler/Phase3WdrrCoreAcceptanceTest.java`（4 tests）
- `src/test/java/top/lsfstudio/quic/bridge/Phase3WdrrRelayAcceptanceTest.java`（3 tests）
- `src/test/java/top/lsfstudio/quic/bridge/Phase3DependencyRelayAcceptanceTest.java`（2 tests）
- `src/test/java/top/lsfstudio/quic/ordering/Phase3DependencyBoundaryAcceptanceTest.java`（2 tests）
- `src/test/java/top/lsfstudio/quic/connection/Phase3CoalescingAcceptanceTest.java`（4 tests）
- `src/test/java/top/lsfstudio/quic/bridge/Phase3BackpressureAcceptanceTest.java`（1 test）
- `src/test/java/top/lsfstudio/quic/bridge/Phase3RelayHarness.java`（包内 harness：真实 loopback TCP 本地 socket pair + 五条 Piped 远端 reader + 可阻塞/记录整帧 wire bytes 的 `RecordingOutput`）

## 2. Phase 3A — WDRR 权重与准入公平性

### 2.1 纯核心确定性验收（`Phase3WdrrCoreAcceptanceTest`）

`defaultPolicyYieldsExactWeightedByteWindowsForUniformFramesAndNeverStarvesBulk`：

- 使用真实 `LsfSchedulingPolicy.initial()`（100/80/60/30/10，base=256），固定 2560-byte Frame（= 10×base，一次 quantum 正好整除）。
- 两个独立 scheduler 各调用 280 次（10 个完整 round，每 round 28 次交接），逐项相同，**交接顺序完全确定**。
- 每 round 精确顺序：CONTROL×10 → REALTIME×8 → INTERACTION×6 → ENTITY×3 → BULK×1。
- 每 round 字节窗口：CONTROL **25600**、REALTIME **20480**、INTERACTION **15360**、ENTITY **7680**、BULK **2560**，合计 **71680**；比例即 100:80:60:30:10。
- 10 round 累计交接次数：100 / 80 / 60 / 30 / 10；高权重机会严格更多；BULK 每 round 固定一次，相邻间隔恰 28 次交接，**无饥饿**。

`unequalFixedFrameSizesConvergeToWeightProportionalByteSharesWithBoundedGaps`：

- 五条流均持续 backlog，固定但各不相同的 Frame 大小：CONTROL 512、REALTIME 320、INTERACTION 768、ENTITY 129、BULK 3000（BULK 帧大于其 2560 quantum）。
- 14000 次调用（scheduler 接受的头大小始终非零，纯核心不经过 relay flow-block）的确定性结果：

| Stream | weight | 期望字节占比 | 实测字节占比 | 实测调度字节 | 实测交接次数 |
|---|---:|---:|---:|---:|---:|
| CONTROL | 100 | 35.714% | 35.756% | 1,845,760 | 3605 |
| REALTIME | 80 | 28.571% | 28.565% | 1,474,560 | 4608 |
| INTERACTION | 60 | 21.429% | 21.424% | 1,105,920 | 1440 |
| ENTITY | 30 | 10.714% | 10.711% | 552,894 | 4286 |
| BULK | 10 | 3.571% | 3.545% | 183,000 | 61 |

  合计 5,162,134 字节；每流与期望权重占比的误差 < 0.1 个百分点；断言每流最大未调度间隔 < 1000 次交接（无永久饥饿）。注：这是**调度字节**，不是网络发送字节。

`oversizedBulkFramesAccumulateBudgetOverRoundsAndAreNotStarved`：

- 其他流固定 100-byte 帧，BULK 固定 **10000-byte** 帧（约 3.9 个 BULK quantum）；15000 次调用中 BULK 被服务 **5 次 / 50000 字节**（最大间隔 2768 次交接），CONTROL/REALTIME/INTERACTION/ENTITY 分别 5632/4505/3246/1612 次，证明大帧通过跨 round 积累预算最终被服务，不是永久饥饿。
- 该测试不宣称大帧低延迟：大帧使 BULK 的最坏等待明显长于小帧（本窗口 2768 次交接）。

`singleActiveOversizedStreamKeepsMakingProgressAcrossRepeatedCalls`：只有 BULK 一条流且头 100000 bytes 时，连续 5 次 `next()` 均返回 BULK（允许 deficit 转负，靠后续 round 补回）；`reset()` 后再调用仍从新预算开始。

### 2.2 Relay 接入后的确定性交接顺序（`Phase3WdrrRelayAcceptanceTest`）

`relaySchedulerAdmitsExactWeightedRoundsWhenWritersKeepUp`：

- 真实 `MultiStreamRelay.pump` 的 upload（loopback TCP）→ `LsfQueueManager` → scheduler 线程 → 每流 4 帧 mailbox → 每流独立 writer 线程；远端 QUIC OutputStream 由 `RecordingOutput` 代替，记录实际整帧 wire bytes。
- 固定行为：upload 完所有帧后经 observer 门控才允许第一次调度；每次 handoff 只放行对应 writer 的 1 次写，等待其 write+flush+mailbox poll 的 completion 后才允许下一次 handoff（staged 1 frame at a time）。
- 5 流 × 40 帧 = **200 次 handoff**：逐次断言 `frameBytes == 2560`、`mailboxFramesAfter == 1`；**前 56 次 handoff（2 个 round）逐项等于** `[CONTROL×10, REALTIME×8, INTERACTION×6, ENTITY×3, BULK×1] × 2`；两轮字节窗口均精确为 25600/20480/15360/7680/2560、合计 71680。
- 在该锁定 writer 行为下，200 次 writer completion 的流顺序与 handoff 流顺序逐一相同；五条输出分别解码 40 帧，sequence 2..41 连续、payload 与发送模板完全一致、无丢失/重复，最后 clean teardown 不调用 remoteAbort。
- **限制**：门控使并发 writer 被串行化；它证明的是 **relay 接线下 scheduler 准入/交接顺序与每窗口字节数与策略一致**，不是并发 writer 实际发送顺序，更不是 Kwik 网络层 WDRR、拥塞或吞吐。

### 2.3 准入公平性的真实边界：writer 阻塞时权重不保持（重要）

`fullyBlockedWritersAdmitFourPerStreamByMailboxCapNotByWeight`：

- 五条流各 8 帧，全部 writer 被门控阻塞；scheduler 在全部入队后才开始。
- 确定性前 20 次 handoff 精确为：`C,C,C,C, R,R,R,R, I,I,I,I, E,E,E, B, E, B,B,B`（mailbox 深度依次 1,2,3,4…）。每流**恰好 4 次准入** = `MAILBOX_MAX_FRAMES`；而权重 round 的 28 帧窗口应是 10/8/6/3/1。
- 原因：writer 阻塞使 mailbox 满 → `flow.blockStream` → scheduler 的候选 map 不含该流 → `LsfStreamScheduler.next` 把缺失流当作空队列并**重置其余 deficit**。因此**在 writer 阻塞窗口内，准入分布由 mailbox 容量上限主导，而不是 WDRR 权重**。ENTITY 的 quantum 在 3 次准入后用尽，BULK 的 1 次准入插入在 ENTITY 第 4 次之前，正体现该机制。
- 释放全部 writer 后，40 帧全部按每流 FIFO 写出（sequence 2..9、payload 精确），clean teardown；不丢帧、不误杀会话。
- **不得声称**“阻塞 writer 下准入仍按权重公平”。可辩护的结论仅是：权重公平性在纯核心且所有流始终可调度时成立；flow-block 是保护其他流的容量边界，会牺牲阻塞流当轮剩余 quantum；无永久饥饿/无丢失由释放后全量 FIFO 交付与核心有界 gap 测试证明。

`blockedControlWriterDoesNotStopLowerStreamsWhileBelowHighWatermark`：

- 最高权重 CONTROL 的 writer 在首次 write 阻塞；先发 6 帧 CONTROL，再发 REALTIME/INTERACTION/ENTITY/BULK 各 10 帧。
- 在 CONTROL writer 持续阻塞期间，后四条流各自 10 帧全部写出；CONTROL mailbox 停在 4 次 handoff（admission cap），其 2 帧仍在队列；低于高水位不触发 upload 全停。
- 释放 CONTROL 后 46 帧全部完成（CONTROL 6 帧 + 其他各 10 帧，逐流 sequence 2..N / payload 精确），clean teardown。

### 2.4 Phase 3B 严格 WDRR 与真实拥塞：未验证

本轮**没有**也**不能从上述测试推出**：每条流实际写入等待、Kwik writer 阻塞时间、实际发送字节、QUIC 拥塞状态、RTT、packet 排队延迟、尾延迟、不同流在线速/丢包/拥塞下的公平性。上述全部是 loopback + 内存 RecordingOutput 的确定性调度/准入证据；调度交接顺序不能冒充网络线速公平。

## 3. Phase 3C — Dependency 扩展

### 3.1 S0/S1/S2 因果链：真实 Router 标签 → Frame wire → Relay 接收 ordering

`Phase3DependencyRelayAcceptanceTest.hotChainFromRouterDeliversInAllocationOrderAcrossReorderedStreamsWhileS3S4StayIndependent`：

- 用真实 `LsfStreamRouter.newOutboundPacketFrame` 按 12 次分配顺序生成：C2(首 hot) → E2 → R2(dep C2) → I2(dep R2) → B2 → C3(dep I2) → C4(同流无 dep) → R3(dep C4) → E3 → I3(dep R3) → R4(dep I3) → C5(dep R4)。逐项断言 router 写出的 dependency 编码（跨流 link，同流跳过；S3/S4 dependency=0）。
- 把这些实际 Frame 逐帧编码写入真实 `MultiStreamRelay.pump` 的五条 remote reader，**故意按重排的流到达顺序**：先 INTERACTION#2/#3（等待）→ ENTITY#2（立即交付并读取验证）→ REALTIME#2..#4 → BULK#2（立即交付并读取验证）→ CONTROL#2..#5（释放整条因果链）→ ENTITY#3。
- 本地 socket 读回 12 帧：全部各出现一次且与分配 Frame 相等（dependency 字段原样经 wire 保持）；**hot（S0/S1/S2）交付子序列严格等于分配顺序 C2,R2,I2,C3,C4,R3,I3,R4,C5**，即使 S2/S1 先到也不得越序；clean teardown、无 timeout/abort。
- **S3/S4 边界**：E2、B2 在 hot 链尚未释放时就被交付（dependency=0，不被 pending hot 阻塞）。这证明“当前实现中 S3/S4 不在 hot 因果链中”，**不证明把 S3/S4 与 hot 流随意重排是游戏状态安全的**。Phase 3C 仍未做 S3/S4↔hot 流依赖：没有基于真实 Packet 语义的依赖分类表新增项（chunk 生命周期、玩家进出世界、维度切换、传送、实体交互等均未接），也未新增 epoch 字段/Chunk 生命周期依赖或完整游戏状态一致性验证。按路线要求“无法安全表示的复杂依赖，宁可暂时留在同一 Stream”，本轮不为 S3/S4 添加任何跨流 dependency。

### 3.2 Timeout 失配（5 s vs 30 s）：可稳定复现

`receiverDependencyTimeoutAtFiveSecondsPrecedesThirtySecondWriterStallBudget`：

- 直接读取生产常量：`MultiStreamRelay.RELAY_DEPENDENCY_TIMEOUT_NANOS = 5 s`，`DEFAULT_WRITER_STALL_TIMEOUT = 30 s`，差值 **25 s**；断言 `5s < 30s`。
- 用生产 5 s 超时的 `LsfDependencyTracker` + `LsfPacketOrderingManager` + 逻辑时钟（无 sleep）：t0 时让 S2#2(dep R2)、S1#2(dep C2) 先到并等待；`checkTimeouts(t0+5s-1ns)` 仍等待（pending=2）；`checkTimeouts(t0+5s)` 抛 `OrderingException`（fail-closed，pending 仍 2，调用方必须 reset）。
- 即：**若发送端某 hot stream 的 writer 被卡 5 s（含）到 30 s 之间，接收端会在 5 s 先判依赖超时失败整个会话，而发送端 30 s writer stall watchdog 仍认为健康**。这是确定性的逻辑时钟复现；既有 `MultiStreamRelayTest.unresolvedInboundDependencyTimesOutAndFailsClosed` 另以真实 5 s 墙钟验证 relay watchdog fail→abort。
- 结论：**Medium 风险仍开放**（硬编码、不可配置、与 30 s stall 预算不对齐）；本轮只固定复现与边界，不修改超时常量/策略，也不宣称已对齐。Fail-closed 至少不会错序/静默丢帧，但属于可用性取舍。
- reset 后重新 prime，fresh S1 target 可正常释放新连接的 S2 等依赖；证实超时失败后不能复用同一个 ordering 状态。

### 3.3 Reconnect / epoch 隔离与默认 250 ms 边界

`Phase3DependencyBoundaryAcceptanceTest`：

- `resetIsolatesReconnectEpochsOldWatermarksAndOldPendingWaiters`：旧连接已交付 R#2 且遗留 pending I#3；`reset()` 后 pending/deliveredHistory 清空、每流 deliveredCount=0、expectedInbound=1；重新 prime(2) 后，新连接的 I#2 依赖旧数值目标 R#2 必须等待（旧 epoch 的 delivered 水位**不能**满足新连接依赖），直到新 R#2 到达才一起交付；旧 pending waiter 不复活。
- `defaultDependencyTimeoutBoundaryIsExactAt250MsAndFailsClosedThenResetRecovers`：`ProtocolLimits.PACKET_TRANSPORT.maxDependencyWaitMs=250 ms`，在 t0+250ms-1ns 仍等待、t0+250ms 精确抛，reset+prime 后新依赖恢复可交付。

## 4. Phase 3D — Rot pre-sequence coalescing 的 staged/replaced 与收益

新增 `Phase3CoalescingAcceptanceTest` 直接运行真实 `LsfFrameOutboundHandler` + `EmbeddedChannel`：以 dummy exact class（单测 classpath 无 Minecraft 类）和注入 policy 注册 `ENTITY_ROTATION_SNAPSHOT`，经 `LsfOutboundRouting` 写入 Rot candidate hint，读取 `coalescingCounters()` 得到**实际 handler 的 staged/replaced/emitted 计数**。

### 4.1 同 turn 16 个同槽 Rot：实际 staged/replaced 与确定性节省

`sixteenSameSlotRotSnapshotsInOneTurnStageReplaceOnceAndSaveMeasuredWireBytes`：

- 同一 entityId=42 / onGround=false 的 16 个连续 Rot 写入（最后一个是 yRot=100,xRot=77）。首帧后：`stagedOffers=1, replacedOffers=0, emittedFrames=0`，promise 未完成、无 outbound；16 个全部写入后（`runPendingTasks()` 之前）：**stagedOffers=16、replacedOffers=15、emittedFrames=0**，所有 16 个 promise 均未完成，outbound 为空。
- `runPendingTasks()` 一个事件循环 turn 后：`emittedFrames=1`，仅 1 个 ENTITY Frame，**sequence=2**（16 个快照只分配 1 个 sequence），payload 为最后/最新快照；16 个原始 promise 全部 success；再写下一帧 ENTITY 得 sequence=3（无 gap）。
- 实测节省（该合成 burst）：

| 指标 | 合并前（若各自成帧） | 合并后 | 节省 |
|---|---:|---:|---:|
| Frame 数 | 16 | 1 | 15 帧（replaced=15） |
| payload 字节 | 16 × 5 = 80 | 5 | 75 |
| Frame wire 字节（含 15-byte header） | 16 × 22 = 352 | 22 | **330** |

  该节省是 handler 层实际 `FrameCodec` 编码字节，不是网络传输耗时/CPU 收益。

### 4.2 窗口很窄、无串槽、容量有界

- `sameSlotSnapshotsInSeparateEventLoopTurnsAreNotCoalesced`：同槽两个 Rot 分处两个 event-loop turn（各 `runPendingTasks` 一次）→ staged=2、**replaced=0**、emitted=2，sequence 2/3；证明仅同 turn 可合并，现实游戏每 tick 分批到达的 Rot 很可能不合并。
- `differentSlotsAndInterveningOperationAreNotReplacedAndCountersStayExact`：42→42（replace）→43（append）→42（append，绝不跨 43 合并）→普通 ENTITY 操作：staged=4、replaced=1、emitted=3；flush 后序 2/3/4 为 42 最新、43、42 后到，操作帧序 5 完整保留；所有 promise success。不同 entity/不同 onGround 不串槽（另见既有 `LsfOutboundCoalescingTest`）。
- `handlerStagingBoundOf32FlushesInsteadOfDroppingAndNeverGapsSequence`：32 个不同 entityId 的 Rot staged（handler `MAX_STAGED_FRAMES=32`），第 33 个到来触发 `flushPending` 先发 32 帧（staged=33、emitted=32）再把第 33 个放入下一 turn（最终 emitted=33）；全部 33 帧 sequence 2..34 连续、payload 逐一对应、所有 promise success、不丢帧。

### 4.3 收益声明边界（不夸大）

- 上述 staged/replaced 与字节节省是**单测内合成 burst**（同一 turn 16 个连续同槽 Rot）的真实 handler 行为。测试 classpath 没有 Minecraft 类：使用 dummy exact class + 注入 registry；生产 `LsfCoalescingRuntime` 的 exact binary name 注册形状由既有 `LsfCoalescingRuntimeTest`/online smoke 日志佐证，但**不是**真实 MC Rot class 的自动化端到端。
- 既有 online smoke（[testing-phase3.md](testing-phase3.md) §11）在 solo superflat 真实会话中**未观察到任何 staged/replaced**；本轮没有运行游戏/服务器（按任务要求），因此**真实游戏负载下 staged/replaced 频率与净收益仍未证明**。
- **staging 延迟**：逻辑上是到下一 event-loop turn 才分配 sequence/flush（测试断言 flush 前无 outbound），未测真实墙钟毫秒；**CPU 开销**未做基准（无与 baseline 的对照）；因此不能声称“收益大于额外处理成本”。
- 结论：保留为**低收益可选优化**（只注册 exact `ClientboundMoveEntityPacket.Rot`，只在同 turn 连续同槽 tail 替换；不注册 Pos/PosRot/ServerboundMovePlayer），不把它计入 Phase 3 全量验收的“性能收益已证”。

## 5. Phase 3E — Backpressure 跨流隔离

### 5.1 本轮新增：spill 实际启用下，阻塞 BULK 不挡后续 INTERACTION 操作型 Packet

`Phase3BackpressureAcceptanceTest.spillEnabledBulkBacklogDeliversLaterInteractionOperationIntactWithoutLoss`：

- 小限额 `ProtocolLimits(1024,1000,4096,2400,1200,250)`；`LsfSpillPolicy.enabled(spillDir, 64 KiB, 128 KiB)`；BULK writer 阻塞在首次 write；先写 40 个 200-byte payload 的 BULK 帧（每帧 218 wire bytes，合计 8720 bytes，超过 1200 B 流 queue / 900 B 高水位），再写一个 INTERACTION 操作帧（payload 含 packetId 0x36）。
- 在 BULK writer 仍阻塞时：INTERACTION 帧**已被交付**且解码与发送 Frame 完全相等（顺序/依赖/payload 不变）；BULK 输出 0 帧；`SpillMetrics.enabled=true`、`appendedFrames>0`（确有 spill 写入）、有 pending/delivered spill 记录；会话未提前结束/未 abort。
- 释放 BULK 后 + 本地 EOF + 远端 FIN：40 个 BULK 帧全部按 sequence 2..41 FIFO 交付、payload 精确无丢失/重复；INTERACTION 恰 1 帧；最终 `pendingBytes==0`；spill 目录清空；clean teardown 无 abort。
- 这说明：**在 spill 配额尚未满的边界内**，BULK 内存高水位不再连带停读上传，后续操作型 Packet 不会被静默丢弃或永远阻塞；不说明超过配额后的行为是隔离的。

### 5.2 本轮新增：最高权重 writer 阻塞不挡其他流（见 §2.3）

`blockedControlWriterDoesNotStopLowerStreamsWhileBelowHighWatermark` 证明 CONTROL writer 阻塞时其他四条流在低于高水位下全部正常写出；但这只在**有界缓冲内**。

### 5.3 既有回归证据（main 既有测试仍全过）

- `blockedBulkWriterDoesNotPreventRealtimeFramesFromBeingSent`：BULK writer 阻塞，REALTIME 仍写出；EOF 后排队 REALTIME 仍交付，clean teardown。
- `highWatermarkPausesAllUploadUntilBlockedBulkWriterDrains`：**默认 spill 关闭**时，BULK 积压到 75% 高水位后 upload 停读，后续 REALTIME 也被卡住（H1 边界）；释放后恢复。这是已知**非端到端非 HOL** 证据。
- spill 启用：`spillEnabledBulkBacklogDoesNotPauseUploadAndRealtimeArrivesBeforeRelease`、`spillRefillPreservesPerStreamFifoAcrossRepeatedSpillBoundaries`、`spillQuotaExhaustionFallsBackToUploadPauseWithoutLosingFrames`（配额满回退 upload pause，不丢帧不 fail）、`spillDrainsBeforeFinWhenLocalInputEndsWhileBulkWriterIsBlocked`、`spillAppendIoFailureFailsSessionClosedAndCleansUp`、spill 模式 watchdog 容忍单流阻塞但全连接无进展则 fail、空闲后首个帧重置基线。
- 硬限/有界：`queueHardLimitRejectionFailsSessionAndInvokesRemoteAbort`（queue 超限 → offer 拒绝 → upload 抛 IOException → fail→remoteAbort→关闭本地 socket，不静默丢）；`manyInterleavedFramesKeepExactPerStreamOrderThroughQueuesSchedulerAndWriters`（5×256=1280 帧本机压力，逐流严格保序、无丢失）。
- 纯核心：`LsfQueueManagerTest` / `LsfBackpressureControllerTest` / `LsfFlowControllerTest` 覆盖 4 MiB/流、16 MiB/总、拒绝不改状态、75% DELAY、硬限 REJECT、不可写 DELAY、flow 状态。

### 5.4 Phase 3E 仍未证明的部分（风险）

- **H1 架构未改**：spill 关闭时 BULK 阻塞跨过高水位会停读全部 upload；spill 开启时若 BULK spill 配额满同样回退 upload pause（不丢帧但其他流暂时被挡）。所以仍不能宣称端到端“BULK 阻塞不阻塞 REALTIME”。
- `LsfBackpressureController.evaluate` 仍没有线上调用者（relay 只用高水位 getter）；上游 Netty outbound 队列的实际上界/阻塞未测；Kwik SendBuffer/MAX_DATA/真实网络 backpressure 未测。
- 无长时运行/内存增长/磁盘增长统计（只有有界配额与 clean 后 spill 文件删除的自动化断言）；无多玩家/高丢包/真实拥塞压力。
- watchdog 仅在 abort 能解除 writer 阻塞的前提下有效（默认 30 s）；5 s dependency timeout 失配见 §3.2。

## 6. 与路线 Phase 3 验收表的对账 / 仍未完成项

| 路线验收项 | 本轮后状态 | 仍未完成 / 风险 |
|---|---|---|
| WDRR 确定性集成测试通过 | 部分：纯核心 4 + relay 门控 3 个新测试通过 | relay 测试是单帧门控合成，不是并发 writer/Kwik |
| 调度公平性有真实数据 | 纯核心字节窗口/不等帧比例真实确定；relay 有准入顺序/窗口字节 | **writer 阻塞时权重不保持（4/4/4/4/4 mailbox cap）**；无真实网络/拥塞数据（3B 未做） |
| 低优先级不饥饿 | 核心：BULK 每 round 一次 / 大帧有限间隔内被服务；relay 阻塞后全量交付 | 不代表网络延迟/抖动下的 starvation 结论 |
| 单流大 Frame / Writer 阻塞 | 核心单流 100000B 连续进度；relay CONTROL/BULK 阻塞时他流隔离；stall watchdog 既有测试 | 超过高水位 H1 仍全局暂停；watchdog 依赖 abort 解阻 |
| 不同 Frame 大小公平性 | 不等固定大小 14000 次调用比例误差 <0.1pp（调度字节） | 只调度预算，不网络字节 |
| S0/S1/S2 因果与 timeout | 新增 Router→wire→relay 重排因果测试通过；5s/30s 失配逻辑时钟可复现；reset epoch 隔离/250ms 边界通过 | timeout 失配 Medium **未修**；无真实重连/多玩家游戏验证 |
| S3/S4 扩展 | **未扩展**；仅证明 S3/S4 当前 dependency=0、不被 hot 链阻塞（这是边界，不是安全证明） | S3/S4↔hot 语义依赖、epoch、chunk 生命周期、完整游戏状态一致性全未做 |
| Coalescing 真实 staged/replaced 证据与收益 | handler 级合成 burst：staged=16/replaced=15、16→1 帧、省 330 wire bytes、promise 全成；边界/容量/跨 turn 无合并测试通过 | **真实游戏 staged/replaced 仍为 0 观察**；CPU/staging 墙钟未测；真实收益未证；保留低收益可选；MC 类身份只 smoke 间接佐证 |
| Backpressure 端到端有界 / 跨流隔离 | spill 启用下 BULK 实际 spill + 后续 INTERACTION 完整交付，40 BULK 全量 FIFO、无残留；CONTROL 阻塞其他四流仍写 | H1 高水位/spill 配额满全局暂停仍在；evaluate 未接线；无真实/长时资源测量 |
| 多 Stream 高负载测试通过 | 既有 1280 帧本机 stress 通过；新 relay 200 帧门控精确通过 | 非真实网络/高负载/多玩家 |
| 独立代码复审通过 | 本轮未做独立复审（由 lead 安排） | — |

## 7. 自动化命令与结果

环境：Windows；`JAVA_HOME=D:\lsfdc\IDE\jdk-21`；Gradle Wrapper 9.8.1；worktree `.worktrees/p3-final`。
因本机无法访问 `maven.neoforged.net`，按 `settings.gradle` 已支持的本地镜像机制，从主工作区只读复制了 gitignored 的 `.research/local-maven` 到本 worktree（约 658 MB，仅本地构建使用，不入库），之后使用 `--offline`：

```powershell
# 在 .worktrees\p3-final 根目录；主工作区是 D:\lsfdc\Projects\Minecraft-QUIC
New-Item -ItemType Directory -Force .research | Out-Null
Copy-Item -Recurse -Force ..\..\.research\local-maven .research\local-maven
$env:JAVA_HOME='D:\lsfdc\IDE\jdk-21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat clean test --offline --no-build-cache --rerun-tasks --console=plain
```

### 7.1 本轮新增 6 类 / 16 tests（定向运行）

- 命令：`gradlew.bat test --offline --tests 'top.lsfstudio.quic.scheduler.Phase3WdrrCoreAcceptanceTest' --tests 'top.lsfstudio.quic.bridge.Phase3WdrrRelayAcceptanceTest' --tests 'top.lsfstudio.quic.bridge.Phase3DependencyRelayAcceptanceTest' --tests 'top.lsfstudio.quic.ordering.Phase3DependencyBoundaryAcceptanceTest' --tests 'top.lsfstudio.quic.connection.Phase3CoalescingAcceptanceTest' --tests 'top.lsfstudio.quic.bridge.Phase3BackpressureAcceptanceTest'`
- 结果：**16 tests，0 failed / 0 errors / 0 skipped**（各方法耗时见各 XML；最短 <0.01 s，最长约 0.13 s；无真实 sleep 等待）。

### 7.2 全量

- 命令：`gradlew.bat test --offline --console=plain` → `BUILD SUCCESSFUL in 1m 20s`；XML 解析汇总：**43 suites / 219 tests / 0 failures / 0 errors / 0 skipped**（main 基线 37 suites / 203 tests + 本轮 6 suites / 16 tests）。
- 干净构建复验：`gradlew.bat clean test --offline --no-build-cache --rerun-tasks --console=plain` → `BUILD SUCCESSFUL in 1m 52s`，`6 actionable tasks: 6 executed`（`createMinecraftArtifacts` 重新构建、`compileJava`/`compileTestJava`/`test` 实际执行而非 FROM-CACHE），同一 XML 汇总 **43 suites / 219 tests / 0 failures / 0 errors / 0 skipped**。
  - 说明：先前的普通 `clean test --offline` 命中过 build cache（`test FROM-CACHE`），因此不作为独立复跑证据，也未用于本文件的结论。
- 注：Phase4A spill 验收测试每次运行会改写 tracked 的 `docs/evidence/spill-*.log`；本轮提交前已恢复这些文件到 HEAD，不纳入本分支变更。

### 7.3 合并当前 main `ef85b3b` 后的回归

- 工作期间 main 前进到 `ef85b3b`（merge Phase5 diagnostics metrics、Phase4D/4E/4F 等）。`git merge main` 的冲突仅在 `MultiStreamRelay.java` 的 `pump` 重载签名：两分支原先都新增了 10 参重载（一方末参 `RelayProgressObserver`、一方末参 `LsfConnectionMetrics`）。
- 冲突解决：合并为 **11 参 master** `pump(..., Consumer<SpillMetrics> spillObserver, RelayProgressObserver progressObserver, LsfConnectionMetrics diagnostics)`；保留 10 参 progress-observer convenience 供 Phase3 测试调用；Phase5 public diagnostics 重载改为 `(..., null, null, diagnostics)` 转调 master；原有 6/7/8/9 参重载仍以 null 转调、默认路径不变。自动合并保留 Phase5 的 `relayDiagnostics.recordScheduled` / `recordOutboundWritten` / `recordInboundDelivered` 与我们的 `onSchedulerReady` / `onUploadEof` / `onSchedulerHandoff` / `onWriterCompleted`、`mailboxFramesAfterCompletion`、handoff 索引/锁外观察者调用；人工复核两边均在。
- 合并后离线全量：`gradlew.bat test --offline --console=plain` → `BUILD SUCCESSFUL in 1m 39s`；XML 汇总 **55 suites / 287 tests / 0 failures / 0 errors / 0 skipped**；16 个新 Phase3 测试全部通过（`Phase3BackpressureAcceptanceTest` 1、`Phase3DependencyRelayAcceptanceTest` 2、`Phase3WdrrRelayAcceptanceTest` 3、`Phase3CoalescingAcceptanceTest` 4、`Phase3DependencyBoundaryAcceptanceTest` 2、`Phase3WdrrCoreAcceptanceTest` 4）。
- 合并后的分支包含 main 的全部提交；合并 commit 见 `git log --oneline --merges -1`（本文件与合并同提交）。未 push、未改主工作区。

## 8. 复现要点

- 所有数字均来自确定性测试断言（见各测试源码或 `build/test-results/test/TEST-*.xml`）；无随机输入；判定不依赖固定墙钟 sleep，只有条件轮询/latch 等护栏超时（用于失败时避免挂死）。
- 依赖/包版本保持基线不变（未改 `build.gradle` / `settings.gradle` / `gradle.properties`）。
- 新测试不连真实服务、不占 25565、不启动 Minecraft 客户端/服务端。
