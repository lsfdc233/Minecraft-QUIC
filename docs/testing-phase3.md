# Phase 3 — 调度、背压、依赖与安全合并 测试记录（里程碑）

> 状态：Phase 3 四块核心与 WDRR/背压 relay upload 已合并 main。**Phase 3.7（§9）已接 S0/S1/S2 hot 流因果链接线（单 dependency）与 relay 接收端 ordering（含真实 ServerboundSwing dependency 实机证据）；§10 已注册 exact ClientboundMoveEntityPacket.Rot 并接 pre-sequence staging/容量上限（真实合并机会待实机验证）**；多先决/epoch、严格 WDRR/高负载/多玩家/长时/性能验收仍未完成，不宣称 Phase 3 全量验收通过。online smoke 已在 §7 完成（非提权 PCL）。

- 分支：`feature/phase-3-scheduler`（Phase3 历史记录；Phase3.7 后续接线在 `feature/phase-3.7-semantic-wiring`，最新 `0b75836`，复审无 Blocker/High 后合 main）。Phase3 收尾复审 `c87a8be` 通过，wrap 边界修复后合并 main（`46b5bd8`），writer stall watchdog `a6408a7` 也已合并。
- **Phase 3 历史 clean build（2026-12-21 00:54）**：`gradlew clean build --no-build-cache`，**162 tests / 31 suites，0 failures**；JAR 9,730,944 bytes，SHA-256 `C005367CC8B2D60E90897964D7E5EFDF8F1655FB6CF647CD83F35BF28D64AD1A`。
- **Phase 3.7 最终 clean build（2026-12-21 02:0x，当前）**：`gradlew clean build --no-build-cache`，**175 tests / 33 suites，0 failures**；JAR `build/libs/lsf_quic-0.1.0-alpha.1.jar`，**9,742,738 bytes**，SHA-256 `F17D10ECAC14E1AB17DC380CFC2A37BA570F05B960318B625CFBBD12E660AFD6`（与 online smoke 构建哈希相同）。
- 历史构建：c87a8be build 9,729,698 / `CAE0AC79…E0440` 用于 online smoke；teardown 修复 28b7159 JAR 9,727,718 / `1BD0F6E8…24FA`；da6813e 9,727,238 / `97A2…0A3`。
- 说明（Phase3 时历史快照；已被 §9–§13 的 Phase3.7 接线取代）：Phase3 JAR 当时包含 WDRR/队列/flow 已接入上传路径与尚未接线的 ordering/coalescing 纯核心，无真实 Packet 合并注册、非零 dependency 或接收端 ordering 接线。

## 1. 自动化（2026-12-20，2026-12-21 00:35 更新）

- 全量：**162 tests，0 failures/errors，31 个测试类**（2026-12-21 00:53：161 + watchdog timeout test；含收尾测试与 Phase 2D residual）。
- Phase 3 新增 72 个（相对 2D 的 90）：WDRR 7、队列/背压/flow 9、Sequence/Dependency/Ordering 21、Coalescing 10、relay 4、Disconnect/lifecycle 4、Phase 2D 残余 server 17。
- relay 测试覆盖：BULK writer 的 OutputStream 被人为阻塞时 REALTIME 仍可写出并被读到；本地 EOF 时 BULK 仍阻塞，解除后排队的 REALTIME 仍能写完；本地/对端 clean EOF 与单流提前 EOF 失败（原 3 个 2D teardown 测试）。
- 新增 relay 顺序 stress：交错发送 64 帧 × 5 流 = 320 帧，逐流验证全部按原 sequence 顺序到达、无丢帧/串流（`manyInterleavedFramesKeepExactPerStreamOrderThroughQueuesSchedulerAndWriters`，通过）。
- **尚未做**：真实 Kwik/网络级阻塞与 MAX_DATA 反馈、压力、多玩家、长时稳定性、泄漏计量；ordering/coalescing 无集成测试。
- 2C `/2` 与 Phase 1 `/1` 在当前 Phase 3 构建上已另行实机回归，见 §2b（offline dev 单次连接）。

## 2. Offline 2D multi-stream 实机 smoke（da6813e，2026-12-20 23:51–23:53）

### 环境

- 隔离 Youer 1.21.1-b85b26e0：`127.0.0.1:25570`，`online-mode=false`，0 插件，仅 lsf_quic（本轮 JAR），server.packet_aware=true、server.multi_stream=true；`max_bidirectional_streams=1`、connection buffer 4 MiB 启动时按 2D 逻辑提升到 effective 8 / 8 MiB（WARN 日志确认）。
- 普通 NeoForge 21.1.264 **dev 客户端** `gradlew runClientJoinTest --quickPlayMultiplayer 127.0.0.1:25570`；client.packet_aware=true、client.multi_stream=true，pin 匹配测试服证书。
- **线上 25565/PID 3688 未触碰**；测试结束后 25570 已关闭，只保留 25565 监听；`.research/youer-test/mods` 已恢复测试前的 Phase 2D JAR（F356…），新 JAR 仅在 build/libs。

### 结果

- 客户端 preflight 成功：`ALPN lsf-quic/3; streams={CONTROL=0, REALTIME=4, INTERACTION=8, ENTITY=12, BULK=16}`；随后 `multi-stream connected ...`；服务端 `group 1 accepted ... streams=5`、pipeline attached、skipped compression、UUID/登录与 `Dev joined the game`。
- 发送 W 键（window `sendKeyEvent` 按下约 0.9s 再抬起）后 F3 截图显示 `XYZ 5037.535 / -60.000 / 5039.051`，服务端登录记录初始位置 `5035.5, -60.0, 5035.5`，说明在线性路径下客户端移动状态与区块流实际工作。截图：`docs/evidence/phase3-relay-f3-moved.png`。
- 用游戏菜单 **Disconnect** 断开；服务端日志 group ended **(closed)**，记录 lost connection / Dev退出了游戏。两端镜像帧计数：

| Stream | client out | client in | server out | server in |
|---|---:|---:|---:|---:|---:|
| CONTROL | 18 | 574 | 574 | 18 |
| REALTIME | 109 | 4 | 4 | 109 |
| INTERACTION | 0 | 0 | 0 | 0 |
| ENTITY | 0 | 17 | 17 | 0 |
| BULK | 30 | 60 | 60 | 30 |

- 这验证了 Phase 3 relay 接入下至少一次 Login/Configuration/Play、移动状态发送、实体/区块下行和正常退出均工作；**没有执行交互/攻击/使用物品**，没有实机证明 WDRR 权重比例、公平性或高负载表现。

### 发现与限制

- ~~客户端 Disconnect 后仍记录五条 `download stream ... failed: tech.kwik.core.StreamClosedException: Connection closed` WARN，session 结束标签仍是 **relay error**。~~ **该问题已在 §6（28b7159）修复；本段为修复前证据。** 当时服务端同刻 group ended **closed** 且玩家正常退出；客户端标签在 Phase 2D 旧日志已存在。
- 2D 实机仅 offline dev 客户端一轮、约 45s；没有 online 正版 smoke。2C `/2` 与 Phase 1 `/1` 已在当前构建另行回归，见 §2b（均为 offline dev 单次短连接，非 2D 的 online 证据）。
- WDRR 目前是准入/交接调度（scheduler→每流 writer），不是线速公平调度；没有性能/压力结论。**H1 边界**：非 HOL 只到有界缓冲为止（mailbox 4帧/1MiB，队列高水位默认约3MiB/流、12MiB/总）；超过后 upload 停读全部流；writer 另有默认 30s stall watchdog（超时 fail→remoteAbort，前提 abort 解阻）。超时前仍会让全部流等待，因此不能称为端到端“Realtime 不被 Bulk 长阻塞”验收通过。
- Sequence/Dependency、安全 Coalescing 仍未接线；`LsfPacketSemanticRegistry` 没有生产 Packet 注册。

## 2b. 同一 Phase 3 构建的 Phase 2C / Phase 1 回归（2026-12-20 23:56–23:58）

- 同一 JAR；隔离 Youer 25570 服务在 2D smoke 后于 23:55:51 重启，随后继续复用该进程做 2C/1 回归（不是与 2D 同一进程连续运行）。仅改 `run/config/lsf_quic-common.toml` 的客户端配置，之后已恢复原值（packet_aware=true、multi_stream=true）。
- **Phase 2C `/2`**：client.multi_stream=false、packet_aware=true；客户端日志 `LSF QUIC packet-aware connected ... via ALPN lsf-quic/2 (stream 0)`、`packet-aware pipeline attached`、skipped compression，随后 `Dev joined the game`（23:57:00）。Disconnect 后服务端 lost connection/退出；客户端记录 `LSF QUIC packet-aware session 1 ... ended (relay error)` —— 沿用既有 2C teardown 标签（**后续 §6 修复后已 clean**）。
- **Phase 1 `/1`**：client.packet_aware=false；客户端日志 `LSF QUIC connected to 127.0.0.1:25570 via QUIC ... stream 0`，随后 `Dev joined the game`（23:58:26）；Disconnect 后客户端 `LSF QUIC session 1 ... ended (closed)`，服务端正常 lost connection/退出。
- 两种模式都不经过 `MultiStreamRelay`；此结果支持“Phase 3 构建下 1/2C 行为仍可用”，但每种仅一次 offline dev 短连接，未做 online 或压力回归。
- 证据：`docs/evidence/phase3-regression-2c-phase1.log`；ignored 源日志 `.research/logs/client-phase3-2c-regression.log`、`.research/logs/client-phase3-phase1-regression.log`、`.research/youer-test/logs/latest.log`。

## 3. 本轮证据文件

- `docs/evidence/phase3-relay-smoke-client.log`：从 `.research/logs/client-phase3-smoke.log` 摘录关键行（preflight/connected/joined/teardown warnings/frame counts）。
- `docs/evidence/phase3-relay-smoke-server.log`：从 `.research/youer-test/logs/latest.log` 摘录 23:51–23:53 的启动、group、登录与退出行。
- `docs/evidence/phase3-relay-f3-moved.png`：客户端 F3 位置与区块/实体统计截图。
- `docs/evidence/phase3-regression-2c-phase1.log`：2C `/2` 与 Phase 1 `/1` 的客户端/服务端关键行（同 Phase 3 构建）。
- 完整 ignored 源日志：`.research/logs/client-phase3-smoke.log`、`.research/logs/youer-phase3-smoke.out.log`、`.research/youer-test/logs/latest.log`。

## 4. 继续验收前仍待办

- [x] Phase 1 `/1` 与 Phase 2C `/2` 在当前 Phase 3 构建上回归（offline dev 单次，见 §2b；旧标签已在 §6 修复）。
- [ ] online-mode/正版 smoke（如需维持 2D online 行为结论）。
- [ ] 接收端 ordering/dependency 接入与 sender dependency 标注；pre-sequence coalescing 接入（默认空 registry）。
- [ ] 高负载/丢包/慢 writer/多玩家/长时稳定性与 WDRR 实际效果；客户端 teardown relay error 已修复（§6），仍需更多重复回归。
## 5. 里程碑收尾（2026-12-21 00:01）

- 自动化：135 tests，0 failures，27 个测试类；JAR 9,727,238 bytes SHA-256 `97A21766…820A3`（main 代码与 da6813e 相同；后续只有测试与文档提交）。
- 实机：同构建 offline dev 单次 2D /3 smoke（加入、W 移动、Disconnect、server group closed、帧数镜像），以及同构建 2C /2、Phase1 /1 各一次回归（均进服；2C 旧 relay error 标签在后续 §6 已修复）。
- 未完成/明确不算通过（截至 00:01 里程碑）：2D online smoke；高负载/多玩家/长时/真实网络拥塞/性能；接收端 ordering/dependency 与 pre-sequence coalescing 接线（registry 仍为空）；`LsfBackpressureController.evaluate` 完整决策接口未接线上。客户端 Disconnect relay error 后续已由 §6 修复。
- 截至 00:01 里程碑：纯核心与 relay 更改位于 `feature/phase-3-scheduler`，未合并 main；`main` = `c6e0eae`（Phase2D）。之后本次收尾复审通过并合并 main（最终 main 提交 = feature/phase-3-scheduler 收尾提交）。25565 未触碰。

## 6. 收尾修复：客户端 Disconnect relay error 根因（`28b7159`，2026-12-21 00:23–00:26）

- **根因**：客户端 Minecraft 连接关闭时 `LsfFrameInboundHandler.channelInactive` 调用 `context.close()`；packet-aware/多流 context 的 closeAction 立即 `session.close()`，在 `MultiStreamRelay`/`StreamRelay` 尚未排空并完成 FIN 交换前就关掉 QUIC Connection。下载线程因此抛 `tech.kwik.core.StreamClosedException: Connection closed`，helper 把正常 Disconnect 记为 `relay error`（Phase 2D/2C 均如此）。
- **修复**：`QuicConnectionNegotiator` 为客户端 relay-owned context 标记 `deferTransportCloseOnChannelInactive`；`LsfConnectionContext.onChannelInactive()` 只把 pipeline state 置 CLOSED，不触发 session.close；`Negotiated.close()`/`NegotiatedMulti.close()` 在 pump() 返回后的 finally 中真正关闭 session（若已关则跳过）。`LsfFrameInboundHandler.channelInactive` 改用 `context.onChannelInactive()`。`MultiStreamRelay` 下载线程在 local EOF 之后的本地 socket 写失败只记 debug，不再把已由本地发起的正常 teardown 判为 relay error（非本地 EOF 的错误仍 WARN+fail）。服务端 context 未标记，行为不变。
- **自动化**：新增 `QuicConnectionNegotiatorTest.relayManagedChannelInactiveClosesPipelineStateButKeepsSessionOpenUntilNegotiatedClose`；之前 135 tests 加此测试后 136。
- **实机 smoke（同修复构建 JAR 9,727,718 / `1BD0…24FA`）**：隔离 Youer 25570 offline，分别用 2D `/3` 与 2C `/2` 配置进服，再通过暂停菜单 Disconnect 返回 Play Multiplayer：
  - 2D 客户端：`LSF QUIC multi-stream session 1 for 127.0.0.1:25570 ended (closed)`；**无** download stream WARN、**无** relay error；服务端 `group 1 ended (closed)` 且正常 lost connection/退出。
  - 2C 客户端：`LSF QUIC packet-aware session 1 for 127.0.0.1:25570 ended (closed)`；**无** relay error；服务端正常 lost connection/退出。
- 证据：`docs/evidence/phase3-teardown-fix-smoke.log`；ignored 源日志 `.research/logs/client-phase3-teardownfix-2d.log`、`.research/logs/client-phase3-teardownfix-2c.log`。测试服已停止，`.research/youer-test/mods` 与 run/config 已恢复；25565 PID 3688 未动。
- 本节取代 §2/§2b 旧记录中“relay error 未解决”的结论；旧日志仍保留为修复前历史证据。仍然没有 online 正版、高负载/多玩家/长时验收。

## 7. Phase 3 收尾独立复审与修复（2026-12-21 00:25–00:45）

- 独立审查报告（4d8a4b7 → f381624 快照）：[phase3-review.md](research/phase3-review.md)；聚焦复审 c87a8be：[phase3-review-rereview.md](research/phase3-review-rereview.md)。复审结论：**无剩余 Blocker/High，可以合并 main**（但仍有下列不阻断项与未接线项）。
- **B1（Blocker，已修 c87a8be）**：ordering 的 tracker deliveredHistory 是有界缓存，逐出后会把已交付目标误判为未交付（可导致 250ms 后误报超时或待交付 waiter 永久卡住）。`LsfPacketOrderingManager` 现在维护每流权威 `deliveredCounts` 水位判定，不再用有界缓存判定目标；并加 Probe1/Probe2 两个回归。复审独立探针复测均通过。
  - 之后修补 wrap 边界：`deliveredCounts >= 0xFFFFFFFF` 起依赖判定 fail-closed（29-bit dependency 无法区分周期）；外部队列 tracker cancel 后 manager 会重登记而不是永久 break；有单元测试。
- **H4（High，已修 c87a8be）**：初版 channelInactive 修复把 state 置 CLOSED，导致之后 `context.close()`/2C remoteAbort 不再跑 closeAction。`close()` 现以 `closeActionRan` 单门控；新增 Packet V2 negotiator 测试（inactive 后 context.close 仍关闭真实 session）与 `LsfFrameInboundLifecycleTest` 2 个嵌入式测试（覆盖实际 `LsfFrameInboundHandler.channelInactive` 的 defer/非 defer 路径）。
- **M12（已修）**：post-localEof 不再吞掉所有 Throwable；只忽略包住 localOut.write/flush 的 IOException 且条件 localEof&&!failed；协议/解码错误仍 WARN+fail。
- **H1（边界已披露，另加 stall watchdog）**：非 HOL 只到有界缓冲高水位；默认约 3MiB/流、12MiB/总，超过后 upload 停读全部流；已在 protocol/README/testing 文档写明，并新增高水位暂停→恢复测试（custom limits 1024/1200/2400, 40 BULK frames）。收尾追加 writer stall watchdog：默认 30s，超时经 fail→remoteAbort 关会话（前提 abort 能解除该 writer 阻塞）；有 250ms 覆写超时确定性测试。仍不能称为“Realtime 不被 Bulk 长阻塞”验收通过。
- **H3（新增测试）**：relay 非 HOL 测试现在先发 6 个 BULK 填满 mailbox 进入 flow-block；新增 high-water pause/resume 测试。仍缺 relay 硬限拒绝→fail 与 WDRR 权重确定的集成测试。
- **M7/M8/M9/M11 已修**：SequenceTracker 读访问器同步；highWatermarkBytes 最小 1；relay queue limits 至少容纳一个最大帧（自定义 limits 不因 maxFrame>queue budget 误拒）；dependency packing 改 `StreamType.wireId()`。M5/M6/M10 文档对账。M1 coalescer capacity 等仍未解决；M4 的无 writer 超时已由 stall watchdog 部分缓解（默认30s，依赖 abort 解阻）。
- **Phase 2D 残余（新增 17 server tests，全部通过）**：QuicServerService 级断连/group-insert 竞态 permit 归零、64 轮 EOF 故障注入（组/map/slot/自有线程/socket 归零）、H2 ACCEPT write/flush 失败 10 场景、M1 buffer clamp 边界矩阵；`QuicServerService.effectiveMultiStreamConfig` 提取为行为等价 package-private 纯函数。只用 fake Kwik Proxy/无真实 UDP，属于缺口仍披露。
- **真实 ordering/dependency/coalescing 接线决策**：基于独立 packet 语义分析 [phase3-packet-semantics.md](research/phase3-packet-semantics.md)，本轮**不启用**真实 dependency 标注与任何真实 coalescing 注册。理由：S2→S1 真实但不充分（同 tick 的 S0 SetCarriedItem/PlayerCommand 等同样先决；单 dependency 无法表达）；`ServerboundMovePlayerPacket` 每包都走反作弊/伤害/移动检查，合并会改变语义；`ClientboundMoveEntityPacket.Pos/PosRot` 是相对差分链不可丢弃；唯一可考虑的是 `ClientboundMoveEntityPacket.Rot` 且还需专用 accessor/slot/onGround/epoch 条件与集成，本轮未接；因此 `LsfPacketSemanticRegistry` 保持空、发送端 dependency=0、接收端 manager 仍未接线上。**该未完成项不因复审可合并而被视为已完成。**
- **非真实 packet 的接线分析**：真实接线上还需要 outbound staging 必须先于 sequence 分配；对当前 relay/context 重新接线会导致额外风险与回归。本轮决定保留纯核心未启用，待 Phase 4 的网络语义验证/诊断基础设施完成后单独设计。
- **Online 正版 smoke（2026-12-21 00:43–00:45，通过）**：使用非提权 `D:\minecraft\PCL2_CE_Release_x64 - 副本.exe`，已登录正版账号 LiSFeDCo_、1.21.1-NeoForge_21.1.264，进入隔离 Youer online-mode=true:25570。服务端 UUID 6a92…、group 5 streams、双方 cipher/compression skip、`LiSFeDCo_加入了游戏`；客户端 ALPN `/3` 五流连接成功、`multi-stream session ... ended (closed)`（无 relay error）、服务端 `group ended (closed)`。证据 `phase3-online-smoke.log` + `phase3-online-ingame.png`。
- 本轮 c87a8be build JAR **9,729,698 bytes SHA-256 CAE0AC79D8EE1E5454654A61EACE1C4F8403FA6D7C875BDE4D8E57843E7E0440** 用于 online smoke；随后再加 wrap `>=` 边界修复（门面性质）、writer stall watchdog（§8）与测试/文档。**最终 clean build JAR 9,730,944 bytes / SHA-256 C005367CC8B2D60E90897964D7E5EFDF8F1655FB6CF647CD83F35BF28D64AD1A**，162 tests 全过。

## 8. 收尾追加：writer stall watchdog（2026-12-21 00:51–00:53）

- `MultiStreamRelay` 为每条流的 blocking writer 记录 write/flush 开始时间；新增 watchdog 线程，writer 超过默认 **30s**（常量，无配置；package-private 重载可注入 Duration 供测试）即 WARN + `fail()`→`remoteAbort`+关闭本地 socket，避免永远 `finished.await()`。前提是 `remoteAbort` 能解除该 writer 阻塞（真实 Kwik 关连接应解除；测试用 abort 释放 latch）。
- 新回归 `stalledWriterTimesOutFailsSessionAndInvokesRemoteAbort` 用 250ms 超时验证 true 返回+abort；全量 **162 tests**。H1 高水位“超时前停读所有流”仍成立，未升级为严格非 HOL。


## 9. Phase 3.7：真实 dependency 接线 pilot（2026-12-21 01:30–01:40）

- 出站 `LsfStreamRouter`：对 hot 流（CONTROL/S0、REALTIME/S1、INTERACTION/S2）的新帧，若上一已分配 hot 帧在不同流，则 `dependency=encode(prevHot.stream, prevHot.seq)`；同流跳过（per-stream序号已约束）但仍更新链；S3/S4 无 dependency。初版 S2→S1 单边试点后升级为此 hot 因果链，覆盖同 tick S0 先决。29-bit 编码溢出 fail-closed。`validateInboundData` 允许语法合法跨流 dependency；同流 target≥frame.sequence 仍拒绝。
- 入站 `MultiStreamRelay`：download 线程共享 `LsfPacketOrderingManager`，每流首帧从2起 prime（handshake seq1已消费）；`inboundWriteLock` 内 submit+按返回交付列表写 local socket；新增 ordering timeout watchdog（5s，25ms轮询）；所有 remote EOF 后 pending未解且非 localEof→fail。首帧序非2被 sequence 校验拒绝。
- 测试新增（162→168）：router hot因果链（跨流相连、同流跳过、S3/S4不参与、29-bit溢出fail-closed）2；manager prime及跨流wait 2；relay 真实入站 dependency 等待后顺序 REALTIME→INTERACTION 1、未解依赖 timeout fail 1；更新旧“合法跨流dependency被拒”断言。全量 **168 tests / 31 suites / 0 failures**。
- 实机（offline isolated Youer 25570, dev client `/3`）：quick join 后 W ~1s + left click（ServerboundSwingPacket→INTERACTION），pause-menu Disconnect；Youer 日志：`relay lsf-quic-multi-server-1 ended (clean): inboundOrderedFrames=160, inboundDependencyFrames=1`，group INTERACTION inFrames=1；client relay `ended (clean): inboundOrderedFrames=714, inboundDependencyFrames=0`。证据 `docs/evidence/phase3.7-dependency-wire-smoke.log` + `.png`。
- 构建：初版实机用 dev JAR 9,733,760 / 35DA…5EF304；升级 hot链后全量测试通过、build JAR 9,733,888 / A88688F0A4B675411C8AA88A59816816561460CCE0B35BD4B4FFA79241BD5647（未 clean、待最终）；hot链版实机重跑待办（初版实机仅证明 S2→S1 单边试点）。
- 边界：hot 流因果链（S0/S1/S2）已接并覆盖同 tick S0 先决；S3/S4 与 hot 流之间、epoch/chunk 等依赖仍未表达；不宣称端到端游戏结果完全安全。coalescing 见 §10；严格 WDRR/pressure/perf 未完成。
- 注意：本轮运行 dev client/Youer 期间线上 25565 于01:38:20 shut down并由其 supervisor 自动重启，01:43:04 恢复 Done/当前监听 PID21700（非原 PID3688）；本轮未对线上 server 发 kill 指令，原因未完全确认。后续测试需避开内存/资源压力并监控其状态。

## 10. Phase 3.7：真实 Packet coalescing（Rot）pre-sequence staging（2026-12-21 02:0x）

- **唯一生产注册**：`LsfCoalescingRuntime.registry()` 精确注册 `ClientboundMoveEntityPacket.Rot` + CLIENTBOUND + PLAY → `ENTITY_ROTATION_SNAPSHOT`（size=1）；Pos/PosRot/ServerboundMovePlayer 不注册。MC class 在纯单测 classpath 不可用时 registry 为空，不启用（日志 WARN）；真实 runtime 由 `Class.forName` exact binary name 加载并注册（live 日志见下一轮）。
- **pre-sequence staging**：`LsfFrameOutboundHandler` 在生成 Frame（分配 sequence）之前把 Rot 候选放进 `LsfPacketCoalescer<StagedWrite>`；slotKey 从编码 payload 解析 `entity:<id>:ground:<0|1>`（entityId VarInt + 2 angle bytes + onGround），不同实体/不同 onGround 不合并；非候选包先 flush pending 再发送，绝不跨 intervening 操作。合并后只分配一个 sequence（测试 seq2→下一帧3，无 gap）。
- **promises**：被替换的旧写 promise 与新写 promise 在最终聚合帧完成后一起成功/失败；排空在 ctx executor 的下一turn执行（一遍 writeAndFlush 后事件循环批量内合并）；channel 关闭时失败 pending，不会挂 promise。
- **容量**：`LsfPacketCoalescer` 默认 maxPendingFrames=1024（可构造覆写）；满时新 append 抛 IllegalStateException，但同 tail 替换仍允许。handler 容量32，满时先 flush 再重试，故不会无界。
- **测试**：coalescer capacity 1；runtime registry shape 2；`LsfOutboundCoalescingTest` 3（同槽 seq2 合并且 seq3 接续；不同 entity/onGround 及 intervening S3 不合并保序；onGround 分槽）。全量 **175 tests / 33 suites / 0 failures**（§12 追加 hard-limit 测试后）。
- **边界**：登记只对 exact class；staging flush 在事件循环下一turn，只有同一turn内连续同槽 Rot 才可合并，真实游戏频率下收益小/未测得；**§11 online smoke 的 solo superflat 未观察到任何 Rot staged/replaced 日志，真实合并收益未证**；coalescing 不覆盖 epoch/重连清空（每 channel handler 独立，channel 结束自然失效；跨 reconnect 不会复用）。
- build：JAR 9,742,738 bytes SHA-256 F17D10ECAC14E1AB17DC380CFC2A37BA570F05B960318B625CFBBD12E660AFD6（clean build，175 tests）。

## 11. Phase 3.7 最新构建 online 正版 smoke（2026-12-21 01:56–01:59，通过）

- 构建：`feature/phase-3.7-semantic-wiring` @ `8086977`（hot 链 + Rot pre-sequence staging）；JAR 9,742,738 / SHA F17D10ECAC14E1AB17DC380CFC2A37BA570F05B960318B625CFBBD12E660AFD6；最终 clean build 哈希相同（175 tests）。
- 环境：非提权 PCL-CE `D:\minecraft\PCL2_CE_Release_x64 - 副本.exe`，正版 LiSFeDCo_，1.21.1-NeoForge_21.1.264；隔离 Youer b85b26e0 online-mode=true 25570，0 plugins，同 pin。
- 操作：PCL 系统点击启动（shell AppActivate）→ 多人→服务器→加入；W ~0.9s + 左键（ServerboundSwingPacket → INTERACTION）→ pause-menu Disconnect → 退出游戏。
- 结果：ALPN /3 五流；双方 cipher/compression skip；UUID 认证加入。server relay `ended (clean): inboundOrderedFrames=156, inboundDependencyFrames=4`；client relay `ended (clean): inboundOrderedFrames=697, inboundDependencyFrames=8`；client session `ended (closed)`，无 relay error。证明确实双向存在非零 dependency 且 clean teardown。
- 双方均日志 `LSF QUIC coalescing registry: 1 production registration (net.minecraft...ClientboundMoveEntityPacket$Rot, CLIENTBOUND PLAY -> ENTITY_ROTATION_SNAPSHOT)`；但本 solo superflat 会话没有 `coalescing: staged/replaced` 日志 = 没有纯 Rot 快照经 staging，**未证明真实合并次数/收益**。
- 25565 状态：本轮前 21700 在监听，测试结束清理后 21700 仍在监听（此轮未再次重启）。上一轮 01:38 的 3688→21700 自动重启事件见 §9。
- 证据：`docs/evidence/phase3.7-online-final-smoke.log`、`phase3.7-online-final-smoke.png`。

## 12. Phase 3.7 relay 硬限拒绝→fail 确定性测试（2026-12-21 02:0x）

- 新增 `MultiStreamRelayTest.queueHardLimitRejectionFailsSessionAndInvokesRemoteAbort`：custom ProtocolLimits(4096,4096,...,1500,1500,250) → relay 有效流/总 queue=4096，highwater=3072。bulk writer 阻塞，上传5个~518B小帧（mailbox最多4帧），队列剩≥1小帧；再写~3618B大帧使 queue 超4096 → LsfQueueManager 拒绝 → upload 抛 IOException → fail()→remoteAbort→localRelay closed。断言 result=true + remoteAborted + localRelay.isClosed()。
- 全量 175 tests / 33 suites / 0 failures。
- 尚未做：WDRR 权重确定性集成测试（只有 scheduler 单测）；严格线速 WDRR、高负载/多人/长时/真实拥塞/性能验收仍无；H1高水位连带停读未改架构。
- 追加（02:1x）：`manyInterleavedFramesKeepExactPerStreamOrderThroughQueuesSchedulerAndWriters` 从 64/流→**256/流（5×256=1280 帧）** synthetic loopback/Piped stress 通过（无丢失、逐流严格保序、clean finish）；仍只是本机无真实网络拥塞/无吞吐计量的压力，不能当作性能验收。

## 13. 最终 clean 验证（2026-12-21 02:0x）

- `gradlew clean build --no-build-cache` BUILD SUCCESSFUL in 56s；8 actionable tasks all executed；**175 tests / 33 suites / 0 failures**；JAR 9,742,738 / F17D10EC…E660AFD6。
- Online smoke 已在此哈希（8086977代码）通过（§11）；hard-limit test 之后只改测试/文档，未改主代码。
- 待独立复审后决定 merge；剩余性能/WDRR验收未完成。