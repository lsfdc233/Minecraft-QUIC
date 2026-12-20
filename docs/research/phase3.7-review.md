# Phase 3.7 聚焦复审 — `feature/phase-3.7-semantic-wiring`（task-17）

- 对象：`main` `ef04b8d` → **HEAD `0b75836`**（`test(relay): cover hard-limit rejection fail-closed; record final clean build`，02:03:52；包含 lead 之前说的工作树未提交 hard-limit test/docs）。主代码提交：`2897dd5` receiver dependency pilot、`49cb593` S0/S1/S2 hot 链、`8086977` Rot pre-sequence coalescing+capacity、`c71e614` docs/evidence；`0b75836` 仅测试/文档。工作树 clean。
- 复审方式：只读；逐行读 `git diff main...HEAD`（22 files，+1082/−57）及所有新测试/证据日志；对照 `.research/mc-pipeline/neoforge-src` 的 `ClientboundMoveEntityPacket` 与 `ClientPacketListener.handleMoveEntity` 核对 Rot 布局与语义。未改源码；未重跑 175 全量（按 lead 指示）；现有 `build/test-results/test`：**33 个 XML / 175 tests / 0 failures / 0 errors / 0 skipped**（02:03:26 clean build 产物；`git grep -c @Test HEAD` 静态计数亦为 175）。

## 结论

**可以合并 main。剩余 Blocker：无。剩余 High：无。**

重点核对结论：
1. **relay inbound ordering + `inboundWriteLock` + 5s timeout watchdog/fail**：未发现死锁或可导致错误交付的竞态；“同一锁内 submit + 按 delivered 列表写 local socket”线性化成立；5s 未解决依赖会 fail-closed 并由 watchdog 覆盖无新帧时的等待。
2. **`LsfStreamRouter` hot 链**：S0/S1/S2 全包含（`isHotStream` 含 CONTROL），跨流时依赖“上一个已分配 hot 帧”，同流跳过但推进指针；按分配顺序归纳可证总序（同流 FIFO + 跨流单链传递），S3/S4 不参与；29 位不可编码时抛 `IllegalStateException` fail-closed；inbound `validateInboundData` 已允许跨流依赖并保留同流前序校验。
3. **`LsfFrameOutboundHandler` staging**：只对 exact `ClientboundMoveEntityPacket.Rot`（CLIENTBOUND PLAY，ENTITY 选中）在分配 sequence 前 staging；任何非候选先 `flushPending`；替换仅同槽 tail；REPLACED 把旧 StagedWrite 的 promises 并入新对象；容量 32 满先 flush；`ctx.executor().execute` 下一 turn flush；channel close listener/非活跃 channel 失败所有 pending；不会产生 sequence gap（已按代码与测试核对）。
4. **真实 MC registry**：`.research/mc-pipeline` 源码确认 Rot 线格式 `[entityId VarInt][yRot][xRot][onGround bool]`（`ClientboundMoveEntityPacket.Rot.write` 178-183），`rotationSlotKey` 的 `entityId` + `onGround` 解析/长度校验与之一致；`handleMoveEntity` 中纯 Rot 只做 `lerpTo(x,y,z,yRot,xRot,3)` + `setOnGround`（仅非本地控制实体，`ClientPacketListener.java` `handleMoveEntity`），丢中间 Rot 的语义与注释一致。`LsfCoalescingRuntime` 的 exact 二进制名正确；online smoke 日志两边都打印“1 production registration”，证明 `Class.forName(..., LsfCoalescingRuntime.class.getClassLoader())` 在真实 NeoForge 运行时可加载并注册。

## 关键点核对明细

### A. relay inbound ordering / 锁 / 超时 watchdog（`MultiStreamRelay.java`）
- 初始化：`relayDependencyTracker = new LsfDependencyTracker(5s, limits.maxPendingFrames(), limits.maxPendingFrames())`；`inboundOrdering = new LsfPacketOrderingManager<>(limits, tracker)`（`:144-149`）。`threadCount` 加 1 = 14 与启动的 `orderingTimeoutWatchdog` 一致（`:120`、`:533`）。
- download：每流只由自身 reader 顺序读取（同流有序由 reader 保证）；进 `synchronized (inboundWriteLock)` 后按需 `primeInboundStream(type, 2L)`（`LsfStreamContext` handshake 消费 seq1 → 数据从 2 开始，`LsfStreamContext.java:57-67` 与 `LsfStreamManager` 握手路径一致），再 `submit(new LsfFrameRef(type, frame.sequence()), frame.dependency(), frame, nanoTime)`，随后在同一把锁内按 `Delivered<Frame>` 列表逐帧 `FrameCodec.encode` + `localOut.write/flush`（`:397-439`）。因此依赖释放顺序、local socket 写入顺序是同一线性化顺序；“另一线程先看到 satisfied 先写”不成立。
- 锁序核对：download 持有 `inboundWriteLock` → manager monitor → tracker monitor；写 localOut 时只持 `inboundWriteLock`（submit 已返回、manager monitor 已释放）；watchdog 只拿 manager/tracker monitor，然后才（在 catch 之后、monitor 已释放）`fail.run()`；`fail` 只拿 relay `lock`；upload/scheduler/writers/stallWatchdog 只拿 relay lock/queues/flow。没有 `inboundWriteLock ↔ lock` 的交叉持有；`fail→close(local)` 可解除阻塞在 localOut.write 的 download。**未发现死锁环。**
- watchdog（`:497-530`）：每 25ms `checkTimeouts(nanoTime)`；抛 `OrderingException` → WARN + `fail.run()` + return；`downloadsDone==5` 时若 `pendingFrames>0 && !localEof` → fail-closed，否则 return；`failed` 置位后循环自然退出。`downloadsDone` 在 finally 计数（`:444-447`），必定在该 download 的写入完成之后。`checkTimeouts`/`submit` 都 synchronized 在同一个 manager 上，不存在状态竞争；若 timeout 与迟到 target 的 submit 赛跑，最多是在已决定 fail 的会话里多写一帧，`failed` 已置位，pump 仍返回 true（fail-closed，不会返回 clean）。
- `primeInboundStream` guard：只允许未使用过的流（queue empty、deliveredCounts=0、expectedInbound=1）；每个 download 在 `inboundWriteLock` 内首次调用 → 不会重复 prime。旁路 watchdog 只会调 `checkTimeouts`（synchronized），不会观察半初始化状态。
- 失败路径：`submit` 的 `RuntimeException` 被包成 IOException 抛到外层 `catch(Throwable)` → WARN + fail（`:405-410,441-443`）；local write failure 只在 `localEof && !failed` 时静默 return（`:426-436`），其余照旧 fail。M12 的收窄保持有效。
- 测试：`inboundDependencyWaitsForRealtimeThenWritesTargetBeforeDependent`（S2 等待 S1、先 target 后 dependent，且验证 dependency 在线上原样）、`unresolvedInboundDependencyTimesOutAndFailsClosed`（真实 5s）、`queueHardLimitRejectionFailsSessionAndInvokesRemoteAbort`（新 commit）覆盖了实际失败路径。**未覆盖**：`downloadsDone==5 仍有 pending` 的分支、同一时刻多流并发到达的确定性压力；不阻断。

### B. `LsfStreamRouter` hot 链
- `newOutboundPacketFrame`（`LsfStreamRouter.java:46-90`）：target 为 CONTROL/REALTIME/INTERACTION 时取 `lastHotOutboundFrame`，仅当 previous.streamType != target 才设置 dependency=previous.dependencyId()；same-stream 跳过；然后无论是否跨流都 `set(current)`；ENTITY/BULK 不读写指针。`LsfFrameRef.dependencyId` 29 位上限异常被转成 IllegalStateException（fail-closed），测试覆盖。
- 顺序完整性归纳：hot 帧按分配顺序 H1..Hn；跨流 H_i 依赖 H_{i-1}，同流 H_i 在 stream FIFO 中位于 H_{i-1} 之后；由归纳 H_i 必在前 i-1 帧之后交付 → 原 S0/S1/S2 发送顺序被完整保持（含同 tick S0 先于后续 S1/S2）。S0 确实在 `isHotStream` 内；bundle 子包/强制 S0 也走同一个 `newOutboundPacketFrame`（bundle 只改 selection）。
- `validateInboundData`（`:115-126`）：去掉对非零依赖的一刀切拒绝；对同流 `target.sequence() >= frame.sequence()` 拒绝；非法 wireId/seq=0 由 `fromDependency` 拒绝；跨流依赖交由 relay ordering manager。`LsfFrameInboundHandler` 仍严格逐流校验 sequence。
- 测试：`outboundHotStreamsChainAcrossStreamsWhileEntityAndBulkStayIndependent`（含 subsequent same-stream skip 后继续推进链）、`outboundHotPredecessorFailsClosedWhenItsSequenceCannotBeEncoded`、inbound validation 新断言；online smoke 双向 `inboundDependencyFrames>0` 且 clean。
- 残余低风险：① 单流序列超过 `0x1FFFFFFF` 后 `newOutboundPacketFrame` 会每次对跨流 hot 帧抛 IllegalStateException，而 `LsfFrameOutboundHandler.write` 只是 `promise.tryFailure`，**不会主动关 channel**，理论上可能变为静默丢包；需 ~5.36 亿帧，当前仅“29 位限制+异常”备注。② 若 `FrameCodec.encode` 或写失败发生在 `lastHotOutboundFrame.set` 之后，后续 hot 帧会依赖未发送帧 → receiver 5s 超时；属异常路径。均为低概率/非阻断。

### C. `LsfFrameOutboundHandler` pre-sequence staging / promises / flush / close / capacity
- 触发条件严格：`context.isMultiStream() && candidate != null && multiStreamSelection == ENTITY`（`:83`），`descriptorFor` 再验 direction=CLIENTBOUND、state=PLAY、精确 class 在 registry 中、`rotationSlotKey` 合法（`:97-135`）。非候选（Pos/PosRot/其它 S3/所有 hot）都先 `flushPending` 再 `writeFrame`（`:90-91`），因此不会跨过 intervening 操作合并。
- pre-sequence 不变量：`flushPending` 是唯一为 staged 帧分配 sequence 的位置（`:199-236`）；被替换的旧快照从未分配 sequence。测试 `twoConsecutive...` 验证两个 Rot 只消耗一个 seq（ENTITY seq 2），下一帧 seq 3 无 gap；`differentEntityOrGround...` 验证不同 slot 与 intervening 帧保序（seq 2,3,4,5,6）。
- promise：`StagedWrite` 聚合原 promises；REPLACED 时把 `oldTail.payload().promises` 加入新对象（`:151-153`）；`flushPending` 用 aggregate `ChannelPromise` listener 成功→`succeed()`/失败→`fail()`（`:218-226`）；容量满 catch 后 flush 再 offer（`:143-150`）；channel close listener 对 pending 全部 fail（`:176-196`）；`flushPending` 在 channel 非 active 时 `failAllPending`（`:203-206`）。`flushScheduled` 的“任务已排队但被非候选同步 flush 清空，随后新 stage 不再重复排队”路径也正确（旧任务仍会 flush 新项）。
- scheduled flush：`ctx.executor().execute` 下一 turn 执行（`:162-173`），execute 拒绝时同步 flush 兜底；staging 均是 channel event-loop 线程调用（handler 状态/coalescer 无线程竞争）；非 ByteBuf outbound 直接透传不会丢 pending。合并窗口仅同一 event-loop turn 的连续同槽 Rot（docs 已如实说明收益/实测未观测到 staged 日志）。
- 容量：coalescer 默认 1024、handler `MAX_STAGED_FRAMES=32`（`:44,60`）；`LsfPacketCoalescer.offer` 在 totalPending>=max 时抛 IllegalStateException 且 tail 替换仍允许（`:73-75`），handler 捕获后 flush 再重试；因此内存有界（且仅 tiny Rot 可进入）。
- 真实 registry：`LsfCoalescingRuntime` 只注册 `ClientboundMoveEntityPacket.Rot` + CLIENTBOUND + PLAY → `ENTITY_ROTATION_SNAPSHOT`（`LsfCoalescingRuntime.java:23-62`）；`Class.forName(..., false, classLoader)` 失败/`LinkageError` 时空 registry（fail-safe deny）；`LsfPacketPipeline.java:51-89` 只在 exact class/flow/state 命中时记录 candidate，否则显式清空。online smoke 日志（`docs/evidence/phase3.7-online-final-smoke.log:11,20`）证明真实运行时两侧 registry=1；**但没有 staged/replaced 日志 → 真实 Rot 合并没有被实机触发过**（docs §10 已诚实声明，并非 overclaim）。

### D. 测试覆盖（是否覆盖实际失败路径）
- 新增：ordering prime 2、router hot 链/29-bit 2 + inbound 断言、`LsfOutboundCoalescingTest` 3、`LsfCoalescingRuntimeTest` 2、coalescer capacity 1、relay dependency wait / timeout / hard-limit 3 → 全量 175/33 与 README 一致。
- 覆盖了：真实 relay 的依赖等待与顺序写、真实 5s timeout→fail→remoteAbort、hard-limit offer 拒绝→fail、hot 链相邻/同流/跳过/E+B 独立、29-bit fail-closed、pre-sequence 合并/无 gap/promise、不同 slot/onGround/intervening、容量拒绝/替换、registry shape。
- 缺口（均非阻断）：① `LsfOutboundCoalescingTest` 用 dummy `RotationCandidate` + 注入 policy，不是生产 `LsfCoalescingRuntime` 的 real `Rot` Class（无 MC classpath 下无法）；生产路径的 Class 身份一致只由 smoke 日志间接佐证，无自动化。② 没有 “sender hot 链 → outbound handler → relay receiver ordering” 的跨组件集成测试。③ 没有 “全部 FIN 仍有 pending 依赖 → fail” 分支测试。④ 无并发 download 压测/inboundWriteLock 竞争确定性测试；但逻辑简单。⑤ timeout 测试真实 sleep ~5s（较慢但稳定）。

## 非阻断（Medium/Low）备注

1. **5s dependency timeout 与 30s writer stall watchdog 不匹配（Medium）**：`RELAY_DEPENDENCY_TIMEOUT_NANOS=5s` 硬编码（`MultiStreamRelay.java:63`），而发送端 writer stall 容忍 30s；跨流 hot 链下，某 hot stream 的 QUIC 重传/慢发送 >5s 但 <30s 时，接收端会先以 ordering timeout 失败整个会话。这是 fail-closed 策略取舍，但建议可配置/与 stall 预算对齐，并在协议文档写明 5s。
2. **`downloadsDone==5` / 超时分支未测（Low）**；`inboundWriteLock` 期间 localOut.write 阻塞时所有 download 串行等待（pre-existing 的本地写阻塞风险；有 pending 依赖时 5s watchdog 会 fail 释放）。
3. **29-bit 耗尽仅 promise fail 不关 channel（Low，理论）**；`H1` 高水位停读所有流架构未改（文档已明确）；严格 WDRR/高负载/多玩家/长时/性能仍未验收（README/docs 已声明）。
4. **文档不一致（Low，合并后请修）**：`docs/testing-phase3.md:7` 仍写“此 JAR … 尚未接线的 ordering/coalescing 纯核心；不包含任何真实 Packet 合并注册、非零 dependency 或接收端 ordering 接线”，与本分支 §9/§10 及 README 直接矛盾；`:5` 仍写“分支 feature/phase-3-scheduler”。`docs/protocol/scheduling-and-ordering.md` §4.5/§7 仍留有“未设置任何真实 Packet 的 dependency”“不在线上路径”等过期句；README 的“最新 8086977”在 `0b75836` 之后未更新（主代码相同）。这些是文本陈旧，不是 overclaim；没有发现把未验证的 Rot 真实合并收益或严格 WDRR 说成已验收入。
5. `LsfFrameOutboundHandler` 的 candidate/selection 用 channel Attribute 传递，依赖“每个出站 ByteBuf 都紧跟一次 PacketEncoder.encode HEAD”；对正常 PacketEncoder 路径成立；若未来有绕过 encoder 的 raw ByteBuf 写，可能消费陈旧 candidate——当前 MC 1.21.1 PLAY 路径未见此写法（低风险留档）。

## 合并判断

**可合并 main（无剩余 Blocker / High）。** 合入后请保留 experimental/opt-in 边界（依赖链只覆盖 S0/S1/S2、S3/S4 与 hot 流间/epoch/chunk 未覆盖；Rot coalescing 真实收益未验证；H1 高水位停读所有流、30s stall watchdog 前提是 abort 能解除 writer；严格 WDRR/高负载/多玩家/长时/性能未验收），并顺手修正上面第 4 条的陈旧文档句。

---

参考证据：`docs/evidence/phase3.7-online-final-smoke.log`（online 正版、/3 五流、server inboundOrderedFrames=156/inboundDependencyFrames=4、client 697/8、ended clean；registry=1 hosted，无 staged/replaced）、`docs/evidence/phase3.7-dependency-wire-smoke.log`（服务器 inboundDependencyFrames=1 的早期 pilot）、`docs/evidence/phase3.7-dependency-wire-ingame.png`、`docs/evidence/phase3.7-online-final-smoke.png`。测试结果：`build/test-results/test` 33 XML / 175 tests / 0 failures（2026-12-21 02:03）。
