# 服务端安装与首次启动

> 适用基线：`main` `a03606b`；Minecraft 1.21.1 · NeoForge 21.1.264 · Java 21 · 模组 `0.1.0-alpha.1`。
> 配置字段完整参考：[configuration.md](configuration.md)（Phase 6A 维护）。本文给出首次安装与运维会用到的真实默认值、命令与日志。

## 1. 支持范围与前提

| 项目 | 要求 / 当前证据 |
|---|---|
| Minecraft | 1.21.1（模组声明 `[1.21.1,1.21.2)`） |
| NeoForge | 21.1.264 或更高（`[21.1.264,)`，required） |
| Java | 21 |
| 服务端类型 | dedicated server；普通 NeoForge 与 Youer 都提供常规 `ServerConnectionListener`。整合服 / 局域网默认不启用（`server.integrated_enabled=false`；实验选项，未验收） |
| 已验证服务端 | 隔离 **Youer 1.21.1-b85b26e0**（NeoForge 21.1.264）在 25570 测试实例：online / offline、`/1` `/2` `/3`、`/lsfquic` 命令（RCON console=4）；普通 NeoForge dev dedicated server 也有启动 smoke |
| 未覆盖 | 带完整插件 / Modpack 的生产服、Linux 生产部署、公网弱网 / NAT / IPv6 没有本轮实机验收结论 |
| 模组 JAR | `lsf_quic-0.1.0-alpha.1.jar`（`gradle.properties` 的 `mod_version`）；JAR 内已含 7 个运行库 |
| 原版 TCP | 始终保留。QUIC 失败、被禁用或无模组客户端都继续用 TCP；不影响开服（失败只禁用 QUIC） |

安装 `lsf_quic` 不会替代原版 TCP listener，不修改世界格式，也不替你处理账号认证。它要成功启用还需要：`server.enabled=true`（默认）、非 0 的 `server-port`、可用证书（自动生成或已有）以及可绑定的 UDP 端口。

## 2. 与正式服隔离：25565 vs 25570

仓库里的实机验证全部使用 **25570** 测试实例，从未向正式 25565 发流量或重启它。你部署 / 验证时请先按同样方式隔离：

- 为测试复制一份独立服务端目录：独立 `world`、`config`、`mods`、`ops.json` / 白名单、日志目录；
- 在测试 `server.properties` 设 `server-port=25570`（TCP 与 QUIC UDP 共用该端口），并给 RCON 等管理端口分配不同的未占用端口；
- 使用独立证书（首次启动自动生成于该目录的 `config/lsf_quic/`）与独立客户端 Pin；不要复制生产 Pin 来测试；
- 启动前确认测试端口空闲、测试实例没有指向正式服的转发 / RCON；测试期间不启动、不重启、不发流量到 25565；
- 测试完成后正常 `stop`，确认 25570 的 TCP + UDP 已释放，并清理临时防火墙规则和测试数据。

只有在你确认维护窗口、备份与回滚步骤后，才在生产实例的正式端口上做变更。本文所有示例把端口写成 `<port>`；仅 [firewall.md](firewall.md) 用 25565 举例。

## 3. 安装步骤

1. 关闭 / 停止服务端（新装可跳过）。
2. 把 `lsf_quic-<版本>.jar` 复制到服务端 `mods/`。不要同时放两个版本的同一模组。
3. 首次启动 dedicated server（如未接受 EULA，按服务端提示处理 `eula.txt`）。模组加载日志会出现 `LSF QUIC Transport loaded: ...`。
4. 首次启动会生成：
   - `config/lsf_quic-common.toml`（NeoForge common 配置，同时含 `[client]` 和 `[server]` 节）；
   - `config/lsf_quic/server-cert.pem` 与 `config/lsf_quic/server-key.pem`（两者都缺失且 `server.auto_generate_certificate=true` 时，启动生成自签 RSA-2048 证书，默认 3650 天；CN `LSF QUIC Server`，SAN `localhost`、`127.0.0.1`）。
5. 在服务端日志确认（示例，`<port>` 为你的 `server-port`）：

```text
LSF QUIC generated self-signed certificate at ... (key: ...). Publish only its SHA-256 pin to clients
LSF QUIC server certificate SHA-256: <64 hex>
Add a client pin line: <server-host>:<port>=<64 hex> (in config/lsf_quic-common.toml, [client] trusted_server_pins)
LSF QUIC listening on udp://...:<port> (alpn=lsf-quic/1, packet_aware=false, multi_stream=false); TCP listener untouched, clients without the mod keep using TCP
```

   同时原版日志应有 `Starting Minecraft server on *:<port>`。
6. 通过可信带外渠道把指纹发给玩家，让他们填进各自客户端的 `[client] trusted_server_pins`（见 [client-installation.md](client-installation.md) §4）。服务端日志中的 `<server-host>` 是模板，要替换成玩家在 Minecraft 中输入的 host。**只发布 SHA-256 指纹，不发布私钥。**
7. 按 [firewall.md](firewall.md) 放行入站 **UDP `<port>` 与 TCP `<port>`**。
8. 用隔离测试客户端验证走 QUIC（客户端日志出现 `via QUIC` 或 `via ALPN lsf-quic/...`），再逐步放量。

> `server-port=0` 不支持：启动会记录 `LSF QUIC: server.getPort() returned 0 (server-port=0 is not supported); QUIC disabled, TCP unaffected`。QUIC 没有独立 UDP 端口配置，端口始终取自 `server.getPort()`。

## 4. 默认配置（服务端相关，a03606b）

```toml
[server]
enabled = true
packet_aware = false   # 实验；/2
multi_stream = false   # 实验；/3，需 packet_aware=true
project_remote_address = false  # 实验；仅在 /2 /3 的 packet-aware 连接生效，默认关闭
integrated_enabled = false
bind_address = "0.0.0.0"
backend_address = "127.0.0.1"
certificate_path = "lsf_quic/server-cert.pem"   # 相对 config/；可填绝对路径
private_key_path = "lsf_quic/server-key.pem"
auto_generate_certificate = true
handshake_timeout_ms = 3000
idle_timeout_ms = 30000
max_bidirectional_streams = 1
max_connections = 256
stream_buffer_bytes = 1048576
connection_buffer_bytes = 4194304

[multi_stream_spill]
enabled = false
directory = "lsf_quic/spool"   # 相对 config/；可填绝对路径
per_stream_bytes = 8388608     # 8 MiB
total_bytes = 16777216         # 16 MiB
```

要点：

- `bind_address` 是 QUIC 的 UDP 绑定地址（默认 `0.0.0.0` 只表示 IPv4 所有接口）。`backend_address` 是服务端把 QUIC 流量转交给本机 Minecraft TCP listener 的地址，默认 `127.0.0.1`，**必须能从本机访问原版 listener，且不要暴露到公网**。
- `max_connections` 默认 256，限制同时桥接的 QUIC 连接 / 流数量；超限的 QUIC 连接会被拒绝，TCP 不受影响。
- 启用 `server.multi_stream=true`（且 `packet_aware=true`）时，启动会**自动提高 effective 值**并 WARN，配置文件不会被改写：`max_bidirectional_streams` 至少 8、`connection_buffer_bytes` 至少 8 MiB，`stream_buffer_bytes` 超过 64 MiB 连接预算的 1/5 时会被夹紧。示例日志：

```text
LSF QUIC Phase 2D: server.max_bidirectional_streams=1 is below the five-stream requirement; using effective 8
LSF QUIC Phase 2D: server.connection_buffer_bytes=4194304 is below the five-stream safe budget; using effective 8388608
LSF QUIC Phase 2D multi-stream enabled: alpn=lsf-quic/3, effective max_bidirectional_streams=8, connection_buffer_bytes=8388608
```

- **读取时机**：所有字段在 NeoForge 层面均为 `RestartType.NONE`（没有强制重启标记），但 `server.enabled`、`bind_address`、`backend_address`、连接 / 缓冲 / 超时上限、证书路径与 `packet_aware` / `multi_stream` 等只在服务端启动时读取——修改这些项**必须重启服务端**。客户端配置在每个新连接时读取（已有连接不变）；spill 配置在每个多流 session 建立时读取。详见 [configuration.md](configuration.md)。
- 所有字段的类型、范围、默认依据与迁移规则见 [configuration.md](configuration.md)。不要在没看文档的情况下照搬旧路线图的 TOML 示例。

## 5. 证书与私钥（部署时必须知道）

- 私钥默认在 `config/lsf_quic/server-key.pem`，是未加密的 PKCS#8 PEM；生成时在支持 POSIX 权限的文件系统会设为 `rw-------`，**Windows 不设置 ACL**，需要管理员自行收紧 NTFS 权限。
- 证书 / 私钥只有一份文件、加载失败，或 `auto_generate_certificate=false` 且缺失时，日志会给出 ERROR，**只禁用 QUIC，TCP 继续服务**。两份都缺失且自动生成为 true 时会生成全新身份（新指纹），旧 Pin 全部失效——所以一定要先备份。
- 服务端一次只持有一套证书；切换证书需要重启，没有热切换 / 自动续期。备份、轮换与恢复步骤见 [certificate-management.md](certificate-management.md) 与 [backup-and-restore.md](backup-and-restore.md)。

## 6. 首次连通检查清单

1. 服务端日志出现 `LSF QUIC listening on udp://...`，同时看到原版 `Starting Minecraft server on *:<port>`。
2. 操作系统监听：Windows `Get-NetUDPEndpoint -LocalPort <port>` / `Get-NetTCPConnection -LocalPort <port> -State Listen`；Linux `ss -lunp | grep :<port>` / `ss -ltnp | grep :<port>`。
3. 防火墙 / 安全组 / 路由 / NAT 都允许 UDP `<port>`（以及 TCP `<port>`），见 [firewall.md](firewall.md)。
4. 客户端日志出现 `via QUIC` / `via ALPN lsf-quic/2` / `via ALPN lsf-quic/3`；仅看到 TCP 或回退日志时按 [troubleshooting.md](troubleshooting.md) 排查。
5. `/lsfquic status`（权限 ≥2，控制台 / RCON 直接输入不带斜杠的命令）显示 `server: RUNNING`、正确的 `listen: udp://...:<port> (packet_aware=..., multi_stream=...)`。注意 `active quic connections` 只统计被跟踪的 packet-aware `/2`、`/3` 上下文，不包含 `/1` raw 与 TCP。

## 7. 打开实验模式（可选）

- `/2` Packet-aware：服务端 `server.packet_aware=true` **并且**每个客户端 `client.packet_aware=true`；重启两端后，服务端启动会出现额外 ALPN，客户端日志出现 `via ALPN lsf-quic/2`。仅一端开启时通常会落到 `/1` 或 TCP，不会使用 Frame v2。
- `/3` 五流：在上述基础上，两端都设 `multi_stream=true`；服务端日志出现 `LSF QUIC Phase 2D multi-stream enabled: alpn=lsf-quic/3, ...`，客户端出现 `via ALPN lsf-quic/3 (streams=5)`。需要重新连接；涉及服务端监听 / 协议开关的配置改动需重启服务端（客户端新连接读取新配置，已有连接不变）。
- 地址投影：`server.project_remote_address` 默认 **false**。打开后仅 `/2`、`/3` 的 server-observed initial UDP peer 会被投影到 `Connection.address` 及 ACTIVE 期间的 `getRemoteAddress()`；`/1` raw、TCP、`channel.remoteAddress()` / raw API 仍为 loopback。开启前请完整阅读 [troubleshooting.md](troubleshooting.md) 的地址投影边界，并在隔离 Youer 测试实例验证节流、封禁、在线模式与第三方插件后再评估生产启用。
- Spill（多流磁盘缓冲）：`multi_stream_spill.enabled=false`。它是 `/3` 多流 relay 的可选实验功能，位于 common 配置，所以**客户端和服务端各自读取自己的值**。启用前请读 [backup-and-restore.md](backup-and-restore.md) 的 spill / 磁盘与隐私章节。

## 8. 诊断命令与权限（速览）

| 命令 | 最低权限级别 | 内容 |
|---|---|---|
| `/lsfquic status` | 2（gamemaster） | 服务 RUNNING / STOPPED、监听、活动 / 创建 / 关闭连接数、fallback 原因计数、reconnect 计数 |
| `/lsfquic players` | 2 | 当前固定输出 `LSF QUIC players (0 mapped)` + 说明；**没有玩家↔连接映射，不是在线人数** |
| `/lsfquic connections` | 3（admin） | 活动 packet-aware 连接的模式 / 状态 / 队列 / spill / dependency 摘要；SERVER 行的 `backend=` 是本地 Minecraft 监听端点，不是客户端地址 |
| `/lsfquic diagnostics` | 3 | 聚合指标、每流明细、最近失败标签（最多 32 条，仅内存、重启清零） |

这些命令不广播结果，成功输出只发给执行者。权限不足统一提示 `You do not have permission to run this command.`。控制台 / RCON 的权限级别为 4。命令由服务端命令线程同步执行，`snapshot()` 可能等待 relay 锁（慢盘 / 同步 spill IO 时会被拖慢），不要高频轮询。完整说明与示例见 [troubleshooting.md](troubleshooting.md)。

## 9. 停止、重启与卸载

- 停止：控制台输入 `stop`（或通过受控 RCON 执行 `stop`），等待进程完全退出，确认 TCP / UDP `<port>` 已释放。正常停止会记录 `LSF QUIC stopping endpoint (server stopping)`；`ServerStoppingEvent` 是主要清理路径，`ServerStoppedEvent` 与 JVM shutdown hook 兜底。
- 重启：新连接需要重新登录；旧 QUIC 会话会关闭。没有会话跨重启复用，诊断计数 / 最近故障在重启后清空。
- 强制杀进程：不保证 spill 临时目录已清理；若启用了 spill，需在确认进程退出后手工清理残留的 `lsf-quic-spool-*` 目录（见 [backup-and-restore.md](backup-and-restore.md)）。
- 卸载：停止服务端，移除 `mods/lsf_quic-*.jar` 即可恢复纯原版 TCP。`config/lsf_quic-common.toml`、`config/lsf_quic/` 证书与 `config/lsf_quic/spool` 可按需保留 / 备份后删除；删除证书前先备份，否则重装会生成新的身份与 Pin。

## 10. 相关文档

- [client-installation.md](client-installation.md)
- [configuration.md](configuration.md)
- [firewall.md](firewall.md)
- [certificate-management.md](certificate-management.md)
- [backup-and-restore.md](backup-and-restore.md)
- [upgrade.md](upgrade.md) · [rollback.md](rollback.md) · [troubleshooting.md](troubleshooting.md)
- 证据：[../testing-phase4e-pin.md](../testing-phase4e-pin.md)、[../testing-phase5c-command.md](../testing-phase5c-command.md)、[../testing-phase5d-projection.md](../testing-phase5d-projection.md)、[../testing-phase4f-compat.md](../testing-phase4f-compat.md)、[../testing.md](../testing.md)
