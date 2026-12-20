# Phase 4 P1 spill-valve 聚焦只读复审 — main `aa9069a`（task-20）

- 对象：`main` HEAD **`aa9069a`**（`feat(relay): add opt-in bounded per-stream spill valve for H1 upload coupling`，2026-12-21 07:09:02）。仅只读：逐行读 `git show aa9069a`（12 files，+1318/−100）与当前文件；未改源码。
- 现有证据：`build/test-results/test` **35 XML / 188 tests / 0 failures / 0 errors / 0 skipped**（07:08 clean build）；`git grep -c @Test HEAD` 静态计数 **188**（与 README 188/35 一致）。未亲自重跑全量；另编译并运行两个 probe（`%TEMP%\phase4-probe\`，对 HEAD 的 build/classes）见下。

## 结论

**可保留 main（默认 off；默认路径未发现 Blocker/High，188 tests 通过）。但 spill valve 本体有 2 个已复现的 High，启用（`multi_stream_spill.enabled=true`）前必须修；在修好前不能把它宣传为“有界可用/默认开启”。**

- **H1（High）— spill 文件只追加、从不回收，累计磁盘占用无界（quota 只管 pending，不管文件长度）**
- **H2（High）— spill 模式 no-progress watchdog 的空闲基线陈旧：空闲超过 timeout 后第一帧到来会让会话立刻误判 fail**
- 若 lead 的“保留 main”标准是“spill 可按文档启用并保证有界/可靠”，则当前**不能**；若标准是“默认 off、不影响既有 main 行为，opt-in 实验代码保留、修复前不启用”，则**可保留**。

## High #1 — spill 文件累计增长不受配额约束（已实测）

代码：`src/main/java/top/lsfstudio/quic/backpressure/LsfStreamSpill.java`。`tryAppend` 只在 `writeOffset` 处追加（`:142-172`），`poll` 只推进 `readOffset` 并减少 `pendingBytes`（`:206-238`）；**没有任何 truncate/压缩/复用的代码**。quota 检查用 `lane.pendingBytes` / `totalPendingBytes`（`:152-156`），所以：pending ≤ quota，但 `lane.file.length() == writeOffset == appendedBytes` 随 session 生命周期**单调增长**。`close()` 才会删文件，长会话/长时间持续的 BULK 慢流（反复 spill→refill 跨边界）会把明文临时数据无限写到磁盘，直到磁盘满，而文档/配置注释宣称 “bounded per-stream spill valve / bounded temporary spill file / quota”。

**实测（`SpillGrowthProbe.java`，per-stream quota=1024B、maxFrame=64、32B wire）**：2000 次 `tryAppend`+`poll` 后 `pendingBytes=0`、`appendedBytes=88000`，session 目录内 `stream-bulk-*.spill` **size=88000**（约为 per-stream quota 的 86 倍，且可继续增长）。现有 relay 测试 `spillRefillPreservesPerStreamFifoAcrossRepeatedSpillBoundaries` 跨 3 次边界只查 FIFO/删除，不查文件长度，所以未覆盖。

**修复方向**：在 lane 无 pending 时把 `readOffset=writeOffset=0` 并 `file.setLength(0)`（同时按需 truncate 已消费前缀，如 `readOffset` 超过阈值时把未读尾部搬到文件头）；或改用有界 ring/分段文件回收。配额应约束**整个文件/最大磁盘占用**，并加“>quota 字节的长期 churn 测试”（append/poll 循环后 `Files.size(file) <= quota`）。

## High #2 — spill 模式 watchdog 的 `lastOutboundProgressNanos` 在空闲期不更新：空闲 ≥ timeout 后首帧立刻误杀会话（已实测）

代码：`src/main/java/top/lsfstudio/quic/bridge/MultiStreamRelay.java:201` 初始化 `lastOutboundProgressNanos = now`，**只有 writer 完成 write+flush 后**才在 `:398` 更新；spill 分支的 watchdog（`:599-623`）逻辑是：只要有 pendingOutbound，就 `now - lastOutboundProgressNanos >= writerStallNanos` → fail。若 session 一段较长时间没有 outbound（idle、pendingOutbound=false），baseline 仍是旧时间；下一帧到来使 `pendingOutbound=true` 时，`now-lastProgress` 已 ≥ timeout，watchdog 在 writer 还来不及完成首帧前就可能（按锁竞争通常确实）直接 fail。timeout 应只衡量“outbound 有工作且无进展”的连续时长，而不是“距上次完成帧的总时长”。

**实测（`IdleWatchdogProbe.java`，writerStallTimeout=300ms，spill enabled，正常 Piped 输出/正常 writer）**：pump 启动后空闲 700ms（无任何 outbound，无 pending），再发送 1 个合法 200B BULK 帧 → 300ms 后 `Future.isDone()==true`，最终 `pump returned true`（failed）。writer 从未被阻塞。默认 30s + 常规 keepalive 可能降低触发概率，但任何 ≥30s 的单向静默窗口（暂停/菜单/调试/登录慢/单向无流量）后的第一帧都会立刻误杀；W1 测试只覆盖“350ms 间隔持续有 REALTIME”，没覆盖空闲后再来流量。

**修复方向**：在 outbound 从“无 pending”变为“有 pending”时重置 baseline（例如 upload 成功 admission 且此前 `!hadPending` 时、或 writer/scheduler 首次入队时，在 `lock` 下 `lastOutboundProgressNanos.set(now)`）；或者记录 `pendingSinceNanos` 并用 `max(lastProgress, pendingSince)` 作为基线。加测试：短 timeout（如 300ms）→ idle 700ms → 发送正常帧 → 会话不断。

## 其余重点核对（未发现 Blocker/High）

### FIFO / sticky spill / refill（逻辑成立）
- 所有 spill 与 memory-queue 的决策都在 relay `lock` 内：upload（`:238-278`）、refill（`:427-488`）、scheduler 的 poll（`:319-355`）都持有同一 `lock`。refill 只有在 `memoryAdmissible` 时把 spill 头（`peekNextWireLength` → `poll`）追加到 `queues` 尾；`poll` 之后、`offerEncoded` 之前仍在同一 `synchronized(lock)` 内，不存在 upload 插队的窗口。
- sticky：upload 对某流只要 `spill.hasPending(type)` 为真，就只 `tryAppend` 到该流 spill 尾，绝不直接入内存（`:244-251`）；refill 只把 spill 记录按 FIFO 追加到内存尾。因此“内存队列是前缀、spill 是后缀”，顺序为严格 FIFO。refill 在 `poll` 后立刻 `offerEncoded`（原始 wire bytes、原始 enqueueNanos）并检查 `frameType/streamType`；不会重复/丢失。
- `hasPendingOutbound(queues, mailboxes, spill)`（`:746`）计入 spill：upload 本地 EOF 等 drain（`:288`）、scheduler 退出（`:321`）、writer 退出、stall watchdog、refill 退出全部使用同一判定；都持有 `lock`。本地 EOF 时不会提前 FIN；refill 只在 `localInputDone && !pending` 时退出。
- 关闭/清理：`LsfStreamSpill.close()`（`:270`）幂等，先关 lane 文件再删文件与 session 目录；`pump` 的 finally（`:731` 附近）在正常/异常退出都调用；`LsfStreamSpillTest` 两个用例与 relay 多个 spill 测试核对目录清空、截断头部 fail-closed。IO 失败路径 `spillAppendIoFailure...` 覆盖。
- 锁：spill 的 monitor 是 relay `lock` 内的叶子锁，没有反向获取；`inboundWriteLock`/ordering 不受影响。无死锁环（唯一性能注意：upload/refill 在持有 relay `lock` 时做磁盘 I/O，慢盘会短暂挡住 scheduler/writer——Medium，不是正确性问题）。

### 默认 off 行为
- `QuicConfig.multiStreamSpillPolicy()` 在 `enabled=false` 返回 `LsfSpillPolicy.disabled()`；`pump` 不 open、不创建 session 目录、不启动 refill 线程；thread count 与之前一致（14；spill 时 +1，`:173-175`）；所有 spill 分支由 `spill != null` 守卫；watchdog 默认走原 per-writer 分支（`:625-648`）。配置在 common spec（`QuicConfig.java:131-144`），client/server wiring 都传 `QuicConfig.multiStreamSpillPolicy()`（`QuicClientBridge.java:325-330`, `QuicServerService.java:555-560`）。
- 默认 off 的唯一行为变化是 **先判后放**：旧 `queues.offer` 后判水位改为 `memoryAdmissible` 先判 + `offerEncoded`（`:255-261`）；因为 relay 把队列硬限钳到 `max(maxStreamQueuedBytes, maxFrameSize)`（`:180-181`），合法帧在空队列时总能被接纳，**旧 relay 层的 hard-limit `REJECTED_*`→fail 路径基本不再可达**，原先的 `queueHardLimitRejectionFailsSessionAndInvokesRemoteAbort` 测试已被改写为 `validLargeFrameNearWatermarkWaitsForDrainInsteadOfRejectingSession`（408-650），断言合法大帧等待而不是 fail。这是合理的行为修正（旧行为会在 [limit−wire, highwater) 误杀合法帧）；`LsfQueueManager.offer` 的直调 rejection 语义未变，单测仍在。默认 off 下 `memoryAdmissible` 不会放行任何 `offerEncoded` 会拒绝的帧（相同硬限计算+同一 lock），不会出现“判可放但 offer 拒绝”的多线程窗口。未发现默认路径回归；现有 `highWatermarkPauses...`、`stalledWriter...` 等 188 测试通过。
- 可能注意：`memoryAdmissible` 对 `streamBytes==0` 允许单帧超过该流 watermark（但受硬限/total 限）；这与旧“空流单帧进度”一致。

### 其余不足（Medium/Low）
- Medium：upload 在 `synchronized(lock)` 内做 `tryAppend` 同步 RandomAccessFile 写（无 buffer，3 次 write/record），refill 在锁内做 `peek/poll` 读+decode；慢盘会阻塞 scheduler/writer 的 lock 获取，最坏把磁盘延迟放大到整个 relay。建议锁外编码/写或缓冲，并测下 IO 延迟。
- Medium：spill 是明文游戏流量，默认 `config/lsf_quic/spool` 下的 session 目录；无跨 session/server-wide 配额（一个 server 多连接可叠加 16MiB×N + 累计增长），崩溃残留不清理（docs 已承认）；文件权限依赖临时目录默认。
- Low：`LsfStreamSpill.tryAppend` 在 `Files.createTempFile` 成功后若 `new RandomAccessFile` 抛错，`lane.path` 已指向新文件而 `lane.file==null`；之后若同一 lane 再尝试会覆盖 `lane.path`，旧空文件可能留在 session 目录导致 `close()` 的 `deleteIfExists(sessionDirectory)` 失败而残留（relay 中 IOException 即 fail 所以触发面小）。可改成失败即删。
- Low：`QuicConfig` 只分别校验 `per_stream_bytes`/`total_bytes` 范围，未校验 `per<=total`；用户配错时 `LsfSpillPolicy.enabled` 在 relay 启动时抛 IllegalArgumentException → 每个 session 直接失败，无启动期告警。`directory` 为空串会解析成 config 根目录。
- Low：`LsfStreamSpill` 不做 fsync（临时数据可接受）；`LsfQueueManager.offerEncoded` 是 public 且不校验 encoded 与 frame 一致（仅 relay 使用，低风险）。
- 测试覆盖：新增 4 个 LsfStreamSpill 单测 + relay 的 spill 启用/REALTIME 不阻塞、反复跨边界 FIFO/无重复、配额满回退暂停、先判后放等待、本地 EOF spill drain、append IO 失败 fail-closed 清理、spill watchdog 容忍单流阻塞与全无进展 fail 均合理；**缺少**：(a) 长时间 spill churn 的文件大小/累计磁盘上限测试（H1）；(b) idle>timeout 后首帧不误杀的测试（H2）；(c) spill enabled 下默认 30s/自定义 timeout 与真实 keepalive 空窗；(d) 多流并发 spill 压力/性能；(e) Windows 文件删除失败/权限。另 `spillRefillPreservesPerStreamFifoAcrossRepeatedSpillBoundaries` 实际是 3 次边界 75 帧，未检查文件累计大小。

## 合并/保留判断

**可保留 main（不要求 revert）**：默认 `enabled=false`，默认路径行为除先判后放修正外不变，188 tests 通过，没有 default-on 影响。**但两个 High（H1 累计磁盘无界、H2 空闲后 watchdog 误杀）必须在任何启用/宣传之前修复**；修好前文档应把 §2.3b/§6.3 的 “bounded spill file/quota” 表述改为“pending 有界、文件累计未回收（已知缺陷）”，并明确 spill 仍属未验收实验。若团队采用“已合并的功能需可安全启用”作为保留标准，则应在修好 H1/H2 前回退/关闭该 config 入口。

---

探针（`%TEMP%\phase4-probe\`，对 HEAD build/classes 编译）：`SpillGrowthProbe.java` 输出：`quota=1024 appendedRecords=2000 appendedBytes=88000 pendingBytes=0 onDiskFileBytes=88000`；`IdleWatchdogProbe.java` 输出：`after idle: result done=false` → `after first frame following 700ms idle (timeout=300ms): result done=true value=true` → `final pump result=true`，spill 目录清空。
