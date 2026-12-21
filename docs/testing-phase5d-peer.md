# Phase 5D — LSF 侧初始 UDP remote endpoint 捕获与只读上下文暴露

- 任务：`task-38`（初始实现）与 `task-41`（task-40 复审跟进：补生产 handler 接线测试、澄清 remoteAddress 语义）。
- 分支 / worktree：`feature/p5d-peer-team` / `.worktrees/p5d-peer`。初始基线 `main=1dae497`；task-41 已先快进合并 `main=840de2f7f9aba48e9e96e59e9fa11a8b6246efc4`（已包含 `aa77441` 及 Phase5C/文档更新），follow-up 为追加提交。只在本 worktree 提交，未 push。
- 范围：只实现 LSF 服务端 `/2`（`lsf-quic/2` 单流 packet-aware）与 `/3`（`lsf-quic/3` 五流 packet-aware）的 **observed initial UDP remote endpoint 采集 + 只读上下文暴露**；没有做 Youer Mixin/地址投影，没有修改 Youer 源，没有启动 Minecraft/Youer，没有碰 25565。
- 结论：`ServerConnection.getInitialRemoteAddress()` 经 fail-closed helper 读入，成为对应 `LsfConnectionContext` 不可变的 `remoteAddress()`；task-41 已用 FakeConnection/FakeStream + 反射 + 真实 loopback backend 执行到生产 `handlePacketAwareStream` 和 `handleMultiStream -> startMultiSession` 接线（§3），不再只是测试 helper。`/1` raw tunnel 仍是残余（§5）。

## 0. 术语与安全语义（task-41 Low-2 澄清）

- **唯一准确称呼**：`remoteAddress()` 是 **server-observed initial UDP endpoint**（服务端观察到的初始 UDP 源端点）。它来自 Kwik `ServerConnection.getInitialRemoteAddress()`，即 Kwik 接收 UDP datagram 时由内核给出的 source IP + UDP source port。
- **它不是 authenticated remote identity，也不是“不可伪造身份”**。Kwik 0.12.5 服务端默认 `acceptEarlyData=true`（`ServerConnectionImpl.java:106`），0-RTT 路径可在 TLS 握手尚未完全确认前启动应用协议（同文件 `:576-592`）。所以本实现只把它作为服务端观察到的传输层源端点，**不作认证、账号身份、授权或不可伪造性声明**；当前 `remoteAddress()` 没有任何生产 consumer，仅作为只读数据供后续投影使用。
- 它“不是客户端自报字段”只说明 provenance：本补丁没有从 Minecraft `hostName`/登录字段/CustomPayload/LSF frame 读取该值；这不等于密码学身份认证。NAT/VPN/代理下它是可见网络路径的出口；启用 Kwik migration 时 initial 地址可能过期（本实现对此 fail closed，见 §2）。
- 代码 Javadoc（`LsfConnectionContext.remoteAddress()` 与 `QuicServerService.initialRemoteAddress`）及测试命名已按上述语义澄清，不再称 verified/authenticated/可信身份。

## 1. 实现摘要（task-38 改动；task-41 仅澄清 Javadoc，未改行为）

| 文件 / 位置 | 改动 |
|---|---|
| `src/main/java/top/lsfstudio/quic/connection/LsfConnectionContext.java:36-38,50-71` | `@Nullable private final InetSocketAddress remoteAddress` + 构造校验（非 null 必须是 resolved `InetSocketAddress`）；字段只在私有构造设置，没有 setter。Javadoc 明确 observed initial UDP endpoint 与 0-RTT 身份边界。 |
| 同上 `:84-111,115-140` | 原 `negotiating(...)` / `negotiatingMultiStream(...)` 工厂保留（remoteAddress=null，client/legacy 行为不变）；新增 server-only 重载，尾参为观测到的 `InetSocketAddress remoteAddress`，null 会 NPE。 |
| 同上 `:146-156` | 公共只读 `@Nullable public InetSocketAddress remoteAddress()`；Javadoc 说明只表示 server-observed initial UDP endpoint，非 authenticated/unforgeable identity（Kwik 0.12.5 acceptEarlyData=true 0-RTT 边界）。 |
| `src/main/java/top/lsfstudio/quic/server/QuicServerService.java:66-69,125-151` | package-private `static InetSocketAddress initialRemoteAddress(QuicConnection)`：Kwik migration JVM 属性 true 则 `IllegalStateException`（不返回可能过期的 initial）；否则必须是 `ServerConnection`，只调 `getInitialRemoteAddress()`；null/unresolved 均抛 `IllegalStateException`，无回退。Javadoc 明确 observed endpoint，不是身份。 |
| 同上 `:350-362` | `/1` raw handler 注释写明 API 边界：回调只有 `QuicStream`，Kwik 0.12.5 无 owner getter，不猜 loopback/客户端负载；保持原行为且不捕获 peer。 |
| 同上 `:419-497`（`handlePacketAwareStream`，`/2`） | 在创建 context 前 `initialRemoteAddress(connection)`，对 `LsfConnectionContext.negotiating(..., remoteAddress)` 传入；之后才 `registerServerBackend` + connect。缺 peer 进入原 catch → abort，无 context。 |
| 同上 `:502-660`（`handleMultiStream` 完成 5 个 `StreamInit` 后经 executor 调 `startMultiSession`，`/3`） | `startMultiSession(group)` 对 `group.connection()` 调一次 helper，`negotiatingMultiStream(..., remoteAddress)`；每 QUIC connection 一个 context/backend，五条逻辑流共享同一 peer。 |

数据流：`ServerConnectionImpl.initialClientAddress`（Kwik 从 UDP Initial 的 datagram source 取得）→ `QuicServerService.initialRemoteAddress(connection)` → `LsfConnectionContext.remoteAddress()`。后续 Youer 投影可从已有公共 `LsfPacketPipeline.context(channel)` 取 context；本轮不实现投影。

## 2. 边界与 fail-closed 行为

- **不是客户端自报**：没有从 `ClientIntentionPacket`/hostName、登录字段、CustomPayload 或新 LSF frame 读 IP 的代码；FakeConnection 的 `toString`/流内容不参与捕获。
- **普通 TCP 不继承**：context 只有经 `LsfConnectionContextRegistry.registerServerBackend(sourceEndpoint, context)` 的精确完整 loopback 端点 one-shot handoff 才会被 `LsfPacketPipeline.onChannelActive` 消费；没有按 IP 的全局 peer 查询，也没有把 peer 写到普通 TCP channel。未注册/端点不匹配的 loopback 端点 `takeServerBackend` 为 null；handoff 用过即删。
- **迁移**：Kwik 默认 disabled，LSF 未设置属性。若 `tech.kwik.server.connection-migration.enabled=true`，helper 抛 `IllegalStateException`（`/2`、`/3` 进入现有 catch abort），不把 initial 地址当当前路径。
- **resolved 校验**：`initialRemoteAddress` 与 context 构造均拒绝 null/unresolved，避免下游反查 DNS/误用。
- **`/1` 不变**：`handleStream(QuicStream)` 无控制流修改；raw path 不安装 context，`remoteAddress()` 对它不可用。

## 3. task-41：真实执行生产 `/2` `/3` 接线的测试

新增 `src/test/java/top/lsfstudio/quic/server/QuicServerServicePeerWiringTest.java`（2 个 `@Test`，使用与既有 `QuicServerServiceMultiStreamTest` 同风格的 `MethodHandles.privateLookupIn` 反射和隔离静态字段；不修改生产行为）：

| 测试 | 实际执行的生产接线与断言 |
|---|---|
| `productionPacketAwareHandlerRegistersItsContextWithTheFakeConnectionsPeer` | 启动一个真实 loopback `ServerSocket` 作为 Minecraft backend；把 FakeConnection 的 `remoteAddress` 设为非 loopback `203.0.113.17:42424`；另起线程经 MethodHandle 调用 **真实 `QuicServerService.handlePacketAwareStream(fakeConnection, fakeStream)`**。主线程 `accept()` 到 backend 连接后，以 accepted socket 的 remote 端点（恰好是 handler 绑定的 sourceEndpoint）调用真实 `LsfConnectionContextRegistry.takeServerBackend`，断言得到 active context：`mode=QUIC_PACKET_V2`、`targetHost=127.0.0.1`、`targetPort=backend 端口`、**`remoteAddress()` 就是 fake 的 `getInitialRemoteAddress()` 对象**（IP+port 均断言）。关闭 accepted 后等 handler 线程结束，再断言 context 已关闭、stream slot 归还、`BACKEND_SOCKETS` 为空。 |
| `productionMultiStreamHandlersShareOneContextCarryingTheFakeConnectionsPeer` | 用 FakeConnection（`remoteAddress=203.0.113.29:45454`）和 5 个 FakeStream，对真实 **`QuicServerService.handleMultiStream`** 喂入五个 StreamInit；handler 的 ready 回调真正把 **`startMultiSession`** 排到 test executor。主线程 accept 到该生产 session 建出的 backend 后，断言 registry 中的唯一 context：`mode=QUIC_MULTISTREAM_V2`、`targetHost=127.0.0.1`、`targetPort=backend 端口`、**`remoteAddress()` 是 fake 的 peer**、`streamRouter().manager().contexts().size()==5`；同时 group 满足 `group.streams().size()==5`、`group.connection()==fake`、1 个 group。关闭 accepted 后等 executor 结束，断言 context closed、group/group-slot 清理、slot 归还、backend socket 清空。 |

这两个测试补齐了 task-40 Medium-1：之前只测 `initialRemoteAddress` helper 与 context 工厂；现在 `/2` 和 `/3` 的生产 handler 真正执行，并断言注册给 handoff 的 context 的 `remoteAddress()`。它们仍**不**启动 Minecraft/Youer，也不做 `Connection.address` 投影。

## 4. 测试结果（真实执行）

### 4.1 Targeted

工作目录 `.worktrees/p5d-peer`，`JAVA_HOME=D:\lsfdc\IDE\jdk-21`，命令：

```powershell
.\gradlew.bat test --offline --console=plain `
  --tests 'top.lsfstudio.quic.server.QuicServerServicePeerWiringTest' `
  --tests 'top.lsfstudio.quic.server.QuicServerServiceRemotePeerTest' `
  --tests 'top.lsfstudio.quic.connection.LsfConnectionContextTest' `
  --tests 'top.lsfstudio.quic.connection.LsfMultiStreamAdapterTest' `
  --tests 'top.lsfstudio.quic.server.QuicServerServiceMultiStreamTest'
```

结果：**BUILD SUCCESSFUL in 31s**；JUnit XML **5 suites / 27 tests / 0 failures / 0 errors / 0 skipped**。

| Suite | tests | 覆盖 |
|---|---:|---|
| `QuicServerServicePeerWiringTest`（task-41 新增） | 2 | 真实执行生产 `/2`、`/3` handler 并检查 handoff context 的 peer |
| `QuicServerServiceRemotePeerTest`（task-38 新增） | 5 | helper 精确值/忽略 toString；非 ServerConnection/null/unresolved fail-closed；migration 属性 true fail-closed 后恢复；真实 Kwik loopback UDP/TLS pin `/2` callback 与 `/3` 五流 accept 读到同一客户端 UDP 端点 |
| `LsfConnectionContextTest`（修改 +1） | 8 | 旧工厂 null；server overload exact observed endpoint；unresolved/null 拒绝；只读/close 后不变；无关 loopback 不继承、handoff one-shot |
| `LsfMultiStreamAdapterTest`（修改 +1） | 5 | multi context overload 只读保留 exact endpoint；无 peer 的 legacy context 为 null |
| `QuicServerServiceMultiStreamTest`（既有；fake 适配） | 7 | FakeConnection 实现 ServerConnection 后，原 group/permit/handoff 测试全部通过 |

其他 fixture 说明（不影响生产）：未显式绑定本地地址的 Kwik client 的 `getLocalAddress()` 可为 wildcard，服务端实际观察值是具体 loopback；`QuicServerServiceRemotePeerTest.assertObservedPeerMatchesClient` 以同 port + concrete loopback 校验。`QuicClientTransport.connect()` 仅建本地 stream，真实 `/2` 测试先写负载使 peer-initiated callback 可投递；该负载故意包含伪造 `X-Forwarded-For`/`CLIENT_IP` 文本且不改变捕获结果。

### 4.2 Full

```powershell
.\gradlew.bat cleanTest test --offline --no-build-cache --console=plain
```

结果：**BUILD SUCCESSFUL in 1m 45s**；`build/test-results/test/TEST-*.xml` 汇总：

> **60 suites / 313 tests / 0 failures / 0 errors / 0 skipped**（suite time 合计 80.944 s）。

相对合入的 `main=840de2f` 已记录基线（59 suites / 311 tests）：task-41 新增 **1** 个测试类、**2** 个 `@Test`（均为 `QuicServerServicePeerWiringTest` 中真实执行生产 handler 的测试），既有 59 个 suite 全部通过。task-38 的初版增加（相对 1dae497 的 56/295）为 +1 suite、+7 tests：`QuicServerServiceRemotePeerTest` 5、`LsfConnectionContextTest` 1、`LsfMultiStreamAdapterTest` 1。

### 4.3 构建环境备注

- 新 worktree 没有主工作区 gitignored 的 `.research/local-maven` 时，`:createMinecraftArtifacts` 会尝试联网；本轮沿用既有做法把主工作区的 `.research/local-maven` 复制进本 worktree `.research/`（ignored，未提交），用 `--offline` 完成全部构建/测试。
- 全量测试会让既有 spill 测试重写被跟踪的 `docs/evidence/spill-load-test.log`、`docs/evidence/spill-long-running-test.log`、`docs/evidence/spill-multiplayer-test.log`；测试后已还原，不在提交内。

## 5. 残余与未覆盖（必须明确）

1. **`/1` raw tunnel 未捕获 remote endpoint**：`lsf-quic/1` handler 只拿 `QuicStream`，Kwik 0.12.5 无 owner getter；若补需 owner-aware primary handler + raw peer handoff（研究报告 §5.1(b)）。
2. **只做采集/暴露，未做 Youer 投影**：未改 `Connection.address`/`getRemoteAddress`/raw API，未新增 Youer Mixin；Youer IP Ban、`prevent-proxy-connections`、插件地址、raw getter 等仍待后续接入并验收。`remoteAddress()` 当前无生产 consumer。
3. **没有 Minecraft/Youer 实机**：未启动游戏/服务端、未碰 25565；真实 loopback 测试覆盖 Kwik callback 与 UDP/TLS pin 握手，以及反射调用的 QuicServerService 静态 handler + loopback TCP backend，不覆盖真实 Minecraft 登录、真实公网 NAT/多地址、`QuicServerService.start` 的完整 Minecraft 依赖路径。
4. **迁移 guard 只做 helper 单测**：未实际启用或测试 Kwik migration；当前默认 false 且 LSF 未设置该属性，开启时设计为 fail-closed（不提供 current path endpoint）。
5. **未覆盖 IPv6 真实 loopback 与非 loopback UDP 源**：unit 用 `203.0.113.9/17/29` 验证值传播；真实 UDP 测试为 IPv4 `127.0.0.1` loopback。
6. **0-RTT 语义边界**：Kwik `acceptEarlyData=true` 可用 0-RTT 前启动应用协议；本实现不作身份认证/不可伪造保证，详见 §0。
7. 未 push；提交仅在 `feature/p5d-peer-team`。
