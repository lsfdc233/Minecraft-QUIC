# Phase 4A — Spill Valve 性能 / 负载分析

- 日期：2026-12-21；证据时间戳 `2026-12-21T14:02:36Z`–`14:02:42Z`。
- 分支 / 基线：`feature/phase4a-spill-acceptance`（未提交），基于 `main` `5133611`。
- 测试文档：`docs/testing-phase4-spill.md`；证据日志：`docs/evidence/spill-load-test.log`、`spill-multiplayer-test.log`、`spill-long-running-test.log`。
- 环境：Windows 11，JVM `21.0.11`（日志首部记录）；未采集硬件型号/CPU/磁盘型号。所有数字来自**同一次 `gradlew.bat test` 运行**（194 tests / 36 classes / 0 fail；`Phase4ASpillAcceptanceTest` 6.095 s）。
- 性质：自动 harness 的确定性负载数据，**不是**网络吞吐基准、游戏性能或长时间 soak 结论；仅用于证明 spill 在真实 relay 路径上实际发生、有界、可回收且不破坏 FIFO。

## 1. 方法概要

- 夹具：每 session 一个真实 `MultiStreamRelay.pump`；本地 Minecraft 侧为真实 loopback TCP socket 对，五个远端 outbound stream 亦为真实 TCP socket 对；BULK 输出套 `PermitBulkOutput`（permit=0 时 writer 真实阻塞在 `write()`）；每个 outbound 流由独立 consumer 线程读取真实 Frame v2 wire bytes。
- 指标来源：新增包内 `MultiStreamRelay.SpillMetrics` observer（`appendedFrames/Bytes`、`deliveredFrames/Bytes`、`pendingBytes/Frames`、`totalFileBytes`、`maxFileBytes`、`compactions`、`truncations`）；`totalFileBytes/maxFileBytes` 来自 `LsfStreamSpill.Stats` 的 lane 写偏移（等于实际文件大小），并另有 `Files.list/Files.size` 独立扫描。
- 计时：`System.nanoTime()` 相对时间；含测试线程轮询/调度、Gradle 测试 JVM 与 2 ms 条件轮询开销。单次运行、无预热、无重复，不应把毫秒小数当统计结论。

## 2. 三组关键指标

| 指标 | 单 session 负载 | 多 session 并发 | 长时 / 部分排空 churn |
|---|---:|---:|---:|
| session 数 / 逻辑流 | 1 / 5 | 8 / 40 | 1 / 5 |
| 限额 profile | PACKET_TRANSPORT：stream queue 4 MiB / total 16 MiB；spill 4 MiB / 8 MiB | 自定义：stream queue 1 MiB / total 4 MiB；spill 2 MiB / 4 MiB（每 session） | 自定义：stream queue 1 MiB / total 4 MiB；spill 1 MiB / 2 MiB |
| BULK payload / 帧数 | 4096 B × 1500 | 4096 B × 360 / session（合计 2880） | 1024 B；初始 1000 + 300 轮 × 40 = **13000** |
| REALTIME payload / 帧数 | 128 B × 20 | 128 B × 4 / session（合计 32） | 128 B；每轮 1 帧，共 **301** |
| 真实 spill | appended 732 帧 / 3,020,232 B | 每 session 165 帧 / 680,790 B；合计 1320 帧 / 5,446,320 B | appended **12,242 帧 / 12,903,068 B** |
| delivered | 732 帧 / 3,020,232 B | 1320 帧 / 5,446,320 B | 12,242 帧 / 12,903,068 B |
| 最终 pendingBytes | 0 | 0（每 session） | 0 |
| pending 峰值 | 3,020,232 B（732 帧） | 680,790 B/session（165 帧） | 299,336 B（284 帧） |
| 文件峰值（per lane / 总） | 3,020,232 / 3,020,232 B（配额 4,194,304 / 8,388,608） | 680,790 / 680,790 B（配额 2,097,152 / 4,194,304） | **1,047,676** / 1,047,676 B（配额 1,048,576 / 2,097,152） |
| 回收计数 | compactions 0；truncations 1 | 每 session compactions 0；truncations 1 | **compactions 16；truncations 1** |
| 关键阶段耗时 | spill-ready 115.64 ms（send 91.44 ms）；REALTIME 全到 +16.28 ms；drain 293.41 ms；total 433.97 ms | 到全员 spill ~212 ms；全员 REALTIME ~221 ms；total 414.55 ms；每 session doneMs 199–215 ms | churn 4854.87 ms；drain 127.56 ms；total 5102.79 ms；300 轮，平均 16.18 ms/轮 |
| REALTIME 延迟（harness） | count 20；p50 8.50 / p99 9.46 / max 9.46 ms | 每 session 4 帧；max 0.47–1.91 ms（worst 1.91） | count 301；p50 0.63 / p99 2.48 / max 6.85 ms |
| 结果 | PASS | PASS | PASS |

说明：`single-session` 的 spill-ready 时刻读取的实际目录为 1 个 session dir / 1 文件 / `2,615,884 B`（读取时 upload 仍在追加；observer 当时 2,624,136 B；收尾峰值 3,020,232 B）。多 session 首次 barrier 扫描为 8 dirs / 8 files / 5,351,422 B / max 680,790；REALTIME 后扫描为 8 / 8 / 5,446,320 / max 680,790。所有值均由真实 `Files.size` 扫描与 observer 双重确认（见证据日志）。

## 3. 派生吞吐（仅供相对参考）

由日志中的 BULK wire 长度（Frame v2：payload + 18 B；长时 payload 1024 → 1042 B；4096 → 4114 B）与阶段耗时推算：

- 单 session：1500 × 4114 B = **6,171,000 B**。release 后 293.41 ms 内全部 1500 帧（加 20 REALTIME）到达 → **约 21.0 MB/s**（十进制 MB；含 consumer/FIFO 校验/管道开销）。
- 多 session：8 × 360 × 4114 B = **11,848,320 B**。整个场景 wall time 414.55 ms（含建连、barrier 与校验）→ **约 28.6 MB/s 聚合**；这些是 8 个独立 relay session 同 JVM 线程池，不是 8 个真实游戏客户端。
- 长时 churn：13000 × 1042 B = **13,546,000 B**。churn 窗口 4854.87 ms → **约 2.79 MB/s**；包含每轮 deliberate permit 等待与 2 ms 轮询，不代表 relay 上限。平均 16.18 ms/轮（40 帧新增 + 40 帧放行 + 1 REALTIME）。
- spill 追加侧：单 session 在 send 91.44 ms 内、启动后 115.64 ms 已有 636 帧 / 2,624,136 B 进入 spill；长时运行累计 12.9 MB spill append 与 16 次 compaction，全程未见 upload/REALTIME 失败或 watchdog 误杀。
- 记录头开销：每条 spill 记录 = 4 B 长度 + wire + 8 B 纳秒时间戳 = wire + 12 B。单 session：3,011,448 B wire → 3,020,232 B 记录（+8,784 B，+0.29%）；长时：12,756,164 B wire → 12,903,068 B（+146,904 B，+1.15%）。时间戳用于回填后保留队列 age 诊断。

## 4. 观察与解读

1. **真实触发得到确认**：三组均为 `appendedFrames>0`（732 / 1320 / 12242），`deliveredFrames` 与 `appendedFrames` 完全相等，结束时 `pendingBytes=0`；之前 smoke 的 0/0/0 状态已不再代表现状。
2. **BULK 阻塞下的 REALTIME 隔离成立（本 harness 条件）**：单 session `bulkReceived=0` 时 20 帧 REALTIME 已全部到达（spill-ready 后 16.28 ms）；8 session 全部在 BULK permit-blocked 且 spill pending 时收到 REALTIME（worst max 1.91 ms）；长时每轮（pendingBytes>0）REALTIME 均到达。注意延迟数字含测试轮询，且 harness 不是真实 Kwik/Minecraft 环境，不能外推为游戏延迟。
3. **文件配额当前成立，且靠 compaction 而非“没写多少”**：长时组 12.9 MB 累计追加远超 1 MiB 配额；`compactions=16` 将已消费前缀搬回文件头，最终 `truncations=1` 清零；峰值 1,047,676 B 距配额仅 900 B。若只保留 `f930a5b` 的“排空才截断”（见 §5），该场景文件会增长到约 1.4 MB+ 并持续无界——本轮新增的追加前 compaction 是该项通过的原因。
4. **多 session 资源叠加**：8 个 session 同时在 spill 中（独立 session 目录与配额），实际总文件 5,446,320 B = 8 × 680,790 B；每 session 未越过 2 MiB per-stream / 4 MiB total。仍未实现 server-wide 总配额，不能据此推断 100+ 会话时的磁盘上限。
5. **回收与清理**：三组结束时 `scanSpillFiles` 均 `sessionDirs=0, files=0`，长时 `totalFileBytes=0`；没有 stale 目录。

## 5. 验收中顺带修复的缺陷（对本报告数字有直接影响）

- 复审修复 `f930a5b` 的 H1 只在 lane `pendingFrames==0` 时 `setLength(0)`；如果 spill 一直有 pending（持续 churn 的真实形态），`readOffset` 只前进、文件不回收，quota 只管 `pendingBytes`，磁盘文件仍可无界增长。
- 本轮在 `LsfStreamSpill.tryAppend` 中追加前检查目标 lane 文件/全部 lane 文件是否会超过 per-stream/total 配额，需要时 `compactLane`（把未读尾部移到文件头并截短）；`poll` 完全排空时仍截断到 0；新增 `compactions/truncations` 计数供观测。
- 单测 `LsfStreamSpillTest.partialDrainChurnCompactsFilesToStayWithinPerStreamAndTotalQuota`（BULK+REALTIME 两 lane、1500 轮、始终 pending>0）逐轮断言 `totalFileBytes≤totalQuota`、`maxFileBytes≤perStreamQuota` 并抽查真实 `Files.size`；该缺陷是长时验收数值能够满足“文件≤quota”的前提。

## 6. 未测量 / 局限

- 未测 CPU、磁盘 I/O 延迟/IOPS、RSS/GC、线程数、真实网卡/UDP loss；没有比较 spill on/off 的整体吞吐。
- 单次运行、无预热；Gradle JUnit JVM、2 ms 条件轮询、consumer 列表与逐帧 payload 校验都在计时内。所有毫秒/吞吐只用于同次实验的相对描述，不能当性能承诺或回归基线。
- 长时组是 300 轮 / 约 5.1 s 的确定性 churn（13000 帧），不是小时级 soak；“长时间”证据需后续真正的 soak（本轮未做）。
- 未测真实 Youer/Minecraft 客户端、真实 Kwik/UDP 传输、Windows 文件占用/删除失败路径；本轮只证明自动 harness 下的 relay 层行为。
- 复审 Medium 项仍在：upload/refill 持 relay `lock` 期间做同步 `RandomAccessFile` I/O（慢盘会扩大为 scheduler/writer 等待）、无 server-wide spill 配额、无启动期 `per_stream<=total` 校验等；本次未做锁内 I/O 延迟 profiling。
- 默认配置仍为 `multi_stream_spill.enabled=false`；本报告不作为默认开启依据（4A.5 还需真实游戏/高负载/长时间及资源数据）。

## 7. 复现与证据

```powershell
.\gradlew.bat test --tests top.lsfstudio.quic.bridge.Phase4ASpillAcceptanceTest
.\gradlew.bat test
```

验收日志（本文数字出处）：
- `docs/evidence/spill-load-test.log`（单 session，RESULT=PASS）
- `docs/evidence/spill-multiplayer-test.log`（8 sessions，RESULT=PASS）
- `docs/evidence/spill-long-running-test.log`（300 轮 churn，RESULT=PASS）

复跑会更新日志时间戳与毫秒数；确定性计数（帧数、bytes、配额、compactions/truncations、cleanup）按测试参数应保持稳定。
