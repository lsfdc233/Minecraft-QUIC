# Phase 5D — optional server-side 语义地址投影（Connection.address）

- 任务：`task-42`（Phase5D optional projection）。
- 分支 / worktree：`feature/p5d-projection-team` / `.worktrees/p5d-projection`，从 `main=09fd5c156ad1eec79781bf5014d5200dffacc354` 创建；只在本 worktree 提交，未 push。
- 基线阅读：`docs/research/phase5d-youer-remote-ip.md`（task-37，Youer 地址语义研究）与 `docs/testing-phase5d-peer.md`（task-38/41，LSF 侧 `LsfConnectionContext.remoteAddress()` 捕获）。
- 范围：独立 LSF Mod 内，仅对 **服务端 packet-aware `/2`、`/3`** 连接，把已有的 server-observed initial UDP endpoint 投影到 Minecraft/Youer `Connection` 的 logical semantic address；不改 Youer 源，不改 README 或 `docs/testing-phase4-final.md`，不启动游戏/Youer、不碰 25565。
- 结论：实现 + 7 个自动测试完成；targeted 与全量均通过。**未做真实 Minecraft/Youer 实机验收，Mixin 变换本身未被 JUnit 执行；`/1` raw、raw API、IPv6 IP Ban、Youer 代理转发覆盖后的字段直读均不在本次完成范围**（见 §3）。

## 1. 实现摘要

### 1.1 唯一数据源与判定（纯逻辑）

`src/main/java/top/lsfstudio/quic/connection/LsfAddressProjection.java`：

- `projectionCandidate(LsfConnectionContext)`（:48-57）是纯判定：仅当 context 非 null、`isActive()`、`!isClosed()`、`isPacketAware()`（即 `QUIC_PACKET_V2` 或 `QUIC_MULTISTREAM_V2`）且 `remoteAddress()` 非 null、已 resolved 时，原样返回该 `InetSocketAddress`（保留 IP 与 UDP 源端口）。`QUIC_TUNNEL_V1`（`/1` raw）、`TCP`、旧工厂的无 peer context、NEGOTIATING/CLOSED、无 peer 或 unresolved 全部返回 null。
- `observedRemoteAddress(Connection)`（:65-74）是 context lookup seam：要求 `connection.getDirection() == PacketFlow.SERVERBOUND`、channel 非 null，然后只读 `LsfPacketPipeline.context(channel)` 的 channel attribute，再套用 `projectionCandidate`。该 attribute 只由 `LsfPacketPipeline.install` 在消费一次性 handoff（`LsfConnectionContextRegistry.takeServerBackend` / `takeClientLoopback`）后设置；普通 TCP、未注册的 loopback、`/1` raw 都没有 context → 返回 null。**不读**客户端 hostName、登录字段、CustomPayload、任何自造 IP 字段；也不修改 Netty 物理 `channel.remoteAddress()`。
- `project(Connection)`（:83-99）只在拿到 candidate 后，通过缓存反射 `Connection.class.getDeclaredField("address")`（校验类型是 `SocketAddress`，`setAccessible(true)`）写入同一个 peer；失败时 `warnProjectionFailureOnce`（:147-154）只记一次 warn 并返回 false，**不抛异常、不破坏连接，保留原地址行为**。不写日志中的 peer IP（仅 context 存在与端口）。

### 1.2 Hook（最小 Mixin）

`src/main/java/top/lsfstudio/quic/mixin/ConnectionIntegrationMixin.java`：

| 位置 | 改动 |
|---|---|
| 既有 `Connection.channelActive` TAIL 注入（:34-45） | 先调用原有 `LsfPacketPipeline.onChannelActive(connection)` 消费 one-shot handoff、校验并激活 context；随后在同一 TAIL、首包读取之前调用 `LsfAddressProjection.project(connection)`。**没有新增 channelActive 注入点**，不依赖两个 Mixin 的优先级。 |
| 新增 `getRemoteAddress()Ljava/net/SocketAddress;` HEAD 注入（:54-68） | `cancellable = true, require = 0`：在 context 仍 ACTIVE 时，logical getter 直接返回同一个 observed peer。这样即使 Youer 的 bungee / Velocity / PlayerHandshakeEvent 之后改写 `connection.address` 字段，走 `getRemoteAddress()` 的 IP Ban、`canPlayerLogin`、连接节流、`hasJoinedServer` / `prevent-proxy-connections` 等逻辑读取仍是 peer。该方法缺失时仅跳过这个额外保护。context 关闭/断开后 getter 回落为原版读取 `address` 字段（若字段从未被覆盖，仍是 peer）。 |
| `lsfquic$projectRemoteAddressEnabled()`（:70-77） | 读取新配置 `server.project_remote_address`；配置尚未加载/读取异常时返回 false（fail-closed 到旧行为）。 |

`src/main/java/top/lsfstudio/quic/QuicConfig.java:32,93-95`：新增 `server.project_remote_address`，**默认 false（opt-in，复审 Medium-2 后改为 opt-in）**（在已启用 `server.packet_aware=true` 且流量走 `/2`/`/3` 时才生效）。设为 `true` 启用字段投影与 getter 覆盖；`false` 保持 5D 之前的 loopback 语义而无需关闭 packet-aware transport。

### 1.3 与 1.21.1 NeoForge、Youer 的兼容性（源对照）

对照了 NeoForge 21.1.264 的 `neoforge-21.1.264-sources.jar`（`net/minecraft/network/Connection.java`）与指定 Youer 工作树 `D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat`（b85b26e0，`projects/youer/.../net/minecraft/network/Connection.java`）：

| 成员 | NeoForge 1.21.1 | Youer b85b26e0 | 处理 |
|---|---|---|---|
| `address` | :91 `private SocketAddress address;` | :92 `public SocketAddress address;` | 名称/类型相同，仅可见性不同。因此不采用 `@Shadow` 字段（需适配可见性且缺失会在类加载期报错），改用 `getDeclaredField("address") + setAccessible` 的 guard；失败只降级。 |
| `channelActive(ChannelHandlerContext)` | :118-126（设置 channel/address，调 `ConnectionUtils.setConnection`） | :158-169（同样语义，另有 Spigot `preparing=false`） | 描述符相同；继续用既有那个 `@Inject` TAIL，不新增注入目标。 |
| `getRemoteAddress()` | :439-441 返回 `this.address` | :599-601 同样 | 描述符相同；新注入 `require=0`，缺失只跳过 getter 保护。 |
| `channel()` / `getDirection()` | :661-667 | 同等 public 方法 | 只用 public API；不读 Youer 独有的 `hostname`、`haProxyAddress` 等字段。 |

> 约束：只对 1.21.1 NeoForge / 指定 Youer 源做过对照；没有在其它版本或混淆映射下验证。Youer 的字段是 public 但 NeoForge 是 private；测试在 NeoForge 1.21.1 test classpath 的真实 `Connection` 类上执行了反射写（见 §4），不是只在 mock 上。

## 2. 数据流（实际代码路径）

```text
Kwik ServerConnection.getInitialRemoteAddress()  [Phase 5D peer 已实现：QuicServerService.initialRemoteAddress]
  → LsfConnectionContext.remoteAddress() (immutable; /2 single context 或 /3 整条 QUIC connection 共享)
  → LsfConnectionContextRegistry.registerServerBackend(sourceEndpoint, context)  [connect 前，完整 loopback 端点]
  → TCP backend 建连 → Connection.channelActive → 既有 TAIL:
       LsfPacketPipeline.onChannelActive(connection)
         → 只在 loopback endpoint 精确匹配时 takeServerBackend (one-shot)
         → install: CONTEXT_KEY attr + lsf_frame_in/out handlers
       LsfAddressProjection.project(connection)   [本改动，仅 serverbound 且 candidate≠null]
         → Connection.address := observed initial UDP endpoint（反射 guard）
  → 之后 Connection.getRemoteAddress(): 本改动的 HEAD 注入在 context ACTIVE 期间优先返回同一 peer
```

## 3. 安全边界与残余风险（不得过度宣称）

1. **无实机验收**：没有启动 Minecraft/Youer，没有用真实客户端验证 `/2`、`/3` 登录；没有实测 IP Ban、connection-throttle、`prevent-proxy-connections=true` 的 `hasJoinedServer` 参数或 Bukkit 事件。JUnit **不经过 Mixin 字节码变换**：它直接调用 `LsfAddressProjection` seam，并用真实 `Connection` 类 + `EmbeddedChannel` + 真实 `LsfPacketPipeline.onChannelActive` 的一次性 handoff 做契约测试。因此 “Mixin annotation 注入成功” 只有编译/代码审查，不是运行时证明。
2. **`/1` raw 未覆盖**：默认 raw tunnel 没有 `LsfConnectionContext`/远端 peer（Phase 5D peer 文档已声明）；本改动对 `/1` 无任何效果，地址仍是 loopback。普通 TCP（无 context）不变；客户端方向（CLIENTBOUND）永不投影。
3. **只覆盖 logical 语义地址**：`channel.remoteAddress()` 仍是 `127.0.0.1:<backend 临时端口>`；依赖它的 raw API（Spigot `Player#spigot().getRawAddress()`、`AsyncPlayerPreLoginEvent#getRawAddress()`、`PlayerLoginEvent#getRealAddress()` 等）**仍返回 loopback**。`haProxyAddress` 不写。本改动没有修 Youer `IpBanList.getIpFromAddress` 对 IPv6 的既有错误解析（`[2001`），IPv6 IP Ban 未验收/未修复。
4. **后续写入 `Connection.address` 的覆盖**：Youer 源码存在这些写入 —— `ServerHandshakePacketListenerImpl` 的 PlayerHandshakeEvent（:145）与 BungeeCord（:159）、`ServerLoginPacketListenerImpl` 的 Velocity（:396）、`ServerConnectionListener` 的 PROXY protocol（:146，channelActive 前/初始化期）。本改动让 context ACTIVE 期间的 `getRemoteAddress()` 固定返回 peer（逻辑读取点安全），但**没有**给 `getLoggableAddress`、`Connection.handleDisconnection` 的 PlayerConnectionCloseEvent（直接读 `this.address`）以及事件中的 raw 字段加 Mixin：若这些转发/事件把字段覆盖成伪造值，字段直读路径可能仍看到伪造值。生产 LSF 直连应保持 `bungee=false`、不启用 Velocity/PROXY protocol、不让 `PlayerHandshakeEvent` 改写地址；本实现不检测、也不启用这些配置，对开启它们的部署不作真实 IP 保证。
5. **观测端点不是身份**：`remoteAddress()` 是服务端在 QUIC 初始 datagram 观察到的 UDP 源端点（初始端点），不是已认证账号身份，也不可作抗多账号的身份证明；0-RTT（Kwik 默认 `acceptEarlyData=true`）与 NAT/VPN/代理语义边界沿用 research 报告。Kwik 连接迁移默认禁用；若 JVM 设 `tech.kwik.server.connection-migration.enabled=true`，上游 peer 捕获 helper 会 fail closed，因而不会产生可投影 context。端口是客户端 UDP 源端口，可能随 NAT 变化，不应拿来当 IP Ban 键（IP Ban 使用 IP）。
6. **反射 guard 的可访问性**：依赖 JDK 21 下 `Connection.address` 可被 `setAccessible(true)`（NeoForge 运行时未实测；本机 test classpath 的 unnamed module 成功）。若运行时模块封装/字段名/类型不符：只记一次 warn、字段不写；`getRemoteAddress` 的 HEAD 覆盖在 context ACTIVE 期间仍可返回 peer（若该注入成功）；再失败则完全退回原版 loopback 行为，不阻断连接。
7. **默认 opt-in（复审 Medium-2 后调整）**：`server.project_remote_address` 默认 **false**，不改变既有部署。启用 `packet_aware` 且走 `/2`/`/3` 的服务器如需真实远端语义，显式设 `server.project_remote_address=true` 并先在目标环境验证。**风险**：投影后 Youer connection-throttle 仅豁免 127.0.0.1，真实 IP/共享 NAT 的快速重连可能开始被 vanilla 节流拒绝；IP ban/whitelist/hasJoinedServer 也改读到投影值——这些未实机验证，因此默认关闭。该开关不改变 `/1` 或 TCP。

## 4. 自动测试

新增 `src/test/java/top/lsfstudio/quic/connection/LsfAddressProjectionTest.java`（1 suite / 7 `@Test`）：

| 测试 | 断言 / 覆盖 |
|---|---|
| `candidateRequiresActivePacketAwareContextWithObservedPeer` | null、legacy 无 peer、NEGOTIATING、CLOSED、`QUIC_TUNNEL_V1`、TCP 均返回 null；active `/2` 与 `/3` 返回**同一个** peer 对象。 |
| `candidateDefensivelyRejectsUnresolvedPeer` | 反射把 context 的 peer 改成 unresolved 后 candidate 仍拒绝（构造器之外的二道 guard）。 |
| `realHandoffInstallThenProjectionWorksForSingleAndMultiStreamContexts` | 用真实 `LsfConnectionContextRegistry.registerServerBackend` + 真实 `LsfPacketPipeline.onChannelActive`（`EmbeddedChannel` 覆写 `remoteAddress()` 为 loopback endpoint，pipeline 含 `splitter`/`prepender`）分别跑 `/2` 与 `/3`：context 被安装；`project()` 后真实 `Connection.getRemoteAddress() == peer`（IP 与 UDP port 精确相等）；`channel.remoteAddress()` 仍是 loopback endpoint 未变；`getLoggableAddress(true)` 读到 peer IP；关闭 channel 后 context 关闭、handoff 已消费。 |
| `ordinaryLoopbackConnectionWithoutMatchingHandoffIsNeverModified` | 注册了 endpoint A 的 pending handoff 时，另一个 loopback endpoint B 的普通连接不会取走它（pending 仍为 1）、无 context、`project()` false、原地址不变。 |
| `plainConnectionWithoutContextAndClientboundConnectionAreNeverProjected` | 无 context 的普通连接与即使 attr 被塞了 server context 的 CLIENTBOUND 连接都不投影/不返回 peer。 |
| `activeContextLookupWinsOverLaterAddressWritesAndStopsAfterClose` | 先投影，再模拟代理改写 `address` 为伪造值：`observedRemoteAddress()`（Mixin HEAD 使用的 seam）仍返回 peer；context close 后返回 null（getter 回落原版）。 |
| `projectionConfigIsAnEnabledServerOptOut` | `QuicConfig.SERVER_PROJECT_REMOTE_ADDRESS` path = `server.project_remote_address`，默认 `Boolean.FALSE`（opt-in；复审 Medium-2 后调整）。 |

### 4.1 实际执行结果

环境：工作目录 `.worktrees/p5d-projection`；`JAVA_HOME=D:\lsfdc\IDE\jdk-21`；把主工作区 gitignored 的 `.research/local-maven` 复制到本 worktree `.research/local-maven` 后离线构建（`.research/` 已 ignored，不提交）。

Targeted：

```powershell
.\gradlew.bat test --offline --console=plain --tests 'top.lsfstudio.quic.connection.LsfAddressProjectionTest'
```

结果：**BUILD SUCCESSFUL in 44s**；JUnit XML `TEST-top.lsfstudio.quic.connection.LsfAddressProjectionTest.xml`：**1 suite / 7 tests / 0 failures / 0 errors / 0 skipped**。

Full：

```powershell
.\gradlew.bat cleanTest test --offline --no-build-cache --console=plain
```

结果：**BUILD SUCCESSFUL in 1m 26s**；`build/test-results/test/TEST-*.xml` 汇总：**61 suites / 320 tests / 0 failures / 0 errors / 0 skipped**（suite time 合计 68.289 s）。相对 `main=09fd5c1` 已记录基线 60 suites / 313 tests：本任务新增 **1 suite / 7 tests**，其余 60 suites 全部通过。既有 spill 测试会改写被跟踪的 `docs/evidence/spill-*.log`；全量后已用 `git checkout --` 还原，不在提交内。

## 5. 文件清单

- `src/main/java/top/lsfstudio/quic/connection/LsfAddressProjection.java`（新增，纯判定 + serverbound lookup + 反射 guard 写入）
- `src/main/java/top/lsfstudio/quic/mixin/ConnectionIntegrationMixin.java`（既有 TAIL 后投影；新增 `require=0` 的 `getRemoteAddress` HEAD 覆盖；配置读取 guard）
- `src/main/java/top/lsfstudio/quic/QuicConfig.java`（新增 `server.project_remote_address`，默认 false（opt-in））
- `src/test/java/top/lsfstudio/quic/connection/LsfAddressProjectionTest.java`（新增，7 个测试）
- `docs/testing-phase5d-projection.md`（本文件）

未改：README、`docs/testing-phase4-final.md`、Youer 源码、其它既有文档；未 push；未碰 25565。

## 6. 下一步 / 未完成

- 隔离 Youer 实机：启用 `server.packet_aware`（`/2`）与 `multi_stream`（`/3`），在 server-observed peer 与 loopback 不同的真实路径下确认 `Connection.getRemoteAddress()`、连接节流、IP Ban（IPv4）、`prevent-proxy-connections=true` 的 `hasJoinedServer` 参数；补 `online-mode` 与代表插件验证。
- raw API 适配（`getRawAddress` / `getRealAddress` / `AsyncPlayerPreLoginEvent#getRawAddress`）与 direct-field 覆盖防护，属于后续独立任务；不可用本文件的结果宣称它们已修。
- `/1` raw peer 捕获与 handoff 仍是独立缺口（需要 owner-aware primary handler）；`/1` 当前不投影。
- 若上游把 `Connection.address` 改为不可反射访问或更名，本实现只降级（不会崩），但需按新版本补适配与回归。

## 10. 真实 dedicated server 启动 smoke（2026-12-22）

- 在包含 `LsfAddressProjection` / `ConnectionIntegrationMixin` 新 hook 的代码上运行 `gradlew runServer`（25570 offline）；日志证据 `docs/evidence/phase5d-projection-server-smoke.log`：`LSF QUIC Transport loaded`、`Done (1.057s)`、`LSF QUIC listening`，启动期间无 Mixin 注入/加载异常。
- 默认值经复审后改为 **false (opt-in)**：这次 smoke 的 `run/config` 未显式开启 projection，所以只验证“新 Mixin 类在真实 dedicated server 可加载、启动不崩溃”，**没有**验证 transformed `getRemoteAddress`/字段写实际生效、客户端进服地址、IP Ban/whitelist/throttle/online-mode。
- SIGINT 停止后 25570 free；25565 始终只由 PID 23540 监听。
