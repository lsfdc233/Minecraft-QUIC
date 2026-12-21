# Phase 4D — QUIC 生命周期与故障恢复：真实 UDP 自动测试

- 分支：`feature/p4d-lifecycle-team`（独立 worktree `.worktrees/p4d-lifecycle`），基线 `main` = `f1c8f99`（203 tests / 37 suites）。
- 任务：task-22（Phase 4D 余项）。
- 日期：2026-12-21 晚 — 2026-12-22 凌晨（Asia/Hong_Kong）。
- 约束：只做自动化测试；没有启动 Minecraft 客户端/服务端、没有触碰 25565；没有修改 `src/main` 生产代码，也没有修改 `README.md`、`docs/testing-phase4.md`。
- 全部新增测试都跑在 **真实 loopback UDP + Kwik 0.12.5 + 真实 TLS pin** 上；仅“Minecraft 本地 TCP 端”用一个 loopback `Socket` 对代替（`MultiStreamRelayOverUdpLifecycleTest`），以及中间加入可控 UDP 故障注入代理。不是 fake stream / fake connection。

## 1. 新增文件（均为 `src/test/java/top/lsfstudio/quic/transport/`）

| 文件 | 作用 |
| --- | --- |
| `UdpRelayProxy.java` | 测试专用可控 UDP 中继：单一绑定 socket 双向转发；`blackhole()` 双向丢弃全部 datagram，`restore()` 恢复；`dropServerToClient(true)` 单向丢包；带 forwarded/dropped 计数。丢弃的包不重放（重传由 QUIC 自己负责），所以测试是真实的“网络中断/间歇损失”。 |
| `P4dMultiStreamServer.java` | 真实 Kwik UDP 多流服务端夹具：`ALPN_MULTI_STREAM_V2`，每个 `QuicConnection` 一个 `LsfServerStreamGroup`；`onConnectionClosed` 与生产 `QuicServerService.handleMultiConnectionClosed` 同形（先把连接记入已关闭集合，再在线程池上 `groups.remove + group.close(0x50, ...)`）；另有 distinct 已关闭连接计数。 |
| `UdpFaultInjectionIntegrationTest.java` | 5 个单流（`lsf-quic/1`）真实 UDP 故障注入/重启测试。 |
| `QuicMultiStreamLifecycleIntegrationTest.java` | 4 个多流 (`lsf-quic/3`) 真实 UDP 生命周期测试：部分 FIN、单流 Reset、服务端发起关闭、重复 Reset+关闭循环。 |
| `MultiStreamRelayOverUdpLifecycleTest.java` | 4 个把**生产 `MultiStreamRelay.pump`** 接到真实 Kwik 流上的端到端生命周期测试：UDP 黑洞、部分 FIN、单流 Reset、本地正常断开；开启 spill 策略验证 session 目录清理。 |

新增 `@Test`：5 + 4 + 4 = **13**；未修改任何既有测试或生产代码。

## 2. 场景 — 测试对应（路线 4D.1）

| 路线场景 | 测试 | 关键观测 |
| --- | --- | --- |
| 客户端正常退出 / 玩家主动 Disconnect（形状） | `MultiStreamRelayOverUdpLifecycleTest.localCleanDisconnectDrainsFinishesRelaysWithoutAbortAndLeavesNoSpillOrThreads` | 本地 TCP 端 `shutdownOutput()` → `MultiStreamRelay` 正常 drain 并 FIN 五条流；服务端 relay 在 grace 内收到 5 个 EOF → 向本地 socket 传播 FIN；双方 `pump` 返回 `false`（clean），**未**调用 `remoteAbort`；spill 0 项、relay 线程全部退出；随后显式 `session.close()` 才使 group/manager CLOSED。既有 `repeatedNormalSessionOpenCloseCyclesRemainUsable`（16 次正常短会话）仍保留。 |
| 服务端正常停止 | `UdpFaultInjectionIntegrationTest.serverStopAndRestartOnSameUdpPortReleasesOldSessionThreadsAndSockets` | `transport.close()` + worker executor 终止；活跃客户端 10s 内 `isOpen()==false` 且连接监听器触发；旧流读立即 IOException（不 hang）；服务端 worker 线程消失；新 Kwik/harness 线程全部退出（轮询）；UDP 端口可立即重新绑定；同端口新 server 接受新连接并 echo；随后再次释放端口。 |
| 服务端进程异常退出 | 未真正 kill 进程（见边界）；以完全 UDP 黑洞（`completeBlackoutEndsOldSessionByIdleTimeoutAndRecoveryNeedsFreshConnection`、`udpBlackholeFailsBothRealRelaysCleansSpillThreadsGroupsThenFreshSessionWorks`）与既有 `serverForcedCloseWhileSessionActiveClosesClientSessionWithoutHang` 近似。 | 黑洞期间对端收不到任何 FIN/close；由 idle timeout 关闭连接并触发清理。 |
| UDP 网络中断（短于 idle） | `transientCompleteBlackoutDuringExchangeIsRecoveredBySameQuicConnection` | 64 KiB+17 在途数据；`blackhole()` 700 ms 内实测丢包（如 13 个 datagram），`pending.isDone()==false`；`restore()` 后同一条 QUIC 连接拿到完全一致的回显，`isOpen()==true`，无 termination 事件；随后再交流成功。 |
| UDP 间歇阻断/丢包 | `intermittentOneWayLossWindowsStillCompleteExchangeOnSameSession` | 32 KiB+3 在途数据；server→client 方向反复 160 ms 丢/160 ms 通 ×4；丢包计数 >0（如 9 个），最终同连接完整回显，无 termination 事件，随后再交流成功。 |
| 网络中断超过 idle timeout | `completeBlackoutEndsOldSessionByIdleTimeoutAndRecoveryNeedsFreshConnection`、`udpBlackholeFailsBothRealRelaysCleansSpillThreadsGroupsThenFreshSessionWorks` | 单流：idle=1200 ms，实测约 1.9–2.0 s 内 `isOpen()==false`，termination 事件恰好 1 次（`IdleTimeout` 或 `ConnectionLost` 均为合法分类）；旧流读在 5s 内抛 IOException、写抛 IOException；服务端也触发连接关闭。relay：idle=2000 ms，黑洞中持续发一帧（实测 8 个 datagram 被丢）后双方 relay 在约 2.8–3.0 s 返回 `true`（failed），各自调用 `remoteAbort`。 |
| 网络恢复 | 同上两测试 | 恢复后旧 session 仍 `isOpen()==false`，写旧流仍抛 IOException，**不会复活**；必须新建连接才能交流成功。 |
| 客户端切换网络 | `switchingToANewUdpPathReconnectsWithNewConnectionAndOldPathSessionStaysDead` | 旧 UDP 路径（proxy A）黑洞后旧连接按 idle 超时关闭并被服务端清理；新建第二条 UDP 路径（proxy B，不同端口）得到全新连接并成功 echo；`oldPath.forwardedToClient()` 不再增长；恢复旧路径后旧 session 仍 dead，新连接继续可用。（这是路径级模拟，不是 OS 网卡切换，见边界。） |
| QUIC Connection 关闭 | `serverInitiatedConnectionCloseIsObservedByClientStreamsAndStillReleasesServerGroup`、`serverStopAndRestart...`、黑洞/部分 FIN/Reset 的 relay 测试 | 客户端 `QuicClientSession`/`QuicMultiStreamSession` 的 `isOpen()` 变 false，读抛 IOException 且写被拒绝；服务端 distinct 关闭连接计数 +1、`groups` 移除、group 关闭、manager/contexts CLOSED。 |
| QUIC Stream Reset | `singleStreamResetSurfacesAsIoExceptionOnThatStreamWhileOtherStreamsStayUsableThenCloseCleansUp`、`singleStreamResetFailsRealRelaysAndCleansUpThenServerStillServesAFreshSession` | 客户端 `resetStream(0x44)` 后服务端该流 `readFrame()` 抛 `StreamClosedException: Stream reset by peer`（IOException）；原始 group 层其余四条流仍可用（双向）；写被 reset 的流抛 IOException；relay 层 download 读异常 → fail-closed → 双方 relay `true`、清理完全，随后同一 server 接受全新 session。 |
| 单条 Stream 异常 | 同上 Reset 测试 + 部分 FIN 测试 | 单流异常不损坏其他流的数据面（原始 group 级）；生产 relay 把它当作整个 session fail-closed（有界时间）。 |
| 部分 Stream FIN | `partialFinOnOneStreamLeavesTheOtherStreamsUsableUntilAllFiveFinAndCloseCleansUp`、`lonePartialFinOnOneStreamFailsRealRelaysAndCleansUpThenServerStillServesAFreshSession` | 只关 BULK 的发送半边：BULK 服务端读得 null(EOF)，其余 4 条仍双向可用，且服务端仍可写 BULK 的接收半边（FIN 单向）。生产 relay 对孤立的 1/5 FIN 在约 500 ms grace 后 fail-closed（实测整个测试约 1–3 s 返回），双方清理；随后新 session 可用。 |
| 全部 Stream FIN | `partialFin...`（后半）、`localCleanDisconnect...` | 客户端五条输出都 close → 服务端五个 reader 均 EOF；服务端五条输出 close → 客户端五个 reader 均 EOF；relay 收齐 5 个 FIN 视为 clean teardown。 |
| Minecraft Connection 已关闭但 QUIC 尚未关闭 | `localCleanDisconnect...` | 客户端 TCP 侧关闭并完成五流 FIN 后，relay 线程已全部结束、spill 目录已清，但 `session.isOpen()` 仍为 true；直到显式 `session.close()` 才关闭 QUIC 并触发服务端 group 清理。（既有单测 `MultiStreamRelayTest.localHalfCloseThenRemoteFinishIsACleanShutdown` 仍保留。） |
| QUIC 已关闭但 Minecraft Connection 尚未清理 | `serverInitiatedConnectionCloseIsObservedByClientStreamsAndStillReleasesServerGroup`、`udpBlackholeFailsBothRealRelays...` | 服务端强关后客户端 `isOpen()` 已 false、流读抛 IOException，但客户端 `manager()` 在应用调用 `session.close()` 之前仍是 READY/未 CLOSED（设计边界，见 §6）；生产 relay 的 download 读失败路径会 `fail()` → `remoteAbort` → `session.close(...)` → 关闭本地 socket（客户端 peer 读到 EOF）并 manager CLOSED。 |

## 3. 路线 4D.2 恢复策略 — 验证到哪一步

- **短时 UDP 中断（< idle timeout）**：同一条 QUIC 传输连接可凭借 QUIC 重传/ACK 恢复在途数据；这是唯一允许“旧对象继续用”的场景，且只发生在传输层，没有 Minecraft 会话状态参与。
- **中断超过 idle timeout / QUIC 关闭**：旧 `QuicClientSession` / `QuicMultiStreamSession` 永远不能恢复使用：`isOpen()==false`、旧流读立即 IOException、写抛 IOException；恢复 UDP 路径后仍然如此。必须建立**新 QUIC 连接**。
- **不复用旧状态**：多流重连测试断言新 session 的 `manager().connectionNonce()` 与旧值不同（`Arrays.equals(oldNonce, freshNonce)==false`），全新 `LsfStreamManager` 的 `context(CONTROL).expectedInboundSequence()==2`（StreamInit 吃掉 1 后数据从 2 开始），并能正常接收以 seq=2 起始的新帧；单流重连断言新连接 `streamId()==0`。新 group 与旧 group 不是同一对象（`assertNotSame`）。没有自动 Resume/0-RTT 复用旧 Packet 状态、Sequence、Dependency 的路径被测试或宣称。
- **relay/流/队列/Spill/Dependency pending 清理**：黑洞/Reset/部分 FIN 失败路径下双方 `MultiStreamRelay.pump` 都返回 `true`（failed）并结束；`remoteAbort` 被调用；本地 socket 被关闭（peer 读到 EOF）；relay 所有命名线程消失；开启 spill 时 session 目录（运行中实测 2 个）最终 0 项；group/manager/contexts CLOSED、注册表为空。
- **不得静默切换 TCP**：本轮没有新增此项测试；由既有 `QuicTransportIntegrationTest.wrongPinIsASecurityFailureThatForbidsFallback` 等与 `QuicClientBridge` 代码路径保证。本测试不声称验证了 TCP fallback 负路径。

## 4. 路线 4D.3 验收映射（本轮自动化范围）

| 验收项 | 结果 | 证据 |
| --- | --- | --- |
| 正常退出路径正确 | 通过（自动） | clean disconnect：双方 relay clean=false，非 abort；五流 EOF；显式 close 后 group/manager CLOSED |
| 异常退出路径正确 | 通过（自动，除真实进程 kill） | 黑洞 / 部分 FIN / Reset / 服务端强关 / 服务端 stop |
| 没有残留 QUIC Session | 通过 | 客户端 `isOpen()==false`、`manager.state()==CLOSED`（显式 close 后）；服务端 `groups.isEmpty()`、distinct closed 数量符合预期 |
| 没有残留 Stream | 通过 | 服务端 5 个 context 全 CLOSED；原始流 reader 在终止后 EOF 或 IOException；干净五流 FIN 都读到 EOF |
| 没有残留线程 | 通过（命名平台线程范围） | 15s 内有界轮询：所有新出现的 Kwik / harness / relay 线程清空；8 轮 Reset+close 只创建 ≤3 个 worker 线程（实测断言）；每轮 relay 线程全部消失 |
| 没有残留 Spill 文件 | 通过（目录生命周期） | blackhole 前 `spillBase` 有 2 个 spill session 目录 → 失败后 0 项；部分 FIN / Reset / clean 后也是 0 项 |
| 没有未完成的 Packet Promise | 未直接计量 | relay 均在有时限内退出 + 所有线程消失，表明这些路径没有卡在等待；Dependency 超时路径由既有 `MultiStreamRelayTest.unresolvedInboundDependencyTimesOutAndFailsClosed` 覆盖，本轮未新增该路径 |
| 重连不复用旧依赖状态 | 通过 | 新 nonce、新 manager、expectedInboundSequence=2、新 group；旧 session/对象保持失效 |
| 多次连续断线不累积 | 通过 | 8 轮 Reset+close：每轮 groups 清空、distinct closed=cycle+1、最后 = 8；无遗留线程。既有 16 次正常短会话仍保留 |

## 5. 实测结果

环境：Windows；`$env:JAVA_HOME='D:\lsfdc\IDE\jdk-21'`；worktree `.worktrees/p4d-lifecycle`。

```powershell
$env:JAVA_HOME='D:\lsfdc\IDE\jdk-21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat cleanTest test --offline --console=plain
```

- **通过**：**216 tests / 40 suites / 0 failures / 0 errors / 0 skipped**（XML 单测累计 69.68 s；Gradle 墙钟约 1m57s）。基线 203 tests / 37 suites → 新增 13 tests / 3 suites。
- 新测试类单独运行耗时（通过的那次）：`UdpFaultInjectionIntegrationTest` 5 tests 9.275 s；`QuicMultiStreamLifecycleIntegrationTest` 4 tests 1.841 s；`MultiStreamRelayOverUdpLifecycleTest` 4 tests 6.451 s（合计约 17.6 s）。每个测试/类都有 `@Timeout`（60–150 s）。
- 控制台关键实测行（同一轮）：
  - `[p4d-udp] transient blackout recovered on same session; dropped=13 proxy=UdpRelayProxy[... dropToServer=13, dropToClient=0]`
  - `[p4d-udp] intermittent one-way loss recovered on same session; droppedToClient=9 ...`
  - `[p4d-udp] blackout closed client session in 2027 ms; reason=IdleTimeout`（更早一轮为 1932 ms / ConnectionLost，两者都接受）
  - `[p4d-multistream] BULK reset surfaced as StreamClosedException: Stream reset by peer`
  - `[p4d-relay-udp] blackhole ended both real relays in 2967 ms; proxy=UdpRelayProxy[... fwdToServer=17, fwdToClient=13, dropToServer=8, dropToClient=0]`（该轮黑洞测试心跳有一次丢包；counter 是总观测，不作为精确预期值）
- 构建注意：新 worktree 没有主工作区里被 `.gitignore` 忽略的 `.research/local-maven`（159 MB，本地 Maven 镜像）；第一次直接 `gradlew test` 时 `createMinecraftArtifacts` 去连 `maven.neoforged.net` 超时 2m30s 而失败。把主工作区的 `.research/local-maven` **复制到本 worktree 的 `.research/`**（仅 worktree 内写，ignored，不入库）并用 `--offline` 后构建正常；未改主工作区。
- 稳定性观察：同一天共实际执行了多次全量 `cleanTest test --offline`。**一次**全量运行在既有测试 `MultiStreamRelayTest.spillAppendIoFailureFailsSessionClosedAndCleansUp` 的 `Files.delete(sessionDir)` 处失败：Windows `FileSystemException: 另一个程序正在使用此文件，进程无法访问`（外部进程/句柄短暂占用新建临时目录；该测试本身未改动）。单独重跑 `MultiStreamRelayTest` 18/18 通过；随后两次全量运行均 216/216 通过（XML 累计 69.68 s 与 62.25 s，后一次带 `--no-build-cache` 强制实际执行；另一次 `FROM-CACHE` 命中不计入）。本轮新增测试没有出现失败或重试。该 Windows 目录句柄抖动是既有问题（见提交 `050eb6a` 的 Windows handle release 说明），不是本次新增测试引入的确定性失败，但若在 CI 复现，应给该既有测试的目录删除加重试。

## 6. 发现、边界与残余缺口

1. **观察到 Kwik 重复投递连接终止监听器（已在夹具中按生产语义幂等处理，未改生产代码）**：客户端发 `CONNECTION_CLOSE` 后，Kwik `QuicConnectionImpl.handlePeerClosing` 先 `emit(ConnectionTerminatedEvent)` 再 `drain()` 置 Draining。生产 `QuicServerService.handleMultiConnectionClosed`（以及本夹具模仿它）在线程池上 `group.close(0x50, ...)`；`group.close` 内部调用 `connection.close(...)`。若该清理抢在 Kwik 置 Draining 之前，`immediateCloseWithError` 会再次 emit，同一连接 `onConnectionClosed` 被调用 2 次（实测 raw=2，distinct=1；诊断输出 `onConnectionClosed conn=... raw=2 distinct=1`）。生产的 `CLOSED_MULTI_CONNECTIONS` + `MULTI_GROUPS.remove` + `group.close` CAS 使清理幂等、无泄漏；本夹具同样幂等并按 **distinct** 连接计数断言。**风险**：未来若有监听器/指标假设“恰好一次回调”，可能重复计数或重复日志；当前无功能证据表明会重复释放/泄漏。未在本次修改生产代码。
2. **应用层 manager 不随远端关闭自动 CLOSED**：`serverInitiatedConnectionClose...` 显示服务端强关后客户端 `isOpen()==false` 且流读立即 IOException，但 `QuicMultiStreamSession.manager()` 在调用方 `session.close()` 之前仍为 READY（`closed` 标志只在本地 close 时置位）；同样，原始 group 层单流 reset 后 `group.isReady()` 仍为 true（`LsfStreamContext` 状态只看 StreamInit/close）。这是现有分层设计：**生产 `MultiStreamRelay` 的 download 读失败/fin 处理才是把整 session fail-closed 的一层**（relay 测试验证了该路径确实 abort + close）。直接绕过 relay 使用 `QuicMultiStreamSession` 的调用者必须自己监控 `isOpen()`/读写异常并 `close()`；本轮未改此行为。
3. **没有真实 Minecraft/NeoForge/Login**：所有测试不含 `MinecraftServer`、Mixin、Netty pipeline、Login、加密、Play 状态；“Minecraft Connection” 只是 loopback TCP socket 对，验证的是 `MultiStreamRelay` 与真实 QUIC 流的连接形状。`QuicServerService` 的跨线程注册表逻辑仍由既有 fake 级 `QuicServerServiceMultiStreamTest` 等覆盖，本轮未启动 `QuicServerService`/`MinecraftServer`。
4. **“客户端切换网络”是路径模拟**：用旧/新两个 UDP proxy 端口代表两条网络路径；没有改 OS 网卡、没有真实 Wi‑Fi→蜂窝切换。Kwik 的主动连接迁移 (`QuicClientConnection.migrate`) 在服务端默认关闭（`tech.kwik.server.connection-migration.enabled=false`，`ServerConnectionImpl` 会发 disable_migration），所以未测试/未宣称 QUIC active migration。
5. **“服务端进程异常退出”未真正执行**：没有 kill -9 / JVM 崩溃；用“UDP 完全黑洞 + idle timeout”近似客户端视角的进程消失。真实崩溃残留在磁盘上的 spill 文件（无崩溃恢复）不在本轮范围，也未宣称自动恢复。
6. **线程/句柄计量边界**：线程断言通过 `Thread.getAllStackTraces()` 只覆盖**平台线程**（命名为 Kwik/harness 的），不包含 virtual threads（测试的 IO/caller 执行器是 virtual daemon threads）；没有测堆内存、Netty DirectByteBuf、OS handle 计数。socket 释放用“同端口重新 `DatagramSocket.bind` 成功”+ 本地 peer 读 EOF 证明。
7. **Spill**：relay 测试开启 `LsfSpillPolicy.enabled(spillBase, 64 KiB, 128 KiB)`；黑洞测试断言运行中 2 个 spill session 目录存在、失败后 0 项；clean/部分 FIN/Reset 也断言 0 项。但这几轮流量很小、**没有真正触发 spill 写盘**（只验证了 spill session 目录生命周期/清理）；真正 spill 数据写入与配额 churn 见 `docs/testing-phase4-spill.md` 与 `Phase4ASpillAcceptanceTest`。
8. **未直接计量的 4D.3 项**：Packet Promise 完成/未完成没有专门计数器；Dependency pending 的路径没有新增测试（依赖既有 `MultiStreamRelayTest`）；TCP fallback 负路径没有新增测试（既有安全测试覆盖）。
9. **时序/平台**：测试使用 loopback UDP、ephemeral 端口（除 restart 测试复用刚释放的 ephemeral 端口）；测试未标注并行执行，线程泄漏断言基于测试前快照，假定 Gradle/JUnit 单 worker 顺序执行。Kwik idle timer 粒度约 1 s，闭耗时约 1.9–3.0 s；机器负载极高时可能变慢，但均有 60–150 s 的 `@Timeout` 上限并带轮询 `await`。`UdpRelayProxy` 只支持单客户端（新源端口即新客户端），对当前每个测试单客户端足够。
10. **构建环境**：新 worktree 需要 `.research/local-maven`（从主工作区只读复制、ignored）才能离线解析 NeoForge 依赖；这是环境准备，不在提交里。

## 7. 2026-12-22 task-34 复审跟进（Medium-1）

- task-33 复审指出 `UdpFaultInjectionIntegrationTest.completeBlackout...` 与 `switchingToANewUdpPath...` 在 `blackhole()` 后不再发送数据，仅等待 `!isOpen()`，可能只是无流量的普通 idle timeout（假阳性）。已在 `feature/p4f-compat-team` 分支（main 4cd1845 之上）修正该测试：
  - 黑洞后通过 `pulseUntilClosed` 每 100 ms 在旧流写 1 字节 ack-eliciting 心跳直到会话关闭，断言心跳尝试 > 0；
  - 断言 `droppedToServer() > 0`（黑洞确实丢掉了发出的心跳数据报）；
  - 断言关闭耗时 ≥ `idle` 下限；断言 client `ConnectionListener` 恰好 1 次且 `closeReason` 为 `IdleTimeout` 或 `ConnectionLost`（switch 测试也补上原缺的 closeReason 断言）。
- 实测（全量 2026-12-22，task-34 修正后）：`[p4d-udp] blackout closed client session in 2019 ms; reason=ConnectionLost; heartbeats=20; droppedToServer=22`；`[p4d-udp] switched path: old blackholed session closed in 2018 ms; reason=ConnectionLost; heartbeats=20; droppedToServer=22`（idle=1200 ms）。`UdpFaultInjectionIntegrationTest` 5/5 通过；其余测试与结论不变。
