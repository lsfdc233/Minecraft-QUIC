# Phase 4 — Reliability、Security 与 Compatibility（进行中）

- 2026-12-21 06:45+：用户批准继续，按总路线 Phase 4 重新开工；Phase 3.7 全部已合并在 main `e877ee1`。

## 4.2 协议安全 / 4.3 错误分类 — failure kind（已实现一部分）

- 新增 `top.lsfstudio.quic.transport.TransportFailureKind`（NETWORK_UNAVAILABLE, QUIC_TIMEOUT, NO_QUIC_LISTENER, TLS_HANDSHAKE_FAILED, CERTIFICATE_INVALID, PIN_MISMATCH, ALPN_MISMATCH, PROTOCOL_INCOMPATIBLE, REMOTE_CLOSED, UNKNOWN），`QuicTransportException.failureKind()` 机器可读。
- `QuicSecurityException`：PIN_MISMATCH/PIN_SCOPE_MISMATCH → PIN_MISMATCH，其余安全原因 → CERTIFICATE_INVALID；Category 仍 SECURITY，`fallbackAllowed()==false` 不变。
- `QuicClientTransport.connectMultiStream` StreamInit timeout → QUIC_TIMEOUT；non-security handshake failures classified by message: timeout → QUIC_TIMEOUT, ALPN text → ALPN_MISMATCH, connection refused → NO_QUIC_LISTENER, etc.
- 实测注意：agent15 对服务端 ALPN rejection 只暴露为 handshake timeout，无 ALPN 文本 → 该现有测试实际 kind=QUIC_TIMEOUT（不是 ALPN_MISMATCH）。已用注释标注，不伪称 ALPN 可区分。
- 现有 transport 集成测试新增 kind 断言（pin/scope→PIN_MISMATCH、silent timeout→QUIC_TIMEOUT、ALPN→实际 QUIC_TIMEOUT）；全量 175 tests 仍全过（测试方法数未变）。
- 尚未完成：更多准确分类（真实 no-listener/alpn/protocol mismatch）、malformed/恶意 Frame fuzz、故障注入矩阵。

## 6.3 非阻塞发送/H1（调研 → P1 已实现，默认关闭）

- 查 Kwik 0.12.5 源码：`StreamOutputStream` 只暴露阻塞 `OutputStream.write`，`flush()` 是 no-op；内部 `SendBuffer` 固定约 50KiB，写满时 `notFull.await()` 阻塞；`SendBuffer.getAvailableBytes()/getMaxSize()` 是 public 但 `StreamOutputStreamImpl.sendBuffer` 为 private，需反射才能读；无公开 nonblocking write API。
- 当前 H1 的根因是单 loopback source reader 在总高水位时停读所有流；仅加 SendBuffer 可用量探测不能解除此耦合。可行大方向：per-stream source/queue 或 outbound adapter 直接分流到每流有界 staging + 事件驱动 flush；不能引入无界队列。
- 待继续：在保持有界的情况下设计/实现（需评估 loopback 框架与 outbound handler 改造、测试）。
- 25565 当前 PID21700 正常；本轮只编译/单测，无实机客户端启动。
## 4.5 恶意 Frame 输入 fuzz（已做）

- 新增 `FrameDecoderHostileInputTest`：5000 个随机/带 magic+version 前缀的 hostile byte buffer，只用 `FrameFormatException` 拒绝、不泄漏 unchecked 异常；验证合法编码的每一个截断长度均被拒绝；合法帧仍可解码。通过。
- 范围：FrameDecoder 单测级 fuzz，无真实 UDP/服务端进程；后续可补更多真实 socket / 超大声明长度 / 并发连接故障注入。
- 测试计数：175→177（该测试类 2 个 @Test：随机/ hostile 5000 输入、合法帧全截断）。
## H1/非阻塞第一阶段设计（2026-12-21 06:56，subagent phase4-architect）

- 详细设计：docs/research/phase4-nonblocking-design.md。推荐 P1：relay 内有界 per-stream spill valve（高水位时把该流已编码帧追加到有界临时文件，refill FIFO 回填；默认关闭，配置启用；配额满退回现有暂停）。另指出 upload offer 后才判高水位的相邻缺陷：在 [limit−wire, highwater) 时合法最大帧会被 REJECTED_STREAM_LIMIT fail 会话，P1 应先判后放并改写 hard-limit 测试。现实边界：Minecraft Connection.send 不检查 isWritable/Netty outbound 可无界，relay 有界只承诺自有内存+磁盘；30s writer-stall watchdog 需改连接级无进展超时；QUIC 连接级 MAX_DATA/共享拥塞与单 inbound localSocket 锁不在 P1 修复范围。P1 实现见下节（已实现，默认关闭）。

### P1 实现（2026-12-21，shared task task-19，branch feature/phase4-spill-valve）

- 新增 `LsfSpillPolicy`（默认 `disabled()`；enabled 校验 perStream/total）与 `LsfStreamSpill`（每 session 临时目录、5 lane 懒惰文件、`[int wireLen][wire bytes][long enqueueNanos]` FIFO、每流/总配额、`close()` 删除文件与目录；IO/截断 fail-closed）。纯 Java 单测 `LsfStreamSpillTest` 4 个（FIFO/配额/close 清理/截断 fail/校验）。
- `LsfQueueManager.offerEncoded(frame, wire, enqueueNanos)`：供 relay 复用已编码 wire 并保留原入队时间；`offer(Frame)` 语义/限制不变。
- `MultiStreamRelay`：upload 改**先判后放**（`memoryAdmissible`，不再 offer 后判高水位）；内存高水位/硬限放不下时启用 spill → `tryAppend`（sticky per-stream FIFO：有未回填 spill 时同流新帧只能进 spill）；新 `spill-refill` 线程按 FIFO 回填内存队列；`hasPendingOutbound` 计入 spill（scheduler/writer/watchdog/本地 EOF 的 FIN 全部等 spill 清空）；`finally` 关闭 spill；新 overload 接 `LsfSpillPolicy`。
- `QuicConfig` common 新 `[multi_stream_spill]`：`enabled=false`、`directory="lsf_quic/spool"`、`per_stream_bytes=8388608`、`total_bytes=16777216`；client/server 的 `MultiStreamRelay.pump` 调用传 `QuicConfig.multiStreamSpillPolicy()`。**默认关闭**。
- watchdog：**spill 开启时** writer-stall 改为连接级“outbound 无进展”超时（任一 writer 完成一帧刷新进度；所有流无进展且仍有 pending 才 fail）；默认关闭时保持原 per-writer 30s 语义。新增两个 spill-mode watchdog 测试。
- 准入前检查修复了设计稿 §0-4 的相邻缺陷：合法大帧在队列处于 [limit−wire, highwater) 时不再被 `REJECTED_STREAM_LIMIT` 关会话，而是等待/溢写；原 `queueHardLimitRejectionFailsSessionAndInvokesRemoteAbort` 改写为 `validLargeFrameNearWatermarkWaitsForDrainInsteadOfRejectingSession`（有意的行为修正；QueueManager 直接 rejection 语义保留）。
- 测试：`LsfStreamSpillTest`、`MultiStreamRelayTest`（新增/改写：T1 spill 开启 BULK 阻塞下 REALTIME 通过；T2 sticky/refill 反复跨边界 FIFO 恰好一次；T3 spill 配额满回退暂停不丢；T4 先判后放；T5 本地 EOF spill drain 后 FIN；T6 运行期 spill append IO 失败 fail-closed 清理；W1 spill 模式 watchdog 容忍单流阻塞/全无进展仍 fail）全部通过；全量 **188 个 JUnit 测试**（35 个测试类）通过；未运行高负载/多玩家/长时/实机（未做性能验收）。
- 未完成/边界：未做 server-wide 全局 spill 配额（当前仅 per-session 每流/总配额）；spill 文件为明文临时数据，依赖用户私有目录与 close 清理（崩溃残留不恢复）；spill 配额满仍退回暂停 upload（不丢、不 fail）；真实磁盘满/IO 异常只以目录删除后的 append IOException 确定性覆盖；未做 SendBuffer probe/per-stream source/outbound direct；上游 Netty 无界、QUIC MAX_DATA/入站锁残余耦合与默认关闭时 H1 原样不变，均未宣称解决。


## P1 spill-valve 独立复审与 High 修复（2026-12-21 07:2x）

- 复审报告 docs/research/phase4-spill-review.md（reviewer：默认 off 路径无 Blocker/High、可保留 main；但 spill 启用前有 2 High，已复现并修复）。
- **H1 High**：spill 文件只追加、poll 不截断，quota 只限 pending → 反复 spill/refill 磁盘无界。修复：Lane pendingFrames==0 时 setLength(0)+readOffset/writeOffset=0；新增 2000 次 churn 文件长度≤recordSize 回归测试。
- **H2 High**：spill 模式 lastOutboundProgressNanos 只在初始化和 writer 完成时更新；空闲>timeout 后首个正常帧会被误杀。修复：watchdog 用 wasPendingOutbound 检测 none→pending 时重置 baseline；新增 idle 700ms（timeout300ms）后发送正常帧应存活的回归测试。
- 修复后 clean build 成功，**190 tests / 35 suites / 0 failures**；JAR 9,758,102 bytes SHA-256 6E289F0B46A3CDC6C80371D3D11A36D1C2B3D99235E8BDDB96D5C7973AFBE65D。
- 未做：真实 spill 高负载/多人/长时；spill 启用后由复审 Medium 列出的锁内磁盘 IO、无跨 session 配额、启动 per>total 校验等仍未处理。默认 off 的 H1 原样（先判后放修复除外）。


## Spill enabled 隔离 dev smoke（2026-12-21 07:16–07:18，通过配置接线验证）

- 用 main f930a5b JAR，在隔离 Youer offline 25570 与 dev client 的 common config 临时追加 [multi_stream_spill] enabled=true, directory=lsf_quic/spool, per_stream_bytes=8388608, total_bytes=16777216；quick-join → W ~0.8s + left click → pause-menu Disconnect。
- 双方日志均有 spill valve enabled: dir=... perStreamBytes=8388608, totalBytes=16777216；server/client relay clean：server inboundOrderedFrames=124/inboundDependencyFrames=4, client 680/4；双方 spill summary: appendedFrames=0, deliveredFrames=0, pendingBytes=0；退出 clean，无 relay error。
- 证据 docs/evidence/phase4-spill-enabled-smoke.log + .png。**仅验证配置/wiring 在启用态不回归；本会话没有实际 spill（appended=0），真实 spill/高负载/多玩家/长时仍未验证**。配置已恢复备份，25570 已停，25565 PID21700 仍监听。

## Phase 4A spill 真实验收（2026-12-21，task-21，feature/phase4a-spill-acceptance，未提交）

- 自动 harness（真实 MultiStreamRelay + 真实 loopback TCP socket 对 + 真实 Frame v2 wire bytes + permit 控制的 BULK 输出 + 独立 FIFO consumer）**首次真实触发** spill。三组：单 session 负载、8 session 并发、300 轮部分排空 churn。
- 结果全部 PASS：`appendedFrames>0`（732 / 1320 / 12242）、`deliveredFrames==appendedFrames`、最终 `pendingBytes=0`；BULK 阻塞时 REALTIME 到达；1500/2880/13000 BULK 帧逐帧 FIFO+payload 校验；真实文件扫描 ≤ per-stream/total quota；结束后 `sessionDirs=0, files=0`。
- 新增包内 `MultiStreamRelay.SpillMetrics` observer 重载 + `LsfStreamSpill.Stats`（不改默认行为）；并修复**部分排空 churn 下文件可超配额**：append 前按需 `compactLane` 回收已消费前缀，新增 `LsfStreamSpillTest.partialDrainChurn...` 单测；长时验收 `compactions=16, truncations=1, peakMaxFileBytes=1,047,676 ≤ 1,048,576`（累计 appended 12.9 MB）。
- 全量 **203 individual tests / 37 类 / 0 failures**（`gradlew.bat test`，48 s）；`Phase4ASpillAcceptanceTest` 3 tests **6.095 s**（<2 min）。
- 交付：`docs/testing-phase4-spill.md`、`docs/research/phase4-spill-performance.md`、`docs/evidence/spill-{load,multiplayer,long-running}-test.log`。
- **边界**：自动 harness 不是 Youer/Minecraft 实机，也不是真实 Kwik/UDP 验收；无 CPU/磁盘 I/O profiling；长时是 300 轮/~5.1 s 而非小时级 soak；无 server-wide spill 配额；默认 `enabled=false` 未改，未据此决定默认开启。

## 4B 补充：closed UDP port / no-listener 实测边界（2026-12-21 晚）

- 新增 `QuicTransportIntegrationTest.closedUdpPortTimesOutAndIsNotForcedIntoAFalselyPreciseNoListenerKind`：取一个绑定后立即关闭的 loopback UDP 端口，connect 1500ms 后抛 QuicUnavailableException；该次实测 failureKind=QUIC_TIMEOUT。Windows/agent15 的异常文本/时机不稳定；测试接受 QUIC_TIMEOUT / NO_QUIC_LISTENER / NETWORK_UNAVAILABLE 宽类，并断言 fallbackAllowed + !security。
- 复跑 ALPN mismatch 测试发现 kind 也会在 QUIC_TIMEOUT 与 NO_QUIC_LISTENER 间变化（同为 ConnectException 文本/超时竞态；从无 ALPN 文本）。测试接受这两个宽类，不强行映射到 ALPN_MISMATCH。
- 意味着 `NO_QUIC_LISTENER` 目前仅在能观测到 ConnectionRefused/ConnectException 文本时使用；closed-port 场景暂不能独立精准识别。
- 全量 196 tests / 36 suites。

## 4B 补充：failure-kind 纯分类单测（2 test，196→198）

- 新增 `TransportFailureKindTest`：验证 security reason 映射（PIN_MISMATCH/PIN_SCOPE_MISMATCH→PIN_MISMATCH，HOSTNAME_MISMATCH→CERTIFICATE_INVALID，Security 不可回退）；`QuicUnavailableException(kind,...)` 保留 kind；`QuicClientTransport.classifyUnavailableKind(IOException)` 的确定性分支：ALPN 文本→ALPN_MISMATCH、SocketTimeout/消息 timed out→QUIC_TIMEOUT、ConnectException("Connection refused")→NO_QUIC_LISTENER、peer closed→REMOTE_CLOSED、handshake failed→TLS_HANDSHAKE_FAILED、未知消息→NETWORK_UNAVAILABLE。
- 这些是纯消息/异常类型层单测，不代表底层能可靠区分 no-listener/ALPN/protocol mismatch（实测边界见上一节）。

## 4C 扩展：单字节变异矩阵（2026-12-21 晚）

- `FrameDecoderHostileInputTest.everySingleByteMutationOfAValidFrameIsRejectedOrDecodesSafely`：对合法 Frame 的每个字节 offset 的每个非原值（256 值）逐一替换，全部只允许成功解码为合法 sequence 或 FrameFormatException，不泄漏 unchecked 异常；覆盖 header/flags/stream/priority/sequence/dependency/packetId/length/payload 的确定性变异矩阵。
- 全量 199 tests / 36 suites。现有 FrameCodecTest 已覆盖 unknown type/stream/flags/非法 sequence/oversize 等确定性用例。真实 QUIC Stream Reset、并发出恶意连接/资源耗尽尚未做。

## 4C 补充：真实 QUIC 并发恶意流 + Stream Reset（2026-12-21 晚，200 tests）

- 新增 `QuicTransportIntegrationTest.concurrentMalformedStreamsAndResetsDoNotKillServerAndValidConnectionStillWorks`：真实 loopback UDP Kwik server，8 个并发 client session；每个 client 发送全零畸形 fixed header 并 flush、等待服务端 handler 接收后 `resetStream(42L)`；服务端 frame handler 必须观测到 8 个 format/read failure；随后同一 server 上新建正常 QUIC connection 发送合法 Frame 并收到回显（sequence/payload 校验）。证明恶意流/reset 不破坏 server、正常连接仍可用。
- 经验：reset 若在服务端 accept/read 之前抢到，Kwik 可直接丢弃而不调 handler，所以测试在 flush 后留 200ms 让服务端读畸形头后再 reset（首次 observed=0 即此竞态）。
- 仍待 4C：大量未完成 Frame/持续部分 Frame 超时、并发短连接/资源耗尽指标、真实服务器进程级崩溃验证等。

## 4C 补充：部分 Frame 输入的有界缓冲（201 tests）

- 新增 `FrameDecoderHostileInputTest.partialFeedsOfAMaxLegalFrameNeverExceedConfiguredBufferingBound`：在 custom ProtocolLimits(1024,900) 下，把一个编码后 ≤ maxFrameSize 的合法最大帧逐字节喂给 FrameDecoder；每次 feed 后 `bufferedBytes() ≤ maxFrameSize`，全部喂完后恰好返回 1 个 Frame、sequence/payload 对、buffer清空。配合既有“声明超限立即拒绝”用例覆盖部分 Frame 输入的缓冲上界。
- 全量 201 tests / 37 suites。

## 4D 开始：活跃 client session 期间服务端强关（202 tests）

- `QuicTransportIntegrationTest.serverForcedCloseWhileSessionActiveClosesClientSessionWithoutHang`：真实 UDP server + active client session，先交换数据确认 session 活跃；直接 `server.close()`（关闭 transport 和 executor），确认 server transport closed，client `session.isOpen()` 在 5s 内变为 false，无 hang。
- 范围：仅验证 forced server close 的客户端关闭路径；4D 其余场景（UDP 中断/恢复、网络切换、部分 FIN/reset 后会话清理、Minecraft 会话不自动恢复、线程/Spill/Dependency 泄漏计量）仍待。

## 4D 补充：16 次正常短会话 open/exchange/close 循环（203 tests）

- `QuicTransportIntegrationTest.repeatedNormalSessionOpenCloseCyclesRemainUsable`：同一真实 UDP server 上顺序 16 次 connect→echo exchange→close；随后第 17 个连接仍能正常 echo。验证正常短连接循环后 server 仍可用，不出现凭据/端口/会话额度枯竭。
