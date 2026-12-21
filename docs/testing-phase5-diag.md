# Phase 5A/5C 最小诊断实现 — 内存指标快照、格式化与命令权限逻辑

- 日期：2026-12-22（UTC 2026-12-21 晚）。
- 分支 / 基线：`feature/p5-diag-team`，worktree `.worktrees/p5-diag`，已 rebase 到 `main` `be72934`（含 Phase4E pin 轮换 `e7a3a72` 与 Phase4F `9984683`；原提交 `ad89d67` 基于 `f1c8f99`，rebase 后为单一 commit，HEAD 以 `git log` 为准）；未 push。
- 结论：Phase 5A 的最小内存诊断已实现并接入现有路径；Phase 5C 只完成了**可单测的权限 / 子命令分发 / 文本格式化**逻辑，**没有注册 NeoForge 命令**。Phase 5B 的 HUD/诊断界面、Phase 5D 的 Youer 真实 IP 修复、Phase 5E 的 Youer 核心集成均**未做**，本文件不宣称这些能力。
- 全量测试（rebase 后）：**258 tests / 46 suites / 0 failures / 0 errors / 0 skipped**（JUnit XML 合计耗时 68.78 s，Gradle 墙钟 1m46s）；rebase 前分支自己运行为 225 tests / 41 suites（全绿），改动前原始基线为 203 tests / 37 suites。新增 22 个测试（4 个新测试类共 21 个，加上真实协商器测试类新增 1 个）；rebase 后 Phase4E/4F 的 `PinRotation*`、`CompatibilityMatrixTest` 等全部通过。
- 范围声明：全部验证是 JVM 单元/集成测试（真实 `MultiStreamRelay`、真实 loopback TCP socket、真实 Kwik QUIC 握手 / `QuicConnectionNegotiator`），**不是** Minecraft 实机、不是 NeoForge 命令运行、不是 Youer 实机，也没有碰 25565 或启动游戏/服务端。

## 0. Rebase 到 main be72934（Phase4E Pin 轮换保留）

- 原诊断提交 `ad89d67` 基于 `f1c8f99`；main 在期间合入 Phase4E `e7a3a72`（`PinRotationPolicy` / `ServerPinResolver` / `withoutEndpointBinding` 等）和 Phase4F `9984683` / merge `be72934`。已将 `feature/p5-diag-team` rebase 到 `be72934`，仍为单一 commit（无 merge commit）。
- 唯一冲突文件 `connection/QuicConnectionNegotiator.java`：保留 Phase4E 的 `CertificatePin` 兼容重载 + `PinRotationPolicy` 重载、`logicalPolicy.appliesTo(logicalHost, logicalPort)` 的 `PIN_SCOPE_MISMATCH` 作用域拒绝，以及 `dialPolicy = logicalPolicy.withoutEndpointBinding()` 后传给 `QuicClientTransport.connect/connectMultiStream`；同时保留诊断的 `context = null`、`registerClientDiagnostics(...)` 注册 / Kwik 统计 / reconnect ordinal、失败 catch 的 `context.close()` 清理与文件尾 helper。两处冲突的旧 `dialPin` 行已丢弃，没有回退 pin 语义。
- `client/QuicClientBridge.java` 自动合并成功：`findPinPolicy` / `ServerPinResolver` / `PinRotationPolicy` / `withoutEndpointBinding()` 等 Phase4E 语义完整保留；`git diff main -- QuicClientBridge` 只剩诊断的 `recordFallback` / `recordFailure` 与多流 relay 的 `LsfConnectionMetrics` 参数；2C/2D preflight 传入 `PinRotationPolicy` 不变。
- 其他改动（`MultiStreamRelay` / `LsfConnectionContext` / `QuicServerService` / `LsfStreamScheduler` / diagnostics 包 / 测试 / 文档）无冲突。
- rebase 后测试：`gradlew.bat --offline test` → `BUILD SUCCESSFUL in 1m 46s`；JUnit XML **46 suites / 258 tests / 0 failures / 0 errors / 0 skipped**（68.78 s）。诊断新增类全部通过：`LsfDiagnosticsCoreTest` 15、`LsfRelayDiagnosticsTest` 3、`LsfDiagnosticsConnectionLifecycleTest` 2、`LsfSchedulerDeficitDiagnosticsTest` 1、`QuicConnectionNegotiatorTest` 6；Phase4E `PinRotationIntegrationTest` 5 / `PinRotationPolicyTest` 9、Phase4F `CompatibilityMatrixTest` 6 也全绿。

## 1. 新增与修改的文件

新增主代码（`src/main/java/top/lsfstudio/quic/diagnostics/`，纯 Java，不引用 Minecraft / NeoForge 类）：

| 文件 | 作用 |
|---|---|
| `LsfDiagnosticsManager` | 进程内静态注册表、全局 fallback/reconnect 计数、最近故障环形缓冲、服务状态、`snapshot()`、`resetForTests()` |
| `LsfConnectionMetrics` | 单个连接的诊断句柄：挂接 relay 采样器 / Kwik 统计采样器 / reconnect ordinal |
| `LsfConnectionSnapshot` / `LsfRelayMetrics` / `LsfStreamMetrics` / `LsfQuicStats` / `LsfServiceStatus` / `LsfFailureRecord` | 不可变快照记录 |
| `LsfTransportMetrics` | 聚合快照 + 由连接列表计算的合计（队列、spill、dependency、tx/rx 等） |
| `LsfRelayMetricsSource` / `LsfQuicStatsSource` | 按需采样接口；`LsfQuicStatsSource.of(QuicConnection)` 适配 Kwik `getStats()` |
| `LsfRole` / `LsfFallbackReason` / `LsfReconnectTracker` | 角色、TCP fallback 原因、有界 LRU 重连计数 |
| `LsfDiagnosticsSubcommand` / `LsfDiagnosticsAccess` / `LsfDiagnosticsCommand` / `LsfPlayerStatus` | Phase 5C 的可单测子命令解析、权限策略、纯分发器、players 行模型 |
| `LsfDiagnosticsFormatter` | status / players / connections / diagnostics 四种纯文本格式化 |

修改的现有文件：

- `connection/QuicConnectionNegotiator.java`：客户端 2C / 2D 协商成功后注册 `CLIENT` 连接、挂接 Kwik 统计源、记录 logical host:port 的 reconnect ordinal；失败时 `context.close()` 也会清理。
- `connection/LsfConnectionContext.java`：`close()` 与延迟关闭分支 `onChannelInactive()` 立即调用 `LsfDiagnosticsManager.onContextClosed(id)`（幂等）。
- `server/QuicServerService.java`：启动成功后写入服务状态、清理时写 STOPPED；服务端 2D `startMultiSession` 与服务端 2C `handlePacketAwareStream` 注册 `SERVER` 连接并挂接 Kwik 统计源；2C 的 `lsf-quic/2` 改用 `ConnectionStreamHandler` 以便拿到 `QuicConnection`（行为不变，仍走原 `StreamRelay`）；多流 relay 传入连接诊断句柄；关键失败路径写入最近故障。
- `client/QuicClientBridge.java`：在确实选择普通 TCP 的分支记录 fallback 原因；在 preflight / tunnel / relay / TCP fallback 失败处记录机器标签故障；客户端多流 relay 传入连接诊断句柄。
- `bridge/MultiStreamRelay.java`：新增公开重载 `pump(..., LsfSpillPolicy, LsfConnectionMetrics)`；内部只在有 diagnostics 时创建 `RelayDiagnostics` 采样器并挂接到该连接；既有重载 / 既有 `Consumer<SpillMetrics>` observer 路径不变；在 writer 写成功、download 写本地成功、scheduler 出队处只增加原子计数。
- `scheduler/LsfStreamScheduler.java`：新增只读 `deficit(StreamType)`，不改变 WDRR 行为。
- `QuicConnectionNegotiatorTest.java`：新增 1 个真实协商器诊断接线测试。

新增测试：`diagnostics/LsfDiagnosticsCoreTest`（15）、`bridge/LsfRelayDiagnosticsTest`（3）、`connection/LsfDiagnosticsConnectionLifecycleTest`（2）、`scheduler/LsfSchedulerDeficitDiagnosticsTest`（1）。未改 README、`docs/testing-phase4.md`、Phase 4 既有测试逻辑。

## 2. 指标项与来源

以下字段都只在 `LsfDiagnosticsManager.snapshot()` 被调用时读取；高频帧路径只做内存中的计数 / 状态更新，不写盘、不写日志。

| 指标 | 字段 / 计算 | 来源 | 说明 / 单位 |
|---|---|---|---|
| 连接 / 模式 / 状态 | `id`, `role`, `mode`, `state`, `targetHost`, `targetPort`, `ageMillis` | `LsfConnectionContext.id()/mode()/state()/targetHost()/targetPort()`；注册时的时间戳 | 仅跟踪已创建 `LsfConnectionContext` 的 packet-aware 连接：客户端 2C/2D、服务端 2C/2D |
| RTT | `quic.smoothedRttMillis`, `rttVarianceMillis`, `latestRttMillis` | Kwik `QuicConnection.getStats()`（`smoothedRtt()/rttVar()/latestRtt()`） | 毫秒整数（Kwik `RttEstimator` 单位）；仅在快照时采样。首次采样前 Kwik 返回初始估计（约 500 / 125 / 0） |
| Loss | `quic.lostPackets`, `packetsSent`, 派生 `lossRatePerMille` | Kwik `Statistics.lostPackets()/packetsSent()` | 发送侧累计丢包计数，不是滑动窗口丢包率 |
| Congestion | 无字段；formatter 固定打印 `congestion: n/a` | Kwik 0.12.5 `Statistics` 未暴露 congestion 状态 | **未采集**，不猜测、不伪造 |
| Bytes Sent / Received | `relay.outboundFrames/outboundBytes`, `inboundFrames/inboundBytes`；每流同名字段；`LsfTransportMetrics.total*`；另有 `quic.bytesSent/dataBytesSent/datagramsSent/efficiencyPercent` | 多流 relay：writer `write+flush` 成功后按编码后 wire bytes 计 tx；download 写本地成功并 flush 后按重新编码的 wire length 计 rx | 仅多流 relay 的帧级 tx/rx；2C 单向 `StreamRelay` 与 Phase 1 tunnel 没有帧级计数 |
| Queue Size | `queuedBytes`, `queuedFrames`（每流 + 合计）, `mailboxBytes`, `mailboxFrames` | `LsfQueueManager.queuedBytes/queuedFrames`、relay `mailbox` 队列（采样时持 relay lock） | 编码后 wire bytes / 帧数；mailbox 是 scheduler 到 writer 的有界交接区 |
| Queue Delay | `queueOldestAgeNanos`（每流；合计取最大值） | `LsfQueueManager.oldestAgeNanos(type, now)` | 最老排队帧的年龄（纳秒）；没有排队时为 0 |
| Stream State | 派生 `LsfStreamMetrics.state()`：`FLOW_BLOCKED` > `QUEUED` > `WRITING` > `SPILLED` > `WAITING_DEPENDENCY` > `IDLE` | relay 的 flowBlocked / queued / mailbox / spillPending / dependencyPending 量规 | 诊断标签，不是协议状态机 |
| Frame Rate | 派生 `LsfConnectionSnapshot.averageOutboundFramesPerSecond()` | `relay.outboundFrames * 1000 / ageMillis` | 连接生命周期平均发送帧率（不是滑动窗口速率）；连接年龄 0 时返回 0 |
| Scheduler Deficit | `streams[].schedulerDeficitBytes`, `scheduledFrames`；合计 `scheduledFrames` | `LsfStreamScheduler.deficit(type)`（新增只读方法）；relay scheduler 成功 `pollEntry` 后计 scheduled | 有符号字节 deficit，可为负（单流大帧允许透支） |
| Spill Bytes / Pending | `relay.spillEnabled`, `spillPendingBytes/Frames`, `spillFileBytes`, `spillMaxFileBytes`, `spillAppended*`, `spillDelivered*`, `spillCompactions`, `spillTruncations`；每流 `spillPendingBytes/Frames` | `LsfStreamSpill.stats()` + 每流 `pendingBytes/pendingFrames` | `spillFileBytes` = 各 lane 实际 writeOffset 合计；测试中与 `Files.size` 的真实溢出文件逐字节比较 |
| Dependency Pending | `relay.dependencyPending`, 每流 `dependencyPending`, `dependencyFramesWithDependency` | `LsfPacketOrderingManager.pendingFrames()/pendingForStream()`；既有 `inboundDependencyFrames` 计数 | pending 为入站因依赖等待的帧数；with-dependency 为入站 dependency!=0 的累计帧数 |
| Fallback Count | `fallbackCount`, `fallbacksByReason` | `QuicClientBridge` 中实际走普通 TCP 的决策点调用 `recordFallback(reason)` | 原因：`NO_PIN`, `UNRESOLVED_ENDPOINT`, `BRIDGE_SETUP_FAILED`, `PREFLIGHT_UNAVAILABLE`, `UNEXPECTED_PRE_SESSION_FAILURE`。`fallback_tcp=false` 与安全失败不计数；preflight 失败但继续走 2C/tunnel（仍是 QUIC）不计数；因为是在发起 TCP 连接前计数，所以统计的是 fallback 决策，即使随后 TCP 连接失败也已计数 |
| Reconnect Count | `reconnectCount`, `connections[].reconnectOrdinal` | `QuicConnectionNegotiator` 在客户端 QUIC 会话建立后调用 `recordClientSessionEstablished(logicalHost, logicalPort)` | 进程生命周期内、同一逻辑 `host:port` 每新建立一次 QUIC 会话 ordinal +1；首次为 1 不计数，之后每次全局 `reconnectCount` +1。`LsfReconnectTracker` 为 64 个 endpoint 的有界 LRU；不持久化、不是重连协议 |
| 最近故障 | `recentFailures`（最多 32 条，保留最新） | `recordFailure(role, source, detail)`；客户端/服务端关键 catch / relay failed 路径 | detail 只有 `TransportFailureKind.name()`、`SECURITY_<kind>`、异常 simple class name 或 `RELAY_ERROR` 等机器标签，不含异常 message / 地址 / 玩家名 |
| 服务状态 | `service.running/listenPort/bindAddress/packetAware/multiStream/changedAtMillis` | `QuicServerService.start` 成功后设置 RUNNING；`cleanupResources()` 设 STOPPED | 仅在启动 / 停止时更新；不代表实时 listener 探测 |
| 聚合 | `LsfTransportMetrics` 的 `activeConnections`, `totalConnectionsCreated/Closed`, `total*` 方法 | `LsfDiagnosticsManager.snapshot()` 从当前注册表按值汇总 | 创建/关闭计数单调递增（本次 JVM 内）；`activeConnections` 为当前快照中的连接数 |

## 3. 接线与生命周期保证

- **多连接不污染**：注册表 `ConcurrentHashMap<Long, Registration>` 以 `LsfConnectionContext.id()`（进程内单调递增）为键，绝不按端口或 streamId 查找；relay 采样器、Kwik 统计源、reconnect ordinal 都在各自 `LsfConnectionMetrics` 句柄上。两条并发 relay 的独立计数与合计在 `LsfRelayDiagnosticsTest` 中验证。
- **断开清理**：`LsfConnectionContext.close()` 和延迟关闭分支 `onChannelInactive()` 都会调用幂等的 `onContextClosed(id)`；重复关闭不会重复计入 `totalConnectionsClosed`。延迟分支让 Minecraft channel 一断开就从未激活快照移除，而不是等 QUIC drain。快照构建时还会跳过并发中已 `isClosed()` 的上下文。
- **注册点**：客户端 `QuicConnectionNegotiator.negotiatePacketV2` / `negotiateMultiStreamV2`（`markActive()` 之前）；服务端 `QuicServerService.handlePacketAwareStream` / `startMultiSession`（`markActive()` 之前）。协商阶段创建上下文后若 `markActive` 抛异常，`context.close()` 会移除注册（既有 catch 已补上）。
- **采样成本**：每帧新增的是 `AtomicLongArray` 的 `incrementAndGet/addAndGet`（仅当该连接带 diagnostics 句柄）；`RelayDiagnostics.sample()` 才在 relay lock 内读取 queue / mailbox / ordering / flow / scheduler 并取 `spill.stats()`；`LsfQuicStatsSource` 只在快照时调用 Kwik `getStats()`。没有新线程、没有定时器、没有磁盘写入、没有诊断日志。
- **Kwik 统计来源**：客户端 2C/2D 在协商成功后有 `QuicConnection`；服务端 2C 通过把 `lsf-quic/2` 的 ALPN 注册从 `Consumer<QuicStream>` 换为 `ConnectionStreamHandler` 获得连接所有者（不改变 `StreamRelay` 路径）；服务端 2D 用 `group.connection()`。
- **覆盖范围**：`status.activeConnections` 只统计被跟踪的 packet-aware 上下文（2C/2D）；Phase 1 原始 tunnel（`lsf-quic/1`）与普通 TCP 不创建 `LsfConnectionContext`，**不在此注册表内**。2C 的 `StreamRelay` 没有接帧级 / 队列 / spill / dependency / scheduler 指标，只有连接级元数据与（可用的）Kwik 统计；只有 5 流 `MultiStreamRelay` 挂 `relay` 指标。
- **测试隔离**：`LsfDiagnosticsManager` 是 JVM 级静态状态；`resetForTests()` 清空注册表与所有计数、故障与重连跟踪，只在测试里使用。现有既有测试不读取该状态。

## 4. Phase 5C：纯命令 / 权限 / 格式逻辑（未注册命令）

- `LsfDiagnosticsSubcommand.parse(raw)`：`status|players|connections|diagnostics`，大小写与首尾空白不敏感；未知返回 null。
- `LsfDiagnosticsAccess`：沿用 vanilla permission level 语义（0 everyone / 1 moderator / 2 gamemaster / 3 admin / 4 owner·console）。

| 子命令 | 最低权限 | 输出 |
|---|---|---|
| `status` | 2 (gamemaster) | 服务 RUNNING/STOPPED、监听地址与端口、active 连接数、created/closed、fallback 总数与原因、reconnect 总数；不含每连接目标地址 |
| `players` | 2 (gamemaster) | 传入 `List<LsfPlayerStatus>` 的 `name: mode=... quicState=...` 列表 |
| `connections` | 3 (admin) | 每个连接：id、role、mode、state、target、age、reconnect ordinal、RTT/loss、tx/rx、queue/mailbox/dependency、spill 汇总、每流派生状态 |
| `diagnostics` | 3 (admin) | 上述全部 + aggregate、每流 queue/deficit/spill/dependency/tx/rx 明细、`congestion state: n/a`、最近故障（ISO 时间、role、source、detail） |

- 被拒绝时只返回通用常量 `You do not have permission to run this command.`，不调用格式化器、不泄露连接 id / 目标 / 玩家名 / 故障详情（测试断言）。未知子命令返回 usage，不因权限高而变成成功。
- `LsfDiagnosticsCommand.dispatch(raw, permissionLevel, snapshot, players)` 是不依赖 Minecraft/NeoForge 的纯分发器；真正的 NeoForge `RegisterCommandsEvent` 适配器**没有加入**（`LsfQuic` 未改）：本轮不允许启动游戏/服务端实机验证，且 `players` 尚无可信的玩家→QUIC 连接映射来源，故按任务允许的方式只交付可单测逻辑并在此明确列为未做。
- 没有做 Phase 5B 的 `LsfDiagnosticsScreen` / `LsfConnectionOverlay` / `LsfStreamView` 或任何 HUD/UI；没有做 Phase 5D 的 Youer 真实 IP / 地址语义修复；没有做 Phase 5E。

## 5. 测试证据

| 测试类 | 数量 | 耗时 (JUnit) | 覆盖 |
|---|---|---|---|
| `diagnostics.LsfDiagnosticsCoreTest` | 15 | 0.088 s | 多连接隔离与聚合、关闭移除与幂等、NEGOTIATING→ACTIVE→移除、采样异常降级、fallback 分类计数、故障环形缓冲上界、reconnect 计数/大小写/端口/LRU 上界、服务状态、派生状态与平均帧率、formatter 四种输出、权限矩阵、拒绝不泄露、允许分发与未知子命令 |
| `bridge.LsfRelayDiagnosticsTest` | 3 | 0.529 s | ① 两条真实 `MultiStreamRelay.pump` 并发：各连接 tx/rx 帧数、字节、per-stream、scheduled 与合计不串，结束后保持最终值、context.close 后清空；② 跨流 dependency 等待：pending=1、BULK `WAITING_DEPENDENCY`、目标到达后按序交付两帧并归零；③ 小限额 + 真实 spill：阻塞 BULK writer，queue/mailbox/spill 量规与 `pending+queued+mailbox=10`，快照 `spillFileBytes` 等于真实 `Files.list + Files.size` 溢出文件、`spillAppendedBytes == drained bytes`，放行后 10 帧 FIFO payload 全收、`spillPending=0`、`spillFileBytes=0`、appended==delivered |
| `connection.LsfDiagnosticsConnectionLifecycleTest` | 2 | 0.006 s | `context.close()` 移除；延迟关闭分支 `onChannelInactive()` 在 transport 关闭前就移除且后续 `close()` 不重复计数 |
| `scheduler.LsfSchedulerDeficitDiagnosticsTest` | 1 | 0.004 s | `deficit(type)` 初值 / 量化扣除 / reset / null 拒绝，WDRR 选择不变 |
| `connection.QuicConnectionNegotiatorTest`（既有类 +1） | 6 | 2.461 s（rebase 后） | 真实 Kwik loopback 协商：注册 CLIENT 连接、ACTIVE、mode=QUIC_PACKET_V2、Kwik 统计 `available=true`、close 后注销；同一逻辑 endpoint 第二次建立 ordinal=2 且 `reconnectCount=1` |

- 针对性运行：调试期间先跑过滤测试定位并修正 3 个测试期望/时序问题，再分组重跑通过（`diagnostics.LsfDiagnosticsCoreTest` + `bridge.LsfRelayDiagnosticsTest` 过滤运行退出码 0；`LsfDiagnosticsConnectionLifecycleTest` / `QuicConnectionNegotiatorTest` / `LsfSchedulerDeficitDiagnosticsTest` 在首轮过滤运行中通过），随后执行全量。过滤命令模板见第 8 节。
- 全量（rebase 后）：`gradlew.bat --offline test` → `BUILD SUCCESSFUL in 1m 46s`；`build/test-results/test/TEST-*.xml` 汇总 **46 suites / 258 tests / 0 failures / 0 errors / 0 skipped**（测试执行合计 68.78 s）。rebase 前分支（基于 `f1c8f99`）自己的全量为 41 suites / 225 tests 全绿；原始基线 203 / 37 全部保持通过；rebase 带入的 Phase4E/4F 测试也通过。
- 说明：本机上游 Maven 不可达，需在 worktree 内从主工作区复制未跟踪的 `.research/local-maven` 后用 `--offline` 构建；该目录不进提交。Phase 4A 的 `Phase4ASpillAcceptanceTest` 会重写 `docs/evidence/spill-*.log`，本轮运行后已 `git checkout -- docs/evidence` 还原，这些文件不在本分支差异中。

## 6. 明确未做 / 未自动覆盖

- **未实机**：未启动 Minecraft 客户端/服务端、未碰 25565、未做 HUD、未做 Youer。没有实机 RTT / HUD / 地址语义验收结论。
- **未注册 `/lsfquic`**：只有权限/解析/分发/格式化纯逻辑；未在 NeoForge 事件总线注册命令、未做真实 `CommandSourceStack.hasPermission` 运行验证、未做 `players` 的实机玩家→连接采集。
- **未覆盖的性能**：没有 benchmark / 长时间 soak；低开销结论来自实现结构（原子计数 + 按需快照 + 无新线程/无 IO）。`snapshot()` 会短暂持 relay lock 并同步读 `LsfStreamSpill.stats()`，连接很多或与每帧竞态时的最坏延迟未测量；不应高频轮询。
- **Kwik 限制**：congestion 状态未暴露，未采集；Kwik `Statistics` 只有发送侧统计（bytesSent/dataBytesSent/datagramsSent/lostPackets/packetsSent/RTT），没有接收字节；`LsfQuicStatsSource` 采样失败/连接已关闭时降级为 `available=false`。
- **覆盖缺口**：Phase 1 raw tunnel 与普通 TCP 无 context / 无诊断条目；2C `StreamRelay` 无帧级 / 队列 / spill / dependency / scheduler 指标；服务端 2C 的 Kwik 统计接线仅编译与（客户端）协商器测试证明，默认未跑真实 `QuicServerService.start`；`QuicClientBridge` 的 fallback/reconnect 调用点只编译验证，无运行测试（该类依赖 Minecraft/NeoForge 配置类）；`QuicServerService` 的故障标签也未在真实服务端生命周期中验证。
- **未持久化**：重启即清零；`totalConnectionsCreated/Closed`、fallback、reconnect、最近故障都仅在本 JVM 内存中。
- **未覆盖**：2C/服务端 2D 的 `LsfQuicStatsSource` 在连接关闭后调用时的真实行为（适配器 try/catch 已做降级，仅有单元级异常降级测试）；恶意/极端大连接数下 snapshot 的时间上界没有测试。

## 7. 风险与注意点

- 全局静态注册表按 JVM 共享：同一进程若同时运行客户端与服务端（集成服）会合并统计；不同连接按 id 隔离；测试或嵌入场景必须调用 `resetForTests()` 隔离。
- reconnect 是「同一逻辑 host:port 在进程内再次建立 QUIC 会话」的计数，不区分自动重连/手动重连，LRU 淘汰后 ordinal 会从 1 重新开始；不持久化。
- fallback 的原因归类覆盖客户端 bridge 的普通 TCP 回退分支；`fallback_tcp=false` 或安全失败不计入；若以后新增回退分支需同步加 `recordFallback`。
- 快照是弱一致点值：计数器与量规在不同线程更新（download 在 `inboundWriteLock` 下更新原子计数，relay lock 负责出站队列 / mailbox / spill 读取）；适合诊断展示，不适合作为严格账务/审计数据。
- `spillFileBytes` 来自 spill lane 的 `writeOffset`（跨 lane 合计），测试稳态下与真实文件大小相等；并发 append/compaction 中某一瞬间可能与磁盘短暂不一致。
- `relay` 采样器在 pump 结束后仍挂在 `LsfConnectionMetrics` 上，直到 context.close；这是为了保留最终值可读（测试断言），生命周期与 context 相同，不存在越过连接关闭的保留。
- 故障 detail 使用异常 simple class name 等短标签，不含 message；如以后把带地址的 message 传进 `recordFailure` 会破坏权限隔离，需保持当前约定。

## 8. 复现

```powershell
# 在 .worktrees/p5-diag 下；本机需先复制未跟踪的本地 Maven 镜像后 --offline
$env:JAVA_HOME='D:\lsfdc\IDE\jdk-21'; $env:Path="$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat --offline test --tests "top.lsfstudio.quic.diagnostics.*" --tests "top.lsfstudio.quic.bridge.LsfRelayDiagnosticsTest" --tests "top.lsfstudio.quic.connection.LsfDiagnosticsConnectionLifecycleTest" --tests "top.lsfstudio.quic.connection.QuicConnectionNegotiatorTest" --tests "top.lsfstudio.quic.scheduler.LsfSchedulerDeficitDiagnosticsTest"
.\gradlew.bat --offline test
# Phase4A 验收测试会刷新 docs/evidence/spill-*.log；提交前还原：
git checkout -- docs/evidence
```

不涉及 25565、不启动游戏/服务端、不 push。