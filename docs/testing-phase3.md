# Phase 3 — 调度、背压、依赖与安全合并 测试记录（里程碑）

> 状态：Phase 3 四块核心（WDRR、队列/背压/flow、Sequence/Dependency/Ordering、安全 Coalescing 白名单）与 WDRR/背压的 relay upload 接入已交付；**接收端 ordering/dependency、pre-chain coalescing 接线、online smoke、高负载/多玩家/长时验收尚未完成**，不宣称 Phase 3 全量验收通过。

- 分支：`feature/phase-3-scheduler`（未合并 main）；当前代码基线 `28b7159`（含 §6 Disconnect lifecycle 修复）。
- 最新 JAR（teardown 修复构建）：`build/libs/lsf_quic-0.1.0-alpha.1.jar`，**9,727,718 bytes**，SHA-256 `1BD0F6E829A78F2A49271706B089E54C37A623C24BCEDB69F471B057097924FA`（`gradlew build` 2026-12-21 00:21）。§2/§2b 的旧 smoke 用先前 da6813e JAR（9,727,238 / `97A2…0A3`）。
- 说明：此 JAR 包含 WDRR/队列/flow 已接入 `MultiStreamRelay` upload 路径，以及尚未接线的 ordering/coalescing 纯核心；不包含任何真实 Packet 合并注册、非零 dependency 或接收端 ordering 接线。

## 1. 自动化（2026-12-20）

- 全量：**135 tests，0 failures/errors，27 个测试类**（2026-12-21 00:01）。
- Phase 3 新增：WDRR 7、队列/背压/flow 9、Sequence/Dependency/Ordering 17、Coalescing 10、relay 非 HOL/顺序 2。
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
- WDRR 目前是准入/交接调度（scheduler→每流 writer），不是线速公平调度；没有性能/压力结论。**H1 边界**：非 HOL 只到有界缓冲为止（mailbox 4帧/1MiB，队列高水位默认约3MiB/流、12MiB/总）；超过后 upload 停读全部流，阻塞 writer 无超时，不能称为端到端“Realtime 不被 Bulk 长阻塞”验收通过。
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
- 所有纯核心与 relay 更改位于 `feature/phase-3-scheduler`，未合并 main；`main` = `c6e0eae`（Phase2D）。25565 未触碰。

## 6. 收尾修复：客户端 Disconnect relay error 根因（`28b7159`，2026-12-21 00:23–00:26）

- **根因**：客户端 Minecraft 连接关闭时 `LsfFrameInboundHandler.channelInactive` 调用 `context.close()`；packet-aware/多流 context 的 closeAction 立即 `session.close()`，在 `MultiStreamRelay`/`StreamRelay` 尚未排空并完成 FIN 交换前就关掉 QUIC Connection。下载线程因此抛 `tech.kwik.core.StreamClosedException: Connection closed`，helper 把正常 Disconnect 记为 `relay error`（Phase 2D/2C 均如此）。
- **修复**：`QuicConnectionNegotiator` 为客户端 relay-owned context 标记 `deferTransportCloseOnChannelInactive`；`LsfConnectionContext.onChannelInactive()` 只把 pipeline state 置 CLOSED，不触发 session.close；`Negotiated.close()`/`NegotiatedMulti.close()` 在 pump() 返回后的 finally 中真正关闭 session（若已关则跳过）。`LsfFrameInboundHandler.channelInactive` 改用 `context.onChannelInactive()`。`MultiStreamRelay` 下载线程在 local EOF 之后的本地 socket 写失败只记 debug，不再把已由本地发起的正常 teardown 判为 relay error（非本地 EOF 的错误仍 WARN+fail）。服务端 context 未标记，行为不变。
- **自动化**：新增 `QuicConnectionNegotiatorTest.relayManagedChannelInactiveClosesPipelineStateButKeepsSessionOpenUntilNegotiatedClose`；之前 135 tests 加此测试后 136。
- **实机 smoke（同修复构建 JAR 9,727,718 / `1BD0…24FA`）**：隔离 Youer 25570 offline，分别用 2D `/3` 与 2C `/2` 配置进服，再通过暂停菜单 Disconnect 返回 Play Multiplayer：
  - 2D 客户端：`LSF QUIC multi-stream session 1 for 127.0.0.1:25570 ended (closed)`；**无** download stream WARN、**无** relay error；服务端 `group 1 ended (closed)` 且正常 lost connection/退出。
  - 2C 客户端：`LSF QUIC packet-aware session 1 for 127.0.0.1:25570 ended (closed)`；**无** relay error；服务端正常 lost connection/退出。
- 证据：`docs/evidence/phase3-teardown-fix-smoke.log`；ignored 源日志 `.research/logs/client-phase3-teardownfix-2d.log`、`.research/logs/client-phase3-teardownfix-2c.log`。测试服已停止，`.research/youer-test/mods` 与 run/config 已恢复；25565 PID 3688 未动。
- 本节取代 §2/§2b 旧记录中“relay error 未解决”的结论；旧日志仍保留为修复前历史证据。仍然没有 online 正版、高负载/多玩家/长时验收。