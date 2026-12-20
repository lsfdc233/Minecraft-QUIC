# Phase 4 H1 非阻塞发送 / 背压改善设计（设计稿，未实现）

> 状态：**调研 + 设计提案，尚未实现**。本轮只读源码并新增本文档；未修改任何源码、未运行构建/测试（按 lead 指示）。  
> 基线：`main` `e4a7765`（Phase 3.7 已合并）。  
> 关联：`docs/testing-phase4.md` §6.3、`docs/protocol/scheduling-and-ordering.md` §2.3/§3/§6、`docs/research/phase3.7-review.md`。

## 0. 结论摘要（给决策者）

1. **H1 的根因不是单一“Kwik 没有非阻塞 API”。** 它是三层叠加：① 单一 loopback TCP 字节流 + 单 upload reader，在 `queues.queuedBytes(S) >= 单流高水位` 或 `total >= 总高水位` 时停读整个 socket；② 五个 stream 共享同一份总内存预算；③ 每条流一个阻塞 `OutputStream.write`，Kwik SendBuffer 只有 50 KiB，写满 `await()`。只做 SendBuffer probe 或只调大阈值**不能**解除 ①。
2. **有界内存 + 单 TCP 源 ⇒ 不可能无限期非 HOL。** 只要某条慢流的允许积压（内存份额）已满，单 reader 若还想继续读后面的帧，就必须把溢出的帧放到别处（磁盘）、丢掉、或失败关闭；否则只能停读，而停读就是 H1。要“继续服务其它流”，只有两条路：**per-stream source（每流有独立背压的源）** 或 **有界 disk spill**。这在 §2 给出论证。
3. **推荐最小可行第一阶段（P1，MVP）＝ relay 内“有界 per-stream spill valve”**：upload 在遇到会触发高水位的帧时，把该帧（已编码 wire bytes）追加到该 stream 的临时溢写文件并继续读；由专用 refill 线程在内存队列低位时按 FIFO 回填；每条流有 spill 配额、全 session 有总配额；配额用尽则**退回现有“暂停 upload”行为**（不丢帧、不失败、不无界）。只改 `MultiStreamRelay` + 新增小型 spool 类 + 配置 + 测试，不动发送端、不动 Frame/sequence/dependency/Minecraft pipeline。建议先 **默认关闭、配置启用**，通过 §8 的确定性测试 + soak 后再单独提交翻默认。
4. **额外发现（与 H1 相邻，建议 P1 一并修）**：当前 upload **先 `queues.offer` 再判断高水位**（`MultiStreamRelay.java:185-199`）。单流高水位 3,145,728 B、硬限 4,194,304 B，两者只差 1,048,576 B，而合法 Frame 最大可达 ≈2,097,176 B（`ProtocolLimits.PACKET_TRANSPORT`）。因此当某流队列在 [3 MiB, 4 MiB) 附近时，下一个**合法大帧**会被 `LsfQueueManager.offer` 判为 `REJECTED_STREAM_LIMIT` → relay 直接 `fail()` 关会话（`LsfQueueManager.java:85-92`、`MultiStreamRelay.java:186-190`）。P1 的“准入前检查 + 暂存单帧/溢写”会修掉它；注意这会改变现有测试 `queueHardLimitRejectionFailsSessionAndInvokesRemoteAbort` 的语义（见 §8.1/T4）。
5. **必须同时披露的边界**：当前 loopback “背压”并不构成端到端内存上界——Minecraft `Connection.send` 不检查 `channel.isWritable()`，直接 `writeAndFlush/write` 到 Netty，`ChannelOutboundBuffer` 可无界增长（`.research/mc/Connection.java:468-524`；全量 neoforge-src 里也没有 channel writability 检查）。relay 停止读 loopback 只会让上游 Netty 缓冲增长。**本文 P1 的“有界”只承诺 relay 自有内存（队列+mailbox+单帧暂存）与新增磁盘配额**；上游 Netty 待测量并另立任务。另：现有 30 s writer-stall watchdog 会在慢流长期阻塞时先 `fail` 整个会话（`MultiStreamRelay.java:452-495`），P1 必须同步决定其策略（§4.5，建议改为连接级“无进展”超时）。最后，五个 stream 仍共享 QUIC 连接级 `MAX_DATA`/拥塞控制，入站也仍共用一条 local socket + 一把锁：**P1 只针对 H1 的 upload 侧耦合，不是“Realtime 永不被 Bulk 阻塞”的完整验收**。

## 1. 现状事实（全部来自基线源码）

### 1.1 出站数据路径

```text
Minecraft packet (Netty event loop，Minecraft channel)
  → LsfFrameOutboundHandler.write()                      (encode成 Frame v2 wire bytes)
      · coalescing staging 在 sequence 分配之前；flush 才调用
        streamRouter.newOutboundPacketFrame() 分配 per-stream sequence/dependency
  → 单一 loopback TCP socket 的 outbound 字节流（五流帧按同一字节顺序）
  → MultiStreamRelay.upload（单线程 FrameInputStream 读帧）
      → queues.offer(frame)（重新 FrameCodec.encode）→ 每流字节队列
  → scheduler（WDRR）→ 每流 mailbox（4 帧 / 1 MiB）→ 每流 writer 线程
      → Kwik OutputStream.write(wireBytes)（阻塞；50 KiB SendBuffer）
  → Kwik 每连接 sender / 共享拥塞控制与 MAX_DATA → QUIC stream
```

- 发送端 sequence/dependency 只在 `LsfFrameOutboundHandler.flushPending` 的 `streamRouter.newOutboundPacketFrame(...)` 分配（`LsfFrameOutboundHandler.java:198-236`），在 loopback 之前。relay 只转发已封好的 Frame，不改 sequence/dependency，也不重新排序同流帧（FIFO queue + 单 writer）。
- `LsfPacketPipeline` 在 channel active 时把 outbound/inbound handler 装到 Minecraft 连接 pipeline（`LsfPacketPipeline.java:119-141`）；multi-stream 的接收侧由 `MultiStreamRelay` download 线程提交给 `LsfPacketOrderingManager` 并写回 local socket（`MultiStreamRelay.java:341-450`）。

### 1.2 MultiStreamRelay 的 H1 机制（精确位置）

| 事实 | 位置 / 数值 |
|---|---|
| upload 读帧 → `queues.offer` → 再判高水位暂停 | `MultiStreamRelay.java:173-231`；暂停条件 `:193-199`：`queuedBytes(type) >= perStreamHighWatermarkBytes() || totalQueuedBytes() >= totalHighWatermarkBytes()`，`lock.wait(50ms)` |
| 默认单流队列 4 MiB、总 16 MiB；高水位比例 0.75 | `LsfQueueManager.java:21-22`、`ProtocolLimits.java:17-24`、`LsfBackpressureController.java:17` → 单流高水位 3,145,728 B、总高水位 12,582,912 B；`MultiStreamRelay.java:135-137` 把单流/总预算抬到至少 `maxFrameSize` |
| 单流硬限与 highwater 间距 < 合法大帧 | 4,194,304 − 3,145,728 = 1,048,576 B；`PACKET_TRANSPORT.maxFrameSize` = `(1<<21)−1 + MAX_HEADER_BYTES(25)` = 2,097,176 B（`ProtocolLimits.java:33-40`、`FrameCodec.java:15-17`） |
| scheduler 只在 `flow.isWritable(type)` 时选流；mailbox 满（≥4 帧或 ≥1 MiB）则 `blockStream` | `MultiStreamRelay.java:235-285`、`:58-59`、`:268-270`、`:321-323` |
| 每流单 writer 阻塞 `write + flush`；writer 完成才从 mailbox 移除当前帧 | `MultiStreamRelay.java:290-339`、`:56-59`、`:314-325` |
| upload 本地 EOF 后必须等 `queues + mailboxes` 全空才 close 五个输出（FIN） | `MultiStreamRelay.java:202-221`、`:567-579` |
| writer stall watchdog：从进入 write 开始计时，≥30 s 即 `fail()` → `remoteAbort` | `MultiStreamRelay.java:61`、`:452-495`；单测可用 250 ms 覆写（`:310-377`） |
| 入站 dependency 超时 5 s；全部 remote EOF 后仍有 pending → fail | `MultiStreamRelay.java:63`、`:497-530` |
| 现有 H1 回归测试**明确断言**单流高水位会暂停全部 upload | `MultiStreamRelayTest.java:220-308`（`highWatermarkPausesAllUploadUntilBlockedBulkWriterDrains`）；`:581-672` 的 rejection 测试见 §0 第 4 条 |

### 1.3 Kwik 0.12.5（`.research/quic-researcher/src`，由 `.research/kwik/kwik-0.12.5.jar` 解出）

- 发送缓冲固定 ≈50 KiB：`SendBuffer.DEFAULT_MAX_BUFFER_SIZE = 50 * 1024`（`SendBuffer.java:39`）。`write(...)` 若 `max - bufferedBytes < length` 就 `notFull.await()`（`:82-123`）；注释明确“不允许多个写者”（`:33-36`）。`StreamOutputStreamImpl.write(byte[],off,len)` 当 `len <= maxBufferSize` 走 `sendBuffer.write`，超过则半缓冲拆分（`StreamOutputStreamImpl.java:94-126`）。
- `flush()` 只 `checkState()` 后返回，**是 no-op**（`StreamOutputStreamImpl.java:146-149`）；`close()` 写 END_OF_STREAM 标记并下发 FIN，不等待 ACK（`:152-158`）。因此 writer 的 `flush()` 不提供任何“可写/已发送”信号。
- `SendBuffer.getAvailableBytes()` 返回的是 *bufferedBytes*（已占用量，不是空闲量！`SendBuffer.java:170-172`）；free = `getMaxSize() − getAvailableBytes()`。`getMaxSize()` public（`:232-234`）。`StreamOutputStreamImpl.sendBuffer` 是 `private final`（`:41`），且 `StreamOutputStreamImpl` 是包私有类（`:32`）。
- **模块边界风险**：Kwik jar 有显式 `module-info.class`，只 exports `tech.kwik.core` / `.concurrent` / `.generic` / `.server` / `.log`（及向 qlog 的限定 exports），**不 exports `tech.kwik.core.stream`**（`.research/quic-researcher/src/module-info.java:9-17`，jar 实测一致）。若运行时 Kwik 被加载为 named module，`setAccessible(true)` 取 `sendBuffer` 会 `InaccessibleObjectException`；若走 classpath（如普通 Gradle test）则可以用。NeoForge jarJar 运行时的真实模块归属**未验证**，必须做运行时自检并 fail-open。
- SendBuffer 只被 Kwik 连接 sender 线程消费：`getStreamFrame(...)` 在 `sendStreamFrame` 中调用（`StreamOutputStreamImpl.java:169-235` → `SendBuffer.java:125-168`）。缓冲满的根本原因是 QUIC 流控/拥塞/对端消费慢，不只是线程调度。
- 流控共享：`FlowControl.increaseFlowControlLimit` 同时受单流额度与连接级 `maxDataAllowed − maxDataAssigned` 约束；`currentStreamCredits = min(stream credit, connection credit)`（`FlowControl.java:102-119`、`:288-297`）。`MAX_DATA` 增加时只唤醒 `streamNotBlocked`（`:299-341`）。**因此即使 upload 侧完全解耦，Bulk 占满连接级额度/共享拥塞仍可阻塞 hot 流**——另一个独立问题。
- 公开面只有 `QuicStream.getInputStream()/getOutputStream()` 等（`QuicStreamImpl.java:100-108`）；没有公开 nonblocking write、没有 buffer 可写量 getter、没有 MAX_DATA 可写事件回调给应用。

### 1.4 relay 自有内存的实际上界（现状，别用“16 MiB”一个数）

- `queues` 总字节硬限 16 MiB，但 upload 停在高水位（12 MiB）；由于先 offer 后检查，瞬间最多可越过高水位一个合法帧。
- `mailboxes` 不在 `queues` 计数内：`flow.blockStream` 在把帧加入 mailbox **之后**才因 `mailboxIsFull`（≥4 帧或 ≥1 MiB）触发，所以单个未阻塞 mailbox 可以先接收一个最多 ≈2 MiB 的帧再被 blocked；blocked 后不再准入。理论 mailbox 上限 ≈ 5 × (1 MiB + maxFrame) ≈ 15 MiB（默认 maxFrame≈2 MiB），而不是常见口径的 5×1 MiB。`queues + mailboxes` 是 relay 自有、可精确计数的 RAM；Kwik SendBuffer 5×50 KiB、Kwik retransmit buffer、接收侧 buffer 另算。
- 测试里的小 limits 会放大比例（例如 `ProtocolLimits(1024, 1000, 4096, 2400, 1200, 250)`：highwater 900、hard 1200）。

### 1.5 上游（Minecraft → loopback）的“有界”缺口

- `Connection.send(...)` → `sendPacket(...)` → （非 event loop 时）`channel.eventLoop().execute(() -> doSendPacket(...))` → `channel.writeAndFlush(packet)` / `channel.write(packet)`（`.research/mc/Connection.java:468-524`）。**没有 `isWritable()` 检查，也没有写队列上界**；`flushQueue()` 只是 pendingActions，不是字节背压（`:542-551`）。全量 `.research/mc-pipeline/neoforge-src` 搜索无 `channel.isWritable` 检查（仅 `FriendlyByteBuf.isWritable`）。
- 于是：relay 停读 loopback → OS socket 缓冲区 + Netty `ChannelOutboundBuffer` 吸收所有后续写入 → Minecraft 主线程/服务端 tick 线程本身不被阻塞。**上游字节数可以无界增长**（且服务端是所有玩家共享 tick 线程，不能简单靠阻塞 tick 线程解决）。
- 结论：任何只改 relay 的方案，“有界”都只能指 **relay 拥有的缓冲**。P1 同样如此；验收必须把“上游 pending writes/RSS 增长”单列测量项，不能宣称端到端有界（详见 §5 / §8）。

## 2. 根因分解与硬约束

### 2.1 单源 + 有界 RAM 的不可能性（为什么“per-stream 内存队列”不够）

设五条流共享同一 upload 线程（读同一 TCP 字节流），relay 可用 RAM 预算有限。考虑 S4 的消费者长期不读（QUIC 流控窗口耗尽 → SendBuffer 满 → S4 writer 阻塞），但 S0/S1/S2 仍可发送。upload 依次读到 S4 的帧；当 S4 的允许缓存填满后，下一帧 S4 必须：(a) 放在 RAM（已超预算，除非挤占其它流的保留额度）；(b) 放磁盘；(c) 丢弃/合并（会破坏 Minecraft 语义或 sequence）；(d) 关闭会话；(e) 停读。因为 TCP 是顺序字节流，停读意味着**下一帧无论属于哪条流都读不到**，S0/S1/S2 即使自己的队列全空也会饿死直到 S4 被消费。**只要仍只有一条字节流，任何在 relay 内部的“per-stream 内存队列/更公平水位”都只能在 (e) 时刻把阈值推后，不能消除它。** 要消除，只能让各流拥有互相独立的源和背压（per-stream source），或把溢出移出 RAM（bounded spill to disk）。

另外：就算做了 per-stream source，**总预算仍是共享的**——所有流同时积压时，总内存满后所有源都必须暂停（这是正确的全局背压），或依赖磁盘配额；不能承诺“任何情况下 hot 流永不停”。

### 2.2 其它仍会跨流耦合的点（P1 不解，需写进“未验收”）

1. QUIC 连接级 `MAX_DATA` 与拥塞控制五流共享（§1.3）。接收端 Kwik 每流接收窗口默认 1 MiB、连接总窗口 4 MiB（`QuicConfig.java:116-121` 的服务端配置；multi-stream 时提升到至少 8 MiB），S4 未被本地消费会吃掉共享连接额度，使发送端所有流 `DATA_BLOCKED`。
2. 入站：五个 download 线程共用一个 `inboundWriteLock` 和同一 `localOut` TCP 写锁（`MultiStreamRelay.java:397-439`）；本地 Minecraft 消费慢/单流到达顺序被依赖阻塞时，会按 QUIC 流控反压回发送端。
3. 接收端 ordering 等待（`RELAY_DEPENDENCY_TIMEOUT_NANOS=5 s`）会把 hot 流阻塞放大成会话失败；与 30 s writer watchdog 不一致（Phase3.7 review 已提）。
4. `LsfFrameOutboundHandler` 到 loopback 的 Netty/任务队列上游无界（§1.5）。
5. `LsfPacketCoalescer` 只允许 exact `Rot` 且 pre-sequence；扩大到“合并 BULK 积压”不属于 H1，不能用来绕过背压。

### 2.3 现有 watchdog 的交互（做 P1 必须同时决定）

- `DEFAULT_WRITER_STALL_TIMEOUT = 30 s` 从 writer 开始写当前帧计时（`MultiStreamRelay.java:61`、`:311`、`:452-495`）。当慢流持续无法写（Kwik SendBuffer 满）超过 30 s，现有代码会 `fail()` 关整个会话。**所以任何让 slow stream “慢慢排”的 P1 在 30 s 后仍会掉线**；`Realtime` 只能延续 30 s。
- 建议随 P1 改为**连接级 outbound 无进展超时**：记录最近一次任一 writer 成功完成 write（或 mailbox 总字节下降）的时间；只有“仍有 pending outbound 且所有流在 timeout 内都没有进展”才 fail。单流阻塞在合法背压上不算 stall；这样 slow bulk 可以长期等待（受 spill 配额与 QUIC idle timeout 约束），hot 流还能走。若 lead 不愿在 P1 改，则 P1 交付范围必须写明“只在 30 s 内改善”，并保留原 watchdog。
- 另注意：若 hot 流自己阻塞 >5 s，接收端 dependency timeout 仍会先 fail（5 s < 30 s）。这属于 hot 链的独立策略问题。

## 3. 备选方案评估

评分：H1 效果（消除/部分/无）、有界性、语义/sequence 风险、工作量（人日量级）。

| 方案 | 做法 | H1 效果 | 有界性 | 主要风险 | 结论 |
|---|---|---|---|---|---|
| A. 只调大阈值/只在高水位调优 | 调 `per-stream/total` 或只按总高水位暂停 | 只把阈值推后；总满仍全停；大帧 rejection 还在 | 仍是 relay 内存界 | 单流可吃光总预算，hot 留不出保留量；不是修复 | 不采用（最多作 P1 的临时调参） |
| B. relay 内只做“每流内存队列 + 非阻塞写” | 不改单 upload 源，只改 writer | 无（§2.1） | 有界 | 浪费工作量；误以为已修 | 不采用 |
| C. **有界 per-stream disk spill valve**（推荐 P1） | 高水位时把该流帧追加到有界临时文件，refill 回填；配额满退回暂停 | **消除单流/总内存水位对 upload 的连带停读（直到 spill 配额）** | relay RAM 不变；新增有界磁盘配额；无无界队列 | 磁盘 IO/明文/配额/上限耗尽仍 H1；需改 watchdog | **MVP，先做** |
| D. per-stream source（5 lane TCP 或 in-process lane） | 在 `LsfFrameOutboundHandler` 分流，每流独立 reader+queue；满只停该 lane | 消除单流满对其它流的连带（直到总/上游） | relay 有界；**上游 producer 仍无界**（MC/Netty 不尊重 writable） | 大改 loopback 拓扑/teardown；lane 满仍要阻塞事件循环或失败或堆积；单流 lane 独立 TCP 还需新 listener；复杂 | 中期方向（P3），先做前置设计 |
| E. outbound direct（handler 直接写 per-stream 有界 staging） | 去掉 loopback upload；在 handler 内直接进每流队列，事件驱动写 | 若队列满时能反压 producer，则消除 H1 | 取决于 producer 准入；Minecraft 不检查 writable → 若无条件经 `Connection.send` 改写，会无界 | 事件 loop 阻塞会连入站一起卡（流控死锁）；服务端 tick 线程阻塞影响所有玩家；需改 Minecraft pipeline/mixin | 暂不做；先解决上游 admission |
| F. SendBuffer probe + 非阻塞 writer | 反射取 `sendBuffer`，只在 `available>=chunk` 时 `write`；轮询/事件驱动 | **不解决 upload HOL**；只去掉阻塞 writer 线程与 watchdog 归因 | 不增加缓冲；可让 flow 控制更精确 | 反射依赖 private 字段 + 模块不导出（§1.3）；轮询 CPU/延迟；Kwik 升级破坏 | 可选 P2（辅助/enabler），不是 P1 替代 |
| G. fork/patch Kwik 或换新版本 | 改 Kwik 暴露 nonblocking/回调，或增大 SendBuffer | 可做 per-stream 事件驱动；仍不自动解 upload HOL | 取决于设计 | 维护/许可（LGPL）/jarJar 升级成本；0.12.5 已是当前 pin | 不作为近期路径 |
| H. 对 Bulk 丢帧/更大范围合并 | 只对 Bulk 做丢弃/合并 | 可避免暂停，但破坏语义/sequence | — | **不可接受** | 拒绝 |
| I. 全局暂停 + 优先级额度预留（不分离源） | 给 hot 留额度、只按总水位暂停 | 仍会在 slow-stream 边界停读全部（§2.1） | 有界 | 语义误解 | 不采用 |

## 4. Phase 1（MVP）：有界 per-stream spill valve

### 4.1 目标与非目标

- 目标：当某流（或总）内存队列到达会触发暂停的水位时，只要该流/全 session 的 spill 配额未满，upload **继续读取**并把溢出的帧按 FIFO 写入每流 spill 文件；其它流的帧照常进入内存队列/被调度。单流慢消费不再让 upload 在 3 MiB（默认）停读全部流。
- 非目标：不改变发送端 `LsfFrameOutboundHandler`、sequence/dependency 分配、coalescing 时机、Frame 编码规则、Minecraft pipeline、QUIC 流控；不承诺绕过连接级 `MAX_DATA`/拥塞；不解决上游 Netty 无界；不尝试零拷贝/压缩；不做跨 session 恢复（spill 是会话内临时数据，close/fail 即删）。
- 默认关闭：加配置 `multi_stream_spill_enabled=false`。关闭时行为应与现状一致（除 §4.3 的准入前检查修复外，见 T4 说明）。

### 4.2 文件/类建议（最小改动面）

- 新增 `top.lsfstudio.quic.backpressure.LsfStreamSpill`（纯 Java，可单测）：每 session 一个实例，内部 5 条 `SpillLane`；负责配额、FIFO 记录、read/append/deliver 计数、关闭删除。
- 新增 `LsfSpillPolicy`（enabled / directory / perStreamBytes / totalBytes / refillLowWatermarkRatio；默认值：enabled=false，perStream=8 MiB，total=16 MiB，refill low=0.5；这些只是工程起点，需 soak 调；多玩家服务端还需 `globalSpillLimitBytes`，默认建议 256 MiB）。
- 改 `MultiStreamRelay.pump`：upload 准入逻辑、refill 线程、`hasPendingOutbound`、退出/清理/诊断；scheduler/writer/download 基本不动。
- 改 `QuicConfig`：加 client/server 共享的 spill 配置项（建议放在 common 顶层，或各自 server/client 分组；默认 off）。
- 可给 `LsfQueueManager` 增加 `offerEncoded(...)`/大小查询（现在 upload 的 `Frame` 在 offer 里编码一次；若准入前再 encode 会变两次，宜只编码一次复用）；不改变它对外的限额语义。

### 4.3 upload 准入（核心不变量）

当前（简化）：`frame = read(); queues.offer(frame); while (queued(S) >= HW_S || total >= HW_T) wait();`

P1 改为（伪代码，均在既有 `lock` 下；`wire` 为 `FrameCodec.encode(frame, limits)` 的结果，**只编码一次**）：

```text
for (;;) {
  frame = localIn.readFrame(); if (frame == null) break;
  validate MINECRAFT_PACKET; wire = encode(frame, limits);
  synchronized (lock) {
    while (!failed) {
      // I1: 若该流已有未回填 spill，新帧必须继续进 spill（sticky），即使内存队列空。
      if (spill.hasPending(type)) {
        if (spill.tryAppend(type, wire, enqueueNanos)) break;   // 成功：继续读下一帧
        // 配额满：暂停整个 upload，等 refill 释放配额或失败（H1 仅在配额耗尽时回退）
        lock.wait(50); continue;
      }
      // 先判后放：绝不因 offer 越过硬限而 REJECTED_*。
      boolean fitsMemory = queues.queuedBytes(type) + wire.length <= HW_S
                        && queues.totalQueuedBytes() + wire.length <= HW_T
                        && queues.queuedBytes(type) + wire.length <= queues.perStreamLimitBytes()
                        && queues.totalQueuedBytes() + wire.length <= queues.totalLimitBytes();
      if (fitsMemory) { queues.offerEncoded(frame, wire); break; }
      if (spill.enabled()) {
        if (spill.tryAppend(type, wire, enqueueNanos)) break;
        lock.wait(50); continue; // spill 配额满：退回当前行为（等待，不丢、不 fail）
      }
      // spill 关闭：持有当前这一帧在 upload 线程栈上（≤1 个 maxFrameSize），等待有空间再准入。
      lock.wait(50);
    }
    lock.notifyAll(); // 唤醒 scheduler / refill
  }
}
```

说明：
- `fitsMemory` 用高水位为软准入线（等号/取整照 `LsfBackpressureController.highWatermarkBytes`）。当前代码在高水位判断在 offer 之后，这里改成**先判后放**；upload 在等待时持有 1 个 Frame 对象（≤ maxFrameSize ≈2 MiB）并计入“1 frame in-flight”诊断；这是有界的（不属于队列但仍属 relay 自有内存）。
- 修掉 §0 第 4 条：不会再出现 `queued=3.0 MiB + 合法 1.2 MiB 帧 → REJECTED_STREAM_LIMIT → fail`。**`REJECTED_FRAME_TOO_LARGE` 只剩“单帧大于流预算”的配置错误情形**；在有效 `ProtocolLimits` 下 stream/total 预算都被抬到 ≥ maxFrameSize，合法帧在空队列总能放下 → 正常线上不会走到拒帧关会话。
- 结果：单流慢（或总内存到高水位）时，进入该流的 spill；**upload 不会因内存水位停读**。只有 spill 配额也满（或 spill 关闭/IO 失败）时才会回到暂停/失败。
- 该循环不改变 `queues` 的 FIFO 或 `scheduler` 的 WDRR；sequence/dependency 在更早的 `LsfFrameOutboundHandler` 已分配，不经过 relay。

### 4.4 spill 记录、refill 与不变量

**记录格式**（每条）：`[int wireLen][wire bytes][long enqueueNanos]`，按追加顺序 FIFO。`wireLen ≤ limits.maxFrameSize()` 校验；读到半条/非法/解码失败 → `fail()`（不跳过、不丢）。回填时用 `FrameCodec.decode(wire, limits)` 还原 `Frame`，核对 `streamType == lane type`，构造 `LsfQueuedFrame(frame, wire, enqueueNanos)` 放入内存队列（保留原入队时间）。

**不变量**：
- **I1（每流全局 FIFO，sticky）**：对每条流，帧的总次序 = 当前内存队列（从 head 到 tail）→ spill 文件（append 顺序）。一旦该流有未回填 spill（`appendedBytes > deliveredBytes`），upload 之后到达的该流帧**只能** append 到 spill，直到 spill 完全回填（`pending==0`）。scheduler/refill 只从 tail 把 spill 记录 append 到内存 queue；**不会**越过内存 queue 里更老的帧。这样同流 sequence 顺序、coalescing 结果、hot dependency 的因果顺序不变。
- **I2（恰好一次、无改字节）**：spill 只暂存/还原原始 wire bytes；不重新编码、不分配 sequence、不改依赖。读失败/IO 失败即 fail 会话，不跳过记录。
- **I3（有界）**：内存队列保持 §1.4 的原上界（现在更严格：准入前检查，不越过高水位）；spill 每流配额 + 总配额 + 可选全局配额；spill 的读/写不做无界缓存（读一条记录 ≤ maxFrameSize；文件使用固定缓冲）。upload 栈上最多 1 帧。
- **I4（回填时机）**：单独 `spill-refill` 线程（daemon）在内存队列低于低水位（例如单流高水位的 50%）且 spill 有 pending 时，把记录按 FIFO 读回并 append 到该流内存队列；一次回填量不超过高水位（不回填到超预算）。多个流按循环轮转，避免一个流吃满；回填后 `notifyAll` 唤醒 upload/scheduler。
- **I5（并发/锁）**：每 lane 只有 upload 一个 appender；spill 状态/计数与队列准入在 `lock`（或独立 per-lane lock，须文档化锁序）下；文件 IO 尽量放在锁外，但发布/消费计数用 volatile/锁保护；“spill 空→非空→空”的竞态必须在 refill 的最终 recheck（拿锁后 `pending==0`）下判定，不能丢最后一条或让 upload 绕过 pending。建议实现先用“一条 lane 一个锁 + 短临界区同步写入缓冲文件”的简单版本，用测试证无死锁再无锁化。
- **I6（配额语义）**：`tryAppend` 之前检查 `lane.pendingBytes + recordSize ≤ perStreamQuota` 且 `session.pendingSpillBytes + recordSize ≤ totalQuota`（+server global）。不满足 → 不写入；upload 等（不触发 `fail`）。注意 disk write 本身 IO 失败/磁盘满 → **fail-closed**（`fail()`），不把磁盘错误当“配额”。
- **I7（生命周期/清理）**：spill 目录/文件按 session 建；文件权限尽量用户私有（POSIX `rw-------`、Windows 在用户临时目录/配置目录下新建 temp directory）；会话退出（clean 或 fail/abort）都关闭并删除；崩溃后的残留无法保证删除，使用带 `lsf-quic-spool-` 前缀的独立目录以便人工/启动时按策略清理；不做恢复。**明文风险**：暂时落地的是已编码的明文游戏流量（不含 QUIC 加密层），必须在安全评审里明示；默认 off 直到接受该权衡。
- **I8（teardown）**：`hasPendingOutbound` 必须同时计 `queues`、`mailboxes`、`spill pending`；本地 EOF 后 scheduler/writers/refill 继续排空 spill → queues → mailboxes 才能对五个流 close()（FIN）。`failed` 时 upload/refill 线程退出并 `finally` 关文件、删文件；`finished` latch 的线程计数（当前 `threadCount = 1+1+1+1+5+5`，`MultiStreamRelay.java:120`）要 +1，并确保既存测试的线程 join 语义仍成立。

**调度与公平性**：spill 回填进内存队列后仍由原 WDRR scheduler 选择；不会因 spill 改权重。可考虑 hot 流 spill 回填优先，但非必需（P1 先统一 FIFO）。

### 4.5 与 stall watchdog 的配套（必须二选一）

- 选项 W1（推荐）：把 `writerStallWatchdog` 改为**连接级无进展超时**：记录 `lastOutboundProgressNanos`（任一 writer 成功完成一次 write 时更新，或 scheduler 观察到有出站帧进入 writer 时更新）；仅当 `!failed && hasPendingOutbound && now − lastProgress ≥ timeout` 才 fail。单流阻塞在 Kwik 背压上但 hot 流仍有进展 → 不 fail；整体卡死（peer 消失、所有流无进展）仍会超时（外加 QUIC idle timeout）。需把现有 `stalledWriterTimesOutFailsSessionAndInvokesRemoteAbort` 改为“所有 writer 都不再进展才超时”的确定性用例（例如只发 BULK 且它阻塞了 → 没有进展 → fail，原测试仍可保留；新增“BULK 阻塞但 REALTIME 持续有进展 → 不 fail”的用例）。
- 选项 W2：保留 30 s 单 writer 超时。此时 P1 效果只到 30 s 内；文档/验收不能写“长期慢流隔离”。不建议把默认直接调大而不解释挂死检测；若选 W2，至少把它做成可配置并单独列风险。
- 与 `RELAY_DEPENDENCY_TIMEOUT_NANOS=5 s` 的关系不变：hot 流自身被阻塞时接收端仍会先 fail；P1 不修这个（另案）。

### 4.6 配置、观测与诊断

- 配置（草案，名称可调）：`multi_stream_spill_enabled`（false）、`multi_stream_spill_dir`（默认 `config/lsf_quic/spool` 下按 session 建子目录；或系统临时目录；需选持久可写路径）、`multi_stream_spill_per_stream_bytes`（8 MiB）、`multi_stream_spill_total_bytes`（16 MiB）、`multi_stream_spill_global_bytes`（server：256 MiB，client 可不需要）、`multi_stream_spill_refill_low_ratio`（0.5）。启动时校验 total≥per-stream、global≥total，非法 fail-fast（配置错误应显式报错而不是静默）。
- 指标/日志：每秒或 shutdown summary（避免每帧日志）：`spillAppendedFrames/Bytes`、`spillDeliveredFrames/Bytes`、`spillPeakBytes`、`spillQuotaPauses`、`spillQuotaReached`、`spillIoFailures`、`queuePeak`、`mailboxPeak`、`uploadReaderPausedMillis`、当前各流队列/spill 字节。新增 `lsf-quic-multi-<...>-spill` 线程名。
- 诊断 API 可用于测试：`spillPendingBytes()`, `spillFileCount()`, `uploadPausedNanos()`。

### 4.7 验收 / 退出条件（P1 完成的定义）

1. 新确定性 relay 测试证明：BULK 超过高水位（甚至写满其内存队列）后，**REALTIME 无需等 BULK 释放即可到达**（用 fake blocking BULK OutputStream + 小 limits + 小 spill 配额；与旧 `highWatermark...` 测试相反）。
2. 释放 BULK 后，所有 spill 的 BULK 帧**按原 sequence、恰好一次**写出；无 lost/dup/reorder；EOF/FIN 仅在 spill+queues+mailboxes 全空后发生。
3. 关闭 spill（默认）下旧行为逐位保持一致（除 T4 的准入前修复及其测试更新）；所有既有 relay/WDRR/ordering/coalescing 测试通过。
4. 有界性：队列不超高水位（准入前检查后），mailbox/spill 的峰值可断言; spill 配额满时 upload 恢复暂停（不 fail、不丢）；磁盘 IO 失败 fail-closed 且清理文件。
5. 更新文档：`docs/protocol/scheduling-and-ordering.md`、`docs/testing-phase4.md`、README 的 H1 边界描述（禁止再说默认 H1 已修复，除非配置开启且实测）。
6. 不宣称 WDRR 线速/端到端非 HOL；不宣称上游 Netty 有界。

## 5. Phase 2（可选、后置）：SendBuffer probe + 非阻塞 writer

> 明确：**它不是 H1 的修复**。即使 probe 成功，upload 的单源暂停逻辑不变；只有作为 P1 之后的 writer 改进/观测手段才考虑。

### 5.1 probe 形状

- 新 `KwikSendBufferProbe`（或 `KwikOutputBuffers`）：`static Optional<Probe> tryCreate(OutputStream out)`；通过 `out.getClass().getDeclaredField("sendBuffer")`（沿父类查找）→ `trySetAccessible()` → 取对象并反射调用 public 的 `getAvailableBytes()`、`getMaxSize()`；缓存 `Field`/`Method`；结果按 OutputStream 实例缓存。
- 定义 `free = getMaxSize() − getAvailableBytes()`（可用量是**占用**，不是空闲；别搞反）。若任何一步抛 `InaccessibleObjectException`/`NoSuchFieldException`/`SecurityException`/`ReflectiveOperationException` → 返回 empty，**整条流回退到现有阻塞 writer**。只在启动日志打印一次启/禁用与原因。
- **绝不做**：编译期 import `tech.kwik.core.stream.StreamOutputStreamImpl`、`Unsafe`、`--add-opens` 参数注入、改 Kwik jar。Kwik 版本被 jarJar 固定为 0.12.5；在 Gradle test（classpath）里可加一个针对当前 jar 的 probe 单测；还要在 real NeoForge dev client 与 production jarJar 运行各做一次启动自检（未验证前默认关）。

### 5.2 非阻塞写循环（单 writer / 流 不变）

```text
offset = 0;
while (offset < wire.length && !failed) {
   free = probe.free();
   if (free <= 0) { lock.wait(1–5 ms); continue; }   // 轮询；无公开通知 API
   n = min(wire.length − offset, probe.maxSize(), free);
   target.write(wire, offset, n);   // 单写者且 free>=n ⇒ SendBuffer.write 不会 await
   offset += n;
}
```

- 正确性：`SendBuffer.bufferedBytes` 只由连接 sender 线程减少、只由本 writer 增加；本线程是唯一写者（Kwik 注释：不允许多写者）。观察到 `free ≥ n` 后到调用 `write` 之间 free 只可能变大（sender 排空），所以不会阻塞。`len ≤ maxSize` 走直接 `sendBuffer.write`，不用 Kwik 的超大 write 半缓冲拆分；大帧分块写，块间不切流（仍单线程）。
- 失败处理：`write` 仍可能因 closed/reset/abort 抛 `IOException`/`InterruptedIOException`，沿用现有 fail 路径；`close()`（FIN）仍只在 outbound 全空后调用；`flush()` no-op，不需要额外 flush。
- 仍需要 `flow.blockStream` 类似的调度语义：buffer full 时该流不应占着 writer 空转；可以让该 writer 在 `lock.wait(1ms)` 上等，或把“探测 SendBuffer 有空间”作为 scheduler 准入条件（后者才是真正“事件驱动”；P2 可先做轮询，减少错误面）。
- 收益：不再有线程卡死在 `OutputStream.write`；`writer-stall` 可以改成“buffer full 是合法背压” vs “连接不再排空/无进展”的可观测告警；每流信箱可以更小或最终去掉；可与 P1 的 spill 配合（spill 长期持有不再被 30 s 线程阻塞超时误杀）。
- 成本/风险：反射依赖私有字段 + named-module 不导出；轮询延迟/CPU；Kwik 升级/替换会坏；probe 与 `resetStream`/`close` 并发要测试。故 P2 必须 opt-in + fail-open 回退 + 针对当前 Kwik 0.12.5 的测试。

## 6. Phase 3（不建议在 P1 前做）：per-stream source / outbound direct

适用前提：P1 spill 的磁盘代价/上限不可接受（例如要求零落盘、磁盘配额仍常满、p99 延迟不可接受），且已决定投入改上游生产路径。

### 6.1 最小形态（供以后评估，不在本轮实现）

- **6.1a hot/cold 两 lane**：`LsfFrameOutboundHandler.flushPending` 对 S0/S1/S2 与 S3/S4 分别写到两个 loopback 源（或 in-process lane）；relay 两个 reader 各自受自己的队列水位控制。BULK 满只暂停 cold reader，hot reader/队列继续。需要：每 session 额外一条受控 TCP lane（loopback listener+connect）或 context 共享的 in-process lane + 背压协议；新 channel 的建立/重连/关闭/EOF 与现有 teardown 的协调；两 lane 共用的总配额策略。工作量明显大于 P1。
- **6.1b 五 lane（每流独立）**：每流独立 reader/队列/背压；`upload` 线程消失或变成 5 个 lane reader。仍需处理“lane 满时”的上游：handler 不能让 Minecraft 事件循环阻塞（会卡入站，可能 QUIC 流控死锁），也不能无界排队；因此必须把**上游准入**设计清楚。
- **6.1c outbound direct**：把 relay 的每流 staging/writer 并到 handler 侧（去掉 loopback upload）。必须先有：① 每流有界队列满时的非阻塞 defer 语义；② 上游 producer 尊重反压的机制（`Connection.send` 需检查/等待，或给每个玩家独立的有界 outbound queue 与 sender 线程——注意服务端共享 tick 线程，不能简单阻塞 tick）；③ `ChannelPromise` / packet listener / disconnect / coalescing / FIN 语义全部等价。否则只是把无界 Netty 缓冲换成无界 handler 缓冲。

### 6.2 为什么暂不把它当 MVP

1. 上游 producer 无界（§1.5）：per-stream source 只把“谁被堵”从全部流缩成一条流，relay 内存有界但 Minecraft→lane 的 Netty/任务队列仍可能无界；要声称端到端有界必须改 Minecraft 发送路径，风险大（服务端 tick/多玩家）。
2. teardown/依赖/coalescing 的回归面大：outbound handler 现在在 loopback 之前完成 sequence 分配与 coalescing；直接改道需要重新验证所有已实机验证的 Phase 3.7 行为。
3. 可用 P1 的实测数据决定是否值得：若 spill 配额 + 连接级无进展 watchdog 下，真实高负载/慢客户端已不触发问题，则 P3 不必做。

### 6.3 若以后要做，先量什么

- 用诊断探针在 H1 场景测：Netty `ChannelOutboundBuffer` pending bytes 是否无界增长（`channel.unsafe().outboundBuffer()` 诊断；不要作为生产 API 依赖）、Minecraft 事件循环任务队列/内存增长、GC 后 RSS 斜率；确认“先改上游还是先分 lane”的优先级。

## 7. 风险清单（P1 为主）

| 风险 | 影响 | 缓解/验证 |
|---|---|---|
| 磁盘写入阻塞 upload / 抖动 | 一次 append 慢拖慢全部流（新 HOL） | 每帧小写入 + BufferedOutputStream/固定缓冲；不要在锁内做长 IO；soak 测写入延迟；fail() 处理 IO 错；可选异步 writer + 有界队列（但会再引入一层缓冲，MVP 用同步小写先验证） |
| 明文落盘 | 隐私/安全评审 | 默认 off；用户私有目录/权限；close/fail 删除；文档明示；不做恢复；后续可选项：加密 spool 或改走 P3 |
| spill 配额满后又回到全停 | H1 仍在极端场景 | 明确文档/指标（quota pauses）；配额调参写 soak 报告；不宣称完全消除 |
| 顺序 bug（spill/queue 边界） | sequence gap/乱序 → 会话 fail 或游戏状态错 | sticky FIFO 不变量 + 交错/边界压力测试 + 长跑校验每流 sequence 连续、无重复 |
| EOF/失败清理漏文件/线程 | 磁盘/handle/线程泄漏 | `hasPendingOutbound` 加 spill；线程计数；fail 统一 finally；测试断言文件删除、线程结束 |
| 30 s watchdog 提前杀会话 | P1 长期改善无效 | 与 W1 一起做；W1 测试；若保留 W2 则限缩声明 |
| 单帧准入/大帧 rejection 改动破坏既有测试语义 | 需要改测试 | T4 明确行为变化；保留 `LsfQueueManager` 直调 rejection 单测；relay 改为等待/溢写 |
| 多玩家总磁盘放大 | server 磁盘紧张 | server 全局 spill 配额；会话退出清理；指标；默认 off |
| 共享 MAX_DATA/入站锁仍使 hot 受阻 | 用户仍见“Bulk 卡 Realtime” | 文档列为残余；另案（接收窗口/入站排队/连接级流控策略）；测试区分 upload H1 与 connection flow-control 阻塞 |
| 上游 Netty 无界 | 总内存仍可能涨 | 明确“relay-owned 有界”；测量上游 pending；另立上游任务；不要宣称端到端有界 |
| 磁盘满被误判为配额 | 数据丢失风险 | 配额是自算的计数；真实 IO 异常 → fail() 而非 wait；测试注入 |
| 大帧 + 小 limits 测试组合 | 既有 tests 可能暴露旧逻辑 | T4/T2 先写；逐项核对 `MultiStreamRelayTest`（见 §8.1） |

## 8. 测试计划

（本轮未运行任何构建/测试；下面是实现后的门槛。所有确定性 relay 测试沿用 `MultiStreamRelayTest.Fixture` 的 piped remote + loopback socket 风格；spill 测试用 `Files.createTempDirectory` + 小 limits + 小配额。）

### 8.1 P1 确定性单测（必须）

- **T1（核心 H1，取代旧 highWatermark 测试）**：小 limits（如 HW 900/hard 1200）、spill 开、小 per-stream 配额（如 4 KiB）；BULK writer 在首写阻塞；上传 40 个 200B BULK 帧（超过 HW）+ 一个 REALTIME 帧；**不释放 BULK**，断言 REALTIME 在 5 s 内到达（`peerInputs[REALTIME]` 可读且 payload 正确）。旧测试 `highWatermarkPausesAllUploadUntilBlockedBulkWriterDrains`（`MultiStreamRelayTest.java:220-308`）在 spill 开启下应改断言为“REALTIME 先到”，并保留一个 spill-off 版本断言旧暂停行为。
- **T2（顺序/不变量）**：交错 BULK/REALTIME/ENTITY 多轮，BULK 多次跨入/退出 spill（释放→回填→再满→再 spill）；校验每条流 sequence 严格连续、无重复/缺失、payload 与顺序完全一致；特别覆盖“spill pending 时同流新帧必须继续 spill”的 sticky 边界；以及内存 queue 尚有老帧时 refill 只能 append 到 tail。
- **T3（配额回退）**：spill 配额设很小，BULK 填满 spill 后再发一帧 → upload 暂停（不 fail、不丢）；释放 writer 让 refill 推进后 → 数据完整、REALTIME 也恢复；断言没有 `fail()` / `remoteAborted`。
- **T4（准入前检查 / 合法大帧）**：设置使 `queued ∈ [hard−wire, highwater)` 的场景（如 queue≈2.5 MiB、后续 2 MiB 合法帧，或者小 limits 等比放大），断言不再 `REJECTED_STREAM_LIMIT` 关会话，而是等待/溢写，随后完整写出。**注意**：现有 `queueHardLimitRejectionFailsSessionAndInvokesRemoteAbort`（`:581-672`）期待“合法大帧触发 rejection → fail”；按本设计应改写为“等待/溢写”用例，并把 `LsfQueueManager` 的直接 rejection 语义保留在 queue 单测中。这是有意的行为修正，文档要写清。
- **T5（teardown）**：(a) 本地 `shutdownOutput` 时 spill 仍有帧 → FIN 必须等 spill 回填+写完；所有 5 流收到正确帧后才 EOF；(b) 远端 4/5 FIN 等原有 grace 行为不变；(c) failed（writer 抛错/远程提前 FIN）时 spill 文件删除、spill 线程退出、`pump` 返回 true。
- **T6（IO/配额错误）**：只读/不存在 spill 目录→启动即 fail-fast 或会话 fail（不静默降级）；模拟写入 IOException → `fail()` 关会话并清理；半条记录/坏长度 → fail 不跳过。
- **T7（watchdog，如采用 W1）**：BULK 阻塞 + REALTIME 持续有进展 > timeout → 不 fail；所有 writer 都无进展 > timeout → fail + remoteAbort（覆盖原 `stalledWriterTimesOutFailsSessionAndInvokesRemoteAbort` 的意图）；测试用短 timeout。
- **T8（既有回归）**：`blockedBulkWriterDoesNotPreventRealtimeFramesFromBeingSent`、inbound dependency 两个、remote/local teardown、`manyInterleavedFramesKeepExactPerStreamOrderThroughQueuesSchedulerAndWriters` 全部保持通过；spill 关闭时逐项对照。
- **T9（并发/锁）**：在 spill 回填与 upload append 同时进行时高频 `notifyAll`/关闭；重复 200+ 次不乱序/不挂死；`jcmd Thread.print` 不在 `lock` 与 spill 文件锁间形成环（实现后用 probe 检查）。

### 8.2 真实 Kwik 集成（P1 后）

- 用真实 Kwik 0.12.5 在本机起 client/server（同现有 transport 测试方式），构造一条流对端暂停读取（接收窗口耗尽 → SendBuffer 满 → writer 阻塞），通过 frames 触发 spill；确认 hot 流仍到达对端 Java 端（不经过 Minecraft），释放后全量 sequence 连续；超时/断开清理 spill。
- 对 P2 probe：对真实 `QuicStream.getOutputStream()` 调 `tryCreate`（Gradle test classpath 下应成功）并验证 `free` 递减/增长；模拟 `InaccessibleObjectException`/反射失败必须回退（用 fake OutputStream + 版本检查）；若能在 NeoForge 运行时跑一次自检日志更佳。

### 8.3 高负载 / 多玩家 / 长时（真实验收，P1 后必做）

- **矩阵**：1 / 4 / 16 / 32 同时会话（每会话 5 流）；热/冷混合（S0–S2 小帧高频，S4 大块 Bulk）；慢消费者注入（暂停/限速某一条流）；丢包/延迟（tc/netem 或代理）；开关 spill；每个场景 ≥ 30 min，至少一个 6–24 h soak。
- **收集**：端到端字节与帧计数守恒（发送=接收，无 dup/lost）；每流 sequence 连续性/依赖超时计数；relay 指标（queue/mailbox/spill 峰值、uploadPausedMs、quota pauses、spill IO 延迟 p99）；进程 RSS/堆、GC pause、线程数、文件句柄、磁盘峰值与清理；延迟（REALTIME 端到端 p50/p99/p999）与 throughput；server TPS / client FPS（实机时）；上游 `ChannelOutboundBuffer` pending bytes（诊断探针）。
- **通过标准（建议）**：0 丢帧/重复/顺序错误；正常负载下无 watchdog/dependency timeout；spill 峰值 ≤ 配额且结束归零、文件/线程无增长；RSS 在 soak 后回到基线 ±小容差（无斜率）；hot 帧 p99 不因 Bulk 慢而显著劣化（在 spill 配额内）；spill 配额耗尽时 H1 回退为已文档化的暂停而非崩溃；server TPS 不下降。具体数值需实测后由 lead 定，不在设计阶段虚报。
- **多玩家特有**：N 个会话 × spill 总配额 vs server global 配额；磁盘剩余空间安全余量（≥ global × 2）；某个/所有会话清理后全局配额回收。

### 8.4 实机 Minecraft 冒烟（沿用 Phase 3.7 方式）

- dedicated Youer/NeoForge + dev client（至少 2 客户端，多玩家）：进入、移动、开采、区块切换、交互、断线；开启 spill；抓 relay 日志的 spill/队列计数与 `inboundDependencyFrames`；确认无 Disconnect、无 stall/dependency 超时；退出后无残留 spool。
- 慢客户端场景可用外部限速/暂停读取工具或加入诊断开关；若无法可靠构造，明确记录“实机未覆盖 H1，仅合成覆盖”。

### 8.5 不在本计划内的验证（不得默认宣称）

- 真实公网高丢包/抖动长时、跨平台文件系统、多人 100+ 并发、连接迁移；上游 Netty 有界；QUIC 连接级 MAX_DATA 公平性；P3 per-stream source 的验收。

## 9. 明确的声明边界（给 docs/README 更新用）

- P1 之后可以说：“relay 自有内存上界不变且更严格（准入前检查）；开启 spill 时单流/总内存高水位不会停读其它流，直到该流/全 session spill 配额耗尽；spill 配额满会回退为可观测的 upload 暂停（不丢帧、不 fail）；有确定性测试 T1–T9”。
- 不可以说：“H1 已彻底修复”、“Realtime 永不被 Bulk 阻塞”、“端到端有界”、“WDRR 线速公平”、“高负载/多玩家已验收”（除非 §8.3 的实测之后）。
- 默认配置（若 spill 仍默认 off）下：H1 行为原样；文档必须继续保留旧 H1 边界描述（含 §0 第 4 条修正）。

## 10. 待 lead 决策 / 开放问题

1. P1 是否按“默认 off + 通过测试后单独翻默认”推进？spill 盘默认目录、配额与 server 全局配额选多少？是否接受临时明文落盘（安全评审）？
2. 30 s writer watchdog 是否随 P1 改为连接级“无进展”超时（W1）？若否，P1 只声明 30 s 内改善。
3. 准入前检查（T4）是否作为 P1 的必须修复单独先行提交？它改变 `queueHardLimitRejection...` 测试语义，但不改协议。
4. 是否要求零磁盘方案？若是，跳过 P1 直接为 P3（per-stream source/outbound direct）做上游准入 spike（成本/风险见 §6），预计不能“最小”。
5. 是否需要在 P1 后立刻做 P2 probe（取决于是否出现 writer 阻塞/watchdog 观测需求）；在 NeoForge 生产 jarJar 里 Kwik 是否 named module 需实机自检确认。

---

### 附：关键源码索引

- `MultiStreamRelay.java:120`（线程计数）、`:135-140`（队列/flow 初始化）、`:173-231`（upload + 高水位 + EOF）、`:235-285`（scheduler）、`:290-339`（writers）、`:341-450`（inbound ordering）、`:452-495`（stall watchdog）、`:497-530`（ordering watchdog）、`:563-579`（pending helpers）。
- `LsfQueueManager.java:21-22, 39-102, 113-122`；`LsfBackpressureController.java:17, 51-61`；`LsfFlowController.java:27-41`；`ProtocolLimits.java:17-40`；`LsfQueuedFrame.java:9-31`。
- `LsfFrameOutboundHandler.java:63-95, 137-174, 198-236, 238-252`；`LsfOutboundRouting.java:41-61`；`LsfPacketPipeline.java:119-141`。
- `.research/quic-researcher/src/tech/kwik/core/stream/SendBuffer.java:33-39, 82-123, 125-168, 170-176, 224-234`；`StreamOutputStreamImpl.java:32-41, 89-158, 169-235, 334-352, 436-440`；`FlowControl.java:102-119, 139-152, 288-297, 299-341`；`QuicStreamImpl.java:100-108`；`module-info.java:9-17`。
- `.research/mc/Connection.java:468-524, 542-590`（上游写路径；无 writable 检查）；`QuicConfig.java:44-121`；`MultiStreamRelayTest.java:220-308, 310-377, 379-426, 581-672`。
