# LSF QUIC Transport (`lsf_quic`)

Minecraft **1.21.1** · NeoForge **21.1.264** · Java **21** · 客户端/服务端都可选的传输模组。

> **当前状态：Phase 1 基线 + Phase 2C Packet-aware 单流 + Phase 2D Multi-Stream + Phase 3 调度/背压（均实验、默认关闭）**。Phase 1 已实现证书指纹校验的 QUIC 握手、单条 QUIC 双向流承载 Minecraft 字节流、TCP 回退、服务端自动证书、客户端连接入口接管；已有真实开发客户端进服证据。
> **仍未实现/未验收**：S3/S4 与 hot 流之间及 epoch/chunk 的 dependency 语义（Phase 3.7 已接 S0/S1/S2 hot 流因果链）、多先决/epoch 之外的 coalescing 收益验证（仅注册 exact ClientboundMoveEntityPacket.Rot）、严格线速 WDRR 公平与高负载/多玩家/长时/性能验收、诊断 UI、Youer 核心补丁、生产级证书轮换。多流与 relay 调度已能工作，但不宣称比 TCP 快。
>
> **Phase 2A/2B（2026-12-20）**：`git init` + Phase 1 初始提交；网络栈审计 `docs/research/minecraft-network-pipeline.md`；Frame v2 codec（`top.lsfstudio.quic.protocol.v2`，20 个单元测试）。
>
> **Phase 2C（`feature/phase-2c-packet-transport` 分支，默认关闭）**：设置 `client.packet_aware=true` 和 `server.packet_aware=true` 后，客户端在 Login 前完成 ALPN `lsf-quic/2` 预检，单条 QUIC 流承载 Frame v2 的 Minecraft 包；PacketEncoder/Decoder/ProtocolInfo 保持原版，Packet-aware 连接由 QUIC TLS 承担加密并跳过 MC cipher/压缩。已实测普通 NeoForge 客户端 ↔ 普通 NeoForge 服务端（offline-mode dev）与 **Youer 1.21.1-b85b26e0 实服（offline-mode，隔离 25570 测试实例）** 的登录、Configuration、Play、移动；两端日志确认跳过原版压缩，运行时 handler 顺序符合设计；并实测 QUIC 不可用→TCP 回退、错误 pin 拒绝回退。**online-mode 正版登录已通过（2026-12-20）**：通过 PCL 启动的已认证正版账号（`LiSFeDCo_`）经普通 NeoForge 21.1.264 客户端连接隔离 Youer b85b26e0 online-mode 实服；两端日志确认跳过 Minecraft cipher（客户端 `setEncryptionKey`、Youer `setupEncryption`）并设 `encrypted=true`，随后正常进入世界与断开。仍默认关闭、属实验功能。详见 `docs/testing.md` §7–§12 与 `docs/research/packet-pipeline-integration.md`。
>
> **Phase 2D Multi-Stream（`feature/phase-2d-multi-stream` 分支，默认关闭）**：在 `packet_aware=true` 基础上，**客户端和服务端都再设 `multi_stream=true`** 才使用 ALPN `lsf-quic/3` 与五条逻辑 Stream（S0 Control、S1 Realtime、S2 Interaction、S3 Entity、S4 Bulk）。客户端在 Login 前完成五条流的显式 StreamInit(nonce+type) 握手；PacketEncoder mixin 按真实协议状态/方向/Packet 类分类，bundle 整组与所有 CustomPayload 走 S0；每条流独立序号。已用普通 NeoForge 21.1.264 客户端 × 隔离 Youer b85b26e0 实服验证：**offline-mode** 下 Login/Configuration/Play、W 移动、`/help`、`/summon armor_stand` + `/data get`、`/tp`、左键点击与断开；**online-mode 正版账号（PCL，LiSFeDCo_）** 下五流登录进服、两端 cipher/compression skip，并观察到 CONFIGURATION 双向 CustomPayload 分类日志。两端逐流帧计数镜像：**五条流均承载真实帧；CONTROL/REALTIME/BULK 双向有帧，INTERACTION 仅 client→server，ENTITY 仅 server→client**。2C `/2` 与 Phase1 `/1` 实机回归通过。**尚无 WDRR、依赖屏障、状态合并；跨流无全局顺序风险仍在**，也不宣称比 TCP 快。独立 code review 后修复了断连/拒绝/资源预算问题（`8ea2d49`、`19a0fa3`），复审结论为代码可合并；详见 `docs/testing-phase2d.md` 与 `docs/protocol/stream-routing.md`。
>
> **Phase 3.7 已合并 `main`（e877ee1）；Phase 4 已开工：新增机器可读 transport failure kind（见 docs/testing-phase4.md），H1 已落地 P1 有界 per-stream spill valve（默认关闭、配置启用，见 docs/testing-phase4.md §6.3 与 docs/protocol/scheduling-and-ordering.md §2.3b），尚未做高负载/多玩家/长时/实机验收**。Phase 3.7 hot dependency 链 + Rot pre-sequence coalescing 仍实验/默认关闭：Phase 2D 已合并 `main`（`c6e0eae`）；设计见 `docs/protocol/scheduling-and-ordering.md`。已交付纯核心：WDRR（`LsfSchedulingPolicy`/`LsfDeficitState`/`LsfScheduler`/`LsfStreamScheduler`；权重 100/80/60/30/10；7 个单测）与字节队列/背压/flow（`LsfQueueManager` 默认草案 4 MiB/流、16 MiB/总；`LsfBackpressureController` 75% 高水位；`LsfFlowController`；9 个单测）。已交付 Sequence/Dependency 纯核心（`LsfFrameRef` 依赖编码、`LsfSequenceTracker`、`LsfDependencyTracker`、`LsfPacketOrderingManager<T>`；21 个单测（复审后）：序号校验/回绕、跨流依赖等待与级联、B1 历史逐出（deliveredCounts 权威水位）、循环/非法目标/超时/上限、队列阻塞与 reset、外部 cancel 恢复、wrap fail-closed）。已交付安全 Coalescing 纯核心（`LsfPacketSemantics` 显式语义、deny-by-default 的 `LsfPacketSemanticRegistry`、`LsfCoalescingPolicy`、只替换未发送队尾的 `LsfPacketCoalescer<T>`；10 个单测）。**Phase 3.7 registry 已有 1 条生产注册：精确 `ClientboundMoveEntityPacket.Rot`（CLIENTBOUND PLAY → `ENTITY_ROTATION_SNAPSHOT`），经 outbound pre-sequence staging 合并；`Pos/PosRot` 明确不注册**。3.3b 已把 WDRR 准入、字节有界队列、Flow 与每流 writer 接入 `MultiStreamRelay` upload 路径（新增 BULK 写阻塞时 REALTIME 仍前进、local EOF 队列清空后才 FIN 的测试；**非 HOL 只到有界缓冲高水位为止，持续阻塞会导致 upload 停读所有流，见 H1**）；**Phase 3.7：S0/S1/S2 hot 流因果链已接线并实机验证**（每个新 S0/S1/S2 帧依赖上一个已分配的 hot 帧，同流跳过；S3/S4 不参与；server/client relay 已接 ordering manager；真实 ServerboundSwing 实测 server relay inboundDependencyFrames=1 并 clean close）。Rot coalescing 已接并加容量上限（1024 默认），但目前只有事件循环同一批内的连续同槽 Rot 可合并，**尚无真实合并收益/高频实机证据**；多先决/epoch dependency、严格线速 WDRR 与高负载/多玩家/长时/性能验收仍未完成。已用 `da6813e` 构建完成一轮 offline 2D multi-stream smoke（五流加入、W+移动、服务端 group closed）以及同构建的 Phase 2C `/2` 与 Phase 1 `/1` offline dev 回归；并用 `28b7159` 修复客户端 Disconnect 的 relay-error 根因（channelInactive 延迟关 QUIC session，等 relay 排空 FIN 后再关；local EOF 后本地写失败不再误判），同修复构建的 2D `/3` 与 2C `/2` Disconnect 均 `ended (closed)` 无... (line truncated to 2000 chars)

## 这一版做了什么

- **可选双端模组**：一个通用 JAR，客户端和服务端都可装/可不装；不改 Minecraft 协议、不改原版 TCP listener、**不注册任何 NeoForge payload channel**。因此“只有一侧装模组”不会触发 required-channel 缺失错误。
- **客户端接入**：`ConnectScreen.startConnecting` 只记录用户选择的 `host:port`；`Connection.connect` 只把物理 TCP 端点替换为 `127.0.0.1:<临时端口>` 的本机桥。Minecraft 自己的连接流程（界面、登录意图包、transfer、压缩、加密、NeoForge 通道注册）保持原样。
- **客户端桥**：有对应证书 pin 时，先向已解析出的真实服务端地址发起 QUIC；成功则所有 Minecraft 字节走那一条 QUIC 双向流；普通不可用（超时/无监听/ALPN 不匹配等）按配置回退原版 TCP。证书 pin 等安全失败**绝不**回退。
- **服务端**：dedicated server 启动时绑定与 Minecraft 同号的 UDP 端口（默认 25565）；UDP 绑定失败只记日志并继续 TCP，不影响开服。每个 QUIC 流通过 `127.0.0.1` 的普通 TCP 连接交给原版 `ServerConnectionListener`，所以登录、Configuration、Play、模组通道都由原版处理。
- **证书与 pin**：TLS 1.3；首次启动用 BouncyCastle 生成本地自签 RSA-2048 证书并写入 `config/lsf_quic/`。客户端按 `host:port=64位SHA-256` 固定证书；校验 Leaf 指纹与有效期。hostname 校验在 pin 模式下关闭（身份由 pin 承担），不使用 `noServerCertificateCheck`。
- **资源限制**：Phase 1/2C 每连接 1 条客户端发起的双向流；开启 `server.multi_stream=true` 时 effective `max_bidirectional_streams` 至少 8、`connection_buffer_bytes` 至少 8 MiB（旧配置过小时启动时抬高并 WARN，per-stream 上限会夹紧到 64 MiB 连接预算的 1/5）。默认仍为 1 / 4 MiB。每流缓冲区、最大桥接连接数、握手/空闲超时、pin 超时等都可配置。
- **生命周期**：`ServerStartingEvent` 启动 endpoint；`ServerStoppingEvent` 主要清理，`ServerStoppedEvent` 与 JVM shutdown hook 兜底；停止时关闭 bridge 后端 socket 和虚拟线程执行器。

## 数据路径

下图是 Phase 1 路径；Phase 2C/2D 在 loopback Minecraft pipeline 内改用 Frame v2 adapter，Phase 2D 再由 `MultiStreamRelay` 分流到五条 QUIC Stream（见 `docs/protocol/stream-routing.md`）。

```text
客户端 Minecraft Connection（原版编码/加密/压缩/模组网络）
        │ 127.0.0.1 临时 TCP
        ▼
  QuicClientBridge ──── QUIC/TLS 1.3 · ALPN lsf-quic/1 · SHA-256 pin ──── QuicServerService
  （失败则回退真实 TCP）                                                │ 127.0.0.1:server-port
                                                                        ▼
                                                          原版 Minecraft TCP Listener
```

这条路径只替换传输字节流。在线模式的 Minecraft 加密、登录验证、Configuration/Play 状态机和所有模组通道仍由客户端与原版服务端端到端完成。

## 快速开始

### 构建

```powershell
$env:JAVA_HOME = 'D:\lsfdc\IDE\jdk-21'   # 任意 JDK 21
.\gradlew.bat build
```

产物：`build/libs/lsf_quic-0.1.0-alpha.1.jar`（约 9.6 MB，内含 Kwik、agent15、hkdf、siphash 与 BouncyCastle 的嵌套 JAR）。

- 开发运行（可选）：`run/` 下已有离线测试用 `eula.txt` 和 `server.properties`（端口 25570，避免占用 25565）；正式使用时请用你自己的服务端配置或把 JAR 放入 `mods/`。
- 完整测试命令：`.\gradlew.bat test`。最新 `build`：**339 个 JUnit 测试全部通过**（64 个测试类；在 Phase 3 clean 的 162 基础上 Phase 3.7 新增 13 + Phase4 hostile-frame fuzz 2 + Phase4 P1 spill valve 11 + spill High-fix regressions 2 + Phase 4A 真实验收 4（LsfStreamSpill 部分排空 compaction 回归 1 + 自动 harness 3；其余分布见 docs/testing-phase4.md）；纯状态机/编解码单测 + 本地 loopback/transport integration）。Phase 4A 自动 harness 真实触发 spill 三组（单 session负载 / 8 session并发 / 300 轮 churn）全部通过，见 docs/testing-phase4-spill.md；它不等同于 Youer 实机。另有开发环境真实客户端、Packet-aware、Youer 实服（offline/online）证据，见 [docs/testing.md](docs/testing.md) 与 [docs/testing-phase2d.md](docs/testing-phase2d.md)。Phase 4B–5A 团队成果与边界见 [docs/testing-phase4e-pin.md](docs/testing-phase4e-pin.md)、[docs/testing-phase4d-lifecycle.md](docs/testing-phase4d-lifecycle.md)、[docs/testing-phase4f-compat.md](docs/testing-phase4f-compat.md)、[docs/testing-phase3-final.md](docs/testing-phase3-final.md)、[docs/testing-phase5-diag.md](docs/testing-phase5-diag.md)。
- Phase 3.7 最终 clean build：**JAR 9,742,738 bytes，SHA-256 `F17D10ECAC14E1AB17DC380CFC2A37BA570F05B960318B625CFBBD12E660AFD6`**（`gradlew clean build --no-build-cache`，175 tests）。
- Phase 4A–5A 集成最终 clean build（2026-12-22）：**339 tests / 64 suites / 0 failures / 0 errors / 0 skipped**；JAR **9,845,533 bytes**，SHA-256 `B3D2467DF320BFA4937611200847D5943DF6DEA836461969AFF0AD7C218DD5C5`。汇总与残余边界见 [docs/testing-phase4-final.md](docs/testing-phase4-final.md)。
- 本机网络访问受限时的构建准备见 `docs/testing.md`。

### 安装与配置 pin

1. 服务端和客户端都把这个 JAR 放进 `mods/`。只用一侧时：**只装服务端**，原版客户端仍走 TCP；**只装客户端**，无法连上 QUIC，会超时后回退 TCP。
2. 启动一次服务端。它生成 `config/lsf_quic-common.toml` 与 `config/lsf_quic/server-cert.pem`、`server-key.pem`，并在日志打印：

   ```text
   LSF QUIC server certificate SHA-256: <64 hex>
   Add a client pin line: <server-host>:25570=<64 hex> ...
   LSF QUIC listening on udp://...:25570 (alpn=lsf-quic/1); ...
   ```

3. 在客户端 `config/lsf_quic-common.toml` 的 `[client]` 中加入（主机名和端口按你在 Minecraft 多人游戏界面输入的写法）：

   ```toml
   [client]
   enabled = true
   prefer_quic = true
   packet_aware = false   # Phase 2C 实验模式，需服务端也设为 true
   fallback_tcp = true
   connect_timeout_ms = 1500
   idle_timeout_ms = 30000
   trusted_server_pins = ["127.0.0.1:25570=粘贴64位SHA256"]
   ```

   IPv6 地址写成 `[::1]:25570=<hex>`。指纹也接受冒号/空格/短横线分隔，但推荐直接用日志里的连续 64 位小写 hex。
4. 客户端必须放行出站 UDP；服务端必须放行 **同号的 UDP 端口**。TCP 与 UDP 是独立端点，只开 TCP 只会一直回退 TCP。
5. 连接后看客户端日志：成功时 `LSF QUIC connected to <host>:<port> via QUIC ...`；回退时 `LSF QUIC unavailable ... falling back to TCP`，之后出现 `LSF TCP fallback connected ...`。
6. **没有对应 pin 时不会尝试 QUIC**，直接走原版 TCP；pin 错误/证书无效则拒绝连接，不会悄悄回退。

> **Packet-aware（实验，默认关闭）**：客户端 `[client]` 与服务端 `[server]` 同时设 `packet_aware = true` 才会使用 `lsf-quic/2`；若双方再设 `multi_stream = true`，会先尝试 `lsf-quic/3` 五流模式；普通失败时继续尝试 Phase 2C 单流，再否则走 TCP 选择（该 2D→2C/TCP 回退代码路径已实现，但尚无 2D 回退专门单测/实机证据）。改配置后需重启。已在普通 NeoForge 开发服、隔离 Youer b85b26e0（offline-mode 与 online-mode 正版账号）验证；仍属实验功能，不要用于生产；已知限制见 [docs/testing.md](docs/testing.md) §7.4、§8、§12 与 [docs/testing-phase2d.md](docs/testing-phase2d.md)。

### 服务端配置要点

`config/lsf_quic-common.toml` 主要默认值：

```toml
[server]
enabled = true
packet_aware = false   # Phase 2C 实验模式
multi_stream = false   # Phase 2D 实验模式（依赖 packet_aware；需 >=8 streams / 8 MiB effective）
integrated_enabled = false
bind_address = "0.0.0.0"
backend_address = "127.0.0.1"
certificate_path = "lsf_quic/server-cert.pem"
private_key_path = "lsf_quic/server-key.pem"
auto_generate_certificate = true
handshake_timeout_ms = 3000
idle_timeout_ms = 30000
max_bidirectional_streams = 1   # multi_stream=true 时 effective ≥8
max_connections = 256
connection_buffer_bytes = 4194304  # multi_stream=true 时 effective ≥8 MiB
project_remote_address = false    # opt-in：/2 /3 将 server-observed initial UDP peer 投影到 Connection.address；需目标服验证后再启用
```

- 端口始终跟随 Minecraft 的 `server.getPort()`，不提供单独的 UDP 端口设置；`server-port=0` 目前不支持（`getPort()` 不回写实际临时端口）。
- `bind_address` 是 UDP 绑定地址；`backend_address` 是本机桥接目标，须能连到 Minecraft listener（默认 `127.0.0.1`）。
- 证书路径相对 `config/` 解析，也可填绝对路径。私钥文件请自行限制访问权限，不要发给客户端；客户端只需要 SHA-256 指纹。

### 诊断命令（Phase 5C，2026-12-22）

真实 NeoForge `RegisterCommandsEvent` 已注册（server console/RCON 实测通过）：

- `/lsfquic status` — 服务状态、监听地址、活动/创建/关闭连接数、fallback/reconnect 计数（权限级别 ≥2）
- `/lsfquic players` — 每玩家映射视图；**目前未实现玩家↔连接映射**，只输出 `0 mapped` 与说明，不代表在线人数（≥2）
- `/lsfquic connections` — 活动连接/模式/队列/spill/dependency 摘要（≥3）
- `/lsfquic diagnostics` — 详细聚合指标、SERVER backend 说明、最近失败标签（≥3）

命令在 server 线程同步取内存 snapshot；`snapshot` 可能等 relay lock，而 relay 锁内目前仍有同步 spill IO，慢盘下可能间接阻塞（见 [docs/testing-phase5c-command.md](docs/testing-phase5c-command.md)）。权限 0–3 通过真实 Brigadier 测试覆盖，实机验证到 console permission=4；尚未做客户端 HUD/聊天栏多行显示；`/lsfquic players` 的真实多人映射未做。

## 已知边界与风险

- **Phase 1/2C 仍是单流**：一条 QUIC 双向流承载原版 TCP 字节流或 Frame v2 包。丢包/大区块流量下仍可能流内队头阻塞，**不宣称比 TCP 快**。Phase 2D 的实验五流模式已可运行，但没有 WDRR/依赖屏障/状态合并，跨流无全局顺序风险仍在。
- **远端地址投影已实现但未实机验收**：LSF 服务端 `/2` `/3` 捕获 Kwik 初始 UDP 源 `remoteAddress()`（server-observed initial UDP endpoint，非账号身份；`/1 raw` 未捕获），并由 `LsfAddressProjection`（`server.project_remote_address=true` 显式 opt-in；默认 false）投影到 server `Connection.address`，getRemoteAddress 在 context ACTIVE 时返回同值；普通 TCP、未挂载 context、`/1 raw` 不投影。**Unverified**：未在真实 Minecraft/Youer 测 IP Ban/白名单/`prevent-proxy-connections`；代理转发（Bungee/Velocity/PROXY/PlayerHandshakeEvent）覆盖 address 的路径未完全覆盖，`channel.remoteAddress()`/raw API 仍为 loopback，IPv6 IpBanList parse bug 仍在。**`prevent-proxy-connections` 仍须保持 false**；详见 [docs/testing-phase5d-projection.md](docs/testing-phase5d-projection.md)、[docs/research/phase5d-youer-remote-ip.md](docs/research/phase5d-youer-remote-ip.md)。
- **依赖 QUIC 时两端都必须装模组**；只有一端安装只会走 TCP。pin 配置是必须的显式信任步骤，没有 TOFU 或不安全开关。
- **只覆盖普通多人游戏、QuickPlay 和服务器 transfer 路径**。Realms 的 `RealmsConnect` 绕过 `ConnectScreen.startConnecting`，不会走 QUIC（继续 TCP）；服务器列表延迟 ping 与单机内存连接不受影响。
- **只支持 dedicated server 且端口非 0**。整合服/局域网默认关闭。
- **TCP-only 代理不能转发 QUIC**：Velocity/BungeeCord/FRP 等若只转发 TCP，UDP 流量到不了你的端点；需要 UDP 转发或直连 UDP 入口。Youer 的 Velocity 登录查询等功能未经本轮运行验证。
- 本轮已在**隔离真实 Youer b85b26e0**（127.0.0.1:25570，offline dev + online 正版 PCL）验证；**未在线上 25565 的实际生产 Youer 实例/带插件环境**做完整游戏测试；Youer 的源码基线已核对（见下）。
- 首次自动生成的证书是自签证书，固定有效期 3650 天；没有自动续期/轮换 UI。支持**带期限的双 Pin 过渡**：`trusted_server_pins` 的普通行 `host:port=HEX` 是 current；旧 Pin 行写 `host:port=HEX;previous_until=<带 Z/offset 的 ISO-8601>`（必填、到期即 `PREVIOUS_PIN_EXPIRED` SECURITY 拒绝、不 TCP fallback）。每个端点恰好一个 current + 至多一个 previous；只有 previous / current malformed 会 fail-closed 不回退 TCP；未认证连接不能学习新 Pin。运维流程：先带外发布新=current、旧=previous until T → T 前替换服务端证书并重启 → 旧客户端需带外更新；详见 [docs/testing-phase4e-pin.md](docs/testing-phase4e-pin.md)。
- 这是一个新模组，不能安装到原版/仅 Fabric 服来获得 QUIC；也不应期望提高服务端 tick 性能（它优化的是传输，不是服务端主线程）。

## 源码基线：哪套 Youer 才是对的

实际使用的 `youer-1.21.1-b85b26e0-server.jar`（`D:\lsfdc\Services\神秘红薯服务器\...`）与下面的工作树构建产物 SHA-256 完全一致（`C91552AA…E351767`）：

```text
D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat
```

该工作树 `HEAD = b85b26e060279efd8f26bcf751b7a59220c262b7`，`gradle.properties` 中 `minecraft_version=1.21.1`、`neoforge_version=21.1.264`、`java_version=21`。

- `D:\lsfdc\Projects\Youer-1.21.1` 是 `perf/chunk-send-rate` 分支（HEAD `427318644`，早于 b85b26e0，且有未提交改动），**不是**当前 JAR 对应的源码。
- `D:\lsfdc\Projects\Youer` 是 `26.3` 分支（Minecraft 26.3、Java 25），**与 1.21.1 无关**。
- 所以：直接看 b85b26e0 工作树，`Youer-1.21.1` 根目录和 `Youer` 根目录都不要当作 1.21.1 当前源码来改。详见 `docs/research/baseline.md`。

## 文档

- [方案.md](方案.md)：用户提供的设计基线
- [docs/plans/next-phase.md](docs/plans/next-phase.md)：下一阶段实施计划（用户提供）
- [docs/research/minecraft-network-pipeline.md](docs/research/minecraft-network-pipeline.md)：Phase 2A 网络栈审计与 Packet-aware 接入结论
- [docs/protocol/lsf-quic-v2.md](docs/protocol/lsf-quic-v2.md)：Frame 协议 v2 / 校验规则 / 当前 codec API
- [docs/research/packet-pipeline-integration.md](docs/research/packet-pipeline-integration.md)：Phase 2C.1 Packet-aware pipeline 四向集成设计
- [docs/research/baseline.md](docs/research/baseline.md)：Youer 源码↔JAR、Mixin、事件、Netty 版本证据
- [docs/research/kwik-api.md](docs/research/kwik-api.md)：Kwik 0.12.5 API、超时、流与证书行为实测
- [docs/research/transport-api.md](docs/research/transport-api.md)：传输内核 API 与用法
- [docs/testing.md](docs/testing.md)：构建/测试/服务端 smoke 的证据与复现命令
- [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)：随 JAR 分发库的许可证提示