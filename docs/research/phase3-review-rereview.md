# Phase 3 收尾修复聚焦复审 — `c87a8be`（task-16）

- 复审对象：`f381624` → **`c87a8be`**（`fix(review): correct ordering delivery watermark and harden relay/teardown; add residual tests`，2026-12-21 00:36:15 +0800；18 files，+1433/−69）。基线 `main` 仍为 `c6e0eae`。
- 范围：B1（ordering 权威水位 / wrap / cancel）、H4（`close()` 门控）、M12（download local-EOF 写失败收窄）、H1/H2/M5/M6/M10 文档、H3 新 relay 测试、M7/M8/M9/M11 小修、`QuicServerService.effectiveMultiStreamConfig` 提取 + 17 个 phase2d residual tests。只读（未改源码；只写本报告）。

## 实测

| 项 | 结果 |
|---|---|
| 当前 `build/test-results/test`（工作树 clean，`c87a8be`） | **31 个 XML，161 tests，0 failures / 0 errors / 0 skipped**；`git grep -c @Test HEAD` 静态计数也是 **161** |
| 独立复核历史 ordering / relay 测试 | 从 `c87a8be` 源重新编译 Phase 3 五包（scheduler/backpressure/ordering/coalescing/bridge）与 `MultiStreamRelay`，JUnit Platform Launcher 运行：**53/53 通过**（7+9+21+10+6） |
| 独立复核生命周期 | 编译 `c87a8be` 的 `LsfConnectionContext` + `LsfFrameInboundHandler` 与 `LsfFrameInboundLifecycleTest`，JUnit Launcher：**2/2 通过** |
| 原 B1 探针重跑（`c87a8be` 编译产物） | Probe 1（eviction A）：`submit X` 返回 `[X, B, A]`，`pendingFrames=0, depPending=0`，`checkTimeouts` 不抛；Probe 2（eviction B）：`submit T` 返回 `[T, R, E, A]`，`pendingFrames=0`；两个原缺陷均不再复现 |
| 额外探针 `WrapBoundaryProbe`（新写，`%TEMP%\phase3-probe\`） | `deliveredCounts == 0xFFFFFFFF`（恰好回绕、`expectedInbound=1`）时，依赖新周期 `CONTROL#2` 的 `REALTIME#1` 仍被直接交付；`deliveredCounts == 0x100000000` 时正确抛 `OrderingException`。见「残余非阻断」第 1 条 |
| 未由我重跑 | 全量 161（以现有 31 XML + 静态计数为证）；17 个 server residual 测试与 `QuicConnectionNegotiatorTest`（Kwik 传输）仅做静态审阅，XML 显示通过 |

## 结论

**可合并 main。剩余 Blocker：无。剩余 High：无。**

- **B1 已解除**：`LsfPacketOrderingManager` 以每流 `deliveredCounts` 作为“目标已交付”的权威判定（不再依赖 tracker 的有界 delivered history），原两处逐出卡死/误超时经原探针 + 4 个新回归测试确认修复；外部 `cancel` 后能重新登记；wrap 后依赖 fail-closed（有一个理论边界 off-by-one，见残余非阻断）。
- **H4 已解除**：`LsfConnectionContext.close()` 现在 `state.set(CLOSED)` 后用 `closeActionRan.compareAndSet(false, true)` 单独门控 `closeAction`，不再以 `previous != CLOSED` 为条件；因此 `onChannelInactive()` 之后 `context.close()` / 2C `remoteAbort` 仍会真正关闭 QUIC session 并解除 `StreamRelay` 的阻塞等待，且幂等。新 `LsfFrameInboundLifecycleTest` 经真实 `LsfFrameInboundHandler.channelInactive`（EmbeddedChannel）验证了 defer + 之后 close 才触发 transport close / 非 relay 立即 close；`QuicConnectionNegotiatorTest` 新增用例验证 inactive 后 `context.close()` 关闭真实 session。
- **M12 已解除**：`MultiStreamRelay` 只把 `synchronized(localOut){ write; flush; }` 的 `IOException` 在 `localEof && !failed` 时降级为 debug 并 `return`；协议/帧类型/重编码等错误与未 localEof 的写错误仍走 `catch(Throwable)` → WARN + `fail.run()`（`MultiStreamRelay.java:354-374`）。
- **H1 文档边界已改（未改代码，按已知限制接受）**：`docs/protocol/scheduling-and-ordering.md` §2.3/§3/§6、`docs/testing-phase3.md` 与 README 已明确“非 HOL 仅限有界缓冲；默认≈3MiB/流、12MiB/总后 upload 停读全部流；writer 无超时”，`:105` 验收目标已改为“部分未达成/未验收”。**H2** 以“sender dependency 未接线 / 跨流依赖未验收”表述保留（README + protocol §6）；**M5/M6/M10** 更正（过期措辞、deliveredCount 权威判定改述、23:55:51 服务端重启）。**M7/M8/M9/M11** 已修：`LsfSequenceTracker` 两个读访问器 synchronized、`highWatermarkBytes` 最少 1、relay 队列下限取 `max(限制, maxFrameSize)`、`LsfFrameRef` 改用 `wireId()/fromWireId`。
- 新增 1 个 relay 测试覆盖了 mailbox 满（6 个 BULK 帧迫使 4 帧 mailbox 满并 flow-block 后再发 REALTIME）与高水位暂停/恢复（小 limits，900B 水位，REALTIME 先被挡住、BULK 解除后到达）；17 个 server residual 测试加入 server/permit/accept-failure/buffer 配置/64 轮泄漏覆盖。

## B1 / H4 关键代码与验证

### B1 — `LsfPacketOrderingManager`（`LsfPacketOrderingManager.java:56-63, 128-135, 142-147, 163-181, 194-232`）
- 新字段 `deliveredCounts`（每流连续交付计数，构造函数 0、`reset()` 清 0、`drain()` 在 `queue.pollFirst` 后 `deliveredCounts += 1` 再 `dependencies.satisfy`）；`isDependencySatisfied(dep)`：`dep==0`→true；目标流 `delivered > MAX_SEQUENCE` → 抛 `OrderingException`（wrap 后 fail-closed）；否则 `delivered >= target.sequence()`。
- 外部 cancel 处理：`head.registered` 为 true 但 `dependencies.isWaiting(head.frame)` 为 false 时，把 `head.registered=false` 并重新 `await`（`:202-222`），不再永久 `break`；`await` 对仍在历史里的目标返回 READY 会继续交付。
- 回归测试（`LsfPacketOrderingManagerTest.java:156-246`）：`deliveredHistoryEvictionDoesNotStrandReleasedWaitersInOtherStreams`、`oldDeliveredTargetStillSatisfiesNonHeadWaiterAfterCacheEviction`、`externallyCancelledTrackerWaitIsReRegisteredInsteadOfStrandingTheHead`、`dependencyTargetsAfterUint32WrapFailClosedAsAmbiguous`（用反射把 deliveredCounts 设为 `(1L<<32)+3`）。前两个 + 原有两个 eviction probe 均由我独立复跑通过。
- 文档 `docs/protocol/scheduling-and-ordering.md:65` 已改为“tracker 的 history 是有界缓存；manager 另以 per-stream deliveredCount 为权威判定；不要仅依赖 tracker 的 isSatisfied/isDelivered”，M6 解除。
- 说明：`LsfDependencyTracker` 作为独立公开类仍是有界历史语义（其 `await` 对已逐出目标返回 WAITED）；文档已明确不要单独依赖它做旧目标判定，manager 的 `await` 只在权威水位判定为未交付时调用，因此不再影响 manager 正确性。

### H4 — `LsfConnectionContext.close()`（`LsfConnectionContext.java:226-232, 234-252`）
- `onChannelInactive()`：defer 的客户端 context 仅 `state.set(CLOSED)`；`close()` 现在：`state.set(CLOSED); if (closeActionRan.compareAndSet(false,true)) closeAction.run();`——inactive 后第一次 `close()`/`remoteAbort` 会执行 `session::close`，后续不再重复；`Negotiated.close()`/`NegotiatedMulti.close()` 的 `finally if(session.isOpen()) session.close()` 保留幂等兜底。
- 新增测试：`LsfFrameInboundLifecycleTest`（EmbeddedChannel 走 `LsfFrameInboundHandler.channelInactive`：defer 的 context inactive 后 `transportCloses==0`，显式 `context.close()` 后 `==1`，再次 close 仍 `==1`；非 defer context inactive 立即 `==1`）——我独立编译运行 **2/2 通过**；`QuicConnectionNegotiatorTest.explicitContextCloseAfterRelayChannelInactiveStillClosesSessionForRemoteAbort` 验证真实 Kwik session 在 inactive 后 `context.close()` 立即 `isOpen()==false`（XML 通过）。
- 我复核了幂等/调用顺序：`Negotiated.close()` 先 `context.close()`（CAS 一次）再按 `session.isOpen()` 兜底；2C `remoteAbort = context().close()` 与 2D `active.close(...)` 两条失败路径现在都能关 transport；服务端未 defer 的 context 行为不变。无新增 Blocker/High。

### 其它修复复核
- **M12**（`MultiStreamRelay.java:354-374`）：只有包住 `localOut.write/flush` 的 `IOException` 在 `localEof && !failed` 时被吞并 `return`；`FrameFormatException→IOException`、帧类型/streamType 校验异常、reader 异常等仍走外层 `catch(Throwable)`→WARN+fail。原“localEof 后协议错误也被吞”的高风险被消除。
- **H1 文档**：`docs/protocol/scheduling-and-ordering.md` §2.3 第 2/3 条与“边界”、§3 末尾、§6；`docs/testing-phase3.md:46` 一带；README Phase 3 段均写明 H1 阈值/无超时/非端到端非 HOL，`:105` 已不再是已验收语气。接受为已知限制（代码未改，符合上一轮“改实现或改文档”的二选一）。
- **M8**（`LsfBackpressureController.java:51-54`）：`Math.max(1L, floor(...))`。**M9**（`MultiStreamRelay.java:104-111`）：`streamQueueLimit = max(maxStreamQueuedBytes, maxFrameSize)`、`totalQueueLimit = max(maxConnectionQueuedBytes, streamQueueLimit)`。**M11**（`LsfFrameRef.java:28-56`）：`wireId()/fromWireId`（当前项值 0..4 与 ordinal 相同，wire 不变）。**M7**（`LsfSequenceTracker.java:24-37`）：`nextOutbound` 与 `expectedInbound` 均为 synchronized。
- **`QuicServerService.effectiveMultiStreamConfig`**（`QuicServerService.java:80-113`）：从 `start()` 原样提取，非 multi 原值返回、multi 时 stream 先 clamp 到 64MiB/5，connection 取 `max(8MiB, stream*5)`，日志与旧代码一致；纯重构，未见行为变化。17 个新 server residual tests（`QuicServerServiceMultiStreamTest` 7、`LsfServerStreamGroupAcceptFailureTest` 3、`QuicServerServiceBufferConfigTest` 7）覆盖 group/permit/accept 失败/配置边界/64 轮泄漏；静态审阅合理，XML 161 全过。

## 残余非阻断备注（不是 Blocker/High，建议合并后尽快跟进）

1. **wrap fail-closed 边界 off-by-one**（Low；`LsfPacketOrderingManager.java:173`）：`delivered > MAX_SEQUENCE` 才抛；但 `delivered == 0xFFFFFFFF`（刚交完上一周期最后一帧、`expectedInbound` 已为 1）时，新周期第一帧若带 dependency，`delivered >= target.sequence()` 恒真 → 把尚未交付的新周期目标误判为已交付（我的 `WrapBoundaryProbe`：`delivered=4294967295` 时 `REALTIME#1 dep CONTROL#2` 被直接交付；`4294967296` 时才抛）。建议改为 `delivered >= LsfFrameRef.MAX_SEQUENCE`（并补 `delivered == MAX` 的测试）；实际需单流 42.9 亿帧，当前 sender 也尚未写 dependency，故不阻断。
2. **README/docs 测试计数仍是旧的 136 / 27**：`README.md:54` 写 136/27，`docs/testing-phase3.md` 仍停在 135/136、27 类；HEAD 实际静态 `@Test` 161、`build/test-results` 31 个 XML / 161 tests，且新增了 4 个 ordering、1 个 relay、2 个 lifecycle、17 个 server 等测试；README 的新增测试清单也未计入这批（136 的分解已过时）。合并前/后请更新计数与清单（不是代码问题，但属文档不准确）。
3. **H3 残余**：新增 mailbox 满/高水位测试已覆盖最关键的 flow-block 与暂停/恢复；仍没有 relay 层“offer 硬限拒绝→pump 返回 true+abort+local close”与“WDRR 权重选择”的确定性测试；属于后续补充（原有 53 测试全过，无回归）。
4. **M1**：`LsfPacketCoalescer` 仍无容量上限（未接线）；接线前必须补。relay 仍无 writer/整体 liveness 超时（H1 文档已明示）；`LsfDependencyTracker` 直接调用语义与 manager 不同（文档已提示）。
5. 未由我复跑全量 161 或 17 个 server 测试（仅静态审阅 + XML 证据）；独立复跑的是 Phase 3 五包 53/53、lifecycle 2/2、原 B1 probe 1/2 与 wrap 边界 probe。

## 合并判断

**B1、H4 均已解除；M12 已解除；无剩余 Blocker/High → 可以合并 main。** 建议合并说明中保留“Phase 3 为 experimental、opt-in（`multi_stream` 默认 false）；ordering/coalescing 未接线、sender dependency 仍为 0、H1 非 HOL 仅限有界缓冲且 writer 无超时、无实机高负载/多玩家/交互路径验收”的边界声明，并顺手更新 README/testing 的测试计数（残余备注 2）。

---

附：本轮临时验证产物在 `%TEMP%\phase3-review-c87a8be`（HEAD 导出）、`%TEMP%\phase3-verify-c87`（53 测试编译/运行、lifecycle 编译/运行）、`%TEMP%\phase3-probe\WrapBoundaryProbe.java`；此前报告 `.research/review-phase3.md` 保持不变。
