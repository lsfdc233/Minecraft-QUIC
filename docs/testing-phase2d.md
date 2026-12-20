# Phase 2D — Multi-Stream Transport 验收记录

- 分支：`feature/phase-2d-multi-stream`
- 功能提交：`8fd1923`（custom payload 诊断）；验收文档提交：`4ede25b`；最终 HEAD 见 `git log`。
- 最终 JAR：`build/libs/lsf_quic-0.1.0-alpha.1.jar`，**9,675,640 bytes**，SHA-256 `F356CA69D07FB74FB465B285CC3FE4B320E5E4FC37130B803A638E87D4ACCC4C`
- 全量 `gradlew build`：**85 tests，0 failures/errors**（14 个测试类）
- 验收环境：隔离 Youer 1.21.1-b85b26e0，127.0.0.1:25570，仅 lsf_quic，0 插件；普通 NeoForge 21.1.264 客户端（dev 与 PCL 正版会话各一轮）。线上 25565/PID 3688 未触碰；测试服已停止。

## 1. 路线图 §4.6 验收清单

- [x] **五条逻辑 Stream 可以正常创建**：`QuicMultiStreamIntegrationTest`（真实 Kwik UDP loopback）与 `multi-stream-youer-offline.log`、`multi-stream-youer-online.log` 都显示 streams=5，ID 依次 0/4/8/12/16。
- [x] **双端 Stream 映射一致**：显式 StreamInit(nonce, type) 绑定；客户端与 Youer 的 STREAM 类型/ID 一一对应，无 streamId 语义假设。
- [x] **Packet Classifier 正确**：`LsfPacketClassifierTest` 8 个方向×状态×类测试；非 PLAY/未知一律 CONTROL；bundle 内强制 CONTROL（`LsfOutboundRouting` + pipeline tests）。
- [x] **Packet 进入正确 Stream**：offline 实机每流帧计数（client/Youer 镜像）CONTROL 24/755、REALTIME 167/7、INTERACTION 1/0、ENTITY 0/14、BULK 46/130；online 实机 CONTROL 35/977、REALTIME 613/3、INTERACTION 128/0、ENTITY 0/35、BULK 63/209。
- [x] **Stream 独立关闭不会误关闭其他 Stream（核心）**：`LsfStreamManagerTest.closingOneStreamDoesNotCloseTheOthersOrTheManager`，且 `LsfStreamRouter` 对绑定流单独关闭后拒绝继续使用。未做真实 QUIC reset 故障注入 — 见 §2。
- [x] **单条 Stream 异常不会造成资源泄漏（已覆盖路径）**：第 6 条流 REJECT 后原 group 仍 READY；无效 frame/序列不推进状态；relay 失败/关闭路径会关本地 socket、remoteAbort、清 group slot/backend；多轮实机登录成功。未做严格线程/内存泄漏计量 — 见 §2。
- [x] **多 Stream 并发收发正常**：offline 与 online 实机五条流双向均有帧；W 移动、/tp、左键点击、/summon、/data get、/help 都通过。
- [x] **Login / Configuration / Play 正常**：offline dev 与 online 正版账号（PCL，`LiSFeDCo_`）都成功进服；online 日志确认两端 cipher skip 与 compression skip。
- [x] **自定义 Payload 正常**：client `ServerboundCustomPayloadPacket` 与 Youer `ClientboundCustomPayloadPacket` 在 CONFIGURATION 均实际出现，分类为 CONTROL，随后进服成功（见 online 日志）。未额外注入自定义 mod channel；当前按设计所有 CustomPayload 走 S0。
- [x] **Phase 2C 单流模式仍可用**：同一 multi-enabled Youer 服务端，client.multi_stream=false / packet_aware=true 以 `ALPN lsf-quic/2 (stream 0)` 登录进服；服务端未创建 multi-stream group。
- [x] **Phase 1 原始隧道仍可用**：client.packet_aware=false 时以 ALPN `lsf-quic/1` 连接、`Dev joined the game`，客户端记录 `LSF QUIC connected ... via QUIC ... stream 0`，并干净结束（`ended (closed)`）；服务端 joined/left 正常。证据 `docs/evidence/multi-stream-phase1-regression.log`。

## 2. 已知边界 / 未做的压力项

- 本轮**未做**：真实 QUIC reset/fault injection 的线程/内存泄漏计量、多玩家并发、大流量/长时间压力、性能对比（不作为 2D 通过的条件）。
- 未实现（按路线图留给 Phase 3+）：WDRR 调度、跨 Stream 依赖屏障、状态合并、Packet Coalescing、诊断 UI。
- 跨 Stream 无全局顺序仍存在（S4 区块 vs S3 实体 vs S0 方块更新、传送 vs 区块等）；本轮实机动作通过，但不宣称任意负载下无顺序问题。本轮未实现依赖屏障。
- Phase 1（ALPN lsf-quic/1）已补跑实机回归：client.packet_aware=false 时正常连接、进服、断开；见 `docs/evidence/multi-stream-phase1-regression.log`。
- 2D 配置默认 false；默认 max_bidirectional_streams=8、connection_buffer_bytes=8 MiB；旧配置过小时运行时提高 effective 值并打印 WARN。

## 3. 证据

- offline 2D：`docs/evidence/multi-stream-youer-offline.log` + `docs/evidence/multi-stream-{ingame,f3-moved,armor-stand-query,teleport}.png`
- online 2D：`docs/evidence/multi-stream-youer-online.log` + `docs/evidence/multi-stream-online-success.png`
- 协议与实现：`docs/protocol/stream-routing.md` §1–§13
- 自动化：`build/test-results/test/TEST-*.xml`（85 tests）
- Phase 1 回归：`docs/evidence/multi-stream-phase1-regression.log`
- ignored 原始日志：`.research/logs/client-2d-counters-success.log`、`youer-2d-counters-success.log`、`pcl-client-2d-online-final.log`、`youer-2d-online-final.log`、`client-2c-regression-2d.log`、`youer-2c-regression-2d.log`