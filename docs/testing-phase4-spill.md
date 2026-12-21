# Phase 4A — Spill Valve 真实验收（自动 harness）

- 日期：2026-12-21（证据时间戳 `2026-12-21T14:02:36Z`–`14:02:42Z`，UTC）。
- 分支 / 基线：`feature/phase4a-spill-acceptance`，基于 `main` `5133611`（含 spill P1、High 修复、spill-enabled smoke）；本轮改动未提交。
- 结论：**三组自动验收全部通过（RESULT=PASS）**；本轮首次由自动 harness 实际触发 spill：`appendedFrames>0`、`deliveredFrames>0`、最终 `pendingBytes=0`，并验证 FIFO 无丢/重、BULK 阻塞下 REALTIME 进展、溢出文件不超过配额、结束清理。
- 全量测试：**195 个 JUnit 测试 / 36 个测试类 / 0 failures / 0 skipped**（`gradlew.bat test`，48 s Gradle）；本验收测试类 3 个 @Test 共 **6.095 s**（单 session 0.463 s、多 session 0.435 s、长时/churn 5.194 s），低于 2 min 预算。
- 范围声明：这是**自动 harness 验收**（真实 `MultiStreamRelay` + 真实 loopback TCP socket 对 + 真实 Frame v2 wire bytes + permit 控制的 BULK 输出），**不是** Youer/Minecraft 实机验收，也不是真实 UDP/Kwik QUIC 传输验收；默认配置仍未改（`multi_stream_spill.enabled=false`）。

## 1. 与之前 smoke 的区别

- `docs/evidence/phase4-spill-enabled-smoke.log`（main `5133611`）仅验证配置接线；日志为 `appendedFrames=0, deliveredFrames=0, pendingBytes=0`，没有真实触发 spill。
- 本轮新增 `Phase4ASpillAcceptanceTest`：用 permit 控制的 BULK writer 让 BULK 在前台真实阻塞（不是放慢 `PipedInputStream` 碰运气），等观测器确认 `appendedFrames>0` 后才继续；读取并校验每一帧的 sequence 与完整 payload；测试后扫描真实 filesystem 目录确认清理。

## 2. 新增的验收接口 / 修复

### 2.1 包内 metrics observer（不改变默认行为）

- `LsfStreamSpill` 新增 `Stats` 不可变快照 + `stats()`、`totalFileBytes()`、`maxFileBytes()`，以及 compaction/truncation 计数。
- `MultiStreamRelay` 新增包内 `record SpillMetrics(enabled, appendedFrames, appendedBytes, deliveredFrames, deliveredBytes, pendingBytes, pendingFrames, totalFileBytes, maxFileBytes, compactions, truncations)`，以及仅包内可见的 `pump(..., Consumer<SpillMetrics>)` 重载；observer 在 spill 初始化、每次 upload 准入、每次 refill 有进展、pump 返回前被同步调用（不能阻塞）。生产/既有调用传 `null`，默认路径不调用 observer。
- harness 通过 observer 读取 mid-run 指标（而非只看最终日志），断言 `appendedFrames>0` 发生在 BULK writer 仍被阻塞时；结束时再次断言 `pendingBytes=0`。

### 2.2 验收中发现并修复：部分排空 churn 下文件仍可超过配额

- 复审修复 `f930a5b` 只在 lane 的 `pendingFrames==0` 时截断文件；若 spill 一直有 pending（长时 churn 的真实形态：持续 poll 头部 + append 尾部），已消费前缀不会被回收，`file length = readOffset + pendingBytes` 会持续超过配额直到磁盘无界。
- 修复：`LsfStreamSpill.tryAppend` 在追加前若会令该 lane 文件（或全部 lane 文件之和）超过 per-stream/total 配额，则先 `compactLane` 把未读尾部搬到文件头并截断（`readOffset>0` 时）；`poll` 完全排空时仍截断到 0。新单测 `LsfStreamSpillTest.partialDrainChurnCompactsFilesToStayWithinPerStreamAndTotalQuota`（两 lane、1500 轮、始终保持 pending>0）逐轮检查 `totalFileBytes≤totalQuota`、`maxFileBytes≤perStreamQuota` 与实际 `Files.size`，并验证 compaction 发生、累计 appended > quota。
- 本轮长时验收直接在真实 relay 路径证明：累计 appended `12,903,068 B`（约 12.3× 的 1 MiB per-stream 配额）→ `compactions=16`、最终 `truncations=1`，全程 `peakMaxFileBytes=1,047,676 B ≤ 1,048,576 B`。

## 3. Harness 结构

- 位置：`src/test/java/top/lsfstudio/quic/bridge/SpillAcceptanceHarness.java`（session 夹具）与 `Phase4ASpillAcceptanceTest.java`（三组测试）。
- 每个 session：一个真实 `MultiStreamRelay.pump`；本地 Minecraft 侧用真实 loopback TCP socket 对；远端五条流各用 TCP socket 对承载 relay 的 outbound `OutputStream`（真实 socket 写背压）；远端入站方向用 `PipedInputStream` + `FrameInputStream`，在 teardown 才 close 以产生 remote FIN。
- BULK 输出包一层 `PermitBulkOutput`：每次 `write` 消耗 1 个 permit；permit=0 时 writer 真实阻塞在 `write()`。`allowWrites(k)` 精确放行 k 帧后再次阻塞（用于长时部分排空）；`releaseAll()` 全量排空。
- 每个 consumer 线程用 `FrameInputStream` 读取 relay 写出的帧，记录 `(sequence, payload, receivedNanos)`；测试在主线程对整段列表逐帧校验 `sequence == 2+i` 与完整 payload（`payloadFor` 字节模式），所以丢帧、重复、乱序、内容改坏都会失败。
- 文件大小断言来自两处：`Files.list` + `Files.size` 对真实 spill 目录取样（含每 session 目录与单文件大小），以及 observer 的 `totalFileBytes`/`maxFileBytes` 峰值；清理断言为结束后 `sessionDirs=0, files=0`。

## 4. 三组验收结果（本次实际运行值）

### 4.1 单 session 负载（`evidence/spill-load-test.log`）

- 配置：`ProtocolLimits.PACKET_TRANSPORT`（per-stream 4 MiB / total 16 MiB，高水位 75%）；spill `perStream=4 MiB, total=8 MiB`；1500 BULK × 4096 B payload + 20 REALTIME × 128 B；BULK writer 全程 permit 阻塞直到 REALTIME 全部到达；之后 shutdown local output 再 release。
- 真实触发：spill-ready 时 `appendedFrames=636, appendedBytes=2,624,136, pendingBytes=2,624,136`；实际目录扫描 1 个 session 目录 / 1 个文件 / `2,615,884 B`（读取时仍在追加，两个值均 ≤ 配额）。
- 隔离：REALTIME 20 帧全部在 BULK 仍阻塞时收到（`bulkReceived=0`），`afterSpillReadyMs=16.28`，p50=8.50 ms、p99=9.46 ms、max=9.46 ms。
- 排空：release 后 `bulkReceived=1500`、`realtimeReceived=20`；`drainMs=293.41`，`spillPhaseMs=24.92`，`totalMs=433.97`。
- 最终：`appendedFrames=732, appendedBytes=3,020,232, deliveredFrames=732, deliveredBytes=3,020,232, pendingBytes=0, pendingFrames=0, totalFileBytes=0`；`truncations=1`；`peakMaxFileBytes=3,020,232 ≤ 4,194,304`、`peakTotalFileBytes=3,020,232 ≤ 8,388,608`。全部 1500 BULK / 20 REALTIME FIFO 顺序与 payload 校验通过；cleanup `sessionDirs=0, files=0`；`RESULT=PASS`。

### 4.2 多 session 并发（`evidence/spill-multiplayer-test.log`）

- 配置：8 个并发 session（40 条逻辑流）；`ProtocolLimits(maxFrame=64 KiB, total queue=4 MiB, stream queue=1 MiB)`；每 session spill `perStream=2 MiB, total=4 MiB`；每 session 360 BULK × 4096 B + 4 REALTIME × 128 B。
- 全部 8 个 session 同时进入 spill 后由 main 扫描（`atMs=211.96`）：`sessionDirs=8, files=8, totalBytes=5,351,422, maxFileBytes=680,790`；所有 8 个 session 都收到 REALTIME（`atMs=220.78`，`bulkReceived=0`）后再次扫描 `totalBytes=5,446,320, maxFileBytes=680,790`。每 session 目录 bytes ≤ 4,194,304，单文件 ≤ 2,097,152。
- 逐 session 结果：每 session `appendedFrames=165`、`appendedBytes=680,790`、`deliveredFrames=165`、`deliveredBytes=680,790`、`pendingBytes=0`；8 个合计 `appendedFrames=1320, appendedBytes=5,446,320`，delivered 相同。
- 延迟 / 时间：每 session 4 帧 REALTIME 的 max 在 0.47–1.91 ms 范围（汇总 worstRealtimeMaxMs=1.91）；`totalMs=414.55`（到 main 全部结果收集完成）。
- cleanup `sessionDirs=0, files=0`；全部 2880 BULK / 32 REALTIME 帧 FIFO + payload 校验通过；`RESULT=PASS`。

### 4.3 长时 / churn（`evidence/spill-long-running-test.log`）

- 配置：1 session；`ProtocolLimits(maxFrame=64 KiB, total queue=4 MiB, stream queue=1 MiB)`；spill `perStream=1,048,576, total=2,097,152`；payload 1024 B；初始 1000 BULK；**300 轮**，每轮加 40 BULK，再 permit 放行 40 帧（部分排空，lane 始终有 pending），每轮发送 1 帧 REALTIME 并等待到达。
- 真实触发 / churn：最终 13000 个 BULK 帧全部收到、301 个 REALTIME 全部收到；`appendedFrames=12,242, appendedBytes=12,903,068`，`deliveredFrames=12,242, deliveredBytes=12,903,068`，`pendingBytes=0, pendingFrames=0`。
- 文件有界与回收：`peakPendingBytes=299,336`；`peakMaxFileBytes=1,047,676 ≤ 1,048,576`（差 900 B 未越界）；实际扫描每 5 轮断言 ≤ 配额；`compactions=16`、最终 `truncations=1`；累计 appended 12.9 MB ≫ 1 MiB 配额，证明不是靠“总字节小”而是靠回收。
- 隔离 / 延迟：每轮 `pendingBytes>0` 时 REALTIME 均到达；301 帧 REALTIME 的 p50=0.63 ms、p99=2.48 ms、max=6.85 ms；无 quota 回退导致的 extra drain（`extraDrainPermits=0`）。
- 时间：`churnMs=4854.87`、`drainMs=127.56`、`totalMs=5102.79`；cleanup `sessionDirs=0, files=0`；`RESULT=PASS`。

## 5. 需求 → 断言映射

| 要求 | 自动断言 / 证据 |
|---|---|
| 真实触发 spill，不能是 smoke | observer 中 `enabled=true` 且三组结束 `appendedFrames>0`（732 / 1320 / 12242），并有真实 spill 文件扫描；`pendingBytes=0` 收尾 |
| appended/delivered 完整 | 每组 `appendedFrames==deliveredFrames`、`appendedBytes==deliveredBytes`；长时组 13000/13000 BULK 逐帧收到 |
| FIFO 无丢/重 | consumer 记录列表逐帧 `sequence==2+i` 且 payload 与 `payloadFor` 完全一致；BULK、REALTIME 均覆盖 |
| BULK 阻塞下 REALTIME 进展 | 单 session `bulkReceived=0` 时 20 帧 REALTIME 全到；8 session 全部同条件；长时每轮 `pendingBytes>0` 时 REALTIME 到达 |
| 文件 ≤ quota | mid-run actual `Files.size` 扫描 + observer 峰值：单 session 3,020,232 ≤ 4 MiB；多 session 每 session 680,790 ≤ 2 MiB 且总 5,446,320 ≤ 8×4 MiB；长时 1,047,676 ≤ 1 MiB；单测另覆盖两 lane 的 total 配额 |
| cleanup | 每组结束 `scanSpillFiles` 的 `sessionDirs=0, files=0`；长时 `totalFileBytes=0` |
| 回归 | 既有 spill/relay 测试 + 全量 `gradlew.bat test`：195 / 36 类 / 0 fail |

## 6. 复现

```powershell
# 三组验收（会重写 docs/evidence/spill-*.log）
.\gradlew.bat test --tests top.lsfstudio.quic.bridge.Phase4ASpillAcceptanceTest
# spill 纯 Java 单测（含部分排空 compaction 回归）
.\gradlew.bat test --tests top.lsfstudio.quic.backpressure.LsfStreamSpillTest
# 全量
.\gradlew.bat test
```

日志文件（本环境复跑会更新时间戳/数值）：`docs/evidence/spill-load-test.log`、`docs/evidence/spill-multiplayer-test.log`、`docs/evidence/spill-long-running-test.log`；性能分析见 `docs/research/phase4-spill-performance.md`。

## 7. 未完成 / 边界（不要外推）

- **未做真实 Youer/Minecraft 客户端实机负载**，也未做真实 Kwik/UDP 网络下的 spill 验收；harness 的远端 stream 输出是 TCP socket，入站 reader 是 pipe，延迟/吞吐数据仅代表该自动夹具，不代表游戏或真实网络性能。
- 未做 CPU、磁盘 I/O 延迟、GC、RSS 的量化采样；长时组是 300 轮 / 约 5.1 s 的确定性 churn，不是小时级 soak。
- `multi_stream_spill.enabled` 仍默认 `false`，本轮不改变默认开启决策；server-wide 全局 spill 配额仍未实现（仅有 per-session per-stream/total）；锁内磁盘 I/O（复审 Medium）未优化；真实磁盘满/权限失败/Windows 删除失败未在本次自动 harness 中专项覆盖（既有 IO 失败测试保留）。
- 多 session 并发是 8 个独立 relay session（同 JVM 线程池），不等同于真实 8 个 Minecraft 客户端；并发资源叠加的结论限于 spill 文件/字节配额与 relay 层 FIFO/延迟。

## 4A.4 Medium/Low：已做的配置与清理加固（2026-12-21 晚）

- QuicConfig.multiStreamSpillPolicy()：enabled 时若 directory 为 null/blank 抛 IllegalArgumentException；per_stream_bytes > total_bytes 抛带两值的 IllegalArgumentException；避免非法配置晚/隐式失败。
- LsfSpillPolicy constructed enabled 时也拒绝 blank directory，作为独立纯核心防线。
- LsfStreamSpill.tryAppend 的 lane 首次建文件：先将临时文件创建在局部变量，RandomAccessFile 初始化抛 IOException/RuntimeException 时立即 deleteIfExists(created) 并重抛，避免等待 close 残留。
- 新增 blank-directory 校验断言；当时全量 194 tests 通过。
- cleanupFailures/cleanupComplete 与可重试 close：Windows 外部 handle 阻塞删除时 close() 不抛、cleanupFailures>0、cleanupComplete()==false；释放 handle 后再次 close() 删除文件/目录并 cleanupComplete()==true。新增对应用例（1 test → 195）。
- 尚未处理：锁内磁盘 IO 优化、server-wide spill 配额、Windows 删除失败/权限异常测试（close 目前 best-effort，无 cleanupFailures 指标）。
