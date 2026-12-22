# LSF QUIC Transport 兼容性 / 互操作矩阵（Phase 5F）

> 基线：`main` @ `a03606b`（2026-12-22） · 分支 `feature/p5f-matrix` · worktree `.worktrees/p5f-matrix`  
> 依据：[Phase 5D→Release 1.0 路线图](../Minecraft-QUIC-Phase5D-to-Release-1.0.md) §2 与仓库现有测试文档/证据。  
> 本轮为只读盘点：未启动 Minecraft/Youer、未触碰 25565、未重跑测试、未修改代码/README/既有文档；只新增本文件。

**先读：这是“当前证据到哪一层”的现状盘点，不是 1.0 支持声明，也不是 Phase 5E 已通过。**

- 仓库中所有 Minecraft 实机证据都是**同一台 Windows 11 主机、`127.0.0.1:25570` loopback、隔离 Youer `1.21.1-b85b26e0`、仅加载 `lsf_quic`、0 插件、单玩家短会话**。没有真实目标 Modpack、第三方 Mod、多玩家或公网实机。
- `docs/testing/phase5e-*.md` 与 `docs/evidence/phase5e/` 在基线尚不存在：Phase 5E 的隔离实机验收尚未交付。
- 4F 的“旧/新客户端/服务端”组合是 **真实 Kwik QUIC + 注册不同 ALPN 子集模拟**（`CompatibilityMatrixTest`，127.0.0.1 loopback，无 Minecraft），**不是旧版 Mod JAR 实机**。
- 4F 的故障代理是 **127.0.0.1 用户态 UDP 代理**（延迟/丢包/阻断/恢复），不是公网、NAT、MTU、`tc netem` 或网卡切换。
- 本轮没有重新运行测试；文中的测试计数、构建编号与实机结果均来自已提交文档与证据日志。

## 0. 状态、证据等级与基线

### 0.1 状态定义

| 状态 | 含义 |
|---|---|
| 支持 | 在文字限定的环境/范围内有直接运行证据并通过；不做范围外外推。 |
| 部分 | 只有部分组合、某一层或模拟/单测证据，不能视为整体通过。 |
| 未测 | 没有直接运行证据；设计或静态推断不算通过。 |
| 不支持 | 未实现，或已知限制/明确要求禁用的组合。 |

### 0.2 证据等级（表内代号）

| 代号 | 含义 |
|---|---|
| **A** 单元/进程内自动测试 | JUnit 纯逻辑或 Netty `EmbeddedChannel`；不涉及真实 UDP 或 Minecraft。 |
| **L** loopback 传输集成 | 真实 Kwik 0.12.5 + TLS pin + 127.0.0.1 UDP（部分经 `UdpFaultProxy`）；不启动 Minecraft/NeoForge。 |
| **D** 开发端实机 | MC 1.21.1 / NeoForge 21.1.264 开发客户端 ↔ 普通 NeoForge `runServer` 或隔离 Youer；offline-mode；loopback、单玩家。 |
| **P** 正版客户端实机 | PCL 启动的已认证正版客户端 ↔ 隔离 Youer online-mode；loopback、单玩家。 |
| **R** 专用服 smoke | 真实 dedicated server 启动 / RCON 命令；没有玩家进服。 |
| **S** 静态/文档 | 源码审计或文档推理，不是运行时验证。 |

### 0.3 基线与时点

- 文档记录的自动基线：`main` 上 clean build **320 tests / 61 suites / 0 failures / 0 errors / 0 skipped**，JAR 9,845,491 bytes，SHA-256 `07F6BAAB…3C6C25`（[testing-phase4-final.md](../testing-phase4-final.md)、[testing-phase5d-projection.md](../testing-phase5d-projection.md) §4.1）。**这是 JUnit 结果，不是实机验收。**
- 实机证据跨多个 feature 构建累积：Phase 2C/2D 的实机用 2026-12-20 的预 clean / review 修复前构建（[testing-phase2d.md](../testing-phase2d.md) 头部明确说明）；Phase 3/3.7 另有后续 offline 实机回归（[testing-phase3.md](../testing-phase3.md) §2–§6、§9–§12）；2026-12-22 的 5C/5D 只有 dedicated server 启动 / RCON 与 **projection 默认关闭**的启动 smoke（[testing-phase5d-projection.md](../testing-phase5d-projection.md) §10），没有客户端进服。
- 所以下文“支持”是跨构建、跨时点累积的证据，**不是“最终 320-test 产物已重跑所有实机路径”**。在最终候选产物上重跑实机矩阵仍是缺口。

### 0.4 结论摘要

- **有直接 Minecraft 实机证据（仅限上述同机 loopback 范围）**：`/1` raw、`/2` packet-aware 单流、`/3` 五流；Youer b85b26e0 的 offline dev 与 online PCL；普通 NeoForge dev 服务端的 `/1`、`/2` offline。
- **只有自动/loopback 证据**：新旧 ALPN 组合、错误 pin 三层拒绝、previous pin 到期与配置 fail-closed、UDP 黑洞/丢包/恢复、pin 轮换、未知帧/未知版本拒绝、未分类 Packet 的保守路由、地址投影契约。
- **未测或不支持**：Linux 服务端、目标 Modpack 与任何第三方 Mod、真实旧版 JAR 互操作、自定义 Mod channel Payload、Server Transfer、代理转发与地址投影实机、`prevent-proxy-connections=true`、无 Mod TCP 客户端、多玩家、公网/NAT/MTU。
- **结论：5F 的“支持范围”只能按下面每一行的限定来引用；路线图 §2.3 的“目标 Modpack 通过”“自定义 Payload 通过”等验收项未达成。**

## 1. 平台与运行时矩阵（路线图 §2.1）

| ID | 组合 / 版本 | 状态 | 已有证据 | 限定与缺口 |
|---|---|---|---|---|
| P1 | Windows 客户端：Windows 11 x64 + 普通 NeoForge 21.1.264 客户端（dev 与 PCL 正版） | **支持**（限定） | [testing.md](../testing.md) §12（PCL 正版）；[packet-aware-online-success.log](../evidence/packet-aware-online-success.log)；[multi-stream-youer-online.log](../evidence/multi-stream-youer-online.log)；[testing-phase2d.md](../testing-phase2d.md) §1 | 仅 Windows 11 x64、同机 `127.0.0.1:25570`、单玩家；无独立客户端主机/LAN/公网；其它 Windows 版本、ARM64 未测 |
| P2 | Linux 服务端 | **未测** | 现有全部测试与实机环境为 Windows 11（[testing.md](../testing.md) §1；[testing-phase4f-compat.md](../testing-phase4f-compat.md) §1；[phase5d-projection-server-smoke.log](../evidence/phase5d-projection-server-smoke.log) 的 OS 行）；仓库没有 Linux 构建/运行记录或 CI workflow | 需补 Linux clean build、dedicated server 启动、真实客户端接入；不能由 Windows 结果外推 |
| P3 | Java 21 | **支持** | [testing.md](../testing.md) §1（JDK 21.0.11）；[build.gradle](../../build.gradle) 的 Java 21 toolchain；[phase5d-projection-server-smoke.log](../evidence/phase5d-projection-server-smoke.log)（JVM 21.0.11） | 只测过 JDK 21.0.11；其它 JDK 版本/发行版未测 |
| P4 | Minecraft 1.21.1 | **支持**（唯一目标版本） | [gradle.properties](../../gradle.properties)（`minecraft_version=1.21.1`）；[testing.md](../testing.md)、[testing-phase2d.md](../testing-phase2d.md)、[multi-stream-youer-online.log](../evidence/multi-stream-youer-online.log) 等全部实机日志 | 仅 1.21.1；其它 MC 版本未测，Mixin/包分类仅对该版本成立 |
| P5 | NeoForge 21.1.264 | **支持** | [gradle.properties](../../gradle.properties)（`neo_version=21.1.264`）；[testing-phase2d.md](../testing-phase2d.md) 的客户端与服务端版本；[phase5d-projection-server-smoke.log](../evidence/phase5d-projection-server-smoke.log) | 仅 21.1.264；其它 NeoForge 版本未测 |
| P6 | Youer 1.21.1-b85b26e0 | **支持**（限定） | [testing.md](../testing.md) §8–§12；[testing-phase2d.md](../testing-phase2d.md) §1；[multi-stream-youer-offline.log](../evidence/multi-stream-youer-offline.log)、[multi-stream-youer-online.log](../evidence/multi-stream-youer-online.log)；[testing-phase5d-peer.md](../testing-phase5d-peer.md) | 仅隔离 `youer-1.21.1-b85b26e0-server.jar`（SHA-256 `C915…1767`，见 [testing.md](../testing.md) §1）、`127.0.0.1:25570`、仅 `lsf_quic`、0 插件；offline dev 与 online PCL 各有限轮次，单玩家；其它 Youer 版本、非零插件集未测；未触碰 25565 |
| P7 | 普通 NeoForge 21.1.264 dedicated server（dev `runServer`） | **部分** | [testing.md](../testing.md) §3（Phase 1 dev 客户端/服务端）、§7.3（`/2` Packet-aware，offline dev 服务端）；§7.4 明确“只验证普通 NeoForge 服务端”的边界 | `/1`、`/2` 的 offline dev 已验证；**`/3` 五流未在普通 NeoForge 服务端验证**；无 online-mode 普通服验证；只是 Gradle dev server，不是独立产物部署；未测其它 Mod |
| P8 | Kwik 0.12.5（依赖锁定） | **支持**（锁定版本） | [build.gradle](../../build.gradle)（`tech.kwik:kwik:0.12.5`、`agent15:4.0`）；[kwik-api.md](../research/kwik-api.md)；所有 L/D/P 级测试与实机均用此依赖 | 其它 Kwik 版本未测；不支持替换/升级依赖的兼容承诺 |
| P9 | 未安装 LSF 的普通 TCP 客户端 → 有 LSF 服务端 | **未测** | [testing-phase4f-compat.md](../testing-phase4f-compat.md) §5 表格（“无 Mod / 有 Mod → TCP：未运行 Minecraft/NeoForge”）；[README.md](../../README.md) 的“TCP listener untouched”只是静态设计 | 需实机证明原版客户端正常进服、服务端日志/地址语义不受影响；当前无证据 |
| P10 | 有 LSF 的客户端 → 无 LSF 服务端 | **未测** | [testing-phase4f-compat.md](../testing-phase4f-compat.md) §5（有 Mod/无 Mod 行未自动验证）；只有策略线索：UDP 不可用/未提供 ALPN → `fallbackAllowed=true`，未配 pin → `USE_PLAIN_TCP_UNCONFIGURED`（[testing-phase4e-pin.md](../testing-phase4e-pin.md) §3.3） | 需真实 Minecraft 客户端实机（含无 pin 与有 pin 超时两种）验证会走普通 TCP；纯策略不等于端到端 |
| P11 | 有 Mod ↔ 有 Mod 的普通 TCP（非 fallback 路径；如 `client.enabled=false` / `prefer_quic=false` / 未配 pin） | **部分** | 只有 `server.enabled=false` 触发 fallback 后走 TCP 并登录的实机（[testing.md](../testing.md) §9.1）；`selectPin` 未配置 pin 的纯决策测试（[testing-phase4e-pin.md](../testing-phase4e-pin.md) §3.3） | 未测显式禁用 QUIC / `prefer_quic=false` / 无 pin 的配置组合实机；4F §5 明示这些开关层没有被执行 |
| P12 | 其它平台/架构/版本（Linux 客户端、macOS、其它 Windows、其它 Java/MC/NeoForge/Youer/Kwik） | **未测** | 无正面证据；现有环境均见 P1–P8 | 1.0 必须先列明“仅支持已验证组合”，不要外推 |

## 2. ALPN v1 / v2 / v3 与新旧端互操作（路线图 §2.3、§4.3）

### 2.1 三种 ALPN 门控

| ALPN | 模式 | 启用条件（当前配置） | 状态与证据 |
|---|---|---|---|
| `lsf-quic/1` | Phase 1 raw TCP 字节流隧道 | 服务端始终注册；客户端 `packet_aware=false`（默认）或 `/3`、`/2` 预检失败后使用 | **支持**（D）：[testing.md](../testing.md) §3.3、§10.4；[phase1-tunnel-regression.log](../evidence/phase1-tunnel-regression.log)、[multi-stream-phase1-regression.log](../evidence/multi-stream-phase1-regression.log) |
| `lsf-quic/2` | Phase 2C Packet-aware 单流（Frame v2） | 客户端 `packet_aware=true` 且服务端 `packet_aware=true`；`multi_stream=false` | **支持**（D/P）：[testing.md](../testing.md) §7.3、§8、§12；[packet-aware-online-success.log](../evidence/packet-aware-online-success.log)；[endpoint-key-hardening.log](../evidence/endpoint-key-hardening.log) |
| `lsf-quic/3` | Phase 2D 五流 Multi-Stream（Frame v2 + StreamInit） | 双端 `packet_aware=true` 且 `multi_stream=true`；服务端 effective ≥8 streams / ≥8 MiB | **支持**（D/P，构建时点见 §0.3）：[testing-phase2d.md](../testing-phase2d.md) §1；[multi-stream-youer-offline.log](../evidence/multi-stream-youer-offline.log)、[multi-stream-youer-online.log](../evidence/multi-stream-youer-online.log) |

能力门控只有 ALPN token 和 StreamInit 的版本字段；**没有数字 Mod 版本协商，也没有独立的能力位图/能力列表**（见 §4 与 [QuicConnectionNegotiator.java](../../src/main/java/top/lsfstudio/quic/connection/QuicConnectionNegotiator.java) 的类注释）。客户端选择顺序：`/3 → /2 → /1`，仍不可用且允许时才是 TCP（[testing-phase4f-compat.md](../testing-phase4f-compat.md) §5）。

### 2.2 新旧端组合

> “新客户端”= 当前 `multi_stream=true`（依次尝试 `/3 → /2 → /1`）；“旧服务端”指只提供 `/1`（旧原始隧道）或只提供 `/1+/2` 的端点。4F 用不同 ALPN 集合**模拟**旧/新端点，不是拿历史 JAR 实跑。

| ID | 客户端 | 服务端 | 状态 | 证据 / 结果与限定 |
|---|---|---|---|---|
| C1 | `/1` raw（`packet_aware=false`） | 仅 `/1` | **支持**（D） | Phase 1 dev 客户端 ↔ 普通 NeoForge dev 服务端：[testing.md](../testing.md) §3.3；隔离 Youer 上 raw 隧道重验：[phase1-tunnel-regression.log](../evidence/phase1-tunnel-regression.log)、[multi-stream-phase1-regression.log](../evidence/multi-stream-phase1-regression.log) |
| C2 | `/2` | `/1 + /2` | **支持**（D/P） | 普通 NeoForge dev 服务端（offline）：[testing.md](../testing.md) §7.3；Youer offline/online：[testing.md](../testing.md) §8、§12，[packet-aware-online-success.log](../evidence/packet-aware-online-success.log)；4F 自动矩阵同向确认 [testing-phase4f-compat.md](../testing-phase4f-compat.md) §5 |
| C3 | `/3` | `/1 + /2 + /3` | **支持**（D/P） | Youer offline/online：[testing-phase2d.md](../testing-phase2d.md) §1，[multi-stream-youer-offline.log](../evidence/multi-stream-youer-offline.log)、[multi-stream-youer-online.log](../evidence/multi-stream-youer-online.log)；4F 自动 `latestClientAndServerUseFiveStreamV3Path` |
| C4 | 新客户端（`/3 → /2 → /1`） | 仅 `/1`（旧服务端） | **部分**（仅 L） | [testing-phase4f-compat.md](../testing-phase4f-compat.md) §5 的“新版本 Mod → 旧版本 Mod”：`/3`、`/2` 各报可回退的可用性失败，随后 `/1` raw echo 成功；`CompatibilityMatrixTest.oldServerOnlyOffersV1AndModernClientDowngradesToV1AfterTwoFallbackAllowedFailures`。**未在 Minecraft 实机执行** |
| C5 | 新客户端（`/3 → /2`） | `/1 + /2` | **部分**（仅 L） | 同上 §5：“`/3` 不可用 → `/2` frame echo 成功”；`CompatibilityMatrixTest.packetV2ServerLetsModernClientFallFromV3ToV2AndPacketFramesStillEcho`。**未实机** |
| C6 | `/1` 客户端（`packet_aware=false`） | `/1 + /2 + /3`（多流启用的服务端） | **支持**（D） | [multi-stream-phase1-regression.log](../evidence/multi-stream-phase1-regression.log)：ALPN `lsf-quic/1`、`Dev joined the game`、无多流 group；[testing-phase2d.md](../testing-phase2d.md) §1。自动矩阵 `modernServerStillAcceptsLegacyV1ClientWithRawTunnel` 同结论 |
| C7 | `/2` 客户端（`packet_aware=true, multi_stream=false`） | `/1 + /2 + /3`（多流启用的服务端） | **支持**（D） | [multi-stream-youer-offline.log](../evidence/multi-stream-youer-offline.log) 的 “Phase 2C single-stream regression” 段；[testing-phase2d.md](../testing-phase2d.md) §1。自动矩阵 `modernServerStillAcceptsPacketAwareV2Client` 同结论 |
| C8 | 任意 | 未提供该 ALPN / 未知 ALPN / 无共同 ALPN | **部分**（仅 L） | [testing-phase4f-compat.md](../testing-phase4f-compat.md) §5：失败为 `Category.UNAVAILABLE`、`fallbackAllowed=true`、非安全失败；但 Windows/agent15 上 **无法稳定区分 ALPN 不匹配**，实测在 `QUIC_TIMEOUT` 与 `NO_QUIC_LISTENER`（TLS error 120）之间变化，测试只接受宽可用性集合。未实机 |
| C9 | 同一 ALPN，但 Frame / StreamInit 版本或字段不兼容 | 同左 | **部分**（仅 A） | [lsf-quic-v2.md](../protocol/lsf-quic-v2.md) §3、[stream-routing.md](../protocol/stream-routing.md) §3.4/§5、[StreamInitTest.java](../../src/test/java/top/lsfstudio/quic/protocol/v2/StreamInitTest.java)：未知 Frame version/type/flags 抛 `FrameFormatException`；未知 StreamInit init/frame version 抛 `IllegalArgumentException`，服务端只 **abort 该 Stream**，不发送结构化 REJECT；**没有降级到旧帧/旧版本**。缺会话级坏版本 e2e/实机 |
| C10 | 按 Mod 版本号协商兼容 | — | **不支持** | 没有 Mod 版本握手或协商字段；`QuicConnectionNegotiator` 的“能力门控”只有 ALPN。Mod 版本不等于 Frame/能力版本（6B 待冻结/定义） |

补充：[testing-phase4f-compat.md](../testing-phase4f-compat.md) §5 明确本轮没有执行 `QuicClientBridge` 的真实配置层选择（`client.enabled`、`prefer_quic`、`packet_aware`、`multi_stream`、`fallback_tcp`、pin 缺失/非法等），这些组合仍需实机/可注入策略单测。

## 3. Mod 网络兼容性（路线图 §2.2）

**总判定：目标 Modpack 未测；没有任何第三方 Mod 实机证据。** 所有实机均为隔离 Youer（仅 `lsf_quic`、0 插件）或普通 NeoForge dev（仅 `lsf_quic`）、单玩家。路线图 §2.2 要求的“Mod 名称、版本、加载器版本、测试动作、日志、结果”尚无一条真实 Mod 记录；以下只有原版/内置流量的基线证据。

| ID | Mod 类别 | 状态 | 已有证据（原版/内置基线） | 缺口 |
|---|---|---|---|---|
| M1 | **目标实际 Modpack（整套）** | **未测** | 无；全部实机环境见 [testing.md](../testing.md) §8.1、§12.1 与 [testing-phase2d.md](../testing-phase2d.md) 开头（仅 `lsf_quic`、0 插件） | 需要 5E 的隔离环境 + 真实 Modpack 完整游玩；记录每个 Mod 名称/版本/加载器版本/动作/日志 |
| M2 | 注册和发送自定义 Payload 的 Mod | **部分** | 仅 online `/3` 的 CONFIGURATION 阶段各观察到 1 条内置 `ServerboundCustomPayloadPacket` / `ClientboundCustomPayloadPacket` 分类日志（都进 CONTROL），随后进服成功：[stream-routing.md](../protocol/stream-routing.md) §13；[multi-stream-youer-online.log](../evidence/multi-stream-youer-online.log)；[testing-phase2d.md](../testing-phase2d.md) §1 | **无任何自定义 Mod channel；无 PLAY 阶段 CustomPayload；无 payload 内容/大包双向断言**；不能把内置配置通道的观察当作“自定义 Payload 通过” |
| M3 | 登录阶段扩展 Mod | **未测** | 无；只跑过原版登录（含 online-mode 正版验证，[testing.md](../testing.md) §12） | 需实际登录阶段扩展 Mod；观察 Login/加密/配置转换 |
| M4 | Configuration 阶段扩展 Mod | **部分** | 只有 M2 的 NeoForge 内置 CONFIGURATION 双向 CustomPayload 分类日志，随后进服成功（[stream-routing.md](../protocol/stream-routing.md) §13） | 未安装任何第三方 Configuration 扩展 Mod；无自定义 channel/内容往返断言 |
| M5 | 高频实体同步 Mod | **未测** | 原版基线：`/summon armor_stand` + `/data get`、S3 ENTITY 有真实帧（[testing-phase2d.md](../testing-phase2d.md) §1–§2；[multi-stream-youer-offline.log](../evidence/multi-stream-youer-offline.log)） | 无高频/高并发实体、无 Mod；无吞吐或尾延迟测量 |
| M6 | 玩家位置与移动同步 Mod | **未测** | 原版基线：W 移动、F3 坐标变化、`/tp`、S1 REALTIME 有帧（[testing.md](../testing.md) §7.3、§10.1；[testing-phase2d.md](../testing-phase2d.md) §1；[multi-stream-f3-moved.png](../evidence/multi-stream-f3-moved.png)） | 无 Mod；无高速移动/回退/载具/多玩家移动 |
| M7 | 传送与维度切换 Mod | **未测** | 原版只测了同维度 `/tp`（[testing.md](../testing.md) §10.1、[packet-aware-youer-teleport.png](../evidence/packet-aware-youer-teleport.png)、[multi-stream-teleport.png](../evidence/multi-stream-teleport.png)） | **维度切换未测**（下界/末地/跨维度传送）；无 Mod |
| M8 | 大型数据包、地图、区块或光照相关 Mod | **未测** | 原版基线：S4 BULK 有区块/光照帧；已生成区块传送约 1.2s 加载；新远点 chunk 在 TCP 上同样 `Waiting for chunk...`（[testing.md](../testing.md) §10.1；[tcp-baseline-chunk-comparison.log](../evidence/tcp-baseline-chunk-comparison.log)）；运行上限 `maxPacketSize=2,097,151`、`maxFrameSize=2,097,176`（[lsf-quic-v2.md](../protocol/lsf-quic-v2.md) §4） | 无地图模组、无大包专项、无世界生成/区块压力、无跨维度加载；不能由原版小块成功外推大型 Mod |
| M9 | 改变 `Connection` / `PacketEncoder` / `PacketDecoder` / Netty pipeline 的 Mod | **未测** | 无第三方 Mod/Plugin；Youer 仅 `lsf_quic`、0 插件。源码已知风险：插件可在 `splitter` 前插 handler 与 `lsf_frame_in` 次序冲突；[testing.md](../testing.md) §8.4 记录为待处理 | 高风险类别：必须选真实 pipeline Mod/插件验证 handler 顺序、安装点与失败提示 |
| M10 | 其它 Mod（性能优化、协议库、压缩/加密改造等） | **未测** | 无 | 与 M9 同属未知项；在 1.0 支持声明前只能写“未验证，不承诺” |

### 3.1 原版 Minecraft 生命周期基线（不等于 Mod 兼容）

为免把“原版能进服”误读为“Modpack 兼容”，单独记录已有原版实机覆盖：

- Login / Configuration / Play：普通 NeoForge dev 服务端 offline（[testing.md](../testing.md) §7.3）；Youer offline dev 与 online PCL（[testing.md](../testing.md) §8、§12；[testing-phase2d.md](../testing-phase2d.md) §1）。
- 交互/动作：`/help`、`/list`（部分环境）、W 移动、`/summon armor_stand`、`/data get`、`/tp`、左键点击有记录（[testing.md](../testing.md) §10.1；[testing-phase2d.md](../testing-phase2d.md) §1）；**真正的攻击/放置/使用物品未系统验证**（[testing.md](../testing.md) §12.3）。
- 多流逐流事实：五条逻辑流都承载过真实帧；S2 仅 client→server、S3 仅 server→client（[testing-phase2d.md](../testing-phase2d.md) §1）。**这不是所有 allowlist 包类型或所有 Mod 包的真实触发证明。**
- 仍未覆盖：多玩家并发、secure chat / ProfileKeyPair、Server Transfer、真实大规模区块流量、性能/长期运行（[testing.md](../testing.md) §12.3、[testing-phase4f-compat.md](../testing-phase4f-compat.md) §8）。

## 4. 未知 Packet、能力协商与版本策略（路线图 §2.3）

| ID | 策略点 | 状态 | 当前实现/结论 | 证据与限定 |
|---|---|---|---|---|
| K1 | 未分类/未知 Packet 不得未经分类进入 BULK | **支持**（自动；实机仅观察到的白名单类） | `LsfPacketClassifier` 是“状态 × 方向 × 实际 Packet 类名”的保守 allowlist；非 PLAY、未列出的类、未知 Modded 类、CustomPayload、KeepAlive → **S0 CONTROL**；分类异常也捕获并回退 CONTROL（`LsfPacketPipeline.onPacketEncoderHead`）。绝不按大小猜 | [stream-routing.md](../protocol/stream-routing.md) §4、§10；[LsfPacketClassifier.java](../../src/main/java/top/lsfstudio/quic/stream/LsfPacketClassifier.java)；[LsfPacketClassifierTest.java](../../src/test/java/top/lsfstudio/quic/stream/LsfPacketClassifierTest.java)（`keepAliveCustomPayloadAndUnlistedPacketsStayOnControl`、`unknownModdedAndNullInputsAreHandled`、`directionIsPartOfTheKeyAndWrongDirectionFallsBackToControl`）；[testing-phase2d.md](../testing-phase2d.md) §1 |
| K2 | 非 PLAY 状态、bundle 及跨流风险包走兼容路径 | **支持**（自动） | 非 PLAY 全部 S0；bundle delimiter + 所有 children 强制 S0；跨流无全局顺序时把未知/状态不明包留在 S0 | [stream-routing.md](../protocol/stream-routing.md) §4、§10；[LsfOutboundRoutingTest.java](../../src/test/java/top/lsfstudio/quic/connection/LsfOutboundRoutingTest.java)；[testing-phase2d.md](../testing-phase2d.md) §1 |
| K3 | 未知**可选**能力按协议规定忽略/禁用 | **不支持**（尚无机制） | 当前协议**没有 capability 列表/位图/字段**；唯一门控是 ALPN；不存在“未知可选能力”的编码或忽略规则 | [lsf-quic-v2.md](../protocol/lsf-quic-v2.md) §7（“未实现能力协商”）；[QuicConnectionNegotiator.java](../../src/main/java/top/lsfstudio/quic/connection/QuicConnectionNegotiator.java) 类注释（capability gate = ALPN）；路线图 §4（6B）仍列 `capability-negotiation.md` 待交付 |
| K4 | 未知**必需**能力拒绝建立不兼容会话 | **不支持**（尚无机制） | 没有“必需能力”字段/集合可判定；当前只有未知 ALPN、未知 Frame/Init 版本分别失败/拒绝（K5–K7），不等价于结构化能力协商 | 同上；路线图 §2.3/§4.3 要求的能力协商策略尚未在源码中实现 |
| K5 | 不支持所选 ALPN / 未共享 ALPN | **部分**（仅 L） | TLS/ALPN 握手失败按 `UNAVAILABLE` 处理，`fallbackAllowed=true`，不调用 handler；随后客户端可试下一 ALPN。**失败 kind 很粗**：可能是 `QUIC_TIMEOUT` / `NO_QUIC_LISTENER`（TLS error 120），不能稳定报 `ALPN_MISMATCH` | [testing-phase4f-compat.md](../testing-phase4f-compat.md) §5；[phase4f-compat-test.log](../evidence/phase4f-compat-test.log)；`CompatibilityMatrixTest` |
| K6 | 未知 Frame version / FrameType / flags / StreamType / 畸形或超限 Frame | **支持**（自动 codec 级） | `FrameCodec`/`FrameDecoder` 抛稳定错误枚举的 `FrameFormatException`（如 `UNSUPPORTED_VERSION`、`UNSUPPORTED_FRAME_TYPE`、`UNSUPPORTED_FLAGS`、`UNSUPPORTED_STREAM_TYPE`、`PAYLOAD_TOO_LARGE` 等），不跳过坏字节继续猜；4C 单字节变异与截断 fuzz 只见 `FrameFormatException` | [lsf-quic-v2.md](../protocol/lsf-quic-v2.md) §3；[FrameCodecTest.java](../../src/test/java/top/lsfstudio/quic/protocol/v2/FrameCodecTest.java)；[FrameDecoderTest.java](../../src/test/java/top/lsfstudio/quic/protocol/v2/FrameDecoderTest.java)；[FrameDecoderHostileInputTest.java](../../src/test/java/top/lsfstudio/quic/protocol/v2/FrameDecoderHostileInputTest.java)；[testing-phase4-final.md](../testing-phase4-final.md)（4C Hostile Frame）。**未做真实会话级坏版本互操作** |
| K7 | 不支持的 StreamInit InitVersion / FrameVersion | **部分**（自动 codec 级） | `StreamInit.decode`/`decodeFromFrame` 直接抛 `IllegalArgumentException`；服务端将该流 abort，**不发结构化 REJECT**（错误码枚举存在但当前 decode 失败不走它）；无降级 | [stream-routing.md](../protocol/stream-routing.md) §3.4（当前只生成 `ALREADY_BOUND`/`NONCE_MISMATCH`/`INVALID_STATE` 三种 REJECT）；[StreamInitTest.java](../../src/test/java/top/lsfstudio/quic/protocol/v2/StreamInitTest.java) |
| K8 | 不兼容版本不得静默继续通信 | **部分** | 同一 ALPN 下 Frame/StreamInit 版本不兼容会在 codec/init 校验被拒（K6–K7）；但**没有版本协商/结构化拒绝**，且没有跨新旧版本的实机验证 | K6–K7；C9 |
| K9 | 无法证明跨 Stream 因果安全时用兼容路径或拒绝 | **部分** | 保守默认：未分类/未知/非 PLAY → S0；bundle 强制 S0；文档列出的跨流风险（chunk vs entity spawn、block update、teleport vs chunk、Login/Respawn/StartConfiguration 屏障）仍未完全解决；Phase 3.7 只把 S0/S1/S2 hot 流构成单前驱依赖链；未决依赖超时会 fail-closed | [stream-routing.md](../protocol/stream-routing.md) §10；[scheduling-and-ordering.md](../protocol/scheduling-and-ordering.md)；[testing-phase3.md](../testing-phase3.md) §9–§12；[testing-phase4-final.md](../testing-phase4-final.md)（3.7 行）。**不能宣称任意负载/任意 Mod 下多流顺序安全** |
| K10 | 保留控制帧 `PING`/`PONG`/`GO_AWAY` | **不支持**（预留未实现） | 数据路径只接受 `MINECRAFT_PACKET`；2D 中 PING/PONG/GO_AWAY 明示为预留，入站直接拒绝 | [stream-routing.md](../protocol/stream-routing.md) §1–§2；[testing-phase2d.md](../testing-phase2d.md) §2（L1） |
| K11 | 通过 TCP fallback 绕过 Pin / SECURITY 错误 | **支持**（策略与自动；实机见 F4） | 只有 `Category.UNAVAILABLE` 的异常 `fallbackAllowed()==true`；`QuicSecurityException` / `PIN_MISMATCH` / `PREVIOUS_PIN_EXPIRED` / `PIN_SCOPE_MISMATCH` 等是 `SECURITY` 且 `fallbackAllowed=false`；bridge 在 `fallbackAllowed()==false` 时直接拒绝；QUIC 会话建立后永不再回退 TCP（代码 + 测试） | [testing-phase4f-compat.md](../testing-phase4f-compat.md) §5；[testing-phase4e-pin.md](../testing-phase4e-pin.md) §1.4、§3.3–§3.4；[QuicClientBridge.java](../../src/main/java/top/lsfstudio/quic/client/QuicClientBridge.java)；详见 §5 |

## 5. TCP fallback 与安全降级边界（路线图 §1.3、§2.3）

| ID | 场景 | 状态 | 观察 / 策略 | 证据与限定 |
|---|---|---|---|---|
| F1 | 双方有 Mod，`server.enabled=false`（QUIC listener 关闭），TCP 可用 → 回退 TCP 并登录 | **支持**（D） | 客户端 `packet-aware negotiation unavailable … continuing with the Phase 1/TCP selection path` → `LSF QUIC unavailable … falling back to TCP` → `LSF TCP fallback connected` → `Dev joined the game`；服务端无 packet-aware pipeline | [testing.md](../testing.md) §9.1；[packet-aware-fallback-and-pin.log](../evidence/packet-aware-fallback-and-pin.log) §A；[packet-aware-youer-tcp-fallback.png](../evidence/packet-aware-youer-tcp-fallback.png)。含 `packet_aware=true` 时约 3 秒的两轮 1500ms 等待 |
| F2 | 握手阶段 UDP 完全黑洞 → 超时作为可回退的不可用 | **支持**（仅 L） | `QUIC_TIMEOUT`、`Category.UNAVAILABLE`、`fallbackAllowed=true`、非安全失败；server handler 未被调用；`recover()` 后新连接 echo 成功 | [testing-phase4f-compat.md](../testing-phase4f-compat.md) §4；[phase4f-compat-test.log](../evidence/phase4f-compat-test.log)。不是公网/防火墙实机 |
| F3 | ALPN 不匹配 → 可回退并尝试下一层 | **支持**（仅 L） | `/3`、`/2` 依次报可用性失败（宽 kind），随后 `/1` raw echo 成功；见 C4/C5/C8 | [testing-phase4f-compat.md](../testing-phase4f-compat.md) §5 |
| F4 | 错误 Pin → SECURITY，禁止任何 TCP fallback | **支持**（实机仅 `/2`；自动覆盖三层） | 实机 `/2` preflight：`PIN_MISMATCH` → `refusing any fallback` → 连接失败，无 QUIC/TCP 会话、无 `Dev joined`；自动：`/1`、`/2`、`/3` 均 `QuicSecurityException(PIN_MISMATCH)`、`fallbackAllowed=false`、handler 调用数为 0，之后正确 pin 仍可连接；经故障代理同样 | [testing.md](../testing.md) §9.2；[packet-aware-fallback-and-pin.log](../evidence/packet-aware-fallback-and-pin.log) §B；[packet-aware-wrong-pin.png](../evidence/packet-aware-wrong-pin.png)；[testing-phase4f-compat.md](../testing-phase4f-compat.md) §5；[testing-phase4e-pin.md](../testing-phase4e-pin.md) §3.3 |
| F5 | Previous Pin 到期 → 拒绝旧证书，禁止降级绕过 | **支持**（仅 L/A） | `PREVIOUS_PIN_EXPIRED`、`Category.SECURITY`、粗 `failureKind=PIN_MISMATCH`、`fallbackAllowed=false`；真实 Kwik 握手覆盖 `/1`、`/2`、`/3` seam；未做真实 Minecraft/配置时钟测试 | [testing-phase4e-pin.md](../testing-phase4e-pin.md) §1.4、§3.3–§3.4；[PinRotationIntegrationTest.java](../../src/test/java/top/lsfstudio/quic/transport/PinRotationIntegrationTest.java) |
| F6 | 只有 previous / current 缺失或畸形 / 未知属性 → 配置 fail-closed | **支持**（仅 A） | `ServerPinResolver` 返回 `MISCONFIGURED`；bridge `selectPin → REFUSE_MISCONFIGURED`，拨号前抛 `IllegalStateException`，即使 `fallback_tcp=true` 也不走明文 TCP；完全未配置（`UNCONFIGURED`）才沿用普通 TCP | [testing-phase4e-pin.md](../testing-phase4e-pin.md) §1.3、§3.3、§5；[QuicClientBridgePinRoutingTest.java](../../src/test/java/top/lsfstudio/quic/client/QuicClientBridgePinRoutingTest.java)。**未通过真实 NeoForge 配置加载/实机验证** |
| F7 | `fallback_tcp=false` 且 QUIC 不可用 → 连接失败而不走 TCP | **部分**（仅纯决策） | `selectPin` 对未配置 pin 返回 `REFUSE_UNCONFIGURED_NO_FALLBACK`；`fallbackAllowed()==false` 在 bridge 中不回退。**没有实际连接层/实机证明**（4F §5 明确配置层未执行） | [testing-phase4e-pin.md](../testing-phase4e-pin.md) §3.3；[testing-phase4f-compat.md](../testing-phase4f-compat.md) §5、§8 |
| F8 | QUIC 会话建立后中断 → 不回退 TCP、不迁移旧 Packet | **支持**（D + L） | 实机强杀测试 Youer：客户端约 30 秒 idle 超时后 `Connection Lost / Timed out`；期间没有 `falling back`/`LSF TCP fallback`/重连行，不复用旧连接；4D 黑洞测试确认旧 session 永远不能复活、必须新建连接（新 nonce） | [testing.md](../testing.md) §10.2；[packet-aware-youer-interaction.log](../evidence/packet-aware-youer-interaction.log)；[packet-aware-youer-disconnect.png](../evidence/packet-aware-youer-disconnect.png)；[testing-phase4d-lifecycle.md](../testing-phase4d-lifecycle.md) §2–§3 |
| F9 | QUIC 服务端停止/同端口重启后，新连接可用且不泄漏旧状态 | **部分**（仅 L） | 真实 Kwik loopback 的 stop/restart 同一个 UDP 端口释放旧 session 线程/socket；随后新连接 echo。**没有**“玩家在线时停服重启再登录”的 Minecraft 实机；5C 只做无玩家 RCON stop | [testing-phase4d-lifecycle.md](../testing-phase4d-lifecycle.md) §2；[testing-phase5d-projection.md](../testing-phase5d-projection.md) §10 |
| F10 | 客户端有 Mod 但目标未配置 Pin（`fallback_tcp=true`）→ 普通 TCP | **部分**（仅 A 纯决策） | `selectPin → USE_PLAIN_TCP_UNCONFIGURED`，记录 `NO_PIN`；之前无 pin 走普通 TCP 也是设计。**无 Minecraft 实机** | [testing-phase4e-pin.md](../testing-phase4e-pin.md) §1.3、§3.3；[testing-phase4f-compat.md](../testing-phase4f-compat.md) §5 |
| F11 | 其它配置组合/真实网络：`client.enabled=false`、`prefer_quic=false`、`fallback_tcp=false` 实机、防火墙静默丢 UDP、UDP 无监听且服务端无 Mod | **未测** | 4F 明示未做配置层与真实 Minecraft fallback 分支；故障代理只处理 UDP，不代理 TCP；无真实客户端网络阻断测试 | [testing-phase4f-compat.md](../testing-phase4f-compat.md) §5、§8；[testing.md](../testing.md) §3.4 |

策略不变量（代码/自动证据）：`Category.UNAVAILABLE` 才 `fallbackAllowed=true`；`SECURITY` 永不为 true；`QuicClientBridge` 的 `/3`、`/2` preflight 与 raw tunnel 仅在该标志为 true 时继续/回退；会话建立后不再回退（[QuicClientBridge.java](../../src/main/java/top/lsfstudio/quic/client/QuicClientBridge.java)、[testing-phase4f-compat.md](../testing-phase4f-compat.md) §5）。这只证明策略与已列场景；不等于所有配置组合或公网条件。

## 6. 代理、地址投影、Transfer 与其它边界（路线图 §1.4、§5F）

| ID | 项目 | 状态 | 当前现状 | 证据 |
|---|---|---|---|---|
| X1 | `server.project_remote_address` 默认值 | **支持**（默认保持 false） | opt-in；`.define("project_remote_address", false)`；默认不改变既有 loopback 语义 | [testing-phase5d-projection.md](../testing-phase5d-projection.md) §1.2、§4、§10 |
| X2 | `/2`、`/3` 的地址投影逻辑（`Connection.address` + getter HEAD） | **部分** | 7 个自动测试覆盖投影候选、真实 `Connection` 反射写入、one-shot handoff、context 关闭后回落、不投影普通 TCP/CLIENTBOUND；4b0cd2a 提交。**JUnit 不执行 Mixin 字节码变换；未在开启投影的真实 Youer 用真实客户端验证 `getRemoteAddress`/IP Ban/throttle/online-mode**；12-22 的 dedicated server smoke 未开启 projection，只证明启动不崩 | [testing-phase5d-projection.md](../testing-phase5d-projection.md) §3、§4、§10；[testing-phase5d-peer.md](../testing-phase5d-peer.md) §3–§4 |
| X3 | `/1` raw 的远端地址捕获/投影 | **不支持**（已知缺口） | `/1` handler 只有 `QuicStream`，Kwik 0.12.5 无 owner getter；没有 `LsfConnectionContext`/peer；地址仍 loopback。不能宣称所有 ALPN 路径都修复 | [testing-phase5d-peer.md](../testing-phase5d-peer.md) §5；[testing-phase5d-projection.md](../testing-phase5d-projection.md) §3.2 |
| X4 | raw 地址 API（`channel.remoteAddress()`、Spigot `getRawAddress`、事件 raw/real 地址等） | **不支持**（已知限制） | `channel.remoteAddress()` 仍是 `127.0.0.1:<backend 临时端口>`；只投影 logical `Connection.address` 与 ACTIVE 期间 `getRemoteAddress()`。`getLoggableAddress`/断连事件直接读 `address` 字段的路径、插件 raw 字段未覆盖；`haProxyAddress` 未写 | [testing-phase5d-projection.md](../testing-phase5d-projection.md) §3.3–§3.4；[phase5d-youer-remote-ip.md](../research/phase5d-youer-remote-ip.md) §3、§6 |
| X5 | `prevent-proxy-connections=true` | **不支持**（当前要求保持 false） | 默认投影关闭时 `hasJoinedServer` 的地址参数仍是 loopback，会被判作代理连接；即使开启投影也未实机验证。部署要求保持 `prevent-proxy-connections=false` | [testing.md](../testing.md) §12.1；[testing-phase5d-projection.md](../testing-phase5d-projection.md) §3.7；[README.md](../../README.md) 已知边界 |
| X6 | BungeeCord / Velocity / PROXY protocol / `PlayerHandshakeEvent` 等会重写 `Connection.address` 的代理配置 | **不支持**（未加固，直连应禁用） | 投影只在 context ACTIVE 时让 `getRemoteAddress()` 优先返回 peer；字段投影与后续写入的覆盖没有完整防护（字段直读、`getLoggableAddress`、断连事件等）；research 明确指出 `bungee=true` 可由客户端 hostName 自报 IP。生产 LSF 直连要求 `bungee=false`、不启用 Velocity/PROXY protocol、不让事件覆写地址；代码不检测/不拒绝这些组合 | [testing-phase5d-projection.md](../testing-phase5d-projection.md) §3.4；[phase5d-youer-remote-ip.md](../research/phase5d-youer-remote-ip.md) §6.2；[README.md](../../README.md) 已知边界 |
| X7 | 只转发 TCP 的代理（Velocity/BungeeCord/FRP 等）承载 LSF QUIC | **不支持**（设计边界） | TCP-only 代理不能转发 UDP/QUIC；需要 UDP 转发或直连 UDP 入口。Youer 的 Velocity 登录查询等未在实机验证 | [README.md](../../README.md) “已知边界与风险”；[testing-phase4f-compat.md](../testing-phase4f-compat.md) §8 |
| X8 | IPv6 IP Ban / 真实 IPv6 路径 | **不支持**（已知上游缺陷） | Youer `IpBanList.getIpFromAddress` 在 JDK 21 将 IPv6 解析成 `[2001` 之类错误键；未修复，IPv6 IP Ban 未验收。真实 IPv6 QUIC 路径也未测（只测 127.0.0.1 IPv4） | [phase5d-youer-remote-ip.md](../research/phase5d-youer-remote-ip.md) §3.2B；[testing-phase5d-projection.md](../testing-phase5d-projection.md) §3.3；[testing-phase5d-peer.md](../testing-phase5d-peer.md) §5 |
| X9 | Server Transfer | **未测** | 客户端 `ConnectScreen.startConnecting` 静态上覆盖 transfer 入口，但没有任何 Minecraft transfer 实机/自动测试；4F 明示未验证；README 仅称“路径上覆盖” | [testing.md](../testing.md) §12.3；[testing-phase4f-compat.md](../testing-phase4f-compat.md) §5；[research/baseline.md](../research/baseline.md)（transfer 入口分析，仅静态） |
| X10 | Kwik connection migration / NAT rebinding | **不支持**（默认禁用；开启时 fail-closed） | LSF 未设置 `tech.kwik.server.connection-migration.enabled`，默认 false；若 JVM 开启该属性，`/2`、`/3` 捕获 helper 抛错不生成可投影 context（不把初始地址当当前路径）；未实测开启后的完整行为 | [testing-phase5d-peer.md](../testing-phase5d-peer.md) §2；[phase5d-youer-remote-ip.md](../research/phase5d-youer-remote-ip.md) §2.2、§6.3 |
| X11 | 客户端自报 hostName / CustomPayload / X-Forwarded-For 篡改已捕获 peer | **部分**（仅自动） | 捕获仅来自 Kwik `ServerConnection.getInitialRemoteAddress()`；loopback 测试中故意放入伪造 `X-Forwarded-For`/`CLIENT_IP` 文本，peer 不变；不读登录字段。**真实 Bungee hostName / 插件事件重写与投影的对抗未实机**（见 X6） | [testing-phase5d-peer.md](../testing-phase5d-peer.md) §4.1；[testing-phase5d-projection.md](../testing-phase5d-projection.md) §1.1 |

**地址语义提醒（不是支持等级）**：`remoteAddress()` 是**服务端观察到的初始 UDP 源端点**，不是已认证账号身份，也不是不可伪造的最终用户 IP；NAT/CGNAT/VPN/QUIC 代理后会看到出口；Kwik `acceptEarlyData=true` 的 0-RTT 边界与迁移默认关闭不能忽略；UDP 源端口不能当玩家身份。详见 [testing-phase5d-peer.md](../testing-phase5d-peer.md) §0、[phase5d-youer-remote-ip.md](../research/phase5d-youer-remote-ip.md) §6.3。

## 7. 对照 5F 验收清单（路线图 §2.3）

| 验收项 | 当前结论 | 说明 |
|---|---|---|
| 支持环境列表有证据 | **部分** | Windows 11 客户端、Java 21、MC 1.21.1、NeoForge 21.1.264、Youer b85b26e0、Kwik 0.12.5 有证据；Linux 服务端 **未测**；普通 NeoForge 服务端仅 `/1`、`/2` offline；没有目标 Modpack 记录 |
| 目标 Modpack 通过 | **未测** | 没有任何真实 Modpack；全部实机只有 `lsf_quic`、0 插件、单玩家 loopback |
| 自定义 Payload 通过 | **部分** | 只有 CONFIGURATION 内置 CustomPayload 的双向分类日志 + 进服成功；无自定义 Mod channel、无 PLAY、无 payload 内容/大包往返 |
| 未知 Packet 策略明确 | **部分** | “未分类→S0 CONTROL、不进 BULK”已实现并由单测覆盖；**未知可选/必需能力的协商机制不存在**（未实现，不是已测行为） |
| 新旧客户端/服务端组合有结果 | **部分** | ALPN 子集模拟的 L 级组合有结果（C4/C5/C8/C9）；真实旧 Mod JAR × 新端、Minecraft 实机组合未测 |
| 不支持组合有明确错误或说明 | **部分** | Pin/SECURITY 有明确错误与不回退；ALPN 不匹配仅宽 `UNAVAILABLE`；同 ALPN 不兼容只有 codec 拒绝、无版本协商；Linux/其它版本/代理/无 Mod TCP 等尚无明确实机结论或错误 |

**结论：5F 现状盘点已列出边界，但 5F 验收未全部通过；上述“部分/未测/不支持”项不得被读作 1.0 已支持。**

## 8. 缺口与下一步实机矩阵（按优先级）

### 8.1 P0：阻断声明的前置项（5E 仍是主门）

1. **真实隔离环境 + 目标 Modpack 完整游玩**（5E-A）：独立 Youer 测试服/世界/端口/证书/Pin/配置、独立客户端实例与测试账号；用真实 PCL 客户端走 QUIC `/2` 与 `/3`，覆盖 Login / Configuration / Play / 移动 / 交互 / 实体 / 区块光照 / 容器 / 传送 / 自定义 Payload / 正常退出 / 异常断开 / 重启；记录客户端与服务端日志、截图、配置快照。**目前无任何记录。**
2. **真实代理与地址投影实机验收**（5E-C）：先在隔离 Youer 显式开启 `server.project_remote_address=true`，验证 `/2`、`/3` 的 `Connection.getRemoteAddress()`、`Player#getAddress/getIpAddress`、登录/断连事件、日志、IP Ban、connection-throttle、online-mode `hasJoinedServer`、至少一个真实 IP 插件；固定 `prevent-proxy-connections=false`；确认 `/1`、raw API、IPv6 Ban 仍是已知缺口。
3. **真实 TCP fallback / 安全降级**（5E-B）：隔离环境逐项跑 UDP 端口关闭 / UDP 出站阻断 / 黑洞超时 / ALPN 不匹配 / 服务端 QUIC 不可用 / Pin 错误 / previous 到期 / 当前 Pin 缺失或损坏 / `fallback_tcp=false` / 会话中途断开；同时核对用户可见结果、`failureKind`、`fallbackReason` 与服务端日志。
4. **公网/NAT/MTU/IPv6/网络切换**（5E-D）：不能用 4F 的 loopback 用户态代理代替。

### 8.2 平台、版本与兼容矩阵缺口

- **Linux 服务端**：在 Linux 上做 clean build、dedicated server 启动、真实客户端连接；记录 OS 与 JDK。当前无证据。
- **真实旧/新构建**：保留旧版与当前候选 JAR（或可复现构建），实机测试 `/1`、`/2`、`/3` 组合；当前只有 ALPN 子集模拟（L 级），不是旧 JAR 验收。
- **旧客户端 `/2` → 旧服务端 `/1`、新客户端 `/2` → 服务端 `/1`** 等未单列的组合按同一方式补跑；同时验证 C4/C5/C8 的失败类型与是否被上层按可回退处理。
- **配置层组合**：`client.enabled`、`prefer_quic`、`packet_aware`、`multi_stream`、`fallback_tcp`、`trusted_server_pins` 缺失/非法等；仍缺显式策略单测或实机（4F §5 已列为未验证）。
- **无 Mod TCP 客户端**：未装 LSF 的原版客户端（含原版 Java 客户端/PCL 原版配置）连有 LSF 服务端；再看有 LSF 客户端连无 LSF 服务端。
- **普通 NeoForge 服务端** `/3` 与 online-mode 补测；或明确在 1.0 支持声明中限定为仅 `/1`、`/2` offline dev 已验证。
- **其它平台/版本**（Linux 客户端、macOS、其它 Windows、其它 MC/NeoForge/Youer/Kwik/Java）：要么补测，要么在发布说明中显式标“未测/不支持”，不承诺。

### 8.3 协议与能力协商（需 6B 先定义，非本轮能补的事实）

- 在 `capability-negotiation.md` 中定义可选能力/必需能力的表示、未知可选能力忽略或禁用规则、未知必需能力拒绝、以及 Frame/初始化/能力版本与 Mod 版本解耦；当前**没有**能力字段，不能把 ALPN 行为说成完整能力协商。
- 决定是否引入结构化版本拒绝（目前 StreamInit 版本错误只 abort 该 Stream，无 REJECT）；为不兼容版本补自动与实机测试。
- 冻结跨 Stream 因果安全策略：当前 `S0/S1/S2` hot 链的单前驱依赖与 S0 保守分类是缓解，不是完整解决；未决依赖 fail-closed 已自动验证，但 S3/S4/epoch 与任意 Mod 流量未覆盖。
- 为 Spill / scheduler / coalescing 等本地功能建立能力标识与否决策略（如仍不协商，需写明两端配置一致要求）。

### 8.4 Mod 网络实机矩阵（最小起步）

对下列每个类别至少选一个**真实** Mod/组合，记录“Mod 名称 + 版本 + 加载器版本（NeoForge/Youer/Fabric 等）+ 客户端/服务端 Java 与操作系统 + JAR SHA-256 + 测试动作 + 客户端/服务端日志 + 截图 + 结果”：

- [ ] 注册并双向发送自定义 Payload 的 Mod：在 CONFIGURATION 与 PLAY 阶段分别测自定义 channel、内容字节一致、接近/超过大包阈值；验 `S0 CONTROL` 路由日志。
- [ ] 登录阶段扩展 Mod（登录事件/自定义握手）。
- [ ] Configuration 阶段扩展 Mod（配置数据/注册表同步/自定义 channel）。
- [ ] 高频实体同步 Mod（大量实体/粒子/生成/移除），对照 S3 ENTITY。
- [ ] 玩家移动同步 Mod（载具/高速位移/外部位置更新），对照 S1 REALTIME。
- [ ] 传送与维度切换 Mod（含下界/末地/跨维度传送的屏障与区块加载）。
- [ ] 大型包/地图/区块/光照 Mod（含大 payload 与区块生成压力；记录 TCP vs QUIC 条件）。
- [ ] 改变 `Connection`、`PacketEncoder`、`PacketDecoder`、Netty pipeline 的 Mod/插件（记录 handler 列表与安装顺序；确认是否触发已知风险）。
- [ ] 目标实际 Modpack（整套）完整游玩；每个组合只写真实观察到的结果，自动/loopback 结果不得填作“实机通过”。

### 8.5 收尾动作

- 在最终候选构建（记录 JAR 大小、SHA-256、提交）上重跑约 5E/5F 的实机矩阵，并将结果回填本文档对应行；未通过前保持“部分/未测/不支持”，不因其他阶段自动测试全绿而升级状态。
- 文档中所有“支持”的 1.0 公开声明都应复制本表的限定条件（同机 loopback、单玩家、仅 `lsf_quic`、0 插件、特定版本），并明确不支持项。
