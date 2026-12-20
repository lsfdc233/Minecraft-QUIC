# Phase 4 — Reliability、Security 与 Compatibility（进行中）

- 2026-12-21 06:45+：用户批准继续，按总路线 Phase 4 重新开工；Phase 3.7 全部已合并在 main `e877ee1`。

## 4.2 协议安全 / 4.3 错误分类 — failure kind（已实现一部分）

- 新增 `top.lsfstudio.quic.transport.TransportFailureKind`（NETWORK_UNAVAILABLE, QUIC_TIMEOUT, NO_QUIC_LISTENER, TLS_HANDSHAKE_FAILED, CERTIFICATE_INVALID, PIN_MISMATCH, ALPN_MISMATCH, PROTOCOL_INCOMPATIBLE, REMOTE_CLOSED, UNKNOWN），`QuicTransportException.failureKind()` 机器可读。
- `QuicSecurityException`：PIN_MISMATCH/PIN_SCOPE_MISMATCH → PIN_MISMATCH，其余安全原因 → CERTIFICATE_INVALID；Category 仍 SECURITY，`fallbackAllowed()==false` 不变。
- `QuicClientTransport.connectMultiStream` StreamInit timeout → QUIC_TIMEOUT；non-security handshake failures classified by message: timeout → QUIC_TIMEOUT, ALPN text → ALPN_MISMATCH, connection refused → NO_QUIC_LISTENER, etc.
- 实测注意：agent15 对服务端 ALPN rejection 只暴露为 handshake timeout，无 ALPN 文本 → 该现有测试实际 kind=QUIC_TIMEOUT（不是 ALPN_MISMATCH）。已用注释标注，不伪称 ALPN 可区分。
- 现有 transport 集成测试新增 kind 断言（pin/scope→PIN_MISMATCH、silent timeout→QUIC_TIMEOUT、ALPN→实际 QUIC_TIMEOUT）；全量 175 tests 仍全过（测试方法数未变）。
- 尚未完成：更多准确分类（真实 no-listener/alpn/protocol mismatch）、malformed/恶意 Frame fuzz、故障注入矩阵。

## 6.3 非阻塞发送/H1 调研（未实现）

- 查 Kwik 0.12.5 源码：`StreamOutputStream` 只暴露阻塞 `OutputStream.write`，`flush()` 是 no-op；内部 `SendBuffer` 固定约 50KiB，写满时 `notFull.await()` 阻塞；`SendBuffer.getAvailableBytes()/getMaxSize()` 是 public 但 `StreamOutputStreamImpl.sendBuffer` 为 private，需反射才能读；无公开 nonblocking write API。
- 当前 H1 的根因是单 loopback source reader 在总高水位时停读所有流；仅加 SendBuffer 可用量探测不能解除此耦合。可行大方向：per-stream source/queue 或 outbound adapter 直接分流到每流有界 staging + 事件驱动 flush；不能引入无界队列。
- 待继续：在保持有界的情况下设计/实现（需评估 loopback 框架与 outbound handler 改造、测试）。
- 25565 当前 PID21700 正常；本轮只编译/单测，无实机客户端启动。
## 4.5 恶意 Frame 输入 fuzz（已做）

- 新增 `FrameDecoderHostileInputTest`：5000 个随机/带 magic+version 前缀的 hostile byte buffer，只用 `FrameFormatException` 拒绝、不泄漏 unchecked 异常；验证合法编码的每一个截断长度均被拒绝；合法帧仍可解码。通过。
- 范围：FrameDecoder 单测级 fuzz，无真实 UDP/服务端进程；后续可补更多真实 socket / 超大声明长度 / 并发连接故障注入。
- 测试计数：175→177（该测试类 2 个 @Test：随机/ hostile 5000 输入、合法帧全截断）。
## H1/非阻塞第一阶段设计（2026-12-21 06:56，subagent phase4-architect）

- 详细设计：docs/research/phase4-nonblocking-design.md。推荐 P1：relay 内有界 per-stream spill valve（高水位时把该流已编码帧追加到有界临时文件，refill FIFO 回填；默认关闭，配置启用；配额满退回现有暂停）。另指出 upload offer 后才判高水位的相邻缺陷：在 [limit−wire, highwater) 时合法最大帧会被 REJECTED_STREAM_LIMIT fail 会话，P1 应先判后放并改写 hard-limit 测试。现实边界：Minecraft Connection.send 不检查 isWritable/Netty outbound 可无界，relay 有界只承诺自有内存+磁盘；30s writer-stall watchdog 需改连接级无进展超时；QUIC 连接级 MAX_DATA/共享拥塞与单 inbound localSocket 锁不在 P1 修复范围。P1 尚未实现。

