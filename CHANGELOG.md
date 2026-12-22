# Changelog

本文件记录 LSF QUIC Transport 的发布与协议相关变更。版本规则见 [docs/development/versioning.md](docs/development/versioning.md)，线上格式见 [docs/protocol/lsf-quic-v2.md](docs/protocol/lsf-quic-v2.md) 与 [docs/protocol/capability-negotiation.md](docs/protocol/capability-negotiation.md)。

当前状态：**Phase 6B 协议冻结候选（pre-release）**。尚未发布 1.0.0，也没有 v1.0.0 tag；`gradle.properties` 的 `mod_version` 仍为 `0.1.0-alpha.1`。

## [未发布] — Phase 6B 协议冻结（2026-12-22）

### 协议

- **冻结、未改变线格式**：相对 main a03606b，本轮不改生产代码；Frame v2 的字段/字节序/枚举/Flags=0/Sequence 回绕/Dependency 29+3 打包/上限 profile、StreamInit v1、ALPN `lsf-quic/1`、`lsf-quic/2`、`lsf-quic/3`、Pin current/previous 语义与 fallback 阶梯均照旧。没有未记录的破坏性协议变更。
- 明确记录：1.0 **没有**通用 capability 位图/可选能力通道/Mod 或服务端版本握手；未知 ALPN、未知 Frame/StreamInit 版本、未知 FrameType/StreamType/非 0 Flags 一律拒绝（fail closed）；“未知可选能力忽略”没有实现，也不应被声称为已支持。
- 明确记录：PING/PONG/GO_AWAY 未实现（运行期拒绝）；StreamInit 的 5 个保留 REJECT 状态当前服务器不发送（畸形/版本不支持直接 abort 该流）；Dependency 仅实现 `/3` 的 S0/S1/S2 hot 链，S3/S4/epoch/chunk 等未实现。
- 明确记录：WDRR、Spill Valve、Coalescing 无线上 capability 标识，均为本地行为；Spill 默认关闭；现有默认值与边界不变。
- 明确记录：StreamInit 失败/REJECT 是 UNAVAILABLE（`PROTOCOL_INCOMPATIBLE`，`fallbackAllowed=true`），可继续 /2；Pin/证书错误永远是 SECURITY、绝不回退。

### 新增文档

- [docs/protocol/lsf-quic-v2.md](docs/protocol/lsf-quic-v2.md)：以 1.0 冻结为目标重写（原 Phase 2B 简版已过时），覆盖真实 Frame v2 线格式、上限 profile、运行期约束、StreamInit v1、错误码/failure kind、Pin/fallback、本地调度/Spill/Coalescing 边界与未实现/未验证项。
- [docs/protocol/capability-negotiation.md](docs/protocol/capability-negotiation.md)：ALPN 代际选择 + `/3` StreamInit 门控的实际“能力协商”、新旧组合表、未知能力/版本拒绝策略、测试证据与未验证项。
- [docs/development/versioning.md](docs/development/versioning.md)：分离 Minecraft/NeoForge/Java/Mod/Frame/StreamInit/ALPN 代际/服务端实现/Kwik 版本概念、真相源、升级决策表、变更检查清单与弃用政策。
- [CHANGELOG.md](CHANGELOG.md)：本文件。

### 新增自动测试（9 tests / 2 suites）

- `src/test/java/top/lsfstudio/quic/compat/ProtocolFreezeContractTest.java`（5 tests）：锁定 ALPN token、Frame=2、StreamInit=1/25 字节、Frame/StreamType/StreamInit 枚举 wire id、priority 默认值、ProtocolLimits.DEFAULT/PACKET_TRANSPORT、Dependency 29+3 布局、Sequence 回绕跳过 0、`ErrorCode` 名称列表。
- `src/test/java/top/lsfstudio/quic/compat/ProtocolVersionRejectionTest.java`（4 tests，真实 loopback Kwik QUIC）：
  - 未知 ALPN token `lsf-quic/99`：UNAVAILABLE+fallbackAllowed、已知 v1/v2/v3 handler 均 0 调用，随后 /2 仍正常。
  - /2 上非法 FrameVersion=3、FrameType=99、Flags=0x80、StreamType=9、Priority=4、Sequence=0：分别得到稳定 ErrorCode 且无已解码帧交付。
  - /3 StreamInit InitVersion=2 或内嵌 FrameVersion=3：新流被 abort，无 ACCEPT/REJECT 字节返回、不绑定、group 不 READY。
  - /3 被模拟 REJECT（保留状态 `UNSUPPORTED_INIT_VERSION`）：客户端 `UNAVAILABLE/PROTOCOL_INCOMPATIBLE + fallbackAllowed`，同一客户端随后 /2 echo 成功。
- 既有 `CompatibilityMatrixTest` 的 5 个新旧 ALPN 组合 + pin 错误行继续通过（未修改既有测试文件）。

### 变更边界

- **未修改** README.md 或其它既有文档；未改生产代码；未 push；未触碰 25565/正式服；未启动 Minecraft/NeoForge/Youer。
- **未验证**：真实 PCL/Youer 实机兼容、完整 `QuicClientBridge` 配置/TCP 回退路径、真实 Mod 组合、公网/NAT/MTU、长时/多玩家/性能。Phase 5E/5F/6C/6D/6E/6F 与 RC 门槛未因本阶段关闭。
- 自动测试结果：见下方“测试基线”或提交说明（targeted + 全量均在本轮执行，具体计数以最终提交前运行结果为准）。

### 本轮测试基线（2026-12-22）

- 环境：Windows、JDK 21（`D:\lsfdc\IDE\jdk-21`）、Gradle wrapper 9.8.1、Kwik 0.12.5；worktree `.worktrees/p6b-protocol`，分支 `feature/p6b-protocol-team`，基于 main `a03606b`；使用 `--offline --no-daemon`。
- Targeted：`.\gradlew.bat test --offline --no-daemon --console=plain --tests "top.lsfstudio.quic.compat.*" --tests "top.lsfstudio.quic.connection.QuicConnectionNegotiatorTest"` → **21 tests / 4 suites / 0 failures / 0 errors / 0 skipped**，BUILD SUCCESSFUL in 47s。
- 全量：`.\gradlew.bat cleanTest test --offline --no-daemon --console=plain` → **329 tests / 63 suites / 0 failures / 0 errors / 0 skipped**，BUILD SUCCESSFUL in 2m 19s；基线（a03606b）为 320 tests / 61 suites，本轮新增 9 tests / 2 suites。
- 范围：仅 JVM 单元/集成 + loopback Kwik；**未**启动 Minecraft/NeoForge/Youer，未触碰 25565；未验证项见上文和 docs/protocol/lsf-quic-v2.md §11。

## [0.1.0-alpha.1] — 当前开发基线（Phase 1 → Phase 5D，非 1.0 发布）

当前 `gradle.properties` / `neoforge.mods.toml` 中的 Mod 版本为 `0.1.0-alpha.1`。该基线记录于 docs/testing-phase4-final.md（a03606b 之前最后 clean build：320 tests / 61 suites / JAR 9,845,491 bytes / SHA-256 07F6…）。下面是按阶段归档的**协议相关变更**（不是逐提交 git log）；更详细证据见所引文档。

### 协议/线格式里程碑（按阶段）

| 阶段 | 协议相关变化 | Frame/StreamInit/ALPN 影响 | 兼容边界 |
|---|---|---|---|
| Phase 1 | 证书 SHA-256 pin + QUIC TLS 1.3；单条 QUIC 双向流承载原始 Minecraft TCP 字节流；普通不可用可回退 TCP，安全失败不回退 | 引入 ALPN `lsf-quic/1`（raw tunnel）；**无 Frame 协议** | /1 客户端/服务端仍保留 |
| Phase 2B | Frame v2 codec 与单元测试：Magic `LS`、Version=2、15 字节固定头、五种 FrameType、五种 StreamType、Flags 必 0、Sequence 1..0xFFFFFFFF、Dependency 保留；VarInt 规范 | 引入 Frame Protocol **v2**（当时尚未接入 Minecraft 运行时） | 当前只接受 v2；旧文档中的 Phase 2B 简版实现描述已由本轮 lsf-quic-v2.md 更新 |
| Phase 2C | Packet-aware 单流：Minecraft 包（含 packetId VarInt）作为 `MINECRAFT_PACKET` payload；跳过 MC cipher/压缩，QUIC TLS 承担加密；Login 前 ALPN 预检 | 新增 ALPN `lsf-quic/2`，复用 Frame v2；单流 CONTROL、priority 0；无 StreamInit | /2 客户端 ↔ 新服务端仍可用；/3 不改变 /2 |
| Phase 2D | 五条逻辑流（S0 CONTROL、S1 REALTIME、S2 INTERACTION、S3 ENTITY、S4 BULK）、StreamInit handshake（nonce+type）、每流每方向独立 sequence、REJECT 状态码；逻辑流绑定不看 QUIC stream id | 新增 ALPN `lsf-quic/3` 与 **StreamInit v1**；HANDSHAKE Frame 占 seq=1，数据从 seq=2；仍用 Frame v2 | /3 需显式 `multi_stream=true`；/2 路径保留 |
| Phase 3.x → 3.7 | WDRR 权重/队列/backpressure、Sequence/Dependency 跟踪、安全 Coalescing；Phase 3.7 接线：/3 S0/S1/S2 hot 流跨流依赖写入 Dependency 字段（29+3 布局），relay 接收端 ordering；Rot pre-sequence staging | **无新 Frame 版本/ALPN**；启用 Frame v2 原本保留的 Dependency 非零值语义（§5） | 仅 /3 hot 链；S3/S4 等未实现；WDRR/Spill/Coalescing 本地行为无线上标识 |
| Phase 4 P1 | 有界 per-stream Spill Valve（默认关闭，本地临时文件） | 不改变 wire；无新版本 | 本地 quota（默认 per-stream 8 MiB / total 16 MiB）；不协商 |
| Phase 4E | Pin 轮换：每端点 1 current + 至多 1 previous（`previous_until` 严格早于才接受）；仅 previous/畸形 fail-closed；不从连接学习 Pin | 不是 Frame/StreamInit 版本变更；security failure 永不 fallback | 旧 Pin 到期前 previous 可用，到期后 `PREVIOUS_PIN_EXPIRED` SECURITY；配置只可带外更新 |
| Phase 5D | 可选远端地址投影（`server.project_remote_address`，默认 false）；仅 /2 /3 server-observed 初始 UDP peer；底层 channel.remoteAddress 仍 loopback | 无 wire 变化 | 默认关闭；实机 IP Ban/throttle 等未验收，IPv6 Ban 解析缺陷未修 |
| Phase 6B（本轮） | 协议冻结文档 + 契约/兼容测试；明确未实现项；不改线格式、不提升版本 | Frame=2、StreamInit=1、ALPN /1,/2,/3 保持；mod_version 仍 0.1.0-alpha.1 | 见本“未发布”段与 docs/protocol/* |

### 已知未完成（本基线不宣称完成）

- 真实 PCL/Youer 完整实机与目标 Modpack 验收（Phase 5E）；兼容性矩阵实机部分（Phase 5F）；配置系统 6A、Benchmark 6C、长稳 6D、CI/CD 6E、部署运维 6F、RC 独立审查均未由本基线关闭。
- 本基线文档声明的未实现项：PING/PONG/GO_AWAY、通用能力协商/可选 Flags、Frame 压缩/加密、S3/S4 与 hot 流间及 epoch/chunk 依赖、多先决依赖、StreamInit 保留 REJECT 状态发送、完整重连/迁移保障等。不得因测试通过而表述为已支持。
