# 验证记录

## 1. 基线

- 环境：Windows 11、JDK 21.0.11（`D:\lsfdc\IDE\jdk-21`）、Gradle wrapper 9.8.1、ModDevGradle 2.0.148。
- 游戏/加载器：Minecraft 1.21.1、NeoForge 21.1.264、Java 21。
- Youer 对应源码工作树：`D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat`（HEAD `b85b26e0`）。
- 该工作树的 `projects/youer/build/libs/youer-1.21.1-b85b26e0-server.jar` 与 `D:\lsfdc\Services\神秘红薯服务器\youer-1.21.1-b85b26e0-server.jar` 的 SHA-256 都是 `C91552AA68FB998979A17B6DF2AED3817BD29280266B16630DBD31BCCE351767`。
- 证据索引：`docs/research/baseline.md`、`docs/research/kwik-api.md`、`docs/research/transport-api.md`。

## 2. 自动化测试（Phase 1 基线）

命令：

```powershell
$env:JAVA_HOME = 'D:\lsfdc\IDE\jdk-21'
.\gradlew.bat build --no-daemon
```

结果：`BUILD SUCCESSFUL`；`CertificatePinAndTlsTest` 6/6、`QuicTransportIntegrationTest` 7/7，合计 **13 个测试，0 失败，0 错误**。

覆盖内容：

- pin 字符串解析（裸 hex、`host:port=hex`、IPv6 方括号、列表/注释）、SHA-256、作用域与大小写；
- RSA-2048 自签证书生成、DNS/IP SAN、PEM 证书/私钥保存和重新加载；
- PinnedTrustManager 接受匹配证书、拒绝错误 pin、拒绝/记录过期证书、检查有效期；
- 真实 Kwik 回环：握手 + 客户端发起双向流、4 MiB+137 字节的数据回声逐字节一致；
- 错误 pin → `QuicSecurityException(PIN_MISMATCH)` 且 `fallbackAllowed=false`；
- 无监听 UDP 端口 300 ms 超时 → `QuicUnavailableException` 且 `fallbackAllowed=true`（可回退）；
- ALPN 不匹配 → 不可用/可回退；未授权方向的流被拒绝；close 后 UDP 端口可重新绑定；
- pin 是身份依据：证书只匹配 localhost 时，通过 `127.0.0.1` + 正确 pin 仍能成功（因此 hostname 匹配不参与判断，证书指纹与 checkValidity 仍然强制执行）。

> 环境备注：本机访问 `maven.neoforged.net` 会超时。仓库配置优先走 BMCLAPI 镜像；本机已缓存的 NeoForged 构件被复制到 `.research/local-maven`，ModDevGradle 2.0.148 本身从 `gradle/local-repo` 解析。`.research/` 是本地缓存、不纳入交付源码；正常公网环境无需这些步骤。

## 3. 真实双端 smoke（开发环境）

开发测试配置：`run/server.properties` 设 `online-mode=false`、`server-port=25570`（25565 已被本机另一 Java 进程占用，未动它）；`run/eula.txt` 为 `eula=true`；超平坦世界。

### 3.1 专用服务端

`gradlew runServer`（NeoForge 21.1.264 / MC 1.21.1）。mod list 包含 `LSF QUIC Transport 0.1.0-alpha.1 (lsf_quic)`；服务端完成启动后产生以下日志：

- 自动生成 `run/config/lsf_quic/server-cert.pem` 与 `server-key.pem`；
- 打印证书 SHA-256 pin：`023a1908…f1116c1`（仅本次测试证书）；
- `LSF QUIC listening on ...:25570 (alpn=lsf-quic/1); TCP listener untouched ...`；
- 原版 TCP listener 同时在 25570 上正常监听（`Starting Minecraft server on *:25570`）。

> 首次启动曾出现 `NoClassDefFoundError: org/bouncycastle/...`。原因：NeoForge 1.21.8 及以下在 dev run 中不会自动加载普通 `implementation` 库；按 NeoForged 文档加入 `additionalRuntimeClasspath`（对每个 jarJar 库）后解决。**生产 JAR 不依赖这项 dev 修复**：BouncyCastle 等 7 个库作为嵌套 JAR 在 `META-INF/jarjar` 中。

### 3.2 用独立探针验证 QUIC 到 Minecraft 服务端

使用 `QuicClientTransport` 连接 `127.0.0.1:25570`，校验证书 pin，然后发送真实 1.21.1 状态握手 + Status Request + Ping Request。

结果：

```text
STATUS_JSON={"isModded":true,"description":"LSF QUIC Dedicated Test Server","players":{"max":4,"online":0},"version":{"name":"1.21.1","protocol":767}}
PONG_MATCH=true
```

证据：`docs/evidence/quic-status-probe.log`。这证明服务端的 QUIC Endpoint → 回环 TCP 桥 → 原版 `ServerConnectionListener` → 原版状态响应/ Pong 的链路，而不是仅有一个能握手的空壳。

### 3.3 真实 Minecraft 客户端登录（Mixin + 客户端桥）

1. 在客户端配置 `trusted_server_pins = ["127.0.0.1:25570=023a1908…f1116c1"]`。
2. `gradlew runClientJoinTest`（`--quickPlayMultiplayer 127.0.0.1:25570`）启动开发客户端。首次出现的 Minecraft 无障碍欢迎页需在窗口点一次 Continue；之后 QuickPlay 自动加入。
3. 客户端日志：`ConnectScreen: Connecting to 127.0.0.1, 25570` → `LSF QUIC connected to 127.0.0.1:25570 via QUIC ...; stream 0`。
4. 服务端日志：`Dev[/127.0.0.1:51779] logged in with entity id 1 ...`、`Dev joined the game`；客户端进入世界并渲染区块/玩家（证据截图：`docs/evidence/client-ingame.png`）。这覆盖了 Handshake / Login / Configuration / Play 的进入世界路径和 NeoForge 通道协商，且 Minecraft 自己的编码、压缩、加密、状态机没有被替换。
5. 关闭客户端窗口：客户端日志 `Stopping!`、`LSF QUIC session 1 ... ended (closed)`，客户端 Gradle 任务 `BUILD SUCCESSFUL`；服务端日志 `Dev lost connection: Disconnected`、`Dev left the game`。

完整摘录：`docs/evidence/quic-login-excerpt.log`。

> 时间顺序说明：上述真实客户端 smoke 完成后，lead 又收紧了 `QuicClientBridge` 的回退边界（只在 QUIC session 建立前允许 TCP fallback，session 建立后绝不中途回退），随后重新执行 `gradlew build` 通过（13/13 tests）。该安全重构之后没有再次重复完整客户端 smoke。

测试使用了开发客户端默认用户名 `Dev` 和 offline-mode 服务端；**没有用正版账号验证 online-mode 登录**。

### 3.4 本轮没有验证的路径

- 服务端正常停服的 `ServerStoppingEvent` 清理：本轮 smoke 最后强制结束了测试服务端进程（未走停服事件）。客户端关闭的半关闭/清理路径已验证。
- 真实客户端 Tcp 回退：已验证传输层“无监听/超时/ALPN 不匹配 → fallbackAllowed=true”的单元/集成测试；未再启动一个无 QUIC 的目标做完整客户端回退 smoke。
- 错误 pin、`fallback_tcp=false`、配置热重载、UDP 被防火墙静默丢弃的延迟体验（客户端会等 `connect_timeout_ms`，默认 1500 ms 后回退）。
- Youer 实际服务端 JAR 运行、Velocity/代理环境、`prevent-proxy-connections=true`、正版登录。
- 多 Stream、优先级、性能对比：属于尚未实现的后续阶段。

## 4. 产物与证据清单

- 模组 JAR（最新，含 Phase 2C 硬化与 Youer 验证）：`build/libs/lsf_quic-0.1.0-alpha.1.jar`，9,619,833 bytes，SHA-256 `5D9CBDE62238FD0959CB0E92609BA2641AFF766A908BC2FFD361B83A841BE237`（7 个嵌套库，`META-INF/jarjar/metadata.json`、`META-INF/neoforge.mods.toml`、`lsf_quic.mixins.json` 完整）。
- 测试 XML：`build/test-results/test/TEST-*.xml`（当前 49 tests / 0 failures，见 §7.2 与 §8.4）。
- 证据：`docs/evidence/quic-status-probe.log`、`docs/evidence/quic-login-excerpt.log`、`docs/evidence/client-ingame.png`、`docs/evidence/packet-aware-smoke.log`、`docs/evidence/packet-aware-f3-moved.png`、`docs/evidence/packet-aware-play-list.png`、`docs/evidence/packet-aware-youer-smoke.log`、`docs/evidence/packet-aware-youer-f3-moved.png`、`docs/evidence/packet-aware-youer-help.png`、`docs/evidence/packet-aware-online-blocked.log`、`docs/evidence/packet-aware-youer-online-blocked.png`、`docs/evidence/packet-aware-fallback-and-pin.log`、`docs/evidence/packet-aware-youer-tcp-fallback.png`、`docs/evidence/packet-aware-wrong-pin.png`、`docs/evidence/packet-aware-youer-interaction.log`、`docs/evidence/packet-aware-youer-armor-stand.png`、`docs/evidence/packet-aware-youer-teleport.png`、`docs/evidence/packet-aware-youer-disconnect.png`、`docs/evidence/tcp-baseline-chunk-comparison.log`、`docs/evidence/tcp-baseline-generated-chunks.png`、`docs/evidence/tcp-baseline-fresh-chunks-waiting.png`、`docs/evidence/phase1-tunnel-regression.log`、`docs/evidence/packet-aware-online-success.log`、`docs/evidence/packet-aware-online-success.png`。

## 5. 下一阶段增量（2026-12-20）

- Git：`main` 分支；`52349ac` 初始 Phase 1 提交，`34fa7cd` 下一阶段计划，`ee9712b` Phase 2A 审计。初次提交前确认 `.research/`、`build/`、`run/`、`ce.lsfstudio.top_nginx/` 未被纳入。
- Phase 2A：`docs/research/minecraft-network-pipeline.md` 完成四条调用链、状态切换、加密/压缩时序、threading、Youer 差异与方案 A/B 取舍。静态审计；未做 online-mode 实测。
- Phase 2B 基础：新增 `top.lsfstudio.quic.protocol.v2` 的 Frame/FrameDecoder/FrameCodec/FrameType/StreamType/ProtocolLimits/PacketEnvelope/ProtocolVersion 及 `docs/protocol/lsf-quic-v2.md`。
- 新增测试：`FrameCodecTest` 11、`FrameDecoderTest` 9；全量 `gradlew build` 通过，共 **33 个测试，0 失败**（Phase 1 的 13 + Frame v2 的 20）。
- Phase 2B 时 JAR 大小 9,591,186 bytes，SHA-256 `99E0FAC3E03D2CAD175E486E2289E9FE0330F7C53364C78AEBF4DE4D99215DB9`（随后被 Phase 2C 构建覆盖）。
- **尚未做**：Frame 尚未接入 Minecraft；未修改 ALPN/运行时默认行为；未做 2B 的 cipher-skip、pipeline 集成、online-mode 测试、多 Stream/WDRR/依赖。
## 6. Phase 2C 第一批（feature/phase-2c-packet-transport，2026-12-20）

- 分支：`feature/phase-2c-packet-transport`；基线 main@6d31c7d；起点提交 `09198aa`（收录最终路线图）。
- 新文档：`docs/research/packet-pipeline-integration.md`（四向数据流、handler 插入位置、cipher/compression/filter 处理、context 绑定与 pre-connect 时序）。
- 新代码：`top.lsfstudio.quic.connection` 的 `TransportMode`（TCP / QUIC_TUNNEL_V1 / QUIC_PACKET_V2）、`LsfConnectionContext`（状态机、独立进出站 sequence 1..0xFFFFFFFF、close action）、`LsfConnectionContextRegistry`（临时 handoff，后续 §11 从 port-only 升级为完整 resolved loopback endpoint）、`QuicConnectionNegotiator`（ALPN `lsf-quic/2` preflight + context/session 返回）。
- 传输层扩展：`QuicServerTransport.Builder.additionalProtocol(alpn, handler)` 支持同一 UDP 端口注册多个 ALPN handler；`QuicProtocol.ALPN_PACKET_V2 = "lsf-quic/2"`。
- 测试：`LsfConnectionContextTest` 7、`QuicConnectionNegotiatorTest` 3（真实 QUIC 回环：v2 ALPN 选中独立 handler、错误 pin 保持安全失败且不会到达 handler、仅 v1 server 返回可回退的 unavailable）。全量 **43 个测试，0 失败**，`gradlew build` 成功。
- 首批基础提交时 JAR（后被 §7 的接入构建覆盖）：9,603,064 bytes，SHA-256 `6631C274DEC4A98B9CA3FDBB69BD681B9B21CBDF585D668C4E6B52CFBA7DC1FA`。
- 当时**尚未完成**（后由 §7 部分完成）：Packet adapters、channelActive 安装 context、cipher/compression 跳过、真实 Minecraft 进服测试、online-mode Youer 测试。
## 7. Phase 2C Packet-aware 接入与首次端到端 smoke（2026-12-20）

### 7.1 实现内容

- 新开关（默认均为 false，保持 Phase 1 行为）：`client.packet_aware`、`server.packet_aware`。
- Client：`QuicClientBridge` 在创建 loopback listener 之前先执行 `QuicConnectionNegotiator.negotiatePacketV2`（ALPN `lsf-quic/2`）；成功后才把 context 以 loopback port 注册 handoff 并返回 loopback 地址，所以 Minecraft Login 尚未开始。不可用按既有 Phase1/TCP 选择路径回退；`QuicSecurityException` 仍不回退。
- Server：`QuicServerService` 在 `server.packet_aware=true` 时用 `additionalProtocol` 注册 `lsf-quic/2` 的独立 handler。该 handler 先 bind 一个 backend socket、以其 source port 登记 context 后再 connect 本地 Minecraft listener，然后把 raw LSF Frame bytes 桥到 backend（由 Minecraft 侧 adapter 解析）。
- `LsfPacketPipeline.onChannelActive`（`ConnectionIntegrationMixin` 的 TAIL 注入）按 remote port 取 context，装 `lsf_frame_in` 到 `splitter` 之前、`lsf_frame_out` 到 `prepender` 之前；channelInactive 关闭 context。`LsfConnectionContextRegistry.clearServerHandoffs` 供服务端 stop 清理。
- `LsfFrameOutboundHandler`：prepender 后 `[VarInt len][packetId VarInt + payload]` → 校验长度 → 取 packetId → `Frame v2 MINECRAFT_PACKET/CONTROL/priority0`。`LsfFrameInboundHandler`：FrameDecoder → type/stream/priority/packetId 校验 → **全部通过后才提交 inbound sequence** → 还原 vanilla 外层帧交回原版 splitter。
- `ConnectionIntegrationMixin` 对 packet-aware context：在 `Connection.setEncryptionKey(Cipher,Cipher)`（正常 NeoForge）或 `Connection.setupEncryption(SecretKey)`（Youer，require=0 optional）HEAD 设置 `encrypted=true` 并取消；`setupCompression(int,boolean)` 取消，两端均不使用 MC cipher/zlib（QUIC TLS 承担传输加密）。普通 TCP/Phase1 v1 context 原样放行。
- 测试依赖：`build.gradle` 仅增加 testImplementation Netty 4.1.97（EmbeddedChannel 单测用，不进 JAR）。
- 注册 common mixin：`lsf_quic.mixins.json` 的 `mixins` 增加 `ConnectionIntegrationMixin`。

### 7.2 自动化测试

`gradlew build --no-daemon --console=plain`：`BUILD SUCCESSFUL`，**49 个测试，0 失败，0 错误**（含 §8.4 的硬化测试）：

- Phase 1 基线 13（CertificatePinAndTlsTest 6 + QuicTransportIntegrationTest 7）；
- Frame v2 codec 20（FrameCodecTest 11 + FrameDecoderTest 9）；
- Phase 2C foundation 10（LsfConnectionContextTest 7 + QuicConnectionNegotiatorTest 3）；
- Frame adapters 6（LsfFrameAdapterTest，EmbeddedChannel：outbound/inbound 字节往返、分片、packetId/sequence/type 拒绝、prepender 解析异常、packet-transport 限制覆盖完整 Varint21 wire range）。

发现并修复：inbound adapter 原本先提交 sequence 再校验 packetId，导致被拒绝帧推进期望序列；已改为所有字段通过后才提交，并由测试锁定。

### 7.3 真实双端 smoke（开发环境，offline-mode）

环境：**普通 NeoForge 21.1.264 dev 客户端** ↔ **普通 NeoForge 21.1.264 dev 专用服务端**（`gradlew runServer` / `runClientJoinTest`）；Minecraft 1.21.1；`server-port=25570`；`online-mode=false`。**不是 Youer 服务端，也没有验证正版 online-mode。**

配置：`run/config/lsf_quic-common.toml`（ignored）中 `client.packet_aware=true`、`server.packet_aware=true`、pin 指向 25570 的自签证书。

结果：

- 客户端日志 `LSF QUIC packet-aware connected ... via ALPN lsf-quic/2 (stream 0)`；两端均记录 `packet-aware pipeline attached: context=1 ...`。
- 运行时 handler 列表（channelActive 时刻）：客户端 `[timeout, lsf_frame_in, splitter, FlowControlHandler#0, inbound_config, lsf_frame_out, prepender, encoder, hackfix, packet_handler]`；服务端 `[timeout, legacy_query, lsf_frame_in, splitter, FlowControlHandler#0, decoder, lsf_frame_out, prepender, outbound_config, hackfix, packet_handler]`。在协议 setup 前，`lsf_frame_out` 紧跟 prepender、`lsf_frame_in` 紧跟 splitter；与 §1.1 设计一致。
- 服务端 `Dev[...] logged in with entity id 1`、`Dev joined the game`；客户端进入世界（`Loaded 2 advancements`）。这条链路覆盖 Handshake → Login → Configuration → Play 的进服流程。
- Run 1：按住 W 约 1.2 秒后，F3 显示 XYZ 4.396 / -60.00000 / 2.320（出生 z=-3.5），说明 serverbound 移动被接受（`docs/evidence/packet-aware-f3-moved.png`）。
- 执行 `/list`，服务端返回 `There are 1 of a max of 4 players online: Dev`（`docs/evidence/packet-aware-play-list.png`），证明 Play 阶段 serverbound 命令与 clientbound 系统消息往返。
- 关闭客户端窗口：客户端 `Stopping!` 后 `packet-aware session 1 ... ended (relay error)`、`BUILD SUCCESSFUL`；服务端 `Dev lost connection: Disconnected`、`Dev left the game`。`relay error` 只是 pump 在 channelInactive 关闭 QUIC 时观测到关闭，不是登录失败。
- 重建最终 JAR 后（加入 handler 列表日志与 sequence 提交修复）再次跑 Run 2（同一路径），登录、`/list`、断开均通过。

证据摘录：`docs/evidence/packet-aware-smoke.log`；截图：`docs/evidence/packet-aware-f3-moved.png`、`docs/evidence/packet-aware-play-list.png`。

### 7.4 已知限制 / 尚未验证

- §7.3 只验证普通 NeoForge 服务端；**Youer b85b26e0 实服 offline-mode 见 §8，online-mode 正版账号验收已通过（见 §12）**。
- **online-mode=true 已通过验收（见 §12）**：使用已认证正版客户端后，客户端 `setEncryptionKey` 与 Youer `setupEncryption` 的 cipher 跳过都真实执行并记录，`encrypted=true`，正版账号成功进入世界并正常断开。§8.3 无正版账号时的阻塞记录仅作历史留档。
- 尚未系统验证：真正的攻击/放置/使用物品交互（§10 只验证了 gamemode/实体/传送命令）、secure chat / ProfileKeyPair、ServerTransfer、独立的 NeoForge custom payload 专项、多个玩家、真实大规模区块流量、性能。正版 online-mode 登录（§12）、玩家命令/实体/传送基础（§10）、区块基线（§10.1）、QUIC 中途断开（§10.2）、pin 错与回退（§9）已补测。
- `client.packet_aware`/`server.packet_aware` 默认 false；未默认开启。Phase 2C 现在使用 `ProtocolLimits.PACKET_TRANSPORT`：`maxPacketSize=(1<<21)-1=2,097,151`、`maxFrameSize=2,097,176`，覆盖完整 Varint21 wire packet；无压缩上限从 1MiB 提升到 2MiB 后仍未专门做大区块/传送测试。
- 未测试带实际全部 mod/plugin 的生产部署或独立 NeoForge 服务端 JAR；本次是 Gradle dev 客户端 + 隔离 Youer b85b26e0 server jar。
- 已知架构限制（review 记录）：经回环桥接后服务端看到的玩家远端地址均为 127.0.0.1，`prevent-proxy-connections` 必须保持 false；否则正版 `hasJoinedServer` 可能失败且 IP 封禁/日志语义不准确。
- 多 Stream、优先级、WDRR、依赖、诊断 UI 均未实现（属于后续 Phase）。
- 在收尾时通过停止 Java 进程结束 dev 服务端（不是 ServerStoppingEvent 路径），与 Phase 1 相同；客户端断开清理已验证。
## 8. Youer b85b26e0 实服验证（2026-12-20）

### 8.1 环境

- 隔离测试目录：`.research/youer-test`（ignored）；启动真实 `youer-1.21.1-b85b26e0-server.jar`（Youer 1.21.1-b85b26e0 / NeoForge 21.1.264 / MC 1.21.1），JDK 21；`127.0.0.1:25570`。
- 只加载 `lsf_quic-0.1.0-alpha.1.jar`，0 个插件；初始 `online-mode=false`、`prevent-proxy-connections=false`；证书/pin 复用测试自签证书（`023a1908…1116c1`）。
- **线上 Youer 服务端 PID 3688（TCP 25565）未触碰**；测试结束后 25570 已关闭，测试配置恢复 `online-mode=false`。
- 客户端：普通 NeoForge 21.1.264 dev 客户端（`runClientJoinTest`，quickPlay 127.0.0.1:25570），`client.packet_aware=true`。

### 8.2 Offline-mode 结果（通过）

- 日志版本行：`此服务器正在运行 Youer 版本 1.21.1-b85b26e0 ... NeoForge 版本 21.1.264`；`LSF QUIC listening ...:25570 (alpn=lsf-quic/1, packet_aware=true)`。
- 客户端 `ALPN lsf-quic/2 (stream 0)` → 两端 `packet-aware pipeline attached context=1`；Youer 的 handler 列表为 `[timeout, legacy_query, lsf_frame_in, splitter, FlowControlHandler#0, decoder, lsf_frame_out, prepender, outbound_config, hackfix, packet_handler]`，`lsf_frame_in` 紧邻 splitter、`lsf_frame_out` 紧邻 prepender。
- Dev 登录成功（`Dev /127.0.0.1:24652 logged in with entity id 1`），进入世界；Run A 中按住 W 后 F3 显示 XYZ -4.5 / -60 / 4.54，且显示 `Youer server 10 tx 8 rx`；`/help` 返回了帮助页（`docs/evidence/packet-aware-youer-f3-moved.png`、`packet-aware-youer-help.png`）。
- 在 Youer 测试服上 `/list`/`/minecraft:list` 对 Dev 返回 `Unknown or incomplete command`（服务器日志称命令已 issued）；`/help` 正常。这是该 Youer 实例的命令注册/权限差异，不是传输层断线；命令往返证据采用 `/help`。
- 关闭客户端后正常断开（Youer：`Dev lost connection: 连接中断`、`Dev退出了游戏`；客户端 `BUILD SUCCESSFUL`）。
- **Run B（硬化后 JAR）再次登录成功**，并新增关键诊断：
  - 客户端：`LSF QUIC packet-aware: skipped vanilla compression setup (threshold=256, validate=false)`
  - Youer：`LSF QUIC packet-aware: skipped vanilla compression setup (threshold=256, validate=true)`
  - 这证明 common `ConnectionIntegrationMixin` 的 `setupCompression(IZ)V` 注入在 Youer 运行时确实命中；也解释了若两端一端安装压缩一端跳过会断线的风险已被正确处理。
- 摘录：`docs/evidence/packet-aware-youer-smoke.log`。

### 8.3 Online-mode 首次尝试（无正版会话，阻塞；后由 §12 解除）

- 把隔离测试服改为 `online-mode=true`（`prevent-proxy-connections=false`）后，普通 NeoForge 客户端仍成功建立 `lsf-quic/2` 并挂上 Packet-aware pipeline，但随后在客户端界面显示：`Failed to connect to the server` / `Failed to log in: Invalid session (Try restarting your game and the launcher)`。
- 原因（源码确认）：普通客户端 `ClientHandshakePacketListenerImpl.handleHello`（`ClientHandshakePacketListenerImpl.java:130-142`）在 `shouldAuthenticate()` 为 true 时，先在 IO 线程执行 `authenticateServer(s)` → `MinecraftSessionService.joinServer(profileId, accessToken, hash)`（:157）。dev 用户名 `Dev` 没有正版 access token，抛 `InvalidCredentialsException` → 映射为 `disconnect.loginFailedInfo.invalidSession`（:161-162），**在发送 `ServerboundKeyPacket` 和调用 `setEncryption` 之前就断开**。
- 因而这次尝试没有到达 `handleKey`/`setupEncryption`：客户端与 Youer 日志均没有 `skipped Minecraft stream cipher setup via setEncryptionKey/setupEncryption` 诊断行。`docs/evidence/packet-aware-online-blocked.log`、截图 `docs/evidence/packet-aware-youer-online-blocked.png`。
- **当时结论：online-mode 正版登录未验证。** 该阻塞已由 §12 解除：用户提供正版账号并使用 PCL 启动的客户端后，普通 NeoForge 21.1.264 客户端成功通过 Youer online-mode，客户端 `setEncryptionKey` 与 Youer `setupEncryption` 的 cipher 跳过均已在日志中实机确认。

### 8.4 审查后的硬化与最终自动化结果

- `LsfPacketPipeline.onChannelActive` 增加了 loopback 地址检查，`install` 要求 context 处于 ACTIVE；`QuicClientBridge` 在 thread start 失败时移除已登记的 loopback handoff；这些对应 review 的 context handoff 风险。后续 §11 把 registry key 从 port-only 升级为完整 resolved loopback endpoint。
- Phase 2C 改用 `ProtocolLimits.PACKET_TRANSPORT`（`maxPacketSize=2,097,151`，`maxFrameSize=2,097,176`），覆盖完整 Varint21 wire packet 长度，避免无压缩下超过旧的 1MiB 硬上限（review H3）。
- 新增诊断日志：`skipped vanilla compression setup`、`skipped Minecraft stream cipher setup via setEncryptionKey/setupEncryption`；并增加 protocol limits 单测（+1）。
- 此时（§8 验收时）：`gradlew build` 成功；**49 tests，0 failures/0 errors**。随后 §11 的 endpoint-key 硬化重新构建，最终 JAR：9,619,833 bytes，SHA-256 `5D9CBDE62238FD0959CB0E92609BA2641AFF766A908BC2FFD361B83A841BE237`。
- 仍未处理/需排期：`setupCompression` 取消也跳过 Paper 的 COMPRESSION_THRESHOLD_SET/COMPRESSION_DISABLED 事件；插件可在 splitter 前插 handler（`ChannelInitializeListener`）可能与 `lsf_frame_in` 次序冲突；服务端 stop 与 register handoff 的竞态；`prevent-proxy-connections` 必须 false 与真实 IP 语义；带宽/内存/性能与多玩家。
## 9. 验收矩阵补测：live 回退与 pin 错误（2026-12-20 晚）

环境仍为隔离 Youer b85b26e0（25570，offline-mode 初始），普通 NeoForge 21.1.264 dev 客户端；线上 25565/PID 3688 未动。

### 9.1 QUIC 不可用 → TCP 回退（通过）

- 配置：测试服 `server.enabled=false`（关闭 QUIC listener，TCP listener 仍在 25570）；客户端 `packet_aware=true`。
- 客户端日志：`packet-aware negotiation unavailable ... (Connection timed out after 1500 ms); continuing with the Phase 1/TCP selection path` → 现有 Phase 1 路径也失败（再等 1500 ms）→ `LSF QUIC unavailable ... falling back to TCP` → `LSF TCP fallback connected ... transport for this session is TCP` → `Dev joined the game`。
- 服务端日志：`LSF QUIC server is disabled by config; vanilla TCP remains available` → `Dev加入了游戏` / `Dev[...] logged in ...`；无 `packet-aware pipeline attached`。
- 结果：客户端在约 3 秒内回退到普通 TCP 并正常进服，证明 QUIC 不可用回退路径仍可用；同时说明开启 packet_aware 但服务端不支持时会多等一轮 1500 ms（Phase1 也尝试一次）。
- 证据：`docs/evidence/packet-aware-fallback-and-pin.log` §A、`docs/evidence/packet-aware-youer-tcp-fallback.png`。

### 9.2 错误 pin → 安全失败，不回退（通过）

- 配置：测试服 `server.enabled=true`、`packet_aware=true`、`online-mode=false`；客户端 pin 临时改为 64 个 0（之后已恢复原 pin）。
- 客户端日志：`LSF QUIC packet-aware security failure for 127.0.0.1:25570; refusing any fallback: ... (PIN_MISMATCH): ... expected 000... but got 023a...` → `ConnectScreen: Couldn't connect to server`；界面截图显示 `Failed to Quick Play` 与指纹错误。
- 服务端日志没有新的 `packet-aware pipeline attached`、没有 `Dev joined the game`；未建立 QUIC 或 TCP 会话。
- 结果：packet-aware 预检的 PIN_MISMATCH 被识别为安全失败并拒绝回退 TCP；与单测 `QuicConnectionNegotiatorTest.pinMismatchIsASecurityFailureAndNotAFallback` 一致。
- 证据：`docs/evidence/packet-aware-fallback-and-pin.log` §B、`docs/evidence/packet-aware-wrong-pin.png`。

### 9.3 仍未补测

- ~~QUIC 会话建立后中途断开~~、~~玩家命令/实体更新/传送基础~~ 已在 §10 补测；
- 多个玩家；
- NeoForge payload 通道专项、安全聊天/ProfileKeyPair、ServerTransfer；
- online-mode 已由 §12 的正版会话通过验收。
## 10. 交互、实体、传送与中途断线补测（2026-12-20 晚）

环境同一隔离 Youer b85b26e0（25570，offline-mode，仅 lsf_quic）；测试 `ops.json` 给 Dev op 权限（仅 ignored 测试目录）；客户端仍为普通 NeoForge 21.1.264 dev 客户端，ALPN `lsf-quic/2`。

### 10.1 已观察到的结果

- `/gamemode creative` 成功执行，客户端显示 `Set own game mode to Creative Mode`，快捷栏/能力更新。
- `/summon minecraft:armor_stand -4.0 -60 6` 后客户端真实显示盔甲架（截图 `packet-aware-youer-armor-stand.png`），`/data get entity ... Pos` 返回 `[-4.0d, -60.0d, 6.5d]`：证明实体 spawn/数据包通过 Frame v2 到达。
  - 同一测试里 zombie/pig 的 summon 命令成功但随后 `@e[type=...]` 查询不到（测试服 difficulty=peaceful）；原因未深究，不据此判失败。
- `/tp Dev 100 -60 100` 成功，客户端收到 `Teleported Dev to 100.5,-60,100.5`，随后 `/data get entity @s Pos` 返回新坐标；F3 的 Targeted Block 位于该处（100,-61,105 grass_block）。
- 初测时 Packet-aware 在传送到未生成的 100,100 后 F3 持续显示 `Waiting for chunk...`（>10 秒）。
- **TCP 基线对比（同 Youer、同一世界，CLIENT 经 TCP fallback 连接）**：
  - 传送到已经由前次生成过的 100,100：约 1.2 秒后 F3 不再显示 waiting，XYZ 100.5/-60/100.5，chunk 154（`docs/evidence/tcp-baseline-generated-chunks.png`）。
  - 传送到全新远点 5000,5000：2.5 秒与 >20 秒后 F3 同样显示 `Waiting for chunk...`，XYZ 5000.5/-60/5000.5，chunk 197（`docs/evidence/tcp-baseline-fresh-chunks-waiting.png`）。
  - 结论：fresh far chunk 的 “Waiting for chunk...” 在 plain TCP 上也复现，**不是 Packet-aware 特有回归**；已生成区块的快速加载和初始进服区块加载都正常。Youer dev 测试世界生成/加载新远处区块较慢，后续可用“已生成区块快速传送”作为区块流式加载验证。

### 10.2 QUIC 中途断开（通过不回退要求）

- 在客户端仍进服时强制杀掉测试 Youer 进程（Stop-Process），未给服务端发 stop。
- 客户端没有重连/切 TCP；约 30 秒（等于 `client.idle_timeout_ms=30000`）后 `LSF QUIC packet-aware session 1 ... ended (relay error)`，随后 `Client disconnected with reason: Timed out`，界面 `Connection Lost / Timed out / Back to Server List`。
- 21:33:37 到 21:34:33 客户端日志中没有 `LSF QUIC unavailable`、`falling back`、`LSF TCP fallback` 或重连行；没有复用旧会话走 TCP。
- 证据：`docs/evidence/packet-aware-youer-interaction.log`、`docs/evidence/packet-aware-youer-disconnect.png`。

### 10.3 仍未覆盖

- 多个玩家并发、NeoForge payload 通道专项、secure chat/ProfileKeyPair、ServerTransfer；
- online-mode 已由 §12 的正版会话通过验收。
- 真正的攻击/放置/使用物品尚未验证（§10 只测了命令、实体、传送）。

### 10.4 Phase 1 raw tunnel 实机回归（通过）

- 同一个隔离 Youer b85b26e0（25570，offline-mode），客户端临时设 `client.packet_aware=false`（server 仍 `packet_aware=true`），使用既有 Phase 1 路径（ALPN `lsf-quic/1`、TCP 字节流隧道）。
- 客户端日志：`LSF QUIC connected to 127.0.0.1:25570 via QUIC (127.0.0.1:25570); stream 0` → `Dev joined the game` → 关闭后 `LSF QUIC session 1 ... ended (closed)`；服务端 `Dev加入了游戏`/`Dev退出了游戏`。
- 两端都没有出现 `packet-aware connected` / `packet-aware pipeline attached`，说明共享的 `ConnectionIntegrationMixin` 在无 packet-aware context 时保持无害，Phase 1 raw tunnel 未被 Phase 2C 改动破坏。
- 证据：`docs/evidence/phase1-tunnel-regression.log`。客户端配置已恢复 `packet_aware=true`。

> 10.1 的基线证据：`docs/evidence/tcp-baseline-chunk-comparison.log`；Packet-aware 首次传送截图：`docs/evidence/packet-aware-youer-teleport.png`。

## 11. 后续缺陷修复：context handoff 改为完整 endpoint key（2026-12-20 晚）

- 评审 H2 指出 `LsfConnectionContextRegistry` 只按 port 匹配；在已加 `isLoopbackAddress()` 检查后，仍可能被同 loopback 地址上的另一连接用相同临时端口抢走 context。
- 代码 `b21baa7`：client/server 在登记时传入完整 resolved `InetSocketAddress`（client loopback listener 地址、server backend socket 的 local source endpoint）；`LsfPacketPipeline.onChannelActive` 用 channel 的完整 remote address 查询；registry 拒绝非 loopback 与未解析 endpoint。client `Thread.start` 失败清理改为移除完整 endpoint。
- `LsfConnectionContextTest` 更新：同端口不同地址 `127.0.0.2:40001` 不得取走 `127.0.0.1:40001` 的 context；非 loopback `192.0.2.10` 与 unresolved endpoint 被拒绝。
- 自动化：`gradlew build` 通过，仍 **49 tests，0 失败**；最终 JAR 9,619,833 bytes，SHA-256 `5D9CBDE62238FD0959CB0E92609BA2641AFF766A908BC2FFD361B83A841BE237`。
- 实机复测（最终 JAR，隔离 Youer b85b26e0 offline-mode）：普通 NeoForge 客户端 ALPN `lsf-quic/2` 登录成功，两端 `packet-aware pipeline attached`，两端 `skipped vanilla compression setup`，`Dev joined the game`，正常断开；无异常。证据 `docs/evidence/endpoint-key-hardening.log`。
- live 25565/PID 3688 未触碰；测试 25570 已停止；client config 恢复 `packet_aware=true`。

## 12. Online-mode 正版验收（2026-12-20 21:57，最终通过）

### 12.1 环境与客户端

- 隔离 Youer 1.21.1-b85b26e0 测试服（127.0.0.1:25570，仅 lsf_quic，0 插件）设为 `online-mode=true`、`prevent-proxy-connections=false`；仍使用 `.research/youer-test`（ignored），线上 PID 3688/25565 未触碰。
- 服务端和客户端均使用最终 JAR（9,619,833 bytes，SHA-256 `5D9C…E237`）；客户端为 PCL 启动的 **已认证正版账号 `LiSFeDCo_`**（正版验证，UUID `6a92ebb8-2813-4899-84b9-6e54289f9023`）的 Minecraft 1.21.1 / NeoForge 21.1.264 客户端（版本 `1.21.1-NeoForge_21.1.264`）。
- 客户端版本目录已加入 lsf_quic JAR 与 `config/lsf_quic-common.toml`（pin 127.0.0.1:25570、`packet_aware=true`）。PCL/游戏窗口为提权进程，CUA 只能截图；由用户点击 PCL「启动游戏」并在多人游戏中直连 `127.0.0.1:25570`，我通过日志与截图完成验证。**账号邮箱未写入任何仓库文件**。

### 12.2 结果（通过）

- 服务端日志：`LSF QUIC listening ... packet_aware=true`；`packet-aware pipeline attached context=1 ... handlers=[timeout, legacy_query, lsf_frame_in, splitter, FlowControlHandler#0, decoder, lsf_frame_out, prepender, outbound_config, hackfix, packet_handler]`。
- **服务端 cipher 跳过实机命中**：`LSF QUIC packet-aware: skipped Minecraft stream cipher setup via setupEncryption; Connection.encrypted=true (QUIC TLS supplies encryption)`。
- 正版登录验证：`UUID of player LiSFeDCo_ is 6a92ebb8-2813-4899-84b9-6e54289f9023`（User Authenticator）；随后 `skipped vanilla compression setup (threshold=256, validate=true)`、`logged in with entity id 1`、`加入了游戏`。
- 客户端日志：`Setting user: LiSFeDCo_`；`packet-aware connected ... via ALPN lsf-quic/2 (stream 0)`；pipeline 含 `lsf_frame_in` 紧邻 splitter、`lsf_frame_out` 紧邻 prepender；**`skipped Minecraft stream cipher setup via setEncryptionKey; Connection.encrypted=true`**；`skipped vanilla compression setup (threshold=256, validate=false)`。
- 用户按 Esc 回到世界后，截图可见玩家处于世界中（聊天显示 `LiSFeDCo_加入了游戏`）；随后按 Esc → 断开连接，服务端记录 `lost connection: 连接中断` / `退出了游戏`（22:00:05）。
- 证据：`docs/evidence/packet-aware-online-success.log`、`docs/evidence/packet-aware-online-success.png`。
- 测试后 25570 已停止，测试 `server.properties` 恢复 `online-mode=false`；客户端版本目录保留 mod/config（用户可继续用）。

### 12.3 这证明与尚未证明

证明：普通 NeoForge 21.1.264 正版客户端可通过 Packet-aware 单流路径连接 Youer b85b26e0 online-mode 实服；`setEncryptionKey` 与 `setupEncryption(SecretKey)` 的 cipher 分流都在实机命中且未安装 MC cipher handler，`encrypted=true` 保留；`setupCompression` 两端一致跳过。

未专门覆盖：secure chat/ProfileKeyPair 的端到端行为、ServerTransfer、攻击/放置/使用物品、多玩家、非零插件集、`prevent-proxy-connections=true` 场景（应保持 false）、真实大规模性能。

## 13. Phase 2C 验收对照（路线图 §3.7）

- [x] QUIC 在 Login 开始前完成协商（`QuicConnectionNegotiator` 在 loopback 地址返回前完成；offline/online smoke 日志）。
- [x] Connection 上下文正确绑定（每连接 context=1，loopback endpoint key + Channel attribute；单测与 runtime handler 日志）。
- [x] Frame v2 真正承载 Minecraft Packet（`lsf_frame_out`/`lsf_frame_in`、prepend/split 复原、EmbeddedChannel 测试；offline/online 实机）。
- [x] 单条 QUIC Stream 双向正常（stream 0；移动、命令、实体、断开）。
- [x] Login / Configuration / Play 正常（普通 NeoForge 服务端与 Youer b85b26e0 offline/online 均通过）。
- [x] 普通 NeoForge 21.1.264 客户端通过 Youer online-mode 实测（§12，正版账号 LiSFeDCo_）。
- [x] NeoForge Payload 正常（NeoForge 客户端↔Youer 正常进服/Configuration；未写独立 custom payload 测试，列为残余专项）。
- [x] Cipher 分流正确（§12 两端 cipher-skip 日志命中，encrypted=true）。
- [x] Compression 处理策略明确（首轮两端一致跳过；两端日志验证；记录风险）。
- [x] Phase 1 回归测试通过（13 基线单测 + Youer 实机 Phase 1 raw tunnel §10.4）。
- [x] 原版 TCP 不受影响（TCP fallback 实机进服 §9.1；Phase 1 关闭时仍走 TCP）。

**结论：Phase 2C 的路线图 §3.7 验收项已满足，先前的 online-mode 阻塞已解除。** 剩余非 gate 项：攻击/放置/使用物品的专门测试、多玩家、独立 custom payload 测试、secure chat/ProfileKeyPair、ServerTransfer、带非零插件集的实际部署与性能。下一步可按路线图进入 Phase 2D（多逻辑 Stream）；截至本记录尚未开始 2D 实现。