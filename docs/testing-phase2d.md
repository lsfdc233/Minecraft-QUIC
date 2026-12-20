# Phase 2D — Multi-Stream Transport 验收记录（review 修正版）

- 分支：`feature/phase-2d-multi-stream`
- 审查基线：`609b7e9`；independent review 发现 blocker/high 后修复提交：`8ea2d49`、`19a0fa3`；文档修正与最终 HEAD 见 `git log`。
- 最终 clean build（`gradlew clean build`）：`2026-12-20 23:20 clean rebuild；gradlew clean build --no-build-cache 从已提交源码生成最终 JAR；test 任务首次因 Gradle in-progress-results-generic.bin 缺失异常，随后 gradlew test --rerun-tasks --no-build-cache 通过 90 tests，gradlew build 再跑 BUILD SUCCESSFUL`
- 最终 JAR：`build/libs/lsf_quic-0.1.0-alpha.1.jar`，**9,679,056 bytes**，SHA-256 `856DB1C10BB3D5E699ED58F5C1722C8282218B02F38B79400DEFEE69E33ECAEA`
- 全量构建：**90 tests，0 failures/errors**（`build/test-results/test/TEST-*.xml`）
- 说明：实机验收在 2026-12-20 晚于 feature 分支完成（offline dev run 用 `9,675,205 / 7E7B…D6C312` 的上一版构建；online run 与 Phase 1 回归用 `9,675,640 / F356…CC4C` 的 pre-clean build）。之后独立 review 发现并发/失败路径问题，修复提交 `8ea2d49`、`19a0fa3` 及后续 clean rebuild 未重新跑完整实机。
- 验收环境：隔离 Youer 1.21.1-b85b26e0，127.0.0.1:25570，仅 lsf_quic，0 插件；普通 NeoForge 21.1.264 客户端（dev 与 PCL 正版会话各一轮）。线上 25565/PID 3688 未触碰；测试服已停止（运行者确认）。

## 1. 路线图 §4.6 验收清单（逐项限定证据范围）

- [x] **五条逻辑 Stream 可以正常创建**：`QuicMultiStreamIntegrationTest`（真实 Kwik UDP loopback）与 `multi-stream-youer-offline.log`、`multi-stream-youer-online.log` 都显示 streams=5，客户端映射 ID 依次 0/4/8/12/16；server 日志不打印逐流 ID，映射一致性由 integration test 的逐类型 ID 断言 + 两端镜像计数支撑。
- [x] **双端 Stream 映射一致**：显式 StreamInit(nonce, type) 绑定；integration test 逐类型断言两端 streamId 相同；live 两端同类型计数完全镜像。
- [x] **Packet Classifier 正确（范围限定）**：`LsfPacketClassifierTest` 9 个测试方法（纯 Java 按实际类名字符串表，不加载 MC 类）；非 PLAY/未知/CustomPayload→CONTROL；bundle delimiter+children 强制 CONTROL 由 `LsfOutboundRoutingTest` 2 个测试覆盖；live 只验证 observed 流量，不是全部 allowlist 类的实机触发。
- [x] **Packet 进入正确 Stream（聚合证据）**：offline 实机每流帧计数（client out/in）CONTROL 24/755、REALTIME 167/7、INTERACTION 1/0、ENTITY 0/14、BULK 46/130；online CONTROL 35/977、REALTIME 613/3、INTERACTION 128/0、ENTITY 0/35、BULK 63/209；两端 sender/receiver 方向镜像。**只有 CONTROL/REALTIME/BULK 双向都有帧；INTERACTION 只有 client→server；ENTITY 只有 server→client。** 这是聚合计数，不是逐包 trace。
- [x] **Stream 独立关闭不会误关闭其他 Stream（仅 core manager 层）**：`LsfStreamManagerTest.closingOneStreamDoesNotCloseTheOthersOrTheManager`、`LsfStreamRouter` 对已关流拒绝继续使用。真实 QUIC 上层策略相反：按协议 §3.3，READY 后任一必要 Stream 异常/提前关闭会关闭整个 Minecraft 会话（`MultiStreamRelayTest` 覆盖单流提前 EOF 触发整会话失败）。
- [ ] **单条 Stream 异常不会造成资源泄漏（部分验证，未完全达成）**：review 发现 READY 前断连泄漏（blocker，已修：Kwik `ConnectionListener` 清理 + late-stream 防重建）与 ACCEPT 写失败卡死（已修）；新增 `QuicMultiStreamIntegrationTest` 的 connection-close 回调断言、`MultiStreamRelayTest` 的三条失败/清理路径单测，并修复 REJECT→reset 竞态（改 FIN）与单流提前 EOF 不关会话。**尚未做**真实 reset/故障注入、注入 ACCEPT 写失败的单测、线程/内存/socket 泄漏计量；因此该验收项只算部分验证，不能宣称已完全证明。
- [x] **多 Stream 并发收发正常（有限样本）**：同一会话五条流均承载真实帧；offline + online 各 1 个玩家、约 68s/59s、loopback、0 插件。W 移动、`/tp`、`/summon`、`/data get`、`/help`、点击均成功（动作归属见 §2）。无压力/尾延迟/公平性测量。
- [x] **Login / Configuration / Play 正常**：offline dev 与 online 正版账号（PCL，`LiSFeDCo_`）都成功进服；online 日志确认两端 cipher skip 与 compression skip。每个模式仅一次短会话。
- [ ] **自定义 Payload 正常（部分验证）**：online 的 CONFIGURATION 阶段各方向各观察到 1 条分类日志：client `ServerboundCustomPayloadPacket`、Youer `ClientboundCustomPayloadPacket`，均分类 CONTROL，随后进服成功。**没有**自定义 mod channel、PLAY 阶段 CustomPayload、payload 内容/大包往返断言。
- [x] **Phase 2C 单流模式仍可用**：同一 multi-enabled Youer 服务端，client.multi_stream=false、packet_aware=true 以 `ALPN lsf-quic/2 (stream 0)` 登录进服；服务端未创建 multi-stream group。该回归用 offline dev 的上一版 9,675,205 JAR，不是 final clean JAR，未做 online 2C 回归。
- [x] **Phase 1 原始隧道回归（额外声明）**：client.packet_aware=false 以 ALPN `lsf-quic/1` 连接、`Dev joined the game`，隧道日志 `LSF QUIC connected ... stream 0` 和 `ended (closed)`，服务端 joined/left 正常。**Gradle wrapper 注意**：dev client JVM 在断开后被 force-stop 以释放 Gradle，原始任务因而记录 `BUILD FAILED` exit -1；不是隧道或服务端失败，但本轮不能称为客户端 Gradle 全绿。

## 2. 未做的压力项 / 已知边界（非阻断但必须记住）

- 未做：真实 QUIC reset/故障注入的线程/内存泄漏计量、ACCEPT 写失败注入、多玩家并发、大流量/长时压力、性能/tail latency、重连重建五流、2D→2C/TCP fallback 实机/单测、带插件或多个 mod 的 Youer。
- 未实现（按路线图留到 Phase 3+）：WDRR 调度、跨 Stream 依赖屏障、状态合并、Coalescing、诊断 UI。
- 跨 Stream 无全局顺序仍存在（S4 区块 vs S3 实体 vs S0 方块更新、传送 vs 区块等）；实机动作成功不代表任意负载下顺序正确。
- `MultiStreamRelay` 单个 upload 线程串行写五条流：Kwik SendBuffer 写满时 S4 大流可阻塞后续 S0/S1 帧（跨流发送 HOL）；这是 2D 架构边界，需要 Phase 3 的 per-stream 队列/调度解决。
- 正常 Disconnect 后：服务端 group 结束 `closed` 且记录 lost connection/quit；**客户端 helper 会走 `MultiStreamRelay.pump` 的 failed=true 分支并记录 `relay error`**（2C 单流回归同样如此）。pump 现在会以 WARN 输出捕获到的 Throwable 原因；历史日志无栈，原因未定位，**不能宣称无害**。
- `LsfStreamRouter`/`LsfFrameInboundHandler` 只实现 MINECRAFT_PACKET 数据路径；PING/PONG/GO_AWAY 为预留设计，当前明确拒绝。
- 样本仅 1 个玩家、loopback、0 插件的一次 offline + 一次 online；不要把结果外推到公网/生产。
- `/help` 证据来自 22:38 首轮 2D run（`client-2d-1.log`），不在 counters run；`/tp`、`/summon`、`/data get`、W 移动、点击来自 offline counters run；online run 的动作是进服、`/Tpsbar` 命令、移动/交互/实体/区块流量。
- 原始 Youer 日志在 `/tp` 后有两条 `Dev moved too quickly!` WARN（命令传送的预期移动检查）；客户端启动有旧日志文件锁噪声；均与传输结论无关。

## 3. 证据

- offline 2D：`docs/evidence/multi-stream-youer-offline.log` + `multi-stream-{ingame,f3-moved,armor-stand-query,teleport}.png`（Run JAR 9,675,205 / 7E7B…）
- online 2D：`docs/evidence/multi-stream-youer-online.log` + `multi-stream-online-success.png`（Run JAR 9,675,640 / F356…）
- Phase 1 live：`docs/evidence/multi-stream-phase1-regression.log`（final pre-clean JAR）
- 协议与 review 修复：`docs/protocol/stream-routing.md` §1–§14
- ignored 原始日志：`.research/logs/*-2d-*-success.log`、`pcl-client-2d-online-final.log`、`youer-2d-online-final.log`、`client-2c-regression-2d.log`、`youer-2c-regression-2d.log`、`client-phase1-2d-regression.log`、`youer-phase1-regression-final.log`
- ignored review：`.research/review-phase2d.md`、`.research/review-phase2d-docs.md`、`.research/review-phase2d-rereview.md`、`.research/review-phase2d-rereview2.md`

## 4. Independent review 与修复（2026-12-20 深夜）

- 代码 review（`phase2d-reviewer`）在 baseline `609b7e9` 的结论：**需修复，不可直接合并**。
  - **Blocker B1**：QUIC 连接在 READY 前断开时 `MULTI_GROUPS`/`streamSlots` 永久泄漏（256 次可耗尽全部接入）。修复 `8ea2d49`：`QuicServerTransport.ConnectionStreamHandler.onConnectionClosed` + Kwik `ConnectionListener.disconnected`；service 在 executor 幂等 `group.close`/`cleanupMultiGroup` 释放 slot；弱引用 closed set 防止晚到 stream 为已关闭连接重建 group。`19a0fa3` 又封住 computeIfAbsent 插入/断连回调竞态（插入后复查 closed set，命中即 close+cleanup）。新增 close 回调 integration 断言；仍缺 QuicServerService 级 permit 归零测试。
  - **High H1**：REJECT 后立即 resetStream 可冲掉 REJECT。修复：REJECT 改 graceful FIN + abortReading，不立即 reset；集成测试在写 REJECT 后延迟 250ms 再读，仍得到结构化 REJECT。
  - **High H2**：第五条 ACCEPT 尚未写出就把 manager 置 READY，写失败后 group 卡死。修复：ACCEPT 写失败即 `group.close(...)`，让 readyFuture 异常、连接/槽位清理；无单测（见清单第 6 项部分验证）。
  - **High H3/H4**：READY 后单条远端流 FIN/提前 EOF 被忽略到 idle timeout。修复（`8ea2d49`→`19a0fa3` 复审修正）：本地 upload 先 EOF 或对端在 500ms grace 内协调发送五流 FIN 时走 clean；仅单流/部分 FIN 超时或读异常时关闭整个 session。`MultiStreamRelayTest` 3 个用例覆盖单流 EOF fail、对端五流 FIN clean、本地先 EOF clean。
  - **Medium M1**：16 MiB per-stream 时 5×流缓冲 > 64 MiB 上限未被处理。修复：多流时 per-stream effective 夹紧到 64 MiB/5 并 WARN，connection effective 按 `max(8 MiB, 5×effectiveStream)` 提升（不再超过上限）。
  - **Medium M2**：默认 1→8 streams / 4→8 MiB 无条件放大 /1、/2 资源面。修复：`QuicConfig` 默认恢复 1 / 4 MiB，仅 `server.multi_stream=true` 启动时 effective 提升到 ≥8 / ≥8 MiB（并打 WARN）。
  - **L1**：PING/PONG/GO_AWAY 文档说允许但 inbound 拒绝。修复：router/入站明确拒绝为“2D reserved/not implemented”，文档同步。
  - **L2**：adapter 测试的 wrongType 实际因 priority 被拒。已改名；物理 streamType 绑定由 `MultiStreamRelay` 校验，router 单测另有 mismatch 断言。
  - 新增测试：`LsfOutboundRoutingTest`（bundle 开/闭/子包强制 S0 2 个）、`MultiStreamRelayTest`（3 个）、connection close 回调断言、延迟 REJECT 读取。
- 文档/证据审阅（`docs-evidence-auditor`）在本轮同时完成；本文件与 README/evidence logs 据此更正了：五流双向的错误表述、测试计数、bundle 测试、relay error 归因、Phase 1 Gradle exit、旧 JAR/commit 时间线、mock/范围限定。
- 复审：第一次复审 `.research/review-phase2d-rereview.md` 仍指出 B1 插入/断连窄竞态与 H3 对端正常关闭误报；`19a0fa3` 修复后，最终复审 `.research/review-phase2d-rereview2.md` 结论为 **代码层面可合并 main，无剩余 Blocker/High**（非阻断跟进：service 级归零/并发测试、H2 注入、M1 配置测试仍缺，500ms 窗口在弱网下可能误报 teardown）。