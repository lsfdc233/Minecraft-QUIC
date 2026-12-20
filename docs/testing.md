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

- 模组 JAR（最新，含 Phase 2C）：`build/libs/lsf_quic-0.1.0-alpha.1.jar`，9,618,777 bytes，SHA-256 `3CFF23E1F5430F83AD4A6835E8BDC4A8388D87C8CFBD9537B190469086B29BF3`（7 个嵌套库，`META-INF/jarjar/metadata.json`、`META-INF/neoforge.mods.toml`、`lsf_quic.mixins.json` 完整）。
- 测试 XML：`build/test-results/test/TEST-*.xml`（当前 48 tests / 0 failures，见 §7）。
- 证据：`docs/evidence/quic-status-probe.log`、`docs/evidence/quic-login-excerpt.log`、`docs/evidence/client-ingame.png`、`docs/evidence/packet-aware-smoke.log`、`docs/evidence/packet-aware-f3-moved.png`、`docs/evidence/packet-aware-play-list.png`。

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
- 新代码：`top.lsfstudio.quic.connection` 的 `TransportMode`（TCP / QUIC_TUNNEL_V1 / QUIC_PACKET_V2）、`LsfConnectionContext`（状态机、独立进出站 sequence 1..0xFFFFFFFF、close action）、`LsfConnectionContextRegistry`（按 loopback port 的临时 handoff）、`QuicConnectionNegotiator`（ALPN `lsf-quic/2` preflight + context/session 返回）。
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

`gradlew build --no-daemon --console=plain`：`BUILD SUCCESSFUL`，**48 个测试，0 失败，0 错误**：

- Phase 1 基线 13（CertificatePinAndTlsTest 6 + QuicTransportIntegrationTest 7）；
- Frame v2 codec 20（FrameCodecTest 11 + FrameDecoderTest 9）；
- Phase 2C foundation 10（LsfConnectionContextTest 7 + QuicConnectionNegotiatorTest 3）；
- Frame adapters 5（LsfFrameAdapterTest，EmbeddedChannel：outbound/inbound 字节往返、分片、packetId/sequence/type 拒绝、prepender 解析异常）。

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

- **没有在 Youer b85b26e0 实服上运行**；本次只验证普通 NeoForge 服务端。Youer 的 `setupEncryption(SecretKey)` optional 注入、Paper 插件 handler 与 `legacy_query` 等需要单独实测。
- **online-mode=true 未测试**：没有正版账号可用；`hasJoinedServer`/`ServerboundKeyPacket`、`encrypted=true` 对 ProfileKeyPair/安全聊天的实际效果未验证。`setupEncryption` 跳过只在 offline-mode 下未触发；`setEncryptionKey` 跳过同样只在正常客户端的 online-mode 才会走到（本次未走到）。
- 尚未系统验证：正版在线登录、secure chat / ProfileKeyPair、ServerTransfer、自定义 payload 通道的专项、玩家交互（攻击/放置/使用物品）、区块传输/传送、多个玩家、pin 错误实机回退、UDP 不可用实机回退、中途异常断开、性能。
- `client.packet_aware`/`server.packet_aware` 默认 false；未默认开启。`ProtocolLimits.DEFAULT.maxFrameSize/maxPacketSize=1MiB`，无压缩大区块/大 payload 是否超限未验证。
- 未测试 Youer server JAR 或独立生产 JAR 实机（本次为 Gradle dev run）。
- 多 Stream、优先级、WDRR、依赖、诊断 UI 均未实现（属于后续 Phase）。
- 在收尾时通过停止 Java 进程结束 dev 服务端（不是 ServerStoppingEvent 路径），与 Phase 1 相同；客户端断开清理已验证。
