# Phase 3 独立代码审查（task-13）：main `c6e0eae` → HEAD `f381624`（含 `28b7159` 生命周期修复）

- 审查对象：`feature/phase-3-scheduler` HEAD **`f381624`**（2026-12-21 00:28:37 +0800；含 `28b7159` Disconnect 生命周期修复 + docs 提交），基线 `main` `c6e0eae`；`git diff main...HEAD` 共 **43 files，+3359/−26**。
- 审查历程：先对 `4d8a4b7` 做完整审查（B1/H1/H2/H3 + Medium/Low）；lead 通知后补审 `28b7159` 的 `MultiStreamRelay`/`LsfConnectionContext`/`LsfFrameInboundHandler`/`QuicConnectionNegotiator`/`QuicConnectionNegotiatorTest` 与 `f381624` 的 README/testing 文档/evidence，新增 H4 及 M12/M13。行号以 `f381624` 为准（`MultiStreamRelay` 因新增 catch 逻辑，353 行以后相对 4d8a4b7 下移 10 行；其他审查文件未变）。
- **快照注意**：本报告只评价已提交的 `f381624`。审查期间 lead 在工作树陆续做了**未提交**修复（先是 B1 的 `deliveredCounts` + 2 个回归测试；随后还有 H4 的 `close()` 门控、M12 的 catch 收窄、M9 的队列下限、文档等改动与更多测试）。我只对 B1 的 `deliveredCounts` 方案做了独立编译 + probe 验证（「B1 修复跟进」）；其余未提交改动未纳入本报告结论，需在提交后复审。
- 只读：未修改任何源码/测试/构建文件；只写本报告。

## 实测与证据

| 项 | 结果 |
|---|---|
| `f381624` 测试声明 | README / `docs/testing-phase3.md:82` 写 **136 tests / 27 classes**；`git grep -c @Test HEAD` 静态计数确为 **136**（Phase 2D 90 + Phase 3 45 + Disconnect lifecycle 1）。**但** `build/test-results/test` 目前只剩 `TEST-top.lsfstudio.quic.connection.QuicConnectionNegotiatorTest.xml`（4 tests，00:27，过滤运行）：全量 136 的 XML 已被覆盖，我**未能**独立复跑全量 136（pristine 导出里 gradle 需联网解析 `net.neoforged:neoform-runtime:2.0.31`，连接超时/offline 缓存不可用，与分支代码无关） |
| 独立复核 HEAD `f381624` | 从 `f381624` 源重新编译 Phase 3 五个测试包（scheduler/backpressure/ordering/coalescing/bridge）+ HEAD 的 `MultiStreamRelay.java`，用 JUnit Platform Launcher 运行：**48/48 通过**（45 个 Phase 3 新增 + 3 个原有 2D relay teardown 测试） |
| 审查早先（4d8a4b7 时点） | 00:21 的工作树 XML 曾为 **135/135，0 failures/errors/skipped**（4d8a4b7 + 后来成为 `28b7159` 的未提交修复）；当时 `@Test` 静态计数 135 |
| 额外探针（`%TEMP%\phase3-probe\`，未入库） | `OrderingEvictionProbe.java` / `OrderingEvictionProbe2.java`（B1）、`RelayHolProbe.java`（H1）；另对工作树 `deliveredCounts` 修复重跑 probe 1/2：均通过（见 B1 跟进） |

## 结论（先看这里）

**`f381624` 仍不建议按原样合并 main。**

- `28b7159` 确实修掉了正常 Disconnect 的 relay-error 根因（文档 §6 + 单次 2D/2C smoke 证据；新测试 1 个），**但引入一个新的生命周期缺陷 H4**：`onChannelInactive()` 先把 state 置 CLOSED，使之后 `context.close()` 不再执行 `closeAction`；2C 客户端的 `remoteAbort` 恰是 `context.close()` → inactive 之后无法再关 QUIC session 来解阻塞 relay 线程，失败/半关路径可能永久挂起并泄漏 session/线程。**H4 必须修**。
- **B1（ordering 纯核心 delivered-history 逐出）在 `f381624` 仍在**；工作树里 lead 已有 `deliveredCounts` 修复 + 2 个回归测试，经我独立编译验证：ordering manager 8/8、两个原 probe 均通过。需要提交并补齐文档/回绕边界（见下）。
- **H1 不变**：非 HOL 只到高水位（实测 BULK 阻塞填满 4 帧 mailbox + 队列 75% 后 upload 停止读本地 socket，REALTIME 永远出不去；默认≈3MiB/流、总 12MiB；无写超时）。`f381624` 的文档仍未写明这一点，`:105` 的“Realtime 不被 Bulk 长阻塞”仍以验收目标口气列出。**H2**（跨流重排已上线但 receiver dependency 未接线）与 **H3**（relay 新机制零自动化覆盖；stress 每流仅 ~5KiB）同样不变。
- **M12（新）**：`MultiStreamRelay` 下载 catch 在 `localEof` 之后吞掉**一切 Throwable** 只记 debug、不 fail——本地只是 upload 半关时（2D 合同和测试都是 shutdownOutput 半关）下载方向仍应继续收帧，此时对端 reset/协议错误/重编码错误也会被吞，reader 静默退出且不 abort，可能挂起或静默丢数据。

**合并前必须（详见文末）**：① 提交/落地 B1 修复（工作树已写）并补文档、回绕边界；② 修 H4 并补 inactive 后 abort/close 的测试；③ 窄化 M12 的 catch；④ H1 改实现或改文档下架已验收语气；⑤ H2/H3 以 experimental opt-in 定位并补 relay 的 flow-block/高水位/硬限拒绝/WDRR 确定性测试。修完后可按 experimental、opt-in（`multi_stream` 默认 false，`QuicConfig.java:60,85`）合并；不得宣称端到端依赖/线速 WDRR 已验收。

## Blocker

### B1 — ordering 纯核心在 delivered-history 逐出后丢失“依赖已满足”状态（在 `f381624` 仍存在；工作树已有待提交修复）

位置（`f381624`）：
- `src/main/java/top/lsfstudio/quic/ordering/LsfDependencyTracker.java:99-100`（“目标已交付”只靠有界 LRU `deliveredHistory` 判断）、`:123-146`（`satisfy` 释放 waiter 时把它从 pending 删除，同时 `waitersByTarget.remove(frame)` 删掉保护关系）、`:203-215`（裁剪；`waitersByTarget.containsKey(oldest)` 的保护对已交付目标永远命不中——`await` 对历史内目标直接 READY 不登记，`satisfy` 又在释放时删键）。
- `src/main/java/top/lsfstudio/quic/ordering/LsfPacketOrderingManager.java:146-195`：`:159-163` 只查有界历史判 satisfied；`:165-167` `registered==true` 时直接 `break`；`:170-177` 对历史里已看不到的目标重新 `await`；`:183-188` 交付时 `satisfy` 返回的 ready 列表被忽略（只靠后续回扫流队列）。
- 测试缺口：`LsfDependencyTrackerTest.java:94-115` 只测“逐出后 `isDelivered` 为 false、新 `await` 返回 WAITED”，**没有**测“目标已交付/已释放 waiter 在逐出后怎么办”；`LsfPacketOrderingManagerTest.java`（f381624 版）没有任何 history 逐出用例（`:138-152` 的 timeout 用的是永不到达的目标）。

**现象 A（合法依赖被误判并最终整会话失败）**：某帧还在队列里（非队首，按文档只有队首才登记）时，它的依赖目标已被交付；等它成为队首时目标已从有界历史逐出 → `isSatisfied` 为 false → 重新 WAITED → 只能等 `maxDependencyWaitMs`（默认 250ms）后由 `checkTimeouts` 抛 `OrderingException`，按文档必须关闭/重置会话。默认 history=4096 时需要在该队首阻塞的 250ms 时钟窗口内交付 >4096 帧（或注入更小 history；`LsfDependencyTracker(timeoutNanos, maxPendingFrames, maxDeliveredHistory)` 是 public 构造器，文档也说“可通过构造函数注入更小值”）。另外，**任何引用“历史窗口之外已交付目标”的合法依赖**都必然走这条失败路径。

**现象 B（静默永久卡死，`maxDeliveredHistory < maxPendingFrames` 时必现）**：队首 waiter 被 `satisfy` 释放（`registered=true`，已从 tracker.pending 删除）后、在 drain 回扫到它之前目标被裁剪；它变成 `isSatisfied=false && registered==true` → 永远 `break`。它已不在 pending 里，所以 `expire/checkTimeouts` 永远看不到；也不会再被交付 —— `pendingFrames` 永久占用、该流永久卡住，无异常、无超时、无日志。默认 `new LsfDependencyTracker(limits)` 使 `history=maxPendingFrames=4096`，单次 drain 最多再交付 ≤4095 帧，通常掩盖 B；但 manager 的公开 `(limits, dependencies)` 构造器允许独立边界，这不是可以依赖的隐式不变量。

**复现（探针 1，`OrderingEvictionProbe2.java`，history=2 / pending=16）**：
- `A=BULK#1 dep T=CONTROL#1` → `[]`（WAITED, registered）
- `R=REALTIME#1 dep T`、`E=ENTITY#1 dep T` → `[]`
- 提交 `T` → 返回 `[T, R, E]`（`T` 释放了 A，但 A 在 BULK，回扫没来得及走到它）
- 之后：`pendingFrames=1, bulkPending=1, tracker.pendingCount()=0, isWaiting(A)=false, isDelivered(T)=false`；`checkTimeouts(1e12)` **不抛**；再提交 `CONTROL#2` 正常（返回 `[C2]`），A 仍永不交付。

**复现（探针 2，`OrderingEvictionProbe.java`，history=2 / pending=16）**：提交 `B=BULK#1 dep X=ENTITY#10`、`A=BULK#2 dep T=REALTIME#1`（A 在 B 后，未登记）；提交 `T` 交付（B 仍在等 X，A 未登记）；继续交付 `REALTIME#2..#10` 把 T 逐出历史；补齐 `ENTITY#1..#10` 使 X 到达 → 返回 `[X, B]`；A 此刻才成为队首才去 `await(T)`，目标已不在历史 → WAITED；`checkTimeouts(...)` 抛 `OrderingException: Dependency wait exceeded ... for LsfFrameRef[BULK, 2]`（`pendingFrames=1, depPending=0`）。

### B1 修复跟进（工作树未提交的 `deliveredCounts` 方案，已独立验证有效）

- 工作树改法：manager 增加逐流 `deliveredCounts`（连续交付计数，交付时 +1，reset 清零），`drain` 用 `deliveredCounts.get(target.streamType()) >= target.sequence()` 判“目标已交付”，不再查 `LsfDependencyTracker` 的有界历史（`await` 只在确实未交付时登记）；新增 `deliveredCount(StreamType)` 公开方法与 2 个测试 `deliveredHistoryEvictionDoesNotStrandReleasedWaitersInOtherStreams`、`oldDeliveredTargetStillSatisfiesNonHeadWaiterAfterCacheEviction`。
- 我的独立验证（用工作树 ordering 源编译 + JUnit Launcher）：`LsfPacketOrderingManagerTest` **8/8 通过**（6 旧 + 2 新）。原 Probe 1 现在输出 `submit X: [X, B, A]`、`pendingFrames=0, depPending=0`，不再卡；原 Probe 2 输出 `submit T: [T, R, E, A]`、`pendingFrames=0`；`checkTimeouts` 不抛。**B1 的 A/B 两现象均被消除**。
- 仍需在提交前处理：(1) 该修复还未提交（截至报告时 `git status` 显示 M `LsfPacketOrderingManager.java` + M `LsfPacketOrderingManagerTest.java`）；(2) `docs/protocol/scheduling-and-ordering.md:65` “仍被等待的目标暂不逐出”依旧不实，需改写为“manager 以交付计数为准；tracker 的 bounded history 只… ”并删掉/修正该保护叙述；(3) `deliveredCounts >= target.sequence()` 在 uint32 **回绕**（0xFFFFFFFF→1）后会误判（旧 epoch 的计数仍 ≥ 新 sequence）——建议用 `expectedInbound(targetStream)` 的模比较，或对依赖目标显式 fail closed；至少加注释/测试；(4) 直接使用公开 `LsfDependencyTracker.await/isSatisfied` 的调用者仍得到“已逐出→WAITED”语义，若只承诺 manager 层修复请在 javadoc 写明；(5) 外部通过 `dependencyTracker().cancel(A)` 取消已登记帧后 A.registered 仍 true、且 isDependencySatisfied 仍 false → 仍会永久 break；manager 没有暴露 cancel，但 tracker 被公开暴露，建议守卫或在 cancel 后让 drain 抛错；(6) `trimDeliveredHistory` 的“仍被等待目标保护”分支对 delivered 目标无效，可删或修正。

## High

### H4（`28b7159` 新引入）— `onChannelInactive()` 置 CLOSED 让之后的 `context.close()` 变 no-op：2C `remoteAbort` 失效，失败/半关路径可能永久挂起与 session/线程泄漏

位置：`src/main/java/top/lsfstudio/quic/connection/LsfConnectionContext.java:226-232`（`onChannelInactive` 只 `state.set(State.CLOSED)`）与 `:234-245`（`close()` 仅当 `previous != State.CLOSED` 时才 `closeActionRan.compareAndSet(false,true)` 并执行 `closeAction`）；`QuicConnectionNegotiator.java:115-118, 155-158`（客户端 context 标记 defer）；`src/main/java/top/lsfstudio/quic/client/QuicClientBridge.java:377`（2C `StreamRelay.pump` 的 `remoteAbort = () -> negotiated.context().close()`）；`StreamRelay.java:45-50, 85-93`（失败时靠 `remoteAbort` 解阻塞 `remoteIn` 并等 `finished.await()`）；`QuicClientBridge.java:335-338, 385-390`（`negotiated.close()` 在 `serve*` 的 finally）。

论证：客户端 Minecraft channel inactive → `LsfFrameInboundHandler.channelInactive` → `context.onChannelInactive()`：state 变 CLOSED，但 `closeActionRan` 仍为 false、`closeAction`（`session::close`）没跑。之后任何 `context.close()` 都因 `previous == State.CLOSED` 而直接返回，`closeAction` **永远不会执行**。`Negotiated.close()`/`NegotiatedMulti.close()` 的新 finally 只在 `session.isOpen()` 时 `session.close()`，是唯一的兜底；但它只有在 `pump()` 返回后的 `serve*` finally 才被调用。
- 2D 多流：`remoteAbort = () -> active.close(RELAY_ERROR, ...)` 直接关 `QuicMultiStreamSession`，不受影响。
- **2C packet-aware**：`remoteAbort = () -> negotiated.context().close()` 在 inactive 之后是 no-op。正常 Disconnect smoke 能过，是因为本地 socket 关闭让 `StreamRelay` 走“干净 EOF → remoteHalfClose(FIN) → 等对端 FIN”路径，不调用 fail。若在 inactive 之后本地 socket 的读/写抛错触发 `fail()`（例如 RST、写已关 socket 导致 `SocketException`，或 downstream 写本地失败），另一方向仍阻塞在 `remoteIn.read` 时，`remoteAbort` 无法关 session → `StreamRelay.pump` 的 `finished.await()` 永不返回 → `servePacketAware` 到不了 finally `negotiated.close()` → 线程 + QUIC session 泄漏。修复前 inactive 已立即关 session，两个 copy 都会立刻异常退出，不会挂。这是 `28b7159` 引入的回归。
- 另外，`LsfConnectionContext.close()` javadoc 仍写 “safe in any state”，但读取方现在若只调 `context.close()`（不调 `Negotiated.close()`）将无法关闭 transport；外部调用者（未来/测试）容易踩坑。

现有测试：`QuicConnectionNegotiatorTest.java:79-97`（`relayManagedChannelInactiveClosesPipelineStateButKeepsSessionOpenUntilNegotiatedClose`）只验证单流 packet-v2：`onChannelInactive()` 后 `context.isClosed()` 且 `session.isOpen()`，然后 `negotiated.close()` 后 session 关闭；**没有**覆盖 inactive 后 `context.close()`/`remoteAbort` 是否还能关 session、多流 `NegotiatedMulti`、经 `LsfFrameInboundHandler.channelInactive` 的实际路径、以及失败路径不挂。既有 `LsfConnectionContextTest` 的 “`ctx.close()` 必须关 session”（QuicConnectionNegotiatorTest:72 一带）仅在未 inactive 的 context 上成立。

修复建议：`close()` 的 `closeActionRan.compareAndSet(false, true)` 不应依赖 `previous != CLOSED`——state 只是标志，关闭动作以 `closeActionRan` 单条件门控并幂等；或在 context 加 `closeTransport()` 并在 2C `remoteAbort` 直接 `negotiated.session().close()`。同时在 `onChannelInactive` 的 javadoc 说明它不关 transport、必须由 `Negotiated.close()`/`closeTransport()` 收尾。补测试：inactive 后 `context.close()`/`remoteAbort` 能关 session；inactive 后 `StreamRelay` 的失败路径不挂。

### H1 — “非 HOL”只到高水位为止：持续阻塞的 BULK 会把全部流重新卡住（已实测）；与验收目标/证据措辞不符

代码：`MultiStreamRelay.java:142-151` —— 单 upload 线程在 `queuedBytes(当前流) >= 75% 单流硬限(默认 4MiB → 3MiB)` 或 `totalQueuedBytes >= 75% 16MiB=12MiB` 时 `lock.wait(50)`、**停止读本地 socket**；`:194-221` mailbox 满（`:49-53`：4 帧 / 1MiB）只让 `flow.blockStream` 使 scheduler 不再选该流；`:241-288` 每流 writer。因此 BULK writer 阻塞后：mailbox 收 4 帧（≤1MiB）→ BULK 队列涨到 3MiB → upload 停读全部帧（包括排在本地 TCP 缓冲里的 REALTIME/S0/S1）→ 只要 BULK 不前进就整体停摆；没有超时，永久阻塞的 writer 会让 pump 的 `finished.await()` 永久挂起。

**实测（`RelayHolProbe.java`，用较小自定义 limits 缩短阈值：per-stream 128KiB / total 512KiB，同一代码路径）**：BULK writer 在第 1 帧的 write 中被 latch 挂起 → 写入 24 个 16KiB BULK 帧 + 1 个 REALTIME 帧 → 等 1.5s：`REALTIME peer input available = 0`（**REALTIME 被卡住**）；解除 BULK 后才到达（`available=22`），最后 pump clean 返回 false。默认 4MiB 阈值只是把同样现象推迟到约 3MiB BULK 积压（或总 12MiB）。

**与文档对照**：`docs/protocol/scheduling-and-ordering.md:34` 的“一个 stream 的 Kwik 写阻塞不会挡住其他 stream 的 scheduler 准入”**字面成立**；但 `:105` 验收目标“Realtime 不被 Bulk 长阻塞”、README（f381624 版 Phase 3 段）“BULK 写阻塞时 REALTIME 仍前进”读起来是端到端非 HOL，实际只保证 pause 之前。`:37`、`:107` 有“不是严格线速/没有实机吞吐证据”的边界，**但都没点出单 upload 线程高水位暂停会把 HOL 带回来且无超时**；`f381624` 的文档更新（§6）也未涉及。对应测试 `MultiStreamRelayTest.java:100-207` 只发 1 个 BULK 帧 + 2 个 REALTIME，BULK mailbox 从未满（需 5 帧/1MiB）、更未到高水位，所以不可能发现。

**要求（合并前二选一或都做）**：(a) README / protocol / testing-phase3 写清“非 HOL 仅限有界缓冲（默认≈3MiB/流、≈12MiB/总）；到达高水位后 upload 暂停所有流；writer 阻塞无超时”，把 `:105` 从验收目标/已验收语气改为未验收目标；(b) 改实现保住非 HOL（upload 不能因单流高水位停止读本地 socket：per-stream spool / 真正非阻塞写 / 有界慢流处理，并给阻塞写超时与观测），同时补一个跨过 mailbox + 高水位的确定性测试。

### H2 — 3.3b 改变了跨流发送顺序却没有接收端 ordering/dependency 兜底；实机证据只覆盖一条简单路径

`da6813e` 之后 upload 不再按本地到达顺序写 QUIC，而是 WDRR 加权选择 + 5 个 writer 并行写（可重排跨流帧、交错到达）；但 `Frame.dependency` 线上仍恒 0（2D 固定值），`LsfPacketOrderingManager` 未接任何线上入口（grep 仅测试引用；README 与 `docs/protocol/scheduling-and-ordering.md:78-80` 也承认）。实机证据：`f381624` §6 新增的 2D `/3` 与 2C `/2` Disconnect smoke（分别约 30s，登录进服→菜单 Disconnect→回到多人列表；2D 17/91/47 out 帧），仍未执行交互/攻击/使用物品（`docs/testing-phase3.md:40,46,70`）。这是本分支最实质的行为变化：2D 时至少提交顺序与本地顺序一致，现在主动重排而无依赖屏障。鉴于 `multi_stream` 默认 false、属 experimental，可按实验特性 merge；但合并说明必须写清“3.3b 可实验启用；跨流顺序仍是已知风险，依赖跨流顺序的交互路径未验收”，并且最终验收前对 S2 交互 / S1 传送 / S0 方块更新 / S4 区块做回归，或先接上接收端 dependency。

### H3 — 新接入的 relay 机制（高水位/backpressure、mailbox flow-block、WDRR 选择、offer 拒绝）自动化覆盖为零；现有“非 HOL/顺序”测试不证明接入正确

- 非 HOL 测试（`MultiStreamRelayTest.java:100-207`）只证明“有独立 writer、锁/框架没挡住 REALTIME”；1 个 BULK 帧远未触及 mailbox 上限（4 帧/1MiB）、`flow.blockStream/unblockStream`（`MultiStreamRelay.java:219-221,270-272`）、高水位暂停/恢复（`:142-151`）、硬限拒绝→fail（`:136-141`）。
- 顺序 stress（`:211-256`）每流 64 帧 × 64B payload（含头约 5KiB/流）而 `PipedInputStream` 缓冲 64KiB（`:55-63`），writer 从不阻塞、队列远低于 3MiB 高水位；它只验证出方向在“无背压、无竞争”下的 FIFO，不验证 WDRR 权重/公平、flow-block 恢复、并发入方向或任何上限行为。
- 全部 relay 测试用 `PACKET_TRANSPORT`（4MiB/流、16MiB/总），没有用小 limits 触发 relay 的阈值；`LsfFlowController`/`LsfBackpressureController` 的单测通过不等于接线正确。新增的 `28b7159` 测试也不覆盖本地 EOF 之后 download 抛错的分支与 `remoteAbort`。
- 建议至少补：(1) 小 limits 下高水位暂停→writer 解除→upload 恢复；(2) mailbox 满→`flow.block`→别的流仍可出→writer 消费后 unblock；(3) `offer` 被硬限拒绝→pump 返回 true + abort + 本地 socket 关闭；(4) 多流持续 backlog 时 WDRR 确实按权重/不只轮转；(5) 远端 4/5 FIN 在 grace 内到齐与超时两边界；(6) `28b7159`：inactive 后 remoteAbort 仍能关 session / 失败路径不挂。第 (1)(2) 会直接暴露 H1。

## Medium

- **M12（`28b7159` 新引入）— 下载 catch 在 `localEof` 后吞掉一切 Throwable 太宽**：`MultiStreamRelay.java:353-365`。`localEof` 只是本地 upload 达到 EOF，2D 合同明确“local EOF 之后远端→本地 readers 仍继续直到对端 FIN”（`MultiStreamRelayTest` 的 clean 测试也用 `localPeer.shutdownOutput()` 半关）；此窗口内下载方向的协议错误（`frameType != MINECRAFT_PACKET`、streamType 不匹配、重编码失败 `FrameFormatException`→IOException）以及对该流的 reset 都会被静默降为 debug、该 download 线程退出且不 `fail`/不 abort，剩余读者可能永久等不到 FIN（pump 挂住）或已丢该流数据而会话不报错。注释“upload has already closed all five outputs”也不总成立（localEof 在 drain 前就置位，upload 还可能在高水位等待）。建议只吞掉**预期**的 teardown 异常（如 `StreamClosedException`/本地 socket 已完全关闭导致的写失败），协议/格式类错误仍应 WARN+fail；或待本地 socket 双方向都确认关闭（如 `local.isClosed() || local.isOutputShutdown()` 等）才降级，并补一个“localEof 后下载遇到协议错误必须 fail”的测试。
- **M13 — `28b7159` 生命周期测试仅覆盖单个正常场景**：`QuicConnectionNegotiatorTest.java:79-97` 不覆盖多流 `NegotiatedMulti`、不经过 `LsfFrameInboundHandler`、不测 inactive 后 `context.close()`/`remoteAbort`（见 H4）、不测 `MultiStreamRelay` 的 localEof 后异常分支。本次 2D/2C smoke 各一次（offline dev，正常菜单 Disconnect）；文档 §6 已诚实写明“没有 online 正版、高负载/多玩家/长时验收”。
- **M1 — `LsfPacketCoalescer` 无容量/字节上限**（`LsfPacketCoalescer.java:44-59`）：未接线，接入前必须加背压/上限，否则慢发送端下 staging 内存无界。
- **M2 — `LsfPacketOrderingManager.submit` 满限额时连“释放帧”也不收**（`:92-94`）：`pendingFrames >= maxPendingFrames` 无条件抛错；队列打满后能立刻释放 waiter 的依赖目标也进不来 → 只能整会话失败（文档说 OrderingException = fail/reset，不算 bug；请注释明确）。
- **M3 — `LsfQueueManager` 预算只按 wire bytes，不限制帧数、不计对象开销**（`:84-101`）；`LsfQueuedFrame` 构造与 `wireBytes()` 各 clone 一次（`:16-22`），upload→offer 与 writer 每帧各额外拷贝；默认 4MiB 的极小帧可放数十万对象，真实堆远大于预算。建议加帧数上限或文档注明“按 wire bytes 近似”。
- **M4 — 无 liveness 超时；`remoteAbort` 契约未覆盖 writer**：`fail` 只在异常路径触发；writer 永久阻塞（对端不读/不发 MAX_DATA）时无超时；`finished.await()`、高水位 wait、`lock.wait(50)` 都无整体 deadline。`pump` javadoc（`MultiStreamRelay.java:58-65`）只说 remoteAbort 要解除 readers，未说也必须解除 writer 阻塞；测试 fixture 的 `abortAction` 也只关 remoteWriters。请写进 javadoc 并评估 fail 路径超时。
- **M5 — “过期” overclaim**：`docs/protocol/scheduling-and-ordering.md:43` 说“pending/等待/过期由 `LsfQueueManager` 的 `totalQueuedBytes`/`oldestAgeNanos` 提供”，但没有过期实现，`oldestAgeNanos` 主线无调用者（仅测试）。
- **M6 — 文档“仍被等待的目标暂不逐出”与实现不符**（`:65`，见 B1）。
- **M7 — `LsfSequenceTracker` 读访问器未同步**（`:24-37`）；`nextOutbound`/`expectedInbound` 无 synchronized，写方法有；按类注释跨线程用有可见性/数据竞争。
- **M8 — `LsfBackpressureController.highWatermarkBytes` 用 floor**（`:51-53`）：极小 limits 下可为 0，`evaluate` 永远 DELAY，relay 每次 offer 后都等；默认 4MiB 不触发。
- **M9 — `ProtocolLimits` 不校验 `maxFrameSize <= maxStreamQueuedBytes`**（`ProtocolLimits.java:42-61`）：自定义 limits 可让合法最大帧大于单流队列硬限 → relay `offer` 得 `REJECTED_FRAME_TOO_LARGE` 并判会话失败；默认 `PACKET_TRANSPORT`（≈2MiB < 4MiB）没问题。
- **M10 — evidence 小不一致**：`docs/testing-phase3.md:51` 写“同一隔离 Youer 25570 服务端继续运行”，但同节 evidence 的 server 段在 23:55:38/23:55:51 有完整启动与监听日志（2D smoke 23:53:02 已结束），应为重启过的实例。另 JAR 大小/SHA 的对照：`docs/testing-phase3.md:5-6` 已把最新 JAR 更新为 9,727,718 / `1BD0…24FA`（与当前 build/libs 一致）；§2 的旧 9,727,238 / `97A2…0A3` 标为旧 JAR。§6 的 2D/2C smoke 用的是修复构建。
- **M11 — `LsfFrameRef.dependencyId` 用 `StreamType.ordinal()`**（`:33`）而非 `wireId()`（现两者一致）；wire 编码依赖枚举顺序，建议改用 `wireId()` 或断言相等。

## Low / nits

- `LsfConnectionContext.close()` javadoc “safe in any state” 在 H4 修复前具有误导性（inactive 后 close() 不再关 transport）。
- `LsfDependencyTracker` 的 `Math.multiplyExact(maxDependencyWaitMs, 1_000_000)`（`:36`）对异常大 limits 抛 ArithmeticException；`await` 不拒绝“已交付帧再次 await”，重复 `satisfy` 不更新 LinkedHashSet 位置。
- `expire` 基于调用方 `nowNanos`，未注明必须单调不减；时钟回拨会令等待不过期。
- `MultiStreamRelay` 在读循环因 `failed` 退出时也会 `localEof.set(true)`（`:153`）；返回值取 `failed` 所以无功能影响，但易误读。
- `pump` 启动段只 catch `RuntimeException`/`InterruptedException`（f381624 `:390` 左右，原 :380-387 下移）；`Thread.start()` 抛 Error 时已启动线程/latch 遗留。
- 测试依赖 `Thread.sleep(100/150/200/250)` 与 5s 截止；慢 CI 建议改 latch/条件等待。
- 每会话 12 个 platform 线程（upload + scheduler + 5 writers + 5 downloads）；从 2D 的 6 个翻倍。
- `LsfQueueManager.offer` 的 `FrameFormatException` 以 unchecked `IllegalArgumentException` 抛出、文档未写；`LsfBackpressureController.connectionWritable` 与 `LsfFlowController.connectionWritable` 在 relay 中从未被设置，连接级可写状态纯理论。

## 测试是否 truly cover — 核对表（含 f381624）

| 区域 | 用例数 | 覆盖了 | 缺口 |
|---|---:|---|---|
| WDRR 核心 | 7 | 默认权重/预算、等长帧 28 次精确计数、单活跃超大帧、空队列复位、reset、非法参数 | 无变长帧字节比例的多轮断言（我用 JS 复刻随机/变长模拟得字节比 10.01/8.00/6.00/3.00/1.00，核心本身正常）；无 candidate 子集（flow-blocked 缺席）语义；无“配额累积跨多轮/空窗后重新入队”的直接断言 |
| 队列/背压/flow | 9 | FIFO/字节释放、拒绝不改状态、超大帧、水位 DELAY、硬限 REJECT、不可写 DELAY、flow 状态、clear/age | 无并发测试；无高水位 floor 到 0 的边界；`evaluate` 无线上调用（文档已承认） |
| ordering 核心 | 17（工作树 +2 未提交） | 编解码边界、序号校验/回绕、WAITED/READY/级联/环/上限/超时、队列阻塞、reset | **f381624 未覆盖 delivered-history 逐出 × waiter（B1）**；工作树新增 2 个（我已验证通过）；“仍被等待目标不逐出”保护分支不可达；无 `satisfy` 对 pending 帧/重复 satisfy/取消后 `registered` 残留等 |
| coalescing 核心 | 10 | 白名单精确 Class/方向/state/slot/stream、尾替换、打断不丢、poll 后不可替换、空 registry deny-by-default | 无容量/上限（实现也没有，M1）；无与 sequence/outbox 的集成；无真实 Packet 注册（文档已承认） |
| relay | 2 新 + 3 旧 | 每流 writer 不被 BULK 阻塞；本地 EOF 等 drain 后 FIN；出方向 64×5 顺序；原有 3 个 teardown | 没碰 mailbox 满/flow block/unblock、高水位暂停/恢复、硬限拒绝→fail、WDRR 权重；stress 数据量 ~5KiB/流 << 管道 64KiB；只测出方向；未测 localEof 后异常分支 |
| Disconnect 生命周期 | 1 新（QuicConnectionNegotiatorTest 共 4） | packet-v2 `onChannelInactive` 后 context=CLOSED/session=open，`negotiated.close()` 后 session 关闭 | 未测多流 `NegotiatedMulti`、未走 handler 实际路径、未测 inactive 后 `context.close()`/`remoteAbort`（H4）、未测失败路径不挂 |

HEAD `f381624` 静态 @Test = **136**，与 README（`:54`）与 `docs/testing-phase3.md:82` 的 136 一致；27 个测试类（无新测试类）。但当前 `build/test-results` 只有 00:27 过滤跑出的 `QuicConnectionNegotiatorTest` 4 个 XML，全量 136 的持久证据不在；我独立重跑 HEAD 的 Phase 3 五包 **48/48 通过**。`4d8a4b7` 时点的 135 全绿 + B1 探针说明“全绿”曾覆盖不到 B1；工作树修复后 ordering manager 8/8 + 原 probe 均通过。

## Docs / evidence overclaim 核对（f381624）

1. `docs/protocol/scheduling-and-ordering.md:65` “仍被等待的目标暂不逐出”——实现上对 delivered 目标无保护（B1），`f381624` 未改；工作树 manager 修复后此句仍不准确，应改。
2. `docs/protocol/scheduling-and-ordering.md:105` 验收目标 “Realtime 不被 Bulk 长阻塞” / README Phase 3 段 “BULK 写阻塞时 REALTIME 仍前进” vs H1 实测：`f381624` 仍未增加“仅在有界缓冲内（≈3MiB/流、总 12MiB），高水位后全部暂停、writer 无超时”的边界；`:37/:107` 的“不是线速/无实机指标”方向对但没有这一点。
3. `docs/protocol/scheduling-and-ordering.md:43` “过期由 … `oldestAgeNanos` 提供”——没有过期实现、主线无调用者（M5）。
4. `docs/testing-phase3.md:51` 服务端“继续运行” vs evidence 的 23:55:51 新启动日志（M10）。
5. **f381624 新增文档的核对**：README `:54` 的 **136 tests** 与静态计数一致（但全量 XML 当前缺失，见实测）；`docs/testing-phase3.md:78-87` §6 对 `28b7159` 根因/修复/新测试/2D+2C smoke 的描述与代码、evidence 日志（`docs/evidence/phase3-teardown-fix-smoke.log`）一致；§6 明确“仍没有 online 正版、高负载/多玩家/长时验收”、旧 §2/§2b 标注为修复前历史证据，诚实。§6 没提 H4/H4 的失败路径，不能说“生命周期问题已解决”；“非本地 EOF 的错误仍 WARN+fail”对 `localEof` 之后的协议错误不成立（M12）。
6. **核对为真实/无 overclaim**：135→136 的计数变化；45 个 Phase 3 新增 + 1 个 lifecycle；JAR 9,727,718B / `1BD0F6E8…24FA` 与当前 build/libs 一致（旧 9,727,238 / `97A2…0A3` 已标为旧）；五流帧计数镜像；ordering/coalescing 未接线、sender dependency 恒 0、registry 无生产注册、未做高负载/多玩家/长时/online 2D——README 与 `docs/testing-phase3.md:3,44-47,70,75` 都如实声明。
7. `docs/testing-phase3.md:13-14` 对两条新增 relay 测试的描述本身真实；但不足以支撑“3.3b 接入已验证”（见 H3）。

## 已核对无问题的点（摘要）

- **relay 并发/生命周期（4d8a4b7 主体，f381624 仍成立）**：`mailboxes`/`mailboxBytes` 只在 relay `lock` 下变更；`queues` 自有 monitor；锁序只有 `lock → queues/flow/scheduler`（upload 先 `offer` 再取 lock，无反向持锁），无死锁环；`fail` 为 CAS(true)+close(local)+abort+`notifyAll`；writer 仅在 mailbox 空且（failed ‖ localInputDone && 全局无待发）时退出（`MultiStreamRelay.java:246-260`）；当前帧在 write+flush 返回前始终留在 mailbox 计数内（`:261-274`），所以 `hasPendingOutbound` 不会提前变空、upload 不会提前 FIN；scheduler 仅在 `localInputDone && !hasPendingOutbound` 时返回（`:191-193`）；`finished` 计数 12 = upload + scheduler + 5 writers + 5 downloads（`:90-91`），与启动一一对应；本地上传 EOF：先置 `localEof`，再置 `localInputDone`，等 queues+mailboxes 全空后 close 五个 outputs（`:153-172`）；远端五 FIN 的 500ms grace watchdog 未被本分支改动；原 3 个 2D teardown 测试与新增“EOF 后排队帧写完再 FIN”均通过。
- **WDRR 核心**：`LsfStreamScheduler.next` 与文档 §2.2 逐步一致（round 仅对非空流加 quantum、空流 reset、cursor 保持选中流、`deficit>0 && (>=head || ready==1)`、单一非空流允许负 deficit 偿还、空集返回 null 并 reset）；等长/变长模拟比例正确、长期 backlog 的低优先级不会永久饥饿；`LsfDeficitState` 精确算术+参数校验；`LsfSchedulingPolicy` 初始权重/不可变拷贝/参数校验正确。
- **其余纯核心**：`LsfQueueManager.offer` 同步原子、先编码后逐项限额校验、拒绝不改状态；poll/clear 记账正确。`LsfBackpressureController` 75% 水位与硬限优先级与文档一致。`LsfFlowController` 状态/只读快照正确。`LsfCoalescingPolicy` 的 stream/class/direction/state/slot/语义 6 元匹配与 deny-by-default 正确。`LsfPacketCoalescer` 只替换队尾、打断不丢、poll 后不再合并正确。`LsfFrameRef` 29/3 位打包与 0/越界/非法 ordinal 拒绝正确。`LsfSequenceTracker` 回绕 0xFFFFFFFF→1 正确（读可见性见 M7）。
- **28b7159 正常路径**：客户端 relay-owned context 的 `channelInactive` 不再立刻关 QUIC；`Negotiated.close()`/`NegotiatedMulti.close()` 的 finally 在 pump 正常返回后关 session；服务端 context 未标记、行为不变；`Negotiated.close()` 幂等（session.isOpen 检查）。正常 Disconnect 的 2D/2C `ended (closed)` 有 evidence；H4 只在 inactive 后的失败/半关路径。
- 文档未发现“把纯核心说成已接线上”或“宣称实机 WDRR/吞吐结论”的表述（除 H1 的边界缺失及 M5/M6 两句外）；未发现改动原有 2D 测试断言。

## 合并前必须做（按优先级）

1. **B1**：提交并完成工作树 `deliveredCounts` 修复（我已验证可解两探针 + 8/8 ordering manager）；同时改 `docs/protocol/scheduling-and-ordering.md:65`，处理 0xFFFFFFFF 回绕边界、`LsfDependencyTracker` 直接调用的语义说明、外部 cancel 后的 `registered` 残留；把两个 probe 场景作为回归测试（工作树已有 2 个）。
2. **H4（28b7159）**：修 `onChannelInactive` 后 `context.close()` 不再跑 closeAction 的问题（`close()` 用 `closeActionRan` 单条件门控，或 2C `remoteAbort` 直接关 `negotiated.session()`/新增 `closeTransport()`），并补 inactive 后 abort/close 能关 session、失败路径不挂的测试；否则 2C 失败/半关路径可能永久挂起并泄漏线程/session。
3. **M12**：把 `MultiStreamRelay` 下载 catch 的 localEof 静默范围缩到预期 teardown 异常；localEof 后协议/格式错误仍 fail；补“localEof 后下载遇到协议错误必须 fail”的测试。
4. **H1**：二选一——(a) README/protocol/testing-phase3 写清“默认≈3MiB/流（或总 12MiB）之后 upload 暂停所有流、writer 无超时”，改写 `:105` 与 README 的已前进语气；或 (b) 改 upload 调度为不在单流高水位停读本地 socket 并加写阻塞超时/观测。补一个跨过 mailbox+高水位的 relay 确定性测试。
5. **H2/H3**：把 3.3b 以 experimental opt-in 定位写清（不得声称端到端依赖/已验收）；至少补 relay 的 flow-block/unblock、高水位暂停恢复、硬限拒绝→fail、WDRR 准入四类确定性测试；交互/传送/方块更新/区块路径回归或接收端 dependency 接线列为合并后必须验收项。
6. **Medium**：M1（coalescer 容量）必须在接线上线前解决；M4（无超时、`remoteAbort` 需解 writer）、M5/M6 文档、M8/M9 小边界、M10 evidence 措辞；其余 Low 可跟进。

---

附：探针源码在 `%TEMP%\phase3-probe\`（未写入仓库；用 `build/classes/java/main` 编译即可复跑）：`OrderingEvictionProbe.java`（探针 2）、`OrderingEvictionProbe2.java`（探针 1）、`RelayHolProbe.java`（H1）。HEAD 的独立导出在 `%TEMP%\phase3-review-f381624`；独立测试编译/运行产物在 `%TEMP%\phase3-verify-head`；对工作树 `deliveredCounts` 修复的验证在 `%TEMP%\phase3-verify2`。
