# Phase 5D — Youer 真实远端地址语义研究报告

- 任务：`task-37`（Phase5D Youer 真实远端 IP 语义只读研究）
- 日期：2026-12-22
- 性质：**只读源码/字节码研究，未启动游戏、未运行 Youer/Minecraft、未碰 25565，未改 Youer 源，未编译或运行补丁草案。** patch 均为草案，不是已实现/已验证代码。
- 研究分支：`feature/p5d-youer-research`，工作树 `.worktrees/p5d-youer`，从 `main=6a8d20c221815cf75a0b05e68c28b680db1ef586` 创建；唯一提交文件为本报告。
- Youer 研究基线：只使用指定工作树 `D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat`，HEAD `b85b26e060279efd8f26bcf751b7a59220c262b7`。开始时 `git status --short` 只有预存的 `M buildSrc/build.gradle`、`M settings.gradle`；本次没有触碰这两个文件或任何 Youer 文件。没有参考其他 Youer 工作树。
- 依赖证据：`tech.kwik:kwik:0.12.5` jar SHA-256 `3070F8B7709066957527093E5B3D995CC8B1EB5A0480D6CCDDA95959CD168AD9`；另对照既有只读解包源码 `.research/quic-researcher/src/` 与 `javap` 字节码，结论一致。

引用简写（后文的 `:行号` 均指向这些实际文件，不是上游同名版本）：

| 记号 | 路径 |
|---|---|
| **L** | `D:\lsfdc\Projects\Minecraft-QUIC\.worktrees\p5d-youer\src\main\java\top\lsfstudio\quic\` |
| **YP** | `D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat\projects\youer\src\main\java\` |
| **YR** | `D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat\src\main\java\` |
| **K** | `D:\lsfdc\Projects\Minecraft-QUIC\.research\quic-researcher\src\tech\kwik\core\`（Kwik 0.12.5 解包源码） |

## 0. 结论速查

| 问题 | 结论 |
|---|---|
| LSF 让 Youer 看到什么地址？ | 默认 `backend_address=127.0.0.1`；三种 ALPN 都把连接经本机 TCP 回注给普通 Minecraft 监听器，所以 Youer 的 `Connection.address` 与 `channel.remoteAddress()` 都是 **`127.0.0.1:<内核给 backend Socket 分配的本地临时端口>`**。它不是客户端的 UDP 端口，也不是 25565。详见 §1。 |
| 正确数据从哪里来？ | 服务端 QUIC 栈自己观察到的 UDP 对端端点。Kwik 0.12.5 的公开接口 `tech.kwik.core.server.ServerConnection#getInitialRemoteAddress()` 返回创建连接时保存的 `initialClientAddress`（`DatagramPacket.getSocketAddress()` 经 `RawPacket.peerAddress` 传入），即已与 TLS/QUIC 状态绑定的网络层对端，而不是任何 Minecraft 包里的自报字段。详见 §2。 |
| LSF 现在有把它带给 Youer 吗？ | 没有。`QuicServerService` 的 `handlePacketAwareStream` / `startMultiSession` 只把 `QuicConnection` 用于统计和生命周期；`LsfConnectionContext` 只有模式、目标后端 host/port 等字段，没有 remote endpoint；`LsfPacketPipeline` 只按 loopback source port 做 registry 查找。`/1` 的 legacy handler 连 `QuicConnection` 都没拿到。必须先补 LSF 侧。详见 §1、§5。 |
| 是否必须改 Youer 核心源码？ | **不必。** 推荐把采集放在 LSF（只有它拿得到 Kwik 连接对象），再由 LSF 的既有 server Mixin 或一个独立接入 Mod/Paper 内部 ChannelInitializer 钩子写入 Minecraft 的地址语义；这不需要改 Youer 仓库。若还要求 `PlayerLoginEvent.getRealAddress()` / Spigot `getRawAddress()` 也真实，纯公开事件不够，需要一个小型适配 Mixin（仍不是 Youer core patch）。若禁止任何 Mod Mixin，则可选 §5.2 的最小 Youer core patch 草案。**只改 Youer 而不改 LSF 不可能得到真实 IP**：Youer 的 TCP channel 里没有这个信息。 |
| 只改日志行不行？ | 不行。登录节流、在线模式 `hasJoinedServer`、IP Ban、`PlayerLoginEvent`、Bukkit `Player.getAddress()`、`ServerPlayer.getIpAddress()`、`PlayerConnectionCloseEvent` 等是不同读取点；至少要把同一个可信端点投影到 logical address 与 raw address 的全部入口。详见 §3、§4。 |
| 最大安全坑 | 客户端可以控制握手 `hostName`；`bungee=true` 时 Youer 会把它拆出来的 `split[1]` 写进 `connection.address`；Paper `PlayerHandshakeEvent` 可写 `socketAddressHostname`（插件可覆写）；PROXY protocol 信任 TCP 源发来的头部；Velocity 只有在受信代理+共享秘密配置正确时才可信。绝不能拿这些字段或新造一个“客户端上报 IP”字段作为 QUIC 真实 IP。也不能启用 `tech.kwik.server.connection-migration.enabled` 后仍把 `getInitialRemoteAddress()` 当“当前地址”。详见 §6。 |
| 特别提醒 | `IpBanList.getIpFromAddress()` 在 JDK 21 对 IPv6 会解析出错误字符串（例如 `[2001`）；这是与 loopback 注入独立的现有问题。IPv4 修好不代表 IPv6 Ban 可用；验收若覆盖 IPv6，需单独处理。详见 §3.2。 |

## 1. LSF 当前实际传递链：为什么 Youer 必然看到 loopback

### 1.1 服务端监听到回注

- `QuicServerService.start` 用 `server.getPort()` 作为 `backendPort`，`backendAddress = InetAddress.getByName(SERVER_BACKEND_ADDRESS)`（`Lserver/QuicServerService.java:148,164-165`）。`SERVER_BACKEND_ADDRESS` 的配置默认值是 `127.0.0.1`（`LQuicConfig.java:98-100`）。UDP QUIC 监听与 TCP Minecraft 监听在同一数字端口上并存，但协议不同；真正握手交给普通 TCP listener。
- `/1` 原始隧道：`handleStream(QuicStream)` 创建未显式 bind 的 `new Socket()` 并 `connect(new InetSocketAddress(backendAddress, backendPort))`（`Lserver/QuicServerService.java:317-366`，尤其是 332）。操作系统自动选择 `127.0.0.1:<临时源端口>`。该入口只拿到 `QuicStream`，没有 `QuicConnection` 参数（由 `start` 的 `.streamHandler(QuicServerService::handleStream)` 注册，`Lserver/QuicServerService.java:188`），而且 `QuicStream` 公共接口也没有返回所属 connection 的方法。
- `/2` 单流 packet-aware：`handlePacketAwareStream(connection, stream)` 创建 `LsfConnectionContext`（`Lserver/QuicServerService.java:390-395`），`backend.bind(new InetSocketAddress(backendAddress, 0))`（:401），记录 `sourceEndpoint = backend.getLocalSocketAddress()`（:403），在 **connect 之前** `registerServerBackend(sourceEndpoint, context)`（:406），再 `backend.connect(new InetSocketAddress(backendAddress, backendPort))`（:407）。
- `/3` 五流 packet-aware：`startMultiSession(group)` 为整个 QUIC connection 只建一个 backend Socket，流程同上（`Lserver/QuicServerService.java:541-614`；bind :560，sourceEndpoint :561，register :562，connect :563）。`group.connection()` 持有同一个 `QuicConnection`（`Lstream/LsfServerStreamGroup.java:30-51`）。每条 QUIC connection 一个 backend，五条流共享该 TCP channel。

`LsfConnectionContextRegistry` 的注释说明：这是按“完整的本地端点（地址+端口）”在 connect 前交给 Netty channel 的短命 handoff；仅按端口太弱（`Lconnection/LsfConnectionContextRegistry.java:8-15`）。`SERVER_BACKEND` map 的键是 `sourceEndpoint`（:18-19,33-40），并且 `register(...)` 强制 endpoint 必须是 loopback（:72-78）。因此默认配置下 Minecraft 看到的 `channel.remoteAddress()` 就是 `127.0.0.1:<backend 的临时源端口>`。

### 1.2 Youer 得到的具体对象

- TCP accept 的 child pipeline 由 `ServerConnectionListener.bind` 装配：`Connection.configureSerialization(...)`、`new Connection(PacketFlow.SERVERBOUND)`、`pending.add(connection)`、`configurePacketHandler`、`setListenerForServerboundHandshake(...)`（`YP/net/minecraft/server/network/ServerConnectionListener.java:116-166`）。没有 QUIC 身份；只有内核看到的 TCP peer。
- Netty 触发 `channelActive` 时，Youer 执行 `this.channel = ctx.channel(); this.address = this.channel.remoteAddress();`（`YP/net/minecraft/network/Connection.java:158-168`，关键 :161）。`getRemoteAddress()` 直接返回这个字段（:599-601）。`channel.remoteAddress()` 与 `address` 相同，均为 root 的 loopback 源端点。
- LSF 的 `ConnectionIntegrationMixin` 在 `Connection.channelActive` TAIL 调 `LsfPacketPipeline.onChannelActive`（`Lmixin/ConnectionIntegrationMixin.java:28-34`）；后者读 `channel.remoteAddress()` 为 loopback，再按这个完整端点从 `LsfConnectionContextRegistry` 取走 context，设置私有 `CONTEXT_KEY` 并插入帧适配 handler（`Lconnection/LsfPacketPipeline.java:91-117,119-140`）。`LsfPacketPipeline.context(Channel)` 可读取 attribute（:143-145），但 `LsfConnectionContext` 中没有 remote 字段（`Lconnection/LsfConnectionContext.java:30-42,73-94`）。

### 1.3 结果与端口语义

| 实际 QUIC 客户端 | 理想 remote endpoint | Youer `Connection.address` / `channel.remoteAddress()` |
|---|---|---|
| `203.0.113.9:54321`（UDP） | `203.0.113.9:54321` | `127.0.0.1:<backend 源临时端口>`（/2 每条流各一次，/3 每条 QUIC connection 一次，/1 每次 accept 一次） |
| 两条不同客户端或同一客户端两次连接 | 各自端点 | 都是 `127.0.0.1`，端口不同且随 OS 分配变化 |
| 原生 TCP 直连（没有走 LSF） | 原生 TCP 对端 | 本来正确；任何修复都必须保持它不变 |

因此，在默认配置下 Youer 得到的不是客户端真实地址，而是一个**每次桥接各不相同、无人能据此路由的本地 ephemeral endpoint**。任何只看 IP 的代码都会看到 loopback；任何比较完整 `InetSocketAddress` 的代码会看到不稳定的内部临时端口。`/2`/`/3` 即使客户端真实地址相同，端口也不同；不是原来的 UDP 源端口。正确实现应该原样保留从 QUIC 观察到的 IP + UDP 源端口，而不是拿 backend 端口冒充。

## 2. 正确地址语义的可信来源（Kwik 0.12.5 已核对）

### 2.1 API 与数据流

`QuicConnection` 公共接口本身没有地址 getter；服务端 callback 实际传入的对象是 `ServerConnectionImpl`，它实现了公开子接口 `tech.kwik.core.server.ServerConnection extends QuicConnection`：

```java
// Kserver/ServerConnection.java:26-30
public interface ServerConnection extends QuicConnection {
    InetAddress getInitialClientAddress();
    InetSocketAddress getInitialRemoteAddress();
}
```

`QuicServerTransport.Acceptor.createConnection(String, QuicConnection)` 的 `QuicConnection` 参数在 LSF server 端实际就是该实现（`Ltransport/QuicServerTransport.java:242-267`；`QuicServerService` 在 :195-216 注册 `/2` 和 `/3` 的 `ConnectionStreamHandler` 接收它）。Kwik 在 `handshakeFinished()` 中把 `this` 传给 `ApplicationProtocolRegistry.startApplicationProtocolConnection(negotiatedApplicationProtocol, this)`（`Kserver/impl/ServerConnectionImpl.java:314-350`），registry 再把同一个对象交给 factory.createConnection（`Kserver/impl/ApplicationProtocolRegistry.java:51-55`）。因此可安全写成 `if (connection instanceof ServerConnection server) { ... }`，对其它 `QuicConnection`（例如测试桩）应 **fail closed**，不能退回读自报字段。

服务端观察值的来源链（都是服务端网络栈，不经 Minecraft 负载）：

```text
DatagramSocket.receive(DatagramPacket)
  └─ receivedPacket.getSocketAddress()   // 内核给出的 UDP 源 IP:port
     Kreceive/AbstractReceiver.java:85-92
     RawPacket.peerAddress                Kreceive/RawPacket.java:38-45
       └─ ServerConnectorImpl.process(): rawPacket.getPeerAddress() -> clientAddress
          Kserver/impl/ServerConnectorImpl.java:225-232
          └─ processInitial(clientAddress, ...) -> createNewConnection(..., clientAddress, ...)
             Kserver/impl/ServerConnectorImpl.java:371-378,412-415
             └─ ServerConnectionImpl.initialClientAddress = clientAddress
                Kserver/impl/ServerConnectionImpl.java:134-142
                └─ getInitialRemoteAddress() 返回同一个 InetSocketAddress
                   Kserver/impl/ServerConnectionImpl.java:734-742
```

- `getInitialRemoteAddress()` 返回的是 `initialClientAddress` 本身（完整 IP+port），不是 `getHostName()`/reverse DNS，也不是 Minecraft `ClientIntentionPacket` 的 host/port 或任何登录字段。IP Ban/审计应以 IP 为准；需要完整端点时保留 UDP 源端口。
- 它标记的是 **QUIC 网络对端的初始路径地址**，意义不同于“玩家账号身份”或“无法伪造的最终用户家庭 IP”：NAT/VPN/反向代理下看到的是那些基础设施的出口；不要在未认证代理前声称看到了最终用户。

### 2.2 认证时机与迁移边界

- 对正常无 resumption 的握手，`handshakeFinished()` 才启动应用协议 factory；TLS/QUIC 密钥与对端处理已完成。Kwik 0.12.5 的 `acceptEarlyData=true`（`Kserver/impl/ServerConnectionImpl.java:106`），0-RTT 分支也可能在 `handshakeFinished()` 之前启动应用协议（同文件 :576-582）。Kwik 自身源码注释将 `initialClientAddress` 明确称为 “the initial client address (after handshake, clients can move to different address)”（:113-118）。所以正确表述是：**它是服务端在握手起点从 UDP datagram 观察到的对端地址；TLS 完成后才可把它视为已完成认证的 peer，0-RTT 恢复情形不能仅凭 source 地址替代身份验证。** LSF 没有配置 Kwik session resumption/early-data（`src/main/java` 中无对应代码），正常客户端走完成握手的路径；实现上仍不要把“已连接”误当“已认证”用于其它授权。
- 连接迁移：Kwik 只有在 JVM 系统属性 `tech.kwik.server.connection-migration.enabled=true` 时启用 `PathValidator`（`Kserver/impl/ServerConnectionImpl.java:195-196`）；默认是 **false**，且 `ServerConnectorImpl` 开启时会打印 “in development / SHOULD NOT be used on public networks” 的警告（`Kserver/impl/ServerConnectorImpl.java:163-166`）。LSF 源码没有设置这个属性（全 `src` 搜 `connection-migration` 为 0），所以当前应保持禁用。若未来开启迁移/地址切换，`getInitialRemoteAddress()` 仍只返回初始地址（字段注释与 getter 都是 initial），Kwik 0.12.5 的 `ServerConnection` 公共接口没有“当前已路径验证的 remote endpoint” getter；此时不能把 initial endpoint 当“当前地址”，要么保持迁移禁用，要么先设计带路径验证的当前地址 API/联动后续认证逻辑。

### 2.3 不能用什么作为可信源（先列结论，详见 §6）

- 不能：Minecraft `ClientIntentionPacket` 的 server address/hostName、BungeeCord 的 `split[1]`、登录用户名/UUID、CustomPayload 中的“真实 IP”、任何新造客户端上报字段。
- 有条件不可信：PROXY protocol 是 TCP 源自报（除非该入口只允许受控代理访问）；Velocity `readAddress` 只有在 `VelocityProxy.checkIntegrity` 且共享秘密/转发配置正确时可信；`PlayerHandshakeEvent.setSocketAddressHostname` 是服务端插件写入（不是客户端直接写），但插件若依据客户端头转发，会把不可信值带进来，且会覆盖我们的值。
- `QuicConnection` 的 Stream/Connection ID、本地 backend 临时端口、`LsfConnectionContext.id()` 都只是本地/连接标识，不是网络地址。

## 3. Youer 地址写入、读取与语义入口（精确到行）

### 3.1 `Connection.address` 的写入点（务必处理覆盖/优先级）

`address` 是 `public SocketAddress`，不止初始化时会写：

| 写入点 | 位置 | 含义 / 对 LSF 的影响 |
|---|---|---|
| 初始 `channelActive` | `YP/net/minecraft/network/Connection.java:158-168`（:161） | `address = channel.remoteAddress()` → LSF 默认就是 loopback ephemeral。 |
| Paper PROXY protocol | `YP/net/minecraft/server/network/ServerConnectionListener.java:133-160`（:146） | 读 HAProxy `message.sourceAddress()/sourcePort()` 后直接赋值。只在 `proxies.proxyProtocol=true` 时存在；信任 TCP 对端发来的头，启动还警告需防火墙（:106-108）。 |
| Paper `PlayerHandshakeEvent` | `YP/net/minecraft/server/network/ServerHandshakePacketListenerImpl.java:119-150`（:145） | `event.getSocketAddressHostname()!=null` 时改 `connection.address`（保留原 port）。这是插件侧覆盖入口。 |
| Spigot BungeeCord forwarding | 同文件 `:152-179`（:159） | `spigot.yml` 的 `bungee` 开启且 hostName 含 `\0` 字段时，用客户端可控的 `split[1]` 构造 `InetSocketAddress` 写 `connection.address`。**这就是客户端自报 IP 的典型入口，绝不能借用。** |
| Paper Velocity forwarding | `YP/net/minecraft/server/network/ServerLoginPacketListenerImpl.java:367-415`（:380-396） | 先 `VelocityProxy.checkIntegrity(buffer)`（:380），再 `connection.address = new InetSocketAddress(VelocityProxy.readAddress(buffer), port)`（:396）。仅在受信 Velocity 代理 + 正确 secret 下可信。 |

**实现后果：** 只在 `channelActive` 赋值一次，默认全关闭代理转发时多半能工作；但 `PlayerHandshakeEvent`、Bungee、Velocity、PROXY protocol 中任何后续写入都可能覆盖它。生产语义应让“LSF 已验证的 QUIC peer”成为优先级更高的权威值（例如单独字段，getter 优先返回），或者在 LSF 直连模式显式拒绝/禁用这些转发覆盖并 fail closed；不能脚踏两条信任链而无规则。

### 3.2 登录、IP Ban、白名单、prevent-proxy-connections 的实际调用链

#### A. 登录与地址检查顺序

1. TCP 首包由 `ServerHandshakePacketListenerImpl.handleIntention` 处理（`YP/net/minecraft/server/network/ServerHandshakePacketListenerImpl.java:39-73`）；随后 `beginLogin`（:75 起）。
2. **连接节流**：`beginLogin` 中 `InetAddress address = ((InetSocketAddress) this.connection.getRemoteAddress()).getAddress()`（:82），并明确跳过 loopback：`if (throttleTracker.containsKey(address) && !"127.0.0.1".equals(address.getHostAddress()) && now - throttleTracker.get(address) < connectionThrottle)`（:85）。**当前 LSF 让所有 QUIC 玩家变成 loopback，因此全部绕过连接节流。** 修复必须早于此处读取（`channelActive` TAIL 写入即可，因为此时尚未读首个包）。
3. 创建 `ServerLoginPacketListenerImpl`（同文件 :118），其 `verifyLoginAndFinishConnectionSetup` 调 `playerlist.canPlayerLogin(this.connection.getRemoteAddress(), profile)`（`YP/net/minecraft/server/network/ServerLoginPacketListenerImpl.java:229-259`，:233）。
4. 在线模式：`handleKey` 验证挑战后异步调用 `server.getSessionService().hasJoinedServer(s1, s, this.getAddress())`（同文件 :288-358，关键 :317）。这里的 `getAddress()` 正是 `prevent-proxy-connections` 的唯一地址读取点，见下。
5. 登录事件（在 `ServerLoginPacketListenerImpl` 更早的）`LoginHandler.callPlayerPreLoginEvents` 用 `connection.getRemoteAddress()` 作为 `AsyncPlayerPreLoginEvent.address`，用 `connection.channel.remoteAddress()` 作为 `rawAddress`（`YR/com/mohistmc/youer/bukkit/LoginHandler.java:39-55`，:47,52,54）；`PlayerPreLoginEvent` 用同一个 `address`（:64）。
6. `PlayerList.canPlayerLogin(SocketAddress, GameProfile)`（`YP/net/minecraft/server/players/PlayerList.java:666-735`）：构造 `ServerPlayer`（:688），取 `realAddress`（:693 见下），传地址给 `PlayerLoginEvent`（:697）；之后强制用户 Ban（:701-709）、白名单（:710-712 及 :1216-1234）、**IP Ban**（:713-722）、满员（:724-726）；触发事件（:729）。
7. `handleLoginAcknowledgement` 把连接切到 Configuration 并创建 `ServerConfigurationPacketListenerImpl`（`ServerLoginPacketListenerImpl.java:438-451`）；之后 `ServerPlayer.connection` 的 `ServerGamePacketListenerImpl` 一直用 `Connection` 的地址（`ServerGamePacketListenerImpl.java:2503-2505`）。

#### B. IP Ban 实际路径与当前错误

- 登录检查：`PlayerList.canPlayerLogin` 的 `this.getIpBans().isBanned(p_11257_)`（`PlayerList.java:713`）→ `IpBanList.isBanned(SocketAddress)`（`YP/net/minecraft/server/players/IpBanList.java:18-20`）→ `getIpFromAddress`（:33-43）把 `SocketAddress.toString()` 截成 IP 字符串 → `StoredUserList.contains` → map key。
- 当前 `p_11257_` 来自 `connection.getRemoteAddress()`，即 loopback：**IP Ban 查的是 `127.0.0.1`。** 后果：① 封禁一个通过 LSF 连接的玩家若走按玩家取 IP 的路径，会把 `127.0.0.1` 写进 `banned-ips.json`，所有 LSF 玩家（甚至本机其它连接）一起被拒；② 对某真实客户端 IP 预先设置的 ban 永远匹配不到经 LSF 的该玩家；③ 已有 loopback ban 会对所有桥接玩家生效。
- `/ban-ip <player>`：`BanIpCommands.banIpOrName` 用 `serverplayer.getIpAddress()`（`YP/net/minecraft/server/commands/BanIpCommands.java:44-54`，:50）。`ServerPlayer.getIpAddress()` 用 `connection.getRemoteAddress()` 的 `InetAddress`（`YP/net/minecraft/server/level/ServerPlayer.java:2248-2251`）。随后 `banIp` 把 `p_136541_` 写进 `IpBanList`（`BanIpCommands.java:57-64`），并按 `PlayerList.getPlayersWithAddress(p_136541_)` 踢人（同 :62,70-72）；后者逐个比较 `serverplayer.getIpAddress().equals(p_11283_)`（`PlayerList.java:1364-1373`）。当前会以 `127.0.0.1` 为键，命中所有经 LSF 的在线玩家。
- Bukkit 插件路径：`CraftPlayer.banIp(...)` 用 `this.getAddress().getAddress()` 写入 ban（`YR/org/bukkit/craftbukkit/entity/CraftPlayer.java:1808-1815`）；`getAddress()` 的源头也是 `ServerGamePacketListenerImpl.getRemoteAddress()` → `Connection.getRemoteAddress()`（`CraftPlayer.java:264-274`；`ServerGamePacketListenerImpl.java:2503-2505`）。
- **IPv6 独立缺陷（既有行为）：** `IpBanList.getIpFromAddress` 对整个 `toString()` 先按 `/` 截断再按**第一个 `:`** 截断（`IpBanList.java:33-43`）。本机 JDK 21 `jshell` 实测：`/127.0.0.1:54321` → `127.0.0.1`，但 `/[2001:db8:0:0:0:0:0:1]:54321` → `[2001`。因此即使给 `getRemoteAddress()` 注入正确 IPv6 QUIC 对端，内置 IP Ban 查询/写入的键也无法按 `2001:db8::1` 匹配。该问题需要独立修（建议用 `InetAddress` 的原始字节/规范化字符串并统一 add/get；不要混入本次最小地址投影补丁）。**IPv4 IP Ban 可通过修复逻辑地址恢复；IPv6 不要据此宣称已验收。**

#### C. whitelist（白名单）

- 这棵树里原生白名单是 **玩家资料白名单，不是 IP 白名单**：`PlayerList.isWhiteListed(GameProfile, PlayerLoginEvent)` 只看 `doWhiteList`、OP、`this.whitelist.contains(gameprofile)`（`YP/net/minecraft/server/players/PlayerList.java:1216-1234`）；`UserWhiteList.isWhiteListed(GameProfile)` 只查 profile（`YP/net/minecraft/server/players/UserWhiteList.java:18-20`），key 是 `GameProfile.getId()`（:27-29）。它不读地址，因此 loopback **不改变原生 whitelist 判定**，也谈不上“IP 白名单”。
- 按 IP 的 allowlist 只能来自第三方插件/自定义代码（本树没有找到内建 IP whitelist 实现）。这类插件通常读 `PlayerLoginEvent.getAddress()/getRealAddress()`、`AsyncPlayerPreLoginEvent` 或 `Player.getAddress()`。要让它正常工作，必须同时修 logical 与 raw（§3.3）；并且必须用插件实测，不能仅凭源码头文件宣称所有插件都正常。

#### D. `prevent-proxy-connections` 的明确行为

- 属性定义：`DedicatedServerProperties.preventProxyConnections = get("prevent-proxy-connections", false)`（`YP/net/minecraft/server/dedicated/DedicatedServerProperties.java:51`）；DedicatedServer 启动时 `setPreventProxyConnections(...)`（`DedicatedServer.java:160`），MinecraftServer getter/setter 在 `MinecraftServer.java:1878-1883`。全 Youer 源码对该值的业务读取只在 `ServerLoginPacketListenerImpl` 匿名 `getAddress()`：

```java
// YP/net/minecraft/server/network/ServerLoginPacketListenerImpl.java:351-357
private InetAddress getAddress() {
    SocketAddress socketaddress = ServerLoginPacketListenerImpl.this.connection.getRemoteAddress();
    return ServerLoginPacketListenerImpl.this.server.getPreventProxyConnections() && socketaddress instanceof InetSocketAddress
        ? ((InetSocketAddress)socketaddress).getAddress()
        : null;
}
```

- 这个返回值作为 `hasJoinedServer(username, serverHash, userIp)` 的第三个参数（同文件 :317）；Kwik/Youer 自己不比较，它随在线模式会话验证请求送往 session 服务。**当 `prevent-proxy-connections=true` 且 `online-mode=true` 时，当前经 LSF 的每次登录都会把 `127.0.0.1` 作为客户端 IP 提交，而不是真实对端 IP。** 因此该选项现在既不能实现预期的 IP 约束，还很可能让正常远端正版玩家被 session 服务拒绝（具体返回由外部服务决定，本次不联网实测）；`online-mode=false` 的 `handleHello` 分支根本不到这里，此选项不影响离线登录。
- 修复后该参数应该是 `InetSocketAddress` 的 IP（不含 port）且来自 QUIC 对端，`preventProxyConnections=false` 时仍必须返回 `null` 保持原契约。这里需要专门的 online-mode 真实验收；`prevent-proxy-connections=false` 的历史 smoke 不能证明它正常。

### 3.3 插件读取地址的全部实际入口（logical vs raw）

| 插件 API / 事件 | Youer 实现与来源 | 当前经 LSF 的结果 | 需要修哪一层 |
|---|---|---|---|
| `Player#getAddress()`（`YR/org/bukkit/entity/Player.java:245-251`） | `CraftPlayer.getAddress()`：`getHandle().connection.getRemoteAddress()` → `ServerGamePacketListenerImpl.getRemoteAddress()` → `Connection.getRemoteAddress()`（`CraftPlayer.java:264-274`；`ServerGamePacketListenerImpl.java:2503-2505`） | `127.0.0.1:<backend ephemeral>` | logical `Connection.getRemoteAddress()` |
| Spigot `player.spigot().getRawAddress()`（docs `Player.java:3502-3514` 明说 “regardless of whether it has been spoofed”） | `CraftPlayer$Spigot.getRawAddress()` → `ServerGamePacketListenerImpl.getRawAddress()` → `connection.channel.remoteAddress()`（`CraftPlayer.java:3353-3361`；`ServerGamePacketListenerImpl.java:2507-2516`） | `127.0.0.1:<backend ephemeral>` | **raw 读取点**；只改 `Connection.address` 不够 |
| `Player#getHAProxyAddress()`（Paper API `Player.java:253-260`） | `connection.connection.haProxyAddress`（`CraftPlayer.java:276-282`）；仅在 PROXY 头存在时填 | `null`（正确，不应把 QUIC peer 塞进这个“代理地址”字段） | 保持 null；由调用者用 `Player#getAddress()` |
| `AsyncPlayerPreLoginEvent#getAddress()` | `LoginHandler` :47 `connection.getRemoteAddress()` 的 InetAddress；构造 :54 | `127.0.0.1` | logical；在事件触发前修 |
| `AsyncPlayerPreLoginEvent#getRawAddress()`（API `YR/org/bukkit/event/player/AsyncPlayerPreLoginEvent.java:270-277`） | `LoginHandler` :52 `connection.channel.remoteAddress()` | `127.0.0.1` | **raw** |
| `PlayerPreLoginEvent#getAddress()`（API `PlayerPreLoginEvent.java:154-162`） | `LoginHandler` :64 使用上面的 logical `address` | `127.0.0.1` | logical |
| `PlayerLoginEvent#getAddress()`（API `PlayerLoginEvent.java:197-208`） | `PlayerList.canPlayerLogin` 的 `p_11257_` 参数，即 `connection.getRemoteAddress()`（`PlayerList.java:666,697`） | `127.0.0.1` | logical（传给 `canPlayerLogin` 前） |
| `PlayerLoginEvent#getRealAddress()`（API `PlayerLoginEvent.java:210-220`） | `PlayerList.java:693`：`handleR.connection.channel.remoteAddress()`（`handleR` 是当前 login handler） | `127.0.0.1` | **raw** |
| `PlayerConnectionCloseEvent.address` | `Connection.handleDisconnection` 中 `((InetSocketAddress) this.address).getAddress()` 两处（`Connection.java:830-848`，:836,:846） | `127.0.0.1` | 直接读 `this.address`；要改为有效地址 getter（或在 channelActive 时写入） |
| `ServerPlayer#getIpAddress()`（命令/内部审计） | `connection.getRemoteAddress()`（`ServerPlayer.java:2248-2251`） | `127.0.0.1` | logical |
| 日志/异常/断线 | `Connection.getLoggableAddress` 读 `this.address`（`Connection.java:603-609`）；调用如 `ServerLoginPacketListenerImpl.getUserName` :173-176、`PlayerList` :221、`ServerConnectionListener` :237、`Connection` :297 | `127.0.0.1` / `IP hidden` | 直接读 `this.address`；要统一用有效地址 |
| `Connection.handleDisconnection` 以外的 `connection.address` 直读 | 全 `YP` 搜 `.address` 仅上述写点与 `Connection.java` 内读；`ServerHandshake...:124` 用字段取 `hostnameOfRemote` 给 `PlayerHandshakeEvent` | loopback 字符串 | 若插件需要该 event 的 `hostname` 为真实地址，也要改为有效 getter |

补充：`Connection.getLoggableAddress` 只是展示层，修它不等于修语义；`getRawRemoteAddress` / `getRawAddress` 明确承诺的是原始连接地址。对 LSF，本质上“原始连接”是内部 loopback 承载，但管理员/插件的安全与审计意图是 QUIC peer，故本报告建议 raw API 对 LSF 已验证连接也返回同一 QUIC peer，而对普通 TCP/Bungee 连接保持原语义。

### 3.4 当前 loopback 对其它行为的附带影响

- 连接节流对 `127.0.0.1` 无条件跳过（`ServerHandshakePacketListenerImpl.java:85`）：**所有经 LSF 的连接目前绕过 throttle**。修复逻辑地址后才会正常施加；必须检查修补时机在第一个包处理前。
- 登录日志、异常日志、`/youer showp` 等输出 loopback（例如 `YR/com/mohistmc/youer/commands/YouerCommand.java:256,259` 经 `Player.getAddress()`；`GlobalVariableSystem.java:54-55` 等也读取 `Player.getAddress()`）。
- `PlayerAPI.getRemoteAddress(Player)` / `getModlist` 按 `SocketAddress` 存 `modlist`（`YR/com/mohistmc/youer/api/PlayerAPI.java:20,40-70`），`PlayerEventDispatcher` 移除时也按该地址（:74）：当前键为临时 loopback endpoint；连接重建/端口变化不连续，修复后为真实 peer endpoint。它不是 `Player.getAddress()` 之外的独立可信来源，应跟随同一 `Connection.getRemoteAddress()`。
- 任何按 IP 做地理位置、防小号、登录节流、审计、封禁的第三方插件都会同样偏移；本树无法穷举插件，必须做代表性插件验收。

## 4. 可行方案与是否真的要改 Youer core

### 4.1 先确定责任边界

1. **真实端点的采集只能发生在 LSF 服务端接受 QUIC 的位置。** Youer 只从 loopback TCP 拿到字节；它无法从 TCP 四元组恢复 QUIC UDP 对端，也没有公共 API 从 `QuicStream` 找 `QuicConnection`（`javap tech.kwik.core.QuicStream` 仅 stream I/O、方向和 reset 方法）。在 Youer 里新增任何启发式（例如按源端口查表）都缺少可信数据，只会得到 loopback。
2. **核心责任是把可信端点投影到 Minecraft/Youer 的语义地址。** 建议使用单一 `verifiedRemoteAddress` 真值：从 LSF context/attribute 读出，在第一个登录包处理前对 `Connection` 生效；不要分别修日志、/ban-ip、事件时各取一套来源。
3. **先覆盖哪个 ALPN 要明确。** `/2` 与 `/3` 的 `QuicConnection` 已在 handler 中，最小接入只需把 `ServerConnection.getInitialRemoteAddress()` 带到 context。`/1`（默认配置下的 Phase 1 raw tunnel）目前连 connection 都拿不到，必须额外改 transport 调用形态与 peer handoff；不能因为 `/2` `/3` 修好就宣布所有模式验收完成。

### 4.2 推荐：LSF 提供可信托管端点 + 独立接入 Mod 消费（不改 Youer 源）

本仓库已经是在 NeoForge/Youer 上使用 Mixin 的独立 Mod（`ConnectionIntegrationMixin` 已在 Youer server 运行时生效）。因此无需维护 Youer 源码分支也能完成：

- **LSF 负责：** 用 `ServerConnection#getInitialRemoteAddress()` 抓 peer（只允许服务端 QUIC 接受路径）；把 peer 和对应 `LsfConnectionContext`/channel 绑定；提供只读 lookup（只对 LSF 验证过的 channel 返回，例如 `LsfPacketPipeline.verifiedRemoteAddress(Channel)` 或 `LsfConnectionContext.remoteAddress()`）。同时处理 `/1` 的 owner-aware handler 与 raw peer handoff。
- **Youer 侧适配 Mod 负责：** 在现有 `ConnectionIntegrationMixin` 的 `Connection.channelActive` TAIL 之后（或在 `LsfPacketPipeline.onChannelActive` 内部，计时点必须早于首包），从 LSF context 拿到 peer，并让 `Connection.getRemoteAddress()` 返回它。该 TAIL 在 `Connection.address = channel.remoteAddress()`（:161）之后、`handleIntention` 之前执行，所以能修正连接节流与 `hasJoinedServer`。
- **要覆盖 raw API：** 仅凭公开事件/普通 Bukkit 插件 API 不够。可在同一个 Mod 里对 3 个 raw 读取点做小 Mixin（`ServerGamePacketListenerImpl.getRawAddress`、`LoginHandler` 的 `rawAddress`、`PlayerList` 的 `realAddress`，见 §3.3），或者采用 §5.2 的 Youer 核心 API 让其读“已验证端点优先”。这仍是独立 Mod 自己的兼容代码，不是修改 Youer 仓库。
- **可选的无 Mixin 接入钩子：** Paper 有 `ChannelInitializeListenerHolder.addListener(key, listener)`（`YR/io/papermc/paper/network/ChannelInitializeListenerHolder.java:40-42,68-71`），在 `ServerConnectionListener:166` 被调用。独立接入层可在此给 channel pipeline 末尾加一个 `ChannelInboundHandler`，其 `channelActive` 在 `packet_handler` 的 `Connection.channelActive` 返回之后读取 LSF attribute 并写 `Connection.address`。限制：该 API 的文档明确是 “not officially supported ... no guarantees”（`YR/io/papermc/paper/network/ChannelInitializeListener.java:6-14`），只能作为 Youer 版本锁定的兼容路径；它无法让 `channel.remoteAddress()` 变成真实地址，也不天然防后续代理字段覆盖，故本报告只把它列为备选。

**结论：** 如果允许独立 Mod/兼容 Mixin（当前项目已如此），**不需要 Youer 核心补丁**。但需要 LSF 自身的小改动 + 一个明确的 Youer 适配层；仅装一个不改 LSF 的第三方 Mod 无法拿到 Kwik remote endpoint，不能凭空完成。

### 4.3 备选：最小 Youer core patch（仅当产品不接受 Mod Mixin 时）

可在 Youer 增加一个通用的“已验证传输对端地址”入口：transport 适配器在 channelActive 后设置，`Connection.getRemoteAddress()` 优先返回它，并新增 raw getter 供三处 raw API 使用。完整草案见 §5.2。注意：

- 这仍需 LSF 适配器把 `ServerConnection.getInitialRemoteAddress()` 的结果传进来；核心本身不会知道 QUIC 对端。
- 核心补丁应保持普通 TCP、Bungee/Velocity/PROXY 的旧行为：只有 `verifiedRemoteAddress != null` 时改变结果。Bungee 的 spoof 地址不应同时覆盖已验证传输对端；若管理员确实要用代理转发，必须把“受信代理提供的地址”作为另一条显式策略并完成验证，不能默默混用。
- 若 Phase5E 的“优先独立 Mod、只有无法解决才改核心”是硬约束，本路线不是首选；推荐先完成 §5.1 + Mod 适配并用测试证明。

### 4.4 已考虑但不推荐的“网络接入层”办法

| 办法 | 为何不够/不安全 |
|---|---|
| 让 LSF bridge 伪造 HAProxy PROXY protocol 头，改开 `proxies.proxyProtocol=true` | 能让 `ServerConnectionListener:146` 改写 `connection.address`，但 ① 该头对任何能连普通 TCP 的源都信任，Paper 自己在 `:106-108` 警告要防火墙；为 LSF 全局打开会把原生 TCP 入口也暴露在伪造 PROXY 头的风险中；② `channel.remoteAddress()`/raw API 仍是 loopback；③ 仍需 LSF 生成可信头防止客户端注入，只是更绕。除非作为受控回环信任边界、并只对 bridge 流量可信处理，否则不推荐。 |
| 用 BungeeCord 的 `hostName` 三段式转发真实 IP | 源数据是客户端可写的 server address 字符串（`ServerHandshakePacketListenerImpl.java:153-159` 的 `split[1]`）。这会直接产生“客户端自报 IP 绕过 Ban/白名单”的漏洞，绝不能作为 QUIC 地址来源。 |
| 用 Velocity modern forwarding 的 `readAddress` | 需要在 `handleCustomQueryPacket` 之后且通过 `VelocityProxy.checkIntegrity`（:380），只应在真正的受信 Velocity 代理 + 共享 secret 下使用；经 LSF 的直连玩家没有这种代理，客户端可乱填。它覆盖的是逻辑 `connection.address`，raw 仍不对。 |
| 另起一个透明代理/TUN/以客户端源 IP 连接 25565 | 需要 OS 特权/路由改造，跨平台不可移植，且在 Windows 单机服务部署不现实；没有必要在已有 QUIC 端点上绕这一圈。 |
| 新建客户端 `CLIENT_IP` packet / 让客户端“声明”IP | 任何客户端都能伪造，违背验收的安全边界。LSF 帧只应传 Minecraft 字节；不要为地址新增可被伪造的协议字段。 |

## 5. 最小 patch 草案（未编译、仅锚点与代码方向）

> 以下是可供实现的草案。不得把本节当作已应用 patch：本次按要求没有修改任何源码，也没有跑编译/测试。

### 5.1 LSF 必需改动（必须先做）

#### (a) `/2`、`/3`：从 `ServerConnection` 取可信 peer

在 `QuicServerService` 添加 fail-closed helper（导入 `tech.kwik.core.server.ServerConnection`）：

```java
private static InetSocketAddress verifiedPeer(QuicConnection connection) {
    if (!(connection instanceof ServerConnection server)) {
        throw new IllegalStateException("QUIC server connection does not expose ServerConnection");
    }
    InetSocketAddress peer = server.getInitialRemoteAddress();
    if (peer == null || peer.getAddress() == null) {
        throw new IllegalStateException("QUIC connection has no observed remote endpoint");
    }
    return peer;
}
```

然后：

- 在 `LsfConnectionContext` 增加不可变字段 `private final InetSocketAddress remoteAddress;`（可空仅用于旧测试/客户端；server 路径要求非空），在工厂 `LsfConnectionContext.negotiating(...)` 与 `negotiatingMultiStream(...)` 增加带 peer 的重载/参数，并提供 `public InetSocketAddress remoteAddress()`。原有大量单元测试调用（见 `src/test`）可保留旧重载；但服务端不得用空值走默认通路。
- `Lserver/QuicServerService.java:390-395`（`/2`）：在 `LsfConnectionContext.negotiating(...)` 前取 `InetSocketAddress peer = verifiedPeer(connection);` 并传入；抓取/校验在 `backend.connect`（:407）与 `registerServerBackend`（:406）之前完成。失败就 abort，不建立后续可被误认的 loopback 连接。
- `Lserver/QuicServerService.java:552-555`（`/3`）：用 `verifiedPeer(group.connection())`（`group.connection()` 见 `Lstream/LsfServerStreamGroup.java:49-51`）并传入 `negotiatingMultiStream(...)`；一个 QUIC 连接一个 peer，五条流共享，不能每条流各取一个不同值。
- `Lmixin/ConnectionIntegrationMixin.java:28-34` 调用 `LsfPacketPipeline.onChannelActive(Connection)`，后者在 `install(...)` 成功后已有 context。可加：

```java
// LsfPacketPipeline
private static final AttributeKey<InetSocketAddress> VERIFIED_PEER =
        AttributeKey.valueOf("lsf_quic:verified_peer");

public static /*@Nullable*/ InetSocketAddress verifiedRemoteAddress(Channel channel) {
    return channel == null ? null : channel.attr(VERIFIED_PEER).get();
}
```
并在 `install(channel, context)`（`:136` 设置 CONTEXT_KEY 的同一处）写入 `channel.attr(VERIFIED_PEER).set(context.remoteAddress())`。只有 `install` 验证过 context 活跃、channel 是通过 LSF registry 的 handoff 后才设置；普通的本地连接、非 LSF 的 loopback 连接都取不到值。`context.close()` 时 attribute 的生命周期随 channel 关闭；若 context 在 channel 使用期间被 close，getter 也应检查 `context.isActive()/!isClosed()`。

#### (b) `/1` raw tunnel：必须改成 owner-aware，不能漏掉默认模式

现状 `Lserver/QuicServerService.java:188` 把 `QuicServerService::handleStream` 传给只接受 `Consumer<QuicStream>` 的 primary ALPN；`QuicServerTransport.Builder` 的 primary 注册路径（`:271-333,423-439`）没有 `Connection` 参数。建议最小结构：

1. 为 primary ALPN 增加/使用 `ConnectionStreamHandler` 重载，`QuicServerService.start` 改注册 `(connection, stream) -> handleStream(connection, stream)`；legacy `Consumer<QuicStream>` 可保留给旧单测。注意 `QuicServerTransport.Acceptor` 已同时支持两种 handler（`:209-267`）。
2. `handleStream` 进入后先 `verifiedPeer(connection)`；显式 `backend.bind(new InetSocketAddress(backendAddress, 0))`，在 connect 前取得 `sourceEndpoint` 并注册到新的 raw peer handoff（`sourceEndpoint -> peer`，键同样必须是完整 loopback 端点；可和现有 `LsfConnectionContextRegistry` 并列或泛化为 `ServerBackendHandoff` record）。connect 失败/关闭的 `finally` 必须 remove，`cleanupResources`（`QuicServerService.java:282-315`）要清空。
3. `LsfPacketPipeline.onChannelActive`（`:91-117`）：现有 `SERVER_BACKEND` context 查找仅对 packet-aware 生效；raw 没有 context，需要按同一 loopback `channel.remoteAddress()` 取 raw peer handoff。把 peer 写进 `VERIFIED_PEER` attribute（或者一个不安装 `lsf_frame_in/out` 的通用 `LsfVerifiedPeer` attr）。不要为了 raw 而误装 packet-aware 的 frame handler。
4. 独立 Mod 的语义适配只消费 `verifiedRemoteAddress(channel)`；对于 raw 也能拿到 peer。

**为什么不能只改一行：** 若只给 `/2`/`/3` 加 peer，默认 `packet_aware=false` 的 `/1` 依然 loopback；若只改 `Connection.address` 而不做 raw peer handoff，`/1` 仍无从得知。以上是覆盖全部三个 ALPN 的最小结构方向。

#### (c) 独立 Mod/Youer 接入层的投影（不改 Youer core 的版本）

当 LSF 对外提供 `LsfPacketPipeline.verifiedRemoteAddress(channel)` 后，接入 Mod 可在现有 `ConnectionIntegrationMixin` TAIL（或同类 Youer-only mixin）做：

```java
// 只展示逻辑；应放在 channelActive TAIL / 首包之前，且仅当 peer != null。
InetSocketAddress peer = LsfPacketPipeline.verifiedRemoteAddress(connection.channel());
if (peer != null) {
    // 最小但脆弱的做法：写入字段。若代理转发写入路径可能执行，要采用 getter 权威覆盖或下面 5.2 的字段。
    connection.address = peer;
}
```

并另外对 raw API 的读取点做 Mixin（按 §3.3 表）：`ServerGamePacketListenerImpl.getRawAddress`、`LoginHandler` 的 `rawAddress` 表达式、`PlayerList` 的 `realAddress` 表达式；如果 `getLoggableAddress` / `handleDisconnection` 的 `this.address` 没有改成 getter，也需覆盖。若不做这些 raw 适配，`Player.getAddress()`、IP Ban 等 logical 路径可以正确，但 `PlayerLoginEvent.getRealAddress()` / Spigot `getRawAddress()` 仍返回 loopback——验收时必须明确未完成，不能写“插件全部读取正确”。

### 5.2 可选 Youer core patch 的最小语义草案（不是首选；无 Mod Mixin 时）

设计目标：保留普通 TCP/已有代理转发行为，只给 LSF 已验证的传输对端一个优先的 authoritative 字段。下面的 hunk 是语义示意（行号锚点来自本报告基线）：

```diff
--- a/projects/youer/src/main/java/net/minecraft/network/Connection.java
+++ b/projects/youer/src/main/java/net/minecraft/network/Connection.java
@@ after line 92 (public SocketAddress address;)
+    @Nullable private SocketAddress verifiedRemoteAddress;
+
+    /** Called only by a server-side transport adapter after its peer was verified. */
+    public void setVerifiedRemoteAddress(SocketAddress address) {
+        if (!(address instanceof InetSocketAddress inet) || inet.getAddress() == null)
+            throw new IllegalArgumentException("verified remote endpoint must be a resolved InetSocketAddress");
+        this.verifiedRemoteAddress = address;
+    }
+
+    /** Raw peer for APIs that mean the real underlying connection (Spigot getRawAddress etc.). */
+    @Nullable public SocketAddress getRawRemoteAddress() {
+        return this.verifiedRemoteAddress != null ? this.verifiedRemoteAddress
+                : (this.channel == null ? null : this.channel.remoteAddress());
+    }
@@ line 599 (getRemoteAddress)
-    public SocketAddress getRemoteAddress() { return this.address; }
+    public SocketAddress getRemoteAddress() {
+        return this.verifiedRemoteAddress != null ? this.verifiedRemoteAddress : this.address;
+    }
@@ lines 603-609 (getLoggableAddress)
-        if (this.address == null) ...
-        ... DualStackUtils.getAddressString(this.address)
+        SocketAddress effective = this.getRemoteAddress();
+        if (effective == null) return "local";
+        return p_295875_ ? DualStackUtils.getAddressString(effective) : "IP hidden";
@@ lines 830-848 (handleDisconnection, two occurrences)
- ... ((InetSocketAddress) this.address).getAddress() ...
+ ... ((InetSocketAddress) this.getRemoteAddress()).getAddress() ...
```

核心补丁还必须同步的 4 个读取点（否则 raw 仍 loopback）：

1. `YP/net/minecraft/server/network/ServerGamePacketListenerImpl.java:2508-2516`：`getRawAddress()` 改为优先 `this.connection.getRawRemoteAddress()`；仍保留 Unix socket 的 null channel fallback（返回 loopback:0）以及 `SocketAddress` 返回类型。**只改这里的 getter 不能替代对 `Connection.getRemoteAddress` 的修复。**
2. `YR/com/mohistmc/youer/bukkit/LoginHandler.java:52`：`rawAddress` 由 `connection.channel.remoteAddress()` 改为 `connection.getRawRemoteAddress()` 后转 `InetAddress`（避免 null 时用 `handleR` 的有效地址；生产应保证经 LSF 的 `raw` 非 null）。
3. `YP/net/minecraft/server/players/PlayerList.java:693`：`realAddress` 的 `handleR != null` 分支改为 `handleR.connection.getRawRemoteAddress()`，再转 `InetAddress`；`handleR == null` 保留原 `p_11257_` 分支。
4. `YP/net/minecraft/server/network/ServerHandshakePacketListenerImpl.java:124`（可选但推荐）：`PlayerHandshakeEvent` 的 `hostnameOfRemote` 取 `connection.getRemoteAddress()` 而非直接字段，免得该事件看到 loopback 字符串。

然后在 LSF → Youer 的专属适配模块（在 `channelActive` TAIL、已确认 `verifiedRemoteAddress(channel) != null` 后）调用 `connection.setVerifiedRemoteAddress(peer)`。保留原来的 `connection.address = channel.remoteAddress()` 赋值：普通 TCP、未验证连接仍走原路径。新字段在 getter 优先，因此即使之后 `PlayerHandshakeEvent`、`connection.address =` Bungee/Proxy 写入发生，经 LSF 的连接仍保留可信 peer；纯 TCP 的 spoof 行为保持旧样。若想更严格，也可以在这些写入点显式跳过 LSF 已标记连接并在日志中说明。

#### 5.2.1 安全校验与生命周期（草案必须包含）

- `setVerifiedRemoteAddress` 的调用者必须是非客户端的服务端适配器；参数必须来自本进程 LSF context，不能来自 packet/插件参数。只接受 `InetSocketAddress` 且 `getAddress()!=null`（不要调用反查 DNS）。不要强制拒绝 loopback：本机玩家/本机 Kwik 集成测试的真实对端本来就是 `127.0.0.1` 或 `::1`，而 LSF context 的 loopback key 与真实对端 loopback 无法仅按地址区分。
- 只允许在 `channelActive` 后、首包前设置；如果以后再有人改，沿用“已设置优先”的规则；`channelInactive` 可清理字段但对象通常已不可复用。若 `Connection` 由非 LSF 路径创建，field 永远 null。
- 不要把 `verifiedRemoteAddress` 设进 `haProxyAddress`；后者语义是 PROXY 协议里的代理源，必须继续为 null。不要把字段命名为会误导为已认证用户身份的用户名/IP 鉴权。
- 若要更小且不新增 public setter，可把上面字段换成私有 + 新增 `public static final AttributeKey<SocketAddress>`，由 LSF 在 channel 上 set，再在 getter 中读；但必须在 Youer 与独立 Mod 之间约定同一 key，并同样验证来源；本报告不展开该变体。

### 5.3 测试用注入点的优先级（实现顺序）

1. 先在 LSF 的 `QuicServerService`/context 测试/集成测试证明拿到的 peer 是 Kwik 实际观察值；不要先改 Youer 产生“看起来对”的假值。
2. 再加独立 Mod 的 logical 投影，先验证节流、IP Ban、`PlayerLoginEvent.getAddress`、日志。
3. 最后补 raw 适配（或选 §5.2 核心补丁）并用真实插件/事件断言验收。
4. `/1` 的 raw 隧道单独跑一组；`/2`、`/3` 各自至少一组；不要把 `/3` 通过外推到其他 ALPN。

## 6. 安全边界：什么可信、什么绝不能信

### 6.1 信任锚与使用规则

1. **唯一允许的新来源**：本进程 LSF 服务端在 accept 这次 QUIC connection 时，从 Kwik 的 `ServerConnection.getInitialRemoteAddress()` 取出的、非空且已解析的 `InetSocketAddress`。不从客户端包/插件载荷/HTTP/配置里的“玩家 IP”读。
2. **绑定到具体的 LSF 握手**：peer 必须和这次 `sourceEndpoint -> context` 的 one-shot handoff 绑定；只有 `LsfPacketPipeline.install` 成功或等价受控的 raw handoff 消费成功后，才把 attribute 设置到这一个 Netty channel。不能用“来源是 127.0.0.1 就可信”或全局按 IP 查表来放宽。
3. **设置时机**：在 `Connection.channelActive` 的 `address = channel.remoteAddress()` 之后、首包处理前；最佳是现有 `ConnectionIntegrationMixin` 的 TAIL 路径。太晚（例如登录完成后）不仅节流/`hasJoinedServer` 仍错，还可能在登录检查期间已做出授权决定。
4. **优先级**：对于已被 LSF 标记的 channel，可信 peer 必须压过后续 `connection.address` 的插件/转发写入；普通 TCP 连接仍保有原来的 Bungee spoof 语义。若不能保证优先级，就不要在启用代理转发的服务器上声称“真实 IP 已验收”。
5. **不改普通 TCP 的 raw 通道语义**：普通 TCP 的 `channel.remoteAddress()` 不动。只对经 LSF 验证的 channel 同时映射 raw API；`haProxyAddress` 不填。

### 6.2 已知可伪造/可被覆盖的入口（必须防）

| 入口 | 代码证据 | 风险 / 决策 |
|---|---|---|
| 客户端 Server Address（握手 `hostName`） | 被 `ServerHandshakePacketListenerImpl` 首行存入 `connection.hostname`（:40-42）；Bungee 分支以 `split[1]` 改 `address`（:153-159） | **完全客户端可控**。绝不可用作地址来源。`bungee=true` 时它能把 `connection.address` 改成任意符合正则的 IP/UUID；若我们的 `getRemoteAddress` 优先级不够或被它覆盖，攻击者可绕过 IP Ban/白名单并伪造审计。维持当前 LSF 的需求应保持 bungee 关闭；或者在可信字段优先级下令该写入不影响有效地址。 |
| Paper `PlayerHandshakeEvent.setSocketAddressHostname` | `ServerHandshake...:145`；API 见 `YR/com/destroystokyo/paper/event/player/PlayerHandshakeEvent.java:123-143` | 不是客户端直接赋值，是服务端插件写；但若插件把客户端头/伪造 IP 放进这里，同样能污染地址。应让可信 peer 优先，并对生产上调用该 setter 的插件做审计；不要把事件字段当作 QUIC 证据。 |
| HAProxy PROXY protocol | `ServerConnectionListener:133-160`（:146）；该配置在 :106-108 警告必须防火墙 | 信任 TCP 对端发来的 HAProxy 头。开启后普通 TCP 监听器也接受外部 PROXY 头；攻击者可直接连 TCP 端口伪造 sourceAddress。**不能作为 LSF 直连的补丁手段**；只有独立网段、只接受受控 HAProxy 的部署才可启用，且仍只改 logical address，不修 raw getter。 |
| Velocity modern forwarding | `ServerLoginPacketListenerImpl:367-415`（`VelocityProxy.checkIntegrity` :380，address 赋值 :396） | 只应在服务端确实处于 Velocity 后面且 secret/配置正确时信任；`checkIntegrity` 是前提。直连 LSF 不应开启。即使开启，forwarded 地址也必须来自受信代理，不得由客户端自报。 |
| 新增 LSF frame/包字段自称真实 IP | 无此实现；本报告建议不要做 | 任何能连接 QUIC 的客户端都能写自己的负载；加这种字段等于允许任意伪造。QUIC/TLS 认证的是持有本次会话密钥的 peer，不是该 peer 自报的别处 IP。 |
| ClientInformation/brand/语言/CustomPayload 里携带 IP | 同属客户端负载 | 不可用于地址或安全决策。只可用于显示/诊断且不能称“可信 IP”。 |

### 6.3 语义边界与残余风险

- **NAT / VPN / 代理**：看到的是 QUIC UDP 流在这台服务器上的网络路径对端，可能是 CGNAT、公司 NAT、VPN 出口或 QUIC 反向代理的地址，不一定是终端 ISP IP。IP Ban 封的是这个可见出口，可能影响共享该出口的玩家；这是按真实网络端点执法的固有结果，需要在文档/运维说明中写清。若在受信 QUIC 代理后再转发，初始 peer 是代理；要还原终端 IP 必须由该代理用独立认证机制提供，并明确信任边界。
- **反查 DNS**：`InetSocketAddress.getHostName()`/reverse DNS 可被 PTR 控制且慢，不应作为 ban/whitelist 判定；比较/存储应走 `InetAddress` 字节或规范化文本。展示用 `getAddress().getHostAddress()`/`DualStackUtils.getAddressString`，并尊重 `server.logIPs()`（`Connection.getLoggableAddress` :603-609 的 `IP hidden` 行为不要破坏）。
- **地址并非账号身份**：QUIC 对端地址证明的是网络路径对端；账号身份仍由 online-mode 的 `hasJoinedServer`/Velocity 认证等决定。不要把“真实 IP”误用为“已认证某玩家账号”，也不要把它当作抗多账号/地理位置的最终证据。
- **迁移/重绑定**：Kwik 默认禁止迁移（`connection-migration` 属性缺省 false，且 LSF 未设置）。如果运维或未来代码设置 `tech.kwik.server.connection-migration.enabled=true`，Kwik 可接受新路径；`getInitialRemoteAddress()` 仍返回初始地址，可能过期。此时不得把初始值继续当“当前地址”；至少在启动时检测该属性为 true 并拒绝/禁用“真实 IP”功能，或等待上游暴露已路径验证的当前端点后再验收。
- **0-RTT/重放**：Kwik server `acceptEarlyData=true`（`Kserver/impl/ServerConnectionImpl.java:106`）且有 0-RTT 提前启动应用协议的路径（:576-582）；LSF 未配置会话恢复，但不能把 `createConnection` 回调一概视作“已完整完成 TLS 认证”的通用定理。地址值本身依然来自 UDP source 不来自负载；涉及授权/防重放仍要依赖正常的 Minecraft/QUIC 认证流程。
- **端口**：`Player.getAddress()` 包含 UDP 源端口；NAT/VPN 下端口可能不稳定/不可入站。IP Ban/白名单使用 IP 才对。不要把 backend 临时端口提供给插件，也不要为了“干净”统一把远端端口设成 25565。
- **IPv6**：见 §3.2B；`IpBanList` 的文本解析在 JDK 21 对 IPv6 是错误的（`[2001`）。这不是把地址改对就能自动修复的；若 IPv6 在支持范围，必须单独加回归测试和修复，并且在修复前对外说明 IPv6 IP Ban 未通过。

## 7. 测试与验收方案（建议；本轮全部未执行）

> 本节是给实现者的测试清单，不代表已运行。当前任务没有启动游戏/服务端、没有改源。建议全部用隔离端口/隔离数据目录，不碰 25565；真实 session 服务外的测试用 mock/捕获参数。

### 7.1 LSF 层：拿到的是不是网络端点

| 用例 | 操作/断言 |
|---|---|
| T1 `/2` 真 Kwik loopback | 启动真实 `QuicServerTransport` + Kwik client，client 的 UDP socket 源地址绑定如 `127.0.0.2:P`（必要时本机 loopback 别名；再测 `::1`）。`handlePacketAwareStream` 得到的 `LsfConnectionContext.remoteAddress()` 应等于 `127.0.0.2:P`（IP 与 client local port 都要对），**不等于** backend `127.0.0.1:<临时源端口>`。 |
| T2 `/3` 五流共享 | 同一 QUIC connection 的五条 StreamInit 均落到同一 context，取到的 peer 相等；开两条 QUIC connection（不同本地 UDP 源端口/地址）各自 context 分别等于各自 peer，不能互换。 |
| T3 `/1` raw | 通过 primary ALPN 建一个真实 Kwik 连接；handler 必须拿到 owning connection（新的 owner-aware 接口），handshake 后 Youer/mirror 能取到同一个 peer。断言 raw 路径不存在 packet-aware frame handler 误安装。 |
| T4 fail closed | 用不实现 `ServerConnection` 的 fake `QuicConnection` 调 handler：不创建 backend、不注册 peer、不返回 `channel.remoteAddress()` 作为替代；记录诊断。null/unresolved peer 同样拒绝。 |
| T5 handoff 生命周期 | connect 失败、QUIC 关闭、server stop、重入：新 peer/handoff + context registry 被 finally/`cleanupResources` 清空（现有 `QuicServerService.java:282-315`、`LsfConnectionContextRegistry:42-54`）；同一 backend 临时端口被 OS 复用后的新连接不会继承旧 peer（用唯一 nonce/peer 断言）。 |
| T6 迁移开关 | `System.getProperty("tech.kwik.server.connection-migration.enabled","false")` 缺省/保持 false；如设为 true，适配层有明确 guard（禁用真实 IP 或拒绝启动）。 |
| T7 原生 TCP 不串 | 不走 LSF 的普通 TCP loopback/external connection：无 LSF context/peer attribute，地址行为与本修复前相同。 |

### 7.2 Youer 语义验收：必须覆盖所有读取点

| 用例 | 操作/断言 |
|---|---|
| T8 logical 地址全路径 | 以 `127.0.0.2:P` 经 `/2` 和 `/3` 登录真实隔离 Youer（或等价运行时 harness），观察：`Connection.getRemoteAddress()` 在首包前已是 `127.0.0.2:P`；`Player#getAddress()` 是 `127.0.0.2:P`；无端口的 `ServerPlayer.getIpAddress()`、`PlayerConnectionCloseEvent.address` 是 `127.0.0.2`；`getLoggableAddress(true)` 是 `/127.0.0.2:P`（`DualStackUtils.getAddressString` 带前导 `/` 与 port）。不是 `127.0.0.1`。本机源地址有多个时换另一个地址必须相应变化。 |
| T9 登录事件原始/逻辑地址 | 注册测试监听器（或专用测试插件/mod）记录 `AsyncPlayerPreLoginEvent.getAddress()/getRawAddress()`、`PlayerPreLoginEvent.getAddress()`、`PlayerLoginEvent.getAddress()/getRealAddress()`：全部等于 `127.0.0.2`（这些事件 API 只暴露 InetAddress，无 port）；`Player#spigot().getRawAddress()` 是 `127.0.0.2:P`。 |
| T10 连接节流 | 配置 `connection-throttle > 0`，两个连续连接来自同一真实 peer 在窗口内，第二次被 throttle 拒绝/断开；来自另一 peer 立即可以进入。当前 loopback 因 `ServerHandshakePacketListenerImpl:85` 被豁免的回归必须反转。 |
| T11 IP Ban 查/写/踢 | ① 预先把 true peer IP 放 `banned-ips.json`：该 peer 被 `canPlayerLogin` 拒，其另一个非 ban peer 正常；② 以管理员 `/ban-ip <在线玩家>`：`banned-ips.json`/`getIpBans()` 存入真实 peer IP（不是 127.0.0.1），被 ban 的连接被踢；③ 另一个同服不同真实 IP 的在线玩家不被误踢；④ 遍历 `getPlayersWithAddress` 命中正确玩家；⑤ Bukkit `CraftPlayer.banIp` 同断言。 |
| T12 白名单 | 原生 `whitelist.json`（按 profile）开启时：在名单 profile 可进、不在名单被拒，且改变连接源 IP 不改变该结果；确认它没有读取地址。再用只做 IP allowlist 的测试监听器读 `Async/PlayerLoginEvent` 的真实地址，让不在 allowlist 的真实 peer 被拒、在 allowlist 的进入。不要把“原生 whitelist”说成“IP 白名单”。 |
| T13 prevent-proxy-connections | `online-mode=true`、`prevent-proxy-connections=true`：捕获 `hasJoinedServer(username, hash, ip)` 第三参必须是真实 QUIC peer IP，而不是 127.0.0.1；关闭该选项第三参必须为 null。离线模式不触发，不应当作验证。真实正版在线登录另做一轮（注意本任务不运行）。 |
| T14 IPv6 与已知缺陷 | 从 `::1`/可用的 IPv6 loopback 经 `/2` 登录：`Player.getAddress()` 显示 `::1`（或规范化 IPv6）。然后验证 `IpBanList`：当前实现会因 `getIpFromAddress`（`IpBanList.java:33-43`）解析出 `[2001` 而无法按完整 IPv6 正确匹配；要么修该独立问题并重跑，要么在验收表明确标 IPv6 Ban FAIL/不在本次支持声明。 |
| T15 日志与隐私 | `logIPs()==true` 时登录/异常日志为真实 peer；`logIPs()==false` 时仍 `IP hidden`/不泄露；不要通过绕开 getter 的专用日志路径意外输出真实 IP。 |

### 7.3 安全负向测试

| 用例 | 操作/断言 |
|---|---|
| T16 客户端自报 hostName 注入 | 让客户端握手 server address 含 Bungee 风格 `\0<伪造IP>\0<uuid>`、`\0<伪造IP>\0<uuid>\0[]` 等（`SpigotConfig.bungee=true` 与 false 各一组）。开启 bungee 时也必须保证 LSF 已验证 peer 仍是有效地址（推荐配置下直接拒绝这个不兼容组合）；**绝不能**由 `split[1]` 变成有效 `address`。`bungee=false` 时按原逻辑拒绝 unknown data；任何情况下 IP Ban/白名单读到的都不是伪造值。 |
| T17 插件/事件覆盖 | 测试监听器在 `PlayerHandshakeEvent` 调用 `setSocketAddressHostname("203.0.113.250")`；若使用 authoritative 字段，`getRemoteAddress()`/raw 仍为真实 peer；旧 Bungee/PROXY 覆盖字段也不得改变有效 peer。若实现选择拒绝代理配置，则断言启动/连接 fail closed 有日志。 |
| T18 PROXY protocol 头部 | 不对 LSF 使用全局 proxyProtocol。若测试该配置：原生 TCP 客户端发送伪造 PROXY 头只能影响其自己那条老 TCP 语义，不能变成 LSF verified peer；经 LSF 连接不能用客户端字节替换真实 peer。还应确保普通 TCP 入口不被当作可信代理扩大攻击面。 |
| T19 任意客户端额外负载 | 在 LEGACY_LOGIN/自定义 payload/握手字段中发送“X-Forwarded-For/CLIENT_IP 任意值”等；peer、所有 getter、ban 键都不变。 |
| T20 非 LSF 的 loopback 客户端 | 本机普通 TCP 客户端（不经 LSF）连同一个服务器，即便源是 127.0.0.1 也不能获得 LSF attribute；无旧 peer 残留/错绑。 |
| T21 重启/断开清理 | 客户端断开、服务端 stop/restart 后，旧 verified peer 和 raw handoff 均不可用；新连接的地址来自新 handshake，不复用旧值。 |

### 7.4 建议的最小完成门槛

- **MVP（不能少）**：T1/T2/T4/T5、T8–T13/T16–T21 对 `/2` 和 `/3` 都通过，且 T3 对 `/1` 通过后才能宣称“所有 ALPN 的真实 IP 语义”。若只做 `/2` `/3`，报告必须显式写 `/1` 未修。
- **在线模式门槛**：T13 的真实正版登录（隔离实例）+ 正常 `prevent-proxy-connections=false` 回归；此前没有任何历史 smoke 能替代。
- **插件门槛**：至少一个真实第三方 IP 检查插件（或专用测试插件）走 `PlayerLoginEvent`/`AsyncPlayerPreLoginEvent`/`Player#getAddress()`，分别验证 allow/deny；否则只能说“源码路径已覆盖”，不能说所有插件正常。
- **IPv6 门槛**：要么修 `IpBanList` 并 T14 通过，要么在 5D 文档与发行说明中明确 IPv6 Ban 未完成。

## 8. 证据复核与未完成事项

### 8.1 快速复核证据

- `git -C <Youer worktree> rev-parse HEAD` → `b85b26e060279efd8f26bcf751b7a59220c262b7`；`git status --short` 初始只有 `M buildSrc/build.gradle`、`M settings.gradle`（本任务报告不声称这些是干净的）。
- `javap -p -classpath kwik-0.12.5.jar tech.kwik.core.server.ServerConnection` → `getInitialRemoteAddress(): java.net.InetSocketAddress`；`QuicConnection` 本身无地址 getter；`QuicStream` 本身无 owner getter。
- `javap -c -p ... tech.kwik.core.server.impl.ServerConnectionImpl` → `getInitialRemoteAddress()` 返回 `initialClientAddress`；构造器把参数存入该字段；`connectionMigrationEnabled = System.getProperty("tech.kwik.server.connection-migration.enabled","false")...`；`handshakeFinished()` 用 `this` 启动应用协议；0-RTT 也有提前启动路径。
- Kwik 解包源码（K 路径）与 jar 字节码一致的关键行：`ServerConnection.java:26-30`、`AbstractReceiver.java:85-92`、`RawPacket.java:38-45`、`ServerConnectorImpl.java:225-232,371-378,412-415`、`ServerConnectionImpl.java:106,113-118,134-142,195-196,314-350,576-582,734-742`。
- 本机 JDK 21 `jshell` 对 `InetSocketAddress.toString()` 的实测：`InetSocketAddress(127.0.0.1,54321).toString()` → `/127.0.0.1:54321`，`InetSocketAddress(2001:db8::1,54321).toString()` → `/[2001:db8:0:0:0:0:0:1]:54321`；套用 `IpBanList.getIpFromAddress` 的两次截断后分别得到 `127.0.0.1` 与 `[2001`（不是同一种可匹配的 IPv6 键）。

### 8.2 未完成/边界声明

1. 本轮没有改任何 LSF/Youer 源码，没有编译或运行草案，没有运行 `gradlew test`；所有“应该”“建议”均为待实现/待实测项。
2. `/1` 的 owner-aware handler 与通用 raw peer handoff 在报告里只是结构性草案；本树当前代码仍缺它。未完成前不得把默认 raw tunnel 算作已修。
3. 没有在真实 Youer 上验证 `prevent-proxy-connections=true` 与 `hasJoinedServer` 的上送参数或 session 服务响应；只从源码确认它当前送 `127.0.0.1`。没有在线模式实机验收。
4. 没有在带第三方插件的 Youer 上跑 IP 白名单/GeoIP/审计插件；本树不存在内建 IP 白名单。无法保证每个插件使用哪条地址 API 或是否缓存旧地址。
5. IPv6 IP Ban 的现有 `IpBanList` 解析缺陷独立于本次地址注入；未在本任务修，不代表 IPv6 完整验收。
6. Kwik 0.12.5 的 `getInitialRemoteAddress()` 只保证初始端点；若未来启用 connection migration/地址重绑定，需要新的“当前路径已验证地址”语义。Kwik 源码本身称迁移实验性且不建议公网开启。
7. 本报告不声称拥有 Youer 上游未公开的其他版本行为；只对指定 Youer HEAD 工作树与 Kwik 0.12.5 负责。
