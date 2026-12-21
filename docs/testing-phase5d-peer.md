# Phase 5D — LSF 侧可信 remote peer 捕获与只读上下文暴露

- 任务：`task-38`（依据 `docs/research/phase5d-youer-remote-ip.md` 的最小实现）。
- 分支 / worktree：`feature/p5d-peer-team` / `.worktrees/p5d-peer`，基线 `main` = `1dae4973e32b1e0339bed525d8f4fd6a15c350c0`（task-37 报告已合入）。只在本 worktree 提交，未 push。
- 范围：只实现 LSF 服务端 `/2`（`lsf-quic/2` 单流 packet-aware）与 `/3`（`lsf-quic/3` 五流 packet-aware）的**可信 remote peer 采集 + 只读上下文暴露**；没有做 Youer Mixin/地址投影，没有修改 Youer 源，没有启动 Minecraft/Youer，没有碰 25565。
- 结论：`ServerConnection.getInitialRemoteAddress()` 被 fail-closed helper 读取后，成为对应 `LsfConnectionContext` 的不可变 `remoteAddress()`；`/1` raw tunnel 的 API 边界未变，明确列为残余（§4）。

## 1. 生产代码改动

共 2 个生产文件；未引入新依赖，未修改 README、`docs/testing-phase4.md`、Youer 源或既有协议的线上字节。

| 文件 / 位置 | 改动 |
|---|---|
| `src/main/java/top/lsfstudio/quic/connection/LsfConnectionContext.java:36-38,50-71` | 新增 `@Nullable private final InetSocketAddress remoteAddress` 和构造校验（非 null 时必须是 resolved `InetSocketAddress`）。字段只在私有构造设置，**没有 setter**。 |
| 同上 `:84-109,112-138` | 保留原 `negotiating(...)` / `negotiatingMultiStream(...)` 工厂（不传 peer 时为 null，客户端和旧调用不变）；新增只有服务端接入使用的重载，最后一个参数是已观测的 `InetSocketAddress remoteAddress`，传 null 会 NPE；client/多流诊断等旧调用全部不改签名。 |
| 同上 `:140-148` | 公共只读 getter `@Nullable public InetSocketAddress remoteAddress()`；注释明确：只表示 server-observed initial QUIC peer，client/legacy/unknown 为 null，绝不由 Minecraft 客户端字段填充。 |
| `src/main/java/top/lsfstudio/quic/server/QuicServerService.java:66-69,122-150` | 新增 package-private `static InetSocketAddress initialRemoteAddress(QuicConnection)`：若 JVM 属性 `tech.kwik.server.connection-migration.enabled` 为 true 立即失败（不返回可能过期的 initial 地址）；否则要求对象是 `tech.kwik.core.server.ServerConnection`，调用 `getInitialRemoteAddress()`，null/unresolved 均抛 `IllegalStateException`，**无回退**。 |
| 同上 `:345-358` | 为 `/1` raw handler 增加明确注释：回调只有 `QuicStream`，Kwik 0.12.5 的 `QuicStream` 无 owner/connection getter，故不尝试用 loopback socket/客户端负载近似；保持原行为，不捕获 peer。 |
| 同上 `:428-439`（`handlePacketAwareStream`，`/2`） | 在创建 context 前调用 `initialRemoteAddress(connection)`，把 peer 传入 `LsfConnectionContext.negotiating(..., remoteAddress)`；之后才注册 backend handoff 并 connect。缺 peer 走现有 catch，abort stream，不建立可被投影的 context。 |
| 同上 `:594-600`（`startMultiSession`，`/3`） | 对 `group.connection()` 调一次 helper，把同一个 peer 传入 `negotiatingMultiStream(..., remoteAddress)`；上下文仍每个 QUIC 连接唯一（五流共享 group/backend/context）。 |

数据流：`ServerConnectionImpl.initialClientAddress`（Kwik 从 UDP Initial 的 datagram source 取得，见研究 §2）→ `QuicServerService.initialRemoteAddress(connection)` → `LsfConnectionContext.remoteAddress()`。下游（后续 Youer Mixin 投影）通过既有公共 `LsfPacketPipeline.context(channel)` 取得挂在 valid LSF channel 上的 context，再读 `remoteAddress()`；**本轮不实现该投影**。

## 2. 边界与 fail-closed 行为

- **只信 Kwik 的服务端观察值**：没有引入任何从 `ClientIntentionPacket`/hostName、登录字段、CustomPayload 或新 LSF frame 读取“IP”的代码。`QuicStream` 内容完全不参与捕获。
- **普通 TCP 不继承**：context 只有经 `LsfConnectionContextRegistry.registerServerBackend(sourceEndpoint, context)` 的精确完整 loopback 端点 handoff 才会被 `LsfPacketPipeline.onChannelActive` 取走并安装；没有全局“按 IP 给 peer”的查询，也没有把 peer 写到普通 TCP channel 的代码。未注册的 loopback 端点 `takeServerBackend` 为 null，one-shot handoff 用过即删。
- **`/2` 与 `/3` 绑定正确**：`/2` 每个被接受的单流 context 携带其 owning QUIC connection 的 initial peer；`/3` 在 `startMultiSession(group)` 用 `group.connection()` 捕获一次，五流共享同一 context/peer。
- **迁移**：当前 Kwik 连接迁移默认 disabled，LSF 未设置该属性。若运维设置 `tech.kwik.server.connection-migration.enabled=true`，helper 以 `IllegalStateException` fail closed（`/2` `/3` 会进入现有 catch 并 abort），而不是把可能过期的 initial 地址暴露为当前 peer。此保护只针对 `/2` `/3`；`/1` 本来不提供 peer。
- **已 resolved 校验**：`initialRemoteAddress` 和 context 构造均拒绝 null/unresolved，避免下游拿到 `InetSocketAddress.createUnresolved(...)` 后反查 DNS 或误用。
- **raw `/1` 不变**：`handleStream(QuicStream)` 没有修改控制流；`remoteAddress()` 对它为 null（也没有 context 被安装）。将 `/1` 补齐需要为 primary ALPN 引入 owner-aware handler 和单独的 raw peer handoff，列为残余工作（§4）。

## 3. 测试结果（真实执行）

### 3.1 Targeted（最终一轮）

工作目录 `D:\lsfdc\Projects\Minecraft-QUIC\.worktrees\p5d-peer`；`JAVA_HOME=D:\lsfdc\IDE\jdk-21`：

```powershell
.\gradlew.bat test --offline --console=plain `
  --tests 'top.lsfstudio.quic.server.QuicServerServiceRemotePeerTest' `
  --tests 'top.lsfstudio.quic.connection.LsfConnectionContextTest' `
  --tests 'top.lsfstudio.quic.connection.LsfMultiStreamAdapterTest' `
  --tests 'top.lsfstudio.quic.server.QuicServerServiceMultiStreamTest'
```

结果：**BUILD SUCCESSFUL in 34s**；JUnit XML：**4 suites / 25 tests / 0 failures / 0 errors / 0 skipped**。

| Suite | tests | 主要断言 |
|---|---:|---|
| `QuicServerServiceRemotePeerTest`（新增） | 5 | 见下方覆盖表 |
| `LsfConnectionContextTest`（修改，新增 1） | 8 | 旧 factory remote=null；server overload 保留 exact peer；unresolved/null 拒绝；只读、close 后仍不可变；无关 loopback 端点不继承、handoff one-shot |
| `LsfMultiStreamAdapterTest`（修改，新增 1） | 5 | multi-stream server overload 暴露同一 exact peer，旧 helper 的 context 仍为 null |
| `QuicServerServiceMultiStreamTest`（既有；仅适配 fake） | 7 | fake 现同时实现 `QuicConnection` + `ServerConnection`，原生命周期/并发/handoff 测试全部仍通过 |

`QuicServerServiceRemotePeerTest` 的 5 个测试：

| 测试 | 验证 |
|---|---|
| `returnsTheExactServerObservedPeerAndIgnoresOtherConnectionStrings` | fake `ServerConnection` 返回 `203.0.113.9:54321`，helper 返回同一对象/IP/port，不采用其伪造 `toString` 或其它连接字段。 |
| `rejectsMissingServerEndpointAndDoesNotFallBackToOtherConnectionState` | 仅 `QuicConnection` 的 proxy、null remote、`createUnresolved(...)` 均抛 `IllegalStateException`；不退回 loopback/其它状态。 |
| `migrationPropertyFailsClosedBecauseInitialPeerMayNoLongerBeCurrent` | 临时把 Kwik migration 属性设为 true，helper 必须抛错；finally 恢复原值后正常返回 peer。 |
| `realLoopbackPacketAwarePeerMatchesClientUdpEndpointAndIgnoresStreamPayload` | **真实 Kwik loopback UDP/TLS + pin**：`/2` additional-protocol callback 实际拿到的 `QuicConnection` 是 `ServerConnection`。helper 读出的 peer 是客户端源 UDP 端口对应的 `127.0.0.1:<client-port>`，不是服务端 listener 端口；客户端在获得 callback 前已发送含伪造 `X-Forwarded-For`/`CLIENT_IP` 文本的流数据，捕获值不变。 |
| `realLoopbackMultiStreamCapturesOnePeerPerQuicConnectionAndSharesItAcrossAllFiveStreams` | **真实 Kwik loopback `/3`**：`connectMultiStream` 成功（manager READY）；五次 accept 均读到同一客户端 UDP peer，1 个 group / 5 个 streams。 |

测试实现注意（首轮真实 loopback 测试暴露的 fixture 假设，已修正，非生产缺陷）：

- 在显式未绑定的 Kwik 客户端上，`QuicClientConnection.getLocalAddress()` 可报告 wildcard（`0.0.0.0`/`::`），而服务端实际观察到具体 loopback IP。测试 helper `assertObservedPeerMatchesClient` 因此要求：服务端观察值不得是 any-local；client local 为 wildcard 时要求 server observed 为 loopback，**并且两端端口必须精确相等**；非 wildcard 时要求 IP 也精确相等。
- `QuicClientTransport.connect()` 只创建本地 stream；在未发送字节前不能假设 peer-initiated callback 已投递给 handler。`/2` 真实测试先写流负载，再等 callback；该负载中故意包含伪造 IP 文本。

### 3.2 Full（全量）

```powershell
.\gradlew.bat cleanTest test --offline --no-build-cache --console=plain
```

结果：**BUILD SUCCESSFUL in 1m 29s**；`build/test-results/test/TEST-*.xml` 汇总：

> **57 suites / 302 tests / 0 failures / 0 errors / 0 skipped**（suite time 合计 67.651 s）。

相对基线 `main=1dae497` 的既有记录（56 suites / 295 tests）：新增 **1** 个测试类、**7** 个 `@Test`（RemotePeer 5 + Context 1 + MultiStreamAdapter 1）。全量 57 个 suite 全部通过（含既有 56 个 suite）。

### 3.3 构建环境备注

- 新 worktree 初始不带主工作区 gitignored 的 `.research/local-maven`；第一次直接跑 Gradle 在 `:createMinecraftArtifacts` 尝试访问 `maven.neoforged.net` 超时失败（与代码无关）。按项目既有做法，把主工作区 `.research/local-maven` 复制到本 worktree 的 `.research/local-maven`（159,165,746 bytes，`git check-ignore` 确认 ignored，未进入提交），之后全部用 `--offline` 运行成功。未改主工作区的此镜像。
- 全量测试会让现有 spill 测试重写被跟踪的 `docs/evidence/spill-load-test.log`、`docs/evidence/spill-long-running-test.log`、`docs/evidence/spill-multiplayer-test.log`；运行后已 `git restore --source=HEAD --` 还原到基线，不在实现提交里。

## 4. 残余与未覆盖（必须明确）

1. **`/1` raw tunnel 未捕获 peer**：`lsf-quic/1` 的注册仍是 `Consumer<QuicStream>`；`QuicStream` 公共 API 无属主 connection getter。为了不猜 loopback socket/客户端字段，保留原行为，`remoteAddress()` 无对应 context（不存在于 raw path）。若要补齐，需按研究报告 §5.1(b)：primary handler 改 owner-aware，新增按完整 backend source endpoint 的 raw peer handoff 和 `LsfPacketPipeline` attr；本轮未做。
2. **只做采集与暴露，未做 Youer 投影**：没有修改 `Connection.address`/`getRemoteAddress`/raw API，没有新增 Youer Mixin；Youer 的实际 IP Ban、`prevent-proxy-connections`、插件地址与 raw getter 仍待后续接入后验收。本任务不声称这些业务语义已修复。
3. **没有 Minecraft/Youer 实机**：未启动游戏/服务端、未碰 25565；真实 loopback 测试只覆盖 Kwik 服务端 callback 与 UDP/TLS（pin）握手，不覆盖 Minecraft 登录、真实公网 NAT/多地址、服务端启动期 `QuicServerService.start` 的完整 Minecraft 依赖路径。
4. **迁移 guard 只做 helper 单测**：真实 Kwik connection migration 未启用/未测试；默认迁移 false 且 LSF 未设置该属性，开启时设计为 fail closed，而不是提供当前 path endpoint。
5. **未覆盖 IPv6 真实 loopback 与非 loopback UDP 源**：unit 用 `203.0.113.9:54321` 验证值传播；真实 UDP 测试是 IPv4 `127.0.0.1` loopback。IPv6 行为与非 loopback 网络需后续/实机验证。
6. 未 push；提交仅在 `feature/p5d-peer-team`。
