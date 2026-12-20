# Minecraft 1.21.1 / NeoForge 21.1.264 接入基线

- 任务：task-2（Minecraft/NeoForge 接入点调研员）
- 日期：2026-12-20
- 性质：**源码 + 字节码静态核对**，没有启动客户端/服务端实测；凡是运行时结论都标为“待实测”。
- 结论适用对象：下文第 1 节所述的 Youer 源码工作树（commit `b85b26e0`，`gradle.properties` 中 `neoforge_version=21.1.264`）。它是 NeoForge 21.1.264 + Paper/Purpur/Mohist/Youer 补丁的 fork，因此**行号与上游 NeoForge 源码不同**；成员名与签名按 1.21.1 官方（Mojang）映射给出。

## 0. 结论速查

| 项目 | 结论 |
|---|---|
| 客户端 play 连接入口 | `net.minecraft.client.gui.screens.ConnectScreen#startConnecting`，**`public static void`**，6 个参数（`ConnectScreen.java:58-85`） |
| 标准入口覆盖 | 服务器列表加入（`JoinMultiplayerScreen`）、QuickPlay 多人（`QuickPlay`）、服务器 transfer（`ClientCommonPacketListenerImpl`）**都汇聚到 startConnecting**（全源码仅 3 个调用点） |
| 不经过 startConnecting 的入口 | Realms：`RealmsConnect.connect` → `Connection.connectToServer`；服务器列表状态查询：`ServerStatusPinger`（另一路 legacy ping）；单人/LAN 主机：`Connection.connectToLocalServer`（内存 Channel） |
| 真正建立 TCP socket 的静态方法 | `Connection.connect(InetSocketAddress, boolean, Connection) : ChannelFuture`（`Connection.java:652-677`） |
| 服务端启动/停止事件 | `net.neoforged.neoforge.event.server.ServerStartingEvent` / `ServerStoppingEvent` / `ServerStoppedEvent`（另有 `ServerAboutToStartEvent` / `ServerStartedEvent`），都 extends `ServerLifecycleEvent`，在 `NeoForge.EVENT_BUS` 上发布 |
| 服务端端口 | `MinecraftServer.getPort()`（返回 `this.port`）、`DedicatedServer.getServerPort()`（同一个值）、`MinecraftServer.getLocalIp()` |
| 自带 Netty | **4.1.97.Final**（1.21.1 version manifest；Youer server jar 同时内置关键 6 个 jar） |
| Mixin 运行库 | **sponge-mixin 0.16.4+mixin.0.8.7**（Mixin 0.8.7 fork）；MixinExtras **0.5.5** 已 jarJar 在 NeoForge/Youer 通用 jar 中 |
| Mixin 声明 | `neoforge.mods.toml` 的 `[[mixins]] config = "xxx.mixins.json"`；**不要 refmap**（NeoForge 1.21.1 开发与生产都是 Mojang 名字） |
| 推荐 | 客户端 `@Mixin(ConnectScreen.class)` + `@Inject(method = "startConnecting(...)", at = @At("HEAD"), cancellable = true)`：只对“显式选中的 QUIC 目标” `ci.cancel()` 并走自己的连接器；其余目标原样走原版 TCP。详见第 6 节 |

---

## 1. 证据基线：源码工作树 ↔ jar

### 1.1 工作树

```text
$WT = D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat
```

- `git log -1`：`b85b26e060279efd8f26bcf751b7a59220c262b7`，`2026-11-14 00:17:39 +0800`，`Fix mod mixin compatibility: rename BlockGetter clip overloads`。
- `git status --short --branch`：只有 `M buildSrc/build.gradle`、`M settings.gradle`（本地 maven 镜像 / 仓库顺序的构建环境改动，不改 Minecraft、NeoForge 版本，也不改源码）。`git diff --cached` 为空。
- `git show HEAD:gradle.properties` 中版本（行号是工作树文件）：`minecraft_version=1.21.1`(L28)、`neoforge_version=21.1.264`(L36)、`java_version=21`(L19)、`neoform_version=20240808.144430`(L37)、`mixin_version=0.16.4+mixin.0.8.7`(L30)、`mixin_extras_version=0.5.5`(L29)。

### 1.2 构建产物与 manifest

- `$WT\projects\youer\build\libs\youer-21.1.264-universal.jar`（SHA-256 `71513260A594304A69847EA6BB7D350055AD83A5BD13C2FCAD465A45B7662622`）。
  - `META-INF/MANIFEST.MF`（用 ZipFile 读取）：`Build-Time: 2026-11-13T16:51:14.183418700Z`，`Git-Commit: b85b26e0`，`Specification-Version: 1.21.1`；NeoForge 段 `Implementation-Version: 21.1.264`，`Specification-Version: 21.1`；MC/NeoForm 段 `Implementation-Version: 1.21.1-20240808.144430`。
  - 即 **Git-Commit 与 HEAD 一致，NeoForge 版本与 gradle.properties 一致**。
- `$WT\projects\youer\build\libs\youer-1.21.1-b85b26e0-server.jar` 是启动器/安装包（含 `META-INF/libraries/...` 与二进制补丁），不是可直接 javap 的完整命名类 jar。
- `$WT\projects\youer\build\libs\youer-21.1.264.jar` 只有 11 个条目（`data/server.lzma` + `data/neoforge-21.1.264-universal.jar` 等），是“瘦”分发 jar，不含 Minecraft 类。

### 1.3 源码链：为什么 `projects/youer/src/main/java` 就是编译用源码

`$WT\buildSrc\src\main\java\net\neoforged\neodev\NeoDevPlugin.java` 定义的流水线：

1. `createSourceArtifacts` 产出 `artifacts/base-sources.jar`（L80-98、L654-659）。
2. `applyAccessTransformer` 产出 `access-transformed-sources.jar`（L100-108、L538-543）。
3. `applyInterfaceInjection` 产出 `interface-injected-sources.jar`（L118-124）。
4. `applyPatches` 把 `$WT\patches` 应用后产出 **`artifacts/patched-sources.jar`**（L134-142）。
5. `setup` 任务把 patched-sources.jar **解包到 `projects/youer/src/main/java`**（L144-150）；`projects/youer/build.gradle` 中 `sourceSets.main.java.srcDirs rootProject.file('src/main/java')`。

校验：

| 文件 | 工作树源文件 SHA-256 | patched-sources.jar 内同路径 SHA-256 |
|---|---|---|
| `net/minecraft/client/gui/screens/ConnectScreen.java` | `F62B441F785DE6F237414BDE5EA3F35AB83DE103F0A1138E4044B7F98FC6E40D` | 相同 |
| `net/minecraft/network/Connection.java` | `39B27CA74BF279C15C566F4A69BDA4E11BB4F37811E092A151172A09298618B4` | 相同 |

`patched-sources.jar` SHA-256 = `F411A08191231067BEF8376BCDBADFE8EC742B500480FEA0E1A6D47F9CA51827`。因此下文引用的 `projects/youer/src/main/java/...` 行号同时对应 `patched-sources.jar` 与“构建时实际编译的源码工作树”，不是只看了上游 base。

**编译产物层面核对（javap）**：`$WT\projects\youer\build\classes\java\main` 下已有本次构建的 `ConnectScreen.class`(9270B)/`Connection.class`(48499B)。用 JDK 21 的 javap（`D:\lsfdc\IDE\jdk-21\bin\javap.exe`）读实际字节码，确认了 `2、`3 中的签名与字段可见性；例如 `Connection.channel`/`address` 在编译后为 `public`（来自 accesstransformer.cfg 的 `public net.minecraft.network.Connection channel` / `address`），而 `artifacts/clean/joined.jar` 是 **AT 之前**的 clean jar，javap 显示为 private，不可拿它判断 AT 后的可见性。

> 缓存注意：本机 `~/.gradle/caches/modules-2/files-2.1/net.neoforged/neoforge` 里有 `21.1.248`、`21.1.265`，**没有 21.1.264** 的独立 Maven 产物（至少调研时没有）。21.1.264 的直接证据来自上述 Youer 工作树构建产物与 `patched-sources.jar`；不要误用 21.1.265/21.1.248 的源码 jar 代替。`~/.gradle/caches/neoformruntime/artifacts/minecraft_1.21.1_version_manifest.json` 是 1.21.1 官方版本清单（用于第 4 节的 Netty 证据）。

---

## 2. 客户端连接入口（源码级）

### 2.1 `ConnectScreen.startConnecting` 精确签名

`$WT\projects\youer\src\main\java\net\minecraft\client\gui\screens\ConnectScreen.java:58-60`：

```java
public static void startConnecting(
    Screen p_279473_, Minecraft p_279200_, ServerAddress p_279150_, ServerData p_279481_, boolean p_279117_, @Nullable TransferState p_320013_
)
```

- 名称就是 **`startConnecting`**（1.21.1 官方映射；没有 SRG 名问题）。
- **`public static void`**，6 个参数；第 6 个 `TransferState` 可空；`ServerData` 不可空（方法体直接读 `p_279481_.ip`）。
- javap（`build\classes\java\main` 编译产物）描述符：
  `(Lnet/minecraft/client/gui/screens/Screen;Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/multiplayer/resolver/ServerAddress;Lnet/minecraft/client/multiplayer/ServerData;ZLnet/minecraft/client/multiplayer/TransferState;)V`
- 同类的 `connect` 是 **private 实例方法**，不是 static：
  `private void connect(Minecraft, ServerAddress, ServerData, TransferState)` 描述符 `(Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/multiplayer/resolver/ServerAddress;Lnet/minecraft/client/multiplayer/ServerData;Lnet/minecraft/client/multiplayer/TransferState;)V`（`ConnectScreen.java:87-195`）。
- `ConnectScreen` 构造器 `private ConnectScreen(Screen, Component)`（L52）；没有公开构造/单例可供复用。

### 2.2 `startConnecting` 做了什么（改写/取消时必须补齐的副作用）

`ConnectScreen.java:58-85` 的顺序：

1. 若 `mc.screen instanceof ConnectScreen`：只打 `LOGGER.error("Attempt to connect while already connecting")` 并 **直接 return**（原版重入守卫；取消原方法走自己逻辑时应保持同等语义）。
2. 按 `TransferState != null` / `quickPlay` / 普通，选失败标题（`CommonComponents.TRANSFER_CONNECT_FAILED` / `QuickPlay.ERROR_TITLE` / `CommonComponents.CONNECT_FAILED`）。
3. `new ConnectScreen(parent, title)`；若 `TransferState != null` 则 `updateStatus(translatable("connect.transferring"))`。
4. `mc.disconnect(); mc.prepareForMultiplayer(); mc.updateReportEnvironment(ReportEnvironment.thirdParty(serverData.ip)); mc.quickPlayLog().setWorldData(MULTIPLAYER, serverData.ip, serverData.name); mc.setScreen(connectscreen);`
5. `connectscreen.connect(mc, ServerAddress, serverData, transferState)`。

`connect(...)`（L87-195）：

- 起线程 `Server Connector #N`（`UNIQUE_THREAD_ID` AtomicInteger）。
- `ServerNameResolver.DEFAULT.resolveAddress(ServerAddress)` → `Optional<InetSocketAddress>`；空则设 `DisconnectedScreen(UNKNOWN_HOST_MESSAGE)`。
- `new Connection(PacketFlow.CLIENTBOUND)`；`setBandwidthLogger(mc.getDebugOverlay().getBandwidthLogger())`。
- **`channelFuture = Connection.connect(resolvedInetSocketAddress, mc.options.useNativeTransport(), connection)`**（L117-125，synchronized 块，检查 `aborted`）。
- `channelFuture.syncUninterruptibly()`（L127）；设 `ConnectScreen.this.connection = connection`；`mc.getDownloadedPackSource().configureForServerControl(connection, convertPackStatus(...))`（L134-136）。
- `connection.initiateServerboundPlayConnection(resolved.getHostName(), resolved.getPort(), LoginProtocols.SERVERBOUND, LoginProtocols.CLIENTBOUND, new ClientHandshakePacketListenerImpl(connection, mc, serverData, parent, false, null, this::updateStatus, transferState), transferState != null)`（L138-155）。
- `connection.send(new ServerboundHelloPacket(mc.getUser().getName(), mc.getUser().getProfileId()))`（L156）。
- 异常时 `mc.execute(() -> mc.setScreen(new DisconnectedScreen(parent, title, translatable("disconnect.genericReason", msg))))`（L157-182）。
- `init()` 的取消按钮：`synchronized` 设 `aborted`、`channelFuture.cancel(true)`、`connection.disconnect(ABORT_CONNECTION)`（L217-234）；`tick()` 驱动 `connection.tick()/handleDisconnection()`（L201-210）。

> 这些就是直接 `@Inject`+`cancellable` “复制一份连接流程”时必须自己承担的副作用；如果只改地址或只换 `Connection.connect`，则可保留它们。

### 2.3 `Connection.connect`（真正建 TCP 的地方）

`$WT\projects\youer\src\main\java\net\minecraft\network\Connection.java:641-677`：

```java
public static Connection connectToServer(InetSocketAddress, boolean, @Nullable LocalSampleLogger)   // L641-650
public static ChannelFuture connect(InetSocketAddress, boolean, Connection)                        // L652-677
```

- javap 描述符：`connect` = `(Ljava/net/InetSocketAddress;ZLnet/minecraft/network/Connection;)Lio/netty/channel/ChannelFuture;`；`connectToServer` = `(Ljava/net/InetSocketAddress;ZLnet/minecraft/util/debugchart/LocalSampleLogger;)Lnet/minecraft/network/Connection;`。
- `connect` 的行为（L652-677）：`DualStackUtils.checkIPv6`；`Epoll.isAvailable() && useNative` 选 `EpollSocketChannel`/`NETWORK_EPOLL_WORKER_GROUP`，否则 `NioSocketChannel`/`NETWORK_WORKER_GROUP`；`new Bootstrap().group(...).handler(ChannelInitializer<Channel>)` 内：
  - `setOption(TCP_NODELAY, true)`（可忽略异常）；
  - `pipeline().addLast("timeout", new ReadTimeoutHandler(30))`；
  - `Connection.configureSerialization(pipeline, PacketFlow.CLIENTBOUND, false, connection.bandwidthDebugMonitor)`（加 `splitter`/`FlowControlHandler`/`inbound_config`→`decoder`/`prepender`/`outbound_config`→`encoder`）；
  - `connection.configurePacketHandler(pipeline)`（加 `hackfix` 与 `packet_handler` = 该 `Connection` 自身）；
  - `.channel(...).connect(addr.getAddress(), addr.getPort())`。**注意传的是 `InetAddress`（已解析），原始 hostname/SNI 信息需另行保存**。
- `connectToServer` = `new Connection(CLIENTBOUND)` → `connect` → `syncUninterruptibly()` → 返回 connection。
- `channelActive`（L158-168）里才把 `this.channel = ctx.channel(); this.address = channel.remoteAddress();` 填上；所有 `send` 在 `isConnected()`（`channel != null && isOpen()`，L756）前走 `pendingActions` 队列。也就是说，**任何自定义 Channel/桥接实现都必须走完整的 Netty `channelActive`/eventLoop/pipeline 语义**，否则 `initiateServerboundPlayConnection` 的 `runOnceConnected` 和 `syncUninterruptibly` 行为会变。

### 2.4 客户端连接入口全量清单（patched-sources 全源码 grep 结果）

| 场景 | 路径/调用点 | 是否经过 `startConnecting` |
|---|---|---|
| 多人游戏“加入服务器” | `JoinMultiplayerScreen.join(ServerData)` L256-258：`ServerAddress.parseString(serverData.ip)` → `ConnectScreen.startConnecting(this, this.minecraft, ..., serverData, false, null)` | ✅ |
| QuickPlay 多人 | `QuickPlay.joinMultiplayerWorld` L59-71：`ConnectScreen.startConnecting(new JoinMultiplayerScreen(...), mc, serveraddress, serverdata, true, null)` | ✅ |
| 服务器 transfer（`ClientboundTransferPacket`） | `ClientCommonPacketListenerImpl.handleTransfer` L280-299：`new ServerAddress(packet.host(), packet.port())` → `ConnectScreen.startConnecting(postDisconnectScreen, mc, serveraddress, this.serverData, false, new TransferState(this.serverCookies))` | ✅（transferState 非 null） |
| LAN 客户端加入 | `JoinMultiplayerScreen.joinSelectedServer` L246-254 将 LAN 条目包成 `ServerData` 后走 `join` | ✅ |
| Realms 连接 | `RealmsConnect.connect(RealmsServer, ServerAddress)` L34-101：独立线程 `new InetSocketAddress(host, port)` → **`Connection.connectToServer(...)` L51** → `initiateServerboundPlayConnection(s, i, listener)` L70 | ❌（绕过 ConnectScreen） |
| 服务器列表状态 ping（现代） | `ServerStatusPinger.pingServer` L46-54：`Connection.connectToServer(addr, false, null)` → `initiateServerboundStatusConnection(...)` L132 | ❌（直接 `Connection.connectToServer`） |
| 服务器列表 legacy ping 回退 | `ServerStatusPinger.pingLegacyServer` L146-164：自建 `Bootstrap` + `NioSocketChannel` + `LegacyServerPinger` | ❌（完全另起 socket） |
| 单人/集成服务器主机侧 | `Minecraft.doWorldLoad` L2103-2110：`singleplayerServer.getConnection().startMemoryChannel()` → `Connection.connectToLocalServer(socketAddress)` → `initiateServerboundPlayConnection(...)` | ❌（`LocalChannel` 内存连接） |

结论：

- **普通多人游戏/QuickPlay/transfer 的 play 连接全部经过 `ConnectScreen.startConnecting`**（源码中仅此 3 个调用点）。这是覆盖面最广、最稳定的客户端入口。
- **Realms 是唯一绕过它的 play 连接路径**（`RealmsConnect.connect` 直接 `Connection.connectToServer`）。首期若只做普通服务器，可不处理；若产品要求覆盖 Realms，需要额外 hook `RealmsConnect`，或在 `Connection.connect` 用严格白名单兜底（见第 6.3 节）。
- 状态 ping（现代 + legacy）与单机内存连接**不应**被 QUIC 重定向影响：状态 ping 应继续 TCP，否则服务器列表会出现“能玩但看不到 MOTD/延迟”的回归；单人连接根本不走 `Connection.connect`。
- 另外 `Connection.connectToServer`/`Connection.connect` 的调用点只有上表这些（已用 grep 核对整棵 patched 源码）：`RealmsConnect`、`ServerStatusPinger`、`ConnectScreen`。没有第四个“隐藏入口”。

### 2.5 `ServerAddress` / `ServerData` 要点

- `ConnectScreen.startConnecting` 的 `ServerAddress` 来自调用方：`JoinMultiplayerScreen` 用 `ServerAddress.parseString(serverData.ip)`；`ServerAddress`（`...resolver\ServerAddress.java`）内部是 Guava `HostAndPort`，`getHost()/getPort()`；`parseString` L36-48 用 `HostAndPort.fromString(...).withDefaultPort(25565)`，非法返回 `INVALID`（`server.invalid:25565`）。**`quic://` 这类 scheme 不是合法 `HostAndPort`，不能直接在原版服务器地址框里输入**（除非在 `JoinMultiplayerScreen` 之前先截掉 scheme；不推荐）。
- `ServerData`（`...\client\multiplayer\ServerData.java` L22-23）公开字段 `name` / `ip` 可直接读取；`ip` 就是 “host” 或 “host:port” 文本。是否需要 QUIC 应根据显式 config/白名单（键可用 `address.getHost() + ":" + address.getPort()` 或 `serverData.ip`）来决定，**不要未经用户同意自动把所有服务器改走 QUIC**。
- `ConnectScreen.UNKNOWN_HOST_MESSAGE` 等静态字段是 public；`ABORT_CONNECTION` 也是 public static final（L40-41）。

---

## 3. 服务端：启动/停止事件与端口

### 3.1 精确类名（都在 `net.neoforged.neoforge.event.server`）

| 事件类 | 父类/方法 | 源码 |
|---|---|---|
| `net.neoforged.neoforge.event.server.ServerAboutToStartEvent` | extends `ServerLifecycleEvent`；`public ServerAboutToStartEvent(MinecraftServer)` | `$WT\src\main\java\net\neoforged\neoforge\event\server\ServerAboutToStartEvent.java` |
| `net.neoforged.neoforge.event.server.ServerStartingEvent` | extends `ServerLifecycleEvent`；`public ServerStartingEvent(final MinecraftServer server)` | `...\ServerStartingEvent.java` L19-22 |
| `net.neoforged.neoforge.event.server.ServerStartedEvent` | extends `ServerLifecycleEvent` | `...\ServerStartedEvent.java` L15-18 |
| `net.neoforged.neoforge.event.server.ServerStoppingEvent` | extends `ServerLifecycleEvent` | `...\ServerStoppingEvent.java` L15-18 |
| `net.neoforged.neoforge.event.server.ServerStoppedEvent` | extends `ServerLifecycleEvent` | `...\ServerStoppedEvent.java` L17-20 |

- `ServerLifecycleEvent`（`...\ServerLifecycleEvent.java` L11-20）：`protected final MinecraftServer server`；**`public MinecraftServer getServer()`**。
- 事件都在 **`NeoForge.EVENT_BUS`**（game bus）发布：`ServerLifecycleHooks.java` L98/109/113/117/125；`NeoForge.EVENT_BUS` 定义在 `net\neoforged\neoforge\common\NeoForge.java` L17（注释：“The NeoForge event bus, used for most events. Also known as the ‘game’ bus.”）。**不是 mod event bus**。
- 注册方式（均可）：
  - `NeoForge.EVENT_BUS.addListener(ServerStartingEvent.class, e -> ...);`（`IEventBus.addListener(Class<T>, Consumer<T>)` 在 bus 8.x 存在）。
  - `@EventBusSubscriber(modid = "lsf_quic")` + `@SubscribeEvent`。已用 javap 查 FML 4.0.45 的 `net.neoforged.fml.common.EventBusSubscriber`：`value()` 默认 {CLIENT, DEDICATED_SERVER}，`bus()` 默认 `Bus.GAME`，故 Server 事件不需要写 `bus = Bus.GAME`；`@SubscribeEvent` 在 `net.neoforged.bus.api.SubscribeEvent`。

```java
@EventBusSubscriber(modid = LsfQuic.MOD_ID) // FML 4.0.45: 默认 bus = GAME
public final class QuicServerLifecycle {
    @SubscribeEvent
    public static void onStarting(ServerStartingEvent event) {
        MinecraftServer server = event.getServer();
        if (!server.isDedicatedServer()) return; // 见 3.2：集成服务器也会发同一事件
        // bind UDP endpoint on server.getPort() ...
    }
    @SubscribeEvent
    public static void onStopping(ServerStoppingEvent event) { /* stop accepting, best-effort close */ }
    @SubscribeEvent
    public static void onStopped(ServerStoppedEvent event) { /* idempotent cleanup (Youer may skip it, see 3.5) */ }
}
```

### 3.2 时序（本工作树源码，行号见括号）

**dedicated**（`net\minecraft\server\dedicated\DedicatedServer.java` 的 `initServer()`）：

1. `if (getPort() < 0) setPort(dedicatedserverproperties.serverPort)`（L226-228）；`initializeKeyPair()`（L232）。
2. **TCP 绑定**：`getConnection().startTcpServerListener(inetaddress, this.getPort())`（L237-241）→ 底层 `ServerConnectionListener.bind` 里 `ServerBootstrap...bind().syncUninterruptibly()`。失败会抛 `IllegalStateException(PORT_BIND_FAILED)`（L243-248）。
3. **`handleServerAboutToStart(this)`**（L272）→ `loadLevel()`（L274；其末尾 `connection.acceptConnections()` 在 `MinecraftServer.java:643` 打开 TCP autoRead）。
4. **`handleServerStarting(this)`**（L311）→ 发布 `ServerStartingEvent`。
5. `initServer()` 返回 true → `MinecraftServer.runServer()`（`MinecraftServer.java:1061-1068`）→ **`handleServerStarted(this)`**（L1068，`ServerStartedEvent`）→ 进入 tick loop。
6. 退出 tick loop 后 **`handleServerStopping(this)`**（L1163，`ServerStoppingEvent`）；随后 `finally` 中 `stopServer()`（L1190）；`stopServer()` 内 `getConnection().stop()`（L896）关闭 TCP listener，之后若干保存/清理，最后 `this.onServerExit()`（L966）。
7. `runServer` 的 finally 尾部 **`handleServerStopped(this)`**（L1198，`ServerStoppedEvent`），但见第 3.5 节的 Youer 提前终止风险。

**integrated**：`IntegratedServer.initServer()`（`...\client\server\IntegratedServer.java:69-83`）同样在 L81 调 `handleServerStarting(this)`；`MinecraftServer.runServer` 的 Started/Stopping/Stopped 也会发。**因此仅凭事件类型无法区分专用服与集成服，必须 `server.isDedicatedServer()` 过滤**（`MinecraftServer.java:1866` 声明 `public abstract boolean isDedicatedServer();`）。集成服 `getPort()` 返回 `publishedPort`（`IntegratedServer.java:250-253`，未 LAN 发布时为 -1）更说明不应在集成服上开 QUIC listener。

对 QUIC 服务端的直接含义：

- `ServerStartingEvent` 时 **TCP 已绑定、`getPort()` 已是有效配置端口、`loadLevel()` 已完成**（TCP autoRead 已打开）；此时启动 UDP endpoint 不会早于原版 TCP 就绪的时间点。
- `ServerStartedEvent` 更晚（`initServer()` 完全返回后），但只差一次返回，二者都可；建议 `ServerStartingEvent` 绑定并立刻失败可见。**绝不能因为 UDP 绑定失败让服务端崩溃**：记录日志并禁用 QUIC、保留 TCP。
- 停止：正常路径先 `ServerStoppingEvent`，再 `ServerStoppedEvent`。建议 `Stopping` 时拒绝新 QUIC 连接/进入 draining，`Stopped` 时释放；同时做 JVM shutdown hook 或 `ServerStopping` 里的幂等释放，原因见第 3.5 节。

### 3.3 端口 API 与取值

| API | 源码 | 说明 |
|---|---|---|
| `MinecraftServer.getPort() : int` | `MinecraftServer.java:1776-1778`（读 `private int port = -1`，L260） | dedicated 在 `initServer` 里先填 `serverPort`，或由 `Main.java` 的 `--port` 填（`optionspec11` 默认 -1，L96；L450 `dedicatedserver1.setPort(optionset.valueOf(optionspec11))`）。`ServerStartingEvent` 时是最终生效端口 |
| `MinecraftServer.setPort(int)` | L1780-1782 | 仅由 `DedicatedServer.initServer` L227 与 `Main` L450 调用 |
| `DedicatedServer.getServerPort() : int` | `DedicatedServer.java:471-474`（`return this.getPort();`） | 实现 `net.minecraft.server.ServerInterface.getServerPort()` |
| `MinecraftServer.getLocalIp() : String` | `MinecraftServer.java:970-972` | dedicated 来自 `DedicatedServerProperties.serverIp`（默认 `""`=所有接口，`DedicatedServerProperties.java:52`）；`"unix:..."` 为 Paper 的 Unix domain socket 模式（`DedicatedServer.java:207-229`） |
| `DedicatedServerProperties.serverPort : int` | `...\DedicatedServerProperties.java:67`（`get("server-port", 25565)`） | 配置文件来源；CLI `--port` 可覆盖；**不是** `getPort()` 的实时 getter |
| `ServerConnectionListener.getConnections() : List<Connection>` | `ServerConnectionListener.java:255-257` | 如需把自定义 QUIC 会话包装成 `Connection` 注入服务器 tick，要登记到这里（以及 `setListenerForServerboundHandshake(...)` 与 `configureSerialization`，见第 3.4 节）。没有公开 getter 能拿 listener 的实际绑定端口 |

**绑定建议**（与 `方案.md` “TCP/UDP 同端口号” 一致）：

```java
int port = server.getPort();          // 25565 default
String ip = server.getLocalIp();     // "" => wildcard
if (!server.isDedicatedServer()) return;
if (port <= 0) { /* 0 = ephemeral：不能假设 getPort() 是实际端口，见风险 */ return; }
if (ip.startsWith("unix:")) { /* Paper unix domain socket 无对应 UDP；禁用 QUIC */ return; }
InetSocketAddress udpBind = ip.isEmpty() ? new InetSocketAddress(port)
        : new InetSocketAddress(InetAddress.getByName(ip), port);
// bind UDP; catch BindException => log + disable QUIC, do NOT stop TCP
```

- **风险 `server-port=0`**：`ServerConnectionListener.bind`（L116-169）绑定后没有把 OS 分配的临时端口写回 `MinecraftServer.port`；`getPort()` 仍是 0。此时无法用公开 API 得出实际端口（`channels` 是私有 List，无 getter）。同端口策略下应要求非 0 端口；若要支持 0，需要 accessor 读 `ServerConnectionListener.channels` 或单独配置对外 UDP 端口（不在本次基线内）。
- `getLocalIp()==""` 时用通配绑定；不要默认只绑 `127.0.0.1`（会只允许本机 QUIC）。若服务器位于仅 TCP 的 TCP 反代后（只转 TCP25565），UDP 不会通，应允许服务端配置关闭 QUIC。
- 客户端侧端口来自 `ServerAddress.getPort()`（默认 25565，`ServerAddress.java:36-48`）。只要服务端 UDP 监听数字与 TCP 相同，客户端无需额外端口 UI。

### 3.4 服务端连接接入的现有可复用 API（给后续传输实现）

以下均为 public，可在服务端 Mod 里复用而不改原版 TCP 路径：

- `Connection.configureSerialization(ChannelPipeline, PacketFlow, boolean, BandwidthDebugMonitor)`（`Connection.java:696-705`）：注册 `splitter` / `FlowControlHandler` / `decoder` / `prepender` / `encoder` 的服务器握手初始管线（`configurePacketHandler` L687-694 加 `packet_handler`）。
- `Connection.setListenerForServerboundHandshake(PacketListener)`（L425-433）；`new ServerHandshakePacketListenerImpl(MinecraftServer, Connection)`（public 构造，(MinecraftServer, Connection)）、`ServerConnectionListener.getConnections()` + `Connection.tick()`（L556）。
- `ServerConnectionListener` 的 `connections` 列表/tick 机制（`ServerConnectionListener.java:214-249`）会对其中每个 `Connection` 调 `tick()`/`handleDisconnection()`。QUIC 侧若自建 `Connection`，通知服务器 tick 的方式可参考 `getConnections().add(connection)`（注意该列表是 `Collections.synchronizedList`）。
- 不要忘记 Paper 的 `pending` 队列与 `acceptConnections()`（本 fork 的 `bind` 设 `AUTO_READ=false`，在 `loadLevel` 末尾才 `acceptConnections()`，见 `2.4/`3.2）；自定义 QUIC 会话不要早于 `loadLevel` 接收应用数据。
- 服务端管线里 `Connection.address` 必须是 `InetSocketAddress`（多处强转：`Connection.java:836/846` 的 `(InetSocketAddress) this.address` 用于 Paper 的 `PlayerConnectionCloseEvent`）。自定义 Channel 的 `remoteAddress()` 需返回它。

### 3.5 ⚠ Youer 特有：`onServerExit()` 提前终止 JVM，`ServerStoppedEvent` 可能收不到

这是本次读源码发现的高优先级风险（**静态推断，必须实测**）：

- `MinecraftServer.stopServer()`：`getConnection().stop()`（L896）→ … → **`this.onServerExit()`（L966）**。
- `DedicatedServer.onServerExit()`（`DedicatedServer.java:380-407`）在 L402-406 **无条件**执行 `System.exit(abnormalExit ? 70 : 0)` 或 `Runtime.getRuntime().halt(abnormalExit ? 70 : 0)`，两种分支都会终止进程。
- 而 `ServerLifecycleHooks.handleServerStopped(this)` 只在 `MinecraftServer.runServer` 的 finally 末尾 L1198 调用（整个仓库 grep 也只有这一处调用）；它位于 `stopServer()` 返回之后，正常 dedicated 停服时很可能永远执行不到。
- `handleServerStopping`（L1163）在 tick loop 正常退出后、`stopServer()` 之前，正常停服会触发；但 `catch (Throwable)` 的崩溃路径跳过 L1163，只走 `finally` 的 stopServer → onServerExit → 进程终止，因此崩溃时 **Stopping/Stopped 都不会送达**。
- 结论/做法：**不要只依赖 `ServerStoppedEvent` 释放 QUIC endpoint**。用 `ServerStoppingEvent` 做主要的有序关闭（拒绝新会话、发送 CONNECTION_CLOSE、关 endpoint）；`ServerStoppedEvent` 仍注册但仅作为额外幂等清理；再加 shutdown hook（`System.exit` 会跑，`halt` 不会）兜底；`ServerStartingEvent` 的绑定时保留可重入的 `start/stop` 状态（同 JVM 多次启停/测试服务器）。
- 如果后续你方能改 Youer 核心补丁，可考虑把 `handleServerStopped` 调到 `onServerExit()` 之前或去掉 onServerExit 的提前 halt；但在未改之前，上面是 Mod-only 的防御方案。上游 NeoForge 的同类事件在正常停服是正常的（这里只对 `b85b26e0` 工作树结论负责）。

---

## 4. Netty 版本与约束

### 4.1 精确版本：4.1.97.Final

- 1.21.1 官方 version manifest：`C:\Users\lsfdc\.gradle\caches\neoformruntime\artifacts\minecraft_1.21.1_version_manifest.json` 中 `libraries` 的 `io.netty` 条目全部是 **`4.1.97.Final`**：
  `netty-buffer`、`netty-codec`、`netty-common`、`netty-handler`、`netty-resolver`、`netty-transport`、`netty-transport-classes-epoll`、`netty-transport-native-epoll`（linux-x86_64 / linux-aarch_64 classifier）、`netty-transport-native-unix-common`。
- Youer 构建的 server jar `youer-1.21.1-b85b26e0-server.jar` 内 `META-INF/libraries/io/netty/...` 显式打包了其中 6 个（均 `4.1.97.Final`）：`netty-codec-haproxy`（Youer `build.gradle` 加的 `io.netty:netty-codec-haproxy:4.1.97.Final`）、`netty-codec`、`netty-transport`、`netty-buffer`、`netty-resolver`、`netty-common`。其余 `handler`/`epoll`/`unix-common` 由原版 manifest 提供。
- 本机 `~/.gradle/caches/modules-2/files-2.1/io.netty` 还能看到 `4.1.104.Final`、`4.1.107.Final`——那是其他项目/插件的缓存，**不是本 Minecraft/NeoForge 依赖**，不要用它们覆盖版本。
- `kwik-0.12.5.pom`（本工作区 `.research\kwik\kwik-0.12.5.pom` L34-53）只依赖 `tech.kwik:agent15:4.0`、`at.favre.lib:hkdf:2.0.0`、`com.io7m.repackage.io.whitfin:io.whitfin.siphash:2.0.1`；**没有 Netty 依赖**（task-1 负责其 API）。所以 kwik 不会把 Netty 4.2 带进同一 classloader；但这也意味着 kwik 自己的 IO 线程/流回调**不能直接当成 Netty EventLoop 使用**，接入 `Connection` 的 `channel` 需要桥接或自建 `Channel`（见第 6 节）。
- **硬约束**：不得把 Netty 4.2 的 QUIC（`io.netty.handler.codec.quic`）或其它版本的 Netty 直接塞进 1.21.1 的 game classpath；需要隔离 classloader 或采用 kwik 这种独立 QUIC 栈。Youer 里 Paper 还引入了 Velocity native（`com.velocitypowered:velocity-native`、`setupEncryption`/`setupCompression` 的 `VelocityCipher`/`VelocityCompressor`），压缩/加密路径与 vanilla 不同，自建管线时不要绕过它们。

### 4.2 与 `Connection.connect` 管线相关的关键点

- 客户端 TCP pipeline 名称/顺序：`timeout`(`ReadTimeoutHandler(30)`) → `splitter` → `FlowControlHandler` → `inbound_config`/`decoder` → `prepender` → `outbound_config`/`encoder` → `hackfix` → `packet_handler`（`Connection.java:664-705`）；`ReadTimeoutHandler(30)` 的 30s 是 vanilla 客户端 idle 超时。
- `Connection.channel`/`address` 在编译期已是 `public`（AT；`src/main/resources/META-INF/accesstransformer.cfg`）。
- Youer 在 `Connection` 上新增了 Paper 行为：`pendingProtocolPackets`（protocol switch 时延后发送，L90/L408-422/L503-507）、`enableExplicitFlush`（默认 false，L123/L580）、`setupEncryption(SecretKey)` 用 Velocity native（L736-749）、`setupCompression` 用 `VelocityCompressor`（L788-…）、`disconnect` 异步 `channel.close()`（L615-627）。如果后续在 `Connection.send`/`doSendPacket`/`channelRead0` 上做桥接，这些 Youer 差异必须纳入。
- `ReadTimeoutHandler` 会在 `channelRead` 时重置；QUIC 自定义 `Channel` 若不在有数据时产生 `channelRead` 事件，客户端 30 秒会把连接断开——要显式通过 pipeline 触发 read event / 保留 timeout 语义。

---

## 5. Mixin 可用性与声明 / refmap

### 5.1 运行库

| 组件 | 版本 | 证据 |
|---|---|---|
| Sponge Mixin（Fabric fork） | **0.16.4+mixin.0.8.7**（Mixin 0.8.7） | `gradle.properties:30`；server jar 中 `META-INF/libraries/net/fabricmc/sponge-mixin/0.16.4+mixin.0.8.7/sponge-mixin-0.16.4+mixin.0.8.7.jar`；其 `META-INF/MANIFEST.MF` `Implementation-Version: 0.16.4+mixin.0.8.7`；`~/.gradle/caches/.../sponge-mixin/0.16.4+mixin.0.8.7` |
| FancyModLoader | 4.0.45（Youer fork 为 `com.mohistmc.fancymodloader`） | `build.gradle` 的 `fancy_mod_loader_version=4.0.45`；server jar `META-INF/libraries/com/mohistmc/fancymodloader/loader/4.0.45/loader-4.0.45.jar`；FML 中有 `net/neoforged/fml/loading/mixin/{FMLMixinPlatformAgent,DeferredMixinConfigRegistration,...}` |
| MixinExtras | **0.5.5** | `gradle.properties:29`；`youer-21.1.264-universal.jar` 内 `META-INF/jarjar/mixinextras-neoforge-0.5.5.jar`；`build.gradle` L127 `userdevCompileOnly jarJar("io.github.llamalad7:mixinextras-neoforge:0.5.5")` |

> 结论：**Mixin 可用，且 MixinExtras 已由 NeoForge 运行时提供**。自己的 mod 不要把 Mixin / MixinExtras / ASM / Netty 打进 fat jar；编译用 `compileOnly`（Mixin 来自 NeoForge 依赖；MixinExtras 可用 `compileOnly("io.github.llamalad7:mixinextras-neoforge:0.5.5")`）。`@WrapOperation`/`@ModifyExpressionValue` 等可替代 `@Redirect`，减少与其它 mod 的冲突。

### 5.2 在 `neoforge.mods.toml` 中声明 mixin config

NeoForge 自己的 `src\main\resources\META-INF\neoforge.mods.toml` L26-30：

```toml
[[mixins]]
    config = "neoforge.mixins.json"

[[mixins]]
    config = "youer.mixins.json"
```

FML loader 4.0.45 的 `net.neoforged.fml.loading.moddiscovery.ModFileParser.getMixinConfigs(...)` 读取 `[[mixins]]` 的 `config`（必填，缺失报 `Missing "config" in [[mixins]] entry`）与可选 `requiredMods`（`ModFileParser$MixinConfig` record 字段）。本项目在 `src\main\resources\META-INF\neoforge.mods.toml` 里加：

```toml
[[mixins]]
    config = "lsf_quic.mixins.json"
```

这是 NeoForge 1.21.1 的正式声明方式（不依赖 Forge 的 `MixinConfigs` manifest 属性或 `@Mod` 注解参数）。

### 5.3 推荐 mixin json（`src/main/resources/lsf_quic.mixins.json`）

```json
{
  "required": true,
  "minVersion": "0.8",
  "package": "top.lsfstudio.quic.mixin",
  "compatibilityLevel": "JAVA_21",
  "mixins": [],
  "client": [
    "ConnectScreenMixin"
  ],
  "injectors": {
    "defaultRequire": 1
  }
}
```

- 把客户端专用 mixin 放进 `"client"` 数组（`ConnectScreen` 是 `@OnlyIn(Dist.CLIENT)`，dedicated 上没有这个类；放进通用 `"mixins"` 会让专用服加载时报错）。服务端可加进 `"mixins"`/`"server"`。
- `compatibilityLevel: "JAVA_21"`：Mixin 0.8.7 支持 Java 21 字节码/记录类（Youer 自己的 `youer.mixins.json` 也用了它）。`required:true` + `injectors.defaultRequire:1` 让注入点找不到时尽早失败（自己核心 hook 可以接受；若要软兼容其它版本，单独在 `@Inject` 设 `require = 0` 并自检）。
- `refmap` **刻意不写**（见第 5.4 节）。

### 5.4 refmap 与映射：NeoForge 1.21.1 不需要，也不要启用 Mixin AP

证据：

1. 运行时/开发都用官方 Mojang 名称：本构建编译源码 `projects/youer/src/main/java/net/minecraft/...` 就是官方命名；`youer-1.21.1-b85b26e0-server.jar` 带 `META-INF/libraries/net/neoforged/neoform/1.21.1-20240808.144430/neoform-1.21.1-20240808.144430-mappings-merged.txt`，启动时把官方 server jar remap 成同名；Architectury 迁移文档也明确 “NeoForge has removed srg mappings as intermediary, such that both the development environment and production environment both use the same mappings”（https://docs.architectury.dev/loom/neoforge_migration/）。
2. NeoForge/Youer 自己的 mixin json（`src\main\resources\neoforge.mixins.json`、`youer.mixins.json`）**都没有 `refmap` 字段**；`YouerMixinConfigPlugin.getRefMapperConfig()` 直接 `return null`（`src\main\java\com\mohistmc\youer\mixins\YouerMixinConfigPlugin.java:28-31`）。
3. 本工程用 ModDevGradle **2.0.148**；其 jar 中只有 `net/neoforged/moddevgradle/legacyforge/dsl/MixinExtension.class` 与 `MixinCompilerArgs.class`（legacy Forge 专用），**NeoForge 没有 mixin/refmap 的 Gradle 扩展**。
4. 因此：**不要添加 `annotationProcessor "org.spongepowered:mixin:...:processor"` 生成 refmap，也不要在 mixin json 里写 `"refmap"`。** 若残留一个过时的 refmap 引用，轻则 “No refMap loaded” 警告，重则注入找不到目标（StackOverflow 上 NeoForge 21.1.176 的 GeckoLib 案例）——不要走那条路。直接写 Mojang 名 + 完整 descriptor 即可。

---

## 6. 推荐 Mixin 方案（最小侵入、保留原版 TCP）

### 6.1 主方案（首期推荐）：只 hook `ConnectScreen.startConnecting`，显式 opt-in，fail-open

设计原则：**只有确定走 QUIC 才 cancel 原方法；所有非 QUIC 路径原封不动走 vanilla**（不碰 `Connection`/`ServerStatusPinger`/`RealmsConnect`/单人内存连接）。这同时避开 Youer 对 `Connection` 的重度 Paper 补丁（`4.2`），且 hook 点本身在 Youer 相比上游只多了 2 行日志（`patches\net\minecraft\client\gui\screens\ConnectScreen.java.patch` 仅在 L102 附近加 `DualStackUtils.logInitialPreferences()`），非常稳定。

`$WT\projects\youer\src\main\java\top\lsfstudio\quic\mixin\ConnectScreenMixin.java`（建议的形态，非最终代码）：

```java
@Mixin(ConnectScreen.class)
public abstract class ConnectScreenMixin {
    @Inject(
        method = "startConnecting(Lnet/minecraft/client/gui/screens/Screen;Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/multiplayer/resolver/ServerAddress;Lnet/minecraft/client/multiplayer/ServerData;ZLnet/minecraft/client/multiplayer/TransferState;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void lsfquic$redirectToQuic(
            Screen parent, Minecraft mc, ServerAddress address, ServerData data,
            boolean quickPlay, TransferState transferState, CallbackInfo ci) {
        // 1) 仅当显式配置/用户选择该 host:port 走 QUIC；异常时默认 false（回退 TCP）
        if (!QuicClientRouting.isQuicTarget(address, data)) return;
        // 2) 保留原版 startConnecting 的重入守卫，避免重复连接弹两个 screen
        if (mc.screen instanceof ConnectScreen) return;
        // 3) 只在这里 cancel：自己的连接器负责完整副作用（2.2 的 1-5 步）
        ci.cancel();
        QuicClientConnector.start(parent, mc, address, data, quickPlay, transferState);
    }
}
```

要点：

- target 是 **static** 方法，所以 handler 必须 `private static void`，参数顺序 = 目标 6 个参数 + `CallbackInfo ci`。方法名 + 完整 descriptor 写死在 `method`，不依赖混淆/重映射。
- `QuicClientRouting.isQuicTarget` 必须**无副作用、快速、任何 Throwable 都返回 false**（代码里 try/catch），保证默认行为 = 原版 TCP。选择机制建议首期用客户端配置/白名单（键可取 `address.getHost()+":"+address.getPort()`）或用户显式命令；不要偷偷把所有服务器切到 QUIC，也不要在没有 QUIC 服务端能力确认时阻塞原版连接。
- `QuicClientConnector.start` 需要复刻 `2.2` 的 vanilla 状态机：`mc.disconnect(); mc.prepareForMultiplayer(); mc.updateReportEnvironment(...); mc.quickPlayLog().setWorldData(...); mc.setScreen(自己的 ConnectScreen)`，以及取消按钮、`tick()`、`aborted`、`TransferState` 传递；或者，**更省事**：首期连接器内部只做“`ServerAddress` → 本地环回 TCP 桥”的转换，然后**回调原版流程**（见 6.2），完全复用原版 `ConnectScreen`/`Connection`。无论哪种，若 QUIC 握手失败，要有与 `DisconnectedScreen` 一致的错误 UI，并允许用户重试 TCP。
- `ci.cancel()` 之后不能再调用原方法；把 `isQuicTarget` 判定放在最前。若 `QuicClientConnector.start` 抛异常，自己 `mc.execute` 设错误 screen，不要静默吞掉。
- 其它 mod（如 Essential/自定义服务器列表、QuickPlay 扩展）也可能用 `@Inject` 到 `startConnecting`；用 HEAD + 非 `@Overwrite` 的常规 `@Inject`，不要 `@Redirect` 原方法里的 `Connection.connect` 调用（会和别的 mixin 抢优先级）。需要改写原方法内部调用时优先 MixinExtras `@WrapOperation`。

**QUIC 连接器首期实现选择（推荐）**：在 `QuicClientConnector` 内启动一个 **`127.0.0.1` 的临时 TCP listener（本地桥）**，然后以原版参数调用一次 `ConnectScreen.startConnecting`（或直接 `new ConnectScreen` + `connect`；它们都是 private，需 accessor 或让桥接器用 `@Invoker`/反射，或者改成 `@ModifyVariable` 方案）。本地桥把 `Connection` 写的 vanilla framed 字节流转为 QUIC stream（kwik），服务端 QUIC endpoint 再转回 vanilla `Connection` 的字节流。优点：**vanilla 的 packet codec/压缩/加密/握手/Login/Configuration/Play 全都不动**，Mixin 只改“到哪个地址”。注意 QUIC 端到端本身是 TLS1.3，桥内再承载 MC 自己的 AES 加密没问题（双层加密）。后续要做 per-stream 优先级调度时再往 `Connection` 的发送侧下沉（`6.4`）。

### 6.2 更小的方案：`@ModifyVariable` 替换 `ServerAddress` 参数

如果只做 6.1 的“本地 TCP 桥”，可以连连接器都不写：在 `startConnecting` HEAD 用 `@ModifyVariable(method="startConnecting...", at=@At("HEAD"), argsOnly=true)` 把第 3 个参数 `ServerAddress` 换成“本地桥 listener 的 `ServerAddress`”（`new ServerAddress("127.0.0.1", bridgePort)`），其余一并交给原版。这样 **连 `2.2` 的副作用都无需复制**，所有原版 UI/日志/状态机照常。

必须注意：
- 原版随后用返回的 `ServerAddress` 调 `ServerNameResolver.resolveAddress`、并在 `ClientIntentionPacket` 里发 `getHostName()/getPort()`。替换后 server 端看到的 host 会是 `127.0.0.1`（除非桥在 QUIC 协议里单独把原始 host:port 带给对端并让对端自行重写 `Connection` 的 handshake 参数）。若以后服务端依赖 `connection.hostname`/虚拟主机，需要把原始地址绑定进桥的会话元数据；UI 显示与 `ServerData.ip` 仍是原地址，不受影响。
- 该方案下客户端确实还开了一条 loopback TCP；外网（客户端↔服务端）完全是 QUIC，但如果验收要求“进程内不得出现 TCP `Socket`”，则不满足，需要 6.3 的自定义 Channel。
- 判定仍然要是显式 opt-in，否则所有服务器都会进桥（默认没有桥直接失败）。

### 6.3 备选/后续：`Connection.connect` 级 hook（不推荐首期）

- 目标：`@Mixin(Connection.class)`、`@Inject(method="connect(Ljava/net/InetSocketAddress;ZLnet/minecraft/network/Connection;)Lio/netty/channel/ChannelFuture;", at=@At("HEAD"), cancellable=true)`，或 `@WrapOperation` 包住 `Bootstrap.connect`，返回自定义/环回的 `ChannelFuture`。
- 能覆盖 Realms（因为 `RealmsConnect` 也走 `connectToServer→connect`），也可让真实 host/port 保留给 `ClientIntentionPacket`（如果自己实现 Connection）。
- **但风险显著更高**：
  1. `Connection.connect` 还被 `ServerStatusPinger`（TCP status ping）和 `RealmsConnect` 调用；如果不加**每连接显式标识**（不能只看地址，Realms 的地址你未必知道；状态 ping 同 host 同 port）就会误伤：服务器列表变成 QUIC ping 或死掉。需要 `ThreadLocal`/参数旁路标志，并确保同步/异步线程传播正确。
  2. vanilla 调用者依赖 `Bootstrap` 返回的 `ChannelFuture` 的 `syncUninterruptibly`、`channel.eventLoop()`、`pipeline` 的完整 Netty 行为以及 `channelActive` 的 `remoteAddress`；自定义 `Channel` 需要满足第 2.3 / 4.2 节的整套契约，工作量远大于 6.1。
  3. `Connection` 是 Youer/Paper 补丁最重的类之一（`4.2`），且其它 mod 也爱 mixin 它（本次 commit `b85b26e0` 本身就是修 Mod mixin 兼容），冲突面/升级面都大。用 `@Inject` 换方法体风险极高，不要 `@Overwrite`。
- 如果仅为了覆盖 Realms：优先在 `RealmsConnect.connect` 再放一个独立的 `@Inject`（检测 `ServerAddress` 是否在 QUIC 白名单），而不是全局改 `Connection.connect`。

### 6.4 后续把 Packet 调度下沉到 `Connection` 时的位置（仅记录，未验证）

- 发送：`Connection.send(Packet)`（L468-483）→ `sendPacket`（L494-501）→ `doSendPacket`（L503-524）。Youer 在此有 `pendingProtocolPackets` 逻辑（L504-507），做多流分类/优先级最好在 `doSendPacket` 之上、或替换 `channel` 写入端；注意 `@Redirect` `channel.writeAndFlush` 可能和别的 mod 冲突，优先 `@WrapOperation`。
- 接收：`Connection.channelRead0(ChannelHandlerContext, Packet<?>)`（L254）是解码后的 Packet 入口；Netty 解码/加密/压缩仍由 pipeline 负责。若把 `Connection.channel` 换成自定义 `Channel`，最终仍需在 `pipeline` 中产生同样序列的 `Packet` 给 `channelRead0`。
- 不要在 QUIC EventLoop 直接改世界状态：`PacketUtils.ensureRunningOnSameThread` / `mc.execute` 的线程归属要保持；QUIC 回调只做排队。
- 原版 TCP 必须保留：不要替换 `ServerConnectionListener` 的 `ServerBootstrap`，只额外监听 UDP；QUIC 与 TCP 共存同一 `MinecraftServer` 实例/同一 `ServerConnectionListener.connections` 列表。

### 6.5 “不破坏原版 TCP” 检查清单

- [ ] 只有显式配置/选择的 `host:port` 才进入 QUIC 路径；判定异常一律回退 TCP。
- [ ] 不修改/不替换 `ServerConnectionListener.startTcpServerListener`；UDP bind 独立、`BindException` 只禁用 QUIC、不抛到服务端启动流程。
- [ ] 不全局 hook `Connection.connect`（首期）；不碰 `ServerStatusPinger`、`LegacyServerPinger`、`Connection.connectToLocalServer`。
- [ ] client mixin 仅放 `"client"` 数组并带 `@OnlyIn(Dist.CLIENT)` 目标；dedicated 不加载。
- [ ] 不使用 `@Overwrite`；对原方法内部调用点用 `@Inject(HEAD)`/`@WrapOperation` 而非 `@Redirect`。
- [ ] 保留 `mc.screen instanceof ConnectScreen` 重入守卫语义、`aborted`/`channelFuture.cancel`、`TransferState`、错误 `DisconnectedScreen`。
- [ ] QUIC 失败可回退/重试 TCP，且客户端 UI 能显示真实错误；默认不强制升级。
- [ ] 关闭时同时处理 `ServerStoppingEvent` + `ServerStoppedEvent` + 幂等；考虑 `3.5` 的 Youer halt。

---

## 7. 风险清单（按优先级）

| # | 风险 | 证据/原因 | 缓解 |
|---|---|---|---|
| 1 | **Youer dedicated 停服时 `ServerStoppedEvent` 可能不触发** | `MinecraftServer.stopServer` L966 `onServerExit()` → `DedicatedServer.java` L402-406 `System.exit/halt`；`handleServerStopped` 在 `MinecraftServer.java:1198` | 用 `ServerStoppingEvent` 做主要清理；`Stopped` 仍挂但不可依赖；shutdown hook 兜底；**实测**（`3.5`） |
| 2 | 崩溃退出时 `ServerStoppingEvent` 也不触发 | `runServer` `catch(Throwable)` 跳到 finally，L1163 不会执行 | endpoint 清理必须幂等 + JVM 退出时由 OS 释放；不要把唯一清理放 Stopping |
| 3 | 把 `startConnecting` 全部 cancel 导致原版状态机缺失/行为回归 | `2.2` 的 12 步副作用（disconnect/prepareForMultiplayer/updateReportEnvironment/quickPlayLog/setScreen/abort） | 首期用本地桥或 `@ModifyVariable` 复用原版；自写连接器逐项对照 `2.2` |
| 4 | QUIC 误伤 Realms / 状态 ping / 单人 | Realms `RealmsConnect`、`ServerStatusPinger` 直接走 `Connection.connectToServer`；单人 `connectToLocalServer`（`2.4`） | 首期只 hook `startConnecting`；不全局替换 `Connection.connect`；白名单判定 |
| 5 | 以 `server.getPort()` 当实际绑定端口，遇 `server-port=0` 失效 | `port` 初始 -1，仅在 `DedicatedServer.initServer`/`Main` 赋值；`bind` 后无回写；无公开 getter | 拒绝 ≤0 或要求显式非 0 端口；必要时 accessor `ServerConnectionListener.channels` 取实际 localAddress（`3.3`） |
| 6 | 在集成服务器（singleplayer）上开 UDP/用错端口 | `IntegratedServer.initServer` L81 也发 `ServerStartingEvent`，`getPort()` 是 `publishedPort`（-1 或 LAN 端口） | `if (!server.isDedicatedServer()) return;` |
| 7 | 服务端 `getLocalIp()` 为 `"unix:..."` 时无 UDP 对应 | Paper Unix domain socket 模式（`DedicatedServer.java:207-229`） | 检测前缀并禁用 QUIC；普通 IP/空串按 `3.3` 转 `InetSocketAddress` |
| 8 | Netty 版本冲突 | Minecraft 是 4.1.97.Final；本机 cache 还有 4.1.104/107；Netty 4.2 QUIC 不能混入 | 不升级 Netty；QUIC 用 kwik（其 POM 无 Netty 依赖）或隔离 classloader |
| 9 | 客户端 `ReadTimeoutHandler(30)` 语义丢失导致 30s 掉线 | `Connection.java:672`；只在有 `channelRead` 时重置 | 自定义 `Channel`/桥需要在 QUIC 数据到达时触发读事件或保留 idle 机制 |
| 10 | 自定义 `Connection.address` 不是 `InetSocketAddress` → Paper 事件 `ClassCastException` | `Connection.java:836/846` 强转 | 自定义 Channel 的 `remoteAddress()` 返回 `InetSocketAddress`（`3.4`） |
| 11 | mixin 配置被 dedicated 加载 / `ConnectScreen` 类不存在 | `ConnectScreen` 是 `@OnlyIn(Dist.CLIENT)` | 放 `"client"` 数组（`5.3`） |
| 12 | 写 `refmap` 导致找不到目标/警告 | `5.4`：NeoForge 1.21.1 全 Mojmap，无 Mixin AP 扩展 | 不写 refmap；不要启用 Sponge mixin AP；用完整 descriptor |
| 13 | 其它 mod 也改 `ConnectScreen`/`Connection` 产生 mixin 冲突 | Youer commit `b85b26e0` 本身是 mixin 兼容修复；`@Redirect`/`@Overwrite` 冲突概率高 | 用 `@Inject(HEAD,cancellable)` / MixinExtras `@WrapOperation`；只在自己的目标上 cancel；避免 `@Overwrite` |
| 14 | 客户端 UI 无传输层字段 | 原版只有 `ServerAddress`/`ServerData.ip`；`quic://` 不是合法 `HostAndPort`（`2.5`） | 客户端 config 白名单/命令开关，或在 `JoinMultiplayerScreen` 之前解析，但不要改原版地址格式的语义 |
| 15 | 本机没有单独 21.1.264 的 Maven 产物，拿错缓存版本核对 | cache 只有 NeoForge 21.1.248/21.1.265 | 以本工作树 `patched-sources.jar` + `build/classes/java/main` 的 21.1.264 编译产物为准（`1.3`） |
| 16 | 源码静态结论 ≠ 运行时 | 未启动游戏/未做 Mixin 实际注入测试 | 下一步：最小 `ConnectScreenMixin` + 日志断点跑 `runClient`，并专门实测 `ServerStopping/Stopped` 与 `server-port=0` |

---

## 8. 关键证据索引（可复现）

```text
$WT = D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat
javap = D:\lsfdc\IDE\jdk-21\bin\javap.exe
cp    = $WT\projects\youer\build\classes\java\main   (本工作树实际编译的 patched 类)

# 1) ConnectScreen 精确签名（public static，6 形参，descriptor 见正文）
& $javap -p -s -cp $cp net.minecraft.client.gui.screens.ConnectScreen

# 2) Connection.connect / connectToServer / connectToLocalServer 与 public channel/address
& $javap -p -s -cp $cp net.minecraft.network.Connection

# 3) 端口 getter 与事件
& $javap -p -s -cp $cp net.minecraft.server.MinecraftServer    # getPort(), getLocalIp(), getConnection()
& $javap -p -s -cp $cp net.minecraft.server.dedicated.DedicatedServer   # getServerPort()
& $javap -p -s -cp $WT\projects\youer\build\libs\youer-21.1.264-universal.jar net.neoforged.neoforge.event.server.ServerStartingEvent

# 4) 源码行号（均相对 $WT\projects\youer\src\main\java）
#    net\minecraft\client\gui\screens\ConnectScreen.java             : 52,58-85,87-195
#    net\minecraft\network\Connection.java                            : 91-92,158-168,443-466,641-677,696-705,723-734,756
#    net\minecraft\server\dedicated\DedicatedServer.java             : 207-248,272,311,380-407,471-474
#    net\minecraft\server\MinecraftServer.java                       : 260,643,896,966,1061-1068,1163-1164,1190-1198,1776-1782
#    net\minecraft\server\network\ServerConnectionListener.java      : 79-169,214-266
#    net\minecraft\client\gui\screens\multiplayer\JoinMultiplayerScreen.java: 246-258
#    net\minecraft\client\quickplay\QuickPlay.java                   : 59-71
#    net\minecraft\client\multiplayer\ClientCommonPacketListenerImpl.java: 280-299
#    net\minecraft\realms\RealmsConnect.java                         : 34-101
#    net\minecraft\client\multiplayer\ServerStatusPinger.java        : 46-54,146-164
#    net\minecraft\client\Minecraft.java                             : 2103-2110
#    net\minecraft\client\server\IntegratedServer.java               : 69-83,250-253

# 5) 事件 (工作树 NeoForge 源)
#    $WT\src\main\java\net\neoforged\neoforge\server\ServerLifecycleHooks.java : 92-135
#    $WT\src\main\java\net\neoforged\neoforge\common\NeoForge.java             : 17
#    $WT\src\main\java\net\neoforged\neoforge\event\server\Server{Starting,Stopping,Stopped,Started,AboutToStart}Event.java

# 6) Mixin/refmap
#    $WT\src\main\resources\META-INF\neoforge.mods.toml : 26-30
#    $WT\src\main\resources\neoforge.mixins.json (14 行, 无 refmap)
#    $WT\src\main\resources\youer.mixins.json (14 行, compatibilityLevel JAVA_21, 无 refmap)
#    $WT\src\main\java\com\mohistmc\youer\mixins\YouerMixinConfigPlugin.java : 28-31 (getRefMapperConfig() -> null)
```

附：Netty 版本原始证据文件：

- `C:\Users\lsfdc\.gradle\caches\neoformruntime\artifacts\minecraft_1.21.1_version_manifest.json` → `libraries[].name` 中所有 `io.netty` 均以 `:4.1.97.Final` 结尾。
- `$WT\projects\youer\build\libs\youer-1.21.1-b85b26e0-server.jar` → Zip 条目 `META-INF/libraries/io/netty/*/4.1.97.Final/*.jar`。
- `$WT\projects\youer\build\libs\youer-21.1.264-universal.jar` → `META-INF/jarjar/mixinextras-neoforge-0.5.5.jar`；`META-INF/MANIFEST.MF` `Git-Commit: b85b26e0`。

---

## 9. 追加：lead 选定的小侵入方案复核（`ConnectScreen.startConnecting` 记录 + `Connection.connect` `@ModifyVariable`）

> lead 的决定：**不取消 `startConnecting` 整体流程**；在 `ConnectScreenMixin` 的 `startConnecting` HEAD 记录原始 `host:port` 到 `QuicClientBridge`；在 `ConnectionMixin` 对静态 `Connection.connect(InetSocketAddress, boolean, Connection)` 的 HEAD 用 `@ModifyVariable` 把物理端点换成 `127.0.0.1:桥端口`，仅对 `"Server Connector"` 线程且存在待用目标时生效。结论：**与 1.21.1 / 本 Youer 工作树字节码兼容，可行**；以下是逐项复核与坑。

### 9.1 静态 `@ModifyVariable` 的兼容性

- `Connection.connect` 是 `public static ChannelFuture connect(InetSocketAddress, boolean, net.minecraft.network.Connection)`（`Connection.java:652`）；javap 描述符 `(Ljava/net/InetSocketAddress;ZLnet/minecraft/network/Connection;)Lio/netty/channel/ChannelFuture;`。
- target 为 **static**，所以 handler 必须是 `private static` 且 **非 void**。推荐：
  ```java
  @Mixin(Connection.class)
  public abstract class ConnectionMixin {
      @ModifyVariable(
          method = "connect(Ljava/net/InetSocketAddress;ZLnet/minecraft/network/Connection;)Lio/netty/channel/ChannelFuture;",
          at = @At("HEAD"), argsOnly = true, ordinal = 0)
      private static InetSocketAddress lsfquic$redirectToBridge(InetSocketAddress original) {
          return QuicClientBridge.rewriteIfPending(original); // 必须永不抛异常；不重定向时原样返回
      }
  }
  ```
  `ordinal = 0`（或 `index = 0`，static 方法第一个实参槽就是 0）选中唯一的 `InetSocketAddress` 参数。Mixin 0.8.7 对静态方法的 `@ModifyVariable(argsOnly=true)` 是标准用法；生产环境没有 LVT 也能按 descriptor 选参数（不需要 `CallbackInfo`，不要把返回类型写成 `void`）。
- `@ModifyVariable` 改的是 **callee 形参的副本**，不会改 `ConnectScreen.connect` 栈帧中的 `inetsocketaddress` 局部变量；因此 `ConnectScreen` 之后照旧用原始地址调 `initiateServerboundPlayConnection(inetsocketaddress.getHostName(), inetsocketaddress.getPort(), ...)`（`ConnectScreen.java:138-155`），`ClientIntentionPacket` 的 host/port 是原始值——这一点与 lead 的预期一致。
- `Connection.connect` 在 HEAD 之后第一行是 NeoForge 的 `DualStackUtils.checkIPv6(p_290034_.getAddress())`（本次 base↔patched diff 确认 **这句是 Youer/NeoForge 对 `connect` 的唯一改动**；其余一字未改）。所以 `@ModifyVariable(HEAD)` 先执行，`checkIPv6` 会看到 `127.0.0.1` 并记录/设置 IPv4 偏好（`DualStackUtils.java:62-104`，会 `System.setProperty("java.net.preferIPv4Stack","true")`）。对 loopback 无功能问题（且 vanilla 每次连接本来也会按地址重设这些属性）；只是不会针对原始 IPv6 目标做偏好判断。若一定要让 `checkIPv6` 看原始地址，可改为在 `Bootstrap.connect(addr.getAddress(), addr.getPort())` 调用处用 `@ModifyArg`（两个参数，需 `ordinal`）或 MixinExtras `@WrapOperation` —— 但 `@ModifyVariable` HEAD 更简单，无需这样做。
- `Connection.connect` 之后只会用（被替换后的）`addr.getAddress()`/`getPort()` 建 `EpollSocketChannel`/`NioSocketChannel`，Socket 对 `127.0.0.1` 无需 DNS；`checkIPv6` 不会阻止 IPv4。原始目标是 IPv6-only 主机也无需特殊处理（物理连接已是 v4 loopback）。

### 9.2 线程判定与“待用目标”的真实坑

- `ConnectScreen.connect` 在 **main/client 线程**里 `new Thread("Server Connector #" + UNIQUE_THREAD_ID.incrementAndGet())`（`ConnectScreen.java:89`）然后 `thread.start()`；实际 `Connection.connect` 在 **这个新线程** 里调用。因此：
  - **普通 `ThreadLocal` 设置在 `startConnecting` HEAD 不会传播到新线程**（set 发生在父线程，子线程看不到）。请改用 `InheritableThreadLocal`、或 `ConcurrentHashMap`/`AtomicReference` 全局 pending（`startConnecting` HEAD 每轮覆盖/清除），再在 `Connection.connect` 的 handler 里用 `Thread.currentThread().getName().startsWith("Server Connector #")` 过滤。
  - 线程名证据：`ConnectScreen` = `"Server Connector #%d"`；`ServerStatusPinger` 的线程名是 `"Server Pinger #%d"`（`ServerSelectionList.java:62`）；`RealmsConnect` = `"Realms-connect-task"`（`RealmsConnect.java:40`）；单人内存连接在主线程/无此名。因此 thread-name 过滤 + pending 目标确实能排除 ping/Realms/单人。**不要把前缀写成 `"Server Connector"` 以外的宽泛判断**，也不要用 thread name 精确等于某个编号。
  - 另一个 mod 若也用 `"Server Connector #..."` 线程名并调用 `Connection.connect` 的概率极低；若想更稳，可在 `startConnecting` HEAD 同时保存 `Thread.currentThread().getId()` 并用 `InheritableThreadLocal` 显式传递（并仍然做 pending 检查）。
- pending 生命周期：
  - `startConnecting` HEAD 要先复刻原版的早退条件 `if (mc.screen instanceof ConnectScreen) return;`，**早退时不要覆盖 pending**；否则重入的失败调用会污染正在进行的连接目标。
  - 非 QUIC 目标（未 opt-in）要把 pending 置空，不能沿用上一次的 pending；`Connection.connect` handler 里 pending 为空时必须原样返回 `original`（fail-open）。
  - handler 若把 `original` 换成桥地址，建议原子地“消费”该 pending（`compareAndSet`/`remove`）并在桥失败时明确处理；若原线程在 `resolveAddress` 阶段被取消（`aborted` 为 true），它不会调用 `Connection.connect`，pending 只能靠下一次 `startConnecting` 覆盖或加超时清理。
  - `ConnectScreen.startConnecting` 可能在多处被调用（列表/QuickPlay/transfer）；同一时刻 vanilla 的 `mc.screen instanceof ConnectScreen` 守卫只允许一个，但不要依赖“只有一个线程”的假设，使用 `volatile`/atomic。
- 记住 `Connection.connect` 还被 `RealmsConnect`、`ServerStatusPinger` 调用——即使你只在 `"Server Connector"` 线程重定向，也建议 handler 内部同时确认 `pending != null`，两层保险。

### 9.3 桥就绪与失败回退

- `QuicClientBridge` 的 loopback listener 必须在 `Connection.connect` 执行前已经 `bind` 并开始 `accept`（可以在 `startConnecting` HEAD 记录 pending 时同步完成，或在桥单例初始化时）。若还没 `bind` 就返回 `127.0.0.1:bridgePort`，用户会看到 `ConnectException` 的 `DisconnectedScreen`。桥应 `bind` 到 `127.0.0.1`（不要 `0.0.0.0`），端口取 `0` 临时端口并记录。
- `ModifyVariable` handler 中任何异常都应 catch 后返回 `original`（回退原版 TCP）；返回 `null` 会把 null 传进 `Connection.connect` → NPE，绝对不要。桥不可用同理回退。
- 桥连接失败/QUIC 握手失败后，调用方已经进入 `Connection` 的错误处理（`DisconnectedScreen`），**不会自动再尝试原 TCP 地址**；是否提供“失败后重试 TCP”的按钮/配置由你的 connector 设计决定（这一点是用户体验坑）。

### 9.4 其它复核结论

- `Connection.connect` 被 Youer 修改的情况：仅 `checkIPv6` 一行（上述 base vs patched 对比）；`ConnectScreen.startConnecting` 在 Youer 里完全未改（Youer patch 只在其匿名线程的 “unknown host” 分支加了 `logInitialPreferences()`）。故这两个注入点在本工作树稳。
- `Connection.address` 在 `channelActive` 后会变成 `127.0.0.1:bridgePort`（`Connection.java:158-161`）。**客户端源码中没有 `getRemoteAddress()` 的调用点**（grep 全 patched 源码只有 server 侧使用，以及 `Connection` 自己）；客户端日志中的 `getLoggableAddress` 会打 loopback，无功能影响。若要给 UI/诊断保留真实地址，另在 `QuicClientBridge` 里存原始 `host:port`。
- `ServerAddress.getHost()` 取到的是经 `IDN.toASCII` 的主机（`ServerAddress.java:24-30`）；`ServerNameResolver` 解析后的 `InetSocketAddress.getHostName()` 可能与输入 UI 字符串大小写/形态略有差异（vanilla 行为）。记录 pending 时建议同时记 `address.getHost()+":"+address.getPort()` 与 `ServerData.ip` 以备核对。
- `Connection.connect` 不属于 `Connection` 那些被 Paper 重写的 `send`/`disconnect`/`setupEncryption` 路径；`@ModifyVariable` 仅改实参，不改变 `Bootstrap`/pipeline/`ReadTimeoutHandler(30)`，所以不会破坏 `6.4` 提到的 Youer 线程/pipeline 语义。
- 仍需实际验证：Mixin 实际注入（尤其 `ordinal` 是否命中）、`"Server Connector #"` 线程上 `InheritableThreadLocal`/pending 是否按预期、桥 listener 的竞态与异常回退、以及真实登录握手（`ClientHandshakePacketListenerImpl`）的 host 是否仍为原始地址。
